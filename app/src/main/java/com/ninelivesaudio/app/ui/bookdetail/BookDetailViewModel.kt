package com.ninelivesaudio.app.ui.bookdetail

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ninelivesaudio.app.data.local.converter.toDomain
import com.ninelivesaudio.app.data.remote.RemoteResult
import com.ninelivesaudio.app.data.remote.bookHistoryStart
import com.ninelivesaudio.app.data.local.dao.DownloadItemDao
import com.ninelivesaudio.app.data.repository.AudioBookRepository
import com.ninelivesaudio.app.data.repository.ListeningSessionRepository
import com.ninelivesaudio.app.data.repository.LibraryRepository
import com.ninelivesaudio.app.domain.model.AudioBook
import com.ninelivesaudio.app.domain.model.Chapter
import com.ninelivesaudio.app.domain.model.DownloadStatus
import com.ninelivesaudio.app.domain.model.ListeningSession
import com.ninelivesaudio.app.domain.model.AppMode
import com.ninelivesaudio.app.domain.model.isInActiveLibrary
import com.ninelivesaudio.app.entitlement.FreeTier
import com.ninelivesaudio.app.service.cover.CoverPicker
import com.ninelivesaudio.app.service.DownloadManager
import com.ninelivesaudio.app.service.ConnectivityMonitor
import com.ninelivesaudio.app.service.PlaybackEvent
import com.ninelivesaudio.app.service.PlaybackManager
import com.ninelivesaudio.app.service.RemoteMediaAccessDecision
import com.ninelivesaudio.app.service.remoteMediaAccessDecision
import com.ninelivesaudio.app.service.TRACK_LENGTHS_UNKNOWN_ERROR
import com.ninelivesaudio.app.service.userMessage
import com.ninelivesaudio.app.service.SettingsManager
import com.ninelivesaudio.app.service.download.WifiOnlyCopy
import com.ninelivesaudio.app.service.local.LocalFolderAccess
import com.ninelivesaudio.app.ui.downloads.DELETE_REFUSED_NOTICE
import com.ninelivesaudio.app.service.local.reconcileLocalBookAccess
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import javax.inject.Inject
import kotlin.math.roundToInt
import kotlin.time.Duration

/** The slice of the download rows and the stored flag that one book's page reads. */
internal data class BookDownloadFeed(val rowId: String?, val rowStatus: DownloadStatus?, val storedFlag: Boolean)

/**
 * Follows only this book's download row. Every row in the app is watched, but
 * a tick on another book's row, or on this one's byte count, changes nothing
 * the page shows, so it does not emit.
 */
internal fun bookDownloadFeed(
    bookId: String,
    rows: Flow<List<com.ninelivesaudio.app.data.local.entity.DownloadItemEntity>>,
    storedFlag: Flow<Boolean>,
): Flow<BookDownloadFeed> = combine(rows, storedFlag) { entities, flag ->
    val entity = entities.firstOrNull { it.audioBookId == bookId }
    BookDownloadFeed(entity?.id, entity?.toDomain()?.status, flag)
}.distinctUntilChanged()

/**
 * The stored flag counts only for a server book. A local import keeps its flag
 * set whatever happens to its folder, so the page's own folder check decides.
 */
internal fun shownAsDownloaded(isLocal: Boolean, storedFlag: Boolean, current: Boolean): Boolean =
    if (isLocal) current else storedFlag

/**
 * The download button for a download row, or for the book's own flag when it
 * has no row (a delete from the Downloads tab removes the row, and the page
 * must follow without being reopened).
 */
internal fun downloadButtonState(rowStatus: DownloadStatus?, bookIsDownloaded: Boolean): BookDetailViewModel.DownloadButtonState =
    when (rowStatus) {
        null -> if (bookIsDownloaded) BookDetailViewModel.DownloadButtonState.COMPLETED
        else BookDetailViewModel.DownloadButtonState.NONE
        // A provisional slot claim, taken before the metadata fetch returns. It
        // reads as Queued because that is what it is from the user's side: the
        // book is spoken for and nothing has downloaded yet.
        DownloadStatus.Preparing -> BookDetailViewModel.DownloadButtonState.QUEUED
        DownloadStatus.Queued -> BookDetailViewModel.DownloadButtonState.QUEUED
        DownloadStatus.Downloading -> BookDetailViewModel.DownloadButtonState.DOWNLOADING
        DownloadStatus.Paused -> BookDetailViewModel.DownloadButtonState.PAUSED
        DownloadStatus.Completed -> BookDetailViewModel.DownloadButtonState.COMPLETED
        DownloadStatus.Failed -> BookDetailViewModel.DownloadButtonState.NONE
        DownloadStatus.Cancelled -> BookDetailViewModel.DownloadButtonState.NONE
    }

/** How a Play tap went, and the player's own words for why it failed, if it said. */
internal data class HeardLoad(val loaded: Boolean, val reason: String?)

/** Run [load] while listening to the player's [events] for the reason it fails. */
internal suspend fun loadHearingWhy(
    events: Flow<PlaybackEvent>,
    load: suspend () -> Boolean,
): HeardLoad = coroutineScope {
    var reason: String? = null
    // Undispatched, so it is subscribed before the load can fail. The events have no replay.
    val listener = launch(start = CoroutineStart.UNDISPATCHED) {
        events.collect { event -> event.userMessage()?.let { reason = it } }
    }
    val loaded = load()
    // The reason is sent just before the load returns. Let the listener have its turn.
    if (!loaded) yield()
    listener.cancel()
    HeardLoad(loaded, reason.takeUnless { loaded })
}

/**
 * The page's line for a failed load: the player's reason, or a general one when
 * it gave none. The player's message on screen is brief, and is lost when the
 * app is not in front, so the page says it too.
 */
internal fun failedLoadNotice(reason: String?): String =
    reason ?: "That book could not be loaded. Check its source in Settings."

/** Settings cannot help with a file whose length is unknown. */
internal fun noticeOffersSettings(notice: String): Boolean = notice != TRACK_LENGTHS_UNKNOWN_ERROR

/**
 * Whether an open "Remove download?" question still has something to ask
 * about. A page that is still loading has not said yet.
 */
internal fun removeDownloadStillApplies(isLoading: Boolean, downloadState: BookDetailViewModel.DownloadButtonState): Boolean =
    isLoading || downloadState == BookDetailViewModel.DownloadButtonState.COMPLETED

enum class HistoryLoadStatus { NOT_LOADED, COMPLETE, PARTIAL, FAILED }

internal data class HistoryPresentation(
    val sessions: List<ListeningSession>,
    val status: HistoryLoadStatus,
    val message: String? = null,
)

internal fun historyPresentation(result: RemoteResult<List<ListeningSession>>): HistoryPresentation = when (result) {
    is RemoteResult.Ok -> HistoryPresentation(result.value, HistoryLoadStatus.COMPLETE)
    is RemoteResult.Partial -> HistoryPresentation(
        sessions = result.value,
        status = HistoryLoadStatus.PARTIAL,
        message = "Some listening history is shown, but loading stopped early: ${result.reason}",
    )
    is RemoteResult.Failed -> HistoryPresentation(
        sessions = emptyList(),
        status = HistoryLoadStatus.FAILED,
        message = "Listening history could not load: ${result.reason}",
    )
}

/**
 * The library list sync carries no chapters, so most server books open with an
 * empty chapter list. Fetch the single item for them while the server is
 * reachable. Scanned-local and archived books have nothing to ask the server.
 */
internal fun shouldFetchDetailChapters(
    book: AudioBook,
    appMode: AppMode,
    connection: ConnectivityMonitor.ConnectionStatus,
): Boolean =
    appMode == AppMode.AUDIOBOOKSHELF &&
        !book.isLocal &&
        !book.isArchived &&
        book.chapters.isEmpty() &&
        (connection == ConnectivityMonitor.ConnectionStatus.CONNECTED ||
            connection == ConnectivityMonitor.ConnectionStatus.SYNCING)

/** The stored chapters when the row has them, else the ones fetched for this screen. */
internal fun detailChapters(stored: List<Chapter>, fetched: List<Chapter>?): List<Chapter> =
    stored.ifEmpty { fetched.orEmpty() }.sortedBy { it.start }

/** What the book page offers for its cover. */
data class CoverActions(val showFindCover: Boolean, val showUseOriginal: Boolean)

/**
 * Find a cover is for local books (server books have Audiobookshelf's own cover tools)
 * and free for everyone. Use the original cover shows only when there is a pick to undo.
 */
internal fun coverActions(isLocal: Boolean, hasUserCover: Boolean): CoverActions =
    CoverActions(
        showFindCover = isLocal,
        showUseOriginal = isLocal && hasUserCover,
    )

/** Tracks resumes for one ViewModel lifetime, never across process recreation. */
internal class BookDetailResumeTracker {
    private var hasResumed = false

    fun shouldRefresh(): Boolean = hasResumed.also { hasResumed = true }
}

@HiltViewModel
class BookDetailViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val audioBookRepository: AudioBookRepository,
    private val playbackManager: PlaybackManager,
    private val downloadManager: DownloadManager,
    private val downloadItemDao: DownloadItemDao,
    private val listeningSessionRepository: ListeningSessionRepository,
    private val settingsManager: SettingsManager,
    private val libraryRepository: LibraryRepository,
    private val localFolderAccess: LocalFolderAccess,
    private val connectivityMonitor: ConnectivityMonitor,
    private val coverPicker: CoverPicker,
) : ViewModel() {

    private val bookId: String = savedStateHandle["bookId"] ?: ""

    // The active download row's id for this book, maintained reactively by
    // observeDownloadState (Room is the source of truth). Progress events are
    // matched against it so a replayed/late event from a cancelled or superseded
    // attempt for the same book can't bleed into a fresh attempt. Both collectors
    // run on viewModelScope's main dispatcher, so no synchronization is needed.
    private var currentDownloadId: String? = null

    /** Download button state shown on the detail screen. */
    enum class DownloadButtonState {
        NONE,         // Not downloaded, not in progress
        QUEUED,       // Queued, waiting to start
        DOWNLOADING,  // Actively downloading
        PAUSED,       // Download paused
        COMPLETED,    // Fully downloaded
    }

    data class UiState(
        /**
         * Why the last download request did not start.
         *
         * Non-null means the UI owes the user an explanation. Covers both the
         * free-tier slot refusal and a book with nothing downloadable, because
         * both used to fail in total silence.
         */
        val downloadNotice: String? = null,
        /** Whether [downloadNotice] should offer a route to the unlock screen. */
        val downloadNoticeOffersUnlock: Boolean = false,
        val playbackNotice: String? = null,
        val isLoading: Boolean = true,
        val book: AudioBook? = null,
        val title: String = "",
        val author: String = "",
        val narrator: String? = null,
        val seriesDisplay: String? = null,
        val description: String? = null,
        val coverUrl: String? = null,
        val duration: Duration = Duration.ZERO,
        val progress: Double = 0.0,
        val progressPercent: Int = 0,
        val hasProgress: Boolean = false,
        val isFinished: Boolean = false,
        val isDownloaded: Boolean = false,
        val isLocal: Boolean = false,
        val isArchived: Boolean = false,
        val sourceAccessible: Boolean = true,
        val needsFolderRecovery: Boolean = false,
        val chapters: List<Chapter> = emptyList(),
        val addedAt: Long? = null,
        val errorMessage: String? = null,
        val downloadState: DownloadButtonState = DownloadButtonState.NONE,
        val downloadProgress: Int = 0, // 0-100
        /** Whether the user paused the whole download queue. */
        val queuePaused: Boolean = false,
        val listeningSessions: List<ListeningSession> = emptyList(),
        val isHistoryExpanded: Boolean = false,
        val isHistoryLoading: Boolean = false,
        val historyLoadStatus: HistoryLoadStatus = HistoryLoadStatus.NOT_LOADED,
        val historyMessage: String? = null,
        val coverActions: CoverActions = CoverActions(false, false),
    ) {
        /** True when this book sits in a paused queue, so the page can say why nothing moves. */
        val waitingInPausedQueue: Boolean
            get() = queuePaused &&
                (downloadState == DownloadButtonState.QUEUED || downloadState == DownloadButtonState.DOWNLOADING)
    }

    private val _uiState = MutableStateFlow(UiState())
    val uiState: StateFlow<UiState> = _uiState.asStateFlow()
    private val resumeTracker = BookDetailResumeTracker()

    // Chapters from the single-item fetch, for a row the library list synced
    // without them. Held for this screen only and never written back, so the
    // shelf rows stay light.
    private var serverChapters: List<Chapter>? = null
    private var chapterFetchStarted = false

    init {
        if (bookId.isNotEmpty()) {
            loadBook()
            observeDownloadState()
            observeQueuePaused()
            observeDownloadProgress()
        }
    }

    private fun loadBook() {
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, errorMessage = null) }

            try {
                // Load from local DB
                val settings = settingsManager.currentSettings
                var book = audioBookRepository.getById(bookId)
                    ?.takeIf { it.isInActiveLibrary(settings) }

                // If not found locally, try server
                if (book == null && settings.appMode == AppMode.AUDIOBOOKSHELF) {
                    book = audioBookRepository.fetchFromServer(bookId)
                        ?.takeIf { it.isInActiveLibrary(settings) }
                    if (book != null) {
                        audioBookRepository.save(book)
                    }
                }

                if (book == null) {
                    _uiState.update {
                        it.copy(isLoading = false, errorMessage = "Book not found")
                    }
                    return@launch
                }

                val library = book.libraryId?.let { libraryRepository.getById(it) }
                val access = reconcileLocalBookAccess(
                    book,
                    localFolderAccess.accessibleLibraryIds(listOfNotNull(library)),
                )
                populateFromBook(
                    book = access.book,
                    sourceAccessible = access.isPlayable || access.book.isArchived,
                    needsFolderRecovery = access.needsFolderRecovery,
                )
                if (!chapterFetchStarted && shouldFetchDetailChapters(
                        book = access.book,
                        appMode = settings.appMode,
                        connection = connectivityMonitor.connectionStatus.value,
                    )
                ) {
                    chapterFetchStarted = true
                    loadServerChapters()
                }
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(isLoading = false, errorMessage = "Failed to load: ${e.message}")
                }
            }
        }
    }

    private fun loadServerChapters() {
        viewModelScope.launch {
            val fetched = try {
                audioBookRepository.fetchFromServer(bookId)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            if (fetched == null) {
                // The call failed, so a resume or a later open can try again.
                // A book the server says has no chapters is not asked twice.
                chapterFetchStarted = false
                return@launch
            }
            if (fetched.chapters.isEmpty()) return@launch
            serverChapters = fetched.chapters
            _uiState.update { state ->
                val held = state.book ?: return@update state
                state.copy(chapters = detailChapters(held.chapters, serverChapters))
            }
        }
    }

    private fun populateFromBook(
        book: AudioBook,
        sourceAccessible: Boolean,
        needsFolderRecovery: Boolean,
    ) {
        val seriesDisplay = if (!book.seriesName.isNullOrEmpty()) {
            if (book.seriesSequence.isNullOrEmpty()) {
                book.seriesName
            } else {
                "${book.seriesName} #${book.seriesSequence}"
            }
        } else null

        _uiState.update {
            it.copy(
                isLoading = false,
                book = book,
                title = book.title,
                author = book.author,
                narrator = book.narrator,
                seriesDisplay = seriesDisplay,
                description = book.description,
                coverUrl = book.effectiveCoverPath,
                duration = book.duration,
                progress = book.progress,
                progressPercent = book.progressPercent.roundToInt(),
                hasProgress = book.hasProgress,
                isFinished = book.isFinished,
                isDownloaded = book.isDownloaded,
                isLocal = book.isLocal,
                isArchived = book.isArchived,
                sourceAccessible = sourceAccessible,
                needsFolderRecovery = needsFolderRecovery,
                chapters = detailChapters(book.chapters, serverChapters),
                addedAt = book.addedAt,
                downloadState = if (book.isDownloaded) DownloadButtonState.COMPLETED else it.downloadState,
                coverActions = coverActions(book.isLocal, audioBookRepository.hasUserCover(book)),
            )
        }
    }

    // ─── Download State Observation ──────────────────────────────────────────

    private fun observeDownloadState() {
        viewModelScope.launch {
            bookDownloadFeed(bookId, downloadItemDao.observeAll(), audioBookRepository.observeIsDownloaded(bookId))
                .collect { feed ->
                    currentDownloadId = feed.rowId
                    _uiState.update {
                        val downloaded = shownAsDownloaded(it.isLocal, feed.storedFlag, it.isDownloaded)
                        it.copy(
                            downloadState = downloadButtonState(feed.rowStatus, downloaded),
                            isDownloaded = downloaded,
                        )
                    }
                }
        }
    }

    private fun observeQueuePaused() {
        viewModelScope.launch {
            downloadManager.queuePaused.collect { paused -> _uiState.update { it.copy(queuePaused = paused) } }
        }
    }

    private fun observeDownloadProgress() {
        viewModelScope.launch {
            downloadManager.progressUpdates.collect { progress ->
                // Match the current download row's id (cached by observeDownloadState)
                // instead of querying the DB every tick (~10x/sec). Comparing the id
                // — not just audioBookId — rejects a replayed/late event from a
                // cancelled or superseded attempt for the same book.
                if (progress.downloadId == currentDownloadId) {
                    val pct = if (progress.totalBytes > 0) {
                        (progress.downloadedBytes.toDouble() / progress.totalBytes * 100).toInt().coerceIn(0, 100)
                    } else 0
                    _uiState.update { it.copy(downloadProgress = pct) }
                }
            }
        }

        viewModelScope.launch {
            downloadManager.downloadCompleted.collect { completedItem ->
                if (completedItem.audioBookId == bookId) {
                    // The held book predates the download and has no local path,
                    // so Play would stream it (or refuse offline). Reload it and
                    // let the stored row decide. This flow replays its last event
                    // to new collectors, so trusting the event itself marked a
                    // book whose download was since deleted as downloaded.
                    loadBook()
                }
            }
        }
    }

    // ─── Actions ─────────────────────────────────────────────────────────────

    fun onScreenResumed() {
        if (resumeTracker.shouldRefresh()) {
            refresh()
        }
    }

    fun refresh() {
        loadBook()
    }

    /**
     * Load this book into PlaybackManager and start playback.
     * Called when user taps Play/Continue.
     * [onReady] is invoked after the book is loaded (navigate to Player).
     */
    fun playBook(onReady: () -> Unit) {
        val book = _uiState.value.book ?: return
        // Backstop symmetric with jumpToSession: the Play button is already
        // disabled for archived books, but never load a missing source.
        if (!canPlayBook(_uiState.value.isArchived, _uiState.value.sourceAccessible)) return
        val remoteAccess = remoteMediaAccessDecision(
            book = book,
            serverUrl = settingsManager.currentSettings.serverUrl,
            connectionStatus = connectivityMonitor.connectionStatus.value,
        )
        if (remoteAccess is RemoteMediaAccessDecision.Blocked) {
            _uiState.update { it.copy(playbackNotice = remoteAccess.message) }
            return
        }
        viewModelScope.launch {
            _uiState.update { it.copy(playbackNotice = null) }
            val load = loadHearingWhy(playbackManager.events) { playbackManager.loadAudioBook(book) }
            if (load.loaded) {
                onReady()
            } else {
                _uiState.update { it.copy(playbackNotice = failedLoadNotice(load.reason)) }
            }
        }
    }

    /** Queue this book for download. No-op for scanned-local books. */
    fun downloadBook() {
        val book = _uiState.value.book ?: return
        if (book.isLocal) return
        viewModelScope.launch {
            // Optimistic, then reconciled against the ACTUAL result. The
            // previous version set QUEUED and discarded the return value, so a
            // refused claim left the button reading "Queued..." forever with no
            // row behind it. Room never emits for a write that did not happen,
            // so nothing ever corrected it.
            val previous = _uiState.value.downloadState
            _uiState.update { it.copy(downloadState = DownloadButtonState.QUEUED, downloadProgress = 0) }

            when (val result = downloadManager.queueDownload(book)) {
                // Clear any previous notice. Leaving a stale "free keeps one
                // book" warning up after a retry that WORKED, or after the user
                // unlocked and came back, would be its own small lie.
                // A book held for Wi-Fi says so, or the Queued button just
                // sits there on mobile data looking broken.
                // The row can be one the book already had, and Room says
                // nothing about a row that did not change, so a button still on
                // the optimistic state takes that row's own status.
                is DownloadManager.QueueResult.Queued -> _uiState.update {
                    it.copy(
                        downloadState = if (it.downloadState == DownloadButtonState.QUEUED) {
                            downloadButtonState(result.item.status, it.isDownloaded)
                        } else it.downloadState,
                        downloadNotice = if (result.waitingForWifi) WifiOnlyCopy.QUEUED_NOTICE else null,
                        downloadNoticeOffersUnlock = false,
                    )
                }

                is DownloadManager.QueueResult.BlockedByFreeSlot -> {
                    // The free tier holds one offline book. Say so, out loud,
                    // and offer the way out. A cap enforced in silence reads as
                    // a broken download button, which is exactly how this was
                    // reported.
                    _uiState.update {
                        it.copy(
                            downloadState = previous,
                            downloadProgress = 0,
                            downloadNotice = FreeTier.downloadSlotNotice(result.onlyPausedInTheWay),
                            downloadNoticeOffersUnlock = true,
                        )
                    }
                }

                is DownloadManager.QueueResult.Failed -> _uiState.update {
                    it.copy(
                        downloadState = previous,
                        downloadProgress = 0,
                        // Surface the engine's own reason rather than dropping
                        // it. "No downloadable audio files found" is exactly the
                        // sort of thing the user needs to see, and it was being
                        // discarded here too.
                        downloadNotice = result.item.errorMessage
                            ?: "That book could not be queued for download.",
                        downloadNoticeOffersUnlock = false,
                    )
                }

                is DownloadManager.QueueResult.ServerUnavailable -> _uiState.update {
                    it.copy(
                        downloadState = previous,
                        downloadProgress = 0,
                        downloadNotice = result.message,
                        downloadNoticeOffersUnlock = false,
                    )
                }

                // The button already follows the row, or a newer tap's row.
                DownloadManager.QueueResult.Withdrawn -> Unit

                DownloadManager.QueueResult.NotApplicable ->
                    _uiState.update { it.copy(downloadState = previous, downloadProgress = 0) }
            }
        }
    }

    /** Delete the downloaded files for this book. */
    fun dismissDownloadNotice() {
        _uiState.update { it.copy(downloadNotice = null, downloadNoticeOffersUnlock = false) }
    }

    fun deleteDownload() {
        viewModelScope.launch {
            if (!downloadManager.deleteDownload(bookId)) {
                _uiState.update { it.copy(downloadNotice = DELETE_REFUSED_NOTICE) }
                return@launch
            }
            _uiState.update {
                it.copy(
                    isDownloaded = false,
                    downloadState = DownloadButtonState.NONE,
                    downloadProgress = 0,
                )
            }
        }
    }

    // ─── Listening History ────────────────────────────────────────────────────

    fun toggleHistoryExpanded() {
        val wasExpanded = _uiState.value.isHistoryExpanded
        _uiState.update { it.copy(isHistoryExpanded = !wasExpanded) }
        if (!wasExpanded &&
            _uiState.value.historyLoadStatus != HistoryLoadStatus.COMPLETE &&
            !_uiState.value.isHistoryLoading
        ) {
            loadListeningSessions()
        }
    }

    private fun loadListeningSessions() {
        _uiState.update { it.copy(isHistoryLoading = true, historyMessage = null) }
        viewModelScope.launch {
            try {
                val presentation = historyPresentation(
                    listeningSessionRepository.getSessionsForBook(
                        bookId,
                        bookHistoryStart(_uiState.value.book?.addedAt),
                    ),
                )
                _uiState.update {
                    it.copy(
                        listeningSessions = presentation.sessions,
                        isHistoryLoading = false,
                        historyLoadStatus = presentation.status,
                        historyMessage = presentation.message,
                    )
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                val presentation = historyPresentation(
                    RemoteResult.Failed(e.message ?: "unknown error"),
                )
                _uiState.update {
                    it.copy(
                        listeningSessions = presentation.sessions,
                        isHistoryLoading = false,
                        historyLoadStatus = presentation.status,
                        historyMessage = presentation.message,
                    )
                }
            }
        }
    }

    /**
     * Load this book, seek to the session's position, and navigate to the player.
     */
    fun jumpToSession(session: ListeningSession, onReady: () -> Unit) {
        val book = _uiState.value.book ?: return
        // An archived book's source file is gone; jumping would try to load a
        // missing URI. History stays visible (read-only), so tapping a row is a
        // no-op rather than a doomed load.
        if (!canPlayBook(_uiState.value.isArchived, _uiState.value.sourceAccessible)) return
        val remoteAccess = remoteMediaAccessDecision(
            book = book,
            serverUrl = settingsManager.currentSettings.serverUrl,
            connectionStatus = connectivityMonitor.connectionStatus.value,
        )
        if (remoteAccess is RemoteMediaAccessDecision.Blocked) {
            _uiState.update { it.copy(playbackNotice = remoteAccess.message) }
            return
        }
        viewModelScope.launch {
            val loaded = playbackManager.loadAudioBook(book)
            if (loaded) {
                playbackManager.seekTo(session.currentTime)
                onReady()
            }
        }
    }

    /** Use the original cover: drop the user's pick and show the scan's art again. */
    fun useOriginalCover() {
        val id = _uiState.value.book?.id ?: return
        viewModelScope.launch {
            coverPicker.useOriginal(id)
            loadBook()
        }
    }

    /**
     * Permanently delete this (archived) book and everything tied to it, then
     * invoke [onDeleted] to leave the screen. Cascade wired in Task 7.
     */
    fun deleteForever(onDeleted: () -> Unit) {
        val id = _uiState.value.book?.id ?: return
        viewModelScope.launch {
            // Stop playback first if this is the live book, so the session-sync
            // coroutine can't re-write the rows we're about to delete.
            if (playbackManager.holdsBook(id)) {
                playbackManager.cancelLoad()
                playbackManager.stop()
            }
            audioBookRepository.deleteLocalBookForever(id)
            onDeleted()
        }
    }
}

/**
 * Only an archived book blocks playback — its source file is gone. Everything
 * else plays: a scanned-local book from its file, a downloaded remote book from
 * disk, and a normal server book streams on demand (isLocal=false,
 * isDownloaded=false is the common Audiobookshelf online case).
 */
internal fun canPlayBook(isArchived: Boolean, sourceAccessible: Boolean): Boolean =
    !isArchived && sourceAccessible
