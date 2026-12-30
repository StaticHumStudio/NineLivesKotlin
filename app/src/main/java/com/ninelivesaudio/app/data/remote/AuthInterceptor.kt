package com.ninelivesaudio.app.data.remote

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

internal data class ServerOrigin(val scheme: String, val host: String, val port: Int) {
    companion object {
        fun from(url: HttpUrl) = ServerOrigin(url.scheme, url.host, url.port)
        fun parse(url: String): ServerOrigin? = url.toHttpUrlOrNull()?.let(::from)
    }
}

/** Auth is checked for each network exchange, including redirected media requests. */
@Singleton
class AuthInterceptor @Inject constructor() : Interceptor {
    /**
     * One sign-in and the server it belongs to. [token] names the sign-in and
     * never changes while it lasts. It is also the bearer, unless the sign-in
     * has renewable [tokens].
     */
    internal data class Scope(
        val token: String,
        val serverUrl: String,
        val origin: ServerOrigin,
        val tokens: SessionTokens?,
    ) {
        val bearer: String get() = tokens?.accessToken ?: token
        override fun toString(): String = "Scope($origin, $tokens)"
    }

    private class InjectedAuth(val scope: Scope)

    /** On a request that may only go out under the sign-in it started with. */
    internal class OnlyForSession(val token: String)

    // Guards every change to the two fields below, so a renewal can never
    // write over a sign-out or another sign-in.
    private val lock = Any()
    @Volatile private var scope: Scope? = null
    private var lastRenewal: Pair<String, SessionTokens>? = null

    internal val currentScope: Scope? get() = scope

    fun setToken(token: String?, serverUrl: String, tokens: SessionTokens? = null) = synchronized(lock) {
        scope = token?.takeIf { it.isNotEmpty() }?.let { value ->
            ServerOrigin.parse(serverUrl)?.let { Scope(value, serverUrl, it, tokens) }
        }
    }

    /** Puts renewed tokens in use, if [token] is still the signed-in session. */
    internal fun setRenewedTokens(token: String, tokens: SessionTokens) = synchronized(lock) {
        lastRenewal = token to tokens
        scope?.takeIf { it.token == token }?.let { scope = it.copy(tokens = tokens) }
        Unit
    }

    /**
     * The newest tokens of the sign-in [token], where [known] is what the
     * caller read earlier. A failed login puts the previous sign-in back, and
     * that one may have been renewed while the login ran.
     */
    internal fun newestTokens(token: String, known: SessionTokens?): SessionTokens? = synchronized(lock) {
        lastRenewal?.takeIf { it.first == token }?.second ?: known
    }

    /** Whether the sign-in [token] still has a refresh token the server has not refused. */
    internal fun canRenew(token: String): Boolean =
        scope?.takeIf { it.token == token }?.tokens?.refreshToken != null

    /** The sign-in whose bearer the server saw on the request behind [response], if any. */
    internal fun scopeSentWith(response: Response): Scope? =
        response.networkResponse?.request?.tag(InjectedAuth::class.java)?.scope

    internal fun restorePoint(): () -> Unit {
        val captured = scope
        return {
            synchronized(lock) {
                scope = captured?.let { it.copy(tokens = newestTokens(it.token, it.tokens)) }
            }
        }
    }

    fun hasToken(): Boolean = scope != null

    fun hasTokenFor(serverUrl: String): Boolean =
        scope?.origin?.let { it == ServerOrigin.parse(serverUrl) } == true

    internal fun matches(token: String, serverUrl: String): Boolean =
        scope?.let { it.token == token && it.origin == ServerOrigin.parse(serverUrl) } == true

    override fun intercept(chain: Interceptor.Chain): Response {
        var request = chain.request()
        val current = scope
        val origin = ServerOrigin.from(request.url)
        val onlyFor = request.tag(OnlyForSession::class.java)
        if (onlyFor != null && onlyFor.token != current?.token) {
            throw IOException("The sign in changed while this request waited")
        }
        val injected = request.tag(InjectedAuth::class.java)
        if (injected != null) {
            val builder = request.newBuilder().tag(InjectedAuth::class.java, null)
            // Remove only our own stale header. An explicit caller replacement
            // keeps its original contract and is never overwritten.
            if (request.header("Authorization") == "Bearer ${injected.scope.bearer}" &&
                (injected.scope != current || injected.scope.origin != origin)) {
                builder.removeHeader("Authorization")
            }
            request = builder.build()
        }
        if (request.header("Authorization").isNullOrBlank() && current?.origin == origin) {
            request = request.newBuilder()
                .header("Authorization", "Bearer ${current.bearer}")
                .tag(InjectedAuth::class.java, InjectedAuth(current))
                .build()
        } else if (injected != null && injected.scope == current && current.origin == origin &&
            request.header("Authorization") == "Bearer ${current.bearer}") {
            request = request.newBuilder().tag(InjectedAuth::class.java, injected).build()
        }
        return chain.proceed(request)
    }
}
