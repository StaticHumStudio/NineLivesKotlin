package com.ninelivesaudio.app.service

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.ninelivesaudio.app.data.remote.SessionTokenStore
import com.ninelivesaudio.app.data.remote.SessionTokens
import com.ninelivesaudio.app.domain.model.AppSettings
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "SettingsManager"

private const val SECURE_PREFS_NAME = "nine_lives_secure_prefs"

private fun openEncryptedPrefs(context: Context): SharedPreferences {
    // Android keeps a prefs file in memory once it has been read, so a Retry
    // after a failed open would meet the same bad copy forever. This flag only
    // makes Android read the file again if it changed on disk since. On the
    // first open it changes nothing.
    @Suppress("DEPRECATION")
    context.getSharedPreferences(SECURE_PREFS_NAME, Context.MODE_MULTI_PROCESS)
    return EncryptedSharedPreferences.create(
        context,
        SECURE_PREFS_NAME,
        MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
    )
}

internal fun requireSuccessfulSettingsCommit(committed: Boolean) {
    check(committed) { "Encrypted settings commit failed" }
}

internal fun requireSuccessfulLegacySettingsDelete(deleted: Boolean) {
    check(deleted) { "Legacy settings cleanup failed" }
}

/**
 * Whether a failed legacy-file delete is load-bearing. In every call site
 * inside [SettingsManager.readSettingsFromDisk], the encrypted store is
 * already authoritative by the time the delete runs — either it already held
 * the settings (no re-import needed), the migration's encrypted commit just
 * succeeded, or the legacy file was corrupt and defaults are about to be
 * persisted regardless. A stubborn legacy file in any of those cases is
 * cosmetic: it gets retried on the next load and never causes data loss, so
 * failing the whole load over it (as [requireSuccessfulLegacySettingsDelete]
 * does) would defeat the point of degrading gracefully on storage faults.
 * Returns a log message when cleanup failed, or null when it succeeded.
 */
internal fun legacyCleanupFailureMessage(deleted: Boolean): String? =
    if (deleted) {
        null
    } else {
        "Legacy settings file could not be deleted; encrypted settings are " +
            "authoritative, so this is not fatal — cleanup will retry on the next load."
    }

/**
 * [snapshot] with the playback speed and the Library's sort, grouping and Hide
 * finished taken from [latest].
 *
 * For code that writes back a whole settings copy taken earlier (a failed
 * login's rollback, the startup library repair). These are saved in the
 * background whenever the listener changes them, so a copy taken a moment ago
 * can hold older ones. Every other field of [snapshot] is kept exactly.
 */
internal fun keepingLatestListenerChoices(snapshot: AppSettings, latest: AppSettings): AppSettings =
    snapshot.copy(
        playbackSpeed = latest.playbackSpeed,
        librarySortMode = latest.librarySortMode,
        libraryViewMode = latest.libraryViewMode,
        libraryHideFinished = latest.libraryHideFinished,
    )

internal fun shouldImportLegacySettings(encryptedSettingsJson: String?): Boolean =
    encryptedSettingsJson == null

/** Result of one [SettingsManager.loadSettings] attempt. */
internal data class SettingsLoadOutcome(
    val settings: AppSettings,
    val storageUnavailable: Boolean,
)

/**
 * Runs [load] and reports a degraded outcome instead of letting a storage
 * failure propagate. On failure, [retained] (the last known in-memory
 * settings — construction-time defaults on a cold start) is returned
 * untouched: a transient read failure must never fall back to silently
 * persisting defaults over retained server, source, and library selections.
 */
internal suspend fun loadSettingsOrDegrade(
    retained: () -> AppSettings,
    load: suspend () -> AppSettings,
    onFailure: (Exception) -> Unit = {},
): SettingsLoadOutcome = try {
    SettingsLoadOutcome(settings = load(), storageUnavailable = false)
} catch (cancellation: CancellationException) {
    // A cancelled load is not a storage outage. Let it propagate so the
    // caller's scope winds down and the next load retries cleanly.
    throw cancellation
} catch (e: Exception) {
    onFailure(e)
    SettingsLoadOutcome(settings = retained(), storageUnavailable = true)
}

internal fun persistAuthTokenChange(
    token: String?,
    commit: (String?) -> Boolean,
    publish: (Boolean) -> Unit,
) {
    val sanitized = token?.trim()?.takeIf { it.isNotEmpty() }
    requireSuccessfulSettingsCommit(commit(sanitized))
    publish(sanitized != null)
}

/** Serializes the first disk load with every later settings mutation. */
internal class SerializedSettingsState<T>(
    initial: T,
    private val publish: (T) -> Unit = {},
) {
    private val mutex = Mutex()
    private var loaded = false
    private var value = initial

    suspend fun load(read: suspend () -> T): T {
        mutex.lock()
        return try {
            if (!loaded) {
                value = read()
                loaded = true
                publish(value)
            }
            value
        } finally {
            mutex.unlock()
        }
    }

    suspend fun update(
        read: suspend () -> T,
        persist: suspend (T) -> Unit,
        transform: (T) -> T,
    ): T {
        mutex.lock()
        return try {
            if (!loaded) {
                value = read()
                loaded = true
            }
            val updated = transform(value)
            persist(updated)
            value = updated
            publish(value)
            value
        } finally {
            mutex.unlock()
        }
    }

    suspend fun replace(
        read: suspend () -> T,
        persist: suspend (T) -> Unit,
        replacement: T,
    ): T = update(read, persist) { replacement }
}

/**
 * Manages application settings and secure token storage.
 *
 * All sensitive data is stored in EncryptedSharedPreferences (AES-256-GCM).
 * On first launch after the migration, any legacy plaintext `settings.json`
 * is imported and deleted.
 */
@Singleton
class SettingsManager internal constructor(
    private val context: Context,
    openSecurePrefs: () -> SharedPreferences,
) : SessionTokenStore {
    @Inject constructor(@ApplicationContext context: Context) : this(context, { openEncryptedPrefs(context) })

    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
        encodeDefaults = true
    }

    // Legacy settings file — only used for one-time migration
    private val legacySettingsDir: File
        get() = File(context.filesDir, "NineLivesAudio")

    private val legacySettingsFile: File
        get() = File(legacySettingsDir, "settings.json")

    // Encrypted SharedPreferences for all secure data
    private val encryptedPrefs by lazy(openSecurePrefs)

    private val _settings = MutableStateFlow(AppSettings())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()
    private val serializedState = SerializedSettingsState(AppSettings()) { _settings.value = it }

    private val _isLoaded = MutableStateFlow(false)
    /** Becomes true after [loadSettings] completes, successfully or not. UI must
     * gate on this, not on [storageUnavailable], so a failed read still reaches
     * an error surface instead of hanging on the launch screen forever. */
    val isLoaded: StateFlow<Boolean> = _isLoaded.asStateFlow()

    private val _storageUnavailable = MutableStateFlow(false)
    /**
     * True when the most recent [loadSettings] could not read encrypted
     * storage. Callers must not treat this as "no settings" — the in-memory
     * [settings] value is left untouched (retained from the last durable read,
     * or construction-time defaults on a cold start) so nothing gets clobbered.
     * Cleared by the next successful [loadSettings].
     */
    val storageUnavailable: StateFlow<Boolean> = _storageUnavailable.asStateFlow()

    private val _hasAuthToken = MutableStateFlow(false)
    val hasAuthToken: StateFlow<Boolean> = _hasAuthToken.asStateFlow()

    private val _authTokenVersion = MutableStateFlow(0)

    /** Changes with every token stored, so logging in over an expired login is seen too. */
    val authTokenVersion: StateFlow<Int> = _authTokenVersion.asStateFlow()

    /**
     * Serializes every hasAuthToken-affecting read-then-publish (loadSettings'
     * read, and saveAuthToken/clearAuthToken/replaceAuthTokenIfCurrent's own
     * writes) so a slow one can never win a race against a faster one that
     * started later — see the comment in [loadSettings].
     */
    private val authTokenMutex = Mutex()

    val currentSettings: AppSettings
        get() = _settings.value

    // ─── Settings ────────────────────────────────────────────────────────

    suspend fun loadSettings(): AppSettings {
        Log.d(TAG, "loadSettings: Loading from encrypted storage")
        val outcome = loadSettingsOrDegrade(
            retained = { _settings.value },
            load = { serializedState.load { readSettingsFromDisk() } },
            onFailure = { e ->
                Log.e(TAG, "loadSettings: Storage unavailable, keeping retained in-memory settings", e)
            },
        )
        _storageUnavailable.value = outcome.storageUnavailable
        // isLoaded flips true either way — the UI reads storageUnavailable to
        // tell "loaded normally" apart from "loaded degraded", but it still
        // needs a terminal state to stop showing the launch screen. It flips
        // only after hasAuthToken is published too: widgets and the widget
        // Play gate wait on isLoaded and then read hasAuthToken, and a cold
        // start used to read "no token" there and draw a signed out widget.
        if (outcome.storageUnavailable) {
            _isLoaded.value = true
            return outcome.settings
        }

        // Read-then-publish must be serialized with saveAuthToken/clearAuthToken/
        // replaceAuthTokenIfCurrent's own read-then-publish. Without the shared
        // lock, a slow load's read here can land before a concurrent
        // clearAuthToken()'s write but publish AFTER clearAuthToken() already
        // published false — the load's stale "true" would then win.
        // The token lives under its own prefs key, so its AEAD entry can be
        // corrupt even when the settings key just read fine. That partial
        // fault must degrade to "no token" like a full outage, not throw into
        // the caller's scope.
        try {
            authTokenMutex.withLock {
                _hasAuthToken.value = withContext(Dispatchers.IO) {
                    !encryptedPrefs.getString(KEY_AUTH_TOKEN, null).isNullOrBlank()
                }
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (e: Exception) {
            Log.e(TAG, "loadSettings: Auth token unreadable, treating as absent", e)
            _hasAuthToken.value = false
        }
        // Not reached when the caller was cancelled: hasAuthToken was never
        // published then, so the next load has to finish the job.
        _isLoaded.value = true
        return outcome.settings
    }

    private suspend fun readSettingsFromDisk(): AppSettings = withContext(Dispatchers.IO) {
        try {
            // Read encrypted state first. A leftover legacy file must never
            // overwrite newer encrypted settings.
            var settingsJson = encryptedPrefs.getString(KEY_SETTINGS, null)

            // Migrate plaintext only when encrypted settings are absent.
            if (legacySettingsFile.exists()) {
                if (!shouldImportLegacySettings(settingsJson)) {
                    // Encrypted settings already hold the authoritative copy —
                    // a stubborn legacy file here is cosmetic, not fatal.
                    Log.d(TAG, "loadSettings: Removing stale legacy settings without re-import")
                    legacyCleanupFailureMessage(legacySettingsFile.delete())
                        ?.let { Log.w(TAG, "loadSettings: $it") }
                } else {
                    Log.d(TAG, "loadSettings: Found legacy settings.json — migrating to encrypted storage")
                    try {
                        val text = legacySettingsFile.readText()
                        val migrated = json.decodeFromString<AppSettings>(text)
                        settingsJson = json.encodeToString(migrated)
                        requireSuccessfulSettingsCommit(
                            encryptedPrefs.edit()
                                .putString(KEY_SETTINGS, settingsJson)
                                .commit(),
                        )
                        // The encrypted commit above already succeeded, so the
                        // migrated settings are durable regardless of whether
                        // this delete does.
                        legacyCleanupFailureMessage(legacySettingsFile.delete())
                            ?.let { Log.w(TAG, "loadSettings: $it") }
                        Log.d(TAG, "loadSettings: Migration complete")
                    } catch (e: SerializationException) {
                        // Legacy data is corrupt and about to be discarded in
                        // favor of defaults either way, so cleanup failing here
                        // does not risk losing anything real.
                        Log.e(TAG, "loadSettings: Legacy settings are invalid, using defaults", e)
                        legacyCleanupFailureMessage(legacySettingsFile.delete())
                            ?.let { Log.w(TAG, "loadSettings: $it") }
                    } catch (e: Exception) {
                        Log.e(TAG, "loadSettings: Migration failed, will retry", e)
                        throw e
                    }
                }
            }

            if (settingsJson != null) {
                val loaded = json.decodeFromString<AppSettings>(settingsJson)
                Log.d(TAG, "loadSettings: Loaded settings - unhingedThemeEnabled=${loaded.unhingedThemeEnabled}")
                // Ensure download path has a default
                val withDefaults = if (loaded.downloadPath.isEmpty()) {
                    loaded.copy(downloadPath = defaultDownloadPath())
                } else {
                    loaded
                }
                _settings.value = withDefaults
                Log.d(TAG, "loadSettings: Settings applied to StateFlow")
                withDefaults
            } else {
                Log.d(TAG, "loadSettings: No settings found, creating defaults")
                val defaults = AppSettings(downloadPath = defaultDownloadPath())
                persistSettingsToDisk(defaults)
                defaults
            }
        } catch (e: Exception) {
            Log.e(TAG, "loadSettings: Error loading settings", e)
            // A transient encrypted-storage or decoding failure is not a
            // confirmed empty store. Leave the serialized gate open so the
            // next startup caller retries instead of persisting defaults over
            // retained server, source, and library selections.
            throw e
        }
    }

    private suspend fun persistSettingsToDisk(settings: AppSettings) = withContext(Dispatchers.IO) {
        Log.d(TAG, "saveSettings: Saving settings - unhingedThemeEnabled=${settings.unhingedThemeEnabled}")
        try {
            requireSuccessfulSettingsCommit(
                encryptedPrefs.edit()
                    .putString(KEY_SETTINGS, json.encodeToString(settings))
                    .commit(),
            )
            Log.d(TAG, "saveSettings: Settings saved successfully and StateFlow updated")
        } catch (e: Exception) {
            Log.e(TAG, "saveSettings: Error saving settings", e)
            throw e
        }
    }

    suspend fun saveSettings(settings: AppSettings) {
        serializedState.replace(
            read = { readSettingsFromDisk() },
            persist = { persistSettingsToDisk(it) },
            replacement = settings,
        )
        _isLoaded.value = true
    }

    suspend fun updateSettings(transform: (AppSettings) -> AppSettings) {
        Log.d(TAG, "updateSettings: Transforming settings")
        val updated = serializedState.update(
            read = { readSettingsFromDisk() },
            persist = { persistSettingsToDisk(it) },
            transform = transform,
        )
        _isLoaded.value = true
        Log.d(TAG, "updateSettings: Transformed - unhingedThemeEnabled=${updated.unhingedThemeEnabled}")
    }

    /**
     * Runs a settings mutation only while the auth token remains present.
     * Holding [authTokenMutex] through the serialized settings write makes a
     * sign out and a session-bound settings record one ordered operation.
     */
    internal suspend fun updateSettingsIfAuthenticated(
        transform: (AppSettings) -> AppSettings,
    ): Boolean = authTokenMutex.withLock {
        val authenticated = withContext(Dispatchers.IO) {
            !encryptedPrefs.getString(KEY_AUTH_TOKEN, null).isNullOrBlank()
        }
        if (!authenticated) {
            _hasAuthToken.value = false
            return@withLock false
        }
        serializedState.update(
            read = { readSettingsFromDisk() },
            persist = { persistSettingsToDisk(it) },
            transform = transform,
        )
        _isLoaded.value = true
        true
    }

    /**
     * Runs [block] with the stored auth token while holding [authTokenMutex],
     * so no sign-in, sign-out, or token swap can land until it returns. A
     * library sync checks its account and writes the cache inside one of
     * these, which keeps a sync that outlives its sign-in from writing or
     * pruning once the next account's token exists. [block] must not call
     * anything here that takes the same lock (it is not reentrant).
     */
    internal suspend fun <T> withAuthTokenLocked(block: suspend (token: String?) -> T): T =
        authTokenMutex.withLock {
            val token = try {
                withContext(Dispatchers.IO) { encryptedPrefs.getString(KEY_AUTH_TOKEN, null) }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Exception) {
                null
            }
            block(token)
        }

    suspend fun markChangelogVersionSeen(version: String) {
        if (currentSettings.lastSeenChangelogVersion == version) return
        updateSettings { settings ->
            if (settings.lastSeenChangelogVersion == version) settings else {
                settings.copy(lastSeenChangelogVersion = version)
            }
        }
    }

    // ─── Auth Token ──────────────────────────────────────────────────────

    companion object {
        // What the rest of the app knows the sign-in by. For an API key, or a
        // server older than 2.26, it is also the bearer the server gets. For a
        // sign-in with renewable tokens it is a random id, and the bearer is
        // KEY_ACCESS_TOKEN, so a renewed token never looks like a new sign-in.
        private const val KEY_AUTH_TOKEN = "auth_token"
        // The renewable tokens, and the KEY_AUTH_TOKEN they belong to. They
        // follow KEY_AUTH_TOKEN_SERVER_URL and are written in one commit.
        private const val KEY_TOKENS_SESSION = "auth_tokens_session"
        private const val KEY_ACCESS_TOKEN = "auth_access_token"
        private const val KEY_REFRESH_TOKEN = "auth_refresh_token"
        private const val KEY_LEGACY_TOKEN = "auth_legacy_token"
        private const val KEY_ACCESS_LIFETIME = "auth_access_lifetime_ms"
        private const val KEY_ACCESS_EXPIRES_AT = "auth_access_expires_at_ms"
        private const val KEY_AUTH_TOKEN_SERVER_URL = "auth_token_server_url"
        // The Audiobookshelf user the stored token signs in as. Removed with
        // every token change, so it never outlives the session it came from.
        private const val KEY_AUTH_USER_ID = "auth_user_id"
        // The token itself while no server has ever accepted it. A sign-in
        // stored before this existed has no mark, and counts as working.
        private const val KEY_AUTH_UNVERIFIED = "auth_unverified_token"
        private const val KEY_SETTINGS = "app_settings"
        private const val KEY_DEVICE_ID = "device_id"
        private const val KEY_CURRENT_PLAYBACK_BOOK_ID = "current_playback_book_id"
        private const val KEY_TRUSTED_CERT_FINGERPRINT_PREFIX = "trusted_cert_fingerprint_"
    }

    /**
     * The pinned certificate of [host], or null when none was ever saved.
     *
     * Throws when storage cannot be read, on purpose. Null means first contact,
     * so answering null here would trust any certificate.
     */
    fun getTrustedCertificateFingerprint(host: String): String? {
        val normalizedHost = host.trim().lowercase()
        if (normalizedHost.isEmpty()) return null
        return encryptedPrefs.getString("$KEY_TRUSTED_CERT_FINGERPRINT_PREFIX$normalizedHost", null)
    }

    fun saveTrustedCertificateFingerprint(host: String, fingerprint: String) {
        val normalizedHost = host.trim().lowercase()
        val normalizedFingerprint = fingerprint.trim().uppercase()
        if (normalizedHost.isEmpty() || normalizedFingerprint.isEmpty()) return
        encryptedPrefs.edit()
            .putString("$KEY_TRUSTED_CERT_FINGERPRINT_PREFIX$normalizedHost", normalizedFingerprint)
            .commit()
    }

    fun clearTrustedCertificateFingerprint(host: String) {
        val normalizedHost = host.trim().lowercase()
        if (normalizedHost.isEmpty()) return
        encryptedPrefs.edit()
            .remove("$KEY_TRUSTED_CERT_FINGERPRINT_PREFIX$normalizedHost")
            .commit()
    }

    private fun SharedPreferences.Editor.putTokens(sessionId: String, tokens: SessionTokens?): SharedPreferences.Editor =
        if (tokens == null) {
            remove(KEY_TOKENS_SESSION).remove(KEY_ACCESS_TOKEN).remove(KEY_REFRESH_TOKEN)
                .remove(KEY_LEGACY_TOKEN).remove(KEY_ACCESS_LIFETIME).remove(KEY_ACCESS_EXPIRES_AT)
        } else {
            putString(KEY_TOKENS_SESSION, sessionId)
                .putString(KEY_ACCESS_TOKEN, tokens.accessToken)
                .putString(KEY_REFRESH_TOKEN, tokens.refreshToken)
                .putString(KEY_LEGACY_TOKEN, tokens.legacyToken)
                .putLong(KEY_ACCESS_LIFETIME, tokens.lifetimeMs)
                .putLong(KEY_ACCESS_EXPIRES_AT, tokens.expiresAtMs)
        }

    /** The renewable tokens of the sign-in [sessionId], or null when it has none. */
    internal suspend fun getSessionTokens(sessionId: String): SessionTokens? = withContext(Dispatchers.IO) {
        if (encryptedPrefs.getString(KEY_TOKENS_SESSION, null) != sessionId) return@withContext null
        val accessToken = encryptedPrefs.getString(KEY_ACCESS_TOKEN, null) ?: return@withContext null
        SessionTokens(
            accessToken = accessToken,
            refreshToken = encryptedPrefs.getString(KEY_REFRESH_TOKEN, null),
            legacyToken = encryptedPrefs.getString(KEY_LEGACY_TOKEN, null),
            lifetimeMs = encryptedPrefs.getLong(KEY_ACCESS_LIFETIME, 0L),
            expiresAtMs = encryptedPrefs.getLong(KEY_ACCESS_EXPIRES_AT, 0L),
        )
    }

    /**
     * Stores renewed tokens for [sessionId], only while it is still the
     * signed-in one, so a sign-out or another sign-in that landed first wins.
     * The user id, server binding and hasAuthToken stay as they are: this is
     * the same sign-in. Throws when the write did not reach the disk.
     */
    override suspend fun saveRenewedTokens(sessionId: String, tokens: SessionTokens): Boolean =
        withContext(Dispatchers.IO) {
            authTokenMutex.withLock {
                if (encryptedPrefs.getString(KEY_AUTH_TOKEN, null) != sessionId) return@withLock false
                requireSuccessfulSettingsCommit(encryptedPrefs.edit().putTokens(sessionId, tokens).commit())
                true
            }
        }

    suspend fun getAuthToken(): String? = withContext(Dispatchers.IO) {
        encryptedPrefs.getString(KEY_AUTH_TOKEN, null)
    }

    suspend fun getAuthTokenServerUrl(): String? = withContext(Dispatchers.IO) {
        encryptedPrefs.getString(KEY_AUTH_TOKEN_SERVER_URL, null)
    }

    /** Flush the existing token binding before changing settings, including a legacy binding. */
    suspend fun persistAuthTokenServerBinding(expected: String, serverUrl: String) = withContext(Dispatchers.IO) {
        authTokenMutex.withLock {
            check(encryptedPrefs.getString(KEY_AUTH_TOKEN, null) == expected) { "Auth session changed before binding" }
            val boundUrl = encryptedPrefs.getString(KEY_AUTH_TOKEN_SERVER_URL, null) ?: serverUrl
            // A failed SharedPreferences commit can still change its memory map.
            // Always require a successful flush before a later URL transition.
            requireSuccessfulSettingsCommit(encryptedPrefs.edit()
                .putString(KEY_AUTH_TOKEN_SERVER_URL, boundUrl).commit())
        }
    }

    internal suspend fun saveAuthToken(
        token: String,
        serverUrl: String,
        tokens: SessionTokens? = null,
        verified: Boolean = true,
    ) = withContext(Dispatchers.IO) {
        authTokenMutex.withLock {
            persistAuthTokenChange(
                token = token,
                commit = { sanitized ->
                    val editor = encryptedPrefs.edit()
                    if (sanitized == null) {
                        editor.remove(KEY_AUTH_TOKEN).remove(KEY_AUTH_TOKEN_SERVER_URL)
                    } else {
                        editor.putString(KEY_AUTH_TOKEN, sanitized).putString(KEY_AUTH_TOKEN_SERVER_URL, serverUrl)
                    }
                    editor.putTokens(sanitized.orEmpty(), tokens.takeIf { sanitized != null })
                    editor.remove(KEY_AUTH_USER_ID)
                    editor.putString(KEY_AUTH_UNVERIFIED, sanitized.takeIf { !verified })
                    editor.commit()
                },
                publish = ::publishNewToken,
            )
        }
    }

    suspend fun clearAuthToken() = withContext(Dispatchers.IO) {
        authTokenMutex.withLock {
            persistAuthTokenChange(
                token = null,
                commit = {
                    encryptedPrefs.edit().remove(KEY_AUTH_TOKEN).remove(KEY_AUTH_TOKEN_SERVER_URL)
                        .putTokens("", null)
                        .remove(KEY_AUTH_USER_ID).remove(KEY_AUTH_UNVERIFIED).commit()
                },
                publish = { _hasAuthToken.value = it },
            )
        }
    }

    internal suspend fun replaceAuthTokenIfCurrent(
        expected: String,
        replacement: String?,
        replacementServerUrl: String,
        // Who [replacement] signs in as, when that was known before.
        replacementUserId: String? = null,
        replacementVerified: Boolean = true,
        // Asked under the lock, so a renewal stored just before is not undone.
        replacementTokens: () -> SessionTokens? = { null },
    ): Boolean =
        withContext(Dispatchers.IO) {
            authTokenMutex.withLock {
                if (encryptedPrefs.getString(KEY_AUTH_TOKEN, null) != expected.trim()) {
                    return@withLock false
                }
                persistAuthTokenChange(
                    token = replacement,
                    commit = { sanitized ->
                        val editor = encryptedPrefs.edit()
                        if (sanitized == null) {
                            editor.remove(KEY_AUTH_TOKEN).remove(KEY_AUTH_TOKEN_SERVER_URL)
                        } else {
                            editor.putString(KEY_AUTH_TOKEN, sanitized).putString(KEY_AUTH_TOKEN_SERVER_URL, replacementServerUrl)
                        }
                        editor.putTokens(sanitized.orEmpty(), if (sanitized != null) replacementTokens() else null)
                        // Null removes the id of the sign-in being replaced.
                        editor.putString(KEY_AUTH_USER_ID, replacementUserId.takeIf { sanitized != null })
                        editor.putString(KEY_AUTH_UNVERIFIED, sanitized.takeIf { !replacementVerified })
                        editor.commit()
                    },
                    publish = ::publishNewToken,
                )
                true
            }
        }

    private fun publishNewToken(present: Boolean) {
        _hasAuthToken.value = present
        _authTokenVersion.update { it + 1 }
    }

    /** The signed-in Audiobookshelf user's id, or null when not known yet or not readable. */
    fun getAuthUserId(): String? =
        readOrNull(KEY_AUTH_USER_ID)?.takeIf { it.isNotBlank() }

    /**
     * Record [userId] as the user [token] signs in as, only while [token] is
     * still the stored one, so a login that raced this answer keeps its own.
     * [isAnswerCurrent] is asked under the lock. A failed login puts the token
     * from before back, so the token alone cannot show that one ran meanwhile.
     */
    suspend fun saveAuthUserIdIfCurrent(
        token: String,
        userId: String,
        isAnswerCurrent: () -> Boolean = { true },
    ) = withContext(Dispatchers.IO) {
        val id = userId.trim()
        if (id.isEmpty()) return@withContext
        authTokenMutex.withLock {
            if (encryptedPrefs.getString(KEY_AUTH_TOKEN, null) != token.trim()) return@withLock
            if (!isAnswerCurrent()) return@withLock
            // The server naming the user is also the server accepting the token.
            encryptedPrefs.edit().putString(KEY_AUTH_USER_ID, id).remove(KEY_AUTH_UNVERIFIED).commit()
        }
    }

    /** Whether [token] was kept without any server ever having accepted it. */
    internal fun isAuthTokenUnverified(token: String): Boolean = readOrNull(KEY_AUTH_UNVERIFIED) == token

    /** The server accepted [token]. The same rules as [saveAuthUserIdIfCurrent] apply. */
    internal suspend fun markAuthTokenVerified(token: String, isAnswerCurrent: () -> Boolean) = withContext(Dispatchers.IO) {
        authTokenMutex.withLock {
            if (encryptedPrefs.getString(KEY_AUTH_UNVERIFIED, null) != token) return@withLock
            if (encryptedPrefs.getString(KEY_AUTH_TOKEN, null) != token || !isAnswerCurrent()) return@withLock
            encryptedPrefs.edit().remove(KEY_AUTH_UNVERIFIED).commit()
        }
    }

    /** The stored value, or null when storage cannot be read. Only for values where "not known" is a safe answer. */
    private fun readOrNull(key: String): String? = try {
        encryptedPrefs.getString(key, null)
    } catch (e: Exception) {
        Log.e(TAG, "Could not read $key", e)
        null
    }

    /** The book to restore at launch, or null when there is none or it cannot be read. */
    fun getCurrentPlaybackBookId(): String? = readOrNull(KEY_CURRENT_PLAYBACK_BOOK_ID)

    /** Best effort. The player calls this on the main thread, and a storage fault must not stop playback. */
    fun saveCurrentPlaybackBookId(bookId: String) =
        editCurrentPlaybackBook { putString(KEY_CURRENT_PLAYBACK_BOOK_ID, bookId) }

    fun clearCurrentPlaybackBookId() {
        // The stored book was never read in this state, so a player stopping
        // now is not the listener letting go of it.
        if (_storageUnavailable.value) return
        editCurrentPlaybackBook { remove(KEY_CURRENT_PLAYBACK_BOOK_ID) }
    }

    private fun editCurrentPlaybackBook(change: SharedPreferences.Editor.() -> Unit) {
        try {
            encryptedPrefs.edit().apply(change).commit()
        } catch (e: Exception) {
            Log.e(TAG, "Could not store the current book", e)
        }
    }

    // ─── Device ID ────────────────────────────────────────────────────────

    /**
     * Returns a stable, unique device identifier.
     * Generated as a random UUID on first call and persisted in encrypted storage.
     * Used as `deviceId` in Audiobookshelf playback sessions instead of [android.os.Build.MODEL]
     * which is not unique per device (e.g., all Pixel 8 phones share the same model string).
     *
     * While storage cannot be read, answers [temporaryDeviceId], which is never stored.
     */
    fun getDeviceId(): String = try {
        storedDeviceId()
    } catch (e: Exception) {
        Log.e(TAG, "Device id unreadable, using a temporary one", e)
        temporaryDeviceId
    }

    /** Stands in for the real device id until this process ends or storage answers. */
    private val temporaryDeviceId by lazy { UUID.randomUUID().toString() }

    private fun storedDeviceId(): String {
        val existing = encryptedPrefs.getString(KEY_DEVICE_ID, null)
        if (existing != null) return existing

        val newId = UUID.randomUUID().toString()
        encryptedPrefs.edit().putString(KEY_DEVICE_ID, newId).commit()
        return newId
    }

    // ─── Helpers ─────────────────────────────────────────────────────────

    private fun defaultDownloadPath(): String {
        val musicDir = context.getExternalFilesDir(android.os.Environment.DIRECTORY_MUSIC)
            ?: context.filesDir
        return File(musicDir, "Audiobookshelf").also { it.mkdirs() }.absolutePath
    }

    /** Path to the settings file (for diagnostics). */
    val settingsFilePath: String
        get() = "encrypted://nine_lives_secure_prefs/app_settings"
}
