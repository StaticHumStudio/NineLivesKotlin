package com.ninelivesaudio.app.service

import android.content.Context
import androidx.work.ExistingWorkPolicy
import androidx.work.WorkManager
import com.ninelivesaudio.app.data.local.converter.toDomain
import com.ninelivesaudio.app.data.local.converter.toEntity
import com.ninelivesaudio.app.data.local.dao.AudioBookDao
import com.ninelivesaudio.app.data.local.dao.DownloadItemDao
import com.ninelivesaudio.app.data.remote.ApiService
import com.ninelivesaudio.app.domain.model.AudioBook
import com.ninelivesaudio.app.domain.model.DownloadItem
import com.ninelivesaudio.app.domain.model.DownloadStatus
import com.ninelivesaudio.app.service.download.AppOpenAction
import com.ninelivesaudio.app.service.download.CancelCleanupDecision
import com.ninelivesaudio.app.service.download.DOWNLOAD_WORK_NAME
import com.ninelivesaudio.app.service.download.appOpenAction
import com.ninelivesaudio.app.service.download.cancelMayTouchFiles
import com.ninelivesaudio.app.service.download.DrainRun
import com.ninelivesaudio.app.service.download.QueuePause
import com.ninelivesaudio.app.service.download.RunningDrain
import com.ninelivesaudio.app.service.download.restartQueueOnceReady
import com.ninelivesaudio.app.service.download.restartQueueWhenServerIsReady
import com.ninelivesaudio.app.service.download.serverReadyForQueue
import com.ninelivesaudio.app.service.download.sweepLeftoverPartials
import com.ninelivesaudio.app.service.download.DownloadEngine
import com.ninelivesaudio.app.service.download.DownloadOwnership
import com.ninelivesaudio.app.service.download.FolderReads
import com.ninelivesaudio.app.service.download.DownloadNotifications
import com.ninelivesaudio.app.service.download.DownloadQueueWorker
import com.ninelivesaudio.app.service.download.estimateTotalBytes
import com.ninelivesaudio.app.service.download.finishInOwnerScope
import com.ninelivesaudio.app.service.download.pauseOnceEngineIsOff
import com.ninelivesaudio.app.service.download.DownloadSlotStore
import com.ninelivesaudio.app.service.download.DownloadTap
import com.ninelivesaudio.app.service.download.ResumeDecision
import com.ninelivesaudio.app.service.download.duplicateRows
import com.ninelivesaudio.app.service.download.isDownloadable
import com.ninelivesaudio.app.service.download.isWaitingForWifi
import com.ninelivesaudio.app.service.download.planDownloadTap
import com.ninelivesaudio.app.service.download.slotLosers
import com.ninelivesaudio.app.service.download.decideResume
import com.ninelivesaudio.app.service.download.selectNextDownload
import com.ninelivesaudio.app.service.download.drainRequest
import com.ninelivesaudio.app.service.download.drainWaitsForUnmetered
import com.ninelivesaudio.app.service.download.drainWorkPolicy
import com.ninelivesaudio.app.service.download.liveOverrides
import com.ninelivesaudio.app.service.download.notificationCancelTarget
import com.ninelivesaudio.app.service.download.mayDownloadOnDrain
import com.ninelivesaudio.app.service.download.overrideRestartsDrain
import com.ninelivesaudio.app.service.download.wifiRuleChangeRestartsDrain
import com.ninelivesaudio.app.service.download.runEngineExclusively
import com.ninelivesaudio.app.service.download.removeCancelledPartialFiles
import com.ninelivesaudio.app.service.download.removeDownloadedBookFiles
import com.ninelivesaudio.app.service.download.deleteKeepsLocalCopy
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Public facade for audiobook downloads: queue/pause/resume/cancel/delete and
 * progress/completion events.
 *
 * Execution is owned by a single [DownloadQueueWorker] that drains the Room
 * queue one book at a time as a dataSync foreground service, so downloads are
 * strictly sequential and survive app-switch / process death. This class
 * manages the Room queue, (re)enqueues the drain worker, and owns the event
 * flows the UI overlays on top of Room.
 */
@Singleton
class DownloadManager @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val downloadItemDao: DownloadItemDao,
    private val audioBookDao: AudioBookDao,
    private val engine: DownloadEngine,
    private val ownership: DownloadOwnership,
    private val slotStore: DownloadSlotStore,
    private val settingsManager: SettingsManager,
    private val connectivityMonitor: ConnectivityMonitor,
    private val apiService: ApiService,
) {
    /**
     * Guards check-and-claim on the free tier's single offline slot.
     *
     * A slot lock, not a queue lock. Every path that claims, frees or reassigns
     * the slot takes it, and freeing plus recomputing plus persisting run as ONE
     * critical section. Check-then-insert without it lets two concurrent queue
     * attempts both see a free slot during the metadata fetch and both take it.
     *
     * Deliberately NOT held across the network round trip. The claim lands
     * first, the fetch runs outside the lock, and promotion re-takes it.
     */
    private val slotMutex = Mutex()

    /**
     * Keeps cancel cleanup from racing anything that brings a download back.
     *
     * Cancel, delete and pause hold it from the row read through the engine
     * stop, the write and any file deletion. Resume holds it across its
     * read, its write and the drain start. [queueDownload] holds it while it
     * looks at the book's rows and claims, resumes or returns one, so two taps
     * never make two rows, and again for the write that makes a row pickable.
     * Every drain start goes through
     * [enqueueDrain], which takes it too. Without it a resume could read a
     * Paused row, lose the race to cancel, write the row back and start the
     * engine, and cleanup would then delete files the resumed engine reuses.
     *
     * Lock order: this one first, [slotMutex] or [DownloadOwnership]'s lock
     * inside it, never the reverse.
     */
    private val rowMutex = Mutex()
    private val workManager: WorkManager by lazy { WorkManager.getInstance(context) }

    /**
     * Where user pause, cancel and delete actually run. Their callers are screen
     * coroutines, and leaving the screen between the worker stop and the row
     * write used to leave the book Downloading with the queue stopped.
     */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private companion object {
        const val WORKER_STOP_TIMEOUT_MS = 10_000L
        const val WORKER_STOP_POLL_MS = 100L
    }

    /**
     * Whether the whole download queue is user-paused, persisted across process
     * death.
     *
     * It used to be a @Volatile in-memory flag on the reasoning that a paused
     * queue is not downloading, so losing the flag was harmless. It was not. The
     * process is a prime kill candidate precisely BECAUSE it is idle, and the
     * paused notification carrying the only Resume control died with it. That
     * left a stopped queue, no notification, and no on-screen control to lift it.
     *
     * Changed only under [rowMutex], so it cannot race a new download.
     */
    private val queuePause by lazy { QueuePause(slotStore.downloadsPaused) { slotStore.downloadsPaused = it } }

    /** The queue pause, for the screens that show it and offer Resume. */
    val queuePaused: StateFlow<Boolean> get() = queuePause.paused

    private val downloadsPaused: Boolean get() = queuePause.paused.value

    /**
     * Lift the queue pause once nothing it holds is left, or it traps every
     * later download. See [QueuePause]. Caller holds [rowMutex].
     */
    private suspend fun liftPauseIfNothingLeft() {
        val lifted = queuePause.liftIfNothingLeft { downloadItemDao.getDownloadable().map { it.toDomain() } }
        if (lifted) DownloadNotifications.clearPaused(context)
    }

    /** Whether the drain worker should hold (used by the worker to stop draining). */
    fun isDownloadsPaused(): Boolean = downloadsPaused

    /**
     * Whether a drain worker is actually inside doWork() in this process.
     *
     * Published by the worker rather than inferred from WorkInfo, because
     * WorkInfo cannot answer this question. WorkManager reports CANCELLED the
     * moment cancellation is RECORDED, not when the coroutine has unwound, so
     * `state.isFinished` returning true is entirely compatible with
     * DownloadEngine still writing rows a millisecond later.
     *
     * After process death this is false in a fresh process, which is correct:
     * no worker is running here.
     */
    private val runningDrain = RunningDrain()
    private val drainRunning: Boolean get() = runningDrain.isRunning

    /**
     * Whether the running drain was enqueued to wait for Wi-Fi. Only
     * meaningful while [drainRunning]. See [mayDownloadOnDrain].
     */
    @Volatile
    private var drainUnmetered = false

    /** Whether the user opened the app while the running drain was going. See [onForegroundLost]. */
    @Volatile
    private var appOpenedDuringDrain = false

    /** Called by [DownloadQueueWorker] on entry to doWork(). */
    internal fun onDrainStarted(run: DrainRun, unmetered: Boolean) {
        drainUnmetered = unmetered
        appOpenedDuringDrain = false
        runningDrain.start(run)
    }

    /** Called by [DownloadQueueWorker] from a finally, on every exit path. See [RunningDrain]. */
    internal fun onDrainStopped(run: DrainRun) {
        runningDrain.stop(run)
        // A pause that stopped waiting for this drain may have left a
        // notification about a book that has since finished or failed.
        if (downloadsPaused) scope.launch { restorePausedNotificationIfNeeded() }
    }

    /**
     * Restart the queue on every app open, once the server answers and there
     * is a login. Runs until cancelled. See [restartQueueWhenServerIsReady].
     *
     * Start it only once settings are loaded and stranded claims are cleaned up.
     */
    suspend fun restartQueueOnAppOpen() {
        removeLeftoverPartials()
        restartQueueWhenServerIsReady(
            appInForeground = connectivityMonitor.isAppInForeground,
            serverReachable = connectivityMonitor.isServerReachable,
            login = combine(
                settingsManager.hasAuthToken,
                settingsManager.storageUnavailable,
                settingsManager.authTokenVersion,
            ) { _, _, version -> version.takeIf { signedIn() } },
            restart = ::onAppOpened,
        )
    }

    /** Once per launch, with the download folder known. Best effort. See [sweepLeftoverPartials]. */
    private suspend fun removeLeftoverPartials() = withContext(Dispatchers.IO) {
        try {
            val removed = sweepLeftoverPartials(folderReads, ownership, engine.downloadRoots())
            if (removed > 0) android.util.Log.d("DownloadManager", "removed $removed leftover partial files")
        } catch (cancellation: kotlinx.coroutines.CancellationException) {
            throw cancellation
        } catch (e: Exception) {
            android.util.Log.w("DownloadManager", "leftover partials skipped: ${e.message}")
        }
    }

    private fun signedIn(): Boolean =
        settingsManager.hasAuthToken.value && !settingsManager.storageUnavailable.value

    /**
     * The user has the app open, so start the queue again if there is
     * something to download and nothing running it. This is what brings the
     * queue back after Android refused the drain its foreground service.
     * Respects a paused queue, and the drain follows the usual Wi-Fi only and
     * free slot rules. The server is asked first, outside [rowMutex], and only
     * while there is something to download. See [restartQueueOnceReady].
     */
    private suspend fun onAppOpened() = restartQueueOnceReady(
        hasWork = { !downloadsPaused && downloadItemDao.getDownloadable().isNotEmpty() },
        readiness = {
            serverReadyForQueue(
                signedIn = signedIn(),
                probeServer = { connectivityMonitor.checkServerReachable() },
                checkLogin = { apiService.validateTokenDetailed() },
            )
        },
    ) {
        finishInOwnerScope(scope) {
            rowMutex.withLock {
                val downloadable = filterToSlotWinner(downloadItemDao.getDownloadable().map { it.toDomain() })
                when (appOpenAction(downloadsPaused, downloadable.isNotEmpty(), drainRunning)) {
                    AppOpenAction.NOTHING -> Unit
                    AppOpenAction.REMEMBER -> appOpenedDuringDrain = true
                    AppOpenAction.START_DRAIN -> enqueueDrainHoldingRowLock(replace = false)
                }
            }
        }
    }

    /**
     * Called by the drain when it has to end because Android will not let it
     * run in the foreground. The rows wait for [onAppOpened].
     *
     * Under [rowMutex], so an app open lands either after this, and finds no
     * drain running, or before it, and was remembered. In that case the limit
     * is already lifted and a new drain goes in behind this one. Only an app
     * open earns one, so a refusal can never loop.
     */
    internal suspend fun onForegroundLost(run: DrainRun): Unit = rowMutex.withLock {
        // Replaced already: the drain that took over has the queue.
        if (!runningDrain.stop(run)) return@withLock
        if (!appOpenedDuringDrain || downloadsPaused) return@withLock
        appOpenedDuringDrain = false
        workManager.enqueueUniqueWork(
            DOWNLOAD_WORK_NAME,
            ExistingWorkPolicy.APPEND_OR_REPLACE,
            drainRequest(nextDrainWaitsForUnmetered()),
        )
    }

    /** Held across every engine run, cleanup included. See [runEngineExclusively]. */
    private val engineLock = Mutex()

    /**
     * Run [block] (one engine run) once no other engine run is still
     * unwinding. Which book the engine owns is tracked by [DownloadOwnership],
     * which the engine claims itself. Called by [DownloadQueueWorker].
     */
    suspend fun <T> runEngine(block: suspend () -> T): T =
        runEngineExclusively(lock = engineLock, onStart = {}, onStop = {}, block = block)

    // ─── Wi-Fi only (#79) ────────────────────────────────────────────────────

    private val wifiOnly: Boolean
        get() = settingsManager.currentSettings.downloadOnWifiOnly

    private val _meteredOverrides by lazy { MutableStateFlow(slotStore.meteredOverrides) }

    /**
     * Download ids the user sent over mobile data while Wi-Fi only is on.
     * Each one runs on any connection until it finishes, is cancelled or is
     * deleted. The setting itself never changes.
     */
    val meteredOverrides: StateFlow<Set<String>> get() = _meteredOverrides.asStateFlow()

    private fun writeOverrides(ids: Set<String>) {
        if (ids == _meteredOverrides.value) return
        slotStore.meteredOverrides = ids
        _meteredOverrides.value = ids
    }

    private fun dropMeteredOverride(downloadId: String) {
        writeOverrides(_meteredOverrides.value - downloadId)
    }

    /** Overrides with a row still behind them. Finished rows let theirs go. */
    private suspend fun prunedOverrides(): Set<String> {
        val liveIds = downloadItemDao.getAll()
            .filter { it.status != DownloadStatus.Completed.ordinal }
            .map { it.id }
        return liveOverrides(_meteredOverrides.value, liveIds).also(::writeOverrides)
    }

    /**
     * Start a download that is waiting for Wi-Fi over mobile data, once,
     * without touching the setting. False when the row is gone or is not
     * waiting to download.
     */
    suspend fun startOnMobileData(downloadId: String): Boolean = finishInOwnerScope(scope) {
        rowMutex.withLock {
            val entity = downloadItemDao.getById(downloadId) ?: return@withLock false
            val status = entity.toDomain().status
            if (status != DownloadStatus.Queued && status != DownloadStatus.Downloading) return@withLock false
            writeOverrides(_meteredOverrides.value + downloadId)
            if (overrideRestartsDrain(drainRunning, drainUnmetered)) restartDrainHoldingRowLock()
            true
        }
    }

    /** The books this drain may start right now. See [mayDownloadOnDrain]. */
    fun runnableOnDrain(items: List<DownloadItem>, drainUnmetered: Boolean): List<DownloadItem> {
        val wifiOnly = wifiOnly
        val overrides = _meteredOverrides.value
        return items.filter { mayDownloadOnDrain(wifiOnly, drainUnmetered, it.id in overrides) }
    }

    /**
     * Called by the drain when it has nothing it may start. True when
     * something runnable showed up after all, so the drain goes round again.
     *
     * Otherwise whatever is left is waiting for Wi-Fi, and a follow-up drain
     * that waits for an unmetered network is appended behind this one. Under
     * [rowMutex], so a mobile data override cannot slip in between this
     * decision and the drain exiting: once this returns false the drain counts
     * as stopped, and an override replaces it rather than joining it.
     */
    internal suspend fun finishDrainOrContinue(run: DrainRun, drainUnmetered: Boolean): Boolean = rowMutex.withLock {
        if (downloadsPaused) return@withLock false
        val left = filterToSlotWinner(downloadItemDao.getDownloadable().map { it.toDomain() })
        if (left.isEmpty()) return@withLock false
        if (selectNextDownload(runnableOnDrain(left, drainUnmetered)) != null) return@withLock true

        // The engine is off for good in this drain, so it can stop counting
        // as running before doWork() actually returns.
        runningDrain.stop(run)
        android.util.Log.d("DownloadManager", "drain idle: ${left.size} waiting for Wi-Fi")
        workManager.enqueueUniqueWork(
            DOWNLOAD_WORK_NAME,
            ExistingWorkPolicy.APPEND_OR_REPLACE,
            drainRequest(waitForUnmetered = true),
        )
        false
    }

    /**
     * Apply a flip of the Wi-Fi only setting to work already queued. See
     * [wifiRuleChangeRestartsDrain] for what restarts. Respects a paused
     * queue, and does nothing with nothing to download.
     */
    suspend fun onWifiOnlyChanged(): Unit = finishInOwnerScope(scope) {
        rowMutex.withLock {
            if (downloadsPaused) return@withLock
            if (downloadItemDao.getDownloadable().isEmpty()) return@withLock
            val engineRowOverridden = ownership.engineDownloadId?.let { it in _meteredOverrides.value } ?: false
            if (wifiRuleChangeRestartsDrain(wifiOnly, drainRunning, drainUnmetered, engineRowOverridden)) {
                restartDrainHoldingRowLock()
            }
        }
    }

    /**
     * Stop any running drain, confirmed, and start a fresh one under the
     * current rule. The stop comes first so two engines never share a book's
     * `.part` file. Caller holds [rowMutex].
     */
    private suspend fun restartDrainHoldingRowLock() {
        if (downloadsPaused) return
        if (drainRunning) stopDrainAndAwait()
        enqueueDrainHoldingRowLock(replace = true)
    }

    /**
     * Re-show the paused notification when a persisted pause survived the
     * process that owned its only Resume control.
     *
     * Without this a pause is a trap: the queue stays stopped, the notification
     * carrying Resume died with the process, and there is nothing left to press.
     *
     * A pause with nothing left to hold is lifted instead, which frees phones
     * an older version left stuck.
     */
    suspend fun restorePausedNotificationIfNeeded(): Unit = rowMutex.withLock { refreshPausedNotification() }

    /**
     * Make the paused notification match the queue: the book Resume would start,
     * or nothing when there is none. Caller holds [rowMutex].
     */
    private suspend fun refreshPausedNotification() {
        liftPauseIfNothingLeft()
        val next = if (downloadsPaused) {
            selectNextDownload(downloadItemDao.getDownloadable().map { it.toDomain() })
        } else {
            null
        }
        if (next == null) {
            DownloadNotifications.clearPaused(context)
        } else {
            DownloadNotifications.showPaused(context, next.id, next.title)
        }
    }

    // ─── Progress Events ─────────────────────────────────────────────────────

    data class DownloadProgress(
        val downloadId: String,
        val progress: Double, // 0-100
        val downloadedBytes: Long,
        val totalBytes: Long,
    )

    private val _progressUpdates = MutableSharedFlow<DownloadProgress>(replay = 1, extraBufferCapacity = 64)
    val progressUpdates: SharedFlow<DownloadProgress> = _progressUpdates.asSharedFlow()

    private val _downloadCompleted = MutableSharedFlow<DownloadItem>(replay = 1, extraBufferCapacity = 8)
    val downloadCompleted: SharedFlow<DownloadItem> = _downloadCompleted.asSharedFlow()

    private val _downloadFailed = MutableSharedFlow<DownloadItem>(replay = 1, extraBufferCapacity = 8)
    val downloadFailed: SharedFlow<DownloadItem> = _downloadFailed.asSharedFlow()

    /** Book ids whose download was just deleted. The player and Book Detail let go of it (#89). */
    private val _downloadRemoved = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val downloadRemoved: SharedFlow<String> = _downloadRemoved.asSharedFlow()

    /** Marks a book while its download is being removed, so the player stays quiet about its files. */
    val removalGuard = RemovalSuppression(clock = android.os.SystemClock::elapsedRealtime)

    // ─── Queue Operations ────────────────────────────────────────────────────

    /**
     * What happened when a download was requested.
     *
     * Replaces a bare nullable return, which conflated "this is a local book",
     * "the free slot is taken" and "this book has no downloadable files" into
     * one indistinguishable null. Both callers discarded it, so the free-tier
     * cap was enforced completely silently: the user tapped Download, the claim
     * was refused, no row was written, and the button sat on an optimistic
     * "Queued..." forever with nothing to correct it.
     */
    sealed interface QueueResult {
        /**
         * The book has a download: a new row, its paused or failed row queued
         * again, or the one it already had, whose status [item] carries.
         *
         * [waitingForWifi] is true when Wi-Fi only holds it back right now, so
         * the caller can say so instead of showing a download that never moves.
         */
        data class Queued(val item: DownloadItem, val waitingForWifi: Boolean = false) : QueueResult

        /**
         * The free tier already holds its one offline book.
         *
         * A refusal the user must be TOLD about. Silently declining is worse
         * than not offering the button at all.
         *
         * [onlyPausedInTheWay] is true when nothing is downloaded or moving and
         * a paused download is all that holds the slot.
         */
        data class BlockedByFreeSlot(val heldBy: String?, val onlyPausedInTheWay: Boolean = false) : QueueResult

        data class Failed(val item: DownloadItem) : QueueResult

        data class ServerUnavailable(val message: String) : QueueResult

        /** The user cancelled or paused it while the track list was being fetched. */
        data object Withdrawn : QueueResult

        /** Local-folder books are not downloadable and never were. */
        data object NotApplicable : QueueResult
    }

    /**
     * Queue an audiobook for download, and ensure the drain worker is running
     * so it gets picked up.
     *
     * A book has one row. A paused or failed one is queued again, and one that
     * is already waiting, running or finished is returned as it is. Only a book
     * without a usable row gets a new one. See [planDownloadTap].
     *
     * Scanned-local books carry a synthetic id the server doesn't know, so they
     * are short-circuited here (returns null) rather than attempting a fetch
     * that would 404 against ABS.
     */
    suspend fun queueDownload(audioBook: AudioBook): QueueResult {
        if (audioBook.isLocal) {
            return QueueResult.NotApplicable
        }
        val remoteAccess = remoteMediaAccessDecision(
            book = audioBook.copy(isDownloaded = false, localPath = null),
            serverUrl = settingsManager.currentSettings.serverUrl,
            connectionStatus = connectivityMonitor.connectionStatus.value,
        )
        if (remoteAccess is RemoteMediaAccessDecision.Blocked) {
            return QueueResult.ServerUnavailable(remoteAccess.message)
        }

        // Claim the slot BEFORE the network round trip. fetchFullBookDetails can
        // take seconds, and an unclaimed window that long is one a second queue
        // attempt walks straight through. A second tap for this book finds the
        // Preparing row and gets that one back.
        //
        // NonCancellable, so leaving the page cannot land between a row write
        // and the drain start or the cleanup below.
        val opened = withContext(NonCancellable) { rowMutex.withLock { openRowHoldingRowLock(audioBook) } }
        val (downloadId, previous) = when (opened) {
            is OpenedRow.Settled -> return opened.result
            is OpenedRow.Claimed -> opened
        }

        // Everything from here to promotion runs with a claim held. An exception
        // or a cancelled coroutine in that window would otherwise strand a
        // Preparing row that the drain cannot see and that can never promote
        // itself, costing a free install its only slot until the next cold start.
        var claimSettled = false
        try {
            // Ensure we have file metadata before queuing.
            val resolvedBook = if (audioBook.audioFiles.isEmpty()) {
                engine.fetchFullBookDetails(audioBook.id) ?: audioBook
            } else {
                audioBook
            }

            val files = resolvedBook.audioFiles.mapNotNull { it.ino.takeIf { ino -> ino.isNotBlank() } }
            if (files.isEmpty()) {
                val failedItem = DownloadItem(
                    id = downloadId,
                    audioBookId = audioBook.id,
                    title = audioBook.title,
                    status = DownloadStatus.Failed,
                    errorMessage = "No downloadable audio files found for this book",
                    startedAt = System.currentTimeMillis(),
                )
                // Converts the claim rather than adding a second row, and frees the
                // slot in the same critical section. Failed never occupies the slot,
                // so a book with nothing downloadable must not cost the user theirs.
                //
                // Only while the claim is still there. A cancel during the fetch
                // took it, and writing it back would show a download nobody has.
                val claimHeld = rowMutex.withLock {
                    slotMutex.withLock {
                        val held = downloadItemDao.getById(downloadId)?.status == DownloadStatus.Preparing.ordinal
                        if (held) {
                            downloadItemDao.upsert(failedItem.toEntity())
                            if (slotStore.slotApplies) slotStore.resolveAndPersistWinner()
                        }
                        held
                    }
                }
                claimSettled = true
                if (!claimHeld) return QueueResult.Withdrawn
                _downloadFailed.tryEmit(failedItem)
                return QueueResult.Failed(failedItem)
            }

            val downloadItem = DownloadItem(
                id = downloadId,
                audioBookId = audioBook.id,
                title = audioBook.title,
                status = DownloadStatus.Queued,
                totalBytes = estimateTotalBytes(resolvedBook.audioFiles),
                downloadedBytes = 0,
                startedAt = System.currentTimeMillis(),
                filesToDownload = files,
            )

            // Compare-and-set off Preparing, never a blind upsert. The claim can
            // legitimately have gone during the fetch: the user cancelled, an
            // entitlement drop resolved a different winner, or a stranded-claim
            // sweep cleaned it up. A blind upsert would resurrect it and put the
            // free tier over its cap.
            //
            // Null is a promoted row. Anything else is the answer for this tap.
            val refused: QueueResult? = rowMutex.withLock {
                // Judged before this book joins the queue: a pause that still
                // holds another book stays, a leftover one must not trap this.
                liftPauseIfNothingLeft()
                slotMutex.withLock {
                    // Gone or stopped by the user during the fetch: leave whatever is there.
                    val held = downloadItemDao.getById(downloadId)?.status == DownloadStatus.Preparing.ordinal
                    if (!held) return@withLock QueueResult.Withdrawn
                    // Status alone is not sufficient. An entitlement drop during the
                    // fetch can resolve a DIFFERENT winner while this row sits untouched
                    // in Preparing, and promoting it then would put a free install over
                    // its cap with the row looking perfectly legitimate.
                    if (!slotStore.canClaim(audioBook.id)) {
                        // Failed promotion undoes its own claim rather than leaving an
                        // orphan occupying the slot forever.
                        undoClaim(downloadId, previous)
                        return@withLock QueueResult.BlockedByFreeSlot(
                            heldBy = slotStore.persistedWinner,
                            onlyPausedInTheWay = slotStore.onlyPausedInTheWay(audioBook.id),
                        )
                    }
                    downloadItemDao.upsert(downloadItem.toEntity())
                    null
                }
            }
            claimSettled = true
            if (refused != null) return refused

            // Respect a paused queue: the book waits until the user resumes.
            if (!downloadsPaused) enqueueDrain(replace = false)

            return queued(downloadItem)

        } finally {
            // NonCancellable is load-bearing. This whole function runs in the
            // caller's coroutine, and BookDetailViewModel's scope dies the moment
            // the user navigates away. Without it, releaseClaim suspends on the
            // slot mutex, immediately throws CancellationException, and the
            // Preparing row is never deleted... which silently consumes the free
            // tier's only download slot until the next cold start. A cleanup
            // path that is itself cancellable is not a cleanup path.
            if (!claimSettled) withContext(NonCancellable) { releaseClaim(downloadId, previous) }
        }
    }

    /** How [openRowHoldingRowLock] left the book's row. */
    private sealed interface OpenedRow {
        /** Nothing left to do for this tap. */
        data class Settled(val result: QueueResult) : OpenedRow

        /** A Preparing row holds the slot. [previous] is the stopped row it reused, if any. */
        data class Claimed(val downloadId: String, val previous: DownloadItem?) : OpenedRow
    }

    /** Return, resume or claim the one row [audioBook] has. See [planDownloadTap]. Caller holds [rowMutex]. */
    private suspend fun openRowHoldingRowLock(audioBook: AudioBook): OpenedRow {
        val rows = downloadItemDao.getAllByAudioBookId(audioBook.id).map { it.toDomain() }
        val stored = audioBookDao.getById(audioBook.id)
        val tap = planDownloadTap(
            rows = rows,
            engineDownloadId = ownership.engineDownloadId,
            bookIsDownloaded = stored?.isDownloaded == 1 && !stored.localPath.isNullOrEmpty(),
        )
        return when (tap) {
            is DownloadTap.Existing -> {
                dropDuplicateRows(rows, keptId = tap.row.id)
                OpenedRow.Settled(queued(tap.row))
            }
            is DownloadTap.Resume -> {
                if (requeueHoldingRowLock(tap.row) == ResumeDecision.BLOCKED_BY_FREE_SLOT) {
                    return OpenedRow.Settled(QueueResult.BlockedByFreeSlot(slotStore.persistedWinner))
                }
                dropDuplicateRows(rows, keptId = tap.row.id)
                OpenedRow.Settled(queued(tap.row.copy(status = DownloadStatus.Queued)))
            }
            is DownloadTap.Claim -> {
                val downloadId = tap.previous?.id ?: UUID.randomUUID().toString()
                slotMutex.withLock {
                    if (!slotStore.canClaim(audioBook.id)) {
                        return OpenedRow.Settled(
                            QueueResult.BlockedByFreeSlot(
                                heldBy = slotStore.currentWinner(),
                                onlyPausedInTheWay = slotStore.onlyPausedInTheWay(audioBook.id),
                            ),
                        )
                    }
                    downloadItemDao.upsert(
                        DownloadItem(
                            id = downloadId,
                            audioBookId = audioBook.id,
                            title = audioBook.title,
                            status = DownloadStatus.Preparing,
                            startedAt = System.currentTimeMillis(),
                        ).toEntity()
                    )
                    if (slotStore.slotApplies) slotStore.persistedWinner = audioBook.id
                }
                dropDuplicateRows(rows, keptId = downloadId)
                OpenedRow.Claimed(downloadId, tap.previous)
            }
        }
    }

    private fun queued(item: DownloadItem) = QueueResult.Queued(
        item = item,
        waitingForWifi = isWaitingForWifi(
            status = item.status,
            wifiOnly = wifiOnly,
            metered = connectivityMonitor.isMetered.value,
            overridden = item.id in _meteredOverrides.value,
        ),
    )

    /** Drop what older versions left behind for a book besides [keptId]. Rows only, never files. */
    private suspend fun dropDuplicateRows(rows: List<DownloadItem>, keptId: String) {
        duplicateRows(rows, keptId).forEach {
            downloadItemDao.deleteById(it.id)
            dropMeteredOverride(it.id)
        }
    }

    /** Take a claim back: the row it reused returns as it was, a new one goes. */
    private suspend fun undoClaim(downloadId: String, previous: DownloadItem?) {
        if (previous != null) downloadItemDao.upsert(previous.toEntity()) else downloadItemDao.deleteById(downloadId)
    }

    /**
     * Drop a provisional claim that never became a download. A stopped row it
     * reused ([previous]) comes back.
     *
     * Only touches a row still sitting in Preparing, so it can never remove a
     * promoted download or a claim that has since been reused. Frees, recomputes
     * and persists in one critical section.
     */
    private suspend fun releaseClaim(downloadId: String, previous: DownloadItem?) {
        slotMutex.withLock {
            val existing = downloadItemDao.getById(downloadId) ?: return@withLock
            if (existing.status != DownloadStatus.Preparing.ordinal) return@withLock

            undoClaim(downloadId, previous)
            if (slotStore.slotApplies) slotStore.resolveAndPersistWinner()
        }
    }

    /**
     * Everything the drain is allowed to pick up right now.
     *
     * While free, that is the persisted slot winner and nothing else.
     * `selectNextDownload` orders by age, so without this filter it would happily
     * meet a PRESERVED loser first and start downloading a book the free tier is
     * not entitled to keep.
     */
    suspend fun filterToSlotWinner(items: List<DownloadItem>): List<DownloadItem> {
        if (!slotStore.slotApplies) return items

        val winner = slotMutex.withLock { slotStore.currentWinner() }
        // Fail open. A null winner with live rows present should not happen,
        // since Queued and Downloading both occupy the slot. If it somehow does,
        // letting the drain proceed is better than wedging the queue silently.
        return if (winner == null) items else items.filter { it.audioBookId == winner }
    }

    /**
     * Re-resolve the slot after entitlement drops, and stand down the losers.
     *
     * The winner and the losers (Queued and Downloading rows of other books,
     * see [slotLosers]) are read first. Each loser is then paused the way a tap
     * pauses it (see [pauseOnceEngineIsOff]): the engine on it is stopped, and the row is
     * written under the ownership lock once the stop is done. DownloadEngine
     * records progress only while its row is still Downloading, so even an
     * engine whose stop timed out never puts a paused loser back.
     *
     * Only a loser still in the queue after the stop is paused. One that
     * finished or failed meanwhile keeps that state, as before. A loser that
     * was only waiting is paused without stopping the winner's engine.
     *
     * Losers are PAUSED, never deleted. Files stay, streaming keeps working, and
     * deleting down to one book stays the user's call.
     */
    suspend fun resolveSlotAfterEntitlementDrop() {
        if (!slotStore.slotApplies) return

        // Nothing in the queue that should not be means nothing to stand down.
        // This early return is what makes the whole function safe to call at
        // cold start as well as on a transition: a free install emits its state
        // on every launch, and cancelling a healthy drain each time would be
        // worse than the problem being solved. It also means a downgrade that
        // happened while the app was dead is still handled, which a
        // transitions-only collector would miss.
        val losers = slotMutex.withLock {
            val winner = slotStore.resolveAndPersistWinner()
            slotLosers(downloadItemDao.getAll().map { it.toDomain() }, winner)
        }
        if (losers.isEmpty()) return

        // The slot lock is never held around the ownership lock. The row lock
        // keeps resume, promotion and drain starts out until every loser is
        // written.
        rowMutex.withLock {
            for (loser in losers) {
                pauseOnceEngineIsOff(
                    ownership = ownership,
                    audioBookId = loser.audioBookId,
                    rowIsDownloading = { isDownloadingRow(loser.id) },
                    stopEngine = { stopDrainAndAwait() },
                    readRow = {
                        downloadItemDao.getById(loser.id)?.toDomain()
                            ?.takeIf { isDownloadable(it.status) }
                    },
                    readBook = { audioBookDao.getById(it)?.toDomain() },
                    writeRow = { downloadItemDao.upsert(it.toEntity()) },
                )
            }
            liftPauseIfNothingLeft()
        }

        // The winner may now be downloadable and unblocked, so restart. Honours
        // the persisted pause: an automatic restart must never override a pause
        // the user set.
        if (!downloadsPaused) enqueueDrain(replace = false)
    }

    /**
     * Wait for the drain worker to actually stop.
     *
     * cancelUniqueWork returns as soon as the cancellation is recorded, not when
     * the worker has finished unwinding. Bounded, because a worker that will not
     * stop must not hang entitlement resolution forever: past the ceiling this
     * gives up and proceeds, which is the same risk profile as before this
     * function existed.
     */
    private suspend fun stopDrainAndAwait(): Boolean {
        workManager.cancelUniqueWork(DOWNLOAD_WORK_NAME)
        return awaitDrainStopped()
    }

    /** True once the drain is confirmed stopped, false when the ceiling ran out first. */
    private suspend fun awaitDrainStopped(): Boolean {
        val deadline = System.currentTimeMillis() + WORKER_STOP_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            // The worker's own flag is the authority. WorkInfo is consulted only
            // as a second opinion for the case where the worker lives in another
            // process and can never clear our in-memory flag.
            if (!drainRunning) {
                val stillScheduled = runCatching {
                    workManager.getWorkInfosForUniqueWork(DOWNLOAD_WORK_NAME).await()
                }.getOrNull()?.any { !it.state.isFinished } ?: false

                if (!stillScheduled) return true
            }
            delay(WORKER_STOP_POLL_MS)
        }
        return false
    }

    /**
     * Delete provisional claims left behind by a process death mid-fetch.
     *
     * Runs before any queue, resume or drain path proceeds. A stranded Preparing
     * row is invisible to the drain, occupies the slot, and can never promote
     * itself, so without this sweep one badly timed kill costs the user their
     * only download slot permanently.
     */
    suspend fun cleanupStrandedClaims() {
        slotMutex.withLock {
            val stranded = downloadItemDao.getAll()
                .filter { it.status == DownloadStatus.Preparing.ordinal }

            if (stranded.isEmpty()) return@withLock

            stranded.forEach { downloadItemDao.deleteById(it.id) }
            if (slotStore.slotApplies) slotStore.resolveAndPersistWinner()
        }
    }

    /** Pause a download: mark it Paused; restart the drain if it was the active one. */
    suspend fun pauseDownload(downloadId: String): Unit = finishInOwnerScope(scope) {
        // Held like cancel, so no drain starts between the stop and the write.
        val wasDownloading = rowMutex.withLock {
            val entity = downloadItemDao.getById(downloadId) ?: return@withLock false
            // Re-reads after any stop: the engine's last tick moved the bytes on,
            // and it may have finished the book in the meantime. A Completed row
            // that predates the book's saved local copy still gets Paused.
            pauseOnceEngineIsOff(
                ownership = ownership,
                audioBookId = entity.audioBookId,
                rowIsDownloading = { isDownloadingRow(downloadId) },
                stopEngine = { stopDrainAndAwait() },
                readRow = { downloadItemDao.getById(downloadId)?.toDomain() },
                readBook = { audioBookDao.getById(it)?.toDomain() },
                writeRow = { downloadItemDao.upsert(it.toEntity()) },
            ).also { liftPauseIfNothingLeft() }
        }
        if (wasDownloading) {
            // The engine was stopped above; let the drain continue with the rest.
            enqueueDrain(replace = true)
        }
    }

    /** Resume a paused/failed download by re-queuing it and ensuring the drain runs. */
    /** How a Resume or Retry tap went. */
    enum class ResumeResult { RESUMED, BLOCKED_BY_FREE_SLOT, NOT_RESUMABLE }

    suspend fun resumeDownload(downloadId: String): ResumeResult {
        // One critical section from the read to the drain start, so a cancel
        // either sees the Queued row or deletes it before this reads it.
        rowMutex.withLock {
            val entity = downloadItemDao.getById(downloadId) ?: return ResumeResult.NOT_RESUMABLE
            return when (requeueHoldingRowLock(entity.toDomain())) {
                ResumeDecision.REQUEUE -> ResumeResult.RESUMED
                ResumeDecision.BLOCKED_BY_FREE_SLOT -> ResumeResult.BLOCKED_BY_FREE_SLOT
                ResumeDecision.IGNORE -> ResumeResult.NOT_RESUMABLE
            }
        }
    }

    /**
     * Queue a paused or failed [row] again and start the drain, unless the
     * free slot refuses it. The one path behind a Resume tap in Downloads and
     * a Download tap on the book's page. Caller holds [rowMutex].
     */
    private suspend fun requeueHoldingRowLock(row: DownloadItem): ResumeDecision {
        // Judged before this book joins the queue: a pause that still holds
        // another book stays, a leftover one must not trap this.
        liftPauseIfNothingLeft()
        val decision = slotMutex.withLock {
            val decided = decideResume(row.status) { slotStore.canResume(row.audioBookId) }
            if (decided == ResumeDecision.REQUEUE) {
                // Reset to Queued. The engine skips already-finished files on re-run.
                downloadItemDao.upsert(row.copy(status = DownloadStatus.Queued).toEntity())
                if (slotStore.slotApplies) slotStore.persistedWinner = row.audioBookId
            }
            decided
        }
        if (decision == ResumeDecision.REQUEUE && !downloadsPaused) enqueueDrainHoldingRowLock(replace = false)
        return decision
    }

    /** Pause the whole download queue: stop the drain and show a Resume notification. */
    suspend fun pauseQueue(): Unit = rowMutex.withLock {
        queuePause.set(true)
        // Stop the drain worker; the active book stays Downloading in Room and is
        // resumed first when the queue restarts.
        workManager.cancelUniqueWork(DOWNLOAD_WORK_NAME)
        val current = selectNextDownload(downloadItemDao.getDownloadable().map { it.toDomain() })
        if (current != null) {
            DownloadNotifications.showPaused(context, current.id, current.title)
            // The last book can still finish while its engine stops.
            awaitDrainStopped()
        }
        liftPauseIfNothingLeft()
    }

    /** Resume the whole download queue. */
    suspend fun resumeQueue(): Unit = finishInOwnerScope(scope) {
        rowMutex.withLock {
            queuePause.set(false)
            DownloadNotifications.clearPaused(context)
            enqueueDrainHoldingRowLock(replace = false)
        }
    }

    /** Cancel a download and clean up; restart the drain if it was the active one. */
    suspend fun cancelDownload(downloadId: String): Unit = finishInOwnerScope(scope) {
        rowMutex.withLock { cancelHoldingRowLock(downloadId) }
    }

    /**
     * A notification's Cancel, for the book [downloadId] it was showing. When
     * that book has nothing to cancel, or an older version posted the
     * notification without an id, nothing is removed and the paused
     * notification is only brought up to date.
     */
    suspend fun cancelFromNotification(downloadId: String?): Unit = finishInOwnerScope(scope) {
        rowMutex.withLock {
            val rows = downloadItemDao.getAll().map { it.toDomain() }
            val target = notificationCancelTarget(downloadId, rows)
            if (target == null) refreshPausedNotification() else cancelHoldingRowLock(target.id)
        }
    }

    /** [cancelDownload] for a caller that already holds [rowMutex]. */
    private suspend fun cancelHoldingRowLock(downloadId: String) {
        // The caller holds the lock from the read to the last deleted file.
        // Resume, promotion and every drain start wait on it, so nothing can
        // bring this book's row back or start a drain while its files are
        // being judged.
        val wasDownloading = cancelRowHoldingRowLock(downloadId)
        // Still under the lock, or a download queued right here would have
        // its new drain cancelled.
        if (downloadItemDao.getDownloadable().isEmpty()) {
            // Nothing left to download: stop the drain and clear the notification
            // so it doesn't linger after cancelling the last item.
            workManager.cancelUniqueWork(DOWNLOAD_WORK_NAME)
            DownloadNotifications.clearAll(context)
            liftPauseIfNothingLeft()
        } else {
            // The paused notification may be naming the book that just went.
            if (downloadsPaused) refreshPausedNotification()
            // More queued: the engine was stopped above, so continue with the rest.
            if (wasDownloading) enqueueDrainHoldingRowLock(replace = true)
        }
    }

    /** The row and file half of [cancelDownload]. True when it was downloading. Caller holds [rowMutex]. */
    private suspend fun cancelRowHoldingRowLock(downloadId: String): Boolean {
        val audioBookId = downloadItemDao.getById(downloadId)?.audioBookId
        if (audioBookId == null) {
            dropMeteredOverride(downloadId)
            return false
        }
        return ownership.actOnceEngineIsOff(
            audioBookId = audioBookId,
            rowIsDownloading = { isDownloadingRow(downloadId) },
            stopEngine = { stopDrainAndAwait() },
        ) { stop ->
            val entity = downloadItemDao.getById(downloadId)
            downloadItemDao.deleteById(downloadId)
            dropMeteredOverride(downloadId)
            if (entity != null) {
                removeCancelledPartialFiles(
                    entity.audioBookId,
                    startedWriting = entity.downloadedBytes > 0,
                    // A book resumed but still waiting its turn has a half
                    // downloaded track too, and with its row gone nothing
                    // will continue it.
                    partialsOnly = !cancelMayTouchFiles(entity.status, stop.wasDownloading, stop.stopConfirmed),
                )
            }
            stop.wasDownloading
        }
    }

    private suspend fun isDownloadingRow(downloadId: String): Boolean =
        downloadItemDao.getById(downloadId)?.status == DownloadStatus.Downloading.ordinal

    /**
     * Delete the partial folder a cancelled download left behind (#51). Runs
     * inside [DownloadOwnership.actOnceEngineIsOff], after this book's row is
     * gone. See [removeCancelledPartialFiles]. Best effort: a failure here
     * never fails the cancel.
     */
    private suspend fun removeCancelledPartialFiles(
        audioBookId: String,
        startedWriting: Boolean,
        partialsOnly: Boolean,
    ) {
        try {
            val decision =
                removeCancelledPartialFiles(folderReads, ownership, audioBookId, startedWriting, partialsOnly)
            when (decision) {
                null -> Unit
                is CancelCleanupDecision.Keep ->
                    android.util.Log.d("DownloadManager", "cancel cleanup kept files: ${decision.reason}")
                is CancelCleanupDecision.Delete ->
                    android.util.Log.d("DownloadManager", "cancel cleanup removed ${decision.files.size} files")
            }
        } catch (cancellation: kotlinx.coroutines.CancellationException) {
            throw cancellation
        } catch (e: Exception) {
            android.util.Log.w("DownloadManager", "cancel cleanup skipped: ${e.message}")
        }
    }

    /**
     * Delete a download's files and DB record. False when its files could not
     * be proven this book's, so they stayed and the book stays downloaded.
     */
    suspend fun deleteDownload(audioBookId: String): Boolean = finishInOwnerScope(scope) {
        removalGuard.begin(audioBookId)
        try {
            deleteDownloadMarked(audioBookId)
        } finally {
            removalGuard.end(audioBookId)
        }
    }

    private suspend fun deleteDownloadMarked(audioBookId: String): Boolean {
        // Held through the file deletion like cancel, so no resume or drain
        // start lands on this book while its files are being judged.
        var removed = true
        val wasDownloading = rowMutex.withLock {
            ownership.actOnceEngineIsOff(
                audioBookId = audioBookId,
                rowIsDownloading = {
                    downloadItemDao.getAllByAudioBookId(audioBookId)
                        .any { it.status == DownloadStatus.Downloading.ordinal }
                },
                stopEngine = { stopDrainAndAwait() },
            ) { stop ->
                removed = deleteDownloadedFilesAndRows(audioBookId)
                stop.wasDownloading
            }.also { liftPauseIfNothingLeft() }
        }
        if (wasDownloading) {
            // Restart the drain for whatever else is queued.
            enqueueDrain(replace = true)
        } else if (filterToSlotWinner(downloadItemDao.getDownloadable().map { it.toDomain() }).isNotEmpty()) {
            // A running drain carries on. This is for a book left waiting with none.
            enqueueDrain(replace = false)
        }
        if (removed) _downloadRemoved.tryEmit(audioBookId)
        return removed
    }

    private suspend fun deleteDownloadedFilesAndRows(audioBookId: String): Boolean {
        // Read the book only now, after any engine on it has stopped, so a
        // completion that landed during the stop is the state being undone.
        // Use the actual localPath stored on the audiobook — this matches the path
        // set by the engine (an "Author - Title [id]" folder, or "Author - Title" for older downloads).
        val bookEntity = audioBookDao.getById(audioBookId)

        val localPath = bookEntity?.localPath
        if (!localPath.isNullOrEmpty() && !removeDownloadedFiles(bookEntity.toDomain(), localPath)) {
            // The files stayed, so the record that reaches them stays too.
            return false
        }

        if (bookEntity != null) {
            // The cover.jpg either went with the folder or belongs to another
            // edition now, so this book stops pointing at it either way. Only
            // those columns change, so a sync or a position save that landed
            // since the read above stays (#85).
            audioBookDao.clearLocalCopy(audioBookId)
        }
        // Every row, or a duplicate from an older version stays as a ghost.
        val downloadIds = downloadItemDao.getAllByAudioBookId(audioBookId).map { it.id }
        downloadItemDao.deleteAllByAudioBookId(audioBookId)
        writeOverrides(_meteredOverrides.value - downloadIds.toSet())
        return true
    }

    /**
     * Delete [book]'s downloaded files from [localPath] and nothing else (#49).
     * Runs inside [DownloadOwnership.actOnceEngineIsOff]. See
     * [removeDownloadedBookFiles]. False when files stayed because they could
     * not be proven this book's (see [deleteKeepsLocalCopy]), or the check failed.
     */
    private suspend fun removeDownloadedFiles(book: AudioBook, localPath: String): Boolean =
        try {
            val decision = removeDownloadedBookFiles(folderReads, ownership, book, localPath)
            when (decision) {
                null -> Unit
                is CancelCleanupDecision.Keep ->
                    android.util.Log.d("DownloadManager", "delete kept files: ${decision.reason}")
                is CancelCleanupDecision.Delete ->
                    android.util.Log.d("DownloadManager", "delete removed ${decision.files.size} files")
            }
            !deleteKeepsLocalCopy(decision)
        } catch (cancellation: kotlinx.coroutines.CancellationException) {
            throw cancellation
        } catch (e: Exception) {
            android.util.Log.w("DownloadManager", "delete left files: ${e.message}")
            false
        }

    /** Room and the engine's path rules, as delete and cancel read them. The engine's own. */
    private val folderReads: FolderReads get() = engine.folderReads

    /** Check if a book is downloaded. */
    suspend fun isBookDownloaded(audioBookId: String): Boolean {
        return downloadItemDao.getAllByAudioBookId(audioBookId)
            .any { it.status == DownloadStatus.Completed.ordinal }
    }

    // ─── Worker callbacks ──────────────────────────────────────────────────

    /** Republish live progress from the worker for the UI's liveliness overlay. */
    fun publishProgress(downloadId: String, downloaded: Long, total: Long) {
        val progress = if (total > 0) (downloaded.toDouble() / total * 100.0).coerceIn(0.0, 100.0) else 0.0
        _progressUpdates.tryEmit(
            DownloadProgress(
                downloadId = downloadId,
                progress = progress,
                downloadedBytes = downloaded,
                totalBytes = total,
            )
        )
    }

    /** Emit a terminal event for a finished download. */
    fun notifyTerminal(item: DownloadItem) {
        when (item.status) {
            DownloadStatus.Completed -> _downloadCompleted.tryEmit(item)
            DownloadStatus.Failed -> _downloadFailed.tryEmit(item)
            else -> { /* Paused/cancelled: no terminal event */ }
        }
    }

    // ─── Drain worker ────────────────────────────────────────────────────────

    /**
     * Ensure the single download-queue worker is running.
     *
     * [replace] = false: used when adding work. If a drain worker is already
     * running in this process it keeps going (KEEP) and picks up the new Queued
     * row on its next loop. Otherwise any idle drain still waiting on its
     * network constraint is swapped (REPLACE) for one under the current Wi-Fi
     * only rule. See [drainWorkPolicy].
     *
     * [replace] = true (REPLACE): used when pausing/cancelling the active book.
     * It cancels the running drain (stopping the engine on the current book) and
     * starts a fresh drain that skips the now paused/removed item and continues.
     *
     * Takes [rowMutex], so no drain starts while a cancel is judging files.
     */
    private suspend fun enqueueDrain(replace: Boolean) {
        rowMutex.withLock { enqueueDrainHoldingRowLock(replace) }
    }

    /** [enqueueDrain] for a caller that already holds [rowMutex]. */
    private suspend fun enqueueDrainHoldingRowLock(replace: Boolean) {
        // One gate for every automatic restart. pauseDownload, cancelDownload
        // and deleteDownload all restart the drain on their own, and none of
        // them knew about a queue-level pause, so any of them would silently
        // override it. resumeQueue clears the flag before calling here, so the
        // deliberate path is unaffected.
        if (downloadsPaused) return

        // Every entry point lands here (Book Detail, Downloads, the paused
        // notification's Resume, entitlement changes), so all of them get the
        // Wi-Fi only rule. A queued book sent over mobile data lets the drain
        // run on any connection, and that drain takes only such books.
        val waitForUnmetered = nextDrainWaitsForUnmetered()
        val policy = drainWorkPolicy(replace, drainRunning)
        android.util.Log.d("DownloadManager", "enqueueDrain policy=$policy unmetered=$waitForUnmetered")
        workManager.enqueueUniqueWork(DOWNLOAD_WORK_NAME, policy, drainRequest(waitForUnmetered))
    }

    private suspend fun nextDrainWaitsForUnmetered(): Boolean {
        val overrides = prunedOverrides()
        val overrideQueued = overrides.isNotEmpty() &&
            downloadItemDao.getDownloadable().any { it.id in overrides }
        return drainWaitsForUnmetered(wifiOnly, overrideQueued)
    }
}
