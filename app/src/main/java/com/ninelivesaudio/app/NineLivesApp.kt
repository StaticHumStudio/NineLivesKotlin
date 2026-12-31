package com.ninelivesaudio.app

import android.app.Application
import android.content.Context
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import com.ninelivesaudio.app.data.remote.ApiService
import com.ninelivesaudio.app.data.remote.imageLoaderHttpClient
import com.ninelivesaudio.app.data.repository.LibraryRepository
import com.ninelivesaudio.app.entitlement.BillingManager
import com.ninelivesaudio.app.entitlement.EntitlementRepository
import com.ninelivesaudio.app.service.DownloadManager
import com.ninelivesaudio.app.service.PlaybackManager
import com.ninelivesaudio.app.service.PlaybackState
import com.ninelivesaudio.app.service.ConnectivityMonitor
import com.ninelivesaudio.app.service.SettingsManager
import com.ninelivesaudio.app.service.SyncManager
import com.ninelivesaudio.app.service.repairedLibrarySelections
import com.ninelivesaudio.app.service.keepingLatestPlaybackSpeed
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import org.acra.ReportField
import org.acra.config.dialog
import org.acra.config.mailSender
import org.acra.data.StringFormat
import org.acra.ktx.initAcra
import com.ninelivesaudio.app.widget.WidgetRefresher
import dagger.Lazy
import javax.inject.Inject

@HiltAndroidApp
class NineLivesApp : Application(), ImageLoaderFactory {

    @Inject
    lateinit var connectivityMonitorLazy: Lazy<ConnectivityMonitor>
    val connectivityMonitor: ConnectivityMonitor get() = connectivityMonitorLazy.get()

    @Inject
    lateinit var syncManagerLazy: Lazy<SyncManager>
    val syncManager: SyncManager get() = syncManagerLazy.get()

    @Inject
    lateinit var settingsManagerLazy: Lazy<SettingsManager>
    val settingsManager: SettingsManager get() = settingsManagerLazy.get()

    @Inject
    lateinit var libraryRepositoryLazy: Lazy<LibraryRepository>
    val libraryRepository: LibraryRepository get() = libraryRepositoryLazy.get()

    @Inject
    lateinit var apiServiceLazy: Lazy<ApiService>
    val apiService: ApiService get() = apiServiceLazy.get()

    @Inject
    lateinit var billingManagerLazy: Lazy<BillingManager>
    val billingManager: BillingManager get() = billingManagerLazy.get()

    @Inject
    lateinit var downloadManagerLazy: Lazy<DownloadManager>
    val downloadManager: DownloadManager get() = downloadManagerLazy.get()

    @Inject
    lateinit var playbackManagerLazy: Lazy<PlaybackManager>
    val playbackManager: PlaybackManager get() = playbackManagerLazy.get()

    @Inject
    lateinit var entitlementRepositoryLazy: Lazy<EntitlementRepository>
    val entitlementRepository: EntitlementRepository get() = entitlementRepositoryLazy.get()

    // The app's OkHttpClient carries the auth token, self-signed cert config, and
    // dynamic base URL, so cover requests authenticate like every other call.
    @Inject
    lateinit var okHttpClientLazy: Lazy<OkHttpClient>
    val okHttpClient: OkHttpClient get() = okHttpClientLazy.get()

    @Inject
    lateinit var widgetRefresherLazy: Lazy<WidgetRefresher>
    val widgetRefresher: WidgetRefresher get() = widgetRefresherLazy.get()

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        initAcra {
            buildConfigClass = BuildConfig::class.java
            reportFormat = StringFormat.JSON

            // Whitelist only safe fields to prevent leaking auth tokens,
            // server URLs, or user data via crash reports. Deliberately
            // excludes LOGCAT, SHARED_PREFERENCES, SETTINGS_*, and
            // THREAD_DETAILS which could contain sensitive information.
            reportContent = listOf(
                ReportField.REPORT_ID,
                ReportField.APP_VERSION_CODE,
                ReportField.APP_VERSION_NAME,
                ReportField.ANDROID_VERSION,
                ReportField.PHONE_MODEL,
                ReportField.BRAND,
                ReportField.PRODUCT,
                ReportField.BUILD,
                ReportField.STACK_TRACE,
                ReportField.CRASH_CONFIGURATION,
                ReportField.TOTAL_MEM_SIZE,
                ReportField.AVAILABLE_MEM_SIZE,
                ReportField.USER_COMMENT,
            )

            mailSender {
                mailTo = "Static@StaticHum.Studio"
                reportAsFile = true
                reportFileName = "NineLives_crash.txt"
            }

            dialog {
                text = getString(R.string.crash_dialog_text)
                commentPrompt = getString(R.string.crash_dialog_comment)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()

        // Android runs onCreate in every process the app has, including the
        // crash dialog's own ":acra" process. Everything below belongs to the
        // main process only. WorkManager, for one, is never set up in the
        // crash process, so the widget refresher scheduling work there threw
        // and took the crash dialog down with it. The dependencies above are
        // injected lazily, so the crash process does not even build them.
        if (!isMainAppProcess(getProcessName(), packageName)) return

        // No grandfather writer here, deliberately. The unconditional latch that
        // shipped in 2.0.2 was deleted for the free build. With PAID_ERA_CUTOFF
        // gone, `legacy_paid` is the only grandfather signal, so any writer in
        // this build would mark every post-flip install paid-for-life on first
        // launch and the paid tier would quietly stop existing. See
        // EntitlementPrefs. Do not add one back.

        // Bring Billing up now rather than lazily. queryPurchasesAsync has to run
        // on launch, and a lazily created manager would only exist once some
        // screen happened to ask for it.
        billingManager.start()

        // The library check timer runs only while the app is visible. The
        // process lifecycle covers every activity together, and its stop
        // waits a moment past the last activity so a rotation is not a trip
        // to the background. Registered here, before settings load, so the
        // first foreground entry is never missed: the flag is state, and the
        // timer reads it whenever SyncManager.start() gets to it. The server
        // ping follows the same flag, so nothing polls in the background.
        ProcessLifecycleOwner.get().lifecycle.addObserver(
            object : DefaultLifecycleObserver {
                override fun onStart(owner: LifecycleOwner) {
                    // Connectivity first: it re-reads the real network state,
                    // which the sync's entry check then reads.
                    connectivityMonitor.setAppForeground(true)
                    syncManager.setAppForeground(true)
                }
                override fun onStop(owner: LifecycleOwner) {
                    syncManager.setAppForeground(false)
                    connectivityMonitor.setAppForeground(false)
                    // A playing book saves its position now, not 10 seconds on.
                    playbackManager.onAppBackgrounded()
                }
            }
        )

        // Load settings from disk FIRST, then bring up everything that depends
        // on them. Order matters: the server URL and auth token must be in
        // place before any network call fires. Otherwise the first request
        // races against the empty placeholder base URL (http://localhost/) and
        // fails with ConnectException, which the app would misread as a
        // "session expired" / signed-out state on every cold start.
        appScope.launch {
            // Before any queue, resume or drain path can run. A provisional slot
            // claim stranded by a process death is invisible to the drain and can
            // never promote itself, so it would otherwise hold the free tier's
            // only download slot forever.
            downloadManager.cleanupStrandedClaims()
            // A persisted pause outlives the notification that carried its only
            // Resume control, so put the control back.
            downloadManager.restorePausedNotificationIfNeeded()

            startUpOnceSettingsAreReadable(
                loadSettings = { settingsManager.loadSettings() },
                storageUnavailable = settingsManager.storageUnavailable,
                bringUp = ::bringUpAfterSettings,
            )
        }

        // Re-resolve the download slot whenever entitlement is or becomes free.
        // Deliberately includes the initial emission rather than transitions
        // only, so a downgrade that happened while the app was dead is still
        // handled. Resolution reads only download rows and downloaded books,
        // a few small queries, and early-returns when there is nothing over
        // cap, so the common case never touches the worker.
        appScope.launch {
            entitlementRepository.state
                .map { it.isUnlocked }
                .distinctUntilChanged()
                .filter { unlocked -> !unlocked }
                .collect {
                    downloadManager.resolveSlotAfterEntitlementDrop()
                    // Revocation has to reach the LIVE player too. Without this
                    // a downgrade mid-book leaves premium EQ, boost and
                    // silence skipping running until the next load. Rendering
                    // parameters only, never a seek.
                    playbackManager.applyEntitlementToActivePlayback()
                }
        }
    }

    /** Everything that needs the saved settings, in order. Runs once per process, see [startUpOnceSettingsAreReadable]. */
    private suspend fun bringUpAfterSettings() {
        // Older builds healed Local mode by copying selectedLocalLibraryId
        // into selectedLibraryId. That destroyed the independent server
        // selection on existing installs. Repair only values that still
        // resolve to a known Local row, preserving valid and temporarily
        // uncached Audiobookshelf selections.
        val loadedSettings = settingsManager.currentSettings
        val repairedSettings = repairedLibrarySelections(
            settings = loadedSettings,
            libraries = libraryRepository.getAll(),
        )
        // Only ever reached with settings really read from disk, so this never
        // saves a "repair" of in-memory defaults over the real ones.
        if (repairedSettings != loadedSettings) {
            settingsManager.updateSettings { keepingLatestPlaybackSpeed(repairedSettings, it) }
        }
        apiService.initializeFromSettings()
        // serverUrl + token are now loaded, so it is safe to probe the
        // server and start syncing.
        connectivityMonitor.startMonitoring()
        // Downloads Android stopped in the background pick up again when
        // the app is open and the server answers.
        appScope.launch { downloadManager.restartQueueOnAppOpen() }
        // After an outage this can run long after launch, with a book already
        // loaded from Android Auto. That one stays.
        if (shouldRestoreAtStartup(playbackManager.currentBook.value != null, playbackManager.playbackState.value)) {
            playbackManager.restoreCurrentItem()
        }
        syncManager.start()
        // Widgets redraw on the app's own events from here on. Skipped
        // while the widgets are switched off for a release.
        if (BuildConfig.WIDGETS_ENABLED) widgetRefresher.start(appScope)
    }

    override fun onTerminate() {
        if (isMainAppProcess(getProcessName(), packageName)) {
            connectivityMonitor.stopMonitoring()
            syncManager.stop()
        }
        super.onTerminate()
    }

    /**
     * Coil image loader for the whole app. Builds on the authenticated
     * OkHttpClient so server covers carry the auth token, with its own request
     * dispatcher so a burst of covers never queues API calls (see
     * [imageLoaderHttpClient]). Adds a persistent disk cache so covers fetched
     * once survive offline instead of relying on Coil's defaults.
     */
    override fun newImageLoader(): ImageLoader {
        return ImageLoader.Builder(this)
            .okHttpClient { imageLoaderHttpClient(okHttpClient) }
            .crossfade(true)
            .diskCache {
                DiskCache.Builder()
                    .directory(cacheDir.resolve("image_cache"))
                    .maxSizePercent(0.05)
                    .build()
            }
            .build()
    }
}

/**
 * Loads settings, then runs [bringUp] once they could really be read.
 *
 * Normally that is right away. While storage is unavailable the app shows its
 * error screen and this waits. Whoever gets the settings loaded in the end (the
 * Retry button, Android Auto, a download worker) ends the wait, and because it
 * is one straight line, [bringUp] can never run twice.
 */
internal suspend fun startUpOnceSettingsAreReadable(
    loadSettings: suspend () -> Unit,
    storageUnavailable: Flow<Boolean>,
    bringUp: suspend () -> Unit,
) {
    loadSettings()
    storageUnavailable.first { unavailable -> !unavailable }
    bringUp()
}

/** Startup puts the last book back only when nothing is loaded or loading. */
internal fun shouldRestoreAtStartup(hasBook: Boolean, playbackState: PlaybackState): Boolean =
    !hasBook && playbackState == PlaybackState.STOPPED
