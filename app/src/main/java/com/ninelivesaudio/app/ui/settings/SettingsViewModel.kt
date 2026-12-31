package com.ninelivesaudio.app.ui.settings

import com.ninelivesaudio.app.service.describeLastSync
import com.ninelivesaudio.app.service.atAge
import com.ninelivesaudio.app.service.SyncAttempt
import com.ninelivesaudio.app.service.SyncNowResult
import com.ninelivesaudio.app.data.remote.RemoteResult
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ninelivesaudio.app.BuildConfig
import com.ninelivesaudio.app.data.local.dao.AudioBookDao
import com.ninelivesaudio.app.data.local.dao.LibraryAuthorDao
import com.ninelivesaudio.app.data.local.dao.LibraryDao
import com.ninelivesaudio.app.data.remote.ApiService
import com.ninelivesaudio.app.data.remote.AuthSessionIdentity
import com.ninelivesaudio.app.data.remote.CredentialLoginResult
import com.ninelivesaudio.app.data.remote.StoredTokenValidation
import com.ninelivesaudio.app.data.remote.TokenValidationResult
import com.ninelivesaudio.app.data.remote.serverHost
import com.ninelivesaudio.app.data.repository.AudioBookRepository
import com.ninelivesaudio.app.data.repository.LibraryRepository
import com.ninelivesaudio.app.data.repository.clearServerLibraryCache
import com.ninelivesaudio.app.domain.model.AppMode
import com.ninelivesaudio.app.domain.model.AppSettings
import com.ninelivesaudio.app.domain.model.LastSyncRecord
import com.ninelivesaudio.app.domain.model.Library
import com.ninelivesaudio.app.domain.model.SyncResult
import com.ninelivesaudio.app.domain.model.ThemeMode
import com.ninelivesaudio.app.service.ConnectivityMonitor
import com.ninelivesaudio.app.service.DownloadManager
import com.ninelivesaudio.app.service.ConnectivityMonitor.ConnectionStatus
import com.ninelivesaudio.app.service.PlaybackManager
import com.ninelivesaudio.app.service.SettingsManager
import com.ninelivesaudio.app.service.SyncManager
import com.ninelivesaudio.app.service.local.LocalLibraryScanner
import com.ninelivesaudio.app.service.local.LocalFolderAccess
import com.ninelivesaudio.app.service.local.LocalScanCoordinator
import com.ninelivesaudio.app.service.local.LocalScanImporter
import com.ninelivesaudio.app.service.local.LocalScanRequest
import com.ninelivesaudio.app.service.local.LocalScanState
import com.ninelivesaudio.app.settings.unhinged.UnhingedSettingsRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject

internal suspend fun disconnectSession(
    appMode: AppMode,
    resetNowPlaying: suspend () -> Unit,
    logout: suspend () -> Unit,
    holdsRemoteBook: Boolean = false,
) {
    // The UI mode alone cannot decide this: switching a live server session
    // to Local keeps the remote book in the mini player, and logging out must
    // not leave it there. A local book, by contrast, survives the logout.
    if (appMode == AppMode.AUDIOBOOKSHELF || holdsRemoteBook) {
        resetNowPlaying()
    }
    logout()
}

internal suspend fun runConfirmedDisconnectOperation(
    authOperationMutex: Mutex,
    isCurrent: () -> Boolean,
    operation: suspend () -> Unit,
) = withContext(NonCancellable) {
    authOperationMutex.withLock {
        if (isCurrent()) operation()
    }
}

/**
 * Disconnects the session captured by [captureSession], not whatever session
 * happens to be live once [resetNowPlaying] finally returns.
 *
 * [captureSession] runs before [resetNowPlaying] can await pending terminal
 * progress, so its snapshot cannot be the session a DIFFERENT SettingsViewModel
 * instance (a freshly opened Settings screen, with its own authUiGeneration and
 * mutex) has already replaced by the time [logoutIfCurrent] runs. Only a
 * session that is STILL the captured one gets logged out; a session that moved
 * on is left alone rather than clearing the newer login's token.
 *
 * [raiseDisconnectBarrier] goes up before any of that starts and
 * [lowerDisconnectBarrier] only comes back down in a finally, so a load that
 * starts partway through this wait (leaving Settings triggers a home-screen
 * load, or Android Auto browses) can't claim a remote book and outlive the
 * logout it raced. It must come down on every path, including no captured
 * session and an exception from either callback, or the barrier sticks and
 * every later remote load is refused forever.
 */
internal suspend fun disconnectSessionGuarded(
    appMode: AppMode,
    captureSession: suspend () -> AuthSessionIdentity?,
    resetNowPlaying: suspend () -> Unit,
    logoutIfCurrent: suspend (AuthSessionIdentity) -> Unit,
    holdsRemoteBook: Boolean = false,
    raiseDisconnectBarrier: () -> Unit = {},
    lowerDisconnectBarrier: () -> Unit = {},
) {
    raiseDisconnectBarrier()
    try {
        val disconnectingSession = captureSession()
        disconnectSession(
            appMode = appMode,
            resetNowPlaying = resetNowPlaying,
            logout = { disconnectingSession?.let { logoutIfCurrent(it) } },
            holdsRemoteBook = holdsRemoteBook,
        )
    } finally {
        lowerDisconnectBarrier()
    }
}

/**
 * The value an observational tap (Refresh, Test Connection, manual Sync)
 * captures from [AuthUiGenerationCoordinator.beginObservational] and later
 * re-checks via [AuthUiGenerationCoordinator.isObservationalCurrent].
 */
internal data class AuthUiGeneration(val auth: Long, val banner: Long)

/**
 * Owns the two-generation invariant every banner-writing auth-UI operation
 * on this screen depends on (issue #14 round 3 — the fix for the P2-2
 * regression). A single shared counter let an observational tap (Refresh,
 * Test Connection, manual Sync) invalidate a CONFIRMED mutation (Connect,
 * Disconnect) queued behind it on the auth-UI mutex: Refresh holds the
 * mutex, the user confirms Disconnect (queued waiting for it), and taps
 * Sync while waiting — Sync doesn't need the mutex, runs immediately, and
 * if its tap moved the SAME counter Disconnect's currency check depended
 * on, the confirmed logout silently no-op'd and the token stayed active.
 *
 * Two independent counters fix that:
 * - The auth generation moves only on [beginMutation] (Connect, Disconnect).
 *   [isMutationCurrent] depends on it alone, so no observational tap can
 *   ever cancel a queued mutation.
 * - The banner generation moves on BOTH [beginMutation] and
 *   [beginObservational]. A mutation still invalidates any in-flight
 *   observational banner — Connect/Disconnect always wins — but an
 *   observational tap only ever invalidates an EARLIER observational tap,
 *   never a mutation.
 * - [isObservationalCurrent] requires BOTH captured values to still match,
 *   so an observational write is suppressed by either a newer mutation or a
 *   newer observational tap.
 *
 * Deliberately owns both counters as one unit rather than two independent
 * AtomicLongs scattered across call sites: which counter a given operation
 * should touch is exactly what round 2 got wrong, and a bare pair of
 * AtomicLongs makes that mistake easy to reintroduce silently. The method
 * names here make the two kinds of operation impossible to confuse.
 */
internal class AuthUiGenerationCoordinator {
    private val authGeneration = AtomicLong()
    private val bannerGeneration = AtomicLong()

    /** The raw auth generation, for a caller that only ever needs [isMutationCurrent] (e.g. startup token validation). */
    fun currentAuthGeneration(): Long = authGeneration.get()

    /** Starts a mutation (Connect, Disconnect). Advances both counters. */
    fun beginMutation(): Long {
        bannerGeneration.incrementAndGet()
        return authGeneration.incrementAndGet()
    }

    /** Starts an observational tap (Refresh, Test Connection, manual Sync). Advances only the banner generation. */
    fun beginObservational(): AuthUiGeneration =
        AuthUiGeneration(auth = authGeneration.get(), banner = bannerGeneration.incrementAndGet())

    /** A mutation's own currency check. Never invalidated by an observational tap. */
    fun isMutationCurrent(captured: Long): Boolean = authGeneration.get() == captured

    /** An observational tap's currency check. Invalidated by either a newer mutation or a newer observational tap. */
    fun isObservationalCurrent(captured: AuthUiGeneration): Boolean =
        authGeneration.get() == captured.auth && bannerGeneration.get() == captured.banner
}

@HiltViewModel
class SettingsViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settingsManager: SettingsManager,
    private val apiService: ApiService,
    private val connectivityMonitor: ConnectivityMonitor,
    private val downloadManager: DownloadManager,
    private val audioBookDao: AudioBookDao,
    private val libraryDao: LibraryDao,
    private val libraryAuthorDao: LibraryAuthorDao,
    private val libraryRepository: LibraryRepository,
    private val audioBookRepository: AudioBookRepository,
    private val unhingedRepository: UnhingedSettingsRepository,
    private val syncManager: SyncManager,
    private val playbackManager: PlaybackManager,
    private val localScanImporter: LocalScanImporter,
    private val localScanCoordinator: LocalScanCoordinator,
    private val localFolderAccess: LocalFolderAccess,
) : ViewModel() {

    // ─── UI State ─────────────────────────────────────────────────────────

    data class UiState(
        // Mode
        val appMode: AppMode = AppMode.LOCAL,

        // Connection
        val serverUrl: String = "",
        val username: String = "",
        val password: String = "",
        val useApiToken: Boolean = false,
        val apiToken: String = "",
        val isConnected: Boolean = false,
        val isConnecting: Boolean = false,
        val connectionStatusText: String = "Not connected",
        val connectionStatus: ConnectionStatus = ConnectionStatus.OFFLINE,
        val hasAuthToken: Boolean? = null,

        // Libraries (ABS)
        val libraries: List<Library> = emptyList(),
        val selectedLibrary: Library? = null,

        // Local Libraries
        val localLibraries: List<Library> = emptyList(),
        val selectedLocalLibrary: Library? = null,
        val inaccessibleLocalLibraryIds: Set<String> = emptySet(),
        val isScanning: Boolean = false,
        val lastScanMessage: String? = null,

        // Security
        val allowSelfSignedCertificates: Boolean = false,
        val trustedFingerprintHost: String? = null,
        val savedFingerprint: SavedFingerprint = SavedFingerprint.NONE,

        // Sync
        val isSyncing: Boolean = false,

        // Messages
        val errorMessage: String? = null,
        val successMessage: String? = null,

        // Diagnostics
        val appVersion: String = "1.0.0",
        val settingsFilePath: String = "",

        // Archive Configuration
        val sessionCount: Int = 0,
        val anomaliesEnabled: Boolean = true,
        val whispersEnabled: Boolean = true,
        val reduceMotionRequested: Boolean = false,

        // Appearance
        val themeMode: ThemeMode = ThemeMode.NOIR,

        // Equalizer
        val eqEnabled: Boolean = false,
        val eqBandGains: List<Int> = List(5) { 0 },
        val eqBandFrequencies: List<Int> = listOf(60, 230, 910, 3600, 14000),
        val eqBandRange: Pair<Int, Int> = Pair(-1500, 1500),

        // Auto-Rewind
        val autoRewindEnabled: Boolean = true,
        val autoRewindMode: String = "smart",
        val autoRewindSeconds: Int = 15,

        // Sleep Timer
        val skipSilenceEnabled: Boolean = false,
        val sleepTimerMotionEnabled: Boolean = true,
        val sleepTimerShakeResetEnabled: Boolean = true,
        val sleepTimerRewindSeconds: Int = 15,
        val includeArchivedInStats: Boolean = true,

        // Downloads
        val downloadOnWifiOnly: Boolean = true,

        // Feedback Report
        val reportType: ReportType = ReportType.BUG,
        val includeLogsInReport: Boolean = false,
        val isCollectingReport: Boolean = false,

        // Archive sweep (permanent-delete confirm)
        val pendingSweep: PendingSweep? = null,
    )

    enum class ReportType(val label: String, val subjectPrefix: String) {
        BUG("Bug Report", "[NineLives Bug]"),
        FEATURE("Feature Request", "[NineLives Request]"),
    }

    /**
     * Archive-sweep scopes, narrowest to broadest:
     * - ORPHANED: archived books in libraries the app can no longer access
     *   (folder removed) — unrestorable, delete-only. Spans all libraries.
     * - DELETED: every archived book in the selected library.
     * - ALL: every book in the selected library, then remove the library itself.
     */
    enum class SweepType { ORPHANED, DELETED, ALL }

    /** A staged sweep awaiting confirmation, with the count it will delete. */
    data class PendingSweep(val type: SweepType, val count: Int)

    private val _uiState = MutableStateFlow(UiState())

    /** The server libraries Room last emitted, for names only (#81). */
    @Volatile
    private var latestCachedLibraries: List<Library> = emptyList()
    val uiState: StateFlow<UiState> = _uiState.asStateFlow()
    private val authUiGeneration = AuthUiGenerationCoordinator()
    private val authUiOperationMutex = Mutex()

    // ─── Init ─────────────────────────────────────────────────────────────

    init {
        // Observe connectivity status
        viewModelScope.launch {
            connectivityMonitor.connectionStatus.collect { status ->
                _uiState.update { it.copy(connectionStatus = status) }
            }
        }

        // Observe unhinged settings for session count + feature preferences
        viewModelScope.launch {
            unhingedRepository.settingsFlow.collect { unhingedSettings ->
                _uiState.update {
                    it.copy(
                        sessionCount = unhingedSettings.sessionCount,
                        anomaliesEnabled = unhingedSettings.anomaliesEnabled,
                        whispersEnabled = unhingedSettings.whispersEnabled,
                        reduceMotionRequested = unhingedSettings.reduceMotionRequested,
                    )
                }
            }
        }

        // Observe sync state
        viewModelScope.launch {
            syncManager.isSyncing.collect { syncing ->
                _uiState.update { it.copy(isSyncing = syncing) }
            }
        }

        // Observe EQ state
        viewModelScope.launch {
            playbackManager.eqEnabled.collect { enabled ->
                _uiState.update { it.copy(eqEnabled = enabled) }
            }
        }
        viewModelScope.launch {
            playbackManager.eqBandGains.collect { gains ->
                _uiState.update {
                    it.copy(
                        eqBandGains = gains,
                        eqBandFrequencies = playbackManager.getEqBandFrequencies(),
                        eqBandRange = playbackManager.getEqBandRange(),
                    )
                }
            }
        }

        // A server library renamed on the next sync shows its new name here
        // without a restart (#81). Only names of libraries already shown are
        // refreshed: which libraries appear and which is selected stay with
        // loadLibraries().
        viewModelScope.launch {
            libraryRepository.observeAudiobookshelf().collect { cached ->
                // Set before the update so a loadLibraries() that publishes
                // after this point still carries these names.
                latestCachedLibraries = cached
                _uiState.update { state ->
                    val libraries = withCachedLibraryNames(state.libraries, cached)
                    if (libraries == state.libraries) return@update state
                    state.copy(
                        libraries = libraries,
                        selectedLibrary = state.selectedLibrary?.let { selected ->
                            libraries.firstOrNull { it.id == selected.id } ?: selected
                        },
                    )
                }
            }
        }

        // Observe local libraries
        viewModelScope.launch {
            libraryRepository.observeLocalLibraries().collect { locals ->
                val savedLocalId = settingsManager.currentSettings.selectedLocalLibraryId
                val selected = resolveSelectedLocalLibrary(locals, savedLocalId)
                _uiState.update {
                    it.copy(
                        localLibraries = locals,
                        selectedLocalLibrary = selected,
                        inaccessibleLocalLibraryIds = locals
                            .map { library -> library.id }
                            .toSet() - localFolderAccess.accessibleLibraryIds(locals),
                    )
                }
            }
        }

        // Follow the saved library selection. The tabs keep this screen alive
        // while another tab is open, and the Library tab can pick a different
        // library meanwhile. Without this, Settings kept showing the old one
        // and the local cleanup actions targeted it.
        viewModelScope.launch {
            settingsManager.settings.collect { settings ->
                _uiState.update { it.withSavedSelections(settings) }
            }
        }

        // Follow the app-wide folder scan. A result that landed while
        // Settings was closed shows once here, then is acknowledged.
        viewModelScope.launch {
            localScanCoordinator.state.collect { scan ->
                _uiState.update { it.withLocalScan(scan) }
                if (scan is LocalScanState.Finished) localScanCoordinator.acknowledge(scan.id)
            }
        }

        // Load settings on init
        viewModelScope.launch {
            initialize()
        }
    }

    private suspend fun initialize() {
        settingsManager.loadSettings()
        val settings = settingsManager.currentSettings

        _uiState.update { state ->
            val configuredHost = serverHost(settings.serverUrl)
            state.copy(
                appMode = settings.appMode,
                serverUrl = settings.serverUrl,
                username = settings.username,
                useApiToken = settings.useApiToken,
                allowSelfSignedCertificates = settings.allowSelfSignedCertificates,
                trustedFingerprintHost = configuredHost,
                savedFingerprint = settingsManager.savedFingerprint(configuredHost),
                hasAuthToken = settingsManager.hasAuthToken.value,
                settingsFilePath = settingsManager.settingsFilePath,
                appVersion = getAppVersion(),
                selectedLocalLibrary = resolveSelectedLocalLibrary(
                    state.localLibraries,
                    settings.selectedLocalLibraryId,
                ),
                autoRewindEnabled = settings.autoRewindEnabled,
                autoRewindMode = settings.autoRewindMode,
                autoRewindSeconds = settings.autoRewindSeconds,
                skipSilenceEnabled = settings.skipSilenceEnabled,
                sleepTimerMotionEnabled = settings.sleepTimerMotionEnabled,
                sleepTimerShakeResetEnabled = settings.sleepTimerShakeResetEnabled,
                sleepTimerRewindSeconds = settings.sleepTimerRewindSeconds,
                includeArchivedInStats = settings.includeArchivedInStats,
                downloadOnWifiOnly = settings.downloadOnWifiOnly,
                themeMode = settings.themeMode,
            )
        }

        // The auth token is the session signal for status presentation. Start
        // observing only after encrypted storage restores the initial value.
        // Explicit logout and expiry both publish their clears immediately.
        viewModelScope.launch {
            settingsManager.hasAuthToken.collect { hasAuthToken ->
                _uiState.update { it.copy(hasAuthToken = hasAuthToken) }
            }
        }

        // Check if already connected by validating stored token. Only an
        // explicit INVALID verdict (server rejected the token) clears it — a
        // transient UNREACHABLE must keep the token so the user stays signed in
        // and reconnects automatically once the server is back.
        val uiGeneration = authUiGeneration.currentAuthGeneration()
        authUiOperationMutex.withLock {
            if (!authUiGeneration.isMutationCurrent(uiGeneration)) return@withLock
            try {
                val validation = apiService.validateStoredTokenSession() ?: return@withLock
                if (!validationResultIsCurrent(uiGeneration, validation)) return@withLock
                val result = validation.result
                when (result) {
                    TokenValidationResult.VALID -> {
                        _uiState.update { state ->
                            if (!authUiGeneration.isMutationCurrent(uiGeneration)) state else {
                                state.copy(
                                    isConnected = true,
                                    connectionStatusText = "Connected to ${validation.session.serverUrl}",
                                )
                            }
                        }
                    }
                    TokenValidationResult.INVALID -> {
                        if (apiService.logoutIfCurrentSession(validation.session)) {
                            _uiState.update { state ->
                                if (!authUiGeneration.isMutationCurrent(uiGeneration)) state else {
                                    state.copy(
                                        isConnected = false,
                                        connectionStatusText = "Session expired — please reconnect",
                                    )
                                }
                            }
                        }
                    }
                    TokenValidationResult.UNREACHABLE -> {
                        // Keep the token; just reflect that we couldn't reach the server.
                        _uiState.update { state ->
                            if (!authUiGeneration.isMutationCurrent(uiGeneration)) state else {
                                state.copy(
                                    isConnected = false,
                                    connectionStatusText = "Server unreachable — will retry automatically",
                                )
                            }
                        }
                    }
                }

                // Keep validation and its library side effect in one serialized
                // auth UI operation. A newer Connect or Disconnect cannot enter
                // between the current-session check and loadLibraries().
                if (
                    shouldLoadCachedLibrariesAfterValidation(result) &&
                    validationResultIsCurrent(uiGeneration, validation)
                ) {
                    loadLibraries()
                }
            } catch (e: Exception) {
                _uiState.update { state ->
                    if (!authUiGeneration.isMutationCurrent(uiGeneration)) state else {
                        state.copy(
                            isConnected = false,
                            connectionStatusText = "Connection check failed: ${e.message}",
                        )
                    }
                }
            }
        }
    }

    private suspend fun validationResultIsCurrent(
        uiGeneration: Long,
        validation: StoredTokenValidation,
    ): Boolean = shouldApplyStoredValidation(
        result = validation.result,
        uiGenerationUnchanged = authUiGeneration.isMutationCurrent(uiGeneration),
        authSessionCurrent = apiService.isCurrentAuthSession(validation.session),
    )

    /** Applies [transform] only if [uiGeneration] is still the current MUTATION (Connect/Disconnect) generation. Never invalidated by an observational tap — see [AuthUiGenerationCoordinator]. */
    private fun updateAuthUi(uiGeneration: Long, transform: (UiState) -> UiState) {
        _uiState.update { state ->
            if (authUiGeneration.isMutationCurrent(uiGeneration)) transform(state) else state
        }
    }

    /** Applies [transform] only if [generation] is still current for an OBSERVATIONAL tap (Refresh, Test Connection, manual Sync) — see [AuthUiGenerationCoordinator.isObservationalCurrent]. */
    private fun updateBannerUi(generation: AuthUiGeneration, transform: (UiState) -> UiState) {
        _uiState.update { state ->
            if (authUiGeneration.isObservationalCurrent(generation)) transform(state) else state
        }
    }

    private suspend fun validateRetainedSession(): TokenValidationResult {
        val validation = apiService.validateStoredTokenSession(forceRefresh = true)
            ?: return TokenValidationResult.UNREACHABLE
        if (validation.result == TokenValidationResult.INVALID) {
            apiService.logoutIfCurrentSession(validation.session)
        }
        return validation.result
    }

    // ─── Mode Switching ───────────────────────────────────────────────────

    fun switchMode(mode: AppMode) {
        if (mode == _uiState.value.appMode) return
        // Stop playback to avoid cross-mode player state. A book still loading
        // would otherwise finish under the new mode.
        playbackManager.cancelLoad()
        playbackManager.stop()
        _uiState.update { it.copy(appMode = mode) }
        viewModelScope.launch {
            settingsManager.updateSettings { it.copy(appMode = mode) }
        }
    }

    // ─── Local Library Actions ────────────────────────────────────────────

    /**
     * Called by SettingsScreen after the SAF folder picker returns a URI.
     * The composable must call contentResolver.takePersistableUriPermission
     * before passing the URI string here.
     */
    fun onLocalFolderPicked(uriString: String) {
        // The scan runs app-wide so leaving Settings cannot cancel it (#57).
        // The state collector in init shows its progress and result.
        localScanCoordinator.start(LocalScanRequest.AddFolder(uriString))
    }

    fun rescanLocalLibrary(library: Library) {
        if (library.folderUri == null) return
        localScanCoordinator.start(LocalScanRequest.Rescan(library))
    }

    fun removeLocalLibrary(library: Library) {
        viewModelScope.launch {
            try {
                // Soft-delete: archive every book in the folder (empty scan =>
                // all ids missing) and KEEP the library row. The Archive tab is
                // scoped by LibraryId, so deleting the row would orphan the
                // archived books — reachable in the Dossier but with no Archive
                // tab to browse. The row stays as an archive-only container;
                // re-adding the same folder re-imports and clears ArchivedAt
                // (restore). "Delete forever" / the archive sweep is the path
                // to actually remove them.
                localScanImporter.archiveMissingBooks(library.id, scannedIds = emptyList())
                releaseSafPermission(library.folderUri)
                moveSelectionOffLibrary(library)

                _uiState.update {
                    it.copy(successMessage = "Archived '${library.name}'")
                }
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(errorMessage = "Failed to remove library: ${e.message}")
                }
            }
        }
    }

    /**
     * If [library] is the selected local library, move the selection to another
     * local library (or clear it), so the app is never left pointing at a
     * library that just lost all its live books.
     */
    private suspend fun moveSelectionOffLibrary(library: Library) {
        if (_uiState.value.selectedLocalLibrary?.id != library.id) return
        val fallbackLocal = _uiState.value.localLibraries.firstOrNull { it.id != library.id }
        settingsManager.updateSettings {
            it.copy(selectedLocalLibraryId = fallbackLocal?.id)
        }
        _uiState.update { it.copy(selectedLocalLibrary = null) }
    }

    // ─── Archive sweep (permanently remove archived local data) ────────────

    /** Folder URIs the app still holds a persisted read grant for. */
    private fun accessibleFolderUris(): Set<String> =
        context.contentResolver.persistedUriPermissions
            .filter { it.isReadPermission }
            .map { it.uri.toString() }
            .toSet()

    /** Book ids a sweep of [type] would delete, resolved against current state. */
    private suspend fun sweepTargetIds(type: SweepType): List<String> = when (type) {
        SweepType.ORPHANED ->
            orphanedLibraries(_uiState.value.localLibraries, accessibleFolderUris())
                .flatMap { audioBookRepository.getArchivedLocalIds(it.id) }

        SweepType.DELETED ->
            _uiState.value.selectedLocalLibrary
                ?.let { audioBookRepository.getArchivedLocalIds(it.id) }
                ?: emptyList()

        SweepType.ALL ->
            _uiState.value.selectedLocalLibrary
                ?.let { audioBookRepository.getLocalIds(it.id) }
                ?: emptyList()
    }

    /** Stage a sweep: compute how many books it will delete, then confirm. */
    fun requestSweep(type: SweepType) {
        viewModelScope.launch {
            val count = sweepTargetIds(type).size
            if (count == 0) {
                _uiState.update { it.copy(successMessage = "Nothing to remove") }
            } else {
                _uiState.update { it.copy(pendingSweep = PendingSweep(type, count)) }
            }
        }
    }

    fun cancelSweep() {
        _uiState.update { it.copy(pendingSweep = null) }
    }

    /** Execute the staged sweep permanently (cascades rows, history, covers). */
    fun confirmSweep() {
        val pending = _uiState.value.pendingSweep ?: return
        _uiState.update { it.copy(pendingSweep = null) }
        viewModelScope.launch {
            try {
                val ids = sweepTargetIds(pending.type)
                // Stop playback if the live book is in the delete set, so the
                // session-sync coroutine can't re-create rows we remove.
                if (ids.any(playbackManager::holdsBook)) {
                    playbackManager.cancelLoad()
                    playbackManager.stop()
                }
                audioBookRepository.deleteLocalBooksForever(ids)

                // "All Books" wipes the whole library — drop the now-empty row
                // and release its folder permission, then move selection off it.
                if (pending.type == SweepType.ALL) {
                    _uiState.value.selectedLocalLibrary?.let { library ->
                        libraryRepository.removeLocalLibrary(library.id)
                        releaseSafPermission(library.folderUri)
                        moveSelectionOffLibrary(library)
                    }
                }

                _uiState.update {
                    it.copy(successMessage = sweepMessage(pending.type, ids.size))
                }
            } catch (e: Exception) {
                _uiState.update { it.copy(errorMessage = "Cleanup failed: ${e.message}") }
            }
        }
    }

    private fun sweepMessage(type: SweepType, count: Int): String {
        val noun = if (count == 1) "book" else "books"
        return when (type) {
            SweepType.ORPHANED -> "Removed $count orphaned $noun"
            SweepType.DELETED -> "Removed $count archived $noun"
            SweepType.ALL -> "Removed all data for this folder"
        }
    }

    private fun releaseSafPermission(folderUri: String?) {
        if (folderUri.isNullOrBlank()) return
        val uri = Uri.parse(folderUri)
        val persisted = context.contentResolver.persistedUriPermissions
            .firstOrNull { it.uri == uri }
            ?: return
        val flags = (if (persisted.isReadPermission) Intent.FLAG_GRANT_READ_URI_PERMISSION else 0) or
            (if (persisted.isWritePermission) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0)
        if (flags == 0) return

        try {
            context.contentResolver.releasePersistableUriPermission(uri, flags)
        } catch (e: SecurityException) {
            // Permission was already released or never held — safe to ignore.
            Log.d("SettingsViewModel", "releasePersistableUriPermission: $e")
        }
    }

    fun onLocalFolderPermissionFailed(message: String) {
        _uiState.update {
            it.copy(
                isScanning = false,
                errorMessage = "Folder permission failed: $message",
            )
        }
    }

    fun onLocalLibrarySelected(library: Library) {
        _uiState.update { it.copy(selectedLocalLibrary = library) }
        viewModelScope.launch {
            settingsManager.updateSettings {
                it.copy(selectedLocalLibraryId = library.id)
            }
        }
    }

    private fun resolveSelectedLocalLibrary(
        localLibraries: List<Library>,
        savedLocalId: String?,
    ): Library? {
        return localLibraries.firstOrNull { it.id == savedLocalId } ?: localLibraries.firstOrNull()
    }

    // ─── User Actions ─────────────────────────────────────────────────────

    // The server URL and username fields keep exactly what was typed. Trimming
    // here ate every space as it was typed, so "john smith" could not be
    // entered. Connect trims both ends instead (see [trimmedForConnect]).
    fun onServerUrlChanged(value: String) {
        val host = serverHost(value)
        _uiState.update {
            it.copy(
                serverUrl = value,
                errorMessage = null,
                trustedFingerprintHost = host,
                savedFingerprint = settingsManager.savedFingerprint(host),
            )
        }
    }

    fun onUsernameChanged(value: String) {
        _uiState.update { it.copy(username = value, errorMessage = null) }
    }

    fun onPasswordChanged(value: String) {
        _uiState.update { it.copy(password = value, errorMessage = null) }
    }

    fun onUseApiTokenChanged(value: Boolean) {
        _uiState.update { it.copy(useApiToken = value, errorMessage = null) }
    }

    fun onApiTokenChanged(value: String) {
        _uiState.update { it.copy(apiToken = value, errorMessage = null) }
    }

    fun onAllowSelfSignedChanged(value: Boolean) {
        _uiState.update { it.copy(allowSelfSignedCertificates = value) }
        viewModelScope.launch {
            settingsManager.updateSettings { it.copy(allowSelfSignedCertificates = value) }
        }
    }

    fun resetTrustedCertificateFingerprint() {
        val host = _uiState.value.trustedFingerprintHost
        if (host.isNullOrBlank()) {
            _uiState.update { it.copy(errorMessage = "Set a valid server URL before resetting trust") }
            return
        }

        settingsManager.clearTrustedCertificateFingerprint(host)
        _uiState.update {
            it.copy(
                savedFingerprint = SavedFingerprint.NONE,
                successMessage = "Trusted certificate fingerprint reset for $host",
                errorMessage = null,
            )
        }
    }

    // ─── Appearance Settings ──────────────────────────────────────────────

    fun setThemeMode(mode: ThemeMode) {
        _uiState.update { it.copy(themeMode = mode) }
        viewModelScope.launch {
            settingsManager.updateSettings { it.copy(themeMode = mode) }
        }
    }

    // ─── Auto-Rewind Settings ─────────────────────────────────────────────

    fun setAutoRewindEnabled(enabled: Boolean) {
        _uiState.update { it.copy(autoRewindEnabled = enabled) }
        viewModelScope.launch {
            settingsManager.updateSettings { it.copy(autoRewindEnabled = enabled) }
        }
    }

    fun setAutoRewindMode(mode: String) {
        _uiState.update { it.copy(autoRewindMode = mode) }
        viewModelScope.launch {
            settingsManager.updateSettings { it.copy(autoRewindMode = mode) }
        }
    }

    fun setAutoRewindSeconds(seconds: Int) {
        _uiState.update { it.copy(autoRewindSeconds = seconds) }
        viewModelScope.launch {
            settingsManager.updateSettings { it.copy(autoRewindSeconds = seconds) }
        }
    }

    // ─── Sleep Timer Settings ─────────────────────────────────────────────

    /**
     * Stores the user's choice. EffectiveSettings decides whether the engine
     * acts on it, so a free user can toggle this and keep the setting for when
     * they unlock rather than being told no.
     */
    fun setSkipSilenceEnabled(enabled: Boolean) {
        _uiState.update { it.copy(skipSilenceEnabled = enabled) }
        viewModelScope.launch {
            settingsManager.updateSettings { it.copy(skipSilenceEnabled = enabled) }
            playbackManager.applySkipSilence()
        }
    }

    fun setSleepTimerMotionEnabled(enabled: Boolean) {
        _uiState.update { it.copy(sleepTimerMotionEnabled = enabled) }
        viewModelScope.launch {
            settingsManager.updateSettings { it.copy(sleepTimerMotionEnabled = enabled) }
        }
    }

    /**
     * Saves the setting, then applies it to downloads already queued: turning
     * it off starts a queue that was waiting for Wi-Fi, turning it on stops a
     * book downloading over mobile data unless the user sent it that way.
     */
    fun setDownloadOnWifiOnly(enabled: Boolean) {
        _uiState.update { it.copy(downloadOnWifiOnly = enabled) }
        viewModelScope.launch {
            settingsManager.updateSettings { it.copy(downloadOnWifiOnly = enabled) }
            downloadManager.onWifiOnlyChanged()
        }
    }

    fun toggleIncludeArchivedInStats() {
        val enabled = !_uiState.value.includeArchivedInStats
        _uiState.update { it.copy(includeArchivedInStats = enabled) }
        viewModelScope.launch {
            settingsManager.updateSettings { it.copy(includeArchivedInStats = enabled) }
        }
    }

    fun setSleepTimerShakeResetEnabled(enabled: Boolean) {
        _uiState.update { it.copy(sleepTimerShakeResetEnabled = enabled) }
        viewModelScope.launch {
            settingsManager.updateSettings { it.copy(sleepTimerShakeResetEnabled = enabled) }
        }
    }

    fun setSleepTimerRewindSeconds(seconds: Int) {
        _uiState.update { it.copy(sleepTimerRewindSeconds = seconds) }
        viewModelScope.launch {
            settingsManager.updateSettings { it.copy(sleepTimerRewindSeconds = seconds) }
        }
    }

    fun connect() {
        val state = _uiState.value.trimmedForConnect()

        if (state.serverUrl.isBlank()) {
            _uiState.update { it.copy(errorMessage = "Please enter a server URL") }
            return
        }
        if (state.useApiToken) {
            if (state.apiToken.isBlank()) {
                _uiState.update { it.copy(errorMessage = "Please enter an API token") }
                return
            }
        } else {
            if (state.username.isBlank() || state.password.isBlank()) {
                _uiState.update { it.copy(errorMessage = "Please enter username and password") }
                return
            }
        }

        // A mutation: invalidates every startup validation side effect AND
        // any in-flight observational banner (Refresh/Test/Sync) before the
        // new login coroutine can yield, including same-token reconnects.
        val uiGeneration = authUiGeneration.beginMutation()

        viewModelScope.launch {
            // Login, the settings activation, and loadLibraries stay inside the
            // lock so Connect/Disconnect/Refresh stay mutually exclusive for
            // those steps. syncNow() (a full library sync) and
            // checkServerReachable() run AFTER the lock is released — holding
            // the mutex across them left Disconnect dead for minutes. Both are
            // still generation-guarded, so a superseded Connect never runs them.
            var runPostLoginSync = false

            authUiOperationMutex.withLock {
                if (!authUiGeneration.isMutationCurrent(uiGeneration)) return@withLock
            updateAuthUi(uiGeneration) {
                it.copy(
                    isConnecting = true,
                    errorMessage = null,
                    successMessage = null,
                    connectionStatusText = "Connecting...",
                )
            }

            // Re-read the latest field values inside the coroutine. The snapshot
            // captured before launch can be stale if the user edited the URL,
            // username, or token between tapping Connect and this point, which
            // would otherwise log in to (and persist) the wrong server.
            val s = _uiState.value.trimmedForConnect()

            try {
                val passwordOutcome = if (s.useApiToken) {
                    null
                } else {
                    val hadStoredToken = !settingsManager.getAuthToken().isNullOrBlank()
                    // Snapshot the stored username BEFORE the login attempt —
                    // ApiService.login writes the attempted username into
                    // settings up front, so reading it afterward would always
                    // match trivially.
                    val storedUsername = settingsManager.currentSettings.username
                    resolvePasswordLogin(
                        credentialLogin = {
                            apiService.login(s.serverUrl, s.username, s.password)
                        },
                        hadStoredToken = hadStoredToken,
                        usernameMatchesStored = s.username.trim() == storedUsername.trim(),
                        validateRetainedToken = {
                            validateRetainedSession()
                        },
                    )
                }
                val success = passwordOutcome == PasswordLoginOutcome.NEW_SESSION ||
                    passwordOutcome == PasswordLoginOutcome.RETAINED_SESSION ||
                    (s.useApiToken && apiService.loginWithToken(s.serverUrl, s.apiToken))

                if (!authUiGeneration.isMutationCurrent(uiGeneration)) return@withLock
                if (success) {
                    // RETAINED_SESSION means the typed server never answered and
                    // the session that validated belongs to the STORED server
                    // (login() already rolled settings back to it). Persisting or
                    // displaying the typed URL would pair that server's token
                    // with a different host, and the next validation against the
                    // wrong host could 401 and clear a still-valid credential.
                    val retained = passwordOutcome == PasswordLoginOutcome.RETAINED_SESSION
                    val (sessionServerUrl, sessionUsername) = sessionIdentityForOutcome(
                        retained = retained,
                        typedServerUrl = s.serverUrl,
                        typedUsername = s.username,
                        storedServerUrl = settingsManager.currentSettings.serverUrl,
                        storedUsername = settingsManager.currentSettings.username,
                    )
                    updateAuthUi(uiGeneration) {
                        it.copy(
                            appMode = AppMode.AUDIOBOOKSHELF,
                            isConnected = true,
                            isConnecting = false,
                            serverUrl = sessionServerUrl,
                            username = sessionUsername,
                            connectionStatusText = "Connected to $sessionServerUrl",
                            successMessage = if (retained) {
                                "Connected with saved session"
                            } else {
                                "Successfully connected!"
                            },
                            password = "",
                            apiToken = "", // Clear token after successful login
                        )
                    }

                    activateSessionAfterLogin(
                        // Persist server mode before choosing a library. Otherwise
                        // loadLibraries deliberately refuses to replace the active
                        // local-folder selection and fresh login stays on Local.
                        activateAudiobookshelf = {
                            if (authUiGeneration.isMutationCurrent(uiGeneration)) {
                                settingsManager.updateSettings {
                                    it.copy(
                                        appMode = AppMode.AUDIOBOOKSHELF,
                                        serverUrl = sessionServerUrl,
                                        username = if (s.useApiToken) "" else sessionUsername,
                                        useApiToken = if (retained) it.useApiToken else s.useApiToken,
                                    )
                                }
                            }
                        },
                        // Establish the active library before importing progress so
                        // Home observes the correct library as the database fills.
                        loadLibraries = {
                            if (authUiGeneration.isMutationCurrent(uiGeneration)) loadLibraries()
                        },
                    )
                    runPostLoginSync = true
                } else {
                    updateAuthUi(uiGeneration) {
                        it.copy(
                            isConnected = false,
                            isConnecting = false,
                            connectionStatusText = if (passwordOutcome == PasswordLoginOutcome.UNREACHABLE) {
                                "Server unreachable"
                            } else {
                                "Connection failed"
                            },
                            errorMessage = when (passwordOutcome) {
                                PasswordLoginOutcome.UNREACHABLE ->
                                    "Could not reach the server. Your saved session was kept."
                                else -> apiService.lastError
                                    ?: if (s.useApiToken) "Invalid API token."
                                       else "Login failed. Check your credentials and server URL."
                            },
                        )
                    }
                }
            } catch (e: Exception) {
                updateAuthUi(uiGeneration) {
                    it.copy(
                        isConnected = false,
                        isConnecting = false,
                        connectionStatusText = "Connection failed",
                        errorMessage = "Connection error: ${e.message}",
                    )
                }
            }
            }

            if (runPostLoginSync) {
                try {
                    syncAfterLogin(
                        syncNow = {
                            if (authUiGeneration.isMutationCurrent(uiGeneration)) syncManager.syncNow()
                        },
                        checkServerReachable = {
                            if (authUiGeneration.isMutationCurrent(uiGeneration)) {
                                connectivityMonitor.checkServerReachable()
                            }
                        },
                    )
                } catch (e: Exception) {
                    // The connection itself already succeeded and the UI already
                    // reflects that — a failure here is a background sync hiccup,
                    // not a login failure, so it is logged rather than surfaced
                    // as a connection error.
                    Log.e("SettingsViewModel", "connect: Post-login sync failed", e)
                }
            }
        }
    }

    fun disconnect() {
        // A mutation: checked only against the auth generation, so a
        // Refresh/Test/Sync tap running concurrently (or queued behind the
        // same mutex) can never cancel this confirmed logout (issue #14
        // round 3 — the fix for the P2-2 regression).
        val uiGeneration = authUiGeneration.beginMutation()
        viewModelScope.launch {
            runConfirmedDisconnectOperation(
                authOperationMutex = authUiOperationMutex,
                isCurrent = { authUiGeneration.isMutationCurrent(uiGeneration) },
            ) {
                try {
                    disconnectSessionGuarded(
                        appMode = _uiState.value.appMode,
                        captureSession = apiService::currentAuthSession,
                        resetNowPlaying = playbackManager::resetNowPlayingForDisconnect,
                        logoutIfCurrent = { apiService.logoutIfCurrentSession(it) },
                        holdsRemoteBook = playbackManager.holdsRemoteBook(),
                        raiseDisconnectBarrier = playbackManager::raiseDisconnectBarrier,
                        lowerDisconnectBarrier = playbackManager::lowerDisconnectBarrier,
                    )
                    updateAuthUi(uiGeneration) {
                        it.copy(
                            isConnected = false,
                            connectionStatusText = "Not connected",
                            successMessage = "Disconnected successfully",
                            password = "",
                            errorMessage = null,
                        )
                    }
                } catch (e: Exception) {
                    updateAuthUi(uiGeneration) {
                        it.copy(errorMessage = "Error disconnecting: ${e.message}")
                    }
                }
            }
        }
    }

    fun refreshConnection() {
        // Refresh is an OBSERVATIONAL auth-UI operation, not a mutation: it
        // advances only the banner generation, never the auth generation
        // (issue #14 round 3 — the fix for the P2-2 regression). Round 2
        // made it advance authUiGeneration directly, which fixed Refresh
        // stomping a stale Sync banner but broke the reverse: a confirmed
        // Disconnect queued behind Refresh's mutex hold could have its own
        // isCurrent check invalidated by a Refresh/Test/Sync tap that landed
        // while it waited, silently skipping the logout. The auth
        // generation now moves only for Connect/Disconnect, so no
        // observational tap can ever cancel one.
        val generation = authUiGeneration.beginObservational()
        viewModelScope.launch {
            authUiOperationMutex.withLock {
                if (!authUiGeneration.isObservationalCurrent(generation)) return@withLock
            updateBannerUi(generation) {
                it.copy(errorMessage = null, successMessage = null, isConnecting = true)
            }
            try {
                val hasToken = settingsManager.getAuthToken()?.isNotEmpty() == true
                if (!hasToken) {
                    updateBannerUi(generation) {
                        it.copy(
                            isConnecting = false,
                            isConnected = false,
                            connectionStatusText = "No auth token — please reconnect",
                        )
                    }
                    return@withLock
                }
                // validateStoredTokenSession() returning null (no stored token,
                // or a verdict discarded because a concurrent auth mutation
                // moved the session) and a superseded generation both used to
                // bail out here with isConnecting left true forever — the
                // finally below is what actually resets it.
                val validation = apiService.validateStoredTokenSession() ?: return@withLock
                if (!validationResultIsCurrent(generation.auth, validation) ||
                    !authUiGeneration.isObservationalCurrent(generation)
                ) return@withLock
                dispatchStoredValidation(
                    result = validation.result,
                    onValid = {
                        updateBannerUi(generation) {
                            it.copy(
                                isConnecting = false,
                                isConnected = true,
                                connectionStatusText = "Connected to ${validation.session.serverUrl}",
                                successMessage = "Connection refreshed",
                                errorMessage = null,
                            )
                        }
                        if (validationResultIsCurrent(generation.auth, validation) &&
                            authUiGeneration.isObservationalCurrent(generation)
                        ) {
                            loadLibraries()
                        }
                    },
                    clearInvalidSession = {
                        apiService.logoutIfCurrentSession(validation.session)
                    },
                    onInvalidCleared = {
                        updateBannerUi(generation) {
                            it.copy(
                                isConnecting = false,
                                isConnected = false,
                                connectionStatusText = "Session expired — please reconnect",
                                successMessage = null,
                                errorMessage = "Token expired — please reconnect",
                            )
                        }
                    },
                    onUnreachable = {
                        updateBannerUi(generation) {
                            it.copy(
                                isConnecting = false,
                                isConnected = false,
                                connectionStatusText = "Server unreachable — will retry automatically",
                                successMessage = null,
                                errorMessage = "Could not reach the server. Your saved session was kept.",
                            )
                        }
                    },
                )
            } catch (e: Exception) {
                updateBannerUi(generation) {
                    it.copy(
                        isConnecting = false,
                        errorMessage = "Refresh failed: ${e.message}",
                    )
                }
            } finally {
                // Belt-and-suspenders for the two early-return paths above: no
                // matter how this block exits, isConnecting must not stay true.
                // A no-op for every path that already set it false explicitly.
                updateBannerUi(generation) { it.copy(isConnecting = false) }
            }
            }
        }
    }

    fun testConnection() {
        if (!_uiState.value.isConnected) {
            _uiState.update { it.copy(errorMessage = "Not connected. Please connect first.") }
            return
        }

        // Test Connection is an OBSERVATIONAL auth-UI operation, not a
        // mutation — see the comment on refreshConnection() for why it must
        // advance only the banner generation, never the auth generation
        // (issue #14 round 3 — the fix for the P2-2 regression).
        val generation = authUiGeneration.beginObservational()
        viewModelScope.launch {
            authUiOperationMutex.withLock {
                if (!authUiGeneration.isObservationalCurrent(generation)) return@withLock
            updateBannerUi(generation) { it.copy(errorMessage = null, successMessage = null) }

            try {
                val validation = apiService.validateStoredTokenSession() ?: return@launch
                if (!validationResultIsCurrent(generation.auth, validation) ||
                    !authUiGeneration.isObservationalCurrent(generation)
                ) return@launch
                dispatchStoredValidation(
                    result = validation.result,
                    onValid = {
                        updateBannerUi(generation) {
                            it.copy(successMessage = "Connection test successful!")
                        }
                    },
                    clearInvalidSession = {
                        apiService.logoutIfCurrentSession(validation.session)
                    },
                    onInvalidCleared = {
                        updateBannerUi(generation) {
                            it.copy(
                                errorMessage = "Connection test failed. Token expired.",
                                isConnected = false,
                                connectionStatusText = "Disconnected (token expired)",
                            )
                        }
                    },
                    onUnreachable = {
                        updateBannerUi(generation) {
                            it.copy(
                                errorMessage = "Connection test could not reach the server. Your saved session was kept.",
                                isConnected = false,
                                connectionStatusText = "Server unreachable — will retry automatically",
                            )
                        }
                    },
                )
            } catch (e: Exception) {
                updateBannerUi(generation) {
                    it.copy(errorMessage = "Connection test error: ${e.message}")
                }
            }
            }
        }
    }

    fun syncNow() {
        if (!_uiState.value.isConnected) {
            _uiState.update { it.copy(errorMessage = "Not connected. Please connect first.") }
            return
        }

        // Manual sync is an OBSERVATIONAL auth-UI operation, not a mutation
        // — see the comment on refreshConnection() for why it must advance
        // only the banner generation, never the auth generation (issue #14
        // round 3 — the fix for the P2-2 regression: a slow manual sync
        // tapped while a confirmed Disconnect is queued behind Refresh's
        // mutex hold must never be able to cancel that logout).
        val generation = authUiGeneration.beginObservational()
        viewModelScope.launch {
            updateBannerUi(generation) { it.copy(errorMessage = null, successMessage = null) }
            try {
                // syncNow() doesn't throw for a failed remote result. It
                // records the failure in the returned SyncNowResult instead
                // of throwing, so read that record rather than assuming a
                // clean return means success — and render THAT record, never
                // a reread of settingsManager.currentSettings, which a
                // concurrent periodic sync could overwrite in between and
                // make this tap report the background attempt's outcome.
                val outcome = runGuardedManualSync(
                    isCurrent = { authUiGeneration.isObservationalCurrent(generation) },
                    syncNow = { syncManager.syncNow() },
                )
                if (outcome != null) {
                    updateBannerUi(generation) {
                        it.copy(successMessage = outcome.successMessage, errorMessage = outcome.errorMessage)
                    }
                }
            } catch (e: Exception) {
                updateBannerUi(generation) { it.copy(errorMessage = "Sync failed: ${e.message}") }
            }
        }
    }

    fun clearCache() {
        viewModelScope.launch {
            _uiState.update { it.copy(errorMessage = null, successMessage = null) }

            try {
                // Only clear ABS-source library/audiobook cache — NOT progress, downloads,
                // pending syncs, or Local Library configuration. clearAllTables() would wipe
                // playback positions, download records, the offline queue, and any folders
                // the user added in Local mode, causing silent data loss.
                clearServerLibraryCache(
                    deleteBooks = audioBookDao::deleteAudiobookshelf,
                    deleteLibraries = libraryDao::deleteAudiobookshelf,
                    deleteAuthors = libraryAuthorDao::deleteAll,
                )
                _uiState.update { it.copy(successMessage = "Cache cleared successfully") }
            } catch (e: Exception) {
                _uiState.update { it.copy(errorMessage = "Failed to clear cache: ${e.message}") }
            }
        }
    }

    fun dismissError() {
        _uiState.update { it.copy(errorMessage = null) }
    }

    fun dismissSuccess() {
        _uiState.update { it.copy(successMessage = null) }
    }

    fun toggleAnomalies() {
        viewModelScope.launch {
            unhingedRepository.updateSettings { it.copy(anomaliesEnabled = !it.anomaliesEnabled) }
        }
    }

    fun toggleWhispers() {
        viewModelScope.launch {
            unhingedRepository.updateSettings { it.copy(whispersEnabled = !it.whispersEnabled) }
        }
    }

    fun toggleReduceMotion() {
        viewModelScope.launch {
            unhingedRepository.updateSettings { it.copy(reduceMotionRequested = !it.reduceMotionRequested) }
        }
    }

    // ─── Equalizer ───────────────────────────────────────────────────────

    fun toggleEq() {
        val newEnabled = !_uiState.value.eqEnabled
        playbackManager.setEqEnabled(newEnabled)
        viewModelScope.launch {
            settingsManager.updateSettings { it.copy(eqEnabled = newEnabled) }
        }
    }

    fun setEqBandGain(band: Int, gainMillibels: Int) {
        playbackManager.setEqBandGain(band, gainMillibels)
        viewModelScope.launch {
            settingsManager.updateSettings { it.copy(eqBandGains = playbackManager.eqBandGains.value) }
        }
    }

    fun resetEq() {
        val bandCount = _uiState.value.eqBandGains.size
        for (i in 0 until bandCount) {
            playbackManager.setEqBandGain(i, 0)
        }
        viewModelScope.launch {
            settingsManager.updateSettings { it.copy(eqBandGains = List(bandCount) { 0 }) }
        }
    }

    // ─── Feedback Report ─────────────────────────────────────────────────

    fun onReportTypeChanged(type: ReportType) {
        _uiState.update { it.copy(reportType = type) }
    }

    fun onIncludeLogsChanged(include: Boolean) {
        _uiState.update { it.copy(includeLogsInReport = include) }
    }

    /**
     * Builds the full report body with device diagnostics and optionally logcat,
     * then invokes [onReady] with (subject, body) on the main thread so the
     * composable can launch the email intent.
     */
    fun buildReport(onReady: (subject: String, body: String) -> Unit) {
        val state = _uiState.value
        _uiState.update { it.copy(isCollectingReport = true) }

        viewModelScope.launch {
            try {
                val subject = "${state.reportType.subjectPrefix} ${getAppVersion()}"
                val diagnostics = buildDiagnostics(state)
                val logs = if (state.includeLogsInReport) collectLogcat() else null

                val body = buildString {
                    appendLine("--- ${state.reportType.label} ---")
                    appendLine()
                    appendLine("[Describe the issue or request here]")
                    appendLine()
                    appendLine()
                    appendLine("Device and App Info")
                    append(diagnostics)
                    if (logs != null) {
                        appendLine()
                        appendLine()
                        appendLine("Recent Logs (last 500 lines)")
                        appendLine(logs)
                    }
                }

                onReady(subject, body)
            } finally {
                // Always clear the flag so the "collecting" spinner can never get
                // stuck if the build throws or the coroutine is cancelled.
                _uiState.update { it.copy(isCollectingReport = false) }
            }
        }
    }

    private suspend fun buildDiagnostics(state: UiState): String {
        val settings = settingsManager.currentSettings
        val lastSync = syncManager.lastSync.value.atAge(System.currentTimeMillis())
        return renderDiagnostics(
            DiagnosticsSnapshot(
                appVersion = getAppVersion(),
                buildType = BuildConfig.BUILD_TYPE,
                device = "${Build.MANUFACTURER} ${Build.MODEL}",
                androidVersion = "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
                connection = state.connectionStatusText,
                appMode = settings.appMode,
                serverLibraryId = settings.selectedLibraryId,
                localLibraryId = settings.selectedLocalLibraryId,
                libraryCount = libraryDao.countAll(),
                bookCount = audioBookDao.countAll(),
                activeLibraryBookCount = settings.activeLibraryId
                    ?.let { audioBookDao.countByLibrary(it) } ?: 0,
                lastSync = describeLastSync(lastSync),
                eqEnabled = state.eqEnabled,
                autoRewind = if (state.autoRewindEnabled) {
                    "${state.autoRewindMode} (${state.autoRewindSeconds}s)"
                } else {
                    "Off"
                },
                sleepMotion = state.sleepTimerMotionEnabled,
                sleepShake = state.sleepTimerShakeResetEnabled,
            )
        )
    }

    private suspend fun collectLogcat(): String = withContext(Dispatchers.IO) {
        try {
            val process = Runtime.getRuntime().exec(
                arrayOf("logcat", "-d", "-t", "500", "--pid=${android.os.Process.myPid()}")
            )
            process.inputStream.bufferedReader().use { it.readText() }
        } catch (e: Exception) {
            "(Failed to collect logs: ${e.message})"
        }
    }

    // ─── Library Selection ──────────────────────────────────────────────

    private suspend fun loadLibraries() {
        try {
            // This is the Audiobookshelf library selector, so load only ABS
            // libraries from cache — never Local folder roots. getAll() would
            // include local roots, and on the offline path (where the server
            // sync below returns nothing) they would leak into the ABS selector,
            // letting the user persist a local id as selectedLibraryId without
            // switching appMode and leaving ABS-scoped screens empty.
            var libs = libraryRepository.getAudiobookshelf()

            // Sync from server if possible (server returns ABS libraries only)
            try {
                libs = settingsLibrariesAfterServerSync(
                    cached = libs,
                    result = libraryRepository.syncFromServer(),
                )
            } catch (_: Exception) {
                // Use cached
            }

            // Restore persisted selection, fall back to first available
            val appMode = settingsManager.currentSettings.appMode
            val savedId = settingsManager.currentSettings.selectedLibraryId
            val selected = libs.firstOrNull { it.id == savedId } ?: libs.firstOrNull()

            // Keep the persisted selection in sync with the effective default,
            // but ONLY in Audiobookshelf mode. In LOCAL mode selectedLibraryId
            // points at a local library the ABS selector can't see, so the
            // fallback above would be a server library — persisting it here
            // hijacks the app-wide selection and makes Home/Library show server
            // books in local mode (the "Nine Lives shows server books" bug).
            if (shouldPersistAbsSelection(appMode, selected?.id, savedId)) {
                settingsManager.updateSettings { it.copy(selectedLibraryId = selected!!.id) }
            }

            _uiState.update {
                // A rename the collector saw while this load ran wins over the
                // older snapshot this load started from (#81).
                val named = withCachedLibraryNames(libs, latestCachedLibraries)
                it.copy(
                    libraries = named,
                    selectedLibrary = selected?.let { s -> named.firstOrNull { l -> l.id == s.id } ?: s },
                )
            }
        } catch (_: Exception) {
            // Non-critical — library selector just won't appear
        }
    }

    fun onLibrarySelected(library: Library) {
        _uiState.update { it.copy(selectedLibrary = library) }
        viewModelScope.launch {
            // Persist selection so the whole app picks it up
            settingsManager.updateSettings { it.copy(selectedLibraryId = library.id) }
        }
    }

    // ─── Helpers ──────────────────────────────────────────────────────────

    private fun getAppVersion(): String {
        val versionName = com.ninelivesaudio.app.BuildConfig.VERSION_NAME
        val versionCode = com.ninelivesaudio.app.BuildConfig.VERSION_CODE
        return "v$versionName ($versionCode)"
    }
}

// ─── Init-path decisions (internal for testability) ───────────────────────

/**
 * Whether to populate the cached library selector after validating the stored
 * token. VALID and UNREACHABLE both keep the session, so the cache-backed
 * selector should appear (UNREACHABLE means offline / airplane mode, where the
 * selector is still useful and requires no network). INVALID means the token was
 * rejected and the user was logged out, so there is nothing to load.
 */
/** [shown] with each library's name taken from [cached] where the ids match. */
internal fun withCachedLibraryNames(shown: List<Library>, cached: List<Library>): List<Library> {
    if (shown.isEmpty() || cached.isEmpty()) return shown
    val names = cached.associate { it.id to it.name }
    return shown.map { library ->
        val name = names[library.id]
        if (name == null || name == library.name) library else library.copy(name = name)
    }
}

internal fun shouldLoadCachedLibrariesAfterValidation(result: TokenValidationResult): Boolean =
    result != TokenValidationResult.INVALID

/** A complete server response is authoritative, including an empty library list. */
internal fun settingsLibrariesAfterServerSync(
    cached: List<Library>,
    result: RemoteResult<List<Library>>,
): List<Library> = when (result) {
    is RemoteResult.Ok -> result.value
    is RemoteResult.Partial,
    is RemoteResult.Failed -> cached
}

internal fun shouldApplyStoredValidation(
    result: TokenValidationResult,
    uiGenerationUnchanged: Boolean,
    authSessionCurrent: Boolean,
): Boolean = when (result) {
    TokenValidationResult.VALID,
    TokenValidationResult.INVALID,
    TokenValidationResult.UNREACHABLE -> uiGenerationUnchanged && authSessionCurrent
}

internal suspend fun dispatchStoredValidation(
    result: TokenValidationResult,
    onValid: suspend () -> Unit,
    clearInvalidSession: suspend () -> Boolean,
    onInvalidCleared: suspend () -> Unit,
    onUnreachable: suspend () -> Unit,
) {
    when (result) {
        TokenValidationResult.VALID -> onValid()
        TokenValidationResult.INVALID -> {
            if (clearInvalidSession()) onInvalidCleared()
        }
        TokenValidationResult.UNREACHABLE -> onUnreachable()
    }
}

/**
 * Populate a fresh authenticated session immediately instead of waiting for
 * the periodic sync that may have already run before credentials existed.
 */
/**
 * The mutex-held half of a successful login: persisting the server mode
 * before choosing a library, then establishing the active library. Kept
 * inside authUiOperationMutex so Connect/Disconnect/Refresh stay mutually
 * exclusive for these two steps.
 */
/** The two banner fields syncNow() writes into UiState once a sync attempt returns. */
internal data class SyncNowOutcome(val successMessage: String?, val errorMessage: String?)

/**
 * SyncManager.syncNow() never throws for a failed remote fetch. The failure
 * is recorded as data in [LastSyncRecord], not surfaced as an exception. A
 * clean return from syncNow() is therefore not proof of success: the caller
 * has to read the record it just wrote and report what actually happened, or
 * an HTTP 500 on /libraries shows up in diagnostics as FAILED while the
 * screen says "Sync completed successfully."
 *
 * [SyncNowResult.attempt] being anything other than [SyncAttempt.RAN] means
 * syncNow() returned without doing any work at all (its own gate failed, or
 * another sync already held the mutex) — [SyncNowResult.record] is then
 * always null for that case and must not be treated as this call's result.
 *
 * [SyncNowResult.record] being null while [SyncNowResult.attempt] is
 * [SyncAttempt.RAN] renders as a failure ("Sync failed: no result
 * recorded"), not a success. SyncManager's toSyncNowResult() no longer
 * produces this combination at all — a truthful FAILED record is
 * synthesized at the source whenever nothing else was recorded (issue #14
 * round 2, finding P2-1) — but this render path stays defensive anyway
 * rather than reaching for the earlier "no sync has ever completed, e.g.
 * fresh install" success fallback: that fallback let an unexpected failure
 * masquerade as success in exactly the shape codex's round-2 review caught,
 * and reusing the existing "Sync failed: ..." wording here costs nothing.
 *
 * [SyncNowResult.persisted] being false (the outcome record failed to save
 * to disk) does NOT change which message renders here — [record] is still
 * the truthful in-memory answer for what this attempt did, and the user
 * taps "Sync Now" to find out whether IT worked, not whether the diagnostics
 * log survived a storage hiccup. The failed write is logged internally
 * instead (see SyncManager.syncNow()).
 */
internal fun syncNowOutcome(result: SyncNowResult): SyncNowOutcome = when (result.attempt) {
    SyncAttempt.SKIPPED_BUSY -> SyncNowOutcome(
        successMessage = null,
        errorMessage = "Sync already in progress. Try again in a moment.",
    )
    SyncAttempt.SKIPPED_NOT_READY -> SyncNowOutcome(
        successMessage = null,
        errorMessage = "Sync did not run. Check your connection and try again.",
    )
    // Only a background check returns this. Sync Now always runs a full sync.
    SyncAttempt.CHECKED_NOTHING_TO_RECORD -> SyncNowOutcome(
        successMessage = "Library is up to date",
        errorMessage = null,
    )
    SyncAttempt.DISCARDED_SERVER_CHANGED -> SyncNowOutcome(
        successMessage = null,
        errorMessage = "The server changed while syncing. Sync again to refresh the new server.",
    )
    SyncAttempt.RAN -> when (val record = result.record) {
        // Defense in depth (issue #14 round 2, finding P2-1): a RAN attempt
        // should never actually reach here with no record at all — see the
        // doc comment above — but if it ever does anyway, fail closed
        // rather than claim a success nobody can verify.
        null -> SyncNowOutcome(successMessage = null, errorMessage = "Sync failed: no result recorded")
        else -> when (record.result) {
            SyncResult.SUCCESS -> SyncNowOutcome(successMessage = "Sync completed successfully", errorMessage = null)
            SyncResult.PARTIAL -> SyncNowOutcome(
                successMessage = null,
                errorMessage = "Sync finished incomplete" + (record.failure?.let { ": $it" } ?: ""),
            )
            SyncResult.FAILED -> SyncNowOutcome(
                successMessage = null,
                errorMessage = "Sync failed" + (record.failure?.let { ": $it" } ?: ""),
            )
        }
    }
}

/**
 * Runs [operation] and returns its result only if [isCurrent] still holds by
 * the time it finishes. Every banner-writing auth-UI action on this screen
 * (Connect, Disconnect, Refresh, Test Connection, manual Sync) shares one
 * generation counter (authUiGeneration) so that whichever tap is newest
 * always wins, no matter which one finishes first. Before issue #14 round
 * 2's finding P2-2, only Connect and Disconnect actually advanced that
 * counter — Refresh and Test Connection captured it with a plain `.get()`
 * and stayed enabled during a sync, so a slow manual sync tapped before a
 * Refresh could still land its stale banner afterward: nothing had moved
 * the generation Refresh (or the sync itself) checked against. Connect and
 * Disconnect still use `.incrementAndGet()` directly rather than this
 * helper, since their own bodies need the mutex-guarded generation check
 * threaded through multiple steps — but the underlying invariant is
 * identical.
 *
 * [isCurrent] is evaluated AFTER [operation] completes, not before — the
 * whole point is to catch a generation change that happened WHILE the
 * operation was running, not just one that already happened before it
 * started.
 */
internal suspend fun <T> runGenerationGuarded(
    isCurrent: () -> Boolean,
    operation: suspend () -> T,
): T? {
    val result = operation()
    return if (isCurrent()) result else null
}

/**
 * The manual "Sync Now" flow: run the sync, then decide what to show — but
 * only if this tap is still the current auth-UI operation once the sync
 * finishes (see [runGenerationGuarded]; issue #14's adversarial review,
 * finding 2).
 *
 * Renders [SyncNowResult.record] returned by [syncNow] directly and never
 * rereads the shared settings store: a periodic sync can write its own
 * [LastSyncRecord] in the gap between this attempt finishing and a reread,
 * and the reread would then report that OTHER attempt's outcome as this
 * tap's result (finding 3). Returns null when superseded, meaning the
 * caller must write nothing.
 */
internal suspend fun runGuardedManualSync(
    isCurrent: () -> Boolean,
    syncNow: suspend () -> SyncNowResult,
): SyncNowOutcome? = runGenerationGuarded(isCurrent) { syncNowOutcome(syncNow()) }

internal suspend fun activateSessionAfterLogin(
    activateAudiobookshelf: suspend () -> Unit,
    loadLibraries: suspend () -> Unit,
) {
    activateAudiobookshelf()
    loadLibraries()
}

/**
 * The long-running tail of a successful login: a full library sync and a
 * reachability probe. Deliberately run AFTER authUiOperationMutex is
 * released — holding it across a full sync left Disconnect dead for the
 * sync's whole duration.
 */
internal suspend fun syncAfterLogin(
    syncNow: suspend () -> Unit,
    checkServerReachable: suspend () -> Unit,
) {
    syncNow()
    checkServerReachable()
}

/**
 * The server URL and username a successful connection may persist and display.
 * A retained session validated against the STORED server (login() rolled
 * settings back to it after the typed server never answered), so its identity
 * is the stored one. Pairing the retained token with the typed URL would let a
 * later validation against the wrong host 401 and clear a still-valid
 * credential. Only a genuinely new login owns the typed identity.
 */
internal fun sessionIdentityForOutcome(
    retained: Boolean,
    typedServerUrl: String,
    typedUsername: String,
    storedServerUrl: String,
    storedUsername: String,
): Pair<String, String> = if (retained) {
    storedServerUrl to storedUsername
} else {
    typedServerUrl to typedUsername
}

/**
 * The fields Connect sends: the typed server URL and username with stray spaces
 * cut from both ends. Spaces inside a username stay. The password is sent as
 * typed, since a space can be part of it.
 */
internal fun SettingsViewModel.UiState.trimmedForConnect(): SettingsViewModel.UiState =
    copy(serverUrl = serverUrl.trim(), username = username.trim())

/** What Settings can say about a host's trusted certificate fingerprint. */
enum class SavedFingerprint { NONE, SAVED, UNREADABLE }

/** A failed read is its own answer. "None saved" would promise first contact, and the connection refuses instead. */
internal fun SettingsManager.savedFingerprint(host: String?): SavedFingerprint = try {
    if (host == null || getTrustedCertificateFingerprint(host) == null) SavedFingerprint.NONE else SavedFingerprint.SAVED
} catch (e: Exception) {
    Log.e("SettingsViewModel", "The trusted fingerprint could not be read", e)
    SavedFingerprint.UNREADABLE
}

internal enum class PasswordLoginOutcome {
    NEW_SESSION,
    RETAINED_SESSION,
    FAILED,
    UNREACHABLE,
}

/**
 * A settings-load race in older builds could erase the server URL while the
 * encrypted auth token survived. Once the user restores that URL, prefer a
 * server-accepted retained token over a failed password attempt. This repairs
 * the session without discarding credentials that are actively playing media.
 *
 * Retained-session repair only ever runs for [CredentialLoginResult.UNREACHABLE]
 * — no verdict was reached, so the stored session might still be good. A
 * [CredentialLoginResult.REJECTED] attempt (wrong password, wrong user) is a
 * real answer from the server and must FAIL outright, even with a token
 * stored: falling back to the retained session there would silently report
 * success under the PREVIOUS user's session. The attempted username must also
 * match the stored one — an unreachable attempt against a different account
 * has no business repairing someone else's session.
 */
internal suspend fun resolvePasswordLogin(
    credentialLogin: suspend () -> CredentialLoginResult,
    hadStoredToken: Boolean,
    usernameMatchesStored: Boolean,
    validateRetainedToken: suspend () -> TokenValidationResult,
): PasswordLoginOutcome {
    return when (credentialLogin()) {
        CredentialLoginResult.SUCCESS -> PasswordLoginOutcome.NEW_SESSION
        CredentialLoginResult.REJECTED -> PasswordLoginOutcome.FAILED
        CredentialLoginResult.UNREACHABLE -> {
            if (!hadStoredToken || !usernameMatchesStored) return PasswordLoginOutcome.FAILED

            when (validateRetainedToken()) {
                TokenValidationResult.VALID -> PasswordLoginOutcome.RETAINED_SESSION
                TokenValidationResult.INVALID -> PasswordLoginOutcome.FAILED
                TokenValidationResult.UNREACHABLE -> PasswordLoginOutcome.UNREACHABLE
            }
        }
    }
}

/**
 * Whether the Audiobookshelf library selector may persist [selectedId] as the
 * app-wide `selectedLibraryId`. Only Audiobookshelf mode owns that value; in
 * LOCAL mode it belongs to the selected local library, and the ABS loader must
 * not overwrite it (doing so makes Home/Library show server books in local
 * mode). Also requires an actual change from [savedId].
 */
internal fun shouldPersistAbsSelection(
    appMode: AppMode,
    selectedId: String?,
    savedId: String?,
): Boolean = appMode == AppMode.AUDIOBOOKSHELF && selectedId != null && selectedId != savedId

// ─── Archive sweep decisions (internal for testability) ───────────────────

/**
 * The app can only manage a local library's books while it still holds a
 * persisted permission for the folder. Once the folder is removed the
 * permission is released, so the library's archived books are "orphaned":
 * they can no longer be rescanned/restored, only deleted.
 */
internal fun isLibraryFolderAccessible(
    folderUri: String?,
    accessibleFolderUris: Set<String>,
): Boolean = !folderUri.isNullOrBlank() && folderUri in accessibleFolderUris

/** Local libraries whose source folder the app can no longer access. */
internal fun orphanedLibraries(
    localLibraries: List<Library>,
    accessibleFolderUris: Set<String>,
): List<Library> =
    localLibraries.filter { !isLibraryFolderAccessible(it.folderUri, accessibleFolderUris) }

// ─── Scan result messaging (internal for testability) ──────────────────────

/**
 * What the local-folder-scan UI shows after a scan: [lastScanMessage] is the
 * always-visible per-folder summary, [successMessage] and [errorMessage] are
 * the dismissable banners above it, and exactly one of the two is non-null.
 */
internal data class ScanOutcome(
    val lastScanMessage: String,
    val successMessage: String?,
    val errorMessage: String?,
)

/**
 * A scan that found books can still have hit the depth or folder cap along
 * the way, or skipped a folder it could not read. Those errorMessages are
 * as actionable as an empty-scan explanation ("Pick a more specific folder")
 * and must not be discarded just because books were also found: the error
 * banner wins over the success banner whenever there is one, same as the
 * empty-scan case below. [countedAs] and [successMessage] let scan and
 * rescan share this wording ("imported" vs "found", plain vs "Rescan
 * complete: ").
 */
internal fun buildScanOutcome(
    scanResult: LocalLibraryScanner.ScanResult,
    countedAs: String,
    successMessage: (String) -> String = { it },
): ScanOutcome {
    val msg = "${scanResult.books.size} books $countedAs" +
        if (scanResult.skippedCount > 0) ", ${scanResult.skippedCount} skipped" else ""

    val warning = when {
        // A clean scan (no errors) that still found nothing needs an explanation,
        // not a cheerful zero.
        scanResult.books.isEmpty() && scanResult.errorMessages.isEmpty() ->
            "No books found in ${scanResult.foldersScanned} folders. Nine Lives looks " +
                "for folders with audio files inside. Check the folder layout guide in Settings."
        scanResult.errorMessages.isNotEmpty() -> summarizeScanWarnings(scanResult.errorMessages)
        else -> null
    }

    return ScanOutcome(
        lastScanMessage = msg,
        successMessage = if (warning != null) null else withArchiveHint(successMessage(msg), scanResult.archiveFileCount),
        errorMessage = warning?.let { withArchiveHint(it, scanResult.archiveFileCount) },
    )
}

/**
 * Points both library selectors at the libraries [settings] has saved, so a
 * pick made on another tab shows here and the local cleanup actions target
 * it. A saved id this screen does not know yet (a list still loading, or a
 * selection just cleared) leaves the current pick alone, and the list
 * observers resolve it when they next emit.
 */
internal fun SettingsViewModel.UiState.withSavedSelections(
    settings: AppSettings,
): SettingsViewModel.UiState = copy(
    selectedLibrary = libraries.firstOrNull { it.id == settings.selectedLibraryId } ?: selectedLibrary,
    selectedLocalLibrary = localLibraries.firstOrNull { it.id == settings.selectedLocalLibraryId }
        ?: selectedLocalLibrary,
)

/**
 * How the app-wide folder scan shows in Settings (#57). Running clears the
 * last result and shows "Scanning folder...". Finished shows the same
 * summary and banners the scan showed when it ran inside this screen, and
 * Add Folder also selects the library it just imported.
 */
internal fun SettingsViewModel.UiState.withLocalScan(
    scan: LocalScanState,
): SettingsViewModel.UiState = when (scan) {
    LocalScanState.Idle -> copy(isScanning = false)
    is LocalScanState.Running -> copy(isScanning = true, lastScanMessage = null, errorMessage = null)
    is LocalScanState.Finished -> {
        val rescan = scan.request is LocalScanRequest.Rescan
        val imported = scan.imported
        if (imported == null) {
            copy(
                isScanning = false,
                errorMessage = (if (rescan) "Rescan failed: " else "Scan failed: ") + scan.failure,
            )
        } else {
            val outcome = if (rescan) {
                buildScanOutcome(imported.scanResult, countedAs = "found") { "Rescan complete: $it" }
            } else {
                buildScanOutcome(imported.scanResult, countedAs = "imported")
            }
            val shown = copy(
                isScanning = false,
                lastScanMessage = outcome.lastScanMessage,
                successMessage = outcome.successMessage,
                errorMessage = outcome.errorMessage,
            )
            if (rescan) {
                shown
            } else {
                shown.copy(
                    selectedLocalLibrary = imported.library,
                    inaccessibleLocalLibraryIds = inaccessibleLocalLibraryIds - imported.library.id,
                )
            }
        }
    }
}

private fun withArchiveHint(message: String, archiveFileCount: Int): String {
    val hint = when (archiveFileCount) {
        0 -> return message
        1 -> "1 archive found. Extract it into a folder to import."
        else -> "$archiveFileCount archives found. Extract them into folders to import."
    }
    return "$message\n\n$hint"
}

internal fun scanFailureMessage(scanResult: LocalLibraryScanner.ScanResult): String =
    withArchiveHint(scanResult.errorMessages.joinToString("; "), scanResult.archiveFileCount)

internal fun failEmptyScanWithErrors(scanResult: LocalLibraryScanner.ScanResult) {
    if (scanResult.errorMessages.isNotEmpty() && scanResult.books.isEmpty()) {
        throw IllegalStateException(scanFailureMessage(scanResult))
    }
}

/** The first scan warning, plus a count of the rest so none of them are silently dropped. */
internal fun summarizeScanWarnings(errorMessages: List<String>): String {
    val first = errorMessages.first()
    return if (errorMessages.size > 1) {
        "$first (+${errorMessages.size - 1} more)"
    } else {
        first
    }
}
