package com.ninelivesaudio.app.data.remote

import java.io.IOException
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response

/**
 * Keeps a password sign-in going past its access token's lifetime, for every
 * request of the app: the API, streams, covers and downloads all use the one
 * client this sits in. Renews just before the token runs out, or on a 401, and
 * then sends the request once more.
 *
 * It steps aside for API keys and for the never expiring tokens of older
 * servers, which have nothing to renew. It sits after the interceptors that
 * settle the final address and before the one that adds the bearer.
 */
internal class SessionRefreshInterceptor(
    private val auth: AuthInterceptor,
    private val refresher: SessionRefresher,
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val original = chain.request()
        val scope = auth.currentScope
        if (scope?.tokens?.refreshToken == null ||
            scope.origin != ServerOrigin.from(original.url) ||
            !original.header("Authorization").isNullOrBlank() ||
            answers401OnItsOwnTerms(original.url)
        ) return chain.proceed(original)

        val isCanceled = { chain.call().isCanceled() }
        val request = original.onlyFor(scope)

        if (refresher.isRenewalDue(scope)) {
            val outcome = refresher.renew(scope, isCanceled)
            // With no answer the old token goes out anyway while it may still
            // have a minute left.
            if (outcome == RenewalOutcome.UNAVAILABLE && scope.tokens.legacyToken != null && refresher.isSpent(scope)) {
                return proceedWithLegacyToken(chain, original, scope)
            }
        }

        val response = chain.proceed(request)
        if (response.code != 401) return response
        val refused = auth.scopeSentWith(response) ?: return response
        val outcome = try {
            refresher.renew(refused, isCanceled)
        } catch (e: IOException) {
            response.close()
            throw e
        }
        return when (outcome) {
            RenewalOutcome.RENEWED -> {
                response.close()
                chain.proceed(request)
            }
            RenewalOutcome.UNAVAILABLE -> {
                response.close()
                if (refused.tokens?.legacyToken == null) throw noVerdict()
                refresher.markSpent(refused)
                proceedWithLegacyToken(chain, original, refused)
            }
            RenewalOutcome.ENDED, RenewalOutcome.SUPERSEDED, RenewalOutcome.NOT_EXPIRED -> response
        }
    }

    /**
     * A 2.x server whose refresh route is out of reach (a proxy that only lets
     * /api through, or a server rolled back to before 2.26) still takes the
     * token that never expires. The refresh token stays for later.
     */
    private fun proceedWithLegacyToken(chain: Interceptor.Chain, original: Request, scope: AuthInterceptor.Scope): Response {
        val response = chain.proceed(original.onlyFor(scope, withLegacyToken = true))
        if (response.code != 401 || auth.scopeSentWith(response) == null) return response
        response.close()
        refresher.legacyTokenRefused(scope)
        throw noVerdict()
    }

    /**
     * Waiting for a renewal can outlive the sign-in. One account's progress
     * must not then be sent with the next account's bearer. A caller that
     * named its sign-in keeps that one.
     */
    private fun Request.onlyFor(scope: AuthInterceptor.Scope, withLegacyToken: Boolean = false): Request =
        newBuilder()
            .tag(
                AuthInterceptor.OnlyForSession::class.java,
                AuthInterceptor.OnlyForSession(tag(AuthInterceptor.OnlyForSession::class.java)?.token ?: scope.token, withLegacyToken),
            )
            .build()

    /** Thrown instead of handing back the 401: callers must not read a refusal of the user. */
    private fun noVerdict() = IOException("Could not renew the sign in")

    /** A wrong password is a 401 too, and /ping needs no sign-in at all. */
    private fun answers401OnItsOwnTerms(url: HttpUrl): Boolean =
        url.encodedPath.endsWith("/login") || url.encodedPath.endsWith("/ping")
}
