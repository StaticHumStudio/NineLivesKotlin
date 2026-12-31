package com.ninelivesaudio.app.data.remote

import android.os.SystemClock
import android.util.Log
import com.ninelivesaudio.app.data.remote.dto.LoginResponse
import com.ninelivesaudio.app.service.SettingsManager
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.FutureTask
import java.util.concurrent.ScheduledThreadPoolExecutor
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
 * The new pair is written to disk before anything uses it, unless the disk
 * will not take it. Only the server's own 401 ends a session, everything else
 * leaves it for the next try.
 */
@Singleton
class SessionRefresher internal constructor(
    private val auth: AuthInterceptor,
    private val store: SessionTokenStore,
    private val wallClockMs: () -> Long,
    private val elapsedMs: () -> Long,
    private val confirmRefusalAfterMs: Long = 1_500L,
    private val firstSaveRetryMs: Long = 5_000L,
) {
    @Inject constructor(auth: AuthInterceptor, settingsManager: SettingsManager) :
        this(auth, settingsManager, { System.currentTimeMillis() }, { SystemClock.elapsedRealtime() })

    private class Flight(val session: String, val task: FutureTask<RenewalOutcome>)
    private class Renewal(val bearer: String, val atMs: Long, val lifetimeMs: Long)

    private val json = Json { ignoreUnknownKeys = true; isLenient = true; coerceInputValues = true }
    private val thread = ScheduledThreadPoolExecutor(1) { work ->
        Thread(work, "session-refresh").apply { isDaemon = true }
    }.apply {
        setKeepAliveTime(10, TimeUnit.SECONDS)
        allowCoreThreadTimeOut(true)
    }

    @Volatile private var client: OkHttpClient? = null

    private val lock = Any()
    private var flight: Flight? = null
    private var pausedSession: String? = null
    private var pausedUntilMs = 0L
    private var pausedAtLeastUntilMs = 0L
    // The access token the server has refused while no new one could be had.
    private var spentBearer: String? = null
    private var lastRenewal: Renewal? = null

    // Tokens in use that did not reach the disk yet. What is stored there is
    // spent, so the write is tried until it lands. Only touched on [thread].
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

    /** Whether [scope]'s access token is spent or about to run out, so renewing first saves a refused request. */
    internal fun isRenewalDue(scope: AuthInterceptor.Scope): Boolean {
        val tokens = scope.tokens ?: return false
        if (tokens.refreshToken == null) return false
        if (isSpent(scope)) return true
        if (tokens.expiresAtMs <= 0L) return false
        val early = minOf(RENEW_EARLY_MS, tokens.lifetimeMs / 5)
        return wallClockMs() >= tokens.expiresAtMs - early
    }

    /** Whether [scope]'s access token has run out, or was refused with no new one to be had. */
    internal fun isSpent(scope: AuthInterceptor.Scope): Boolean {
        val expiresAtMs = scope.tokens?.expiresAtMs ?: 0L
        return (expiresAtMs > 0L && wallClockMs() >= expiresAtMs) || synchronized(lock) { spentBearer == scope.bearer }
    }

    internal fun markSpent(scope: AuthInterceptor.Scope) = synchronized(lock) { spentBearer = scope.bearer }

    /** The legacy token does not carry [scope] any more, so a renewal is wanted again soon. */
    internal fun legacyTokenRefused(scope: AuthInterceptor.Scope) = synchronized(lock) {
        if (pausedSession == scope.token) {
            pausedUntilMs = maxOf(pausedAtLeastUntilMs, minOf(pausedUntilMs, elapsedMs() + RETRY_PAUSE_MS))
        }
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
                val refreshToken = auth.newestTokens(scope.token, scope.tokens)?.refreshToken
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
        var askedPauseMs = 0L
        val outcome = try {
            renewOnThread(scope) { askedPauseMs = it }
        } catch (e: Exception) {
            // The class only. Messages can quote a header.
            Log.w(TAG, "renew: ${e.javaClass.simpleName}")
            RenewalOutcome.UNAVAILABLE
        }
        synchronized(lock) {
            flight = null
            if (outcome == RenewalOutcome.UNAVAILABLE) {
                val pauseMs = if (scope.tokens?.legacyToken != null) LEGACY_CARRIES_PAUSE_MS else RETRY_PAUSE_MS
                pausedSession = scope.token
                pausedAtLeastUntilMs = elapsedMs() + askedPauseMs
                pausedUntilMs = elapsedMs() + maxOf(pauseMs, askedPauseMs)
            }
        }
        return outcome
    }

    /** What the server said to one refresh token. */
    private sealed interface Answer {
        class Renewed(val tokens: SessionTokens) : Answer
        data object Refused : Answer
        data object NoVerdict : Answer
    }

    private fun renewOnThread(scope: AuthInterceptor.Scope, pauseFor: (Long) -> Unit): RenewalOutcome {
        val tokens = scope.tokens ?: return RenewalOutcome.ENDED
        val refreshToken = tokens.refreshToken ?: return RenewalOutcome.ENDED
        val legacyToken = tokens.legacyToken

        var answer = ask(scope, refreshToken, pauseFor)
        if (answer == Answer.Refused) {
            // The server gives this same answer when something inside its
            // refresh route fails. Without a legacy token nothing is left to
            // sign in with after it, and with one the sign-in ends when the
            // server moves to 3.0. So a refusal counts once it is repeated.
            Thread.sleep(confirmRefusalAfterMs)
            if (auth.currentScope?.token != scope.token) return RenewalOutcome.SUPERSEDED
            answer = ask(scope, refreshToken, pauseFor)
        }
        return when (answer) {
            is Answer.Renewed -> if (adopt(scope, answer.tokens)) RenewalOutcome.RENEWED else RenewalOutcome.SUPERSEDED
            Answer.NoVerdict -> RenewalOutcome.UNAVAILABLE
            Answer.Refused -> {
                Log.i(TAG, "renew: the server refused the refresh token")
                val left = if (legacyToken != null) {
                    SessionTokens(accessToken = legacyToken, refreshToken = null)
                } else {
                    tokens.copy(refreshToken = null)
                }
                when {
                    !adopt(scope, left) -> RenewalOutcome.SUPERSEDED
                    legacyToken != null -> RenewalOutcome.RENEWED
                    else -> RenewalOutcome.ENDED
                }
            }
        }
    }

    private fun ask(scope: AuthInterceptor.Scope, refreshToken: String, pauseFor: (Long) -> Unit): Answer {
        val url = scope.serverRoute("auth/refresh") ?: return Answer.NoVerdict
        val http = client ?: return Answer.NoVerdict
        val requestedAtMs = wallClockMs()
        return http.newCall(refreshTokenRequest(url, refreshToken)).execute().use { response ->
            when {
                response.isSuccessful -> {
                    json.decodeFromString<LoginResponse>(response.body?.string().orEmpty())
                        .user?.sessionTokens(requestedAtMs)
                        ?.takeIf { it.refreshToken != null }
                        ?.let(Answer::Renewed)
                        ?: Answer.NoVerdict
                }
                response.code == 429 -> {
                    val askedMs = response.header("Retry-After")?.trim()?.toLongOrNull()?.times(1000)
                    pauseFor((askedMs ?: RATE_LIMIT_PAUSE_MS).coerceIn(RETRY_PAUSE_MS, MAX_PAUSE_MS))
                    Answer.NoVerdict
                }
                // Audiobookshelf says why in JSON. A 401 page is a proxy's own
                // sign-in in front of the server, and no verdict on this session.
                response.code == 401 && isAudiobookshelfRefusal(response.body?.string().orEmpty()) -> Answer.Refused
                else -> Answer.NoVerdict
            }
        }
    }

    /**
     * Stores [tokens], then puts them in use. They are used even when the
     * write fails (full storage): the server has spent the stored ones, so
     * holding these back would only cut the user off. False when [scope] is
     * not the stored sign-in any more.
     */
    private fun adopt(scope: AuthInterceptor.Scope, tokens: SessionTokens): Boolean {
        auth.noteRenewedTokens(scope.token, tokens)
        unsaved = scope.token to tokens
        val current = saveUnsaved(firstSaveRetryMs)
        synchronized(lock) {
            if (tokens.refreshToken != null) {
                lastRenewal = Renewal(tokens.accessToken, elapsedMs(), tokens.lifetimeMs)
            }
            // Also when another sign-in is stored by now: if that one fails and
            // this one is put back, it has to come back with these tokens.
            auth.setRenewedTokens(scope.token, tokens)
        }
        return current
    }

    /**
     * Writes [unsaved] to disk, and tries again later if that fails. False
     * only when its sign-in is no longer the stored one, which drops it.
     */
    private fun saveUnsaved(retryInMs: Long): Boolean {
        val (session, tokens) = unsaved ?: return true
        val current = try {
            runBlocking { store.saveRenewedTokens(session, tokens) }
        } catch (e: Exception) {
            Log.w(TAG, "save: ${e.javaClass.simpleName}, trying again")
            thread.schedule({
                // A newer pair has a retry of its own.
                if (unsaved?.second === tokens) saveUnsaved(minOf(retryInMs * 2, MAX_SAVE_RETRY_MS))
            }, retryInMs, TimeUnit.MILLISECONDS)
            return true
        }
        unsaved = null
        return current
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

        /** The legacy token carries the session meanwhile, so there is no hurry. */
        const val LEGACY_CARRIES_PAUSE_MS = 10 * 60_000L
        const val MAX_SAVE_RETRY_MS = 5 * 60_000L
        const val RATE_LIMIT_PAUSE_MS = 60_000L
        const val MAX_PAUSE_MS = 10 * 60_000L

        /**
         * A bearer this new was not refused for its age. Something else said
         * 401 (a proxy, usually), and another one would be refused as well.
         */
        const val FRESH_TOKEN_MS = 5 * 60_000L
    }
}
