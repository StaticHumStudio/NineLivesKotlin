package com.ninelivesaudio.app.service

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.audiofx.Equalizer
import android.media.audiofx.LoudnessEnhancer
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.*
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import android.media.MediaMetadataRetriever
import androidx.media3.exoplayer.ExoPlayer
import com.ninelivesaudio.app.entitlement.EffectiveSettingsRepository
import com.ninelivesaudio.app.entitlement.FreeTier
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.ninelivesaudio.app.data.local.dao.AudioBookDao
import com.ninelivesaudio.app.data.remote.ApiService
import com.ninelivesaudio.app.data.repository.AudioBookRepository
import com.ninelivesaudio.app.data.repository.ListeningSessionRepository
import com.ninelivesaudio.app.data.repository.LibraryRepository
import com.ninelivesaudio.app.data.repository.PendingProgressQueueOwner
import com.ninelivesaudio.app.data.repository.ProgressRepository
import com.ninelivesaudio.app.data.repository.ServerSpot
import com.ninelivesaudio.app.data.repository.serverProgressPositionSeconds
import com.ninelivesaudio.app.data.remote.ServerProgressRead
import com.ninelivesaudio.app.domain.model.AppMode
import com.ninelivesaudio.app.domain.model.UserProgress
import com.ninelivesaudio.app.domain.model.AppSettings
import com.ninelivesaudio.app.domain.model.AudioBook
import com.ninelivesaudio.app.domain.model.Chapter
import com.ninelivesaudio.app.domain.model.PlaybackSessionInfo
import com.ninelivesaudio.app.domain.model.isInActiveLibrary
import com.ninelivesaudio.app.service.local.LocalFolderAccess
import com.ninelivesaudio.app.service.local.reconcileLocalBookAccess
import com.ninelivesaudio.app.service.download.DownloadManifestBackfill
import com.ninelivesaudio.app.service.download.MANIFEST_BACKFILL_TIMEOUT
import com.ninelivesaudio.app.service.download.needsManifestBackfill
import com.ninelivesaudio.app.service.download.resolveDownloadFileNames
import com.ninelivesaudio.app.service.download.trackFileInside
import com.ninelivesaudio.app.MainActivity
import androidx.media3.session.MediaController
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import dagger.Lazy
import dagger.hilt.android.qualifiers.ApplicationContext
import okhttp3.OkHttpClient
import okhttp3.Request
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import com.ninelivesaudio.app.widget.waitedFor

enum class PlaybackState {
    STOPPED, LOADING, PLAYING, PAUSED, BUFFERING
}

@OptIn(UnstableApi::class)
internal fun createPlaybackDataSourceFactory(
    context: Context,
    okHttpClient: OkHttpClient,
): DataSource.Factory = DefaultDataSource.Factory(
    context,
    OkHttpDataSource.Factory(okHttpClient),
)

internal const val AUTO_SEEK_BACK_10 = "com.ninelivesaudio.app.AUTO_SEEK_BACK_10"
internal const val AUTO_SEEK_FORWARD_30 = "com.ninelivesaudio.app.AUTO_SEEK_FORWARD_30"

internal fun autoSeekSeconds(customAction: String): Int? = when (customAction) {
    AUTO_SEEK_BACK_10 -> -10
    AUTO_SEEK_FORWARD_30 -> 30
    else -> null
}

internal fun audiobookSessionCommands(): List<SessionCommand> = listOf(
    SessionCommand(AUTO_SEEK_BACK_10, Bundle.EMPTY),
    SessionCommand(AUTO_SEEK_FORWARD_30, Bundle.EMPTY),
)

internal data class AudiobookButtonSpec(
    val icon: Int,
    val displayName: String,
    // List<Int>, not IntArray: a data class' generated equals()/hashCode()
    // uses IntArray's identity equality, which silently broke structural
    // comparisons of AudiobookButtonSpec (and anything containing one).
    val slots: List<Int>,
    val playerCommand: Int? = null,
    val customAction: String? = null,
)

@OptIn(UnstableApi::class)
internal fun audiobookButtonSpecs(): List<AudiobookButtonSpec> = listOf(
    AudiobookButtonSpec(
        icon = CommandButton.ICON_SKIP_BACK_10,
        displayName = "Back 10 seconds",
        slots = listOf(CommandButton.SLOT_BACK),
        customAction = AUTO_SEEK_BACK_10,
    ),
    AudiobookButtonSpec(
        icon = CommandButton.ICON_SKIP_FORWARD_30,
        displayName = "Forward 30 seconds",
        slots = listOf(CommandButton.SLOT_FORWARD),
        customAction = AUTO_SEEK_FORWARD_30,
    ),
    AudiobookButtonSpec(
        icon = CommandButton.ICON_PREVIOUS,
        displayName = "Previous chapter",
        slots = listOf(CommandButton.SLOT_BACK_SECONDARY, CommandButton.SLOT_OVERFLOW),
        playerCommand = Player.COMMAND_SEEK_TO_PREVIOUS,
    ),
    AudiobookButtonSpec(
        icon = CommandButton.ICON_NEXT,
        displayName = "Next chapter",
        slots = listOf(CommandButton.SLOT_FORWARD_SECONDARY, CommandButton.SLOT_OVERFLOW),
        playerCommand = Player.COMMAND_SEEK_TO_NEXT,
    ),
)

@SuppressLint("WrongConstant")
@OptIn(UnstableApi::class)
internal fun audiobookMediaButtonPreferences(): List<CommandButton> =
    audiobookButtonSpecs().map { spec ->
        // Lint loses CommandButton's IntDef through List-to-IntArray spreading.
        // The private specs above are closed over the six valid slot constants.
        val builder = CommandButton.Builder(spec.icon)
            .setDisplayName(spec.displayName)
            .setSlots(*spec.slots.toIntArray())
        if (spec.customAction != null) {
            builder.setSessionCommand(SessionCommand(spec.customAction, Bundle.EMPTY))
        } else {
            builder.setPlayerCommand(checkNotNull(spec.playerCommand))
        }
        builder.build()
    }

internal data class PlaybackIntentTransition(
    val state: PlaybackState,
    val startPlaybackWork: Boolean,
    val stopPlaybackWork: Boolean,
    val syncPause: Boolean,
)

internal fun playbackIntentTransition(
    playerReady: Boolean,
    playWhenReady: Boolean,
    playbackWorkActive: Boolean,
): PlaybackIntentTransition {
    val state = when {
        !playWhenReady -> PlaybackState.PAUSED
        playerReady -> PlaybackState.PLAYING
        else -> PlaybackState.BUFFERING
    }
    val startPlaybackWork = state == PlaybackState.PLAYING && !playbackWorkActive
    val stopPlaybackWork = state == PlaybackState.PAUSED && playbackWorkActive
    return PlaybackIntentTransition(
        state = state,
        startPlaybackWork = startPlaybackWork,
        stopPlaybackWork = stopPlaybackWork,
        syncPause = stopPlaybackWork,
    )
}

internal fun playbackWorkActive(
    positionPollingJob: Job?,
    sessionSyncJob: Job?,
): Boolean = positionPollingJob?.isActive == true || sessionSyncJob?.isActive == true

internal fun shouldReportPolledPosition(hasBook: Boolean, @Suppress("UNUSED_PARAMETER") duration: Duration): Boolean =
    hasBook

internal enum class DownloadRemovalAction { NONE, UNLOAD, STOP_LOAD_AND_UNLOAD, REFRESH_ONLY }

/**
 * What the player does when a server download is deleted (#89). Only a book
 * the player loaded from that download's files lets go: a book it streams
 * (started before the download finished) keeps playing, and a local import
 * never had a download. A load still under way stops before it reads files
 * that are gone.
 */
internal fun downloadRemovalAction(
    currentBook: AudioBook?,
    removedBookId: String,
    loading: Boolean,
): DownloadRemovalAction = when {
    currentBook == null || currentBook.id != removedBookId || currentBook.isLocal -> DownloadRemovalAction.NONE
    !currentBook.isDownloaded || currentBook.localPath.isNullOrEmpty() -> DownloadRemovalAction.NONE
    loading -> DownloadRemovalAction.STOP_LOAD_AND_UNLOAD
    else -> DownloadRemovalAction.UNLOAD
}

/**
 * [downloadRemovalAction] for a player that may be loading a book that is not
 * current yet (#42). A delete of the loading book's download stops that load.
 * A delete of the retained book's download while another book loads only
 * refreshes its row: the retained book has no media left, and stopping would
 * release the player under the loading book.
 */
internal fun downloadRemovalTarget(
    current: AudioBook?,
    loading: AudioBook?,
    removedBookId: String,
): DownloadRemovalAction {
    if (loading?.id == removedBookId) return downloadRemovalAction(loading, removedBookId, loading = true)
    val action = downloadRemovalAction(current, removedBookId, loading = false)
    return if (loading != null && action == DownloadRemovalAction.UNLOAD) DownloadRemovalAction.REFRESH_ONLY else action
}

internal class PlaybackLoadOwner {
    private val ownerLock = Any()
    private var nextRequest = 0L
    private var activeRequest: Long? = null
    private val pendingRequests = sortedSetOf<Long>()
    private val requestChanges = MutableStateFlow(0L)
    private val diskLoadBooks = mutableMapOf<Long, String>()

    fun newRequest(): Long = synchronized(ownerLock) {
        (++nextRequest).also(pendingRequests::add)
    }

    /**
     * A request for the startup restore, or null when the listener got there
     * first: a book is loaded or loading ([playerHasBook]), or a load is still
     * looking its book up. One step, so no load can slip in between.
     */
    fun newRestoreRequest(playerHasBook: Boolean): Long? = synchronized(ownerLock) {
        if (playerHasBook || pendingRequests.isNotEmpty()) null else newRequest()
    }

    suspend fun claim(request: Long): Boolean {
        while (true) {
            val observedChange = requestChanges.value
            synchronized(ownerLock) {
                if (request !in pendingRequests) return false
                if (pendingRequests.lastOrNull() == request) {
                    pendingRequests.removeAll { it <= request }
                    activeRequest = request
                    requestChanges.value += 1L
                    return true
                }
            }
            requestChanges.first { it != observedChange }
        }
    }

    /** Notes that [request] is loading [bookId] from its downloaded files. */
    fun trackLoad(request: Long, bookId: String) = synchronized(ownerLock) {
        diskLoadBooks[request] = bookId
    }

    /**
     * Cancels every load of [bookId] from disk, whether it has claimed the
     * player yet or not (a delete can land before the load has set its book
     * or its loading state). True when one was cancelled.
     */
    fun cancelLoadsOf(bookId: String, staged: StagedLoad): Boolean {
        val requests = synchronized(ownerLock) {
            val requests = diskLoadBooks.filterValues { it == bookId }.keys.toSet()
            if (requests.isNotEmpty()) {
                requests.forEach { request ->
                    diskLoadBooks.remove(request)
                    pendingRequests.remove(request)
                    if (activeRequest == request) activeRequest = null
                }
                requestChanges.value += 1L
            }
            requests
        }
        // Like [cancelAll], a cancelled load's staging goes with it, and only its own.
        requests.forEach(staged::clear)
        return requests.isNotEmpty()
    }

    fun abandon(request: Long): Boolean = synchronized(ownerLock) {
        diskLoadBooks.remove(request)
        val wasNewest = pendingRequests.lastOrNull() == request
        if (pendingRequests.remove(request)) {
            requestChanges.value += 1L
        }
        wasNewest
    }

    /**
     * Cancels every load and clears the staging of the one that owned the
     * player. It takes the staging on purpose: a cancel that left it set kept
     * the mini player on the cancelled book, with play ignored, until that
     * load came back from the server. A newer load's staging is left alone.
     */
    fun cancelAll(staged: StagedLoad) {
        val cancelled = synchronized(ownerLock) {
            val active = activeRequest
            activeRequest = null
            pendingRequests.clear()
            requestChanges.value += 1L
            active
        }
        cancelled?.let(staged::clear)
    }

    fun isCurrent(request: Long): Boolean = synchronized(ownerLock) {
        request == activeRequest
    }
}

internal data class PolledProgressReport(
    val bookId: String,
    val currentTime: Double,
    val duration: Double,
    /**
     * The immediate-save request count when this sample was taken. Every later
     * sample carries a count at least as high, so the conflated channel can
     * drop a sample without losing the request it carried.
     */
    val saveRequest: Long = 0L,
)

/**
 * Whether a polled sample asks for an immediate local save: it is the first
 * sample the reporting worker has delivered this play (null), or an
 * immediate save was requested since the last sample it delivered.
 */
internal fun polledReportForcesSave(saveRequest: Long, lastDeliveredSaveRequest: Long?): Boolean =
    lastDeliveredSaveRequest == null || saveRequest != lastDeliveredSaveRequest

private class StaleProgressWriteException : Exception()

internal fun newPolledProgressReportChannel(): Channel<PolledProgressReport> =
    Channel(Channel.CONFLATED)

internal class PlaybackProgressOwner {
    private val ownerLock = Any()
    private val mutexes = mutableMapOf<String, Mutex>()
    private val snapshotGenerations = mutableMapOf<String, Long>()
    // Bumped by a paused seek. A snapshot taken before it holds an older
    // position, but its listening time is still good.
    private val positionGenerations = mutableMapOf<String, Long>()

    data class SnapshotToken(
        val bookId: String,
        val generation: Long,
        val positionGeneration: Long = 0L,
    )

    private fun mutexFor(bookId: String): Mutex = synchronized(ownerLock) {
        mutexes.getOrPut(bookId, ::Mutex)
    }

    fun snapshotToken(bookId: String): SnapshotToken = synchronized(ownerLock) {
        val generation = (snapshotGenerations[bookId] ?: 0L) + 1L
        snapshotGenerations[bookId] = generation
        SnapshotToken(bookId, generation, positionGenerations[bookId] ?: 0L)
    }

    fun invalidateSnapshotPositions(bookId: String) {
        synchronized(ownerLock) {
            positionGenerations[bookId] = (positionGenerations[bookId] ?: 0L) + 1L
        }
    }

    private fun isCurrent(token: SnapshotToken): Boolean =
        token.generation == snapshotGenerations[token.bookId]

    private fun positionIsCurrent(token: SnapshotToken): Boolean =
        token.positionGeneration == (positionGenerations[token.bookId] ?: 0L)

    fun invalidateSnapshots(bookId: String) {
        synchronized(ownerLock) {
            snapshotGenerations[bookId] = (snapshotGenerations[bookId] ?: 0L) + 1L
        }
    }

    suspend fun report(bookId: String, block: suspend () -> Unit) {
        mutexFor(bookId).withLock { block() }
    }

    suspend fun <T> sync(bookId: String, block: suspend () -> T): T =
        mutexFor(bookId).withLock { block() }

    /**
     * Runs [block] if nothing has retired [token]. If only a paused seek has
     * (its position is older than the seek's), [onPositionSuperseded] runs
     * instead, so the snapshot's listening time is still saved without its
     * old position.
     */
    suspend fun syncSnapshot(
        token: SnapshotToken,
        onPositionSuperseded: (suspend () -> Unit)? = null,
        block: suspend () -> Unit,
    ) {
        mutexFor(token.bookId).withLock {
            val (current, positionCurrent) = synchronized(ownerLock) {
                isCurrent(token) to positionIsCurrent(token)
            }
            if (!current) return@withLock
            if (positionCurrent) block() else onPositionSuperseded?.invoke()
        }
    }

    suspend fun finalFlushSnapshot(
        token: SnapshotToken,
        syncTerminal: suspend () -> Unit,
        flushProgress: suspend () -> Unit,
    ) {
        mutexFor(token.bookId).withLock {
            if (synchronized(ownerLock) { isCurrent(token) && positionIsCurrent(token) }) {
                flushProgress()
                syncTerminal()
            }
        }
    }
}

/**
 * Save a seek made while paused. A pause save still waiting for the book's
 * lock captured the position from before this seek, so its position write is
 * retired first, on the caller's thread, before this save is queued.
 * Otherwise a delayed pause save could land after this one and put the old
 * position back. Its listening time still gets saved.
 */
/**
 * A pause's save, and whether it landed (#118). It saves at the pause's spot,
 * or at a paused seek's spot that overtook it ([seekPosition], null for
 * none). [save] gets that seek's spot, or null for the pause's own. When
 * nothing is saved (a stop or a resume retired it, or the seek's spot is
 * gone), the pause's listening is still recorded through
 * [recordUnsavedListening], since nothing else carries it.
 */
internal suspend fun PlaybackProgressOwner.savePauseSnapshot(
    token: PlaybackProgressOwner.SnapshotToken,
    seekPosition: () -> Duration?,
    save: suspend (Duration?) -> Boolean,
    recordUnsavedListening: suspend () -> Unit,
): Boolean {
    var saved = false
    var landed = false
    syncSnapshot(
        token,
        onPositionSuperseded = {
            seekPosition()?.let {
                saved = true
                landed = save(it)
            }
        },
    ) {
        saved = true
        landed = save(null)
    }
    if (!saved) recordUnsavedListening()
    return landed
}

internal fun PlaybackProgressOwner.launchPausedSeekSave(
    scope: CoroutineScope,
    bookId: String,
    onLanded: () -> Unit = {},
    save: suspend () -> Unit,
): Job {
    invalidateSnapshotPositions(bookId)
    return scope.launch {
        try {
            report(bookId) { save() }
            onLanded()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {}
    }
}

internal suspend fun PlaybackProgressOwner.resolveAndSavePlaybackPosition(
    bookId: String,
    server: Duration?,
    candidate: Duration,
    readDurable: suspend () -> Duration?,
    save: suspend (Duration) -> Unit,
): Duration = sync(bookId) {
    val resolved = loadStartPosition(server = server, saved = readDurable(), handed = candidate)
    save(resolved)
    resolved
}

/**
 * Where a load starts a book (#118). The most recent listening wins, never
 * the furthest spot. The server's spot, read after the phone's unsynced
 * listening reached it, is the truth: the server kept whichever was newer.
 * With no server answer, the phone's saved spot is the latest it knows, so
 * it beats the spot the load was handed.
 */
internal fun loadStartPosition(server: Duration?, saved: Duration?, handed: Duration): Duration =
    server ?: saved ?: handed

/**
 * An open server session's spot as the server's answer, for a load whose
 * own check got none (#118 review). The server opened the session at its
 * spot, which is the truth when the phone held no listening the server
 * lacked at that moment. If it did, the session's spot predates that
 * listening, even once a later check delivered it, so the phone's saved
 * spot (the newest known) stays unless a server read says otherwise:
 * taking the session's would let its next sync, which the server applies
 * undated, wipe the delivered listening. A session at 0:00 says nothing
 * (the server opens a finished book there).
 */
internal fun sessionLoadPosition(sessionTime: Duration?, unsentWhenSessionOpened: Boolean): Duration? =
    sessionTime?.takeIf { it > Duration.ZERO && !unsentWhenSessionOpened }

/**
 * Run a load's session [open] and answer whether the phone held listening
 * the server lacked when it opened. It is read before /play goes out: a
 * flush running alongside can deliver that listening while the session
 * opens, and the server opened the session at its spot from before it, so
 * a read afterwards alone would trust a stale spot (#118 review).
 */
internal suspend fun unsentAcrossSessionOpen(
    hasUnsent: suspend () -> Boolean,
    open: suspend () -> Unit,
): Boolean {
    val before = hasUnsent()
    open()
    return before || hasUnsent()
}

/**
 * Whether a load's server check lets the first Play skip its own. Only a
 * load the user started (a book picked in the app or Android Auto) does.
 * The startup restore's check is the device switch moment: pause the
 * tablet, open the phone, and the tablet's last save can land just after
 * the restore read the server, so Play asks again.
 */
internal fun loadGrantsPlayCheckSkip(userStartedLoad: Boolean, serverAnswered: Boolean): Boolean =
    userStartedLoad && serverAnswered

/**
 * A server answer as a load position: a finished book at its end (where it
 * parks), no progress at all at 0:00, and no answer as null.
 */
internal fun serverLoadPosition(read: ServerProgressRead?, bookDuration: Duration): Duration? = when (read) {
    is ServerProgressRead.Found ->
        if (read.progress.isFinished && bookDuration > Duration.ZERO) {
            bookDuration
        } else {
            serverProgressPositionSeconds(read.progress, bookDuration.toDouble(kotlin.time.DurationUnit.SECONDS)).seconds
        }
    ServerProgressRead.Missing -> Duration.ZERO
    ServerProgressRead.Unavailable, null -> null
}

/**
 * The spot a load was handed when nothing better is known: an open server
 * session's (the server's spot when it opened), else the book's own. A
 * session at 0:00 says nothing, since the server opens a finished book there.
 */
internal fun handedLoadPosition(bookTime: Duration, sessionTime: Duration?): Duration =
    sessionTime?.takeIf { it > Duration.ZERO } ?: bookTime

/** Positions this close are the same spot. */
internal val SAME_SPOT_TOLERANCE = 1.seconds

/**
 * Whether the loaded book moves to a server spot (#118). Only a book sitting
 * still, paused or stopped with its media, takes it. A playing book owns its
 * progress, and a load in progress decides its own start. A spot the player
 * already shows changes nothing. When the phone's saved spot is known, the
 * player must still be there, so a seek made since the server was asked is
 * never undone.
 */
internal fun loadedBookTakesServerSpot(
    spotBookId: String,
    currentBookId: String?,
    bookLoading: Boolean,
    playbackState: PlaybackState,
    hasMedia: Boolean,
    shownPosition: Duration,
    savedPosition: Duration?,
    target: Duration,
): Boolean =
    spotBookId == currentBookId &&
        !bookLoading &&
        hasMedia &&
        playbackState in setOf(PlaybackState.PAUSED, PlaybackState.STOPPED) &&
        (target - shownPosition).absoluteValue > SAME_SPOT_TOLERANCE &&
        (savedPosition == null || (shownPosition - savedPosition).absoluteValue <= SAME_SPOT_TOLERANCE * 2)

/** Longest a load waits to deliver the book's listening and read its server spot. */
internal val LOAD_SETTLE_TIMEOUT = 5.seconds

/** Longest Play waits to do the same for a book paused a while. */
internal val RESUME_SETTLE_TIMEOUT = 3.seconds

/** A book paused at least this long checks the server's spot before it resumes. */
internal const val RESUME_SETTLE_AFTER_PAUSE_MS = 60_000L

/**
 * Whether Play asks the server first. A remote book on a reachable server
 * does, unless it was paused only a moment ago in this run of the app, or
 * its spot was checked with the server a moment ago ([serverCheckedAtMs],
 * a user-started load's or an earlier Play's check). A book restored at
 * startup has no pause time and its check grants no skip, so it asks.
 */
internal fun resumeAsksServerFirst(
    isRemoteBook: Boolean,
    serverMode: Boolean,
    serverReachable: Boolean,
    pausedAtMs: Long?,
    nowMs: Long,
    serverCheckedAtMs: Long? = null,
): Boolean =
    isRemoteBook && serverMode && serverReachable &&
        (pausedAtMs == null || nowMs - pausedAtMs >= RESUME_SETTLE_AFTER_PAUSE_MS) &&
        (serverCheckedAtMs == null || nowMs - serverCheckedAtMs >= RESUME_SETTLE_AFTER_PAUSE_MS)

/**
 * Where a load puts a book. [playerStart] is where the player is prepared,
 * [shownPosition] is what the screen, chapter list, notification and Android
 * Auto show, and [playWhenReady] is whether it starts playing.
 */
internal data class LoadPlacement(
    val playerStart: Duration,
    val shownPosition: Duration,
    val parkedAtEnd: Boolean,
    val playWhenReady: Boolean,
)

/**
 * A book at its end (finished, or stopped in its last second) reopens parked
 * at the end, paused (Jeff's call, 2026-11-02). Only the screen shows the end.
 * The player waits at 0:00, because a player prepared at the end of its media
 * ends at once and that end writes the book as finished again (the reason the
 * old load reset finished books to 0:00). Waiting at 0:00 also means Play,
 * from anywhere (app, notification, headset, Android Auto), starts the book
 * over. [shownEnd] is the player's length, which can run a little short of
 * the server's. Any other book starts where it was.
 */
internal fun loadPlacement(
    resolved: Duration,
    bookDuration: Duration,
    autoPlay: Boolean,
    shownEnd: Duration = bookDuration,
): LoadPlacement =
    if (positionAtBookEnd(resolved, bookDuration)) {
        LoadPlacement(playerStart = Duration.ZERO, shownPosition = shownEnd, parkedAtEnd = true, playWhenReady = false)
    } else {
        LoadPlacement(playerStart = resolved, shownPosition = resolved, parkedAtEnd = false, playWhenReady = autoPlay)
    }

/**
 * Whether the load saves the book's place as finished. A parked book is still
 * finished, so opening it never marks it unfinished. A restart or a seek back
 * does that, through the usual position saves. The load judges the end before
 * its tracks are known, against the server's length, so a book whose tracks
 * run short and finished at their end would read unfinished. Saving the same
 * position as the saved row keeps that row's finished flag.
 */
internal fun loadSavesFinished(
    resolved: Duration,
    bookDuration: Duration,
    savedPosition: Duration? = null,
    savedFinished: Boolean = false,
): Boolean =
    positionAtBookEnd(resolved, bookDuration) || (savedFinished && savedPosition == resolved)

/**
 * The length a load judges the end of a book against: the shorter of the
 * server's length and the player's track total. A track total a little short
 * must still count its own end as the end, or the player would be prepared
 * at its end and finish the book again. A length of zero is unknown.
 */
internal fun bookEndLength(serverLength: Duration, trackTotal: Duration): Duration = when {
    serverLength <= Duration.ZERO -> trackTotal
    trackTotal <= Duration.ZERO -> serverLength
    else -> minOf(serverLength, trackTotal)
}

/**
 * Whether a load that came from a Play tap (the mini player's reload, the
 * widgets) plays once it lands. A finished book loads parked at its end, and
 * Play on a parked book starts it over. Any other book already played on
 * load. A book that lost the player meanwhile is left alone, and so is one
 * this load found finished on another device ([playFoundFinish]).
 */
internal fun playAfterLoad(
    loaded: Boolean,
    parked: Boolean,
    foundFinished: Boolean,
    currentBookId: String?,
    loadedBookId: String,
): Boolean =
    loaded && parked && !foundFinished && currentBookId == loadedBookId

/**
 * Whether this Play is what found the book finished on another device. It
 * then leaves the book parked at its end, shown as finished, and the next
 * Play starts it over. Starting over at once would write 0:00 over the
 * server's finished mark before the listener ever saw it. A book that
 * already showed as finished when Play was pressed starts over right away.
 */
internal fun playFoundFinish(parkedNow: Boolean, finishedBefore: Boolean): Boolean = parkedNow && !finishedBefore

/** Whether a Play that [waited] for the startup restore was pressed before that restore found the finish. */
internal fun restoreFoundFinish(waited: Boolean, parkedNow: Boolean, loadFoundFinish: Boolean): Boolean =
    waited && parkedNow && loadFoundFinish

/**
 * Whether a book counted as finished before a load asked the server. A book
 * the player shows goes by what it shows ([shownFinished], null for any other
 * book): a sync can mark a stopped book finished while its old spot stays on
 * screen. Any other book goes by its saved place, or without one by the
 * library's own flag.
 */
internal fun finishedBeforeLoad(
    shownFinished: Boolean?,
    saved: Pair<Duration, Boolean>?,
    book: AudioBook,
): Boolean = when {
    shownFinished != null -> shownFinished
    saved != null -> saved.second || positionAtBookEnd(saved.first, book.duration)
    else -> book.isFinished || positionAtBookEnd(book.currentTime, book.duration)
}

/**
 * The book position of [positionMs] into track [index], given the cumulative
 * track ends in seconds. With no track list (one file) it is the book's.
 */
internal fun bookPositionOfTrack(trackEndsSeconds: List<Double>, index: Int, positionMs: Long): Duration {
    val before = if (index > 0) trackEndsSeconds.getOrNull(index - 1) ?: 0.0 else 0.0
    return before.seconds + positionMs.coerceAtLeast(0L).milliseconds
}

internal enum class ParkedSeek { STAY_PARKED, RESUME_FROM_TARGET }

/**
 * A seek on a book parked at its end. One that lands at the end (skip
 * forward, next chapter, the scrubber dragged to the end) leaves it parked, so
 * the player never seeks into its end and finishes the book again. Anything
 * earlier resumes the book from there.
 */
internal fun parkedSeek(target: Duration, bookDuration: Duration): ParkedSeek =
    if (positionAtBookEnd(target, bookDuration)) ParkedSeek.STAY_PARKED else ParkedSeek.RESUME_FROM_TARGET

internal class PendingTerminalOwner {
    private val lock = Any()
    private val jobs = mutableMapOf<String, MutableSet<Job>>()

    fun launch(
        scope: CoroutineScope,
        bookId: String,
        block: suspend () -> Unit,
    ): Job {
        lateinit var job: Job
        job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            try {
                block()
            } finally {
                synchronized(lock) {
                    jobs[bookId]?.let { pending ->
                        pending.remove(job)
                        if (pending.isEmpty()) jobs.remove(bookId)
                    }
                }
            }
        }
        synchronized(lock) { jobs.getOrPut(bookId, ::mutableSetOf).add(job) }
        job.start()
        return job
    }

    suspend fun await(bookId: String) {
        while (true) {
            val pending = synchronized(lock) { jobs[bookId]?.toList().orEmpty() }
            if (pending.isEmpty()) return
            pending.joinAll()
        }
    }

    suspend fun runAfterPending(
        bookId: String,
        isCurrent: () -> Boolean,
        block: suspend () -> Unit,
    ): Boolean {
        await(bookId)
        if (!isCurrent()) return false
        block()
        return true
    }
}

internal data class TerminalPlaybackSnapshot(
    val bookId: String,
    val position: Duration,
    val duration: Duration,
    val isFinished: Boolean,
    val serverSessionId: String?,
    val timeListened: Double,
    val serverListening: ServerSessionListening? = null,
    /** When the listening ended, on the phone's clock. 0 when unknown. */
    val listenedUntilMs: Long = 0L,
)

internal fun terminalPlaybackSnapshot(
    bookId: String,
    position: Duration,
    duration: Duration,
    isFinished: Boolean,
    serverSessionId: String?,
    timeListened: Double,
    serverListening: ServerSessionListening? = null,
    listenedUntilMs: Long = 0L,
): TerminalPlaybackSnapshot = TerminalPlaybackSnapshot(
    bookId = bookId,
    position = position,
    duration = duration,
    isFinished = isFinished,
    serverSessionId = serverSessionId,
    timeListened = timeListened,
    serverListening = serverListening,
    listenedUntilMs = listenedUntilMs,
)

internal data class PlaybackProgressSnapshot(
    val bookId: String,
    val isLocal: Boolean,
    val position: Duration,
    val duration: Duration,
    val serverSessionId: String?,
    val serverTimeListened: Double,
    val localSessionId: Long?,
    val localTimeListened: Double,
    val serverListening: ServerSessionListening? = null,
    /** Listening on a server book with no server session open (#118). */
    val offlineTimeListened: Double = 0.0,
    /** When the snapshot was taken, on the phone's clock. */
    val capturedAtMs: Long = 0L,
)

internal fun playbackProgressSnapshot(
    bookId: String,
    isLocal: Boolean,
    position: Duration,
    duration: Duration,
    serverSessionId: String?,
    serverTimeListened: Double,
    localSessionId: Long?,
    localTimeListened: Double,
    serverListening: ServerSessionListening? = null,
    offlineTimeListened: Double = 0.0,
    capturedAtMs: Long = 0L,
): PlaybackProgressSnapshot = PlaybackProgressSnapshot(
    bookId = bookId,
    isLocal = isLocal,
    position = position,
    duration = duration,
    serverSessionId = serverSessionId,
    serverTimeListened = serverTimeListened,
    localSessionId = localSessionId,
    localTimeListened = localTimeListened,
    serverListening = serverListening,
    offlineTimeListened = offlineTimeListened,
    capturedAtMs = capturedAtMs,
)

internal fun foldListeningTime(
    accumulatedSeconds: Double,
    lastTimestampMs: Long,
    nowTimestampMs: Long,
    maxElapsedSeconds: Double? = null,
): Double {
    if (lastTimestampMs == 0L) return accumulatedSeconds
    val rawElapsed = (nowTimestampMs - lastTimestampMs).coerceAtLeast(0L) / 1000.0
    val elapsed = maxElapsedSeconds?.let(rawElapsed::coerceAtMost) ?: rawElapsed
    return accumulatedSeconds + elapsed
}

internal fun sessionResultIsCurrent(
    requestedGeneration: Long,
    currentGeneration: Long,
    requestedBookId: String,
    currentBookId: String?,
): Boolean = requestedGeneration == currentGeneration && requestedBookId == currentBookId

internal fun loadSessionResultIsCurrent(
    loadRequestIsCurrent: Boolean,
    requestedGeneration: Long,
    currentGeneration: Long,
    requestedBookId: String,
    currentBookId: String?,
): Boolean =
    loadRequestIsCurrent &&
        sessionResultIsCurrent(requestedGeneration, currentGeneration, requestedBookId, currentBookId)

internal fun heartbeatSessionIsCurrent(
    requestedGeneration: Long,
    currentGeneration: Long,
    requestedBookId: String,
    currentBookId: String?,
    requestedSessionId: String?,
    currentSessionId: String?,
): Boolean =
    sessionResultIsCurrent(requestedGeneration, currentGeneration, requestedBookId, currentBookId) &&
        requestedSessionId != null &&
        requestedSessionId == currentSessionId

internal fun playbackSyncLifetimeIsCurrent(
    requestedGeneration: Long,
    currentGeneration: Long,
    requestedBookId: String,
    currentBookId: String?,
    requestedServerSessionId: String?,
    currentServerSessionId: String?,
    requestedLocalSessionId: Long?,
    currentLocalSessionId: Long?,
): Boolean =
    sessionResultIsCurrent(requestedGeneration, currentGeneration, requestedBookId, currentBookId) &&
        requestedServerSessionId == currentServerSessionId &&
        requestedLocalSessionId == currentLocalSessionId

private data class PlaybackSyncLifetime(
    val bookId: String,
    val generation: Long,
    val serverSessionId: String?,
    val localSessionId: Long?,
    val pendingProgressToken: PendingProgressQueueOwner.Token,
)

internal data class StaleSessionProbe(
    val requestedGeneration: Long,
    val bookId: String,
    val sessionId: String,
    val position: Duration,
    val duration: Duration,
)

private data class DetachedLocalSession(
    val sessionId: Long?,
    val timeListened: Double,
    val updatedAt: Long,
)

internal fun staleSessionProbe(
    requestedGeneration: Long,
    bookId: String,
    sessionId: String,
    position: Duration,
    duration: Duration,
): StaleSessionProbe = StaleSessionProbe(
    requestedGeneration = requestedGeneration,
    bookId = bookId,
    sessionId = sessionId,
    position = position,
    duration = duration,
)

internal class PlaybackIntentOwner(
    private val currentState: () -> PlaybackState,
    private val playbackWorkActive: () -> Boolean,
    private val publishState: (PlaybackState) -> Unit,
    private val startPlaybackWork: () -> Unit,
    private val stopPlaybackWork: () -> Unit,
    private val markPaused: () -> Unit,
    private val syncPause: () -> Unit,
    private val pausePlaybackLifetime: (playbackWorkWasActive: Boolean) -> Unit = {},
) {
    fun update(playerReady: Boolean, playWhenReady: Boolean) {
        val transition = playbackIntentTransition(
            playerReady = playerReady,
            playWhenReady = playWhenReady,
            playbackWorkActive = playbackWorkActive(),
        )
        val stateChanged = currentState() != transition.state
        if (stateChanged) {
            publishState(transition.state)
        }
        if (stateChanged && transition.state == PlaybackState.PAUSED) {
            pausePlaybackLifetime(transition.stopPlaybackWork)
        }
        if (transition.startPlaybackWork) {
            startPlaybackWork()
        }
        if (transition.stopPlaybackWork) {
            stopPlaybackWork()
            if (transition.syncPause) {
                markPaused()
                syncPause()
            }
        }
    }
}

internal enum class ListeningSessionKind { NONE, LOCAL, SERVER }

internal fun listeningSessionToOpen(
    playbackStarting: Boolean,
    isScannedLocalBook: Boolean,
    hasServerSession: Boolean,
    hasLocalSession: Boolean,
): ListeningSessionKind = when {
    !playbackStarting -> ListeningSessionKind.NONE
    isScannedLocalBook && !hasLocalSession -> ListeningSessionKind.LOCAL
    !isScannedLocalBook && !hasServerSession -> ListeningSessionKind.SERVER
    else -> ListeningSessionKind.NONE
}

internal enum class LoadSessionOpen { AWAIT, BOUNDED, DEFER }

/** How long saving a server session's undelivered listening to disk may wait on its lock. */
internal val SERVER_LISTENING_BANK_TIMEOUT = 5.seconds

/** How long a downloaded book's load waits on its server listening session. */
internal val DOWNLOADED_SESSION_OPEN_TIMEOUT = 5.seconds

/**
 * How a load opens its server listening session.
 *
 * A streaming book waits for it, because its tracks and position feed the
 * load. A downloaded book plays from disk, so it skips the open while the
 * server is not reachable and waits at most [DOWNLOADED_SESSION_OPEN_TIMEOUT]
 * while it is. Either way ensureListeningSessionStarted opens the session in
 * the background once playback starts. SYNCING counts as reachable, as it
 * does everywhere else.
 */
internal fun loadSessionOpen(
    usesLocalTracks: Boolean,
    connectionStatus: ConnectivityMonitor.ConnectionStatus,
): LoadSessionOpen = when {
    !usesLocalTracks -> LoadSessionOpen.AWAIT
    serverAnswersSpotChecks(connectionStatus) -> LoadSessionOpen.BOUNDED
    else -> LoadSessionOpen.DEFER
}

/**
 * Whether the server is reachable enough to ask for a book's spot. SYNCING
 * is the server answering a sync, so it counts. The load, Play and the error
 * retry all use this, so Play during the startup sync asks the server the
 * way the load did (#118).
 */
internal fun serverAnswersSpotChecks(connectionStatus: ConnectivityMonitor.ConnectionStatus): Boolean =
    connectionStatus == ConnectivityMonitor.ConnectionStatus.CONNECTED ||
        connectionStatus == ConnectivityMonitor.ConnectionStatus.SYNCING

/**
 * The player moving to a server's spot (#118). Every seek made while it
 * runs, the chapter update's own no-op seek included, is the server's spot
 * and not this phone's listening, so it is never saved or queued.
 */
internal class ServerSpotMove {
    var active: Boolean = false
        private set

    fun <T> run(block: () -> T): T {
        active = true
        try {
            return block()
        } finally {
            active = false
        }
    }
}

internal enum class PlaybackItemPersistence { KEEP, SAVE, CLEAR }

internal fun playbackItemPersistenceAction(
    naturalCompletion: Boolean,
    playbackStarting: Boolean,
): PlaybackItemPersistence = when {
    naturalCompletion -> PlaybackItemPersistence.CLEAR
    playbackStarting -> PlaybackItemPersistence.SAVE
    else -> PlaybackItemPersistence.KEEP
}

internal suspend fun runNowPlayingDisconnectReset(
    currentBookId: String?,
    cancelActiveLoad: () -> Unit,
    stopPlayback: () -> Unit,
    clearCurrentBook: () -> Unit,
    awaitTerminalProgress: suspend (String) -> Unit,
) {
    cancelActiveLoad()
    stopPlayback()
    clearCurrentBook()
    currentBookId?.let { awaitTerminalProgress(it) }
}

/**
 * Whether a fresh load claim should be refused because a confirmed disconnect
 * is still tearing down the session. [cancelActiveLoad] above only voids
 * the loads that existed when the reset started, so a load kicked off while a
 * disconnect is blocked awaiting terminal progress (leaving Settings triggers
 * a home-screen load, or Android Auto browses) would otherwise get a brand
 * new request id, claim it cleanly, and outlive the logout it raced. A local
 * book never touches the session being torn down, so it may still proceed.
 */
internal fun disconnectBarrierBlocksLoad(barrierUp: Boolean, bookIsLocal: Boolean): Boolean =
    barrierUp && !bookIsLocal

/**
 * Counts in-flight confirmed disconnects, rather than a single up/down
 * flag. SettingsViewModel builds a fresh instance (and mutex) every time
 * Settings opens, but PlaybackManager is the singleton every instance
 * shares, so two disconnects CAN overlap: confirm, leave Settings while the
 * terminal-progress flush is still pending, come back to a fresh Settings
 * screen, confirm again. A boolean would let whichever operation finishes
 * first lower the barrier while the other is still tearing down, letting a
 * remote load slip through during the still-live logout window. The count
 * only reaches zero once every raise has been matched by its own lower, so
 * overlapping disconnects keep the barrier up until the last one finishes.
 */
internal class DisconnectBarrier {
    private val count = AtomicInteger(0)

    fun raise() {
        count.incrementAndGet()
    }

    fun lower() {
        // Floored at zero: a stray unpaired lower must not wedge the count
        // negative and refuse every later disconnect forever.
        count.updateAndGet { if (it > 0) it - 1 else 0 }
    }

    val isUp: Boolean get() = count.get() > 0
}

internal fun autoBookLoadAllowed(
    book: AudioBook,
    settings: AppSettings,
    isAuthenticated: Boolean,
): Boolean = !book.isArchived &&
    canBrowseAuto(settings, isAuthenticated) &&
    book.isInActiveLibrary(settings)

/**
 * Whether a just-landed async artwork fetch should still be applied. False
 * once the user has switched to a different book (or nothing is loaded) —
 * applying it anyway is exactly how Android Auto ended up showing a
 * previous book's cover after a switch (issue #89).
 */
internal fun shouldRepublishArtwork(
    currentBookId: String?,
    fetchedForBookId: String,
    currentMediaItemCount: Int,
): Boolean = currentBookId == fetchedForBookId && currentMediaItemCount > 0

/**
 * Core playback engine wrapping Media3 ExoPlayer.
 * Ports AndroidAudioPlaybackService logic: multi-track, streaming with auth,
 * chapter tracking, session sync, speed/volume control.
 *
 * Key advantage over C# MediaPlayer: ExoPlayer handles multi-track playlists
 * natively via ConcatenatingMediaSource — greatly simplifying track management.
 */
@Singleton
@OptIn(UnstableApi::class)
class PlaybackManager @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val apiService: ApiService,
    private val settingsManager: SettingsManager,
    // Anything that ACTS on a setting reads the entitlement-clamped copy.
    // settingsManager stays for the values entitlement does not gate.
    private val effectiveSettings: EffectiveSettingsRepository,
    private val progressRepository: ProgressRepository,
    private val audioBookDao: AudioBookDao,
    private val audioBookRepository: AudioBookRepository,
    private val libraryRepository: LibraryRepository,
    private val sessionRepository: ListeningSessionRepository,
    private val syncManagerLazy: Lazy<SyncManager>,
    private val manifestBackfillLazy: Lazy<DownloadManifestBackfill>,
    private val downloadManagerLazy: Lazy<DownloadManager>,
    private val connectivityMonitor: ConnectivityMonitor,
    private val okHttpClient: OkHttpClient,
    private val localFolderAccess: LocalFolderAccess,
) {
    companion object {
        private const val TAG = "PlaybackManager"
        private const val ARTWORK_MAX_DOWNLOAD_BYTES = 3L * 1024 * 1024 // 3MB
        private const val ARTWORK_MAX_DIMENSION = 512
        private const val ARTWORK_MAX_EMBED_BYTES = 300 * 1024
        private const val ARTWORK_MIN_JPEG_QUALITY = 50
        // How long a cold-start load waits for settings before giving up on
        // restoring the saved speed for this load.
        private const val SPEED_RESTORE_WAIT_MS = 2_000L
    }

    private val syncManager: SyncManager get() = syncManagerLazy.get()
    private var exoPlayer: ExoPlayer? = null
    private var mediaSession: MediaSession? = null
    private var mediaController: MediaController? = null
    private var mediaControllerFuture: ListenableFuture<MediaController>? = null
    private var playbackService: PlaybackService? = null
    private var chapterPlayer: ChapterAwareForwardingPlayer? = null
    private var sessionInitialized = false
    private val playbackDataSourceFactory = createPlaybackDataSourceFactory(context, okHttpClient)
    @OptIn(UnstableApi::class)
    private val playbackMediaSourceFactory = DefaultMediaSourceFactory(playbackDataSourceFactory)

    /** Expose the current ExoPlayer instance. */
    fun getPlayer(): ExoPlayer? = exoPlayer

    /** Expose the current MediaSession for PlaybackService.onGetSession(). */
    fun getMediaSession(): MediaSession? = mediaSession

    /** Called by PlaybackService when it's created/destroyed. */
    fun setPlaybackService(service: PlaybackService?) {
        Log.d(TAG, "setPlaybackService: ${if (service != null) "attached" else "detached"}")
        playbackService = service
    }

    /**
     * Initialize the persistent ExoPlayer, ForwardingPlayer, and MediaLibrarySession.
     * Called from PlaybackService.onCreate() so Android Auto always has a session
     * to browse, even before any book is loaded.
     * Idempotent — safe to call multiple times.
     */
    @OptIn(UnstableApi::class)
    fun initSession() {
        // Check if we need to upgrade from plain MediaSession to MediaLibrarySession.
        // This happens when initSession() was first called from loadAudioBook() before
        // PlaybackService existed (creating a plain MediaSession), and now the service
        // is available in its onCreate(). Without this upgrade, onGetSession() casts to
        // MediaLibrarySession, gets null, and rejects the MediaController connection —
        // which triggers a full teardown that kills the player.
        val needsLibraryUpgrade = sessionInitialized
                && playbackService != null
                && mediaSession != null
                && mediaSession !is MediaLibrarySession

        if (sessionInitialized && !needsLibraryUpgrade) {
            Log.d(TAG, "initSession: already initialized, skipping")
            return
        }

        if (needsLibraryUpgrade) {
            Log.d(TAG, "initSession: upgrading plain MediaSession → MediaLibrarySession")
            mediaSession?.release()
            mediaSession = null
            // Player and chapterPlayer remain intact — only the session wrapper changes
        } else {
            Log.d(TAG, "initSession: creating persistent player + session (service=${playbackService != null})")

            val audioAttributes = AudioAttributes.Builder()
                .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH)
                .setUsage(C.USAGE_MEDIA)
                .build()

            val player = ExoPlayer.Builder(context)
                .setMediaSourceFactory(playbackMediaSourceFactory)
                .setSeekBackIncrementMs(10_000L)
                .setSeekForwardIncrementMs(30_000L)
                .setAudioAttributes(audioAttributes, /* handleAudioFocus= */ true)
                .setHandleAudioBecomingNoisy(true)
                .build()
            exoPlayer = player
            player.addListener(createPlayerListener())

            val wrapper = ChapterAwareForwardingPlayer(player)
            wrapper.seekHandler = { absoluteMs -> seekTo(absoluteMs.milliseconds) }
            wrapper.seekBackHandler = { skipBackward(seconds = 10) }
            wrapper.seekForwardHandler = { skipForward(seconds = 30) }
            wrapper.indexedSeekHandler = { index, positionMs ->
                seekTo(bookPositionOfTrack(trackDurations, index, positionMs))
            }
            wrapper.previousChapterHandler = { skipToPreviousChapter() }
            // With no media loaded a controller's Next does nothing, the same
            // as its Previous.
            wrapper.nextChapterHandler = { if (player.mediaItemCount > 0) skipToNextChapter() }
            // Play and pause from the headset, notification and Android Auto
            // take the same path as the app's buttons (#118).
            wrapper.playHandler = { play() }
            wrapper.pauseHandler = { pause() }
            // Every media-session controller goes through the wrapper, so the
            // entitlement clamp has to live there too, not only in setSpeed().
            wrapper.speedClamp = { requested ->
                // Clamped and remembered in one step, same as a pick from the
                // in-app control. A NaN request plays at 1.0 but is not saved.
                val allowed = speedMemory.onListenerRequest(requested, ::clampSpeed)
                // Publish it. A session controller never calls setSpeed(), so
                // without this _speed drifts from the actual player and any
                // later comparison against it is comparing to a lie.
                _speed.value = allowed
                allowed
            }
            chapterPlayer = wrapper
        }

        val wrapper = chapterPlayer!!
        val libraryCallback = playbackService?.createLibraryCallback()
        val isLibrarySession = libraryCallback != null
        mediaSession = if (isLibrarySession) {
            MediaLibrarySession.Builder(context, wrapper, libraryCallback!!)
                .setSessionActivity(createSessionPendingIntent())
                .setMediaButtonPreferences(audiobookMediaButtonPreferences())
                .setCustomLayout(audiobookMediaButtonPreferences())
                .build()
        } else {
            MediaSession.Builder(context, wrapper)
                .setSessionActivity(createSessionPendingIntent())
                .setMediaButtonPreferences(audiobookMediaButtonPreferences())
                .setCustomLayout(audiobookMediaButtonPreferences())
                .build()
        }

        // Register with the service so onGetSession() returns it
        mediaSession?.let { playbackService?.refreshSession(it) }

        sessionInitialized = true
        Log.d(TAG, "initSession: OK isLibrarySession=$isLibrarySession sessionId=${mediaSession?.id}")
    }

    /**
     * Load and play a book by its ID. Used by the phone UI.
     */
    suspend fun loadBookById(bookId: String): Boolean {
        return withNewLoadRequest { loadRequest ->
            val book = withContext(Dispatchers.IO) {
                audioBookRepository.getById(bookId)
                    ?: audioBookRepository.fetchFromServer(bookId)
            } ?: return@withNewLoadRequest false

            // Archived books have no source file; refuse to load one (mirrors
            // loadBookByIdForAuto) so this stays safe if wired to a UI entry point.
            if (book.isArchived) return@withNewLoadRequest false

            withContext(Dispatchers.Main) {
                loadAudioBookOwned(loadRequest, book)
            }
        }
    }

    /**
     * Load and play a book by its ID for Android Auto.
     * Skips startPlaybackService() since we are already inside the service's
     * onSetMediaItems callback — creating a new MediaController back to the
     * same service would deadlock.
     */
    suspend fun loadBookByIdForAuto(bookId: String): Boolean {
        apiService.awaitAuthReady()
        if (!canBrowseAuto(settingsManager.currentSettings, apiService.isAuthenticated)) {
            return false
        }
        return withNewLoadRequest { loadRequest ->
            val initialSettings = settingsManager.currentSettings
            val book = withContext(Dispatchers.IO) {
                audioBookRepository.getById(bookId)
                    ?: if (initialSettings.appMode == AppMode.AUDIOBOOKSHELF) {
                        audioBookRepository.fetchFromServer(bookId)
                    } else {
                        null
                    }
            } ?: return@withNewLoadRequest false

            // Re-check after the lookup because logout or source selection can
            // change while a stale controller request is being resolved.
            if (!autoBookLoadAllowed(
                    book = book,
                    settings = settingsManager.currentSettings,
                    isAuthenticated = apiService.isAuthenticated,
                )
            ) return@withNewLoadRequest false

            // Nothing pings while the app is in the background, so a car
            // session can start on a stale "unreachable". Probe once before
            // the load refuses a streamed book on it, the way restore does.
            if (
                shouldProbeServerBeforeRestore(
                    book = book,
                    connectionStatus = connectivityMonitor.connectionStatus.value,
                )
            ) {
                connectivityMonitor.checkServerReachable()
            }

            withContext(Dispatchers.Main) {
                // Media3 plays whatever this load answers with. A book it just
                // found finished on another device stays parked instead, and a
                // load that says no gets no play after it (see autoLoadResult).
                loadAudioBookOwned(loadRequest, book, skipServiceStart = true) && !loadFoundFinish
            }
        }
    }

    /**
     * Restore the last current item after ordinary process death, always paused.
     * Does nothing when a book is already loaded or on its way, for example from
     * Android Auto while startup was still waiting for settings storage.
     */
    suspend fun restoreCurrentItem(): Boolean = try {
        restoreCurrentItemOwned()
    } finally {
        startupRestore.complete(Unit)
    }

    /**
     * Returns once the first [restoreCurrentItem] has finished, or after
     * [timeout]. A widget tap that wakes a dead process waits here, so it acts
     * on the restored book instead of racing the restore's staged load, which
     * [play] ignores (widgets plan, Design delta 4). Answers whether the tap
     * had to wait, for [holdFinishFoundByRestore].
     */
    suspend fun awaitStartupRestore(timeout: Duration = 10.seconds): Boolean = waitedFor(startupRestore, timeout)

    /**
     * Whether a widget's Play stops here because the restore it waited on is
     * what found the book finished on another device. The tap came before
     * anything showed that, so it counts as the press that found it
     * ([playFoundFinish]). A tap that did not wait plays as usual.
     */
    fun holdFinishFoundByRestore(waitedForRestore: Boolean): Boolean {
        if (!restoreFoundFinish(waitedForRestore, parkedAtEnd, loadFoundFinish)) return false
        _currentBook.value?.let { announceFinishedElsewhere(it.id) }
        return true
    }

    private suspend fun restoreCurrentItemOwned(): Boolean {
        val playerHasBook = _currentBook.value != null || stagedLoad.book.value != null
        return withNewLoadRequest(playbackLoadOwner.newRestoreRequest(playerHasBook)) { loadRequest ->
            val persistedBookId = settingsManager.getCurrentPlaybackBookId()
                ?: return@withNewLoadRequest false
            val storedBook = withContext(Dispatchers.IO) {
                audioBookRepository.getById(persistedBookId)
            }
            val savedPosition = withContext(Dispatchers.IO) {
                progressRepository.getPlaybackProgress(persistedBookId)?.first
            }
            val plan = resolvePlaybackRestore(
                persistedBookId = persistedBookId,
                storedBook = storedBook,
                settings = settingsManager.currentSettings,
                savedPosition = savedPosition,
            )
            if (plan == null) {
                settingsManager.clearCurrentPlaybackBookId()
                return@withNewLoadRequest false
            }

            if (
                shouldProbeServerBeforeRestore(
                    book = plan.book,
                    connectionStatus = connectivityMonitor.connectionStatus.value,
                )
            ) {
                connectivityMonitor.checkServerReachable()
            }

            withContext(Dispatchers.Main) {
                loadAudioBookOwned(
                    loadRequest,
                    plan.book,
                    autoPlay = plan.playWhenReady,
                    reportErrors = false,
                    userStartedLoad = false,
                )
            }
        }
    }

    private suspend fun withNewLoadRequest(
        loadRequest: Long? = playbackLoadOwner.newRequest(),
        block: suspend (Long) -> Boolean,
    ): Boolean {
        if (loadRequest == null) return false
        return try {
            block(loadRequest)
        } finally {
            playbackLoadOwner.abandon(loadRequest)
        }
    }

    // ─── Coroutine Scope ──────────────────────────────────────────────────
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var positionPollingJob: Job? = null
    private var progressReportingJob: Job? = null
    private var progressReportingChannel: Channel<PolledProgressReport>? = null
    // Bumped by anything that should save the position now instead of on the
    // 10 second cadence: a seek, a chapter change, the app leaving the
    // foreground. Read by the poll with each sample.
    private val immediateSaveRequests = AtomicLong(0L)
    private var sessionSyncJob: Job? = null
    private val playbackProgressOwner = PlaybackProgressOwner()
    private val pendingTerminalOwner = PendingTerminalOwner()
    private val playbackLoadOwner = PlaybackLoadOwner()
    // Completed when the first startup restore finishes. Completing it again is a no op.
    private val startupRestore = CompletableDeferred<Unit>()

    // A count of in-flight confirmed disconnects, not a single flag. Raised
    // by SettingsViewModel's disconnect flow before it starts tearing the
    // session down, lowered per-operation only after the logout it guards
    // completes (see disconnectSessionGuarded). PlaybackManager is the
    // singleton every ViewModel shares, so overlapping disconnects (confirm,
    // leave Settings mid-teardown, come back, confirm again) both raise this
    // same barrier, and it must stay up until the last one finishes lowering
    // its own. Otherwise a load started mid-disconnect could be told a
    // logout is no longer in flight and claim a remote book that should
    // still be refused.
    private val disconnectBarrier = DisconnectBarrier()

    fun raiseDisconnectBarrier() {
        disconnectBarrier.raise()
    }

    fun lowerDisconnectBarrier() {
        disconnectBarrier.lower()
    }

    // Auto-rewind: timestamp of last pause
    private var pausedAtTimestamp: Long? = null

    // A finished book reopened parked at its end (see loadPlacement). The
    // screen shows the end while the player waits at 0:00. Play starts the
    // book over, and a seek back resumes it from there.
    private var parkedAtEnd = false

    // The end a parked book was judged against (bookEndLength). Seeks on it
    // are judged against the same end.
    private var parkedEndLength = Duration.ZERO

    // Whether the last load to finish is what found its book finished on
    // another device (see playFoundFinish).
    private var loadFoundFinish = false

    /** Whether the player shows its book at the end, parked or just completed. */
    private fun showsBookFinished(): Boolean {
        val book = _currentBook.value ?: return false
        return positionAtBookEnd(_position.value, bookEndLength(book.duration, _duration.value))
    }

    /**
     * Say that the Play just pressed found the book finished. Posted, so a
     * history row that loads the book and then seeks back into it, in the
     * same turn, says nothing.
     */
    private fun announceFinishedElsewhere(bookId: String) {
        scope.launch {
            if (parkedAtEnd && _currentBook.value?.id == bookId) _events.tryEmit(PlaybackEvent.FinishedElsewhere)
        }
    }

    /**
     * Load [book] for a Play tap. A finished book loads parked at its end,
     * and Play on a parked book starts it over, so this plays it, unless the
     * load is what found it finished.
     */
    suspend fun loadAudioBookForPlay(book: AudioBook): Boolean {
        val loaded = loadAudioBook(book)
        if (playAfterLoad(loaded, parkedAtEnd, loadFoundFinish, _currentBook.value?.id, book.id)) play()
        return loaded
    }

    private fun setParkedAtEnd(parked: Boolean) {
        parkedAtEnd = parked
        chapterPlayer?.parkedAtEnd = parked
    }

    /**
     * Playback began on a parked book (Play from the app, the notification, a
     * headset or Android Auto), so it starts over from where the player
     * waited, 0:00. Runs before the resume rewind, which would otherwise
     * rewind from the shown end.
     */
    private fun startOverFromParkedEnd() {
        if (!parkedAtEnd) return
        setParkedAtEnd(false)
        pausedAtTimestamp = null
        val position = getCurrentPosition()
        _position.value = position
        chapterPlayer?.absolutePositionMs = position.inWholeMilliseconds
        updateCurrentChapter(position)
    }

    // ─── State ────────────────────────────────────────────────────────────

    private val _playbackState = MutableStateFlow(PlaybackState.STOPPED)
    val playbackState: StateFlow<PlaybackState> = _playbackState.asStateFlow()

    private val playbackIntentOwner by lazy(LazyThreadSafetyMode.NONE) {
        PlaybackIntentOwner(
            currentState = { _playbackState.value },
            playbackWorkActive = { playbackWorkActive(positionPollingJob, sessionSyncJob) },
            publishState = { _playbackState.value = it },
            startPlaybackWork = {
                // A resume that arrives through the intent owner (notification,
                // Android Auto) re-arms the terminal flush the same way play() does.
                exoPlayer?.let { if (it.mediaItemCount > 0) retainedBookFinalized = false }
                startOverFromParkedEnd()
                // Every start of playback, from any source, comes through here.
                playedSpot.playbackStarted()
                _currentBook.value?.id?.let(playbackProgressOwner::invalidateSnapshots)
                val requestedGeneration = nextPlaybackGeneration()
                applyResumeBookkeeping()
                ensureListeningSessionStarted(requestedGeneration)
                startPositionPolling()
                startSessionSync()
            },
            stopPlaybackWork = {
                stopPositionPolling()
                stopSessionSync()
            },
            pausePlaybackLifetime = { playbackWorkWasActive ->
                invalidatePlaybackGeneration()
                if (!playbackWorkWasActive) {
                    synchronized(sessionLock) {
                        lastSyncTimestamp = 0L
                    }
                }
            },
            markPaused = {
                pausedAtTimestamp = System.currentTimeMillis()
                pendingPauseSnapshot = capturePlaybackProgressSnapshot()
            },
            syncPause = {
                val snapshot = pendingPauseSnapshot.also { pendingPauseSnapshot = null }
                if (snapshot != null) {
                    val snapshotToken = playbackProgressOwner.snapshotToken(snapshot.bookId)
                    // Once this save lands, a later stop has nothing new to
                    // write (#118). A stop that cancels it saves instead.
                    val spotSave = playedSpot.saveStarting()
                    scope.launch(Dispatchers.IO) {
                        val landed = playbackProgressOwner.savePauseSnapshot(
                            token = snapshotToken,
                            // A paused seek landed first. Save the listening
                            // time against the seek's position, never this
                            // snapshot's older one.
                            seekPosition = { latestPausedSeek?.takeIf { it.first == snapshot.bookId }?.second },
                            save = { seekPosition ->
                                syncPlaybackProgress(if (seekPosition != null) snapshot.copy(position = seekPosition) else snapshot)
                            },
                            // A stop or a resume retired this save. The stop
                            // saves the spot, but only this snapshot holds the
                            // offline listening up to the pause.
                            recordUnsavedListening = { recordPauseOfflineListening(snapshot) },
                        )
                        if (landed) playedSpot.saveLanded(spotSave)
                    }
                }
            },
        )
    }

    private val _currentBook = MutableStateFlow<AudioBook?>(null)
    val currentBook: StateFlow<AudioBook?> = _currentBook.asStateFlow()

    // The book a load is filling the player with. It becomes current only
    // once the load has its tracks, in publishLoadedBook (#42).
    private val stagedLoad = StagedLoad()
    val loadingBook: StateFlow<AudioBook?> = stagedLoad.book

    /** Whether the player holds [bookId], current or loading. */
    fun holdsBook(bookId: String): Boolean = playerHoldsBook(_currentBook.value, stagedLoad.book.value, bookId)

    /** Whether the player holds a server book, current or loading. */
    fun holdsRemoteBook(): Boolean = playerHoldsRemoteBook(_currentBook.value, stagedLoad.book.value)

    /**
     * Stops any load under way from writing anything more. stop() alone does
     * not, so a delete calls this first.
     */
    fun cancelLoad() = cancelPlaybackLoad(playbackLoadOwner, stagedLoad)

    // A terminated book stays in _currentBook so the UI keeps showing it. This
    // records that its terminal flush already ran, so the next load does not
    // repeat it under a mode the book does not belong to.
    // Starts finalized: there is no retained book at process start. A load
    // finalizes the previous book before it fetches anything, and an abandoned
    // or failed load leaves that previous, already finalized book current.
    private var retainedBookFinalized = true

    // Whether the book's spot is new (it played, or the user seeked). A stop
    // or an error with nothing new saves nothing (#118).
    private val playedSpot = PlayedSpot()

    // Above 0 while the app itself moves the player, so the seek is not
    // taken as the user's. Seeks reach the listener in the same call.
    private var appPositioningDepth = 0

    private inline fun <T> appPositioning(block: () -> T): T {
        appPositioningDepth++
        try {
            return block()
        } finally {
            appPositioningDepth--
        }
    }

    private val _position = MutableStateFlow(Duration.ZERO)
    val position: StateFlow<Duration> = _position.asStateFlow()

    private val _duration = MutableStateFlow(Duration.ZERO)
    val duration: StateFlow<Duration> = _duration.asStateFlow()

    private val _currentChapter = MutableStateFlow<Chapter?>(null)
    val currentChapter: StateFlow<Chapter?> = _currentChapter.asStateFlow()

    private val _chapters = MutableStateFlow<List<Chapter>>(emptyList())
    val chapters: StateFlow<List<Chapter>> = _chapters.asStateFlow()

    private val _currentChapterIndex = MutableStateFlow(-1)
    val currentChapterIndex: StateFlow<Int> = _currentChapterIndex.asStateFlow()

    private val _speed = MutableStateFlow(1.0f)
    val speed: StateFlow<Float> = _speed.asStateFlow()

    // The listener's speed, saved across launches. Fed by setSpeed() and the
    // MediaSession clamp, restored once per launch in loadAudioBookOwned.
    // Declared after [scope] on purpose: property initializers run in order.
    private val speedMemory = PlaybackSpeedMemory(
        scope = scope,
        write = { speed ->
            val stored = speed.toDouble()
            settingsManager.updateSettings { latest ->
                if (latest.playbackSpeed == stored) latest else latest.copy(playbackSpeed = stored)
            }
        },
        onWriteFailed = { e -> Log.w(TAG, "Could not save playback speed", e) },
    )

    private val _volume = MutableStateFlow(0.8f)
    val volume: StateFlow<Float> = _volume.asStateFlow()

    private val _bookCompleted = MutableSharedFlow<String>(replay = 0, extraBufferCapacity = 4)

    /**
     * A book was finished end to end.
     *
     * The success moment the In-App Review prompt hangs off. Emitted rather than
     * acted on here, because the Play review flow has to launch from an Activity
     * and this is a singleton that outlives every one of them.
     */
    val bookCompleted: SharedFlow<String> = _bookCompleted.asSharedFlow()

    private val _eqEnabled = MutableStateFlow(false)
    val eqEnabled: StateFlow<Boolean> = _eqEnabled.asStateFlow()

    private val _eqBandGains = MutableStateFlow(List(5) { 0 })
    val eqBandGains: StateFlow<List<Int>> = _eqBandGains.asStateFlow()

    private var equalizer: Equalizer? = null
    private var loudnessEnhancer: LoudnessEnhancer? = null

    private val _volumeBoost = MutableStateFlow(0) // millibels, 0–1000
    val volumeBoost: StateFlow<Int> = _volumeBoost.asStateFlow()

    private val _isLocalFile = MutableStateFlow(false)
    val isLocalFile: StateFlow<Boolean> = _isLocalFile.asStateFlow()

    // Events
    private val restoreQuiet = RestoreQuiet()
    private val _events = MutableSharedFlow<PlaybackEvent>(extraBufferCapacity = 16)
    val events: SharedFlow<PlaybackEvent> = _events.asSharedFlow()

    // ─── Internal State ───────────────────────────────────────────────────

    private var cachedChapters: List<Chapter> = emptyList()
    private val sessionLock = Any()
    private val listeningSessionStartMutex = Mutex()
    private var currentSession: PlaybackSessionInfo? = null
    @Volatile private var playbackGeneration: Long = 0L
    private var serverListening = ServerSessionListening()
    private var lastSyncTimestamp: Long = 0L

    // Local listening session (LOCAL mode) — mirrors the server-session bookkeeping
    // above so the Nightwatch Dossier can read local sessions through the same model.
    private var currentLocalSessionId: Long? = null
    private var localSessionAccumSec: Double = 0.0
    private var pendingPauseSnapshot: PlaybackProgressSnapshot? = null
    // The book and position of the last seek made while paused, read by a
    // pause save that the seek overtook.
    @Volatile private var latestPausedSeek: Pair<String, Duration>? = null
    // Cap to ignore long gaps (background, doze) between heartbeats. 60s ≫ the 12s normal interval.
    private val localSessionMaxTickSec: Double = 60.0

    private fun nextPlaybackGeneration(nextBookId: String? = _currentBook.value?.id): Long {
        listOfNotNull(_currentBook.value?.id, nextBookId)
            .distinct()
            .forEach(progressRepository::invalidatePendingProgressLifetime)
        return synchronized(sessionLock) { ++playbackGeneration }
    }

    private fun invalidatePlaybackGeneration() {
        _currentBook.value?.id?.let(progressRepository::invalidatePendingProgressLifetime)
        synchronized(sessionLock) { playbackGeneration++ }
    }

    private fun capturePlaybackProgressSnapshot(): PlaybackProgressSnapshot? {
        val book = _currentBook.value ?: return null
        val now = System.currentTimeMillis()
        data class PauseTiming(
            val serverSessionId: String?,
            val serverTimeListened: Double,
            val localSessionId: Long?,
            val localTimeListened: Double,
            val serverListening: ServerSessionListening,
            val offlineTimeListened: Double,
        )
        val timing = synchronized(sessionLock) {
            var offlineTimeListened = 0.0
            if (book.isLocal && currentLocalSessionId != null) {
                localSessionAccumSec = foldListeningTime(
                    accumulatedSeconds = localSessionAccumSec,
                    lastTimestampMs = lastSyncTimestamp,
                    nowTimestampMs = now,
                    maxElapsedSeconds = localSessionMaxTickSec,
                )
                lastSyncTimestamp = 0L
            } else if (!book.isLocal && currentSession != null) {
                serverListening.observedSeconds = foldListeningTime(
                    accumulatedSeconds = serverListening.observedSeconds,
                    lastTimestampMs = lastSyncTimestamp,
                    nowTimestampMs = now,
                )
                lastSyncTimestamp = 0L
            } else if (!book.isLocal) {
                // No server session: the listening since the last heartbeat
                // goes to the book's offline session (#118).
                offlineTimeListened = foldListeningTime(
                    accumulatedSeconds = 0.0,
                    lastTimestampMs = lastSyncTimestamp,
                    nowTimestampMs = now,
                    maxElapsedSeconds = localSessionMaxTickSec,
                )
                lastSyncTimestamp = 0L
            }
            PauseTiming(
                serverSessionId = currentSession?.id,
                serverTimeListened = serverListening.observedSeconds,
                localSessionId = currentLocalSessionId,
                localTimeListened = localSessionAccumSec,
                serverListening = serverListening,
                offlineTimeListened = offlineTimeListened,
            )
        }
        return playbackProgressSnapshot(
            bookId = book.id,
            isLocal = book.isLocal,
            position = _position.value,
            duration = _duration.value,
            serverSessionId = timing.serverSessionId,
            serverTimeListened = timing.serverTimeListened,
            localSessionId = timing.localSessionId,
            localTimeListened = timing.localTimeListened,
            serverListening = timing.serverListening,
            offlineTimeListened = timing.offlineTimeListened,
            capturedAtMs = now,
        )
    }

    private fun detachLocalSession(): DetachedLocalSession {
        val now = System.currentTimeMillis()
        return synchronized(sessionLock) {
            val sessionId = currentLocalSessionId
            val timeListened = if (sessionId == null) {
                localSessionAccumSec
            } else {
                foldListeningTime(
                    accumulatedSeconds = localSessionAccumSec,
                    lastTimestampMs = lastSyncTimestamp,
                    nowTimestampMs = now,
                    maxElapsedSeconds = localSessionMaxTickSec,
                )
            }
            currentLocalSessionId = null
            localSessionAccumSec = 0.0
            DetachedLocalSession(sessionId, timeListened, now)
        }
    }

    // Track durations for position calculation
    private var trackDurations: List<Double> = emptyList() // cumulative seconds

    // ─── Load ─────────────────────────────────────────────────────────────

    @OptIn(UnstableApi::class)
    suspend fun loadAudioBook(
        book: AudioBook,
        skipServiceStart: Boolean = false,
        autoPlay: Boolean = true,
    ): Boolean {
        // ExoPlayer must be created and accessed from the Main thread
        check(Looper.myLooper() == Looper.getMainLooper()) {
            "loadAudioBook must be called from the Main thread"
        }
        return withNewLoadRequest { loadRequest ->
            loadAudioBookOwned(loadRequest, book, skipServiceStart, autoPlay)
        }
    }

    @OptIn(UnstableApi::class)
    private suspend fun loadAudioBookOwned(
        loadRequest: Long,
        book: AudioBook,
        skipServiceStart: Boolean = false,
        autoPlay: Boolean = true,
        reportErrors: Boolean = true,
        userStartedLoad: Boolean = true,
    ): Boolean {
        check(Looper.myLooper() == Looper.getMainLooper()) {
            "loadAudioBookOwned must be called from the Main thread"
        }
        restoreQuiet.enterLoad(reportErrors)
        if (!book.isLocal && book.isDownloaded && !book.localPath.isNullOrEmpty()) {
            playbackLoadOwner.trackLoad(loadRequest, book.id)
        }
        if (!book.isInActiveLibrary(settingsManager.currentSettings)) {
            if (playbackLoadOwner.abandon(loadRequest)) {
                loadErrorEvent("That book is not in the active library.", reportErrors)?.let { _events.tryEmit(it) }
            }
            return false
        }
        if (book.isLocal) {
            val library = book.libraryId?.let { libraryRepository.getById(it) }
            val access = reconcileLocalBookAccess(
                book,
                localFolderAccess.accessibleLibraryIds(listOfNotNull(library)),
            )
            if (!access.isPlayable) {
                if (playbackLoadOwner.abandon(loadRequest)) {
                    loadErrorEvent("Folder access was lost. Reconnect it in Settings.", reportErrors)?.let { _events.tryEmit(it) }
                }
                return false
            }
        }
        val remoteAccess = remoteMediaAccessDecision(
            book = book,
            serverUrl = settingsManager.currentSettings.serverUrl,
            connectionStatus = connectivityMonitor.connectionStatus.value,
        )
        if (remoteAccess is RemoteMediaAccessDecision.Blocked) {
            if (playbackLoadOwner.abandon(loadRequest)) {
                loadErrorEvent(remoteAccess.message, reportErrors)?.let { _events.tryEmit(it) }
            }
            return false
        }
        // A confirmed disconnect can still be blocked awaiting terminal
        // progress when this load starts (leaving Settings mid-disconnect
        // triggers a home-screen load, or Android Auto browses). Refuse to
        // claim a fresh request id for a remote book until the barrier the
        // disconnect flow raised comes back down. A local book never touches
        // the session being torn down, so it is left alone.
        if (disconnectBarrierBlocksLoad(disconnectBarrier.isUp, book.isLocal)) {
            if (playbackLoadOwner.abandon(loadRequest)) {
                loadErrorEvent("Signing out. Try again once you're disconnected.", reportErrors)?.let { _events.tryEmit(it) }
            }
            return false
        }
        pendingTerminalOwner.await(book.id)
        // Read before the server is asked, and before the load moves anything.
        val finishedBefore = wasFinishedBeforeLoad(book)
        if (!playbackLoadOwner.claim(loadRequest)) return false
        // A Play still asking the server about the previous book stands down.
        pendingResume.cancel()
        var effectiveBook = book
        val loadSession = LoadServerSession()
        try {
            stagedLoad.stage(loadRequest, book)
            playbackProgressOwner.invalidateSnapshots(book.id)
            if (shouldFinalizeRetainedBook(_currentBook.value != null, retainedBookFinalized)) {
                finishPlayback(PlaybackTermination.STOP, keepServiceConnection = true)
            }
            // A load that was abandoned after opening its server session leaves
            // that session behind with nothing to finalize. Finalizing takes the
            // session it owns and nulls it first, so this only ever finds the
            // orphan. Closing it here is what every load did before the
            // finalization consolidation.
            val (orphanServerSession, orphanListening) = synchronized(sessionLock) {
                (currentSession to serverListening).also { currentSession = null }
            }
            if (orphanServerSession != null) {
                scope.launch(Dispatchers.IO) { closeSession(orphanServerSession.id, orphanListening) }
            }
            pendingTerminalOwner.await(book.id)
            if (!playbackLoadOwner.isCurrent(loadRequest)) return false
            val requestedGeneration = nextPlaybackGeneration(book.id)
            Log.d(TAG, "loadAudioBook: '${book.title}' isDownloaded=${book.isDownloaded}")
            _playbackState.value = PlaybackState.LOADING
            // The previous book stays current, with its own position, duration
            // and chapters, until publishLoadedBook (#42). This book's chapters
            // stay staged with it, so a chapter tap on the previous book never
            // indexes them.
            serverListening = ServerSessionListening()
            pausedAtTimestamp = null

            // Ensure persistent player and session exist
            initSession()

            // Stop and clear previous content from the player
            stopPositionPolling()
            stopSessionSync()
            exoPlayer!!.stop()
            exoPlayer!!.clearMediaItems()

            // Reset chapter state on the wrapper
            setParkedAtEnd(false)
            chapterPlayer?.currentChapter = null
            chapterPlayer?.chapters = emptyList()
            chapterPlayer?.currentChapterIndex = -1
            chapterPlayer?.absolutePositionMs = 0L

            // Release old audio effects (will re-attach after loading new items)
            releaseEqualizer()
            releaseLoudnessEnhancer()

            val isScannedLocalBook = book.isLocal

            // Most recent listening wins (#118). Before the book's start is
            // decided, the phone's unsynced listening for it goes to the
            // server, which keeps whichever spot is newer, and the server's
            // spot is read back. Bounded, and skipped when the server is not
            // reachable, so an offline load starts from the saved spot.
            val settled: ServerProgressRead? = if (
                !isScannedLocalBook &&
                settingsManager.currentSettings.appMode == AppMode.AUDIOBOOKSHELF &&
                serverAnswersSpotChecks(connectivityMonitor.connectionStatus.value)
            ) {
                try {
                    withTimeoutOrNull(LOAD_SETTLE_TIMEOUT) { syncManager.settleBookProgress(book.id) }
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (_: Exception) {
                    null
                }
            } else {
                null
            }
            if (!playbackLoadOwner.isCurrent(loadRequest)) return false

            // Whether the phone held listening the server lacked when the
            // session below opened, read before /play goes out (#118 review).
            var unsentBeforeSessionOpen = false

            // A paused process restore prepares media without creating listening
            // history. Normal autoplay loads still open the server session here,
            // while restored playback opens it when Play actually begins.
            if (
                listeningSessionToOpen(
                    playbackStarting = autoPlay,
                    isScannedLocalBook = isScannedLocalBook,
                    hasServerSession = false,
                    hasLocalSession = synchronized(sessionLock) { currentLocalSessionId != null },
                ) == ListeningSessionKind.SERVER
            ) {
                // The open runs in the playback scope, so leaving the page or
                // the downloaded book's time limit ends only the wait. A late
                // answer is refused and closed instead of lost (#105).
                val sessionOpenTimeout = when (loadSessionOpen(remoteAccess.usesLocalTracks(), connectivityMonitor.connectionStatus.value)) {
                    LoadSessionOpen.AWAIT -> null
                    LoadSessionOpen.BOUNDED -> DOWNLOADED_SESSION_OPEN_TIMEOUT
                    LoadSessionOpen.DEFER -> Duration.ZERO
                }
                if (sessionOpenTimeout != Duration.ZERO) {
                    unsentBeforeSessionOpen = unsentAcrossSessionOpen(
                        hasUnsent = { progressRepository.hasUnsyncedListening(book.id) },
                    ) {
                        awaitLoadSessionOpen(scope, loadSession, sessionOpenTimeout) {
                            openServerListeningSession(book, requestedGeneration, loadRequest, loadSession)
                        }
                    }
                }
                if (!playbackLoadOwner.isCurrent(loadRequest)) return false
            }

            // A download from 2.1.5 or earlier has no track list, so it plays in
            // file name order with no chapters. While the server is reachable,
            // take its list once, but only if it matches the files on disk. The
            // wait is capped, and the download plays as it is on any doubt (#35).
            if (
                remoteAccess.usesLocalTracks() &&
                needsManifestBackfill(effectiveBook) &&
                serverAnswersSpotChecks(connectivityMonitor.connectionStatus.value)
            ) {
                val filled = withTimeoutOrNull(MANIFEST_BACKFILL_TIMEOUT) {
                    manifestBackfillLazy.get().backfill(effectiveBook)
                }
                if (!playbackLoadOwner.isCurrent(loadRequest)) return false
                if (filled != null) {
                    effectiveBook = effectiveBook.copy(audioFiles = filled.audioFiles, chapters = filled.chapters)
                    stagedLoad.update(loadRequest, effectiveBook)
                    stagedLoad.fillChaptersIfEmpty(loadRequest, filled.chapters)
                }
            }

            // If no session audio tracks AND no local audio files, fetch full book details
            val sessionHasTracks = synchronized(sessionLock) { currentSession?.audioTracks?.isNotEmpty() == true }
            if (!isScannedLocalBook && !sessionHasTracks && effectiveBook.audioFiles.isEmpty() && !(effectiveBook.isDownloaded && !effectiveBook.localPath.isNullOrEmpty())) {
                val fullBook = withContext(Dispatchers.IO) {
                    try {
                        apiService.getAudioBook(book.id)
                    } catch (e: Exception) {
                        Log.e(TAG, "loadAudioBook: failed to fetch full book: ${e.message}", e)
                        null
                    }
                }
                if (!playbackLoadOwner.isCurrent(loadRequest)) return false
                if (fullBook != null && fullBook.audioFiles.isNotEmpty()) {
                    effectiveBook = fullBook.copy(currentTime = book.currentTime, progress = book.progress)
                    stagedLoad.update(loadRequest, effectiveBook)
                    stagedLoad.fillChaptersIfEmpty(loadRequest, fullBook.chapters)
                }
            }

            // Find the files and their lengths before anything is saved. A book
            // whose lengths cannot be worked out is refused here, with the
            // listener's spot untouched on the phone and the server.
            val isLocal = remoteAccess.usesLocalTracks()
            val plannedTracks = if (isLocal) planLocalTracks(effectiveBook) else planStreamTracks(effectiveBook)
            if (!playbackLoadOwner.isCurrent(loadRequest)) return false
            val trackLengths = plannedTracks.lengths
            if (trackLengths == null) {
                Log.w(TAG, "loadAudioBook: track lengths unknown for '${effectiveBook.title}', not playing it")
                return failLoad(loadRequest, TRACK_LENGTHS_UNKNOWN_ERROR, reportErrors)
            }
            val measuredLength = bookLengthWithTracks(effectiveBook.duration, trackLengths)
            if (measuredLength != effectiveBook.duration) {
                effectiveBook = effectiveBook.copy(duration = measuredLength)
                stagedLoad.update(loadRequest, effectiveBook)
            }
            if (trackLengths.recovered) {
                val moved = stagedLoad.chapters(loadRequest)
                    ?.let { scannedChaptersWithLengths(effectiveBook, it, trackLengths.endsSeconds) }
                if (moved != null) {
                    effectiveBook = effectiveBook.copy(chapters = moved)
                    stagedLoad.update(loadRequest, effectiveBook)
                    stagedLoad.replaceChapters(loadRequest, moved)
                }
            }

            // Claim sync ownership before resolving or saving position. This
            // keeps a concurrent server import from replacing the new
            // playback lifetime during load.
            val activeItemClaimed = syncManager.setActivePlaybackItem(effectiveBook.id) {
                playbackLoadOwner.isCurrent(loadRequest)
            }
            if (!activeItemClaimed) return false

            // The check before the load got no answer but the server opened
            // a session, so it is reachable. Listening the server lacks goes
            // first, once more and briefly, so the session's spot is not
            // taken over it blind (#118 review).
            var serverAnswer = settled
            val sessionOpened = synchronized(sessionLock) { currentSession != null }
            val unsentWhenSessionOpened = sessionOpened &&
                (unsentBeforeSessionOpen || progressRepository.hasUnsyncedListening(book.id))
            if (serverLoadPosition(serverAnswer, effectiveBook.duration) == null && unsentWhenSessionOpened) {
                serverAnswer = try {
                    withTimeoutOrNull(RESUME_SETTLE_TIMEOUT) { syncManager.settleBookProgress(book.id) }
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (_: Exception) {
                    null
                }
                if (!playbackLoadOwner.isCurrent(loadRequest)) return false
            }
            if (loadGrantsPlayCheckSkip(userStartedLoad, serverLoadPosition(serverAnswer, effectiveBook.duration) != null)) {
                serverSpotCheckedAt = book.id to System.currentTimeMillis()
            }

            // Resolve where the book starts: the server's spot when it
            // answered (or the open session's, with nothing unsent), else the
            // saved spot, else the one the load was handed.
            var startPosition = effectiveBook.currentTime
            var durableRow: Pair<Duration, Boolean>? = null
            // No session is no position, not a 0:00 that would hide a
            // finished book's end.
            val sessionTime = synchronized(sessionLock) { currentSession?.currentTime?.seconds }
            val serverStart = serverLoadPosition(serverAnswer, effectiveBook.duration)
                ?: sessionLoadPosition(
                    sessionTime = sessionTime,
                    unsentWhenSessionOpened = isScannedLocalBook || unsentWhenSessionOpened,
                )
            withContext(Dispatchers.IO) {
                startPosition = handedLoadPosition(startPosition, sessionTime)

                // Re-read durable progress and save the resolved position under
                // one per-book gate. Polling cannot advance between the read and
                // write and then get overwritten by this load snapshot.
                try {
                    startPosition = playbackProgressOwner.resolveAndSavePlaybackPosition(
                        bookId = effectiveBook.id,
                        server = serverStart,
                        candidate = startPosition,
                        readDurable = {
                            progressRepository.getPlaybackProgress(effectiveBook.id)
                                .also { durableRow = it }
                                ?.first
                        },
                        save = { resolvedPosition ->
                            // A book at its end parks there and stays finished.
                            val finished = loadSavesFinished(
                                resolved = resolvedPosition,
                                bookDuration = effectiveBook.duration,
                                savedPosition = durableRow?.first,
                                // The server's answer carries its own finished flag.
                                savedFinished = serverStart == null && durableRow?.second == true,
                            )
                            progressRepository.savePlaybackProgress(
                                audioBookId = effectiveBook.id,
                                position = resolvedPosition,
                                isFinished = finished,
                                onPersisted = {
                                    updateAudioBookProgress(
                                        bookId = effectiveBook.id,
                                        positionSeconds = resolvedPosition.toDouble(kotlin.time.DurationUnit.SECONDS),
                                        durationSeconds = effectiveBook.duration.toDouble(kotlin.time.DurationUnit.SECONDS),
                                        isFinished = finished,
                                    )
                                },
                            )
                        },
                    )
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (_: Exception) {}
            }
            // Before the speed is applied to the player below, so a cold start
            // plays at the listener's saved speed from the first sample.
            restoreSavedSpeedOnce()
            if (!playbackLoadOwner.isCurrent(loadRequest)) return false

            val resolvedPosition = startPosition

            // Reuse the persistent ExoPlayer — load new media items into it
            val player = exoPlayer!!

            // Build media items with metadata baked in (avoids replaceMediaItem resets).
            // Artwork embedding only blocks on a fast local-disk read here — a slow or
            // absent remote cover must never delay playback start. See the
            // scheduleRemoteArtworkFetch() call below for the async completion.
            val builtMetadata = buildMediaMetadata(effectiveBook)
            val metadata = builtMetadata.metadata
            if (!playbackLoadOwner.isCurrent(loadRequest)) return false
            val mediaItems = plannedTracks.uris.map { uri ->
                MediaItem.Builder().setUri(uri).setMediaMetadata(metadata).build()
            }
            trackDurations = trackLengths.endsSeconds
            if (isLocal) {
                player.setMediaItems(mediaItems)
            } else {
                player.setMediaSources(mediaItems.map { playbackMediaSourceFactory.createMediaSource(it) })
            }
            when (loadedTracksOutcome(playbackLoadOwner.isCurrent(loadRequest), player.mediaItemCount)) {
                LoadedTracks.SUPERSEDED -> return false
                LoadedTracks.EMPTY -> {
                    Log.w(TAG, "loadAudioBook: no media items for '${effectiveBook.title}'")
                    return failLoad(loadRequest, "This book has no audio to play.", reportErrors)
                }
                LoadedTracks.READY -> Unit
            }

            // Set playback parameters
            player.playbackParameters = PlaybackParameters(_speed.value)
            player.volume = _volume.value

            // Load EQ and volume boost settings
            val appSettings = effectiveSettings.current
            _eqEnabled.value = appSettings.eqEnabled
            _eqBandGains.value = appSettings.eqBandGains
            _volumeBoost.value = appSettings.volumeBoostGain

            player.skipSilenceEnabled = appSettings.skipSilenceEnabled

            // Attach audio effects
            attachEqualizer()
            attachLoudnessEnhancer()

            // A finished book parks at its end: shown there, paused, with the
            // player waiting at 0:00 so it cannot end again on load.
            val trackTotal = calculateTotalDuration(effectiveBook)
            val placement = loadPlacement(
                resolved = resolvedPosition,
                bookDuration = bookEndLength(effectiveBook.duration, trackTotal),
                autoPlay = autoPlay,
                shownEnd = trackTotal,
            )
            if (placement.parkedAtEnd) {
                Log.d(TAG, "loadAudioBook: finished ($resolvedPosition of ${effectiveBook.duration}), parked at the end")
            }
            startPosition = placement.shownPosition

            // Seek to saved position before prepare
            if (placement.playerStart > Duration.ZERO) {
                appPositioning { seekToPosition(placement.playerStart) }
            }

            // Eagerly set the initial chapter so ChapterAwareForwardingPlayer
            // returns chapter-relative duration/position from the very first
            // getDuration() call. Without this, currentChapter is null during
            // prepare() and Android Auto sees the full book duration until the
            // 500ms polling loop catches up. The observable chapter waits for
            // publishLoadedBook.
            var initialChapter: Chapter? = null
            var initialChapterIndex = -1
            val loadChapters = stagedLoad.chapters(loadRequest) ?: return false
            if (loadChapters.isNotEmpty()) {
                val posSeconds = startPosition.toDouble(kotlin.time.DurationUnit.SECONDS)
                initialChapterIndex = loadChapters.indexOfFirst { ch ->
                    posSeconds >= ch.start && posSeconds < ch.end
                }.takeIf { it >= 0 }
                    ?: if (posSeconds >= loadChapters.last().end) loadChapters.lastIndex else 0

                initialChapter = loadChapters[initialChapterIndex]
                chapterPlayer?.chapters = loadChapters
                chapterPlayer?.currentChapter = initialChapter
                chapterPlayer?.currentChapterIndex = initialChapterIndex
                chapterPlayer?.absolutePositionMs = startPosition.inWholeMilliseconds
            }

            // Nothing from here to playWhenReady suspends, so the new book
            // becomes current in the same main thread turn that prepares it.
            setParkedAtEnd(placement.parkedAtEnd)
            parkedEndLength = bookEndLength(effectiveBook.duration, trackTotal)
            loadFoundFinish = playFoundFinish(placement.parkedAtEnd, finishedBefore)
            publishLoadedBook(loadRequest, effectiveBook, startPosition, isLocal, initialChapter, initialChapterIndex)
            loadSession.published()

            // Start the foreground service (MediaController connect triggers startForeground).
            // Skipped when called from Android Auto's onSetMediaItems callback to avoid
            // re-entrant MediaController connection back to the same service.
            if (!skipServiceStart) {
                startPlaybackService()
            }

            // Prepare and play — the persistent MediaSession already wraps this player.
            // prepare() first so state listeners don't fire before media is loaded.
            player.prepare()
            player.playWhenReady = placement.playWhenReady

            // Only a book that reached this point is current with a position and
            // duration of its own. A load that bailed out earlier (superseded by
            // another tap, or a failed session open) left the previous book
            // current and finalized, so the next load does not finalize it again.
            // A parked book has nothing to finalize: no listening, and it is
            // already saved as finished. Play or a seek back re-arms it.
            retainedBookFinalized = placement.parkedAtEnd
            _events.tryEmit(PlaybackEvent.BookLoaded(effectiveBook))
            if (loadFoundFinish && userStartedLoad) announceFinishedElsewhere(effectiveBook.id)

            settingsManager.saveCurrentPlaybackBookId(effectiveBook.id)

            // The cover wasn't available on fast local disk, so fetch it through the
            // authenticated client in the background and republish once it lands —
            // never block playback start on a network round trip.
            if (builtMetadata.needsRemoteArtwork) {
                scheduleRemoteArtworkFetch(effectiveBook)
            }

            Log.d(TAG, "loadAudioBook: OK local=$isLocal pos=$startPosition dur=${_duration.value} tracks=${player.mediaItemCount}")
            return true
        } catch (e: Exception) {
            if (!playbackLoadOwner.isCurrent(loadRequest)) return false
            Log.e(TAG, "loadAudioBook: FAILED: ${e.message}", e)
            return failLoad(loadRequest, loadFailureMessage(e), reportErrors)
        } finally {
            stagedLoad.clear(loadRequest)
            // A load that ends without making its book current (leaving the
            // page cancels it, or it failed or was superseded) closes the
            // server session it opened, if no newer load already took it.
            // Waiting for the next load to find the orphan left it open on
            // the server whenever no next load came (#105). The close runs
            // in the playback scope, so a cancelled page cannot stop it.
            val abandonedSession = synchronized(sessionLock) {
                loadSession.sessionToClose(currentSession?.id)?.also { currentSession = null }
            }
            if (abandonedSession != null) {
                scope.launch(Dispatchers.IO) { closeSession(abandonedSession) }
            }
        }
    }

    private suspend fun wasFinishedBeforeLoad(book: AudioBook): Boolean {
        val shownFinished = if (_currentBook.value?.id == book.id) showsBookFinished() else null
        val saved = try {
            withContext(Dispatchers.IO) { progressRepository.getPlaybackProgress(book.id) }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            null
        }
        return finishedBeforeLoad(shownFinished, saved, book)
    }

    /**
     * Makes a loaded book current: book, chapters, position, duration and
     * source in one place and one main thread turn, so no observer sees the
     * new book with the previous book's position (#42). The staging clears
     * last, so the mini player never falls back to the previous book between
     * the writes.
     */
    private fun publishLoadedBook(
        loadRequest: Long,
        book: AudioBook,
        startPosition: Duration,
        isLocal: Boolean,
        chapter: Chapter?,
        chapterIndex: Int,
    ) {
        publishStagedLoad(stagedLoad, loadRequest) { chapters ->
            _currentBook.value = book
            cachedChapters = chapters
            _chapters.value = chapters
            _currentChapter.value = chapter
            _currentChapterIndex.value = chapterIndex
            // A paused process-death restore has no polling loop to publish the
            // ExoPlayer position, so the playhead is seeded here.
            _position.value = startPosition
            _duration.value = calculateTotalDuration(book)
            _isLocalFile.value = isLocal
        }
        // Nothing has been listened at this spot yet.
        playedSpot.bookPlaced()
    }

    /**
     * A load that ran but could not play leaves the previous, already
     * finalized book current and the shared player empty. The player and
     * state are cleaned up first, in the same main thread turn as the
     * ownership check, so a load whose page closed (its scope is cancelled
     * and the release below throws) does not stay LOADING.
     */
    private suspend fun failLoad(loadRequest: Long, message: String?, reportErrors: Boolean): Boolean {
        if (!playbackLoadOwner.isCurrent(loadRequest)) return false
        setParkedAtEnd(false)
        exoPlayer?.clearMediaItems()
        _playbackState.value = PlaybackState.STOPPED
        loadErrorEvent(message, reportErrors)?.let { _events.tryEmit(it) }
        syncManager.setActivePlaybackItem(null) {
            playbackLoadOwner.isCurrent(loadRequest)
        }
        return false
    }

    private fun ensureListeningSessionStarted(requestedGeneration: Long) {
        val requestedBook = _currentBook.value ?: return
        if (
            playbackItemPersistenceAction(
                naturalCompletion = false,
                playbackStarting = true,
            ) == PlaybackItemPersistence.SAVE
        ) {
            settingsManager.saveCurrentPlaybackBookId(requestedBook.id)
        }
        scope.launch {
            listeningSessionStartMutex.withLock {
                val book = _currentBook.value ?: return@withLock
                if (book.id != requestedBook.id) return@withLock
                val kind = listeningSessionToOpen(
                    playbackStarting = true,
                    isScannedLocalBook = book.isLocal,
                    hasServerSession = synchronized(sessionLock) { currentSession != null },
                    hasLocalSession = synchronized(sessionLock) { currentLocalSessionId != null },
                )
                when (kind) {
                    ListeningSessionKind.LOCAL -> openLocalListeningSession(book, _position.value, requestedGeneration)
                    ListeningSessionKind.SERVER -> openServerListeningSession(book, requestedGeneration)
                    ListeningSessionKind.NONE -> Unit
                }
            }
        }
    }

    private suspend fun openServerListeningSession(
        book: AudioBook,
        requestedGeneration: Long,
        loadRequest: Long? = null,
        loadSession: LoadServerSession? = null,
    ) {
        withContext(Dispatchers.IO) {
            try {
                val session = apiService.startPlaybackSession(book.id)
                if (session != null) {
                    val accepted = synchronized(sessionLock) {
                        if (
                            loadSessionResultIsCurrent(
                                loadRequestIsCurrent = loadRequest?.let(playbackLoadOwner::isCurrent) != false,
                                requestedGeneration = requestedGeneration,
                                currentGeneration = playbackGeneration,
                                requestedBookId = book.id,
                                // A load's book is staged, not current, until it publishes.
                                currentBookId = playerBookId(stagedLoad.book.value, _currentBook.value),
                            ) &&
                            // A load that stopped waiting (it timed out, or its
                            // page closed) refuses its late session, which is
                            // closed below (#105).
                            loadSession?.opened(session.id) != false
                        ) {
                            currentSession = session
                            serverListening = ServerSessionListening()
                            progressRepository.invalidatePendingProgressLifetime(book.id)
                            lastSyncTimestamp = System.currentTimeMillis()
                            if (loadRequest != null) {
                                // A load's chapters stay staged until it publishes.
                                stagedLoad.fillChaptersIfEmpty(loadRequest, session.chapters)
                            }
                            true
                        } else {
                            false
                        }
                    }
                    if (!accepted) {
                        try {
                            apiService.closeSession(session.id)
                        } catch (cancellation: CancellationException) {
                            throw cancellation
                        } catch (_: Exception) {}
                        return@withContext
                    }
                    if (loadRequest == null) {
                        withContext(Dispatchers.Main) {
                            publishLateChapters(book.id, session.chapters, requestedGeneration)
                        }
                    }
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (e: Exception) {
                Log.e(TAG, "openServerListeningSession: ${e.message}", e)
            }
        }
    }

    /**
     * Chapters that arrive with a session opened after the book loaded (an
     * older download stored without any). The session's player gets them too,
     * or Next from a headset would skip a whole file. Main thread only. The
     * position poll then sets the current chapter.
     */
    private fun publishLateChapters(bookId: String, fromSession: List<Chapter>, requestedGeneration: Long) {
        val chapters = lateSessionChapters(
            current = cachedChapters,
            fromSession = fromSession,
            stillCurrent = sessionResultIsCurrent(
                requestedGeneration = requestedGeneration,
                currentGeneration = playbackGeneration,
                requestedBookId = bookId,
                currentBookId = _currentBook.value?.id,
            ),
        ) ?: return
        chapterPlayer?.chapters = chapters
        cachedChapters = chapters
        _chapters.value = chapters
    }

    private suspend fun openLocalListeningSession(
        book: AudioBook,
        startPosition: Duration,
        requestedGeneration: Long,
    ) {
        val startSec = startPosition.toDouble(kotlin.time.DurationUnit.SECONDS)
        val newSessionId = withContext(Dispatchers.IO) {
            try {
                sessionRepository.startLocalSession(
                    audioBookId = book.id,
                    libraryId = book.libraryId.orEmpty(),
                    displayTitle = book.title,
                    startPositionSec = startSec,
                ).takeIf { it > 0L }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (e: Exception) {
                Log.w(TAG, "openLocalListeningSession: ${e.message}")
                null
            }
        }
        if (newSessionId != null) {
            val accepted = synchronized(sessionLock) {
                if (
                    sessionResultIsCurrent(requestedGeneration, playbackGeneration, book.id, _currentBook.value?.id) &&
                    currentLocalSessionId == null
                ) {
                    currentLocalSessionId = newSessionId
                    localSessionAccumSec = 0.0
                    lastSyncTimestamp = System.currentTimeMillis()
                    true
                } else {
                    false
                }
            }
            if (!accepted) {
                withContext(Dispatchers.IO) { sessionRepository.discardLocalSession(newSessionId) }
            }
        }
    }

    /** The files a load will play, in order. No [lengths] means the book is refused. */
    private class PlannedTracks(val uris: List<Uri>, val lengths: TrackLengths?)

    private suspend fun planLocalTracks(book: AudioBook): PlannedTracks {
        // Scanned local-library books store SAF content:// URIs, not filesystem paths.
        // They must be parsed as URIs; File()/Uri.fromFile() would produce invalid file:///content:/... URIs.
        if (book.isLocal) return planScannedLocalTracks(book)

        val localFile = book.localPath?.let(::fileFromLocalPath)

        // Determine the download directory
        val localDir = localFile?.let { if (it.isDirectory) it else it.parentFile }

        if (book.audioFiles.isEmpty() && localDir?.isDirectory == true) {
            // No audio file metadata, so scan the directory for audio files and
            // measure every one, off the main thread.
            val audioExtensions = setOf("mp3", "m4a", "m4b", "opus", "ogg", "flac", "aac", "wma", "wav")
            val uris = localDir.listFiles()
                ?.filter { f -> f.isFile && f.extension.lowercase() in audioExtensions }
                ?.sortedBy { it.name }
                ?.map { Uri.fromFile(it) }
                ?: emptyList()
            val measured = withContext(Dispatchers.IO) { uris.map { readDurationSeconds(it) } }
            return PlannedTracks(uris, resolveTrackLengths(measured, book.duration.inSeconds()) { 0.0 })
        }

        if (book.audioFiles.size <= 1 && localFile?.isFile == true) {
            // The book is this one file, so the book's length is the file's.
            val length = book.duration.takeIf { it > Duration.ZERO }
                ?: book.audioFiles.firstOrNull()?.duration
                ?: Duration.ZERO
            return planFiles(book, listOf(Uri.fromFile(localFile)), listOf(length))
        }

        // We have audio file metadata, so use it for ordered multi-track loading.
        // Same order and the same resolved names the download engine wrote,
        // with the raw filename kept as a fallback for older downloads.
        val uris = mutableListOf<Uri>()
        val lengths = mutableListOf<Duration>()
        val orderedFiles = book.audioFiles.sortedBy { it.index }
        val resolvedNames = resolveDownloadFileNames(orderedFiles)
        for ((position, af) in orderedFiles.withIndex()) {
            // A recorded path counts only when it sits inside the book's
            // own folder. Otherwise fall back to the names the engine writes.
            val path = af.localPath?.let { p -> localDir?.let { trackFileInside(it, p)?.absolutePath } }
                ?: localDir?.let { dir ->
                    File(dir, resolvedNames[position]).takeIf { f -> f.exists() }?.absolutePath
                        ?: File(dir, File(af.filename).name).takeIf { f -> f.exists() }?.absolutePath
                }
                ?: continue
            uris.add(uriFromLocalPath(path))
            lengths.add(af.duration)
        }
        return planFiles(book, uris, lengths, everyFilePresent = uris.size == orderedFiles.size)
    }

    /**
     * Files on the phone with the lengths on record. Only a file without one
     * is opened, off the main thread. Forty-odd opens on it is an ANR.
     */
    private suspend fun planFiles(
        book: AudioBook,
        uris: List<Uri>,
        lengths: List<Duration>,
        everyFilePresent: Boolean = true,
    ): PlannedTracks = PlannedTracks(
        uris,
        resolveTrackLengths(lengths.map { it.inSeconds() }, book.duration.inSeconds(), everyFilePresent) { track ->
            withContext(Dispatchers.IO) { readDurationSeconds(uris[track]) }
        },
    )

    private fun Duration.inSeconds(): Double = toDouble(kotlin.time.DurationUnit.SECONDS)

    private fun uriFromLocalPath(path: String): Uri {
        val file = File(path)
        if (file.isAbsolute) return Uri.fromFile(file)
        val parsed = Uri.parse(path)
        return if (parsed.scheme.isNullOrBlank()) {
            Uri.fromFile(File(path))
        } else {
            parsed
        }
    }

    private fun fileFromLocalPath(path: String): File? {
        val file = File(path)
        if (file.isAbsolute) return file
        val parsed = Uri.parse(path)
        return when (parsed.scheme?.lowercase()) {
            null, "" -> File(path)
            "file" -> parsed.path?.let(::File)
            else -> null
        }
    }

    private suspend fun planScannedLocalTracks(book: AudioBook): PlannedTracks {
        val files = book.audioFiles.sortedBy { it.index }.filter { it.localPath != null }
        if (files.isEmpty()) {
            val only = listOfNotNull(book.localPath?.takeIf { it.isNotEmpty() })
            return planFiles(book, only.map(Uri::parse), only.map { book.duration })
        }
        return planFiles(
            book = book,
            uris = files.map { Uri.parse(it.localPath) },
            lengths = files.map { it.duration },
            everyFilePresent = files.size == book.audioFiles.size,
        )
    }

    /**
     * A streamed file with no length has nothing on the phone to read, and
     * opening it over the network would hold the load up for as long as the
     * server takes. Only the book's own length can fill the gap.
     */
    private suspend fun planStreamTracks(book: AudioBook): PlannedTracks {
        val session = synchronized(sessionLock) { currentSession }
        val serverUrl = settingsManager.currentSettings.serverUrl.trimEnd('/')

        if (session != null && session.audioTracks.isNotEmpty()) {
            val tracks = session.audioTracks.sortedBy { it.index }
            val uris = tracks.map { track ->
                Uri.parse(if (track.contentUrl.startsWith("http")) track.contentUrl else "$serverUrl${track.contentUrl}")
            }
            val bookSeconds = session.duration.takeIf { it > 0.0 } ?: book.duration.inSeconds()
            return PlannedTracks(uris, resolveTrackLengths(tracks.map { it.duration }, bookSeconds) { 0.0 })
        }
        // Fallback: stream individual audio files
        val files = book.audioFiles.sortedBy { it.index }
        val uris = files.map { af ->
            Uri.parse("$serverUrl/api/items/${Uri.encode(book.id)}/file/${Uri.encode(af.ino)}")
        }
        return PlannedTracks(uris, resolveTrackLengths(files.map { it.duration.inSeconds() }, book.duration.inSeconds()) { 0.0 })
    }

    // ─── Playback Controls ────────────────────────────────────────────────

    fun play() {
        restoreQuiet.userPlay()
        val retained = _currentBook.value
        // Read at the press. The server's answer may park the book later.
        val finishedBefore = showsBookFinished()
        when (
            playAction(
                bookLoading = stagedLoad.book.value != null,
                hasRetainedBook = retained != null,
                mediaItemCount = exoPlayer?.mediaItemCount ?: 0,
                playerState = exoPlayer?.playbackState ?: Player.STATE_IDLE,
            )
        ) {
            // The screen still shows the previous book while the player is
            // being filled with the next one. Acting on it now would play the
            // wrong book or a half built playlist.
            PlayAction.IGNORE_WHILE_LOADING -> return
            // A stopped or restored book keeps its place in the mini-player, but
            // the player either lost its media items or was never created.
            // Resuming that would prepare an empty playlist, which ends at once
            // and marks the book finished. Reload it instead.
            PlayAction.RELOAD_RETAINED -> {
                // This load came from Play, so a finished book starts over,
                // unless this Play is what finds it finished.
                scope.launch { loadAudioBookForPlay(retained!!) }
                return
            }
            PlayAction.RETRY_AFTER_TERMINAL -> {
                val player = exoPlayer ?: return
                val bookId = retained!!.id
                // A stop, another load or another error meanwhile moves the
                // generation, and the retry stands down (#121 review).
                val retryGeneration = playbackGeneration
                // The error saved this spot. Only playing from here makes it
                // new again, so a retry that fails again sends nothing (#118).
                playedSpot.bookPlaced()
                // The terminal write re-arms only once the retry owns the book
                // again (#43). Re-arming here, before the wait, let a stop or a
                // new load that landed during it write the book's end twice.
                scope.launch {
                    runTerminalRetry(
                        pending = pendingTerminalOwner,
                        bookId = bookId,
                        isCurrent = {
                            retainedRetryStillApplies(
                                currentBookId = _currentBook.value?.id,
                                retryBookId = bookId,
                                samePlayer = exoPlayer === player,
                                playerNeedsPreparation = needsPlaybackPreparation(player.playbackState),
                                bookLoading = stagedLoad.book.value != null,
                                generationUnchanged = playbackGeneration == retryGeneration,
                            )
                        },
                        // An error terminal flushed progress and released sync
                        // ownership of this book. The retry keeps the loaded
                        // player, so it reclaims ownership the way a fresh load
                        // does, or a background sync imports server progress
                        // over the retried playback.
                        claimOwnership = {
                            syncManager.setActivePlaybackItem(bookId) {
                                _currentBook.value?.id == bookId && stagedLoad.book.value == null
                            }
                        },
                        // Another device may have moved the book since the
                        // error, so the retry asks the server like a resume.
                        settle = {
                            val asks = resumeAsksServerFirst(
                                isRemoteBook = !retained.isLocal,
                                serverMode = settingsManager.currentSettings.appMode == AppMode.AUDIOBOOKSHELF,
                                serverReachable = serverAnswersSpotChecks(connectivityMonitor.connectionStatus.value),
                                pausedAtMs = pausedAtTimestamp,
                                nowMs = System.currentTimeMillis(),
                                serverCheckedAtMs = serverSpotCheckedAt?.takeIf { it.first == bookId }?.second,
                            )
                            (!asks || takeServerSpotBeforePlay(retained, player)) &&
                                !heldAsFoundFinish(retained, player, finishedBefore)
                        },
                        release = { syncManager.releaseActivePlaybackItem(bookId) },
                        rearm = { if (player.mediaItemCount > 0) retainedBookFinalized = false },
                        prepare = {
                            startPlaybackService()
                            val resume = playbackResumePoint(player.playbackState, player.currentMediaItemIndex, player.currentPosition)
                            appPositioning { player.seekTo(resume.mediaItemIndex, resume.positionMs) }
                            player.prepare()
                            player.playWhenReady = true
                        },
                    )
                }
            }
            PlayAction.RESUME -> exoPlayer?.let { player ->
                val book = retained
                if (
                    book != null &&
                    resumeAsksServerFirst(
                        isRemoteBook = !book.isLocal,
                        serverMode = settingsManager.currentSettings.appMode == AppMode.AUDIOBOOKSHELF,
                        serverReachable = serverAnswersSpotChecks(connectivityMonitor.connectionStatus.value),
                        pausedAtMs = pausedAtTimestamp,
                        nowMs = System.currentTimeMillis(),
                        serverCheckedAtMs = serverSpotCheckedAt?.takeIf { it.first == book.id }?.second,
                    )
                ) {
                    if (pendingResume.isPending) return
                    pendingResume.start(
                        scope,
                        settle = {
                            takeServerSpotBeforePlay(book, player) && !heldAsFoundFinish(book, player, finishedBefore)
                        },
                        resume = { resumePlayer(player) },
                    )
                } else {
                    resumePlayer(player)
                }
            }
        }
    }

    // A Play waiting on the server's spot. Pause, a stop, an error, a
    // completion and a load cancel it, and its generation guard covers an
    // answer already on its way back (#121 review).
    private val pendingResume = PendingResume { playbackGeneration }

    // The book whose spot was last checked with the server, and when: a
    // load's or a Play's check that got an answer. Play skips its own check
    // right after one.
    @Volatile
    private var serverSpotCheckedAt: Pair<String, Long>? = null

    /**
     * Send the book's unsynced listening and move it to the server's spot,
     * bounded. Whether the book is still the player's to play. Play on a book
     * paused a while (or restored at startup) runs this first, so it never
     * resumes, and then saves, a spot another device has moved past (#118).
     * The book plays from where it is if the server is slow.
     */
    private suspend fun takeServerSpotBeforePlay(book: AudioBook, player: ExoPlayer): Boolean {
        val shown = _position.value
        val read = try {
            withTimeoutOrNull(RESUME_SETTLE_TIMEOUT) { syncManager.settleBookProgress(book.id) }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            null
        }
        if (_currentBook.value?.id != book.id || exoPlayer !== player || stagedLoad.book.value != null) return false
        val progress = when (read) {
            is ServerProgressRead.Found -> read.progress
            ServerProgressRead.Missing -> UserProgress(
                libraryItemId = book.id,
                currentTime = Duration.ZERO,
                progress = 0.0,
                isFinished = false,
                lastUpdate = null,
            )
            else -> null
        }
        if (progress != null) {
            serverSpotCheckedAt = book.id to System.currentTimeMillis()
            adoptServerSpot(
                ServerSpot(
                    itemId = book.id,
                    positionSeconds = serverProgressPositionSeconds(
                        progress,
                        book.duration.toDouble(kotlin.time.DurationUnit.SECONDS),
                    ),
                    progress = progress,
                    bookIsLoaded = true,
                    savedPositionSeconds = shown.toDouble(kotlin.time.DurationUnit.SECONDS),
                )
            )
        }
        return true
    }

    /**
     * Whether this Play stops here because it found [book] finished on
     * another device ([playFoundFinish]). Judged by where the book is now,
     * not by the server's answer: a sync running alongside, or an earlier
     * press, can park it too.
     */
    private fun heldAsFoundFinish(book: AudioBook, player: ExoPlayer, finishedBefore: Boolean): Boolean {
        if (!playFoundFinish(parkedAtEnd, finishedBefore)) return false
        Log.d(TAG, "play: ${book.id} was finished on another device, left parked at its end")
        // An error leaves the player still meaning to play.
        player.playWhenReady = false
        announceFinishedElsewhere(book.id)
        return true
    }

    private fun resumePlayer(player: ExoPlayer) {
        // Resuming a book that still has media re-arms its terminal
        // flush. A stopped book lost its media items, so its finalized
        // flag stands and the next load does not flush it a second time.
        if (player.mediaItemCount > 0) retainedBookFinalized = false
        if (needsPlaybackPreparation(player.playbackState)) {
            val resume = playbackResumePoint(player.playbackState, player.currentMediaItemIndex, player.currentPosition)
            appPositioning { player.seekTo(resume.mediaItemIndex, resume.positionMs) }
            player.prepare()
        }
        player.playWhenReady = true
        // Player callbacks own app state and transition side effects.
    }

    private fun applyResumeBookkeeping() {
        // Effective, not stored. A free install resumes exactly where playback
        // stopped, and the user's chosen rewind mode survives on disk for when
        // they unlock.
        val settings = effectiveSettings.current
        if (settings.autoRewindEnabled) {
            val pausedAt = pausedAtTimestamp
            if (pausedAt != null) {
                val pausedMs = System.currentTimeMillis() - pausedAt
                val rewindSeconds = when (settings.autoRewindMode) {
                    "flat" -> settings.autoRewindSeconds
                    else -> smartRewindSeconds(pausedMs)
                }
                if (rewindSeconds > 0) {
                    val current = _position.value
                    val target = (current - rewindSeconds.seconds).coerceAtLeast(Duration.ZERO)
                    appPositioning { seekToPosition(target) }
                    _position.value = target
                    updateCurrentChapter(target)
                }
            }
            pausedAtTimestamp = null
        }
    }

    private fun smartRewindSeconds(pausedMs: Long): Int {
        return when {
            pausedMs < 30_000     -> 0
            pausedMs < 120_000    -> 5
            pausedMs < 600_000    -> 15
            pausedMs < 3_600_000  -> 30
            else                  -> 60
        }
    }

    fun pause() {
        pendingResume.cancel()
        exoPlayer?.pause()
    }

    fun stop() {
        finishPlayback(PlaybackTermination.STOP)
    }

    private fun finishPlayback(reason: PlaybackTermination, keepServiceConnection: Boolean = false) {
        // A Play still asking the server would start the player this empties.
        pendingResume.cancel()
        pausedAtTimestamp = null
        setParkedAtEnd(false)
        pendingPauseSnapshot = null
        invalidatePlaybackGeneration()
        val book = _currentBook.value
        val terminalToken = book?.id?.let {
            playbackProgressOwner.invalidateSnapshots(it)
            playbackProgressOwner.snapshotToken(it)
        }
        stopPositionPolling()
        stopSessionSync()
        if (reason == PlaybackTermination.COMPLETED) _position.value = _duration.value
        // Capture the final elapsed tick once, before clearing either session.
        // Paused snapshots already folded their tick and zeroed the timestamp.
        // A retained book that is already finalized gets no terminal write at
        // all. An abandoned or failed load leaves the previous, already
        // finalized book current, so it lands here too. Teardown below still runs.
        // A book that never played since its load (its stream failed, or it
        // sat paused) has no listening and no new spot to save (#118).
        val finalizes = shouldFinalizeRetainedBook(book != null, retainedBookFinalized)
        if (finalizes && !playedSpot.isNew) {
            Log.d(TAG, "finishPlayback: ${book?.id} did not play since its spot was placed or saved, nothing saved")
        }
        val captured = if (playedSpot.takeForTerminalWrite(book != null, retainedBookFinalized)) {
            capturePlaybackProgressSnapshot()
        } else {
            null
        }
        val localSession = detachLocalSession()
        val (orphanServerSession, orphanListening) = synchronized(sessionLock) {
            (currentSession to serverListening).also {
                currentSession = null
                lastSyncTimestamp = 0L
            }
        }
        // No snapshot means no terminal job, and the terminal job is what
        // closes the session. Close the orphan here so a stop after an
        // abandoned load does not leave an accepted server session open,
        // after its listening on the way to the server lands.
        if (captured == null && orphanServerSession != null) {
            scope.launch(Dispatchers.IO) { closeSession(orphanServerSession.id, orphanListening) }
        }
        val terminal = captured?.let {
            terminalPlaybackSnapshot(
                bookId = it.bookId,
                position = it.position,
                duration = it.duration,
                isFinished = finishedAtTermination(reason, it.position, it.duration),
                serverSessionId = it.serverSessionId,
                timeListened = it.serverTimeListened,
                serverListening = it.serverListening,
                listenedUntilMs = it.capturedAtMs,
            )
        }
        if (reason != PlaybackTermination.ERROR) settingsManager.clearCurrentPlaybackBookId()
        if (reason == PlaybackTermination.STOP) releasePlayer()
        _playbackState.value = PlaybackState.STOPPED
        // Replacing media still finalizes the old book, but must retain the
        // controller while the next book loads. Releasing it lets the service
        // destroy our shared player during the new book's network request.
        if (!keepServiceConnection) stopPlaybackService()

        // First, before the terminal work waits on any lock: a heartbeat in
        // flight for this session stops waiting on the server (#54).
        terminal?.serverListening?.markStopping()
        // Finish captured terminal work even if the service tears down.
        // Same-book replay waits on this job before opening a new session.
        // With nothing to write, the job only hands the book back to the
        // progress import, which it must do either way (#121 review).
        val write: (suspend () -> Unit)? = if (terminal != null && terminalToken != null) {
            suspend {
                // One deadline for the push, the session sync and the close.
                // The next load of this book waits on all three (#54).
                val budget = TerminalServerBudget(onExpired = connectivityMonitor::requestReachabilityCheck)
                try {
                    progressRepository.withTerminalProgressOwnership(terminal.bookId) {
                        playbackProgressOwner.finalFlushSnapshot(
                            token = terminalToken,
                            syncTerminal = {},
                            flushProgress = {
                                syncManager.flushPlaybackProgress(
                                    itemId = terminal.bookId,
                                    currentTime = terminal.position.toDouble(kotlin.time.DurationUnit.SECONDS),
                                    isFinished = terminal.isFinished,
                                    duration = terminal.duration.toDouble(kotlin.time.DurationUnit.SECONDS),
                                    onPersisted = { updateAudioBookProgress(terminal) },
                                    pushBudget = budget,
                                )
                            },
                        )
                    }
                    val offlineListened = captured?.offlineTimeListened ?: 0.0
                    if (offlineListened > 0.0) {
                        progressRepository.recordOfflineListening(
                            itemId = terminal.bookId,
                            displayTitle = null,
                            listenedSeconds = offlineListened,
                            currentTime = terminal.position.toDouble(kotlin.time.DurationUnit.SECONDS),
                            duration = terminal.duration.toDouble(kotlin.time.DurationUnit.SECONDS),
                        )
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Terminal progress persistence failed", e)
                } finally {
                    // Session identity is immutable even when a later load has
                    // superseded this book's local progress snapshot token.
                    try {
                        syncTerminalSession(terminal, budget)
                    } finally {
                        closeSession(terminal.serverSessionId, terminal.serverListening, terminalBudget = budget)
                        if (localSession.sessionId != null) {
                            try {
                                sessionRepository.updateLocalSession(
                                    id = localSession.sessionId,
                                    timeListeningSec = localSession.timeListened,
                                    currentTimeSec = terminal.position.toDouble(kotlin.time.DurationUnit.SECONDS),
                                    updatedAt = localSession.updatedAt,
                                )
                            } catch (e: Exception) {
                                Log.e(TAG, "Terminal local session persistence failed", e)
                            }
                        }
                    }
                }
                if (reason == PlaybackTermination.COMPLETED) {
                    _bookCompleted.tryEmit(terminal.bookId)
                }
            }
        } else {
            null
        }
        if (book != null) {
            launchTerminalWork(scope, pendingTerminalOwner, book.id, write, syncManager::releaseActivePlaybackItem)
        }
        if (reason == PlaybackTermination.COMPLETED) _events.tryEmit(PlaybackEvent.BookFinished)
        retainedBookFinalized = true
    }

    suspend fun resetNowPlayingForDisconnect() {
        runNowPlayingDisconnectReset(
            currentBookId = _currentBook.value?.id,
            // The staging aware cancel, so a sign out during a slow session
            // open does not leave the mini player on the loading book.
            cancelActiveLoad = ::cancelLoad,
            stopPlayback = ::stop,
            clearCurrentBook = { _currentBook.value = null },
            awaitTerminalProgress = pendingTerminalOwner::await,
        )
    }

    fun seekTo(position: Duration) {
        // While a book loads, the screen shows the previous book. A seek from
        // it would land in the incoming book's playlist (#42).
        if (stagedLoad.book.value != null) return
        if (parkedAtEnd) {
            // Skip forward or next chapter from the end stays parked, so the
            // player never seeks into its end and finishes the book again.
            if (parkedSeek(position, parkedEndLength) == ParkedSeek.STAY_PARKED) return
            // A seek back resumes the book from there and plays, the way a
            // seek on a book that just finished does. Its save marks the book
            // unfinished through the usual rule.
            setParkedAtEnd(false)
            seekToPosition(position)
            _position.value = position
            chapterPlayer?.absolutePositionMs = position.inWholeMilliseconds
            updateCurrentChapter(position)
            exoPlayer?.playWhenReady = true
            return
        }
        val player = exoPlayer
        val bookId = _currentBook.value?.id
        if (player?.playbackState == Player.STATE_ENDED && bookId != null) {
            seekFromEnd(player, bookId) {
                seekToPosition(position)
                _position.value = position
                updateCurrentChapter(position)
            }
            return
        }
        seekToPosition(position)
        _position.value = position
        updateCurrentChapter(position)
    }

    // Counts seeks on a finished book, so only the newest one lands.
    private var endedSeekRequest = 0L

    /**
     * Runs [seek] on a book that just finished, once the book is claimed for
     * playback again ([runEndedSeek]). It never asks the server for a spot:
     * the listener just picked one.
     */
    private fun seekFromEnd(player: ExoPlayer, bookId: String, seek: () -> Unit) {
        val request = ++endedSeekRequest
        val generation = playbackGeneration
        // Safe off the main thread, unlike the player's own state.
        val stillThisBook = {
            _currentBook.value?.id == bookId &&
                stagedLoad.book.value == null &&
                playbackGeneration == generation
        }
        scope.launch {
            runEndedSeek(
                pending = pendingTerminalOwner,
                bookId = bookId,
                isCurrent = {
                    stillThisBook() &&
                        request == endedSeekRequest &&
                        exoPlayer === player &&
                        player.playbackState == Player.STATE_ENDED
                },
                claimOwnership = { syncManager.setActivePlaybackItem(bookId, stillThisBook) },
                seek = {
                    // Finishing let go of the app's controller. The retry
                    // reconnects it the same way.
                    startPlaybackService()
                    seek()
                },
            )
        }
    }

    fun skipForward(seconds: Int = 30) {
        val current = _position.value
        val total = _duration.value
        val target = (current + seconds.seconds).coerceAtMost(total)
        seekTo(target)
    }

    fun skipBackward(seconds: Int = 10) {
        val current = _position.value
        val target = (current - seconds.seconds).coerceAtLeast(Duration.ZERO)
        seekTo(target)
    }

    fun setSpeed(speed: Float) {
        val allowed = speedMemory.onListenerRequest(speed, ::clampSpeed)
        _speed.value = allowed
        exoPlayer?.playbackParameters = PlaybackParameters(allowed)
    }

    /**
     * Puts back the speed saved in an earlier launch, once per launch and
     * before the first audio plays.
     *
     * Waits briefly for settings to finish loading. If they cannot be read,
     * or the wait runs out, nothing is applied and the next load tries again.
     * Skipped for good once the listener picks a speed in this launch.
     *
     * The saved value goes through the same entitlement clamp as everything
     * else, and the clamped result is never written back, so a stored choice
     * is never wiped by a downgrade.
     */
    private suspend fun restoreSavedSpeedOnce() {
        if (!speedMemory.needsRestore) return
        withTimeoutOrNull(SPEED_RESTORE_WAIT_MS) {
            settingsManager.isLoaded.first { it }
        } ?: return
        if (settingsManager.storageUnavailable.value) return
        val saved = speedMemory.restoreFrom(settingsManager.currentSettings.playbackSpeed) ?: return
        val restored = clampSpeed(saved)
        _speed.value = restored
        // The player too, not only _speed. The entitlement applier reads the
        // player's speed first, and it can fire in the suspensions between
        // here and the load's own speed assignment (artwork, track durations).
        // Without this it would read the old 1.0 and write it back over the
        // restore for the rest of the launch. Safe: this only runs inside a
        // load, after that load stopped and cleared the player, so nothing
        // audible is playing when the speed changes.
        exoPlayer?.playbackParameters = PlaybackParameters(restored)
    }

    /**
     * The single definition of what speed this install may play at.
     *
     * Used by [setSpeed] and by the ForwardingPlayer the MediaSession is built
     * on, because those are two genuinely separate entry points: Android Auto
     * and the notification never call setSpeed at all.
     */
    private fun clampSpeed(speed: Float): Float =
        FreeTier.effectiveSpeed(speed, effectiveSettings.isUnlockedNow)

    /**
     * Media3's built-in silence trimming.
     *
     * Applied from effective settings, so a downgrade turns it off in the engine
     * without touching the stored preference. Never moves position: skipping
     * silence changes what is rendered, not where the playhead is.
     */
    @OptIn(UnstableApi::class)
    fun applySkipSilence() {
        exoPlayer?.skipSilenceEnabled = effectiveSettings.current.skipSilenceEnabled
    }

    fun setVolume(vol: Float) {
        _volume.value = vol.coerceIn(0f, 1f)
        exoPlayer?.volume = _volume.value
    }

    fun setEqEnabled(enabled: Boolean) {
        // Enforced here, not only in the UI. This is public API on an injected
        // singleton, so a gated control is not the last line of defence.
        val allowed = enabled && effectiveSettings.isUnlockedNow
        _eqEnabled.value = allowed
        equalizer?.enabled = allowed
    }

    fun setEqBandGain(band: Int, gainMillibels: Int) {
        val gains = _eqBandGains.value.toMutableList()
        if (band in gains.indices) {
            gains[band] = gainMillibels
            _eqBandGains.value = gains
        }
        val eq = equalizer ?: return
        if (band < eq.numberOfBands) {
            eq.setBandLevel(band.toShort(), gainMillibels.toShort())
        }
    }

    fun getEqBandCount(): Int = equalizer?.numberOfBands?.toInt() ?: 5

    fun getEqBandFrequencies(): List<Int> {
        val eq = equalizer ?: return listOf(60, 230, 910, 3600, 14000)
        return (0 until eq.numberOfBands).map { band ->
            eq.getCenterFreq(band.toShort()) / 1000 // milliHz → Hz
        }
    }

    fun getEqBandRange(): Pair<Int, Int> {
        val eq = equalizer ?: return Pair(-1500, 1500)
        val range = eq.bandLevelRange
        return Pair(range[0].toInt(), range[1].toInt())
    }

    fun setVolumeBoost(gainMb: Int) {
        val allowed = if (effectiveSettings.isUnlockedNow) gainMb.coerceIn(0, 1000) else 0
        _volumeBoost.value = allowed
        loudnessEnhancer?.let {
            it.setTargetGain(allowed)
            it.enabled = allowed > 0
        }
    }

    /**
     * Push effective settings onto the LIVE player after an entitlement change.
     *
     * Without this a revocation only takes effect at the next load, so someone
     * who lost entitlement mid-book keeps premium EQ, boost and silence
     * skipping for the rest of that book. Speed is free (2026-12-13), so the
     * live speed is checked against [FreeTier] and keeps playing as it was.
     *
     * Touches only rendering parameters. Speed, EQ, boost and silence trimming
     * all change what comes out of the speaker, never where the playhead is, so
     * this satisfies the invariant that no entitlement transition may move
     * playback position. Do not add a seek here.
     */
    @OptIn(UnstableApi::class)
    fun applyEntitlementToActivePlayback() {
        val effective = effectiveSettings.current

        ActivePlaybackEntitlementApplier.apply(
            settings = effective,
            isUnlocked = effectiveSettings.isUnlockedNow,
            target = object : ActivePlaybackRenderTarget {
                override var speed: Float
                    get() = exoPlayer?.playbackParameters?.speed ?: _speed.value
                    set(value) {
                        // Written unconditionally. Assigning identical playback
                        // parameters is a no-op in ExoPlayer and never seeks.
                        _speed.value = value
                        exoPlayer?.playbackParameters = PlaybackParameters(value)
                    }

                override var equalizerEnabled: Boolean
                    get() = _eqEnabled.value
                    set(value) {
                        _eqEnabled.value = value
                        equalizer?.enabled = value
                    }

                override var volumeBoostGain: Int
                    get() = _volumeBoost.value
                    set(value) {
                        _volumeBoost.value = value
                        loudnessEnhancer?.let {
                            it.setTargetGain(value)
                            it.enabled = value > 0
                        }
                    }

                override var silenceSkippingEnabled: Boolean
                    get() = exoPlayer?.skipSilenceEnabled ?: false
                    set(value) {
                        exoPlayer?.skipSilenceEnabled = value
                    }
            },
        )
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun attachLoudnessEnhancer() {
        val player = exoPlayer ?: return
        // The audio session id is UNSET until the audio sink initializes during
        // prepare()/render. Constructing a LoudnessEnhancer against session 0 is
        // deprecated and throws on modern Android. Skip now; onAudioSessionIdChanged
        // re-attaches once a real id is available.
        if (player.audioSessionId == C.AUDIO_SESSION_ID_UNSET) return
        try {
            loudnessEnhancer?.release()
            val enhancer = LoudnessEnhancer(player.audioSessionId)
            loudnessEnhancer = enhancer
            enhancer.setTargetGain(_volumeBoost.value)
            enhancer.enabled = _volumeBoost.value > 0
        } catch (e: Exception) {
            Log.e(TAG, "attachLoudnessEnhancer: failed: ${e.message}", e)
        }
    }

    private fun releaseLoudnessEnhancer() {
        try {
            loudnessEnhancer?.release()
        } catch (_: Exception) {}
        loudnessEnhancer = null
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun attachEqualizer() {
        val player = exoPlayer ?: return
        // See attachLoudnessEnhancer: skip while the session id is UNSET (before
        // the audio sink is ready). onAudioSessionIdChanged re-attaches later.
        if (player.audioSessionId == C.AUDIO_SESSION_ID_UNSET) return
        try {
            equalizer?.release()
            val eq = Equalizer(0, player.audioSessionId)
            equalizer = eq
            eq.enabled = _eqEnabled.value
            val bandCount = eq.numberOfBands.toInt()
            // Resize gains list to match actual hardware band count
            val gains = _eqBandGains.value
            val resizedGains = List(bandCount) { i -> gains.getOrElse(i) { 0 } }
            _eqBandGains.value = resizedGains
            for (band in 0 until bandCount) {
                eq.setBandLevel(band.toShort(), resizedGains[band].toShort())
            }
        } catch (e: Exception) {
            Log.e(TAG, "attachEqualizer: failed: ${e.message}", e)
        }
    }

    private fun releaseEqualizer() {
        try {
            equalizer?.release()
        } catch (_: Exception) {}
        equalizer = null
    }

    /**
     * The Previous Chapter button: restarts the current chapter, or goes back
     * one when you are already at its start. See [previousChapterTarget].
     */
    fun skipToPreviousChapter() {
        if (stagedLoad.book.value != null) return
        val chapters = cachedChapters
        if (chapters.isEmpty()) return
        val position = chapterSkipPosition()
        val seconds = position.toDouble(kotlin.time.DurationUnit.SECONDS)
        val index = chapters.indexOfFirst { seconds >= it.start && seconds < it.end }
            .takeIf { it >= 0 }
            ?: if (seconds >= chapters.last().end) chapters.lastIndex else _currentChapterIndex.value
        val chapterStart = chapters.getOrNull(index)?.startTime ?: Duration.ZERO
        val target = previousChapterTarget(
            currentIndex = index,
            chapterCount = chapters.size,
            positionInChapterMs = (position - chapterStart).inWholeMilliseconds,
        )
        if (target >= 0) seekToChapter(target)
    }

    /**
     * The Next Chapter button: the start of the next chapter, or nothing in
     * the last one. See [nextChapterTarget].
     */
    fun skipToNextChapter() {
        if (stagedLoad.book.value != null) return
        val target = nextChapterTarget(cachedChapters, chapterSkipPosition(), _duration.value)
        if (target >= 0) seekToChapter(target)
    }

    /**
     * Where a chapter skip starts from. Read from the player live. _position
     * is a 500 ms poll that freezes on pause, so near a chapter line it can
     * name the wrong chapter. An empty player (a failed load of another book)
     * reads 0, and so does a book parked at its end, so keep the shown
     * position there.
     */
    private fun chapterSkipPosition(): Duration {
        val live = exoPlayer?.takeIf { it.mediaItemCount > 0 && !parkedAtEnd }
        return if (live != null) getCurrentPosition() else _position.value
    }

    fun seekToChapter(chapterIndex: Int) {
        if (stagedLoad.book.value != null) return
        if (chapterIndex < 0 || chapterIndex >= cachedChapters.size) return
        val chapter = cachedChapters[chapterIndex]
        val chapterStart = chapterStartMs(chapter.start).milliseconds

        // If the player is in STATE_ENDED, finish the terminal handoff before
        // READY can invalidate its snapshot and begin a new playback lifetime.
        val wasEnded = exoPlayer?.playbackState == Player.STATE_ENDED
        if (wasEnded) {
            val bookId = _currentBook.value?.id ?: return
            val player = exoPlayer ?: return
            seekFromEnd(player, bookId) {
                seekToPosition(chapterStart)
                _position.value = chapterStart
                updateCurrentChapter(chapterStart)
                _currentChapter.value = chapter
                _currentChapterIndex.value = chapterIndex
                chapterPlayer?.currentChapter = chapter
                chapterPlayer?.currentChapterIndex = chapterIndex
                player.prepare()
                player.playWhenReady = true
            }
            return
        }
        seekTo(chapterStart)
        _currentChapter.value = chapter
        _currentChapterIndex.value = chapterIndex
        chapterPlayer?.currentChapter = chapter
        chapterPlayer?.currentChapterIndex = chapterIndex

    }

    // ─── Position Calculation (multi-track aware) ─────────────────────────

    /** The length of one audio file on the phone, in seconds, or 0 when it cannot be read. Blocking. */
    private fun readDurationSeconds(uri: Uri): Double {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull()
                ?.let { it / 1000.0 }
                ?: 0.0
        } catch (e: Exception) {
            Log.w(TAG, "could not read duration for ${uri.lastPathSegment}: ${e.message}")
            0.0
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun seekToPosition(position: Duration) {
        val player = exoPlayer ?: return
        // Moving the place in a book that still has media makes the flushed
        // terminal snapshot stale, so the next load flushes it again. A stopped
        // book has no media items and keeps its finalized flag.
        if (player.mediaItemCount > 0) retainedBookFinalized = false
        val posSeconds = position.toDouble(kotlin.time.DurationUnit.SECONDS)

        if (trackDurations.isEmpty() && player.mediaItemCount > 1) {
            // Defence in depth. An absolute seek into track 1 of a multi-file
            // book is the exact move that reads past EOF and fails the source,
            // so refuse it. Starting the book from the beginning loses the place,
            // which is bad, but it is recoverable and a dead player is not.
            Log.w(TAG, "no track durations for ${player.mediaItemCount} items; seeking to start")
            player.seekTo(0, 0)
            return
        }

        if (trackDurations.size <= 1) {
            // Single track
            player.seekTo(position.inWholeMilliseconds)
            return
        }

        // Find target track
        var targetTrack = 0
        for (i in trackDurations.indices) {
            if (posSeconds < trackDurations[i]) {
                targetTrack = i
                break
            }
            if (i == trackDurations.lastIndex) {
                targetTrack = i
            }
        }

        val previousCumulative = if (targetTrack > 0) trackDurations[targetTrack - 1] else 0.0
        player.seekTo(targetTrack, positionInTrackMs(position, previousCumulative))
    }

    private fun getCurrentPosition(): Duration {
        val player = exoPlayer ?: return Duration.ZERO
        val trackPosition = player.currentPosition.milliseconds

        val windowIndex = player.currentMediaItemIndex
        if (windowIndex > 0 && trackDurations.size > 1 && windowIndex - 1 < trackDurations.size) {
            val previousCumulative = trackDurations[windowIndex - 1]
            return trackPosition + previousCumulative.seconds
        }
        return trackPosition
    }

    /** A single file with no length on record takes the player's once it is known. */
    private fun fillUnknownLengthFromPlayer() {
        val player = exoPlayer ?: return
        val length = lengthFromPlayer(_duration.value, player.mediaItemCount, player.duration) ?: return
        trackDurations = listOf(length.inSeconds())
        _duration.value = length

        // A folder book's one chapter was as empty as its length.
        val book = _currentBook.value ?: return
        val moved = scannedChaptersWithLengths(book, cachedChapters, trackDurations) ?: return
        cachedChapters = moved
        _chapters.value = moved
        _currentChapter.value = moved.single()
        _currentChapterIndex.value = 0
        chapterPlayer?.chapters = moved
        chapterPlayer?.currentChapter = moved.single()
        chapterPlayer?.currentChapterIndex = 0
    }

    private fun calculateTotalDuration(book: AudioBook): Duration {
        if (trackDurations.isNotEmpty()) {
            return trackDurations.last().seconds
        }
        return book.duration
    }

    // ─── Player Listener ──────────────────────────────────────────────────

    @OptIn(UnstableApi::class)
    private fun createPlayerListener() = object : Player.Listener {
        override fun onAudioSessionIdChanged(audioSessionId: Int) {
            // The audio sink just produced a usable session id (it is UNSET
            // before prepare()). Attach the EQ and loudness enhancer now — the
            // attach during loadAudioBook is a no-op while the id is unset.
            if (audioSessionId != C.AUDIO_SESSION_ID_UNSET) {
                attachEqualizer()
                attachLoudnessEnhancer()
            }
        }

        // The media session reads the length on this same event, right after
        // this listener, so the notification and Android Auto get it too.
        override fun onTimelineChanged(timeline: Timeline, reason: Int) = fillUnknownLengthFromPlayer()

        override fun onPlaybackStateChanged(playbackState: Int) {
            val stateName = when (playbackState) {
                Player.STATE_IDLE -> "IDLE"
                Player.STATE_BUFFERING -> "BUFFERING"
                Player.STATE_READY -> "READY"
                Player.STATE_ENDED -> "ENDED"
                else -> "UNKNOWN($playbackState)"
            }
            Log.d(TAG, "onPlaybackStateChanged: $stateName playWhenReady=${exoPlayer?.playWhenReady} items=${exoPlayer?.mediaItemCount}")
            when (playbackState) {
                Player.STATE_BUFFERING -> {
                    playbackIntentOwner.update(
                        playerReady = false,
                        playWhenReady = exoPlayer?.playWhenReady == true,
                    )
                }
                Player.STATE_READY -> {
                    playbackIntentOwner.update(
                        playerReady = true,
                        playWhenReady = exoPlayer?.playWhenReady == true,
                    )
                }
                Player.STATE_ENDED -> terminationAtPlayerEnd(
                    mediaItemCount = exoPlayer?.mediaItemCount ?: 0,
                    bookLoading = stagedLoad.book.value != null,
                    retainedBookLive = shouldFinalizeRetainedBook(_currentBook.value != null, retainedBookFinalized),
                )?.let { finishPlayback(it) }
            }
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            // A play from the headset, notification or Android Auto never goes
            // through play(), so the restore's quiet ends here for any source.
            restoreQuiet.onPlayWhenReadyChanged(playWhenReady)
            // Controller intent can change without a playback-state callback.
            // Apply it in both READY and BUFFERING so a pause during a network
            // stall stops active playback work exactly once.
            when (exoPlayer?.playbackState) {
                Player.STATE_READY -> playbackIntentOwner.update(
                    playerReady = true,
                    playWhenReady = playWhenReady,
                )
                Player.STATE_BUFFERING -> playbackIntentOwner.update(
                    playerReady = false,
                    playWhenReady = playWhenReady,
                )
            }
        }

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) {
            // Covers every seek, including the notification scrubber and
            // Android Auto, which reach the player without passing seekTo().
            // A load's own seek lands while LOADING, so it only bumps the
            // request. SEEK_ADJUSTMENT is left out on purpose: the player can
            // raise it on its own after a paused restore, and saving then
            // would stamp an old position as new and queue it for the server.
            if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                onSeekApplied()
            }
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            val idx = exoPlayer?.currentMediaItemIndex ?: 0
            val reasonStr = when (reason) {
                Player.MEDIA_ITEM_TRANSITION_REASON_AUTO -> "AUTO"
                Player.MEDIA_ITEM_TRANSITION_REASON_SEEK -> "SEEK"
                Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED -> "PLAYLIST_CHANGED"
                Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT -> "REPEAT"
                else -> "UNKNOWN($reason)"
            }
            Log.d(TAG, "onMediaItemTransition: idx=$idx reason=$reasonStr title=${mediaItem?.mediaMetadata?.title}")
            _events.tryEmit(PlaybackEvent.TrackChanged(idx))
        }

        override fun onPlayerError(error: PlaybackException) {
            Log.e(TAG, "onPlayerError: ${error.errorCodeName} — ${error.message}", error)
            finishPlayback(PlaybackTermination.ERROR)
            val book = _currentBook.value
            // The user just removed this book's download, so the player losing
            // its file is expected, not a failure to report.
            if (!restoreQuiet.reports()) return
            if (book != null && removalSilencesError(
                    guardSuppresses = downloadManagerLazy.get().removalGuard.suppresses(book.id),
                    playingLocalFiles = _isLocalFile.value,
                )
            ) return
            val status = (error.cause as? HttpDataSource.InvalidResponseCodeException)?.responseCode
            _events.tryEmit(PlaybackEvent.Error(playerErrorMessage(error.errorCode, status, book?.isLocal == true)))
        }
    }

    // ─── Position Polling ─────────────────────────────────────────────────

    private fun startPositionPolling() {
        stopPositionPolling()

        val reportChannel = newPolledProgressReportChannel()
        progressReportingChannel = reportChannel
        progressReportingJob = scope.launch {
            // Null until the first sample of this play lands, so a play (and the
            // resume rewind it may apply) is saved at once.
            var lastDeliveredSaveRequest: Long? = null
            for (report in reportChannel) {
                try {
                    playbackProgressOwner.report(report.bookId) {
                        syncManager.reportPlaybackPosition(
                            itemId = report.bookId,
                            currentTime = report.currentTime,
                            duration = report.duration,
                            isFinished = false,
                            force = polledReportForcesSave(report.saveRequest, lastDeliveredSaveRequest),
                        )
                    }
                    // Only after the save returned, so a failed forced save is
                    // forced again on the next sample.
                    lastDeliveredSaveRequest = report.saveRequest
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (_: Exception) {}
            }
        }

        positionPollingJob = scope.launch {
            while (isActive) {
                delay(500)
                val pos = getCurrentPosition()
                _position.value = pos
                chapterPlayer?.absolutePositionMs = pos.inWholeMilliseconds
                updateCurrentChapter(pos)
                // Read after the chapter check so a chapter change in this tick
                // rides on this sample. Seeks run on this same main thread, so
                // no seek lands between the position read and this one.
                val saveRequest = immediateSaveRequests.get()

                // Keep the 500 ms playback clock independent from slow server I/O.
                // The single reporting worker stays sequential while this conflated
                // channel retains only the newest unsent sample.
                val book = _currentBook.value
                val dur = _duration.value
                if (shouldReportPolledPosition(hasBook = book != null, duration = dur)) {
                    val reportBook = book ?: continue
                    reportChannel.trySend(
                        PolledProgressReport(
                            bookId = reportBook.id,
                            currentTime = pos.toDouble(kotlin.time.DurationUnit.SECONDS),
                            duration = dur.toDouble(kotlin.time.DurationUnit.SECONDS),
                            saveRequest = saveRequest,
                        ),
                    )
                }
            }
        }
    }

    /** Save the position on the poll's next sample instead of the 10 second cadence. */
    private fun requestImmediateProgressSave() {
        immediateSaveRequests.incrementAndGet()
    }

    /**
     * The app left the foreground. A playing book saves its position on the
     * next poll sample, so a process killed in the background loses nothing
     * past that moment. A paused book already saved on pause.
     */
    fun onAppBackgrounded() {
        requestImmediateProgressSave()
    }

    /**
     * A seek landed, from the app, the notification, Android Auto, or a
     * chapter jump. While playing, the next poll sample saves it. While paused
     * nothing polls, so save it now through the same per-book owner the poll
     * uses. The server push keeps its usual throttle.
     */
    private fun onSeekApplied() {
        // The player moved to the server's spot, which the server already
        // holds. Saving it would queue it as this phone's listening.
        if (serverSpotMove.active) return
        // A seek the user made, in any state, even while the first play
        // buffers. The app's own moves of the player do not count.
        if (
            seekIsUsers(
                appPositioning = appPositioningDepth > 0,
                bookLoading = stagedLoad.book.value != null,
                playbackState = _playbackState.value,
            )
        ) {
            playedSpot.userSeeked()
        }
        // A controller seek that reached the player directly still moves a
        // parked book off its end, to where the player now is.
        if (parkedAtEnd) {
            setParkedAtEnd(false)
            // The book moved, so its stop or the next load writes it again.
            exoPlayer?.let { if (it.mediaItemCount > 0) retainedBookFinalized = false }
            val moved = getCurrentPosition()
            _position.value = moved
            chapterPlayer?.absolutePositionMs = moved.inWholeMilliseconds
        }
        requestImmediateProgressSave()
        if (positionPollingJob?.isActive == true) return
        if (_playbackState.value != PlaybackState.PAUSED) return
        val book = _currentBook.value ?: return
        val player = exoPlayer ?: return
        if (player.mediaItemCount == 0) return
        val position = getCurrentPosition()
        val duration = _duration.value
        latestPausedSeek = book.id to position
        // Once this save lands, a later stop has nothing new to write (#118).
        val spotSave = playedSpot.saveStarting()
        playbackProgressOwner.launchPausedSeekSave(scope, book.id, onLanded = { playedSpot.saveLanded(spotSave) }) {
            syncManager.reportPlaybackPosition(
                itemId = book.id,
                currentTime = position.toDouble(kotlin.time.DurationUnit.SECONDS),
                duration = duration.toDouble(kotlin.time.DurationUnit.SECONDS),
                isFinished = false,
                force = true,
            )
        }
    }

    /**
     * The service is going away: save the playing book's spot, then hand the
     * book back to the progress import, since no player is left to take a
     * server spot for it (#121 review). A Play still asking the server
     * stands down.
     */
    private fun saveProgressBeforeTeardown() {
        pendingResume.cancel()
        val book = _currentBook.value ?: return
        val save = teardownProgressSave(book)
        launchTerminalWork(scope, pendingTerminalOwner, book.id, save, syncManager::releaseActivePlaybackItem)
    }

    private fun teardownProgressSave(book: AudioBook): (suspend () -> Unit)? {
        if (positionPollingJob?.isActive != true) return null
        if (exoPlayer == null) return null
        val position = getCurrentPosition()
        val duration = _duration.value
        return {
            try {
                playbackProgressOwner.report(book.id) {
                    syncManager.reportPlaybackPosition(
                        itemId = book.id,
                        currentTime = position.toDouble(kotlin.time.DurationUnit.SECONDS),
                        duration = duration.toDouble(kotlin.time.DurationUnit.SECONDS),
                        isFinished = false,
                        force = true,
                    )
                }
            } catch (e: Exception) {
                Log.e(TAG, "Teardown progress save failed", e)
            }
        }
    }

    private fun stopPositionPolling() {
        positionPollingJob?.cancel()
        positionPollingJob = null
        progressReportingChannel?.close()
        progressReportingChannel = null
        progressReportingJob?.cancel()
        progressReportingJob = null
    }

    // ─── Chapter Tracking ─────────────────────────────────────────────────

    private fun updateCurrentChapter(position: Duration) {
        if (cachedChapters.isEmpty()) return

        val posSeconds = position.toDouble(kotlin.time.DurationUnit.SECONDS)
        var newIndex = -1
        for (i in cachedChapters.indices) {
            if (posSeconds >= cachedChapters[i].start && posSeconds < cachedChapters[i].end) {
                newIndex = i
                break
            }
        }

        if (newIndex == -1 && posSeconds >= cachedChapters.last().end) {
            newIndex = cachedChapters.lastIndex
        }

        if (newIndex != _currentChapterIndex.value) {
            requestImmediateProgressSave()
            _currentChapterIndex.value = newIndex
            val chapter = if (newIndex >= 0) cachedChapters[newIndex] else null
            _currentChapter.value = chapter
            chapterPlayer?.currentChapter = chapter
            chapterPlayer?.currentChapterIndex = newIndex

            // Force MediaSession to re-read duration/position from the ForwardingPlayer.
            // A no-op seekTo triggers onPositionDiscontinuity, which causes MediaSession
            // to push updated chapter duration and position to Android Auto.
            if (chapter != null) {
                val player = exoPlayer ?: return
                appPositioning { player.seekTo(player.currentMediaItemIndex, player.currentPosition) }
            }
        }
    }

    // ─── Session Sync (12s interval) ──────────────────────────────────────

    private fun startSessionSync() {
        stopSessionSync()
        synchronized(sessionLock) {
            lastSyncTimestamp = System.currentTimeMillis()
        }
        sessionSyncJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                delay(12_000)
                syncProgressNow()
            }
        }
    }

    private fun stopSessionSync() {
        sessionSyncJob?.cancel()
        sessionSyncJob = null
    }

    private suspend fun syncProgressNow() {
        val bookId = _currentBook.value?.id ?: return
        val lifetime = synchronized(sessionLock) {
            PlaybackSyncLifetime(
                bookId = bookId,
                generation = playbackGeneration,
                serverSessionId = currentSession?.id,
                localSessionId = currentLocalSessionId,
                pendingProgressToken = progressRepository.pendingProgressToken(bookId),
            )
        }
        playbackProgressOwner.sync(bookId) {
            if (sessionResultIsCurrent(lifetime.generation, playbackGeneration, bookId, _currentBook.value?.id)) {
                syncProgressNowLocked(lifetime)
            }
        }
    }

    private suspend fun syncProgressNowLocked(lifetime: PlaybackSyncLifetime) {
        val book = _currentBook.value?.takeIf { it.id == lifetime.bookId } ?: return
        val pos = _position.value
        val dur = _duration.value
        val posSec = pos.toDouble(kotlin.time.DurationUnit.SECONDS)
        val durSec = dur.toDouble(kotlin.time.DurationUnit.SECONDS)

        fun lifetimeIsCurrent(): Boolean = synchronized(sessionLock) {
            playbackSyncLifetimeIsCurrent(
                requestedGeneration = lifetime.generation,
                currentGeneration = playbackGeneration,
                requestedBookId = lifetime.bookId,
                currentBookId = _currentBook.value?.id,
                requestedServerSessionId = lifetime.serverSessionId,
                currentServerSessionId = currentSession?.id,
                requestedLocalSessionId = lifetime.localSessionId,
                currentLocalSessionId = currentLocalSessionId,
            )
        }

        // Save to PlaybackProgress table. A server book's spot is queued with
        // it until the server confirms it (the session sync below does), so
        // a killed app never loses listening the server has not got (#118).
        if (!lifetimeIsCurrent()) return
        try {
            val onPersisted: suspend () -> Unit = {
                if (
                    !updateAudioBookProgress(
                        bookId = book.id,
                        positionSeconds = posSec,
                        durationSeconds = durSec,
                        isFinished = false,
                        isCurrent = ::lifetimeIsCurrent,
                    )
                ) throw StaleProgressWriteException()
            }
            if (book.isLocal || settingsManager.currentSettings.appMode != AppMode.AUDIOBOOKSHELF) {
                progressRepository.savePlaybackProgress(
                    audioBookId = book.id,
                    position = pos,
                    isFinished = false,
                    onPersisted = onPersisted,
                )
            } else {
                progressRepository.saveAndQueuePlaybackProgress(
                    itemId = book.id,
                    currentTime = posSec,
                    duration = durSec,
                    onPersisted = onPersisted,
                )
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {}

        if (!lifetimeIsCurrent()) return

        // Local-mode session heartbeat: accumulate listen time on the open local session row.
        // Same elapsed-since-last-tick math as the server path below; uses the shared
        // lastSyncTimestamp so we never double-count when switching between server and local.
        data class LocalSyncTick(
            val sessionId: Long,
            val timeListened: Double,
            val updatedAt: Long,
        )
        val localTick = synchronized(sessionLock) {
            val sessionId = currentLocalSessionId
            if (
                !book.isLocal ||
                playbackGeneration != lifetime.generation ||
                _currentBook.value?.id != lifetime.bookId ||
                sessionId != lifetime.localSessionId ||
                sessionId == null ||
                _playbackState.value !in setOf(PlaybackState.PLAYING, PlaybackState.BUFFERING)
            ) {
                null
            } else {
                val now = System.currentTimeMillis()
                localSessionAccumSec = foldListeningTime(
                    accumulatedSeconds = localSessionAccumSec,
                    lastTimestampMs = lastSyncTimestamp,
                    nowTimestampMs = now,
                    maxElapsedSeconds = localSessionMaxTickSec,
                )
                lastSyncTimestamp = now
                LocalSyncTick(sessionId, localSessionAccumSec, now)
            }
        }
        if (localTick != null) {
            try {
                sessionRepository.updateLocalSession(
                    id = localTick.sessionId,
                    timeListeningSec = localTick.timeListened,
                    currentTimeSec = posSec,
                    updatedAt = localTick.updatedAt,
                )
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Exception) {}
        }

        if (book.isLocal) return

        // A server book playing with no server session open (a download
        // played offline): its listening time goes to the book's offline
        // session, which the offline session sync delivers later (#118).
        val offlineListened = synchronized(sessionLock) {
            if (
                currentSession != null ||
                playbackGeneration != lifetime.generation ||
                _currentBook.value?.id != lifetime.bookId ||
                _playbackState.value !in setOf(PlaybackState.PLAYING, PlaybackState.BUFFERING)
            ) {
                0.0
            } else {
                val now = System.currentTimeMillis()
                foldListeningTime(
                    accumulatedSeconds = 0.0,
                    lastTimestampMs = lastSyncTimestamp,
                    nowTimestampMs = now,
                    maxElapsedSeconds = localSessionMaxTickSec,
                ).also { lastSyncTimestamp = now }
            }
        }
        if (offlineListened > 0.0) {
            try {
                progressRepository.recordOfflineListening(
                    itemId = book.id,
                    displayTitle = book.title,
                    listenedSeconds = offlineListened,
                    currentTime = posSec,
                    duration = durSec,
                )
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Exception) {}
        }

        // Sync to server session. Read currentSession AND advance the
        // listen-time accumulator under the same lock, because recoverStaleSession
        // resets serverListening.observedSeconds/lastSyncTimestamp under this lock. Doing
        // the read-modify-write outside it let a concurrent recovery reset get
        // clobbered (phantom/duplicated listen time on the wrong session). The
        // network call stays outside the lock so it is held only briefly.
        data class ServerSyncTick(val sessionId: String, val timeListened: Double, val listening: ServerSessionListening)
        val tick: ServerSyncTick? = synchronized(sessionLock) {
            val sessionId = currentSession?.id
            if (
                sessionId == null ||
                !heartbeatSessionIsCurrent(
                    requestedGeneration = lifetime.generation,
                    currentGeneration = playbackGeneration,
                    requestedBookId = lifetime.bookId,
                    currentBookId = _currentBook.value?.id,
                    requestedSessionId = lifetime.serverSessionId,
                    currentSessionId = sessionId,
                ) ||
                _playbackState.value !in setOf(PlaybackState.PLAYING, PlaybackState.BUFFERING)
            ) {
                null
            } else {
                val now = System.currentTimeMillis()
                val elapsed = (now - lastSyncTimestamp).coerceAtLeast(0) / 1000.0
                lastSyncTimestamp = now
                serverListening.observedSeconds += elapsed
                ServerSyncTick(sessionId, serverListening.observedSeconds, serverListening)
            }
        }
        if (tick != null) {
            // Set only when the server call itself failed, not when the book
            // stopped or moved on, whose own save carries the time.
            var syncFailed = false
            try {
                tick.listening.deliver(tick.timeListened) { delta ->
                    // This holds the locks a stopped book's final write needs,
                    // and deliver's NonCancellable outlasts any cancellation.
                    // It waits for the server unless the book is stopping (#54).
                    tick.listening.heartbeatSend {
                        try {
                            progressRepository.syncSessionProgressIfCurrent(
                                itemId = book.id,
                                sessionId = tick.sessionId,
                                currentTime = pos.toDouble(kotlin.time.DurationUnit.SECONDS),
                                duration = dur.toDouble(kotlin.time.DurationUnit.SECONDS),
                                timeListened = delta,
                                isCurrent = {
                                    lifetimeIsCurrent() &&
                                        _playbackState.value in setOf(PlaybackState.PLAYING, PlaybackState.BUFFERING)
                                },
                            )
                        } catch (cancellation: CancellationException) {
                            throw cancellation
                        } catch (_: Exception) {
                            false
                        }.also { if (it == false) syncFailed = true }
                    }
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Exception) {}
            // The network is gone with the session open. Its listening goes
            // to disk as offline listening now, so a stop or a killed app
            // that never reaches the server loses none of it (#118).
            if (syncFailed) {
                bankServerListening(
                    listening = tick.listening,
                    cumulativeSeconds = tick.timeListened,
                    bookId = book.id,
                    displayTitle = book.title,
                    currentTime = posSec,
                    duration = durSec,
                    atMs = System.currentTimeMillis(),
                )
            }
        }
    }

    /**
     * Save a server session's listening its syncs could not deliver as
     * offline listening, dated [atMs] (see [ServerSessionListening.bank]).
     */
    private suspend fun bankServerListening(
        listening: ServerSessionListening?,
        cumulativeSeconds: Double,
        bookId: String,
        displayTitle: String?,
        currentTime: Double,
        duration: Double,
        atMs: Long,
    ) {
        if (listening == null) return
        try {
            withTimeoutOrNull(SERVER_LISTENING_BANK_TIMEOUT) {
                listening.bank(cumulativeSeconds) { delta ->
                    progressRepository.recordOfflineListening(
                        itemId = bookId,
                        displayTitle = displayTitle,
                        listenedSeconds = delta,
                        currentTime = currentTime,
                        duration = duration,
                        nowMs = atMs,
                    )
                }
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (e: Exception) {
            Log.w(TAG, "bankServerListening: ${e.message}")
        }
    }

    /** Whether the spot was saved on the phone (and sent, or queued for the server). */
    private suspend fun syncTerminalProgress(snapshot: TerminalPlaybackSnapshot): Boolean {
        var saved = false
        try {
            val sessionId = snapshot.serverSessionId
            if (sessionId == null) {
                progressRepository.savePlaybackProgress(
                    audioBookId = snapshot.bookId,
                    position = snapshot.position,
                    isFinished = snapshot.isFinished,
                    onPersisted = { updateAudioBookProgress(snapshot) },
                )
                saved = true
            } else {
                val synced = try {
                    snapshot.serverListening?.deliver(snapshot.timeListened) { delta ->
                        progressRepository.saveSessionProgressOrEnqueue(
                            itemId = snapshot.bookId,
                            sessionId = sessionId,
                            currentTime = snapshot.position.toDouble(kotlin.time.DurationUnit.SECONDS),
                            isFinished = snapshot.isFinished,
                            duration = snapshot.duration.toDouble(kotlin.time.DurationUnit.SECONDS),
                            timeListened = delta,
                            onPersisted = { updateAudioBookProgress(snapshot) },
                        ).also { saved = true }
                    } ?: true
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (_: Exception) {
                    false
                }
                // The pause's sync did not reach the server: its listening
                // goes to disk as offline listening (#118).
                if (!synced) {
                    bankServerListening(
                        listening = snapshot.serverListening,
                        cumulativeSeconds = snapshot.timeListened,
                        bookId = snapshot.bookId,
                        displayTitle = null,
                        currentTime = snapshot.position.toDouble(kotlin.time.DurationUnit.SECONDS),
                        duration = snapshot.duration.toDouble(kotlin.time.DurationUnit.SECONDS),
                        atMs = snapshot.listenedUntilMs.takeIf { it > 0L } ?: System.currentTimeMillis(),
                    )
                }
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {}
        return saved
    }

    private suspend fun syncTerminalSession(snapshot: TerminalPlaybackSnapshot, budget: TerminalServerBudget) {
        val posSec = snapshot.position.toDouble(kotlin.time.DurationUnit.SECONDS)
        val durSec = snapshot.duration.toDouble(kotlin.time.DurationUnit.SECONDS)
        if (snapshot.serverSessionId != null) {
            val synced = try {
                // The outer call bounds the wait for the delivery lock, which a
                // heartbeat stuck mid request can hold. The inner one bounds the
                // request inside deliver, whose own NonCancellable would
                // otherwise outlast any timeout placed around it.
                budget.call(serverLive = terminalServerLive()) {
                    snapshot.serverListening?.deliver(snapshot.timeListened) { delta ->
                        budget.call(serverLive = true) {
                            progressRepository.syncSessionProgress(
                                itemId = snapshot.bookId,
                                sessionId = snapshot.serverSessionId,
                                currentTime = posSec,
                                duration = durSec,
                                timeListened = delta,
                            )
                        } ?: false
                    } ?: true
                } ?: false
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Exception) {
                false
            }
            // The stop's sync did not reach the server (offline, or out of
            // time): the session's listening goes to disk as offline
            // listening, which the offline session sync delivers (#118).
            if (!synced) {
                bankServerListening(
                    listening = snapshot.serverListening,
                    cumulativeSeconds = snapshot.timeListened,
                    bookId = snapshot.bookId,
                    displayTitle = null,
                    currentTime = posSec,
                    duration = durSec,
                    atMs = snapshot.listenedUntilMs.takeIf { it > 0L } ?: System.currentTimeMillis(),
                )
            }
        }
    }

    private suspend fun updateAudioBookProgress(snapshot: TerminalPlaybackSnapshot): Boolean =
        updateAudioBookProgress(
            bookId = snapshot.bookId,
            positionSeconds = snapshot.position.toDouble(kotlin.time.DurationUnit.SECONDS),
            durationSeconds = snapshot.duration.toDouble(kotlin.time.DurationUnit.SECONDS),
            isFinished = snapshot.isFinished,
        )

    private suspend fun updateAudioBookProgress(
        bookId: String,
        positionSeconds: Double,
        durationSeconds: Double,
        isFinished: Boolean,
        isCurrent: () -> Boolean = { true },
    ): Boolean =
        readAndWriteShelfProgressIfCurrent(
            isCurrent = isCurrent,
            read = { audioBookDao.getById(bookId)?.progress ?: 0.0 },
            write = { existingProgress ->
                audioBookDao.updateProgress(
                    id = bookId,
                    currentTimeSeconds = positionSeconds,
                    progress = shelfProgress(
                        currentTime = positionSeconds,
                        duration = durationSeconds,
                        isFinished = isFinished,
                        existingProgress = existingProgress,
                    ),
                    isFinished = if (isFinished) 1 else 0,
                )
            },
        )

    /**
     * The offline listening of a pause whose save did not run, dated when
     * the pause happened. Listening recorded since then is not moved back.
     */
    private suspend fun recordPauseOfflineListening(snapshot: PlaybackProgressSnapshot) {
        if (snapshot.offlineTimeListened <= 0.0) return
        try {
            progressRepository.recordOfflineListening(
                itemId = snapshot.bookId,
                displayTitle = null,
                listenedSeconds = snapshot.offlineTimeListened,
                currentTime = snapshot.position.toDouble(kotlin.time.DurationUnit.SECONDS),
                duration = snapshot.duration.toDouble(kotlin.time.DurationUnit.SECONDS),
                nowMs = snapshot.capturedAtMs,
            )
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (e: Exception) {
            Log.w(TAG, "recordPauseOfflineListening: ${e.message}")
        }
    }

    /**
     * A pause's save. Whether its spot landed: saved on the phone, and sent
     * or queued for the server.
     */
    private suspend fun syncPlaybackProgress(snapshot: PlaybackProgressSnapshot): Boolean {
        var landed = false
        // Same rule as a seek's save, so a pause save carrying a position at
        // the very end keeps the book finished instead of undoing it.
        val finished = positionCountsAsFinished(
            currentTimeSec = snapshot.position.toDouble(kotlin.time.DurationUnit.SECONDS),
            durationSec = snapshot.duration.toDouble(kotlin.time.DurationUnit.SECONDS),
        )
        val terminal = terminalPlaybackSnapshot(
            bookId = snapshot.bookId,
            position = snapshot.position,
            duration = snapshot.duration,
            isFinished = finished,
            serverSessionId = snapshot.serverSessionId,
            timeListened = snapshot.serverTimeListened,
            serverListening = snapshot.serverListening,
            listenedUntilMs = snapshot.capturedAtMs,
        )
        val posSec = snapshot.position.toDouble(kotlin.time.DurationUnit.SECONDS)
        val writePlan = playbackProgressWritePlan(
            isLocal = snapshot.isLocal,
            hasServerSession = snapshot.serverSessionId != null,
        )
        if (writePlan.useAtomicDelivery) {
            try {
                progressRepository.savePushOrEnqueueProgress(
                    itemId = snapshot.bookId,
                    currentTime = posSec,
                    isFinished = finished,
                    duration = snapshot.duration.toDouble(kotlin.time.DurationUnit.SECONDS),
                    pushToServer = false,
                    onPersisted = {
                        if (writePlan.updateAudioBook) updateAudioBookProgress(terminal)
                    },
                )
                landed = true
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Exception) {}
        } else if (writePlan.useTerminalPath) {
            landed = progressRepository.withTerminalProgressOwnership(terminal.bookId) {
                syncTerminalProgress(terminal)
            }
        }

        if (snapshot.offlineTimeListened > 0.0) {
            try {
                progressRepository.recordOfflineListening(
                    itemId = snapshot.bookId,
                    displayTitle = null,
                    listenedSeconds = snapshot.offlineTimeListened,
                    currentTime = posSec,
                    duration = snapshot.duration.toDouble(kotlin.time.DurationUnit.SECONDS),
                )
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Exception) {
                // The listening is not saved, so the pause has not landed.
                landed = false
            }
        }

        if (snapshot.localSessionId != null) {
            try {
                sessionRepository.updateLocalSession(
                    id = snapshot.localSessionId,
                    timeListeningSec = snapshot.localTimeListened,
                    currentTimeSec = posSec,
                )
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Exception) {}
        }
        return landed
    }

    private fun terminalServerLive(): Boolean = terminalProgressPushAllowed(
        isOnline = connectivityMonitor.isOnline.value,
        connectionStatus = connectivityMonitor.connectionStatus.value,
    )

    private suspend fun closeSession(
        sessionId: String?,
        listening: ServerSessionListening? = null,
        terminalBudget: TerminalServerBudget? = null,
    ) {
        if (sessionId == null) return
        // A stopped book's close holds up the next load, so it draws on the
        // terminal sequence's deadline, including the wait for the delivery
        // lock. A skipped or timed out close leaves the server session open
        // until the server expires it; local state is cleared below either way.
        val closeRemote: suspend () -> Unit = {
            if (terminalBudget != null) terminalBudget.call(terminalServerLive()) { apiService.closeSession(sessionId) }
            else apiService.closeSession(sessionId)
        }
        try {
            when {
                listening == null -> closeRemote()
                terminalBudget != null -> terminalBudget.call(serverLive = true) { listening.close(closeRemote) }
                else -> closeLeftoverSession(listening, closeRemote)
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {}
        synchronized(sessionLock) {
            if (currentSession?.id == sessionId) {
                currentSession = null
                _currentBook.value?.id?.let(progressRepository::invalidatePendingProgressLifetime)
            }
        }
    }

    // ─── Server Spot (#118) ───────────────────────────────────────────────

    // Runs while the player moves to a server spot, so the seeks it makes
    // are not saved and queued as this phone's own listening.
    private val serverSpotMove = ServerSpotMove()

    /**
     * Move the loaded book to the server's spot, if it is sitting still (see
     * [loadedBookTakesServerSpot]). Main thread. The server already holds the
     * spot, so it is saved here and not sent anywhere.
     */
    private suspend fun adoptServerSpot(spot: ServerSpot) {
        val book = _currentBook.value ?: return
        val player = exoPlayer ?: return
        val end = bookEndLength(book.duration, calculateTotalDuration(book))
        val target = if (spot.progress.isFinished && end > Duration.ZERO) end else spot.positionSeconds.seconds
        if (
            !loadedBookTakesServerSpot(
                spotBookId = spot.itemId,
                currentBookId = book.id,
                bookLoading = stagedLoad.book.value != null,
                playbackState = _playbackState.value,
                hasMedia = player.mediaItemCount > 0,
                shownPosition = _position.value,
                savedPosition = spot.savedPositionSeconds?.seconds,
                target = target,
            )
        ) return
        Log.d(TAG, "adoptServerSpot: ${book.id} ${_position.value} -> $target")
        val placement = loadPlacement(
            resolved = target,
            bookDuration = end,
            autoPlay = false,
            shownEnd = calculateTotalDuration(book),
        )
        // A pause or seek save still waiting would put the old spot back.
        playbackProgressOwner.invalidateSnapshotPositions(book.id)
        latestPausedSeek = null
        // The spot came from listening elsewhere, so no resume rewind from it.
        pausedAtTimestamp = null
        // The chapter update moves too: a new chapter makes a no-op seek for
        // Android Auto, which must not save the server's spot as new.
        serverSpotMove.run {
            seekToPosition(placement.playerStart)
            setParkedAtEnd(placement.parkedAtEnd)
            parkedEndLength = end
            _position.value = placement.shownPosition
            chapterPlayer?.absolutePositionMs = placement.shownPosition.inWholeMilliseconds
            updateCurrentChapter(placement.shownPosition)
        }
        // The server holds this spot. Nothing new until the book plays.
        playedSpot.bookPlaced()
        val finished = placement.parkedAtEnd
        try {
            playbackProgressOwner.report(book.id) {
                progressRepository.savePlaybackProgress(
                    audioBookId = book.id,
                    position = target,
                    isFinished = finished,
                    onPersisted = {
                        updateAudioBookProgress(
                            bookId = book.id,
                            positionSeconds = target.toDouble(kotlin.time.DurationUnit.SECONDS),
                            durationSeconds = book.duration.toDouble(kotlin.time.DurationUnit.SECONDS),
                            isFinished = finished,
                        )
                    },
                )
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (e: Exception) {
            Log.w(TAG, "adoptServerSpot: save failed: ${e.message}")
        }
    }

    // ─── Foreground Recovery (stale session after sleep) ──────────────────

    init {
        // When the app returns from background, check if the playback session is stale
        scope.launch {
            connectivityMonitor.appResumedFromBackground.collect {
                recoverIfSessionStale()
            }
        }
        // The flush leaves the book playing on a server session to that
        // session (#118).
        syncManager.liveSessionItemId = {
            synchronized(sessionLock) {
                _currentBook.value?.id?.takeIf {
                    currentSession != null &&
                        _playbackState.value in setOf(PlaybackState.PLAYING, PlaybackState.BUFFERING)
                }
            }
        }
        // The server's spot for the loaded book, found by an import or a
        // flush. A paused book takes it (#118).
        scope.launch {
            syncManager.serverSpotForLoadedBook.collect { spot ->
                adoptServerSpot(spot)
            }
        }
        // A deleted download must not leave the player holding its files (#89).
        scope.launch {
            downloadManagerLazy.get().downloadRemoved.collect { bookId ->
                onDownloadRemoved(bookId)
            }
        }
    }

    /**
     * The book keeps its place in the mini player but lets go of the deleted
     * files. Play then reloads it: it streams when the server is reachable, or
     * shows the usual offline message. It never switches to streaming by itself,
     * since that could spend mobile data unasked.
     */
    private suspend fun onDownloadRemoved(bookId: String) {
        // A load can be under way without having set its book or loading state
        // yet, so it is cancelled by the book it is loading, not by what the
        // player shows.
        val current = _currentBook.value
        when (planDownloadRemoval(playbackLoadOwner, stagedLoad, current, bookId)) {
            DownloadRemovalAction.NONE -> return
            DownloadRemovalAction.STOP_LOAD_AND_UNLOAD -> {
                cancelPlaybackLoad(playbackLoadOwner, stagedLoad)
                finishPlayback(PlaybackTermination.STOP)
            }
            DownloadRemovalAction.UNLOAD -> finishPlayback(PlaybackTermination.STOP)
            // The retained book has no media left while another book loads,
            // and stopping would release the player under that load.
            DownloadRemovalAction.REFRESH_ONLY -> Unit
        }
        if (current == null) return
        val fresh = withContext(Dispatchers.IO) { audioBookRepository.getById(bookId) }
        // Another book may have taken the player while the row was read.
        if (_currentBook.value?.id != bookId) return
        _currentBook.value = fresh ?: current.copy(isDownloaded = false, localPath = null, localCoverPath = null)
        _isLocalFile.value = false
    }

    /**
     * Called when the app returns to the foreground after sleep/background.
     * Tests whether the server-side playback session is still alive.
     * If stale (server returns error), transparently creates a new session
     * so the 12s heartbeat and progress sync keep working.
     */
    private fun recoverIfSessionStale() {
        val book = _currentBook.value ?: return
        if (_playbackState.value !in setOf(PlaybackState.PLAYING, PlaybackState.BUFFERING)) return
        val requestedGeneration = playbackGeneration
        val probe = synchronized(sessionLock) {
            val session = currentSession ?: return
            staleSessionProbe(
                requestedGeneration = requestedGeneration,
                bookId = book.id,
                sessionId = session.id,
                position = _position.value,
                duration = _duration.value,
            )
        }

        scope.launch(Dispatchers.IO) {
            val probeIsCurrent = synchronized(sessionLock) {
                sessionResultIsCurrent(
                    probe.requestedGeneration,
                    playbackGeneration,
                    probe.bookId,
                    _currentBook.value?.id,
                ) &&
                    currentSession?.id == probe.sessionId &&
                    _playbackState.value in setOf(PlaybackState.PLAYING, PlaybackState.BUFFERING)
            }
            if (!probeIsCurrent) return@launch

            Log.d(TAG, "recoverIfSessionStale: testing session ${probe.sessionId} for '${book.title}'")

            try {
                val success = progressRepository.syncSessionProgressIfCurrent(
                    itemId = probe.bookId,
                    sessionId = probe.sessionId,
                    currentTime = probe.position.toDouble(kotlin.time.DurationUnit.SECONDS),
                    duration = probe.duration.toDouble(kotlin.time.DurationUnit.SECONDS),
                    isCurrent = {
                        synchronized(sessionLock) {
                            sessionResultIsCurrent(
                                probe.requestedGeneration,
                                playbackGeneration,
                                probe.bookId,
                                _currentBook.value?.id,
                            ) &&
                                currentSession?.id == probe.sessionId &&
                                _playbackState.value in setOf(PlaybackState.PLAYING, PlaybackState.BUFFERING)
                        }
                    },
                ) ?: return@launch
                if (success) {
                    Log.d(TAG, "recoverIfSessionStale: session still valid")
                } else {
                    Log.w(TAG, "recoverIfSessionStale: session stale, recovering...")
                    recoverStaleSession(book, probe.sessionId, probe.requestedGeneration)
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (e: Exception) {
                Log.w(TAG, "recoverIfSessionStale: sync failed (${e.message}), recovering...")
                recoverStaleSession(book, probe.sessionId, probe.requestedGeneration)
            }
        }
    }

    /**
     * Replace a dead server session with a fresh one.
     * If the server is still unreachable, clear the session so progress
     * falls back to the offline queue (SyncManager / PendingProgress).
     */
    private suspend fun recoverStaleSession(
        book: AudioBook,
        staleSessionId: String,
        requestedGeneration: Long,
    ) {
        try {
            val newSession = apiService.startPlaybackSession(book.id)
            if (newSession != null) {
                val accepted = synchronized(sessionLock) {
                    if (
                        sessionResultIsCurrent(requestedGeneration, playbackGeneration, book.id, _currentBook.value?.id) &&
                        currentSession?.id == staleSessionId &&
                        _playbackState.value in setOf(PlaybackState.PLAYING, PlaybackState.BUFFERING)
                    ) {
                        currentSession = newSession
                        progressRepository.invalidatePendingProgressLifetime(book.id)
                        serverListening = ServerSessionListening()
                        lastSyncTimestamp = System.currentTimeMillis()
                        true
                    } else {
                        false
                    }
                }
                if (!accepted) {
                    try {
                        apiService.closeSession(newSession.id)
                    } catch (cancellation: CancellationException) {
                        throw cancellation
                    } catch (_: Exception) {}
                    return
                }
                Log.d(TAG, "recoverStaleSession: OK newSessionId=${newSession.id}")
            } else {
                Log.w(TAG, "recoverStaleSession: server returned null — falling back to offline queue")
                synchronized(sessionLock) {
                    if (
                        sessionResultIsCurrent(requestedGeneration, playbackGeneration, book.id, _currentBook.value?.id) &&
                        currentSession?.id == staleSessionId
                    ) {
                        currentSession = null
                        progressRepository.invalidatePendingProgressLifetime(book.id)
                    }
                }
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (e: Exception) {
            Log.e(TAG, "recoverStaleSession: failed (${e.message}) — falling back to offline queue")
            synchronized(sessionLock) {
                if (
                    sessionResultIsCurrent(requestedGeneration, playbackGeneration, book.id, _currentBook.value?.id) &&
                    currentSession?.id == staleSessionId
                ) {
                    currentSession = null
                    progressRepository.invalidatePendingProgressLifetime(book.id)
                }
            }
        }
    }

    // ─── Cleanup ──────────────────────────────────────────────────────────

    /** Soft-stop: clear content but keep player and session alive for Android Auto browsing. */
    private fun releasePlayer() {
        Log.d(TAG, "releasePlayer: soft-stop (keeping session alive)")
        chapterPlayer?.currentChapter = null
        chapterPlayer?.absolutePositionMs = 0L
        releaseEqualizer()
        releaseLoudnessEnhancer()
        exoPlayer?.stop()
        exoPlayer?.clearMediaItems()
    }

    /** Full teardown: release player, session, and all resources. Called on service destroy. */
    fun releaseAll() {
        Log.d(TAG, "releaseAll: full teardown starting (sessionInit=$sessionInitialized)")
        saveProgressBeforeTeardown()
        stopPositionPolling()
        stopSessionSync()
        val session = mediaSession
        if (session != null) {
            // Guard removeSession — it throws if the session was already removed
            // (e.g. during service onDestroy when Media3 cleans up internally)
            try {
                playbackService?.removeSession(session)
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "releaseAll: session already removed: ${e.message}")
            }
            session.release()
            mediaSession = null
        }
        chapterPlayer = null
        releaseEqualizer()
        releaseLoudnessEnhancer()
        exoPlayer?.let { player ->
            player.stop()
            player.release()
        }
        exoPlayer = null
        sessionInitialized = false
        stopPlaybackService()
        Log.d(TAG, "releaseAll: complete")
    }

    // ─── Media Metadata ───────────────────────────────────────────────────────

    private data class BuiltMediaMetadata(
        val metadata: MediaMetadata,
        // True when no local cover was available to embed synchronously, so a
        // remote fetch is needed after this book starts playing.
        val needsRemoteArtwork: Boolean,
    )

    // The last few now playing covers fetched from the server, so going back
    // to a book embeds its art at once instead of downloading it again (#1).
    private val nowPlayingArtworkCache = NowPlayingArtworkCache()

    /**
     * Drops the now playing covers. For a sign out, server or library switch
     * and real memory pressure (see PlaybackService).
     */
    fun clearArtworkCache() {
        nowPlayingArtworkCache.clear()
    }

    /**
     * Never sets artworkUri. Android Auto's MediaDataLoader rejects cleartext
     * http outright, and even https can't carry the Authorization header a
     * token-protected server needs — so a server URL there is deterministically
     * dead and the fallback path it forces is exactly the stale/delayed-cover
     * symptom from issue #89. Every surface gets embedded artworkData bytes
     * instead, fetched through the app's own authenticated client.
     *
     * Only does a fast local-disk read here (downloaded-book cover, or a
     * scanned local book's loose/embedded cover file). A remote cover is
     * fetched asynchronously by the caller via [scheduleRemoteArtworkFetch] so
     * a slow network never delays playback start.
     */
    private suspend fun buildMediaMetadata(book: AudioBook): BuiltMediaMetadata {
        val builder = MediaMetadata.Builder()
            .setTitle(book.title)
            .setArtist(book.author)
            .setAlbumTitle(book.title)
            .setDisplayTitle(book.title)
            .setSubtitle(book.author)

        var needsRemoteArtwork = false
        if (!book.effectiveCoverPath.isNullOrEmpty()) {
            // Off Main: this is a synchronous disk/ContentResolver read, and
            // loadAudioBookOwned runs on Main (ExoPlayer requirement).
            val localArtwork = withContext(Dispatchers.IO) { loadLocalArtworkBytes(book) }
            // A server cover fetched earlier for this book and version.
            val artwork = localArtwork ?: nowPlayingArtworkCache.get(book.id, book.coverPath)
            if (artwork != null) {
                builder.setArtworkData(artwork, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
            } else {
                needsRemoteArtwork = true
            }
        }

        return BuiltMediaMetadata(builder.build(), needsRemoteArtwork)
    }

    /**
     * Cover bytes from a local file:// (downloaded ABS cover) or content://
     * (scanned local-library cover) source. Never touches the network.
     * Returns null on any failure or if the cover isn't local — artwork is
     * optional, and a null result here just means the caller falls back to a
     * remote fetch.
     */
    private fun loadLocalArtworkBytes(book: AudioBook): ByteArray? {
        val source = book.localCoverPath ?: book.coverPath ?: return null
        val uri = runCatching { Uri.parse(source) }.getOrNull() ?: return null
        // A factory, not an already-open stream: ArtworkCodec may need to
        // re-open on a rare bounds-mark overrun (see its kdoc).
        val opener: (() -> java.io.InputStream)? = when (uri.scheme?.lowercase()) {
            "file" -> uri.path?.let(::File)?.takeIf { it.exists() }?.let { file -> { file.inputStream() } }
            "content" -> {
                { context.contentResolver.openInputStream(uri) ?: throw java.io.IOException("openInputStream returned null for $uri") }
            }
            else -> null
        }
        opener ?: return null
        return try {
            ArtworkCodec.decodeAndCompress(
                opener,
                ARTWORK_MAX_DIMENSION,
                ARTWORK_MAX_EMBED_BYTES,
                ARTWORK_MIN_JPEG_QUALITY,
            )
        } catch (e: Exception) {
            Log.w(TAG, "loadLocalArtworkBytes: read failed bookId=${book.id}: ${e.message}")
            null
        }
    }

    /**
     * Fetches the remote cover through the authenticated OkHttp client,
     * downscales, and compresses. Runs entirely off the calling coroutine's
     * caller — must be launched on Dispatchers.IO. Returns null on any
     * failure; artwork is always optional.
     */
    private fun fetchRemoteArtworkBytes(book: AudioBook): ByteArray? {
        // http(s) only, at the 512 pixel embed size: a local file:// or
        // content:// cover never becomes a network request, and the server
        // never sends its multi MB original only for it to be shrunk here.
        val remoteCoverUrl = nowPlayingRemoteArtworkUrl(book.coverPath) ?: return null
        // A factory rather than a single execute(): ArtworkCodec may need to
        // re-issue the request on a rare bounds-mark overrun (see its kdoc).
        // Each call opens its own response/body, closed by BoundedInputStream
        // delegating close() through to the underlying byte stream.
        val opener = {
            val request = Request.Builder().url(remoteCoverUrl).build()
            val response = okHttpClient.newCall(request).execute()
            if (!response.isSuccessful) {
                val code = response.code
                response.close()
                throw java.io.IOException("http $code")
            }
            val body = response.body
            if (body == null) {
                response.close()
                throw java.io.IOException("empty body")
            }
            val contentLength = body.contentLength()
            if (contentLength > ARTWORK_MAX_DOWNLOAD_BYTES) {
                response.close()
                throw java.io.IOException("content length $contentLength exceeds cap $ARTWORK_MAX_DOWNLOAD_BYTES")
            }
            // Wrap in BoundedInputStream to enforce the byte cap even when
            // Content-Length is unknown (-1) e.g. chunked transfer encoding.
            BoundedInputStream(body.byteStream(), ARTWORK_MAX_DOWNLOAD_BYTES)
        }
        return try {
            ArtworkCodec.decodeAndCompress(
                opener,
                ARTWORK_MAX_DIMENSION,
                ARTWORK_MAX_EMBED_BYTES,
                ARTWORK_MIN_JPEG_QUALITY,
            )
        } catch (e: Exception) {
            Log.w(TAG, "fetchRemoteArtworkBytes: download failed bookId=${book.id}: ${e.message}")
            null
        }
    }

    /**
     * Kicks off an async fetch of [book]'s remote cover, then republishes it
     * onto every current MediaItem once it lands. Guarded by [shouldRepublishArtwork]
     * so a fetch that outlives the book it was started for (the user switched
     * books mid-download) never paints the wrong cover — that race is exactly
     * the "Auto keeps the previous book's cover" symptom from issue #89.
     */
    private fun scheduleRemoteArtworkFetch(book: AudioBook) {
        scope.launch(Dispatchers.IO) {
            val artworkBytes = try {
                fetchRemoteArtworkBytes(book)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (e: Exception) {
                Log.w(TAG, "scheduleRemoteArtworkFetch: failed bookId=${book.id}: ${e.message}")
                null
            } ?: return@launch
            nowPlayingArtworkCache.put(book.id, book.coverPath, artworkBytes)
            withContext(Dispatchers.Main) {
                republishArtwork(book.id, artworkBytes)
            }
        }
    }

    /**
     * Replaces the metadata of every current MediaItem with one carrying
     * [artworkBytes], without disrupting playback: Player.replaceMediaItem(s)
     * keeps the existing period/position when the underlying media (URI)
     * hasn't changed, only the metadata has. Must run on the Main thread.
     */
    private fun republishArtwork(bookId: String, artworkBytes: ByteArray?) {
        val player = exoPlayer ?: return
        val itemCount = player.mediaItemCount
        if (!shouldRepublishArtwork(_currentBook.value?.id, bookId, itemCount)) return
        val updatedItems = (0 until itemCount).map { index ->
            val item = player.getMediaItemAt(index)
            // Null clears the old art (Use the original cover with no folder art).
            val updatedMetadata = item.mediaMetadata.buildUpon()
                .setArtworkData(artworkBytes, if (artworkBytes == null) null else MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                .build()
            item.buildUpon().setMediaMetadata(updatedMetadata).build()
        }
        player.replaceMediaItems(0, itemCount, updatedItems)
        Log.d(TAG, "republishArtwork: applied late-arriving cover bookId=$bookId tracks=$itemCount")
    }

    /**
     * A local book's cover changed (Find a cover, or Use the original cover). When it is
     * the book in the player, the mini player, full player, notification, lock screen and
     * Android Auto all show the new cover at once, with no restart and no jump in
     * position. Only the cover fields of the held book change, so nothing else the player
     * holds in memory is replaced by the row. A book that is only staged (still loading)
     * is left alone: its load reads the row after the pick, or publishes the old cover
     * once, which the next play fixes.
     */
    suspend fun onCoverChanged(bookId: String) {
        if (_currentBook.value?.id != bookId) return
        val fresh = withContext(Dispatchers.IO) { audioBookRepository.getById(bookId) } ?: return
        val current = _currentBook.value
        // Another book may have taken the player while the row was read.
        if (current?.id != bookId) return
        val updated = current.copy(coverPath = fresh.coverPath, localCoverPath = fresh.localCoverPath)
        _currentBook.value = updated
        val bytes = withContext(Dispatchers.IO) { loadLocalArtworkBytes(updated) }
        withContext(Dispatchers.Main) { republishArtwork(bookId, bytes) }
    }

    // ─── MediaSession / Playback Service Management ─────────────────────────

    private fun createSessionPendingIntent(): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(
            context, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    /**
     * Connect to PlaybackService via MediaController.
     * This is the correct Media3 pattern: when a MediaController connects to a
     * MediaSessionService, Media3 automatically starts the service, calls
     * startForeground(), and manages the entire foreground service lifecycle.
     *
     * The old approach (startForegroundService + manual intent) crashed with
     * ForegroundServiceDidNotStartInTimeException because onGetSession() could
     * return null if the MediaSession wasn't ready yet, preventing Media3 from
     * calling startForeground().
     */
    private fun startPlaybackService() {
        try {
            if (retainPlaybackConnection(
                    mediaController,
                    mediaControllerFuture,
                    isConnected = { it.isConnected },
                    adopt = { mediaController = it },
                )) return
            // A completed failed connection can be retried. An existing live
            // connection must survive book replacement and repeated play calls.
            mediaController?.release()
            mediaController = null
            mediaControllerFuture?.cancel(true)
            mediaControllerFuture = null

            val sessionToken = SessionToken(context, android.content.ComponentName(context, PlaybackService::class.java))
            val controllerFuture = MediaController.Builder(context, sessionToken).buildAsync()
            mediaControllerFuture = controllerFuture
            controllerFuture.addListener({
                try {
                    // Ignore stale async completions from previous attempts.
                    if (mediaControllerFuture !== controllerFuture) {
                        runCatching { controllerFuture.get().release() }
                        return@addListener
                    }

                    mediaController = controllerFuture.get()
                    Log.d(TAG, "MediaController connected to PlaybackService")
                } catch (e: Exception) {
                    if (mediaControllerFuture === controllerFuture) mediaControllerFuture = null
                    Log.e(TAG, "Failed to connect MediaController: ${e.message}", e)
                }
            }, context.mainExecutor)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start PlaybackService: ${e.message}", e)
        }
    }

    /**
     * Release the app-side MediaController and let Media3 own the foreground-service
     * lifecycle. We deliberately do NOT call context.stopService() here: PlaybackService
     * is a MediaLibraryService that manages its own FGS state, and hand-rolling
     * stopService races that teardown (ForegroundServiceDidNotStartInTimeException on
     * Android 12+ if a controller reconnects mid-teardown). Once the player is stopped
     * (every caller stops it first), Media3 leaves the foreground on its own while
     * keeping the session alive for Android Auto browsing; releaseAll() releases the
     * session, which is what actually stops the service on real teardown.
     */
    private fun stopPlaybackService() {
        try {
            mediaController?.release()
            mediaController = null
            mediaControllerFuture?.cancel(true)
            mediaControllerFuture = null
            Log.d(TAG, "Released media controller; Media3 owns FGS teardown")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to release media controller: ${e.message}", e)
        }
    }
}

internal data class PlaybackProgressWritePlan(
    val useAtomicDelivery: Boolean,
    val updateAudioBook: Boolean,
    val useTerminalPath: Boolean,
)

internal fun playbackProgressWritePlan(
    isLocal: Boolean,
    hasServerSession: Boolean,
): PlaybackProgressWritePlan = if (!isLocal && !hasServerSession) {
    PlaybackProgressWritePlan(
        useAtomicDelivery = true,
        updateAudioBook = true,
        useTerminalPath = false,
    )
} else {
    PlaybackProgressWritePlan(
        useAtomicDelivery = false,
        updateAudioBook = true,
        useTerminalPath = true,
    )
}

// ─── Events ───────────────────────────────────────────────────────────────

sealed class PlaybackEvent {
    data class BookLoaded(val book: AudioBook) : PlaybackEvent()
    data class TrackChanged(val index: Int) : PlaybackEvent()
    data class Error(val message: String) : PlaybackEvent()
    data object BookFinished : PlaybackEvent()
    /** Play found the book finished on another device and left it parked at its end. */
    data object FinishedElsewhere : PlaybackEvent()
}
