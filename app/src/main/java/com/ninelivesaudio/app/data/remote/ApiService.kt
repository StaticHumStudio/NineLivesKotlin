package com.ninelivesaudio.app.data.remote

import android.net.Uri
import android.util.Log
import com.ninelivesaudio.app.data.remote.dto.*
import com.ninelivesaudio.app.domain.model.*
import com.ninelivesaudio.app.service.SettingsManager
import com.ninelivesaudio.app.service.keepingLatestListenerChoices
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration.Companion.seconds

/**
 * Outcome of validating an auth token against the server.
 *
 * The distinction between [INVALID] and [UNREACHABLE] is load-bearing: only
 * [INVALID] (the server actively rejected the credentials) is a reason to log
 * the user out. [UNREACHABLE] means we could not get a verdict (offline, server
 * down, no server URL yet) and the stored token must be preserved.
 */
enum class TokenValidationResult { VALID, INVALID, UNREACHABLE }

/**
 * Outcome of an explicit username/password login attempt.
 *
 * The distinction between [REJECTED] and [UNREACHABLE] is load-bearing the
 * same way it is for [TokenValidationResult]: only [REJECTED] (the server
 * actively rejected the credentials) is a real login failure. [UNREACHABLE]
 * means no verdict was reached, and retained-session repair may still apply.
 */
enum class CredentialLoginResult { SUCCESS, REJECTED, UNREACHABLE }

/**
 * One book's progress as the server holds it. [Missing] (the account has no
 * progress for the book) and [Unavailable] (no answer) must stay apart: only
 * an answer may move the phone's spot.
 */
sealed interface ServerProgressRead {
    data class Found(val progress: UserProgress) : ServerProgressRead

    /** HTTP 404. */
    data object Missing : ServerProgressRead

    /** Any other failure, including an exception. */
    data object Unavailable : ServerProgressRead
}

/** Turn one book's progress reply into a [ServerProgressRead]. */
internal suspend fun readServerProgress(
    fetch: suspend () -> retrofit2.Response<ApiUserProgress>,
    normalizeProgress: (Double) -> Double,
): ServerProgressRead = try {
    val response = fetch()
    val body = response.body()
    when {
        response.code() == 404 -> ServerProgressRead.Missing
        !response.isSuccessful || body == null -> ServerProgressRead.Unavailable
        else -> ServerProgressRead.Found(
            UserProgress(
                libraryItemId = body.libraryItemId,
                currentTime = body.currentTime.seconds,
                progress = normalizeProgress(body.progress),
                isFinished = body.isFinished,
                lastUpdate = if (body.lastUpdate > 0) body.lastUpdate else null,
            ),
        )
    }
} catch (cancellation: CancellationException) {
    throw cancellation
} catch (_: Exception) {
    ServerProgressRead.Unavailable
}

/** What the server did with one delivery of offline sessions. */
sealed interface LocalSessionSync {
    /**
     * Every session landed. [progressSynced] holds, per session in the order
     * sent, whether the server also moved the book's progress to it (false
     * when its own progress was newer).
     */
    data class Delivered(val progressSynced: List<Boolean>) : LocalSessionSync

    /** The server no longer has the book. */
    data object ItemGone : LocalSessionSync

    /**
     * The server has the book and will not take listening for it from this
     * user, who lost access to it. Access can come back, so the listening is
     * kept. A refusal for a reason not known here counts as this one.
     */
    data object Refused : LocalSessionSync

    /**
     * The sessions at [indexes], in the order sent, exist on the server under
     * another user. That never changes, so under these ids they never land.
     * The others landed.
     */
    data class OwnedByAnother(val indexes: Set<Int>) : LocalSessionSync

    /** No answer, or one that cannot be read. Try again later. */
    data object Unavailable : LocalSessionSync
}

/**
 * Read the server's per session results. An answer that does not account for
 * every session sent is no answer. Audiobookshelf fails a session with no
 * status code when the book or its library is gone, and a delivery carries
 * one book, so all sessions failing that way means the book is gone. A failure
 * with a status code (403) is about the user, and says nothing of the kind.
 * Its text is all that tells lost access from another user's session id.
 */
internal fun localSessionSyncOutcome(sent: Int, results: List<LocalSessionResult>?): LocalSessionSync = when {
    results == null || results.size != sent || sent == 0 -> LocalSessionSync.Unavailable
    results.all { it.success } -> LocalSessionSync.Delivered(results.map { it.progressSynced })
    results.all { it.success || it.isOwnedByAnother } ->
        LocalSessionSync.OwnedByAnother(results.indices.filterNot { results[it].success }.toSet())
    results.any { !it.success && it.statusCode != null && it.statusCode != 404 } -> LocalSessionSync.Refused
    results.none { it.success } -> LocalSessionSync.ItemGone
    else -> LocalSessionSync.Unavailable
}

/** Audiobookshelf's exact answer for a session id that belongs to another user. */
private val LocalSessionResult.isOwnedByAnother: Boolean
    get() = !success && statusCode == 403 && error == "Unauthorized"

/**
 * Classifies a non-2xx login HTTP status. 4xx is the server rejecting the
 * credentials (auth-shaped codes like 401/403 included); anything else (5xx,
 * unexpected codes) is a transient inability to reach a verdict.
 */
internal fun classifyLoginHttpFailure(code: Int): CredentialLoginResult = when (code) {
    in 400..499 -> CredentialLoginResult.REJECTED
    else -> CredentialLoginResult.UNREACHABLE
}

internal data class AuthSessionIdentity(
    val generation: Long,
    val token: String,
    val serverUrl: String,
)

internal data class StoredTokenValidation(
    val session: AuthSessionIdentity,
    val result: TokenValidationResult,
)

/** Barrier for components, such as Android Auto, that can start before app initialization. */
internal class AuthReadiness {
    private val initializationMutex = Mutex()
    @Volatile private var initialized = false

    suspend fun awaitOrInitialize(initializer: suspend () -> Boolean) {
        if (initialized) return
        initializationMutex.withLock {
            if (!initialized) {
                // Latch only on a fully successful restore. A false return
                // (degraded startup: storage unavailable or token unreadable)
                // leaves the gate retryable, exactly like failure or
                // cancellation, so the next service or app request reruns the
                // whole restore once storage recovers. Latching a degraded
                // init would strand the interceptor tokenless while a valid
                // token sits in recovered storage, and the next validation
                // would 401 unauthenticated and clear that valid credential.
                initialized = initializer()
            }
        }
    }
}

/**
 * Classifies an HTTP status code from a token-validation endpoint.
 * 2xx means the server accepted the token, 401/403 means it rejected it, and
 * anything else (5xx, unexpected codes) is treated as a transient inability to
 * reach a verdict rather than an auth failure.
 */
internal fun classifyValidationStatus(code: Int): TokenValidationResult = when {
    code in 200..299 -> TokenValidationResult.VALID
    code == 401 || code == 403 -> TokenValidationResult.INVALID
    else -> TokenValidationResult.UNREACHABLE
}

/** Stored-token validation must wait for secure storage restoration. */
internal fun validationNeedsStoredAuth(tokenOverride: String?): Boolean = tokenOverride == null

internal fun authSessionMatches(
    expected: AuthSessionIdentity,
    current: AuthSessionIdentity?,
): Boolean = expected == current

/** Runtime auth and cache identity must change before fallible secure storage. */
internal suspend fun applyAuthTokenMutation(
    updateRuntimeAuth: () -> Unit,
    recordMutation: () -> Unit,
    persistSecureStorage: suspend () -> Unit,
) {
    updateRuntimeAuth()
    recordMutation()
    persistSecureStorage()
}

/**
 * Restores settings (and the auth generation) after a password login attempt
 * that did not succeed, mirroring [rollbackFailedTokenLogin]'s intent for the
 * password flow: a failed attempt against a new URL must not leave settings
 * pointing at the new, never-authenticated server — that would later validate
 * the OLD token against the NEW server, and a 401 there would wipe a token
 * still valid for the original server.
 *
 * Wrapped so a rollback failure (e.g. the encrypted store itself is
 * unavailable) never clobbers the real error the caller is about to surface.
 */
internal suspend fun rollbackFailedPasswordLogin(
    restoreSettings: suspend () -> Unit,
    recordMutation: () -> Unit,
    onRollbackFailure: (Throwable) -> Unit = {},
    restoreRuntimeAuth: () -> Unit = {},
) {
    runCatching {
        restoreRuntimeAuth()
        restoreSettings()
        recordMutation()
    }.onFailure(onRollbackFailure)
}

internal suspend fun rollbackFailedTokenLogin(
    previousToken: String?,
    attemptedToken: String,
    readStoredToken: suspend () -> String?,
    replaceStoredToken: suspend (expected: String, replacement: String?) -> Unit,
    restorePreviousSettings: suspend () -> Unit = {},
    restoreRuntimeAuth: (String?) -> Unit,
    recordMutation: () -> Unit,
): Boolean {
    val storedToken = readStoredToken()
    if (storedToken != attemptedToken && storedToken != previousToken) return false
    restoreRuntimeAuth(previousToken)
    recordMutation()
    try {
        restorePreviousSettings()
    } finally {
        // Settings that will not save must not leave the attempted token stored.
        if (storedToken == attemptedToken) replaceStoredToken(attemptedToken, previousToken)
    }
    return true
}

/**
 * High-level API service that wraps Retrofit calls with error handling and
 * maps API DTOs to domain models. Ports the C# AudioBookshelfApiService logic.
 */
@Singleton
class ApiService @Inject constructor(
    private val api: AudiobookshelfApi,
    private val authInterceptor: AuthInterceptor,
    private val settingsManager: SettingsManager,
    private val sessionRefresher: SessionRefresher = SessionRefresher(authInterceptor, settingsManager),
) {
    companion object {
        private const val TAG = "ApiService"
        private const val TOKEN_VALIDATION_DEBOUNCE_MS = 15_000L
        // A runaway guard, not a product limit: 1000 pages of 100 is far past
        // any real library, so a normal shelf never reaches it.
        private const val LIBRARY_ITEMS_PAGE_CAP = 1000
        private const val LISTENING_SESSIONS_PAGE_SIZE = 50
        private const val SORT_ADDED_AT = "addedAt"
    }

    var lastError: String? = null
        private set

    private val tokenValidationMutex = Mutex()
    private val authMutationMutex = Mutex()
    private val authReadiness = AuthReadiness()
    @Volatile private var authGeneration: Long = 0L
    @Volatile private var lastValidatedSession: AuthSessionIdentity? = null
    @Volatile private var lastValidationAtMs: Long = 0L
    @Volatile private var lastValidationResult: TokenValidationResult? = null

    val isAuthenticated: Boolean
        get() = authInterceptor.hasTokenFor(settingsManager.currentSettings.serverUrl) &&
            validatedServerBaseUrl(settingsManager.currentSettings.serverUrl) != null

    // ─── Auth ────────────────────────────────────────────────────────────

    suspend fun login(serverUrl: String, username: String, password: String): CredentialLoginResult {
        return withContext(Dispatchers.IO) {
            authMutationMutex.withLock {
                // Snapshot so a failed attempt can restore the PREVIOUS server/
                // username instead of leaving settings pointing at the new,
                // never-authenticated server. Without this, validateRetainedSession
                // would validate the old token against the new server and a 401
                // there would wipe a token still valid for the original server.
                val previousSettings = settingsManager.currentSettings
                val restorePreviousAuth = authInterceptor.restorePoint()
                var previousToken: String? = null
                var previousTokens: SessionTokens? = null
                var previousUserId: String? = null
                var previousVerified = true
                var previousTokenServerUrl = previousSettings.serverUrl
                var attemptedToken: String? = null
                suspend fun restorePreviousSettings() {
                    settingsManager.updateSettings { keepingLatestListenerChoices(previousSettings, it) }
                    attemptedToken?.let {
                        settingsManager.replaceAuthTokenIfCurrent(
                            expected = it,
                            replacement = previousToken,
                            replacementServerUrl = previousTokenServerUrl,
                            replacementUserId = previousUserId,
                            replacementVerified = previousVerified,
                            replacementTokens = { newestTokens(previousToken, previousTokens) },
                        )
                    }
                }
                try {
                    previousToken = settingsManager.getAuthToken()
                    previousTokens = previousToken?.let { settingsManager.getSessionTokens(it) }
                    previousUserId = settingsManager.getAuthUserId()
                    previousVerified = previousToken?.let { settingsManager.isAuthTokenUnverified(it) } != true
                    previousToken?.let { settingsManager.persistAuthTokenServerBinding(it, previousSettings.serverUrl) }
                    previousTokenServerUrl = settingsManager.getAuthTokenServerUrl() ?: previousSettings.serverUrl
                    val normalizedUrl = normalizeServerUrl(serverUrl)
                    val normalizedUsername = username.trim()

                    // Update settings with server URL first (so Retrofit uses it)
                    settingsManager.updateSettings {
                        it.copy(serverUrl = normalizedUrl, username = normalizedUsername)
                    }
                    recordAuthMutation()

                    val requestedAtMs = System.currentTimeMillis()
                    val response = api.login(LoginRequest(normalizedUsername, password))

                    if (!response.isSuccessful) {
                        lastError = "Login failed: ${response.code()} - ${response.errorBody()?.string()}"
                        rollbackFailedPasswordLogin(
                            restoreSettings = { restorePreviousSettings() },
                            restoreRuntimeAuth = restorePreviousAuth,
                            recordMutation = { recordAuthMutation() },
                            onRollbackFailure = { e ->
                                Log.e(TAG, "login: Failed to roll back settings after a rejected login", e)
                            },
                        )
                        return@withLock classifyLoginHttpFailure(response.code())
                    }

                    val loginResponse = response.body()
                    // 2.26 to 2.39 send both kinds of token. The renewable pair
                    // is taken, so the server moving to 3.0, which has dropped
                    // the old kind, does not sign the user out. Without a
                    // refresh token the old kind is the one that lasts.
                    val legacyToken = loginResponse?.user?.token?.trim()?.takeIf { it.isNotEmpty() }
                    val tokens = loginResponse?.user?.sessionTokens(requestedAtMs)
                        ?.takeIf { it.refreshToken != null || legacyToken == null }
                    // With renewable tokens the sign-in goes by an id of its
                    // own, because its bearer changes and it does not.
                    val token = if (tokens != null) "session-${UUID.randomUUID()}" else legacyToken

                    if (token.isNullOrEmpty()) {
                        lastError = "Server response did not contain authentication token"
                        rollbackFailedPasswordLogin(
                            restoreSettings = { restorePreviousSettings() },
                            restoreRuntimeAuth = restorePreviousAuth,
                            recordMutation = { recordAuthMutation() },
                            onRollbackFailure = { e ->
                                Log.e(TAG, "login: Failed to roll back settings after a rejected login", e)
                            },
                        )
                        return@withLock CredentialLoginResult.REJECTED
                    }

                    // Retain the prior full scope if secure persistence fails.
                    attemptedToken = token
                    applyAuthTokenMutation(
                        updateRuntimeAuth = { authInterceptor.setToken(token, normalizedUrl, tokens) },
                        recordMutation = { recordAuthMutation() },
                        persistSecureStorage = { settingsManager.saveAuthToken(token, normalizedUrl, tokens) },
                    )
                    // Unsent progress is kept per signed-in user (#118).
                    loginResponse?.user?.id?.let { settingsManager.saveAuthUserIdIfCurrent(token, it) }

                    lastError = null
                    CredentialLoginResult.SUCCESS
                } catch (e: Exception) {
                    lastError = formatConnectionError(e)
                    rollbackFailedPasswordLogin(
                        restoreSettings = { restorePreviousSettings() },
                        restoreRuntimeAuth = restorePreviousAuth,
                        recordMutation = { recordAuthMutation() },
                        onRollbackFailure = { rollbackError ->
                            Log.e(TAG, "login: Failed to roll back settings after an unreachable login", rollbackError)
                        },
                    )
                    CredentialLoginResult.UNREACHABLE
                }
            }
        }
    }

    suspend fun loginWithToken(serverUrl: String, token: String): Boolean {
        return withContext(Dispatchers.IO) {
            authMutationMutex.withLock {
                val previousSettings = settingsManager.currentSettings
                val previousToken = settingsManager.getAuthToken()
                val previousTokens = previousToken?.let { settingsManager.getSessionTokens(it) }
                val previousUserId = settingsManager.getAuthUserId()
                val previousVerified = previousToken?.let { settingsManager.isAuthTokenUnverified(it) } != true
                val restorePreviousAuth = authInterceptor.restorePoint()
                // A token kept from an earlier attempt that got no answer may
                // be the typo the user is correcting now. Only a sign-in some
                // server has accepted wins over this attempt.
                val hadWorkingSignIn = previousToken != null && previousVerified
                var attemptStored = false
                val previousTokenServerUrl = settingsManager.getAuthTokenServerUrl() ?: previousSettings.serverUrl
                val normalizedToken = token.trim()
                suspend fun putStoredTokenBack(expected: String, token: String?) {
                    val restored = settingsManager.replaceAuthTokenIfCurrent(
                        expected = expected,
                        replacement = token,
                        replacementServerUrl = previousTokenServerUrl,
                        replacementUserId = previousUserId,
                        replacementVerified = previousVerified,
                        replacementTokens = { newestTokens(token, previousTokens) },
                    )
                    check(restored) { "Auth session changed during token rollback" }
                }
                // Also when the screen that asked is gone: the attempt is on disk by then.
                suspend fun putPreviousSignInBack(): Boolean = withContext(NonCancellable) {
                    rollbackFailedTokenLogin(
                        previousToken = previousToken,
                        attemptedToken = normalizedToken,
                        readStoredToken = { settingsManager.getAuthToken() },
                        replaceStoredToken = ::putStoredTokenBack,
                        restorePreviousSettings = { settingsManager.updateSettings { keepingLatestListenerChoices(previousSettings, it) } },
                        restoreRuntimeAuth = { restorePreviousAuth() },
                        recordMutation = { recordAuthMutation() },
                    )
                }
                try {
                    previousToken?.let { settingsManager.persistAuthTokenServerBinding(it, previousSettings.serverUrl) }
                    val normalizedUrl = normalizeServerUrl(serverUrl)

                    // Set server URL so Retrofit uses it
                    settingsManager.updateSettings {
                        it.copy(serverUrl = normalizedUrl, useApiToken = true)
                    }

                    // Set token and validate it
                    applyAuthTokenMutation(
                        updateRuntimeAuth = { authInterceptor.setToken(normalizedToken, normalizedUrl) },
                        recordMutation = { recordAuthMutation() },
                        persistSecureStorage = { settingsManager.saveAuthToken(normalizedToken, normalizedUrl, verified = false) },
                    )
                    attemptStored = true

                    when (validateTokenDetailed(forceRefresh = true, tokenOverride = normalizedToken)) {
                        TokenValidationResult.VALID -> {
                            lastError = null
                            true
                        }
                        TokenValidationResult.INVALID -> {
                            // Wrapped in runCatching: an uncaught rollback failure
                            // here (e.g. the check() above) falls through to the
                            // outer catch, which re-runs rollback and replaces the
                            // real "Invalid API token" verdict with a confusing
                            // "Auth session changed during token rollback" message.
                            runCatching { putPreviousSignInBack() }.onFailure { e ->
                                Log.e(TAG, "loginWithToken: Rollback failed after an invalid token", e)
                            }
                            lastError = "Invalid API token"
                            false
                        }
                        TokenValidationResult.UNREACHABLE -> {
                            // No verdict. A working sign-in from before comes
                            // back. Without one the attempt is kept, so it
                            // works once the server is reachable.
                            val kept = hadWorkingSignIn && runCatching { putPreviousSignInBack() }
                                .onFailure { e -> Log.e(TAG, "loginWithToken: Rollback failed after no answer", e) }
                                .getOrDefault(false)
                            lastError = if (kept) {
                                "Could not reach the server to check the token. Your previous sign-in was kept."
                            } else {
                                "Could not reach server to verify the token. Check the URL and your connection, then try again."
                            }
                            false
                        }
                    }
                } catch (e: Exception) {
                    // Once the attempt is stored, only leaving the screen gets
                    // here. That is no verdict either.
                    if (hadWorkingSignIn || !attemptStored) {
                        runCatching { putPreviousSignInBack() }.exceptionOrNull()?.let(e::addSuppressed)
                    }
                    lastError = formatConnectionError(e)
                    false
                }
            }
        }
    }

    /** The previous sign-in's tokens as of now: they may have been renewed since they were read. */
    private fun newestTokens(token: String?, known: SessionTokens?): SessionTokens? =
        token?.let { authInterceptor.newestTokens(it, known) }

    private fun formatConnectionError(error: Exception): String {
        val mismatch = error.findFingerprintMismatch()
        return if (mismatch != null) {
            "Certificate fingerprint mismatch for ${mismatch.host}. " +
                "Possible MITM attack or server certificate rotation. " +
                "Review server certificate and reset trusted fingerprint if intentional."
        } else {
            "Connection failed: ${error.message}"
        }
    }

    private fun Throwable.findFingerprintMismatch(): SelfSignedCertTrustManager.CertificateFingerprintMismatchException? {
        var current: Throwable? = this
        while (current != null) {
            if (current is SelfSignedCertTrustManager.CertificateFingerprintMismatchException) {
                return current
            }
            current = current.cause
        }
        return null
    }

    suspend fun logout() {
        authMutationMutex.withLock {
            signOutLocked()
        }
    }

    /** The phone signs out first and for certain. The server hears about it when it can. */
    private suspend fun signOutLocked() {
        val ended = authInterceptor.currentScope
        applyAuthTokenMutation(
            updateRuntimeAuth = { authInterceptor.setToken(null, "") },
            recordMutation = { recordAuthMutation() },
            persistSecureStorage = { settingsManager.clearAuthToken() },
        )
        ended?.let(sessionRefresher::endServerSession)
    }

    /**
     * Validates one stable stored session. The HTTP call itself runs OUTSIDE
     * authMutationMutex — it can take 30s+ to time out, and holding the lock
     * across it blocked login/logout for that whole window. Session identity
     * is captured under the lock before the call and re-compared under the
     * lock after, so a verdict computed against a session that a concurrent
     * login/logout has since replaced is discarded rather than applied.
     */
    internal suspend fun validateStoredTokenSession(
        forceRefresh: Boolean = false,
    ): StoredTokenValidation? {
        awaitAuthReady()
        val session = authMutationMutex.withLock {
            val token = settingsManager.getAuthToken()?.takeIf { it.isNotEmpty() }
                ?: return@withLock null
            currentAuthSessionLocked(token)
        } ?: return null

        val result = validateTokenDetailed(forceRefresh, tokenOverride = session.token)

        return authMutationMutex.withLock {
            if (!authSessionMatches(session, currentAuthSessionLocked(settingsManager.getAuthToken()))) {
                return@withLock null
            }
            StoredTokenValidation(session = session, result = result)
        }
    }

    internal suspend fun isCurrentAuthSession(expected: AuthSessionIdentity): Boolean =
        authMutationMutex.withLock {
            authSessionMatches(expected, currentAuthSessionLocked(settingsManager.getAuthToken()))
        }

    /**
     * Captures the live session identity right now, with no HTTP validation.
     * A confirmed disconnect calls this before its resetNowPlaying() step can
     * await pending terminal progress, so whatever a different ApiService
     * caller (a login from a freshly opened Settings screen, its own ViewModel
     * instance and generation counter) does during that wait is compared
     * against THIS snapshot rather than silently overwritten by it.
     */
    internal suspend fun currentAuthSession(): AuthSessionIdentity? =
        authMutationMutex.withLock {
            val token = settingsManager.getAuthToken()?.takeIf { it.isNotEmpty() }
                ?: return@withLock null
            currentAuthSessionLocked(token)
        }

    /** Clears an invalid session only if no newer auth mutation replaced it. */
    internal suspend fun logoutIfCurrentSession(expected: AuthSessionIdentity): Boolean =
        authMutationMutex.withLock {
            if (!authSessionMatches(expected, currentAuthSessionLocked(settingsManager.getAuthToken()))) {
                return@withLock false
            }
            signOutLocked()
            true
        }

    private fun currentAuthSessionLocked(token: String?): AuthSessionIdentity? =
        token?.takeIf { it.isNotEmpty() }?.let {
            AuthSessionIdentity(
                generation = authGeneration,
                token = it,
                serverUrl = settingsManager.currentSettings.serverUrl,
            )
        }

    suspend fun awaitAuthReady() {
        initializeFromSettings()
    }

    private fun clearValidationCache() {
        lastValidatedSession = null
        lastValidationAtMs = 0L
        lastValidationResult = null
    }

    /** Validation verdicts belong to one exact auth generation and server. */
    private fun recordAuthMutation() {
        authGeneration++
        clearValidationCache()
    }

    /**
     * Backwards-compatible boolean check: true only when the session is known
     * to be valid right now. A transient network failure returns false here
     * but is NOT a signal to log out — callers that clear the token must use
     * [validateTokenDetailed] and only act on [TokenValidationResult.INVALID].
     */
    suspend fun validateToken(forceRefresh: Boolean = false, tokenOverride: String? = null): Boolean =
        validateTokenDetailed(forceRefresh, tokenOverride) == TokenValidationResult.VALID

    /**
     * Validates the stored (or supplied) token and reports a three-state result:
     * VALID (server accepted it), INVALID (server rejected it — 401/403, safe to
     * log out), or UNREACHABLE (no token, no server URL, or a network/server
     * error — must NOT trigger a logout, the token may still be good).
     */
    suspend fun validateTokenDetailed(
        forceRefresh: Boolean = false,
        tokenOverride: String? = null,
    ): TokenValidationResult {
        // Explicit-token login already owns authMutationMutex and has installed
        // its token. Stored-token validation must first let serialized startup
        // restoration install the current token into the interceptor.
        if (validationNeedsStoredAuth(tokenOverride)) {
            awaitAuthReady()
        }

        return withContext(Dispatchers.IO) {
            try {
                val token = tokenOverride ?: settingsManager.getAuthToken()
                // No token at all is "nothing to validate", not a server
                // rejection — report UNREACHABLE so it never drives a logout.
                if (token.isNullOrEmpty()) return@withContext TokenValidationResult.UNREACHABLE

                // Without a server URL the only request we could make would hit
                // the placeholder base URL (http://localhost) and fail. That is
                // not an auth failure, so report UNREACHABLE and never log out.
                if (settingsManager.currentSettings.serverUrl.isBlank()) {
                    return@withContext TokenValidationResult.UNREACHABLE
                }

                val session = AuthSessionIdentity(authGeneration, token, settingsManager.currentSettings.serverUrl)
                fun isCurrent(): Boolean =
                    session.generation == authGeneration &&
                        session.serverUrl == settingsManager.currentSettings.serverUrl &&
                        authInterceptor.matches(session.token, session.serverUrl)
                tokenValidationMutex.withLock {
                    if (!isCurrent()) return@withContext TokenValidationResult.UNREACHABLE
                    getCachedValidation(session, forceRefresh)?.let { return@withContext it }

                    val (answer, userId) = askWhoIsSignedIn()
                    // While the server still renews this sign-in, a refusal is
                    // about something else (a proxy, a slow restart). Only the
                    // refresh being refused ends it, and that leaves the
                    // sign-in with nothing to renew.
                    val result = if (answer == TokenValidationResult.INVALID && authInterceptor.canRenew(session.token)) {
                        TokenValidationResult.UNREACHABLE
                    } else {
                        answer
                    }
                    if (!isCurrent()) return@withContext TokenValidationResult.UNREACHABLE
                    if (result == TokenValidationResult.VALID) {
                        try {
                            settingsManager.markAuthTokenVerified(token, ::isCurrent)
                            rememberSignedInUser(token, userId, ::isCurrent)
                        } catch (cancellation: CancellationException) {
                            throw cancellation
                        } catch (e: Exception) {
                            // The verdict stands. The next check stores this again.
                            Log.w(TAG, "validateToken: Could not store what the server said", e)
                        }
                    }
                    cacheValidation(session, result)
                    result
                }
            } catch (e: Exception) {
                // Network/transport error — unreachable, not unauthorized.
                TokenValidationResult.UNREACHABLE
            }
        }
    }

    /** The server's verdict on the sign-in, and the user id when it named one. */
    private suspend fun askWhoIsSignedIn(): Pair<TokenValidationResult, String?> = try {
        val response = api.authorize()
        // Some Audiobookshelf servers may not expose /api/authorize.
        // Fall back to /api/me, cached/debounced above.
        if (response.code() == 404 || response.code() == 405) {
            val profile = api.getMe()
            classifyValidationStatus(profile.code()) to profile.body()?.id
        } else {
            classifyValidationStatus(response.code()) to response.body()?.user?.id
        }
    } catch (e: Exception) {
        TokenValidationResult.UNREACHABLE to null
    }

    private fun getCachedValidation(session: AuthSessionIdentity, forceRefresh: Boolean): TokenValidationResult? {
        if (forceRefresh) return null
        val cachedResult = lastValidationResult ?: return null
        val isSameSession = session == lastValidatedSession
        val isFresh = (System.currentTimeMillis() - lastValidationAtMs) < TOKEN_VALIDATION_DEBOUNCE_MS
        return if (isSameSession && isFresh) cachedResult else null
    }

    private fun cacheValidation(session: AuthSessionIdentity, result: TokenValidationResult) {
        // Only cache definitive verdicts. UNREACHABLE is transient: caching it
        // would make a forced foreground reachability check return the stale
        // "unreachable" answer for up to the debounce window even after the
        // server comes back, delaying recovery.
        if (result == TokenValidationResult.UNREACHABLE) return
        lastValidatedSession = session
        lastValidationResult = result
        lastValidationAtMs = System.currentTimeMillis()
    }

    /** Restore token from secure storage on app startup. */
    suspend fun initializeFromSettings() {
        authReadiness.awaitOrInitialize {
            // A service can start before NineLivesApp's initialization coroutine.
            // Load settings here too so Android Auto can safely trigger the same
            // idempotent startup path instead of waiting on app-owned work.
            authMutationMutex.withLock {
                settingsManager.loadSettings()
                // A corrupt token entry must degrade to logged-out networking,
                // not crash the app scope or the media service that got here
                // first. loadSettings already published hasAuthToken = false
                // for this case.
                // Cancellation must escape so AuthReadiness stays retryable;
                // a swallowed CancellationException here would latch the gate
                // with a null token and poison every later validation.
                var tokenReadable = true
                var tokenServerUrl = ""
                var tokens: SessionTokens? = null
                val token = try {
                    settingsManager.getAuthToken()?.also { restored ->
                        var boundUrl = settingsManager.getAuthTokenServerUrl()
                        if (boundUrl == null) {
                            // Existing installations trust their previously saved
                            // session pair. Bind once before any future URL change.
                            settingsManager.persistAuthTokenServerBinding(restored, settingsManager.currentSettings.serverUrl)
                            boundUrl = settingsManager.getAuthTokenServerUrl()
                        }
                        tokenServerUrl = boundUrl ?: ""
                        tokens = settingsManager.getSessionTokens(restored)
                    }
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (e: Exception) {
                    Log.e(TAG, "initializeFromSettings: Auth token unreadable, starting logged out", e)
                    tokenReadable = false
                    null
                }
                authInterceptor.setToken(token, tokenServerUrl, tokens)
                recordAuthMutation()
                // Latch readiness only when the restore ran against healthy
                // storage. A degraded run must stay retryable so the token
                // reaches the interceptor once storage recovers.
                tokenReadable && !settingsManager.storageUnavailable.value
            }
        }
    }

    // ─── Libraries ───────────────────────────────────────────────────────

    /**
     * The library list. Returns [RemoteResult] rather than a list because an
     * empty list used to mean four different things (HTTP error, empty body,
     * thrown exception, genuinely no libraries) and a user reporting "my shelf
     * is empty" could not be told which one they hit.
     */
    suspend fun getLibraries(): RemoteResult<List<Library>> = withContext(Dispatchers.IO) {
        // remoteResultCatching lets CancellationException escape uncaught
        // (see its kdoc). A plain `catch (e: Exception)` here would turn a
        // stopped sync into a persisted failure instead of a silently
        // cancelled request.
        remoteResultCatching(onFailure = { Log.w(TAG, "getLibraries failed", it) }) {
            val response = api.getLibraries()
            if (!response.isSuccessful) {
                Log.w(TAG, "getLibraries: HTTP ${response.code()}")
                return@remoteResultCatching RemoteResult.Failed("HTTP ${response.code()}")
            }

            val body = response.body()
            if (body == null) {
                Log.w(TAG, "getLibraries: successful response with no body")
                return@remoteResultCatching RemoteResult.Failed("empty body")
            }

            RemoteResult.Ok(
                body.libraries.map { apiLib ->
                    Library(
                        id = apiLib.id,
                        name = apiLib.name,
                        displayOrder = apiLib.displayOrder,
                        icon = apiLib.icon ?: "audiobook",
                        mediaType = apiLib.mediaType ?: "book",
                        folders = apiLib.folders?.map { f ->
                            Folder(id = f.id, fullPath = f.fullPath, libraryId = apiLib.id)
                        } ?: emptyList()
                    )
                }
            )
        }
    }

    // ─── Library Items (Paginated batch load) ────────────────────────────

    /**
     * Every item in a library, paginated, handed to [onPage] a page at a time
     * so the caller can save each page as it lands instead of holding the
     * whole shelf in memory. Returns the count of distinct books delivered.
     *
     * A page that fails part-way through yields [RemoteResult.Partial] (or
     * Failed with nothing delivered), and so does a page that merely comes
     * back empty or short while the server's own reported total says more
     * exist; [runPaginatedFetchStreaming] decides that (issue #14, PR #30
     * review, finding B). Only reaching the reported total is a genuine Ok.
     *
     * Sorted oldest-added first: a book added during a multi-minute download
     * lands at the end instead of pushing every later page down by one row,
     * which used to repeat one book and skip another. Rows repeated anyway
     * (a removal mid-download shifts the other way) are dropped by id, and
     * the count check then reports the run short rather than complete. ABS
     * indexes (libraryId, mediaType, createdAt), so the order is cheap.
     * A failed page gets [PAGE_RETRY_DELAYS_MS] more tries before the run
     * stops short.
     */
    internal suspend fun streamLibraryItems(
        libraryId: String,
        limit: Int = 100,
        onPage: suspend (List<AudioBook>) -> Unit,
    ): RemoteResult<Int> =
        withContext(Dispatchers.IO) {
            runPaginatedFetchStreaming(
                limit = limit,
                maxPages = LIBRARY_ITEMS_PAGE_CAP,
                onPageFailure = { page, e -> Log.w(TAG, "streamLibraryItems($libraryId) failed at page $page", e) },
                itemKey = { it.id },
                onPage = onPage,
            ) { page ->
                fetchPageWithRetry {
                    val response = api.getLibraryItems(
                        libraryId = libraryId,
                        limit = limit,
                        page = page,
                        sort = SORT_ADDED_AT,
                        desc = 0,
                    )
                    if (!response.isSuccessful) {
                        Log.w(TAG, "streamLibraryItems($libraryId): HTTP ${response.code()} at page $page")
                        return@fetchPageWithRetry PageOutcome.Stopped(
                            "page $page: HTTP ${response.code()}",
                            retryable = isRetryableHttpStatus(response.code()),
                        )
                    }

                    val body = response.body()
                    if (body == null) {
                        Log.w(TAG, "streamLibraryItems($libraryId): no body at page $page")
                        return@fetchPageWithRetry PageOutcome.Stopped("page $page: empty body", retryable = true)
                    }

                    PageOutcome.Page(body.results.map { mapToAudioBook(it, libraryId) }, body.total)
                }
            }
        }

    /**
     * The library's book count and its most recently added book, in one tiny
     * request (one minified item). Used to ask "anything new since the last
     * sync?" without downloading the shelf. A missing total next to a
     * non-empty page is reported as a failure, because a zero total would
     * otherwise read as "the library emptied".
     */
    internal suspend fun getLibraryHead(libraryId: String): RemoteResult<LibraryHead> =
        withContext(Dispatchers.IO) {
            remoteResultCatching(onFailure = { e -> Log.w(TAG, "getLibraryHead($libraryId) failed", e) }) {
                val response = api.getLibraryItems(
                    libraryId = libraryId,
                    limit = 1,
                    page = 0,
                    minified = 1,
                    sort = SORT_ADDED_AT,
                    desc = 1,
                )
                if (!response.isSuccessful) return@remoteResultCatching RemoteResult.Failed("head: HTTP ${response.code()}")
                val body = response.body() ?: return@remoteResultCatching RemoteResult.Failed("head: empty body")
                val newest = body.results.firstOrNull()
                if (newest != null && body.total <= 0) {
                    return@remoteResultCatching RemoteResult.Failed("head: no book count reported")
                }
                RemoteResult.Ok(LibraryHead(total = body.total, newestItemId = newest?.id, newestAddedAt = newest?.addedAt))
            }
        }

    /**
     * The library's Audiobookshelf authors (issue #87). Any failure, a thrown
     * one included, is [RemoteResult.Failed], so a stored list is never
     * replaced by nothing. See [libraryAuthorsResult].
     */
    internal suspend fun getLibraryAuthors(libraryId: String): RemoteResult<List<LibraryAuthor>> =
        withContext(Dispatchers.IO) {
            remoteResultCatching(onFailure = { e -> Log.w(TAG, "getLibraryAuthors($libraryId) failed", e) }) {
                libraryAuthorsResult(api.getLibraryAuthors(libraryId))
            }
        }

    /**
     * Books added at or after [cutoff], newest first, mapped exactly as the
     * full download maps them. Pages stop at the first older book; see
     * [runIncrementalFetch] for when this gives up instead.
     */
    internal suspend fun getLibraryItemsAddedSince(
        libraryId: String,
        cutoff: Long,
        pageSize: Int,
        maxPages: Int,
    ): RemoteResult<IncrementalFetch<AudioBook>> = withContext(Dispatchers.IO) {
        runIncrementalFetch(
            pageSize = pageSize,
            maxPages = maxPages,
            cutoff = cutoff,
            addedAt = { it.addedAt },
            itemKey = { it.id },
            onPageFailure = { page, e -> Log.w(TAG, "getLibraryItemsAddedSince($libraryId) failed at page $page", e) },
        ) { page ->
            fetchPageWithRetry {
                val response = api.getLibraryItems(
                    libraryId = libraryId,
                    limit = pageSize,
                    page = page,
                    minified = 0,
                    sort = SORT_ADDED_AT,
                    desc = 1,
                )
                if (!response.isSuccessful) {
                    return@fetchPageWithRetry PageOutcome.Stopped(
                        "HTTP ${response.code()}",
                        retryable = isRetryableHttpStatus(response.code()),
                    )
                }
                val body = response.body() ?: return@fetchPageWithRetry PageOutcome.Stopped("empty body", retryable = true)
                PageOutcome.Page(body.results.map { mapToAudioBook(it, libraryId) }, body.total)
            }
        }
    }

    // ─── Single Item ─────────────────────────────────────────────────────

    suspend fun getAudioBook(itemId: String): AudioBook? = withContext(Dispatchers.IO) {
        try {
            val response = api.getItem(itemId)
            if (!response.isSuccessful) return@withContext null
            response.body()?.let { mapToAudioBook(it) }
        } catch (e: Exception) {
            null
        }
    }

    // ─── Playback Session ────────────────────────────────────────────────

    suspend fun startPlaybackSession(itemId: String): PlaybackSessionInfo? =
        withContext(Dispatchers.IO) {
            try {
                val request = StartPlaybackRequest(
                    deviceInfo = DeviceInfo(
                        clientName = "NineLivesAudio",
                        deviceId = settingsManager.getDeviceId(),
                    )
                )
                val response = api.startPlaybackSession(itemId, request)
                if (!response.isSuccessful) return@withContext null

                val session = response.body() ?: return@withContext null
                val serverUrl = settingsManager.currentSettings.serverUrl

                PlaybackSessionInfo(
                    id = session.id,
                    itemId = session.libraryItemId,
                    episodeId = session.episodeId,
                    currentTime = session.currentTime,
                    duration = session.duration,
                    mediaType = session.mediaType ?: "book",
                    audioTracks = session.audioTracks?.map { t ->
                        // Build the content URL without embedding the auth token.
                        // Auth is handled via Authorization header in PlaybackManager's
                        // DefaultHttpDataSource.Factory — tokens in URLs leak into
                        // server logs, proxy logs, and Referer headers.
                        val contentUrl = if (t.contentUrl.startsWith("http", ignoreCase = true)) {
                            t.contentUrl
                        } else {
                            val normalizedPath = if (t.contentUrl.startsWith("/")) t.contentUrl else "/${t.contentUrl}"
                            "$serverUrl$normalizedPath"
                        }
                        AudioStreamInfo(
                            index = t.index,
                            codec = t.codec ?: "mp3",
                            title = t.title,
                            duration = t.duration,
                            contentUrl = contentUrl,
                        )
                    } ?: emptyList(),
                    chapters = session.chapters?.map { c ->
                        Chapter(id = c.id, start = c.start, end = c.end, title = c.title)
                    } ?: emptyList(),
                )
            } catch (e: Exception) {
                null
            }
        }

    suspend fun syncSessionProgress(
        sessionId: String,
        currentTime: Double,
        duration: Double,
        timeListened: Double = 0.0,
    ): Boolean = withContext(Dispatchers.IO) {
        try {
            val response = api.syncSessionProgress(
                sessionId,
                SyncSessionRequest(currentTime, duration, timeListened)
            )
            response.isSuccessful
        } catch (e: Exception) {
            false
        }
    }

    suspend fun closeSession(sessionId: String) {
        withContext(Dispatchers.IO) {
            try {
                api.closeSession(sessionId)
            } catch (_: Exception) {}
        }
    }

    // ─── Progress ────────────────────────────────────────────────────────

    suspend fun updateProgress(
        itemId: String,
        currentTime: Double,
        isFinished: Boolean = false,
        duration: Double = 0.0,
        onlyFor: AuthInterceptor.OnlyForSession? = null,
    ): Boolean = withContext(Dispatchers.IO) {
        try {
            val safeTime = currentTime.coerceAtLeast(0.0)
            val progress = when {
                isFinished -> 1.0
                duration > 0.0 -> (safeTime / duration).coerceIn(0.0, 1.0)
                else -> 0.0
            }
            val response = api.updateProgress(
                itemId,
                UpdateProgressRequest(
                    currentTime = safeTime,
                    isFinished = isFinished,
                    progress = progress,
                ),
                onlyFor,
            )
            response.isSuccessful
        } catch (e: Exception) {
            false
        }
    }

    suspend fun getUserProgress(itemId: String): UserProgress? = withContext(Dispatchers.IO) {
        try {
            val response = api.getUserProgress(itemId)
            if (!response.isSuccessful) return@withContext null
            response.body()?.let { p ->
                    UserProgress(
                        libraryItemId = p.libraryItemId,
                        currentTime = p.currentTime.seconds,
                        progress = normalizeProgress(p.progress),
                        isFinished = p.isFinished,
                        lastUpdate = if (p.lastUpdate > 0) p.lastUpdate else null,
                    )
            }
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Read one book's progress, telling "no progress" apart from "could not
     * ask". Unlike [getUserProgress], which returns null for both.
     */
    suspend fun readUserProgress(
        itemId: String,
        onlyFor: AuthInterceptor.OnlyForSession? = null,
    ): ServerProgressRead = withContext(Dispatchers.IO) {
        readServerProgress(
            fetch = { api.getUserProgress(itemId, onlyFor) },
            normalizeProgress = ::normalizeProgress,
        )
    }

    /**
     * Ties a request to [userId]'s sign-in, or null when that is not who is
     * signed in. The token is read before the user id, which a sign-in clears
     * as it stores its own token, so the two always belong together.
     */
    internal suspend fun signInOf(userId: String): AuthInterceptor.OnlyForSession? {
        val token = try {
            settingsManager.getAuthToken()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            null
        }
        return token?.takeIf { settingsManager.getAuthUserId()?.trim() == userId }?.let { AuthInterceptor.OnlyForSession(it) }
    }

    /**
     * Deliver listening made without a server session through the offline
     * session sync, which keeps the time for stats and moves the book's
     * progress only when the server holds nothing newer.
     */
    /** A /ping, so the server's Date header updates [ServerClock]. Whether it answered. */
    suspend fun pingServer(): Boolean = withContext(Dispatchers.IO) {
        try {
            api.ping().isSuccessful
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            false
        }
    }

    suspend fun syncLocalSessions(
        sessions: List<ApiLocalSession>,
        onlyFor: AuthInterceptor.OnlyForSession? = null,
    ): LocalSessionSync = withContext(Dispatchers.IO) {
        try {
            val response = api.syncLocalSessions(
                LocalSessionsRequest(
                    sessions = sessions,
                    deviceInfo = DeviceInfo(
                        clientName = "NineLivesAudio",
                        deviceId = settingsManager.getDeviceId(),
                    ),
                ),
                onlyFor,
            )
            if (!response.isSuccessful) {
                LocalSessionSync.Unavailable
            } else {
                localSessionSyncOutcome(sessions.size, response.body()?.results)
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            LocalSessionSync.Unavailable
        }
    }

    /**
     * Every progress record of the account, or null when the server could not
     * be asked. An empty list is an answer: the account has no progress.
     */
    suspend fun fetchAllUserProgressOrNull(): List<UserProgress>? = withContext(Dispatchers.IO) {
        try {
            val generation = authGeneration
            val token = settingsManager.getAuthToken()
            val response = api.getMe()
            if (!response.isSuccessful) return@withContext null
            val body = response.body() ?: return@withContext null
            rememberSignedInUser(token, body.id) { generation == authGeneration }
            body.mediaProgress.orEmpty()
                .filter { it.libraryItemId.isNotEmpty() }
                .map { p ->
                    UserProgress(
                        libraryItemId = p.libraryItemId,
                        currentTime = p.currentTime.seconds,
                        progress = normalizeProgress(p.progress),
                        isFinished = p.isFinished,
                        lastUpdate = if (p.lastUpdate > 0) p.lastUpdate else null,
                    )
                }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            null
        }
    }

    /**
     * The signed-in user's id, asked of the server when the phone does not
     * know it yet (a token login, or an upgrade from 2.1.x). Null when the
     * server cannot answer.
     */
    suspend fun fetchSignedInUserId(): String? = withContext(Dispatchers.IO) {
        settingsManager.getAuthUserId()?.let { return@withContext it }
        try {
            val generation = authGeneration
            val token = settingsManager.getAuthToken()?.takeIf { it.isNotBlank() } ?: return@withContext null
            val response = api.getMe()
            if (!response.isSuccessful) {
                response.errorBody()?.close()
                return@withContext null
            }
            val id = response.body()?.id?.trim()?.takeIf { it.isNotEmpty() } ?: return@withContext null
            rememberSignedInUser(token, id) { generation == authGeneration }
            // Only an id recorded for the token still in use counts.
            settingsManager.getAuthUserId()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun rememberSignedInUser(token: String?, userId: String?, isAnswerCurrent: () -> Boolean) {
        if (token.isNullOrBlank() || userId.isNullOrBlank()) return
        settingsManager.saveAuthUserIdIfCurrent(token, userId, isAnswerCurrent)
    }

    // ─── Listening Sessions ──────────────────────────────────────────────

    /**
     * Sessions for one book. The server endpoint has no verified item-id filter, so
     * this pages the account history back to [coveredFrom] (the whole history when
     * null) and scopes it client-side. Book Detail passes a day before the book was
     * added, since no session can predate its book.
     */
    suspend fun getListeningSessions(
        libraryItemId: String,
        coveredFrom: Long?,
        itemsPerPage: Int = LISTENING_SESSIONS_PAGE_SIZE,
    ): RemoteResult<List<ListeningSession>> =
        fetchListeningSessions(itemsPerPage, coveredFrom).map { sessions ->
            sessions.filter { it.libraryItemId == libraryItemId }
        }

    /**
     * Every session that started at or after [coveredFrom] (older ones may come
     * along on the last page), for stats and the Dossier. Pages until the period
     * is covered instead of stopping at a fixed page count (issue #65).
     */
    suspend fun getListeningSessionsSince(
        coveredFrom: Long?,
        itemsPerPage: Int = LISTENING_SESSIONS_PAGE_SIZE,
    ): RemoteResult<List<ListeningSession>> =
        fetchListeningSessions(itemsPerPage, coveredFrom)

    private suspend fun fetchListeningSessions(
        itemsPerPage: Int,
        coveredFrom: Long?,
    ): RemoteResult<List<ListeningSession>> = withContext(Dispatchers.IO) {
        fetchSessionHistory(
            pageSize = itemsPerPage,
            maxPages = SESSION_HISTORY_PAGE_CAP,
            coveredFrom = coveredFrom,
            onPageFailure = { page, e ->
                lastError = "Failed to load listening sessions page $page: ${e.message}"
            },
        ) { page ->
            val response = api.getListeningSessions(itemsPerPage = itemsPerPage, page = page)
            if (!response.isSuccessful) {
                response.errorBody()?.close()
                throw java.io.IOException("HTTP ${response.code()} loading listening sessions page $page")
            }
            val body = response.body() ?: throw java.io.IOException("Empty listening sessions body on page $page")
            PageOutcome.Page(
                results = body.sessions.map { it.toListeningSession() },
                total = body.total,
                reportedPage = body.page,
                reportedPageCount = body.numPages,
            )
        }
    }

    // ─── Bookmarks ───────────────────────────────────────────────────────

    private val meBookmarksCache = MeBookmarksCache()

    /**
     * One book's bookmarks. Uses the per-book route when the server has it and
     * falls back to a briefly cached /api/me on older servers, because /api/me
     * carries every progress row the account owns (megabytes at a big library).
     */
    suspend fun getBookmarks(itemId: String): RemoteResult<List<Bookmark>> = withContext(Dispatchers.IO) {
        loadItemBookmarks(
            itemId = itemId,
            sessionKey = "$authGeneration|${settingsManager.currentSettings.serverUrl}",
            cache = meBookmarksCache,
            fetchItem = ::fetchItemBookmarks,
            fetchAll = ::fetchAllBookmarksFromMe,
        )
    }

    private suspend fun fetchItemBookmarks(itemId: String): ItemBookmarksOutcome {
        val response = try {
            api.getItemBookmarks(itemId)
        } catch (e: kotlinx.serialization.SerializationException) {
            // A server between the route landing and its 2.36.0 shape, or a
            // proxy page. Either way the /api/me fallback still works.
            return ItemBookmarksOutcome.Unsupported
        }
        if (response.code() == 404 || response.code() == 405) {
            response.errorBody()?.close()
            return ItemBookmarksOutcome.Unsupported
        }
        if (!response.isSuccessful) {
            response.errorBody()?.close()
            return ItemBookmarksOutcome.Failed("HTTP ${response.code()} loading bookmarks")
        }
        val body = response.body() ?: return ItemBookmarksOutcome.Failed("Empty bookmarks body")
        return ItemBookmarksOutcome.Found(body.bookmarks.map { it.toBookmark() })
    }

    private suspend fun fetchAllBookmarksFromMe(): RemoteResult<List<Bookmark>> {
        val response = api.getMe()
        if (!response.isSuccessful) {
            response.errorBody()?.close()
            return RemoteResult.Failed("HTTP ${response.code()} loading bookmarks")
        }
        val body = response.body() ?: return RemoteResult.Failed("Empty profile body")
        return RemoteResult.Ok(body.bookmarks.orEmpty().map { it.toBookmark() })
    }

    private fun ApiBookmark.toBookmark(): Bookmark = Bookmark(
        id = id,
        libraryItemId = libraryItemId,
        title = title,
        time = time,
        createdAt = createdAt,
    )

    suspend fun createBookmark(itemId: String, title: String, time: Double): Boolean =
        withContext(Dispatchers.IO) {
            try {
                val response = api.createBookmark(itemId, CreateBookmarkRequest(title, time))
                if (response.isSuccessful) meBookmarksCache.invalidate()
                response.isSuccessful
            } catch (e: Exception) {
                false
            }
        }

    suspend fun deleteBookmark(itemId: String, time: Double): Boolean =
        withContext(Dispatchers.IO) {
            try {
                val response = api.deleteBookmark(itemId, time)
                if (response.isSuccessful) meBookmarksCache.invalidate()
                response.isSuccessful
            } catch (e: Exception) {
                false
            }
        }

    // ─── Cover Image URL ─────────────────────────────────────────────────

    fun getCoverUrl(itemId: String): String {
        val serverUrl = settingsManager.currentSettings.serverUrl
        if (serverUrl.isBlank() || itemId.isBlank()) return ""
        return "$serverUrl/api/items/${Uri.encode(itemId)}/cover"
    }

    // ─── Mapping Helpers ─────────────────────────────────────────────────

    private fun mapToAudioBook(item: ApiLibraryItem, libraryId: String? = null): AudioBook {
        val metadata = item.media?.metadata
        val audioFiles = item.media?.audioFiles ?: emptyList()
        val firstSeries = metadata?.series?.firstOrNull()
        val serverUrl = settingsManager.currentSettings.serverUrl

        // Resolve series name and sequence. The non-expanded library items endpoint does not
        // populate the series array — it only returns metadata.seriesName as a combined string
        // like "Dungeon Crawler Carl #7". If the array is present, use it directly. Otherwise
        // parse the combined field to extract the name and sequence separately so that all books
        // in the same series share a common seriesName key for grouping.
        val (resolvedSeriesName, resolvedSeriesSequence) = when {
            firstSeries?.name?.isNotBlank() == true -> {
                firstSeries.name to firstSeries.sequence?.takeIf { it.isNotBlank() }
            }
            metadata?.seriesName?.isNotBlank() == true -> {
                parseSeriesNameField(metadata.seriesName)
            }
            else -> null to null
        }

        return AudioBook(
            id = item.id,
            libraryId = libraryId ?: item.libraryId,
            title = metadata?.title?.takeIf { it.isNotBlank() } ?: "Unknown Title",
            author = metadata?.authorName?.takeIf { it.isNotBlank() }
                ?: metadata?.authors?.firstOrNull()?.name?.takeIf { it.isNotBlank() }
                ?: "Unknown Author",
            narrator = metadata?.narratorName?.takeIf { it.isNotBlank() }
                ?: metadata?.narrators?.firstOrNull()?.takeIf { it.isNotBlank() },
            description = metadata?.description,
            // Versioned with the item's updated time, so an edited cover is
            // a new address and every cache keyed by it refetches (#70).
            coverPath = if (!item.media?.coverPath.isNullOrEmpty()) {
                versionedCoverUrl("$serverUrl/api/items/${Uri.encode(item.id)}/cover", item.updatedAt)
            } else null,
            duration = (item.media?.duration ?: 0.0).seconds,
            addedAt = item.addedAt,
            seriesName = resolvedSeriesName,
            seriesSequence = resolvedSeriesSequence,
            genres = metadata?.genres ?: emptyList(),
            tags = metadata?.tags ?: emptyList(),
            audioFiles = audioFiles.mapIndexed { idx, af ->
                AudioFile(
                    id = af.ino ?: idx.toString(),
                    ino = af.ino ?: "",
                    index = af.index ?: idx,
                    duration = (af.duration ?: 0.0).seconds,
                    filename = af.metadata?.filename?.takeIf { it.isNotBlank() } ?: "track_${idx + 1}",
                    mimeType = af.mimeType,
                    size = af.metadata?.size ?: 0,
                )
            },
            chapters = item.media?.chapters
                ?.filter { c -> c.start >= 0.0 && c.end > c.start }
                ?.map { c -> Chapter(id = c.id, start = c.start, end = c.end, title = c.title.ifBlank { "Chapter ${c.id}" }) }
                ?: emptyList(),
            currentTime = (item.userMediaProgress?.currentTime ?: 0.0).seconds,
            progress = normalizeProgress(item.userMediaProgress?.progress ?: 0.0),
            isFinished = item.userMediaProgress?.isFinished ?: false,
        )
    }

    private fun normalizeProgress(value: Double): Double {
        val nonNegative = value.coerceAtLeast(0.0)
        return if (nonNegative > 1.0) {
            (nonNegative / 100.0).coerceIn(0.0, 1.0)
        } else {
            nonNegative.coerceIn(0.0, 1.0)
        }
    }
}
