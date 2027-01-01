package com.ninelivesaudio.app.service.download

import android.content.Context
import android.content.pm.ServiceInfo
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.ninelivesaudio.app.data.local.converter.toDomain
import com.ninelivesaudio.app.data.local.converter.toEntity
import com.ninelivesaudio.app.data.local.dao.AudioBookDao
import com.ninelivesaudio.app.data.local.dao.DownloadItemDao
import com.ninelivesaudio.app.data.remote.ApiService
import com.ninelivesaudio.app.service.DownloadManager
import com.ninelivesaudio.app.service.SettingsManager
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Drains the download queue: promotes to a dataSync foreground service, then
 * loops, picking the next downloadable item from Room and running the engine on
 * it until the queue is empty. One worker handles the whole queue, so downloads
 * are strictly sequential (a plain loop, not a WorkManager dependency chain) and
 * a single foreground service covers the whole batch.
 *
 * Plain [CoroutineWorker] instantiated by WorkManager's default factory; it pulls
 * its singletons through a Hilt [EntryPoint] (no androidx.hilt:hilt-work needed).
 */
class DownloadQueueWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface Deps {
        fun downloadEngine(): DownloadEngine
        fun downloadItemDao(): DownloadItemDao
        fun audioBookDao(): AudioBookDao
        fun downloadManager(): DownloadManager
        fun downloadOwnership(): DownloadOwnership
        fun settingsManager(): SettingsManager
        fun apiService(): ApiService
    }

    private val deps: Deps by lazy {
        EntryPointAccessors.fromApplication(applicationContext, Deps::class.java)
    }

    /**
     * Whether this drain was enqueued to wait for Wi-Fi. A request from before
     * the Wi-Fi only setting carries no input and reads false, so with the
     * setting on it only takes books sent over mobile data.
     */
    private val unmetered: Boolean
        get() = inputData.getBoolean(KEY_DRAIN_UNMETERED, false)

    /** This run, so a late finish never clears a newer drain. See [RunningDrain]. */
    private val run = DrainRun(params.id, params.runAttemptCount)

    override suspend fun doWork(): Result = try {
        deps.downloadManager().onDrainStarted(run, unmetered)
        drain()
    } catch (lost: ForegroundLostException) {
        // A stop that is already under way (pause, cancel) wins over this.
        currentCoroutineContext().ensureActive()
        android.util.Log.w(TAG, "no foreground service, queue waits for the next app open", lost)
        DownloadNotifications.clearActive(applicationContext)
        deps.downloadManager().onForegroundLost(run)
        // Not a failure: every row is as it was, and nothing here can retry
        // until the user opens the app.
        Result.success()
    } finally {
        // Cleared on EVERY exit path, including cancellation. Pauses and the
        // entitlement drop wait on this to know the engine has stopped. Even
        // when that wait times out, the engine's writes go through
        // DownloadOwnership and land only while the row is still its own.
        deps.downloadManager().onDrainStopped(run)
    }

    private suspend fun drain(): Result {
        android.util.Log.d(TAG, "drain START")
        DownloadNotifications.ensureChannel(applicationContext)

        // Cold start after process death / reboot: WorkManager can run this worker
        // before NineLivesApp's async onCreate init finishes, leaving the API with
        // a placeholder base URL and no auth token. Load settings + token here
        // (idempotent) so restored downloads hit the real server and survive,
        // instead of failing against http://localhost with no auth.
        val settingsReadable = settingsReadyForDrain(
            loadSettings = {
                deps.settingsManager().loadSettings()
                deps.apiService().initializeFromSettings()
            },
            storageUnavailable = { deps.settingsManager().storageUnavailable.value },
            // Same stand down as a refused foreground service: the rows wait for the next app open.
            standDown = { deps.downloadManager().onForegroundLost(run) },
        )
        if (!settingsReadable) return Result.success()

        val dao = deps.downloadItemDao()
        val books = deps.audioBookDao()
        val engine = deps.downloadEngine()
        val manager = deps.downloadManager()
        val ownership = deps.downloadOwnership()

        while (true) {
            if (manager.isDownloadsPaused()) {
                android.util.Log.d(TAG, "queue paused; stopping drain")
                break
            }
            // While free, the drain sees only the slot winner. selectNextDownload
            // orders by age, so an unfiltered list would meet a PRESERVED loser
            // first and start downloading a book the free tier cannot keep.
            val active = manager.filterToSlotWinner(dao.getDownloadable().map { it.toDomain() })
            // With Wi-Fi only on, a drain running on any connection takes only
            // books the user sent over mobile data. When nothing it may start
            // is left, the manager hands the rest to a drain that waits for Wi-Fi.
            val item = selectNextDownload(manager.runnableOnDrain(active, unmetered))
            if (item == null) {
                if (manager.finishDrainOrContinue(run, unmetered)) continue
                break
            }
            android.util.Log.d(TAG, "next id=${item.id} status=${item.status} title=${item.title}")

            val bookEntity = books.getById(item.audioBookId)
            if (bookEntity == null) {
                // No audiobook to download; mark Failed so we don't loop on it.
                // Written onto the row as it is now, and only while it is still
                // waiting to download: the user may have cancelled it since the
                // read above. Under the engine lock, so no older engine is still
                // on another book and the write is never refused for that.
                android.util.Log.d(TAG, "book missing for id=${item.id} -> Failed")
                manager.runEngine {
                    ownership.recordFailure(
                        downloadId = item.id,
                        errorMessage = "Audiobook not found",
                        downloadedBytes = item.downloadedBytes,
                        readRow = { dao.getById(item.id)?.toDomain() },
                        writeRow = { dao.upsert(it.toEntity()) },
                    )
                }
                continue
            }
            val book = bookEntity.toDomain()

            // Promote to / keep the foreground service. The first call starts the
            // FGS for the whole batch; later calls just update the notification, so
            // there is never a second foreground-service start mid-queue.
            // Android can refuse it (see DownloadForeground.kt), which ends the drain.
            promoteOrStop(
                promote = { setForeground(foregroundInfo(item.id, item.title, item.downloadedBytes, item.totalBytes)) },
                isForeground = { workReachedForeground(applicationContext) },
            )

            // Stream on IO (blocking network reads + file writes). The UI overlay
            // updates every tick, but the FGS notification only refreshes when the
            // displayed percent changes: the engine reports progress ~10x/second
            // and Android rate-limits notification posts, so unthrottled updates
            // get dropped and the bar appears frozen / far behind.
            var lastNotifiedPercent = -1
            // One engine at a time across drains: a replacement waits here until
            // a cancelled drain's engine has really exited. The wait can outlast
            // an old engine or a user action, so the engine claims the row only
            // if it is still downloadable, and returns null otherwise.
            val result = manager.runEngine {
                withContext(Dispatchers.IO) {
                    engine.download(item, book) { id, downloaded, total ->
                        manager.publishProgress(id, downloaded, total)
                        val percent = if (total > 0) {
                            ((downloaded.toDouble() / total) * 100).toInt()
                        } else {
                            -1
                        }
                        if (percent != lastNotifiedPercent) {
                            lastNotifiedPercent = percent
                            // Runs inside the engine's retry block, so a plain
                            // exception here would fail a healthy book.
                            promoteOrStop(promote = { setForeground(foregroundInfo(item.id, item.title, downloaded, total)) })
                        }
                    }
                }
            } ?: continue
            manager.notifyTerminal(result)
            android.util.Log.d(TAG, "done id=${item.id} result=${result.status}")
        }

        android.util.Log.d(TAG, "drain END (nothing left this drain may start)")
        // Best-effort: drop the ongoing notification when there is nothing left.
        // (Skipped when paused, where the standalone paused notification stands in.)
        if (!manager.isDownloadsPaused()) {
            DownloadNotifications.clearActive(applicationContext)
        }
        return Result.success()
    }

    private fun foregroundInfo(downloadId: String, title: String, downloaded: Long, total: Long): ForegroundInfo {
        val notification =
            DownloadNotifications.downloadNotification(applicationContext, downloadId, title, downloaded, total)
        // minSdk is 30, so the typed foreground service is always available.
        return ForegroundInfo(
            DownloadNotifications.NOTIFICATION_ID,
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
    }

    companion object {
        private const val TAG = "DownloadQueueWorker"
    }
}

/**
 * Loads what a drain needs. False when settings storage cannot be read, after
 * [standDown]. Without the server address and login every queued book would use
 * up its retries and be marked Failed, so the drain must not touch any.
 */
internal suspend fun settingsReadyForDrain(
    loadSettings: suspend () -> Unit,
    storageUnavailable: () -> Boolean,
    standDown: suspend () -> Unit,
): Boolean {
    loadSettings()
    if (!storageUnavailable()) return true
    standDown()
    return false
}
