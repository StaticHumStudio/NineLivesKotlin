package com.ninelivesaudio.app.data.remote

import android.os.SystemClock
import android.util.Log
import com.ninelivesaudio.app.data.remote.dto.LoginResponse
import com.ninelivesaudio.app.service.SettingsManager
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** What came of asking for a new access token. */
internal enum class RenewalOutcome {
    /** The session has a new bearer. Send the request again. */
    RENEWED,

    /** The session cannot be renewed any more. The 401 stands. */
    ENDED,

    /** No verdict: offline, a server error, a proxy's page. The session is kept. */
    UNAVAILABLE,

    /** A sign-out or another sign-in replaced the session. */
    SUPERSEDED,

    /** The refused bearer was fresh, so expiry is not why it was refused. */
    NOT_EXPIRED,
}

/**
 * Gets new access tokens for a password sign-in on Audiobookshelf 2.26 and
 * later, whose access tokens run out within hours.
 *
 * A refresh token works once, so there is one request at a time, on this
 * class's own thread: everyone whose request was refused waits for the same
 * answer, and a cancelled cover or a closed screen cannot cancel it halfway.
 * The new pair is written to disk before anything uses it. Only the server's
 * own 401 ends a session, everything else leaves it for the next try.
 */
@Singleton
class SessionRefresher internal constructor(
    private val auth: AuthInterceptor,
    private val store: SessionTokenStore,
    private val wallClockMs: () -> Long,
    private val elapsedMs: () -> Long,
) {
    @Inject constructor(auth: AuthInterceptor, settingsManager: SettingsManager) :
        this(auth, settingsManager, { System.currentTimeMillis() }, { SystemClock.elapsedRealtime() })

    private class Flight(val session: String, val task: FutureTask<RenewalOutcome>)
    private class Renewal(val bearer: String, val atMs: Long, val lifetimeMs: Long)

    private val json = Json { ignoreUnknownKeys = true; isLenient = true; coerceInputValues = true }
    private val thread = ThreadPoolExecutor(1, 1, 10, TimeUnit.SECONDS, LinkedBlockingQueue()) { work ->
        Thread(work, "session-refresh").apply { isDaemon = true }
    }.apply { allowCoreThreadTimeOut(true) }

    @Volatile private var client: OkHttpClient? = null

    private val lock = Any()
    private var flight: Flight? = null
    private var pausedSession: String? = null
    private var pausedUntilMs = 0L
    private var lastRenewal: Renewal? = null

    // A pair the server issued that did not reach the disk. It is saved
    // before the server is asked again, since the stored one is spent. Only
    // touched on [thread].
    private var unsaved: Pair<String, SessionTokens>? = null

    /**
     * Uses [appClient]'s certificate setup and connections, and none of its
     * interceptors, so no request here can start a renewal of its own or be
     * logged. Redirects are not followed: the refresh token only ever goes to
     * the address it was issued for.
     */
    internal fun attach(appClient: OkHttpClient) {
        client = appClient.newBuilder()
            .apply {
                interceptors().clear()
                networkInterceptors().clear()
            }
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(10, TimeUnit.SECONDS)
            // The answer carries the user's whole progress list, which a slow
            // server takes a while to put together.
            .readTimeout(30, TimeUnit.SECONDS)
            .callTimeout(45, TimeUnit.SECONDS)
            .build()
    }

    /** Whether [scope]'s access token is about to run out, so renewing first saves a refused request. */
    internal fun isRenewalDue(scope: AuthInterceptor.Scope): Boolean {
        val tokens = scope.tokens ?: return false
        if (tokens.refreshToken == null || tokens.expiresAtMs <= 0L) return false
        val early = minOf(RENEW_EARLY_MS, tokens.lifetimeMs / 5)
        return wallClockMs() >= tokens.expiresAtMs - early
    }

    /**
     * Renews the session whose bearer [used] was refused or is about to run
     * out. Blocks until there is an answer, or [isCanceled].
     */
    internal fun renew(used: AuthInterceptor.Scope, isCanceled: () -> Boolean): RenewalOutcome {
        val waitFor = synchronized(lock) {
            val current = auth.currentScope
            if (current == null || current.token != used.token || current.origin != used.origin) {
                return RenewalOutcome.SUPERSEDED
            }
            if (current.bearer != used.bearer) return RenewalOutcome.RENEWED
            if (current.tokens?.refreshToken == null) return RenewalOutcome.ENDED
            flight?.takeIf { it.session == used.token } ?: run {
                val now = elapsedMs()
                val last = lastRenewal
                if (last != null && last.bearer == used.bearer && now - last.atMs < freshFor(last.lifetimeMs)) {
                    return RenewalOutcome.NOT_EXPIRED
                }
                if (pausedSession == used.token && now < pausedUntilMs) return RenewalOutcome.UNAVAILABLE
                Flight(used.token, FutureTask { runRenewal(current) }).also {
                    flight = it
                    thread.execute(it.task)
                }
            }
        }
        while (true) {
            try {
                return waitFor.task.get(CANCEL_CHECK_MS, TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                if (isCanceled()) throw IOException("Canceled")
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw InterruptedIOException("interrupted")
            }
        }
    }

    /**
     * Ends [scope]'s session on its server. Best effort, after the phone has
     * already signed out. A renewal still running finishes first, so it is the
     * newest refresh token that gets retired.
     */
    internal fun endServerSession(scope: AuthInterceptor.Scope) {
        if (scope.tokens?.refreshToken == null) return
        thread.execute {
            try {
                val refreshToken = unsaved?.takeIf { it.first == scope.token }?.second?.refreshToken
                    ?: auth.newestTokens(scope.token, scope.tokens)?.refreshToken
                val url = scope.serverRoute("logout")
                if (refreshToken != null && url != null) {
                    client?.newBuilder()?.callTimeout(10, TimeUnit.SECONDS)?.build()
                        ?.newCall(refreshTokenRequest(url, refreshToken))?.execute()?.close()
                }
            } catch (e: Exception) {
                Log.w(TAG, "endServerSession: ${e.javaClass.simpleName}")
            }
        }
    }

    private fun runRenewal(scope: AuthInterceptor.Scope): RenewalOutcome {
        var pauseMs = RETRY_PAUSE_MS
        val outcome = try {
            renewOnThread(scope) { pauseMs = it }
        } catch (e: Exception) {
            // The class only. Messages can quote a header.
            Log.w(TAG, "renew: ${e.javaClass.simpleName}")
            RenewalOutcome.UNAVAILABLE
        }
        synchronized(lock) {
            flight = null
            if (outcome == RenewalOutcome.UNAVAILABLE) {
                pausedSession = scope.token
                pausedUntilMs = elapsedMs() + pauseMs
            }
        }
        return outcome
    }

    private fun renewOnThread(scope: AuthInterceptor.Scope, pauseFor: (Long) -> Unit): RenewalOutcome {
        unsaved?.let { (session, tokens) ->
            if (session == scope.token) return adopt(scope, tokens)
            unsaved = null
        }
        val tokens = scope.tokens ?: return RenewalOutcome.ENDED
        val refreshToken = tokens.refreshToken ?: return RenewalOutcome.ENDED
        val url = scope.serverRoute("auth/refresh") ?: return RenewalOutcome.UNAVAILABLE
        val http = client ?: return RenewalOutcome.UNAVAILABLE

        val requestedAtMs = wallClockMs()
        http.newCall(refreshTokenRequest(url, refreshToken)).execute().use { response ->
            if (response.isSuccessful) {
                val renewed = json.decodeFromString<LoginResponse>(response.body?.string().orEmpty())
                    .user?.sessionTokens(requestedAtMs)
                if (renewed?.refreshToken == null) return RenewalOutcome.UNAVAILABLE
                return adopt(scope, renewed)
            }
            if (response.code == 429) {
                val askedMs = response.header("Retry-After")?.trim()?.toLongOrNull()?.times(1000)
                pauseFor((askedMs ?: RATE_LIMIT_PAUSE_MS).coerceIn(RETRY_PAUSE_MS, MAX_PAUSE_MS))
            }
            // Audiobookshelf says why in JSON. A 401 page is a proxy's own
            // sign-in in front of the server, and no verdict on this session.
            if (response.code != 401 || !isAudiobookshelfRefusal(response.body?.string().orEmpty())) {
                return RenewalOutcome.UNAVAILABLE
            }
        }

        Log.i(TAG, "renew: the server refused the refresh token")
        val legacyToken = tokens.legacyToken
        val left = if (legacyToken != null) {
            SessionTokens(accessToken = legacyToken, refreshToken = null)
        } else {
            tokens.copy(refreshToken = null)
        }
        // Nothing is lost if this write fails. The next start asks the server
        // again and gets the same refusal.
        val current = try {
            runBlocking { store.saveRenewedTokens(scope.token, left) }
        } catch (e: Exception) {
            Log.w(TAG, "renew: ${e.javaClass.simpleName}")
            true
        }
        auth.setRenewedTokens(scope.token, left)
        return when {
            !current -> RenewalOutcome.SUPERSEDED
            legacyToken != null -> RenewalOutcome.RENEWED
            else -> RenewalOutcome.ENDED
        }
    }

    /** Disk first, then use. A failed write throws and is tried again before the next refresh. */
    private fun adopt(scope: AuthInterceptor.Scope, renewed: SessionTokens): RenewalOutcome {
        unsaved = scope.token to renewed
        val current = runBlocking { store.saveRenewedTokens(scope.token, renewed) }
        unsaved = null
        synchronized(lock) {
            lastRenewal = Renewal(renewed.accessToken, elapsedMs(), renewed.lifetimeMs)
            // Also when another sign-in is stored by now: if that one fails and
            // this one is put back, it has to come back with these tokens.
            auth.setRenewedTokens(scope.token, renewed)
        }
        return if (current) RenewalOutcome.RENEWED else RenewalOutcome.SUPERSEDED
    }

    private fun isAudiobookshelfRefusal(body: String): Boolean = try {
        ((Json.parseToJsonElement(body) as? JsonObject)?.get("error") as? JsonPrimitive)?.isString == true
    } catch (_: Exception) {
        false
    }

    /** [path] on the server the session was made on, base path included. */
    private fun AuthInterceptor.Scope.serverRoute(path: String): HttpUrl? =
        validatedServerBaseUrl(serverUrl)?.newBuilder()?.addPathSegments(path)?.build()

    private fun refreshTokenRequest(url: HttpUrl, refreshToken: String): Request =
        Request.Builder().url(url).header("x-refresh-token", refreshToken).post("".toRequestBody()).build()

    private fun freshFor(lifetimeMs: Long): Long =
        if (lifetimeMs > 0) minOf(FRESH_TOKEN_MS, lifetimeMs / 2) else FRESH_TOKEN_MS

    private companion object {
        const val TAG = "SessionRefresher"
        const val RENEW_EARLY_MS = 2 * 60_000L
        const val CANCEL_CHECK_MS = 250L

        /** After a try with no verdict, so a screen of covers does not queue up a try each. */
        const val RETRY_PAUSE_MS = 5_000L
        const val RATE_LIMIT_PAUSE_MS = 60_000L
        const val MAX_PAUSE_MS = 10 * 60_000L

        /**
         * A bearer this new was not refused for its age. Something else said
         * 401 (a proxy, usually), and another one would be refused as well.
         */
        const val FRESH_TOKEN_MS = 5 * 60_000L
    }
}
