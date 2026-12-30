package com.ninelivesaudio.app.data.remote

import java.io.IOException
import okhttp3.HttpUrl
import okhttp3.Interceptor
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

        // The wait below can outlive the sign-in. One account's progress must
        // not then be sent with the next account's bearer.
        val request = original.newBuilder()
            .tag(AuthInterceptor.OnlyForSession::class.java, AuthInterceptor.OnlyForSession(scope.token))
            .build()
        val isCanceled = { chain.call().isCanceled() }

        // With no answer the old token goes out anyway. It may have a minute left.
        if (refresher.isRenewalDue(scope)) refresher.renew(scope, isCanceled)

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
            // Not a refusal of the user, so callers must not read one.
            RenewalOutcome.UNAVAILABLE -> {
                response.close()
                throw IOException("Could not renew the sign in")
            }
            RenewalOutcome.ENDED, RenewalOutcome.SUPERSEDED, RenewalOutcome.NOT_EXPIRED -> response
        }
    }

    /** A wrong password is a 401 too, and /ping needs no sign-in at all. */
    private fun answers401OnItsOwnTerms(url: HttpUrl): Boolean =
        url.encodedPath.endsWith("/login") || url.encodedPath.endsWith("/ping")
}
