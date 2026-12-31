package com.ninelivesaudio.app.ui.downloads

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ninelivesaudio.app.data.local.converter.toDomain
import com.ninelivesaudio.app.data.local.dao.DownloadItemDao
import com.ninelivesaudio.app.domain.model.AppMode
import com.ninelivesaudio.app.domain.model.AudioBook
import com.ninelivesaudio.app.domain.model.DownloadItem
import com.ninelivesaudio.app.entitlement.FreeTier
import com.ninelivesaudio.app.service.ConnectivityMonitor
import com.ninelivesaudio.app.service.ConnectivityMonitor.ConnectionStatus
import com.ninelivesaudio.app.service.DownloadManager
import com.ninelivesaudio.app.service.SettingsManager
import com.ninelivesaudio.app.service.download.isWaitingForWifi
import com.ninelivesaudio.app.service.download.queuePauseHolds
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class DownloadsViewModel @Inject constructor(
    private val downloadManager: DownloadManager,
    private val downloadItemDao: DownloadItemDao,
    private val connectivityMonitor: ConnectivityMonitor,
    private val settingsManager: SettingsManager,
) : ViewModel() {

    // ─── UI State ────────────────────────────────────────────────────────────

    data class DownloadUiItem(
        val download: DownloadItem,
        val coverPath: String? = null,
    )

    data class UiState(
        val activeDownloads: List<DownloadUiItem> = emptyList(),
        val completedDownloads: List<DownloadUiItem> = emptyList(),
        val showEmptyState: Boolean = true,
        val connectionStatus: ConnectionStatus = ConnectionStatus.OFFLINE,
        val isLocalMode: Boolean = false,
        /** Why the last Resume or Retry did not start, or null. */
        val notice: String? = null,
        /** The "Download on Wi-Fi only" setting. */
        val wifiOnly: Boolean = true,
        /** Whether the current network may cost money. Unknown counts as metered. */
        val onMeteredNetwork: Boolean = true,
        /** Downloads the user already sent over mobile data. */
        val meteredOverrides: Set<String> = emptySet(),
        /** Whether the user paused the whole queue. */
        val queuePaused: Boolean = false,
    ) {
        /** The paused notice with Resume shows only while Resume would start something listed. */
        val showQueuePaused: Boolean
            get() = queuePaused && queuePauseHolds(activeDownloads.map { it.download })

        /** True when Wi-Fi only is what holds [download] back right now. */
        fun waitingForWifi(download: DownloadItem): Boolean = isWaitingForWifi(
            status = download.status,
            wifiOnly = wifiOnly,
            metered = onMeteredNetwork,
            overridden = download.id in meteredOverrides,
        )
    }

    private val _uiState = MutableStateFlow(UiState())
    val uiState: StateFlow<UiState> = _uiState.asStateFlow()

    // Most recent live byte counts per download id, keyed by download id. The DAO
    // row lags behind the live download stream, so we overlay these whenever the
    // active list is (re)built — otherwise a DB-driven rebuild snaps the progress
    // bar backward to the last persisted byte count. Only touched from
    // viewModelScope collectors (Main dispatcher), so no synchronization needed.
    private var liveProgress: Map<String, Pair<Long, Long>> = emptyMap()

    private fun DownloadUiItem.withLiveProgress(): DownloadUiItem {
        val live = liveProgress[download.id] ?: return this
        // Keep whichever byte count is further along so a stale live entry can
        // never drag a freshly-persisted DB value backward.
        val downloaded = maxOf(download.downloadedBytes, live.first)
        val total = maxOf(download.totalBytes, live.second)
        return copy(download = download.copy(downloadedBytes = downloaded, totalBytes = total))
    }

    init {
        // The download rows and the downloaded book rows feed both lists. The
        // queries re-run on every download progress write and every book row
        // write (playback saves its place), so unchanged lists are dropped
        // before they reach the screen.
        viewModelScope.launch {
            combine(
                downloadItemDao.observeAllWithBooks(),
                downloadItemDao.observeDownloadedServerBooks(),
            ) { rows, books ->
                splitDownloadRows(
                    rows = rows.map { row ->
                        DownloadRow(
                            download = row.download.toDomain(),
                            coverPath = row.coverPath,
                            bookIsDownloaded = row.bookIsDownloaded == 1,
                        )
                    },
                    downloadedBooks = books.map { book ->
                        DownloadedBook(audioBookId = book.id, title = book.title, coverPath = book.coverPath)
                    },
                )
            }
                .distinctUntilChanged()
                .collect { lists ->
                    val active = lists.active.map {
                        DownloadUiItem(download = it.download, coverPath = it.coverPath).withLiveProgress()
                    }
                    val completed = lists.completed.map {
                        DownloadUiItem(download = it.download, coverPath = it.coverPath)
                    }
                    // Drop live entries for downloads that are no longer active so the
                    // overlay map cannot grow without bound.
                    val activeIds = active.mapTo(HashSet()) { it.download.id }
                    liveProgress = liveProgress.filterKeys { it in activeIds }
                    _uiState.update {
                        it.copy(
                            activeDownloads = active,
                            completedDownloads = completed,
                            showEmptyState = active.isEmpty() && completed.isEmpty(),
                        )
                    }
                }
        }

        // Observe progress updates
        viewModelScope.launch {
            downloadManager.progressUpdates.collect { progress ->
                // Record the live byte counts so a later DB-driven rebuild keeps them.
                liveProgress = liveProgress + (progress.downloadId to
                    (progress.downloadedBytes to progress.totalBytes))
                _uiState.update { state ->
                    state.copy(
                        activeDownloads = state.activeDownloads.map { uiItem ->
                            if (uiItem.download.id == progress.downloadId) {
                                uiItem.copy(
                                    download = uiItem.download.copy(
                                        downloadedBytes = progress.downloadedBytes,
                                        totalBytes = progress.totalBytes,
                                    )
                                )
                            } else uiItem
                        }
                    )
                }
            }
        }

        // Observe connection status
        viewModelScope.launch {
            connectivityMonitor.connectionStatus.collect { status ->
                _uiState.update { it.copy(connectionStatus = status) }
            }
        }

        // Observe app mode so the empty state can explain why downloads
        // are unavailable in LOCAL mode.
        viewModelScope.launch {
            settingsManager.settings.collect { settings ->
                _uiState.update {
                    it.copy(
                        isLocalMode = settings.appMode == AppMode.LOCAL,
                        wifiOnly = settings.downloadOnWifiOnly,
                    )
                }
            }
        }

        // What decides whether a download is waiting for Wi-Fi rather than stuck.
        viewModelScope.launch {
            connectivityMonitor.isMetered.collect { metered ->
                _uiState.update { it.copy(onMeteredNetwork = metered) }
            }
        }
        viewModelScope.launch {
            downloadManager.meteredOverrides.collect { ids ->
                _uiState.update { it.copy(meteredOverrides = ids) }
            }
        }
        viewModelScope.launch {
            downloadManager.queuePaused.collect { paused ->
                _uiState.update { it.copy(queuePaused = paused) }
            }
        }
    }

    // ─── Actions ─────────────────────────────────────────────────────────────

    fun pauseDownload(downloadId: String) {
        viewModelScope.launch {
            downloadManager.pauseDownload(downloadId)
        }
    }

    fun resumeDownload(downloadId: String) {
        viewModelScope.launch {
            val result = downloadManager.resumeDownload(downloadId)
            _uiState.update { it.copy(notice = resumeNotice(result)) }
        }
    }

    /** Start the whole queue again after a pause. */
    fun resumeQueue() {
        viewModelScope.launch {
            downloadManager.resumeQueue()
        }
    }

    /** Start a download waiting for Wi-Fi over mobile data, without changing the setting. */
    fun startOnMobileData(downloadId: String) {
        viewModelScope.launch {
            downloadManager.startOnMobileData(downloadId)
        }
    }

    fun dismissNotice() {
        _uiState.update { it.copy(notice = null) }
    }

    fun cancelDownload(downloadId: String) {
        viewModelScope.launch {
            downloadManager.cancelDownload(downloadId)
        }
    }

    fun deleteDownload(audioBookId: String) {
        viewModelScope.launch {
            if (!downloadManager.deleteDownload(audioBookId)) {
                _uiState.update { it.copy(notice = DELETE_REFUSED_NOTICE) }
            }
        }
    }

    /** Queue a new download for an audiobook. */
    fun queueDownload(audioBook: AudioBook) {
        viewModelScope.launch {
            downloadManager.queueDownload(audioBook)
        }
    }
}

/** What a delete says when it kept the files because they might not be only this book's. */
internal const val DELETE_REFUSED_NOTICE =
    "Couldn't safely remove this book's files, so it's still downloaded. " +
        "Another download may share its folder, or the download folder changed since."

/**
 * A Retry the free slot refuses has to say so. It used to requeue anyway and
 * sit in Queued forever with no word.
 */
internal fun resumeNotice(result: DownloadManager.ResumeResult): String? = when (result) {
    DownloadManager.ResumeResult.BLOCKED_BY_FREE_SLOT -> FreeTier.DOWNLOAD_SLOT_NOTICE
    DownloadManager.ResumeResult.RESUMED,
    DownloadManager.ResumeResult.NOT_RESUMABLE -> null
}
