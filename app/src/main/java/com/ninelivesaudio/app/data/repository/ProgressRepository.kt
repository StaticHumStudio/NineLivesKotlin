package com.ninelivesaudio.app.data.repository

import android.os.SystemClock
import android.util.Log
import androidx.room.withTransaction
import com.ninelivesaudio.app.data.local.AppDatabase
import com.ninelivesaudio.app.data.local.dao.AudioBookDao
import com.ninelivesaudio.app.data.local.dao.OfflineListeningSessionDao
import com.ninelivesaudio.app.data.local.dao.ServerProgressRecordDao
import com.ninelivesaudio.app.data.local.entity.BookProgressState
import com.ninelivesaudio.app.data.local.entity.ServerProgressRecordEntity
import com.ninelivesaudio.app.data.local.dao.PendingProgressDao
import com.ninelivesaudio.app.data.local.dao.PlaybackProgressDao
import com.ninelivesaudio.app.data.local.entity.OfflineListeningSessionEntity
import com.ninelivesaudio.app.data.local.entity.PendingProgressEntity
import com.ninelivesaudio.app.data.local.entity.PlaybackProgressEntity
import com.ninelivesaudio.app.data.remote.ApiService
import com.ninelivesaudio.app.data.remote.LocalSessionSync
import com.ninelivesaudio.app.data.remote.ProgressAccountScope
import com.ninelivesaudio.app.data.remote.ServerClock
import com.ninelivesaudio.app.data.remote.serverTimeShiftMs
import com.ninelivesaudio.app.data.remote.ServerProgressRead
import com.ninelivesaudio.app.data.remote.dto.ApiLocalSession
import com.ninelivesaudio.app.domain.model.UserProgress
import com.ninelivesaudio.app.domain.util.toEpochMillis
import com.ninelivesaudio.app.domain.util.toIso8601
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

internal class PendingProgressQueueOwner {
    private val mutex = Mutex()
    private val ownerLock = Any()
    private val itemMutexes = mutableMapOf<String, Mutex>()
    private val itemGenerations = mutableMapOf<String, Long>()
    private val rowTokens = mutableMapOf<Long, Token>()
    private val activeTransitionMutex = Mutex()
    private var activeItemId: String? = null
    private val terminalImportLeases = mutableMapOf<String, Int>()
    private val importGenerations = mutableMapOf<String, Long>()

    data class Token(val itemId: String, val generation: Long)
    data class ImportToken(val generations: Map<String, Long>)

    private fun itemMutex(itemId: String): Mutex = synchronized(ownerLock) {
        itemMutexes.getOrPut(itemId, ::Mutex)
    }

    suspend fun <T> withLock(block: suspend () -> T): T =
        mutex.withLock { block() }

    suspend fun <T> withItemLock(itemId: String, block: suspend () -> T): T =
        itemMutex(itemId).withLock { block() }

    suspend fun <T> withItemLockIfCurrent(
        itemId: String,
        isCurrent: () -> Boolean,
        block: suspend () -> T,
    ): T? = itemMutex(itemId).withLock {
        if (isCurrent()) block() else null
    }

    suspend fun <T> withItemLockIfInactive(itemId: String, block: suspend () -> T): T? =
        itemMutex(itemId).withLock {
            if (itemIsInactiveLocked(itemId)) block() else null
        }

    /**
     * Whether nothing plays or stops [itemId] right now, so server progress
     * may land on it. Call it while holding the book's item lock, which a
     * book needs to become active, so the answer cannot flip to active
     * underneath the caller.
     */
    fun itemIsInactiveLocked(itemId: String): Boolean = synchronized(ownerLock) {
        activeItemId != itemId && (terminalImportLeases[itemId] ?: 0) == 0
    }

    suspend fun <T> withTerminalImportLease(itemId: String, block: suspend () -> T): T {
        synchronized(ownerLock) {
            terminalImportLeases[itemId] = (terminalImportLeases[itemId] ?: 0) + 1
        }
        return try {
            block()
        } finally {
            synchronized(ownerLock) {
                val remaining = (terminalImportLeases[itemId] ?: 1) - 1
                if (remaining == 0) terminalImportLeases.remove(itemId)
                else terminalImportLeases[itemId] = remaining
            }
        }
    }

    suspend fun setActiveItem(
        itemId: String?,
        isCurrent: () -> Boolean = { true },
    ): Boolean = activeTransitionMutex.withLock {
        if (!isCurrent()) return@withLock false
        if (itemId == null) {
            publishActiveItem(null)
            true
        } else {
            itemMutex(itemId).withLock {
                if (!isCurrent()) {
                    false
                } else {
                    publishActiveItem(itemId)
                    true
                }
            }
        }
    }

    suspend fun clearActiveItemIf(itemId: String): Boolean = activeTransitionMutex.withLock {
        itemMutex(itemId).withLock {
            if (synchronized(ownerLock) { activeItemId != itemId }) {
                false
            } else {
                publishActiveItem(null)
                true
            }
        }
    }

    private fun publishActiveItem(itemId: String?) = synchronized(ownerLock) {
        val previous = activeItemId
        activeItemId = itemId
        listOfNotNull(previous, itemId).distinct().forEach(::incrementImportGeneration)
    }

    fun importToken(): ImportToken = synchronized(ownerLock) {
        ImportToken(importGenerations.toMap())
    }

    fun importTokenIsCurrent(itemId: String, token: ImportToken): Boolean =
        synchronized(ownerLock) {
            (token.generations[itemId] ?: 0L) == (importGenerations[itemId] ?: 0L)
        }

    fun localWriteOccurred(itemId: String) {
        synchronized(ownerLock) { incrementImportGeneration(itemId) }
    }

    private fun incrementImportGeneration(itemId: String) {
        importGenerations[itemId] = (importGenerations[itemId] ?: 0L) + 1L
    }

    fun token(itemId: String): Token = synchronized(ownerLock) {
        Token(itemId, itemGenerations[itemId] ?: 0L)
    }

    fun invalidate(itemId: String) {
        synchronized(ownerLock) {
            itemGenerations[itemId] = (itemGenerations[itemId] ?: 0L) + 1L
        }
    }

    fun trackRow(rowId: Long, token: Token) {
        synchronized(ownerLock) { rowTokens[rowId] = token }
    }

    fun rowIsCurrent(rowId: Long): Boolean = synchronized(ownerLock) {
        val token = rowTokens[rowId] ?: return@synchronized true
        token.generation == (itemGenerations[token.itemId] ?: 0L)
    }

    fun forgetRows(rowIds: Collection<Long>) {
        synchronized(ownerLock) { rowIds.forEach(rowTokens::remove) }
    }

    fun forgetItemRows(itemId: String) {
        synchronized(ownerLock) {
            rowTokens.entries.removeAll { (_, token) -> token.itemId == itemId }
        }
    }
}

internal suspend fun insertOwnedPendingProgress(
    enqueue: suspend () -> Long,
    isCurrent: () -> Boolean,
    delete: suspend (Long) -> Unit,
    onInserted: (Long) -> Unit = {},
    onDeleted: (Long) -> Unit = {},
) = withContext(NonCancellable) {
    val rowId = enqueue()
    onInserted(rowId)
    if (!isCurrent()) {
        delete(rowId)
        onDeleted(rowId)
    }
}

/**
 * Deliver a session save and acknowledge its queued row only once the server
 * holds everything the row does. The session sync carries the position and
 * listening time but no finished flag, so a finished save also pushes the
 * flag itself, after the sync so the flag is the last word. If either call
 * fails the row stays queued and the reconnect flush delivers it. Returns
 * whether the session sync landed, which is what acknowledges listening time.
 */
internal suspend fun deliverSessionProgress(
    isFinished: Boolean,
    syncSession: suspend () -> Boolean,
    pushFinished: suspend () -> Boolean,
    acknowledge: suspend () -> Unit,
): Boolean {
    val synced = syncSession()
    if (synced && (!isFinished || pushFinished())) acknowledge()
    return synced
}

@Singleton
class ProgressRepository @Inject constructor(
    private val database: AppDatabase,
    private val playbackProgressDao: PlaybackProgressDao,
    private val pendingProgressDao: PendingProgressDao,
    private val offlineSessionDao: OfflineListeningSessionDao,
    private val serverRecordDao: ServerProgressRecordDao,
    private val audioBookDao: AudioBookDao,
    private val apiService: ApiService,
    private val serverClock: ServerClock,
    private val accountScope: ProgressAccountScope,
) {
    private val pendingProgressQueueOwner = PendingProgressQueueOwner()

    // Rows with no user: queued by 2.1.x, or saved while the signed-in
    // user was not known yet. They are the current user's, and the next
    // known user claims them.
    private val unownedRows = UnownedRows()

    /**
     * The signed-in user for a write (see [ProgressAccountScope]), with no
     * network. "" while not known yet, and then the row is claimed by the
     * user known next. A write that inserts with it calls [wroteAs] after.
     * Takes no queue lock, so any caller may use it.
     */
    private suspend fun ownerForWrite(): String {
        val user = accountScope.known()
        claimUnowned(user)
        return unownedRows.ownerForWrite(user)
    }

    /** A write with [owner] landed. One with no user leaves a row to claim. */
    private fun wroteAs(owner: String) = unownedRows.wrote(owner)

    /**
     * The signed-in user for a delivery, a drop or a reset, asked of the
     * server when not known yet. "" when unknown, and then the caller sends,
     * drops and resets nothing: only the owner's rows may go to the server.
     */
    private suspend fun ownerForDelivery(): String {
        val user = withTimeoutOrNull(PROGRESS_SERVER_CALL_TIMEOUT) { accountScope.resolve() }.orEmpty()
        claimUnowned(user)
        return user
    }

    private suspend fun claimUnowned(user: String) {
        unownedRows.claimFor(user) { owner ->
            withContext(NonCancellable) {
                database.withTransaction {
                    pendingProgressDao.claimUnscoped(owner)
                    offlineSessionDao.claimUnscoped(owner)
                    serverRecordDao.claimUnscoped(owner)
                }
            }
        }
    }

    /** Which of [itemIds] the server held progress for under another user (#118). */
    internal suspend fun heldByAnotherUser(itemIds: Collection<String>): Set<String> {
        val owner = ownerForDelivery()
        return itemIds.chunked(500).flatMap { serverRecordDao.heldByOthersAmong(owner, it) }.toSet()
    }

    // Books the server answered "not found" for since the app started. Their
    // progress is gone with them, which is not a reset (#118).
    private val goneFromServer: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    // Books the server refused this user's listening for.
    private val refusedDeliveries = RefusedDeliveries()

    /** The server said this book no longer exists. */
    fun serverSaidGone(itemId: String): Boolean = itemId in goneFromServer

    // ─── Local Playback Progress ─────────────────────────────────────────

    suspend fun savePlaybackProgress(
        audioBookId: String,
        position: Duration,
        isFinished: Boolean,
        onPersisted: suspend () -> Unit = {},
    ) = pendingProgressQueueOwner.withItemLock(audioBookId) {
        withContext(NonCancellable) {
            database.withTransaction {
                savePlaybackProgressLocked(audioBookId, position, isFinished)
                onPersisted()
            }
        }
    }

    private suspend fun savePlaybackProgressLocked(
        audioBookId: String,
        position: Duration,
        isFinished: Boolean,
    ) {
        try {
            playbackProgressDao.upsert(
                PlaybackProgressEntity(
                    audioBookId = audioBookId,
                    positionSeconds = position.toDouble(kotlin.time.DurationUnit.SECONDS),
                    isFinished = if (isFinished) 1 else 0,
                    updatedAt = System.currentTimeMillis().toIso8601(),
                )
            )
        } finally {
            pendingProgressQueueOwner.localWriteOccurred(audioBookId)
        }
    }

    suspend fun getPlaybackProgress(audioBookId: String): Pair<Duration, Boolean>? {
        val result = playbackProgressDao.getPositionAndFinished(audioBookId) ?: return null
        return result.PositionSeconds.seconds to (result.IsFinished == 1)
    }

    suspend fun getPlaybackProgressWithTimestamp(audioBookId: String): Triple<Duration, Boolean, Long>? {
        val entity = playbackProgressDao.getByAudioBookId(audioBookId) ?: return null
        val updatedAt = entity.updatedAt?.toEpochMillis() ?: 0L
        return Triple(
            entity.positionSeconds.seconds,
            entity.isFinished == 1,
            updatedAt
        )
    }

    // ─── Offline Queue ───────────────────────────────────────────────────

    internal fun pendingProgressToken(itemId: String): PendingProgressQueueOwner.Token =
        pendingProgressQueueOwner.token(itemId)

    internal fun invalidatePendingProgressLifetime(itemId: String) {
        pendingProgressQueueOwner.invalidate(itemId)
    }

    suspend fun getPendingProgressEntries(): List<PendingProgressEntry> =
        pendingProgressQueueOwner.withLock {
            pendingProgressDao.getAll().map { entity ->
                PendingProgressEntry(
                    itemId = entity.itemId,
                    currentTime = entity.currentTime,
                    isFinished = entity.isFinished == 1,
                    duration = entity.duration,
                    timestamp = entity.timestamp.toEpochMillis() ?: 0L
                )
            }
        }

    /** Queued progress rows plus sessions whose listening the server lacks. */
    suspend fun getPendingProgressCount(): Int =
        pendingProgressQueueOwner.withLock {
            pendingProgressDao.getCount() + offlineSessionDao.getUnsyncedCount()
        }

    suspend fun clearPendingProgress() {
        pendingProgressQueueOwner.withLock {
            val rowIds = pendingProgressDao.getAll().map { it.id }
            pendingProgressDao.deleteAll()
            offlineSessionDao.deleteAll()
            pendingProgressQueueOwner.forgetRows(rowIds)
        }
    }

    /** Whether the book has local listening the server has not received. */
    suspend fun hasUnsyncedListening(itemId: String): Boolean =
        pendingProgressQueueOwner.withLock { hasUnsyncedListeningLocked(itemId) }

    private suspend fun hasUnsyncedListeningLocked(itemId: String): Boolean =
        pendingProgressDao.getCountForItem(itemId) > 0 ||
            offlineSessionDao.getUnsyncedCountForItem(itemId) > 0

    /**
     * Add [listenedSeconds] of listening, made with no server session open, to
     * the book's offline session, ending at [currentTime] now. Listening after
     * a long gap starts a new session (see [offlineSessionAfterListening]).
     */
    suspend fun recordOfflineListening(
        itemId: String,
        displayTitle: String?,
        listenedSeconds: Double,
        currentTime: Double,
        duration: Double,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        if (listenedSeconds <= 0.0) return
        val owner = ownerForWrite()
        pendingProgressQueueOwner.withItemLock(itemId) {
            withContext(NonCancellable) {
                val latest = offlineSessionDao.getForItemForUser(itemId, owner).maxByOrNull { it.updatedAt }
                offlineSessionDao.upsert(
                    offlineSessionAfterListening(
                        latest = latest,
                        itemId = itemId,
                        displayTitle = displayTitle,
                        listenedSeconds = listenedSeconds,
                        currentTime = currentTime,
                        duration = duration,
                        nowMs = nowMs,
                        newId = { UUID.randomUUID().toString() },
                    ).copy(userId = owner)
                )
                wroteAs(owner)
            }
        }
    }

    /**
     * Land one server progress record on a book the phone has no unsynced
     * listening for. A book loaded in the player is not written here: the
     * player owns its spot, so [onLoadedBook] hears about it instead, with
     * the spot the phone had saved, and takes it only while paused.
     */
    internal suspend fun importServerProgressIfNoPending(
        progress: PlaybackProgressEntity,
        importToken: PendingProgressQueueOwner.ImportToken,
        onImported: suspend () -> Unit,
        onLoadedBook: suspend (savedPositionSeconds: Double?) -> Unit = {},
    ): Boolean =
        pendingProgressQueueOwner.withItemLock(progress.audioBookId) {
            pendingProgressQueueOwner.withLock {
                if (!pendingProgressQueueOwner.importTokenIsCurrent(progress.audioBookId, importToken) ||
                    !serverProgressMayReplaceLocal(
                        hasPendingProgress = hasUnsyncedListeningLocked(progress.audioBookId),
                    )
                ) {
                    false
                } else if (!pendingProgressQueueOwner.itemIsInactiveLocked(progress.audioBookId)) {
                    onLoadedBook(playbackProgressDao.getByAudioBookId(progress.audioBookId)?.positionSeconds)
                    false
                } else {
                    database.withTransaction {
                        playbackProgressDao.upsert(progress)
                        onImported()
                    }
                    true
                }
            }
        }

    internal fun progressImportToken(): PendingProgressQueueOwner.ImportToken =
        pendingProgressQueueOwner.importToken()

    internal suspend fun <T> withTerminalProgressOwnership(
        itemId: String,
        block: suspend () -> T,
    ): T = pendingProgressQueueOwner.withTerminalImportLease(itemId, block)

    suspend fun setActiveProgressItem(
        itemId: String?,
        isCurrent: () -> Boolean = { true },
    ): Boolean = pendingProgressQueueOwner.setActiveItem(itemId, isCurrent)

    suspend fun clearActiveProgressItemIf(itemId: String): Boolean =
        pendingProgressQueueOwner.clearActiveItemIf(itemId)

    suspend fun savePushOrEnqueueProgress(
        itemId: String,
        currentTime: Double,
        isFinished: Boolean,
        duration: Double,
        pushToServer: Boolean,
        pushTimeout: Duration = Duration.INFINITE,
        onPersisted: suspend () -> Unit = {},
    ): Boolean = pendingProgressQueueOwner.withItemLock(itemId) {
        persistProgressAndEnqueueLocked(
            itemId = itemId,
            currentTime = currentTime,
            isFinished = isFinished,
            duration = duration,
            onPersisted = onPersisted,
        )
        val pushed = if (pushToServer && progressCanBeDelivered(isFinished, duration)) {
            // The row queued above delivers it later if this gives up.
            pushWithin(pushTimeout) {
                try {
                    apiService.updateProgress(itemId, currentTime, isFinished, duration)
                } catch (cancellation: kotlinx.coroutines.CancellationException) {
                    throw cancellation
                } catch (_: Exception) {
                    false
                }
            }
        } else {
            false
        }
        if (pushed) acknowledgePendingProgressLocked(itemId)
        pushed
    }

    suspend fun saveSessionProgressOrEnqueue(
        itemId: String,
        sessionId: String,
        currentTime: Double,
        isFinished: Boolean,
        duration: Double,
        timeListened: Double,
        onPersisted: suspend () -> Unit = {},
    ): Boolean = pendingProgressQueueOwner.withItemLock(itemId) {
        persistProgressAndEnqueueLocked(
            itemId = itemId,
            currentTime = currentTime,
            isFinished = isFinished,
            duration = duration,
            onPersisted = onPersisted,
        )
        deliverSessionProgress(
            isFinished = isFinished,
            syncSession = {
                try {
                    apiService.syncSessionProgress(
                        sessionId = sessionId,
                        currentTime = currentTime,
                        duration = duration,
                        timeListened = timeListened,
                    )
                } catch (cancellation: kotlinx.coroutines.CancellationException) {
                    throw cancellation
                } catch (_: Exception) {
                    false
                }
            },
            pushFinished = {
                try {
                    apiService.updateProgress(itemId, currentTime, true, duration)
                } catch (cancellation: kotlinx.coroutines.CancellationException) {
                    throw cancellation
                } catch (_: Exception) {
                    false
                }
            },
            acknowledge = { acknowledgePendingProgressLocked(itemId) },
        )
    }

    private suspend fun persistProgressAndEnqueueLocked(
        itemId: String,
        currentTime: Double,
        isFinished: Boolean,
        duration: Double,
        onPersisted: suspend () -> Unit,
    ) {
        val timestamp = System.currentTimeMillis().toIso8601()
        val owner = ownerForWrite()
        withContext(NonCancellable) {
            pendingProgressQueueOwner.withLock {
                database.withTransaction {
                    pendingProgressDao.saveProgressAndEnqueue(
                        progress = PlaybackProgressEntity(
                            audioBookId = itemId,
                            positionSeconds = currentTime,
                            isFinished = if (isFinished) 1 else 0,
                            updatedAt = timestamp,
                        ),
                        pending = PendingProgressEntity(
                            itemId = itemId,
                            currentTime = currentTime,
                            isFinished = if (isFinished) 1 else 0,
                            duration = duration,
                            isAtomic = 1,
                            timestamp = timestamp,
                            userId = owner,
                        ),
                    )
                    onPersisted()
                }
            }
            wroteAs(owner)
            pendingProgressQueueOwner.localWriteOccurred(itemId)
        }
    }

    private suspend fun acknowledgePendingProgressLocked(itemId: String) {
        val owner = ownerForWrite()
        withContext(NonCancellable) {
            pendingProgressQueueOwner.withLock {
                pendingProgressDao.deleteByItemIdForUser(itemId, owner)
                pendingProgressQueueOwner.forgetItemRows(itemId)
            }
            pendingProgressQueueOwner.localWriteOccurred(itemId)
            // The server took this spot, so it holds progress for the book.
            serverRecordDao.insertAll(listOf(ServerProgressRecordEntity(owner, itemId)))
            wroteAs(owner)
        }
    }

    // ─── What the server has held ────────────────────────────────────────

    /** The server holds progress for [itemIds] (they came in its progress list). */
    internal suspend fun markServerHolds(itemIds: Collection<String>) {
        val owner = ownerForWrite()
        withContext(NonCancellable) {
            itemIds.chunked(500).forEach { chunk ->
                serverRecordDao.insertAll(chunk.map { ServerProgressRecordEntity(owner, it) })
            }
            wroteAs(owner)
        }
    }

    /** Which of [itemIds] the server in use has held progress for. Another server's records never count. */
    internal suspend fun serverHeld(itemIds: Collection<String>): Set<String> {
        // With no known owner, no book counts as held, so nothing is reset.
        val owner = ownerForDelivery().ifEmpty { return emptySet() }
        return itemIds.chunked(500).flatMap { serverRecordDao.heldAmong(owner, it) }.toSet()
    }

    /** The server's progress for [itemId] is gone, and the phone took the reset. */
    internal suspend fun forgetServerHold(itemId: String) {
        val owner = ownerForWrite()
        withContext(NonCancellable) { serverRecordDao.delete(owner, itemId) }
    }

    /**
     * Queue a book's saved spot for delivery when the server has never held
     * progress for it, so a missing server record can never wipe progress the
     * server simply never received (an upgrade from 2.1.x, or a spot whose
     * delivery the old app dropped). Returns whether it queued anything.
     */
    suspend fun queueUnconfirmedProgress(itemId: String): Boolean =
        pendingProgressQueueOwner.withItemLock(itemId) { queueUnconfirmedProgressLocked(itemId) }

    private suspend fun queueUnconfirmedProgressLocked(itemId: String): Boolean {
        // A spot queued here goes to the signed-in user's account, so the
        // user must be known, and a book another user's server held is that
        // user's spot, never this one's (#118 final review).
        val owner = ownerForDelivery()
        if (
            !unconfirmedSpotMayQueue(
                owner = owner,
                heldByOwner = owner.isNotEmpty() && serverRecordDao.heldAmong(owner, listOf(itemId)).isNotEmpty(),
                heldByAnotherUser = owner.isNotEmpty() && serverRecordDao.heldByOthersAmong(owner, listOf(itemId)).isNotEmpty(),
                hasUnsynced = pendingProgressQueueOwner.withLock { hasUnsyncedListeningLocked(itemId) },
            )
        ) return false
        val planned = unconfirmedProgressRow(
            itemId = itemId,
            durable = playbackProgressDao.getByAudioBookId(itemId),
            shelf = audioBookDao.getProgressStates(listOf(itemId)).firstOrNull(),
        ) ?: return false
        withContext(NonCancellable) {
            pendingProgressQueueOwner.withLock {
                database.withTransaction {
                    pendingProgressDao.saveProgressAndEnqueue(
                        progress = planned.first,
                        pending = planned.second.copy(userId = owner),
                    )
                }
            }
            wroteAs(owner)
            pendingProgressQueueOwner.localWriteOccurred(itemId)
        }
        Log.i(TAG, "Queued saved progress for $itemId, which the server has never held")
        return true
    }

    // ─── Remote Progress ─────────────────────────────────────────────────

    /** Every progress record of the account, or null when the server did not answer. */
    suspend fun fetchAllProgressFromServer(): List<UserProgress>? =
        apiService.fetchAllUserProgressOrNull()

    suspend fun fetchProgressFromServer(itemId: String): UserProgress? =
        apiService.getUserProgress(itemId)

    suspend fun syncSessionProgress(
        itemId: String,
        sessionId: String,
        currentTime: Double,
        duration: Double,
        timeListened: Double = 0.0,
    ) = pendingProgressQueueOwner.withItemLock(itemId) {
        apiService.syncSessionProgress(sessionId, currentTime, duration, timeListened)
    }

    /**
     * Sync an open session. When the server takes it, a queued spot equal to
     * the one sent is confirmed and leaves the queue
     * ([sessionSyncConfirmsQueuedSpot]).
     */
    internal suspend fun syncSessionProgressIfCurrent(
        itemId: String,
        sessionId: String,
        currentTime: Double,
        duration: Double,
        timeListened: Double = 0.0,
        isCurrent: () -> Boolean,
    ): Boolean? = pendingProgressQueueOwner.withItemLockIfCurrent(itemId, isCurrent) {
        val synced = apiService.syncSessionProgress(sessionId, currentTime, duration, timeListened)
        if (synced) {
            val confirmed = pendingProgressQueueOwner.withLock {
                sessionSyncConfirmsQueuedSpot(pendingProgressDao.getForItem(itemId), currentTime)
            }
            if (confirmed) acknowledgePendingProgressLocked(itemId)
        }
        synced
    }

    /**
     * Save a server book's spot during playback and queue it in the same
     * transaction, so listening the server has not confirmed survives a
     * killed app. The open session's sync that follows clears the queue
     * when the server takes it (#118).
     */
    suspend fun saveAndQueuePlaybackProgress(
        itemId: String,
        currentTime: Double,
        duration: Double,
        onPersisted: suspend () -> Unit = {},
    ) = pendingProgressQueueOwner.withItemLock(itemId) {
        persistProgressAndEnqueueLocked(
            itemId = itemId,
            currentTime = currentTime,
            isFinished = false,
            duration = duration,
            onPersisted = onPersisted,
        )
    }

    /**
     * The server's spot for a book, after the phone's unsynced listening for
     * it was delivered. A book nothing plays or stops takes it at once, inside
     * the same transaction as [onServerSpot]. A book loaded in the player is
     * left to the player, which takes it only while paused. The caller holds
     * the book's item lock.
     */
    private suspend fun adoptServerProgressLocked(
        itemId: String,
        progress: UserProgress,
        durationSeconds: Double?,
        savedPositionSeconds: Double?,
        onServerSpot: suspend (ServerSpot) -> Unit,
    ) {
        val positionSeconds = serverProgressPositionSeconds(progress, durationSeconds)
        val owner = ownerForWrite()
        withContext(NonCancellable) {
            serverRecordDao.insertAll(listOf(ServerProgressRecordEntity(owner, itemId)))
            wroteAs(owner)
            pendingProgressQueueOwner.withLock {
                val inactive = pendingProgressQueueOwner.itemIsInactiveLocked(itemId)
                val spot = ServerSpot(
                    itemId = itemId,
                    positionSeconds = positionSeconds,
                    progress = progress,
                    bookIsLoaded = !inactive,
                    savedPositionSeconds = savedPositionSeconds,
                )
                if (inactive) {
                    database.withTransaction {
                        playbackProgressDao.upsert(
                            PlaybackProgressEntity(
                                audioBookId = itemId,
                                positionSeconds = positionSeconds,
                                isFinished = if (progress.isFinished) 1 else 0,
                                updatedAt = progress.lastUpdate?.toIso8601(),
                            )
                        )
                        onServerSpot(spot)
                    }
                } else {
                    onServerSpot(spot)
                }
            }
            pendingProgressQueueOwner.localWriteOccurred(itemId)
        }
    }

    /**
     * Send one book's unsynced listening (queued progress rows and offline
     * sessions) through the offline session sync, where the server keeps any
     * progress it updated more recently. The caller holds the book's item
     * lock. Nothing is cleared unless the server answered.
     */
    private suspend fun deliverItemLocked(itemId: String): ItemDelivery {
        // Only the signed-in user's rows go to the server, and only they
        // can be dropped when it says the book is gone (#118 final review).
        val owner = ownerForDelivery().ifEmpty { return ItemDelivery.UNAVAILABLE }
        var rows = pendingProgressQueueOwner.withLock {
            pendingProgressDao.getForItemForUser(itemId, owner)
        }

        var durableProgress = playbackProgressDao.getByAudioBookId(itemId)
        // A legacy queue, or a saved spot later than the queued one (a stop
        // or heartbeat that saved without queueing), goes out from the saved
        // row. Unsynced listening is never dropped for being out of date.
        val promoted = queuedSpotFromDurable(rows, durableProgress)
        if (promoted != null) {
            // Keep the time the listening was saved. It is the time the
            // server orders this spot by against other devices.
            val timestamp = legacyPromotionTimestampMs(
                rows = rows,
                durableProgress = durableProgress,
                nowMs = System.currentTimeMillis(),
            ).toIso8601()
            withContext(NonCancellable) {
                pendingProgressQueueOwner.withLock {
                    pendingProgressDao.saveProgressAndEnqueue(
                        progress = PlaybackProgressEntity(
                            audioBookId = itemId,
                            positionSeconds = promoted.currentTime,
                            isFinished = if (promoted.isFinished) 1 else 0,
                            updatedAt = timestamp,
                        ),
                        pending = PendingProgressEntity(
                            itemId = itemId,
                            currentTime = promoted.currentTime,
                            isFinished = if (promoted.isFinished) 1 else 0,
                            duration = promoted.duration,
                            isAtomic = 1,
                            timestamp = timestamp,
                            userId = owner,
                        ),
                    )
                    pendingProgressQueueOwner.forgetItemRows(itemId)
                }
                pendingProgressQueueOwner.localWriteOccurred(itemId)
            }
            rows = pendingProgressQueueOwner.withLock {
                pendingProgressDao.getForItemForUser(itemId, owner)
            }
            durableProgress = playbackProgressDao.getByAudioBookId(itemId)
        }

        val acknowledgeRows: suspend () -> Unit = {
            withContext(NonCancellable) {
                pendingProgressQueueOwner.withLock {
                    pendingProgressDao.deleteByItemIdForUser(itemId, owner)
                    pendingProgressQueueOwner.forgetItemRows(itemId)
                }
                pendingProgressQueueOwner.localWriteOccurred(itemId)
            }
        }

        val staleRowIds = rows.filterNot { row ->
            pendingProgressQueueOwner.rowIsCurrent(row.id)
        }.map { it.id }
        if (staleRowIds.isNotEmpty()) {
            pendingProgressQueueOwner.withLock {
                pendingProgressDao.deleteByIds(staleRowIds)
                pendingProgressQueueOwner.forgetRows(staleRowIds)
            }
        }
        val currentRows = rows.filterNot { it.id in staleRowIds }
        val latest = currentRows.maxByOrNull { it.id }?.takeIf { it.isAtomic == 1 }

        var stored = offlineSessionDao.getForItemForUser(itemId, owner)
        val bookAddedAtMs = if (latest != null) audioBookDao.getAddedAt(itemId)?.toEpochMillis() else null
        // The phone's times go in the server's time, by the offset measured
        // now. A clock changed between the save and now is not corrected.
        val shiftMs = if (latest != null || stored.isNotEmpty()) serverTimeShiftMs(serverClockOffsetNow()) else 0L
        var plan = offlineDelivery(
            itemId = itemId,
            queued = latest?.let {
                QueuedSpot(
                    rowId = it.id,
                    rowTimestamp = it.timestamp,
                    positionSeconds = it.currentTime,
                    isFinished = it.isFinished == 1,
                    durationSeconds = it.duration,
                    timestampMs = queuedSpotTimestampMs(it.timestamp, bookAddedAtMs, shiftMs),
                )
            },
            stored = stored,
        )
        if (plan.sessions.isEmpty()) {
            // A delivered session already holds a later spot than the queue.
            if (currentRows.isEmpty()) return ItemDelivery.NOTHING
            acknowledgeRows()
            return ItemDelivery.DELIVERED
        }

        // Requests carry whoever is signed in when they go out. If that stops
        // being [owner], nothing goes, and an answer already on its way says
        // nothing about [owner]'s listening. Null for both, and everything stays.
        suspend fun <T : Any> asOwner(call: suspend () -> T): T? {
            if (accountScope.known() != owner) return null
            return withTimeoutOrNull(PROGRESS_SERVER_CALL_TIMEOUT) { call() }
                ?.takeIf { accountScope.known() == owner }
        }

        suspend fun send(sessions: List<OfflineListeningSessionEntity>): LocalSessionSync =
            asOwner { apiService.syncLocalSessions(sessions.map { it.toApiLocalSession(shiftMs = shiftMs) }) }
                ?: LocalSessionSync.Unavailable

        var outcome = send(plan.sessions)
        val firstRefusal = outcome as? LocalSessionSync.OwnedByAnother
        val notOurs = firstRefusal?.indexes.orEmpty().map { plan.sessions[it].id }.toSet()
        // Sessions of ours the server moved its progress to while it refused
        // another one's id. Not kept: after a restart the server's spot stands.
        val landedFirst = firstRefusal?.tookProgress.orEmpty().map { plan.sessions[it] }
        if (notOurs.isNotEmpty()) {
            Log.w(TAG, "Sending ${notOurs.size} sessions of $itemId under new ids: theirs belong to another user")
            // On disk before anything goes out under the new ids, so a killed
            // app sends the same ones again and no time counts twice. The
            // book's item lock keeps new listening out until this is done.
            withContext(NonCancellable) {
                database.withTransaction {
                    stored.filter { it.id in notOurs }.forEach {
                        offlineSessionDao.deleteById(it.id)
                        offlineSessionDao.upsert(it.underNewId(owner))
                    }
                }
            }
            stored = stored.map { if (it.id in notOurs) it.underNewId(owner) else it }
            plan = plan.copy(sessions = plan.sessions.map { if (it.id in notOurs) it.underNewId(owner) else it })
            outcome = send(plan.sessions)
        }

        return when (outcome) {
            LocalSessionSync.Unavailable -> ItemDelivery.UNAVAILABLE
            LocalSessionSync.Refused, is LocalSessionSync.OwnedByAnother -> {
                Log.w(TAG, "Keeping unsynced progress for $itemId: the server refused it for this user")
                refusedDeliveries.refused(owner, itemId, SystemClock.elapsedRealtime())
                ItemDelivery.UNAVAILABLE
            }
            LocalSessionSync.ItemGone -> {
                Log.w(TAG, "Dropping unsynced progress for $itemId: the server no longer has this book")
                goneFromServer.add(itemId)
                withContext(NonCancellable) {
                    pendingProgressQueueOwner.withLock {
                        pendingProgressDao.deleteByItemIdForUser(itemId, owner)
                        offlineSessionDao.deleteForItemForUser(itemId, owner)
                        pendingProgressQueueOwner.forgetItemRows(itemId)
                    }
                    pendingProgressQueueOwner.localWriteOccurred(itemId)
                }
                ItemDelivery.ITEM_GONE
            }
            is LocalSessionSync.Delivered -> {
                refusedDeliveries.taken(owner, itemId)
                val storedIds = stored.map { it.id }.toSet()
                withContext(NonCancellable) {
                    plan.sessions.filter { it.id in storedIds }.forEach { sent ->
                        offlineSessionDao.upsert(sent.copy(syncedTimeListening = sent.timeListening))
                    }
                }
                // The session sync carries no finished flag. A finished spot
                // the server took is marked finished outright, as live
                // playback does. One it refused may be this same spot from an
                // earlier try whose mark failed, so the server is asked. It is
                // also asked when an older session of ours landed first in this
                // delivery, and may be all that the refused spot lost to.
                val carrierIndex = plan.carrierIndex
                if (latest != null && carrierIndex != null) {
                    val carrier = plan.sessions[carrierIndex]
                    val finished = latest.isFinished == 1
                    val older = landedFirst.filter { it.id != carrier.id && it.updatedAt < carrier.updatedAt }
                    val landed = outcome.progressSynced.getOrNull(carrierIndex) == true
                    var mustMark = landed && finished
                    if (!landed && (finished || older.isNotEmpty())) {
                        when (val read = asOwner { apiService.readUserProgress(itemId) }) {
                            is ServerProgressRead.Found -> {
                                val onlyOlder = serverHasOnlyOurOlderSpot(read, older)
                                val readAtMs = read.progress.lastUpdate
                                if (finished) {
                                    mustMark = onlyOlder || serverLacksOurFinishedMark(read.progress, carrier.currentTime)
                                } else if (onlyOlder && readAtMs != null) {
                                    // Dated as what was just read, the server
                                    // takes the spot only if nothing newer came
                                    // since. Its own date follows, so the
                                    // listening stays on the day it happened.
                                    // Same id and time, so it counts once.
                                    val again = send(listOf(carrier.copy(updatedAt = readAtMs - shiftMs), carrier))
                                    if (again !is LocalSessionSync.Delivered) return ItemDelivery.UNAVAILABLE
                                }
                            }
                            ServerProgressRead.Missing -> Unit
                            ServerProgressRead.Unavailable, null -> return ItemDelivery.UNAVAILABLE
                        }
                    }
                    if (mustMark) {
                        val marked = asOwner { apiService.updateProgress(itemId, latest.currentTime, true, carrier.duration) }
                        if (marked != true) return ItemDelivery.UNAVAILABLE
                    }
                }
                if (currentRows.isNotEmpty()) acknowledgeRows()
                withContext(NonCancellable) {
                    serverRecordDao.insertAll(listOf(ServerProgressRecordEntity(owner, itemId)))
                    offlineSessionDao.deleteSyncedBefore(itemId, owner, System.currentTimeMillis() - OFFLINE_SESSION_GAP_MS)
                }
                ItemDelivery.DELIVERED
            }
        }
    }

    /**
     * Server time minus phone time, from a recent server response, or a
     * /ping when there is none. Null when the server sends no Date header.
     */
    private suspend fun serverClockOffsetNow(): Long? {
        serverClock.offsetMs(SystemClock.elapsedRealtime())?.let { return it }
        withTimeoutOrNull(SERVER_CLOCK_PING_TIMEOUT) { apiService.pingServer() }
        return serverClock.offsetMs(SystemClock.elapsedRealtime())
    }

    private suspend fun readServerProgressWithin(itemId: String): ServerProgressRead =
        withTimeoutOrNull(PROGRESS_SERVER_CALL_TIMEOUT) { apiService.readUserProgress(itemId) }
            ?: ServerProgressRead.Unavailable

    /**
     * Deliver one book's unsynced listening, then read the book's progress
     * from the server, which is then the truth for the book. Anything left
     * undelivered makes the answer [ServerProgressRead.Unavailable], since
     * the server has not judged the phone's listening yet.
     */
    suspend fun deliverAndReadServerProgress(itemId: String): ServerProgressRead =
        pendingProgressQueueOwner.withItemLock(itemId) {
            // A saved spot the server never held goes first, so "no progress
            // on the server" below can only mean it was removed there.
            queueUnconfirmedProgressLocked(itemId)
            when (deliverItemLocked(itemId)) {
                ItemDelivery.UNAVAILABLE, ItemDelivery.ITEM_GONE -> ServerProgressRead.Unavailable
                ItemDelivery.NOTHING, ItemDelivery.DELIVERED -> when (
                    val read = serverReadForLoad(
                        read = readServerProgressWithin(itemId),
                        heldByAnotherUser = { heldByAnotherUser(listOf(itemId)).isNotEmpty() },
                    )
                ) {
                    is ServerProgressRead.Found -> {
                        val owner = ownerForWrite()
                        withContext(NonCancellable) {
                            serverRecordDao.insertAll(listOf(ServerProgressRecordEntity(owner, itemId)))
                            wroteAs(owner)
                        }
                        read
                    }
                    ServerProgressRead.Missing -> {
                        forgetServerHold(itemId)
                        read
                    }
                    ServerProgressRead.Unavailable -> read
                }
            }
        }

    /**
     * Deliver all unsynced listening, book by book, through the offline
     * session sync. Once a book's listening is delivered the server's spot
     * is the truth, so it is read back and adopted ([adoptServerProgressLocked]).
     * Returns whether everything was delivered.
     */
    suspend fun flushPendingProgress(
        liveSessionItemId: () -> String? = { null },
        onServerSpot: suspend (ServerSpot) -> Unit,
    ): Boolean {
        // Only the signed-in user's listening goes. Another user's or
        // server's waits, untouched, for that user (#118 final review).
        val owner = ownerForDelivery().ifEmpty { return false }
        val itemIds = pendingProgressQueueOwner.withLock {
            itemsToFlush(
                queuedItemIds = pendingProgressDao.getItemIdsForUser(owner),
                offlineItemIds = offlineSessionDao.getItemIdsWithUnsynced(owner),
                liveSessionItemId = liveSessionItemId(),
            )
        }
        if (itemIds.isEmpty()) return true

        var allSuccess = true
        for (itemId in itemIds) {
            // It may have started playing since the list was read.
            if (itemId == liveSessionItemId()) continue
            // Refused not long ago. Opening the book still asks at once.
            if (!refusedDeliveries.mayTry(owner, itemId, SystemClock.elapsedRealtime())) {
                allSuccess = false
                continue
            }
            pendingProgressQueueOwner.withItemLock(itemId) {
                val saved = playbackProgressDao.getByAudioBookId(itemId)
                val durationHint = pendingProgressDao.getForItemForUser(itemId, owner).maxByOrNull { it.id }?.duration
                    ?: offlineSessionDao.getForItemForUser(itemId, owner).lastOrNull()?.duration
                when (deliverItemLocked(itemId)) {
                    ItemDelivery.UNAVAILABLE -> allSuccess = false
                    ItemDelivery.NOTHING, ItemDelivery.ITEM_GONE -> Unit
                    ItemDelivery.DELIVERED -> {
                        val read = readServerProgressWithin(itemId)
                        if (read is ServerProgressRead.Found) {
                            adoptServerProgressLocked(
                                itemId = itemId,
                                progress = read.progress,
                                durationSeconds = durationHint,
                                savedPositionSeconds = saved?.positionSeconds,
                                onServerSpot = onServerSpot,
                            )
                        }
                    }
                }
            }
        }

        return allSuccess
    }

    // ─── Clear ───────────────────────────────────────────────────────────

    suspend fun deleteAll() {
        playbackProgressDao.deleteAll()
        clearPendingProgress()
    }

    private companion object {
        const val TAG = "ProgressRepository"
    }
}

/**
 * Books whose listening the server refused because the user has no access to
 * them. The listening stays queued, since access can come back, and a flush
 * offers it again at most once per [REFUSED_DELIVERY_PAUSE_MS] instead of on
 * every check. Kept in memory, so a restart asks again. Per user, so another
 * account's refusal holds nothing back.
 */
internal class RefusedDeliveries {
    private val refusedAt = java.util.concurrent.ConcurrentHashMap<Pair<String, String>, Long>()

    fun refused(owner: String, itemId: String, nowMs: Long) {
        refusedAt[owner to itemId] = nowMs
    }

    fun taken(owner: String, itemId: String) {
        refusedAt.remove(owner to itemId)
    }

    fun mayTry(owner: String, itemId: String, nowMs: Long): Boolean {
        val at = refusedAt[owner to itemId] ?: return true
        return nowMs - at >= REFUSED_DELIVERY_PAUSE_MS
    }
}

internal const val REFUSED_DELIVERY_PAUSE_MS = 60 * 60_000L

/**
 * The books one flush delivers: every book with queued spots or offline
 * listening, except the one playing with a server session open. That book's
 * session syncs confirm its queued spots as it plays, and a flush in between
 * sent each queued spot as a new empty session, filling the server's
 * listening history with 0 s sessions (#118). It goes once it stops.
 */
internal fun itemsToFlush(
    queuedItemIds: List<String>,
    offlineItemIds: List<String>,
    liveSessionItemId: String?,
): List<String> = (queuedItemIds + offlineItemIds).distinct().filterNot { it == liveSessionItemId }

/** A server spot for one book, read after the phone's listening was delivered. */
data class ServerSpot(
    val itemId: String,
    val positionSeconds: Double,
    val progress: UserProgress,
    /** The book is loaded in the player, so only the player may move it. */
    val bookIsLoaded: Boolean,
    /** Where the phone had the book saved when the server was asked. */
    val savedPositionSeconds: Double?,
)

internal enum class ItemDelivery {
    /** The book had nothing to send. */
    NOTHING,

    /** The server has all of it (whether it took the spot or kept a newer one). */
    DELIVERED,

    /** No answer, or a refusal for this user. Everything stays for a later try. */
    UNAVAILABLE,

    /** The server no longer has the book. Its unsynced listening was dropped. */
    ITEM_GONE,
}

data class PendingProgressEntry(
    val itemId: String,
    val currentTime: Double,
    val isFinished: Boolean,
    val duration: Double,
    val timestamp: Long,
)

internal data class LegacyProgressSnapshot(
    val currentTime: Double,
    val isFinished: Boolean,
    val duration: Double,
)

/**
 * Version 7 queue rows predate the atomic durable-plus-queue transaction. Their
 * durable row is nevertheless the latest local source of truth because pending
 * rows block server imports. Carry forward only duration metadata from the
 * newest queued row, then persist this snapshot atomically before delivery.
 */
internal fun legacyProgressSnapshot(
    rows: List<PendingProgressEntity>,
    durableProgress: PlaybackProgressEntity?,
): LegacyProgressSnapshot? {
    val latest = rows.maxByOrNull { it.id } ?: return null
    if (latest.isAtomic == 1) return null
    return LegacyProgressSnapshot(
        currentTime = durableProgress?.positionSeconds ?: latest.currentTime,
        isFinished = (durableProgress?.isFinished ?: latest.isFinished) == 1,
        duration = latest.duration,
    )
}

/**
 * Whether a live push may send this spot with PATCH, which needs the length
 * to compute the fraction. Queued spots go through the offline session sync
 * instead, where the server supplies the length, so any of them can go.
 */
internal fun progressCanBeDelivered(isFinished: Boolean, duration: Double): Boolean =
    isFinished || duration > 0.0

/**
 * A server import never replaces a book with unsynced local listening,
 * whatever the clocks say. That listening goes to the server first, which
 * keeps its own progress when it is newer (see [offlineDelivery]).
 */
internal fun serverProgressMayReplaceLocal(hasPendingProgress: Boolean): Boolean =
    !hasPendingProgress

/** A push that has not answered within [timeout] counts as not delivered. */
internal suspend fun pushWithin(timeout: Duration, push: suspend () -> Boolean): Boolean =
    withTimeoutOrNull(timeout) { push() } ?: false

/**
 * The spot a book's queue delivers when it is not the newest queued row.
 * A legacy queue goes from the saved row ([legacyProgressSnapshot]). Atomic
 * delivery writes the saved and queued state from the same values, so a
 * saved row that differs from the newest queued one was written later by a
 * writer that did not queue (a stop with no server session, or an older
 * build's heartbeat). That later spot is the phone's newest and goes in the
 * queued one's place. It is never a reason to drop the queue: a queued spot
 * leaves only once the server has confirmed one at least as new (#118).
 */
internal fun queuedSpotFromDurable(
    rows: List<PendingProgressEntity>,
    durableProgress: PlaybackProgressEntity?,
): LegacyProgressSnapshot? {
    val latest = rows.maxByOrNull { it.id } ?: return null
    if (latest.isAtomic != 1) return legacyProgressSnapshot(rows, durableProgress)
    val durable = durableProgress ?: return null
    if (durable.positionSeconds == latest.currentTime && durable.isFinished == latest.isFinished) return null
    return LegacyProgressSnapshot(
        currentTime = durable.positionSeconds,
        isFinished = durable.isFinished == 1,
        duration = latest.duration,
    )
}

/**
 * Whether an open session's sync of [sentPositionSeconds] confirms the
 * book's queued spot. Audiobookshelf applies an open session's sync as it
 * comes, so the server then holds that spot as of now. Only the very spot
 * queued counts: a newer one queued while the sync was out, a finish (whose
 * flag a sync never carries) or a legacy row stays for the flush.
 */
internal fun sessionSyncConfirmsQueuedSpot(
    rows: List<PendingProgressEntity>,
    sentPositionSeconds: Double,
): Boolean {
    val latest = rows.maxByOrNull { it.id } ?: return false
    return latest.isAtomic == 1 && latest.isFinished == 0 && latest.currentTime == sentPositionSeconds
}

/**
 * Server progress as a position in seconds. A server that reports 0 for
 * currentTime may still carry a progress fraction, so the position falls back
 * to that fraction of the book's duration when the duration is known.
 */
internal fun serverProgressPositionSeconds(progress: UserProgress, durationSeconds: Double?): Double {
    val currentTimeSeconds = progress.currentTime.toDouble(kotlin.time.DurationUnit.SECONDS)
    return when {
        currentTimeSeconds > 0 -> currentTimeSeconds
        durationSeconds != null && durationSeconds > 0 -> progress.progress * durationSeconds
        else -> 0.0
    }
}

/**
 * The time a promoted legacy queue was saved: the newest legacy row's own
 * timestamp, or the durable row's when that is later. Stamping it with now
 * would make an old offline row look brand new and win over another device's
 * later spot. With nothing parseable it falls back to [nowMs], which delivers
 * the row as before.
 */
internal fun legacyPromotionTimestampMs(
    rows: List<PendingProgressEntity>,
    durableProgress: PlaybackProgressEntity?,
    nowMs: Long,
): Long {
    val rowMs = rows.maxByOrNull { it.id }?.timestamp?.toEpochMillis()
    val durableMs = durableProgress?.updatedAt?.toEpochMillis()
    return listOfNotNull(rowMs, durableMs).maxOrNull() ?: nowMs
}

/** What a book with progress here but none on the server gets. */
internal enum class AbsentOnServer {
    /** The server held progress for it, so it was removed there. */
    RESET,

    /** The server never held it. Deliver the phone's spot, never wipe it. */
    DELIVER_FIRST,

    /** The server said the book is gone. Nothing is written for it. */
    LEAVE,
}

/**
 * [heldByAnotherUser]: the server held the book's progress under another
 * Audiobookshelf user (another account signed in on this phone before).
 * The phone's saved spot is that user's, so it is never delivered into the
 * signed-in user's account, and the signed-in user having none is no reset.
 */
internal fun absentOnServerAction(
    serverHeldIt: Boolean,
    serverSaidGone: Boolean = false,
    heldByAnotherUser: Boolean = false,
): AbsentOnServer = when {
    serverSaidGone -> AbsentOnServer.LEAVE
    serverHeldIt -> AbsentOnServer.RESET
    heldByAnotherUser -> AbsentOnServer.LEAVE
    else -> AbsentOnServer.DELIVER_FIRST
}

/**
 * Whether a saved spot the server never held for [owner] is queued for
 * delivery to [owner]'s account: only with a known user, nothing unsynced
 * already queued, and no other user's server having held the book (#118).
 */
internal fun unconfirmedSpotMayQueue(
    owner: String,
    heldByOwner: Boolean,
    heldByAnotherUser: Boolean,
    hasUnsynced: Boolean,
): Boolean = owner.isNotEmpty() && !heldByOwner && !heldByAnotherUser && !hasUnsynced

/**
 * The server's answer as a load or Play takes it. No progress for the
 * signed-in user on a book another user's server held is not a reset of
 * the phone's spot, which is that user's: the load keeps the saved spot.
 */
internal fun serverReadForLoad(read: ServerProgressRead, heldByAnotherUser: Boolean): ServerProgressRead =
    if (read == ServerProgressRead.Missing && heldByAnotherUser) ServerProgressRead.Unavailable else read

internal suspend fun serverReadForLoad(
    read: ServerProgressRead,
    heldByAnotherUser: suspend () -> Boolean,
): ServerProgressRead =
    if (read == ServerProgressRead.Missing) serverReadForLoad(read, heldByAnotherUser()) else read

/**
 * Claims of rows written with no user (#118). A write that read no user
 * reports its insert with [wrote] once it lands, so an insert that lands
 * after a claim's UPDATE is claimed by the next one instead of staying
 * unowned until a restart.
 */
internal class UnownedRows {
    @Volatile private var mayExist = true

    fun ownerForWrite(user: String): String = user

    fun wrote(owner: String) {
        if (owner.isEmpty()) mayExist = true
    }

    suspend fun claimFor(user: String, claim: suspend (String) -> Unit) {
        if (user.isEmpty() || !mayExist) return
        // Cleared before the claim: an insert landing after it sets it again.
        mayExist = false
        try {
            claim(user)
        } catch (e: Throwable) {
            mayExist = true
            throw e
        }
    }
}

/**
 * The queue row that delivers a saved spot the server never held, and the
 * saved row written with it (unchanged when there is one). It is dated when
 * it was saved, or as old as can be when that is unknown, so the server
 * keeps any spot it holds by then. Shelf progress with no saved row goes
 * too. No progress anywhere is nothing to send.
 */
internal fun unconfirmedProgressRow(
    itemId: String,
    durable: PlaybackProgressEntity?,
    shelf: BookProgressState?,
): Pair<PlaybackProgressEntity, PendingProgressEntity>? {
    val duration = shelf?.durationSeconds ?: 0.0
    val progress = when {
        durable != null && (durable.positionSeconds > 0.0 || durable.isFinished == 1) -> durable
        durable == null && shelf != null && (shelf.currentTimeSeconds > 0.0 || shelf.progress > 0.0 || shelf.isFinished == 1) ->
            PlaybackProgressEntity(
                audioBookId = itemId,
                positionSeconds = if (shelf.currentTimeSeconds > 0.0) shelf.currentTimeSeconds else shelf.progress * duration,
                isFinished = shelf.isFinished,
                updatedAt = null,
            )
        else -> return null
    }
    val timestampMs = progress.updatedAt?.toEpochMillis() ?: 0L
    return progress to PendingProgressEntity(
        itemId = itemId,
        currentTime = progress.positionSeconds,
        isFinished = progress.isFinished,
        duration = duration,
        isAtomic = 1,
        timestamp = timestampMs.toIso8601(),
    )
}

/**
 * The time a queued spot is sent as: when the phone saved it. A spot of
 * unknown age (saved before spots carried a time, or unreadable) must claim
 * nothing newer than any progress the server holds, so it goes as old as
 * the book's place on the server: when the server added it, which any
 * progress for it postdates. That keeps it out of 1970 in the server's
 * listening history. With that unknown too, it goes as 0.
 */
internal fun queuedSpotTimestampMs(rowTimestamp: String, bookAddedAtMs: Long?, shiftMs: Long = 0L): Long =
    rowTimestamp.toEpochMillis()?.takeIf { it > 0L }
        // The added date is the server's time already. Sent dates shift by
        // [shiftMs], so it is held in the phone's time until then.
        ?: bookAddedAtMs?.takeIf { it > 0L }?.let { it - shiftMs }
        ?: 0L

/** How long a delivery waits on a /ping for the server's clock. */
internal val SERVER_CLOCK_PING_TIMEOUT: Duration = 3.seconds

/** A server call made while a book's item lock is held waits no longer than this. */
internal val PROGRESS_SERVER_CALL_TIMEOUT: Duration = 10.seconds

/**
 * Listening on the same book within this long of a session's last update
 * joins that session. Later listening starts a new one.
 */
internal const val OFFLINE_SESSION_GAP_MS = 10 * 60_000L

/**
 * The book's offline session once [listenedSeconds] more listening ended at
 * [currentTime], [nowMs]. Listening soon after the latest session continues
 * it, with its whole time, so a second delivery of it replaces the first on
 * the server. A gap, or a clock that moved back, starts a new one.
 */
internal fun offlineSessionAfterListening(
    latest: OfflineListeningSessionEntity?,
    itemId: String,
    displayTitle: String?,
    listenedSeconds: Double,
    currentTime: Double,
    duration: Double,
    nowMs: Long,
    newId: () -> String,
): OfflineListeningSessionEntity =
    if (latest != null && nowMs >= latest.updatedAt && nowMs - latest.updatedAt <= OFFLINE_SESSION_GAP_MS) {
        latest.copy(
            displayTitle = displayTitle ?: latest.displayTitle,
            updatedAt = nowMs,
            currentTime = currentTime,
            duration = if (duration > 0.0) duration else latest.duration,
            timeListening = latest.timeListening + listenedSeconds,
        )
    } else {
        OfflineListeningSessionEntity(
            id = newId(),
            itemId = itemId,
            displayTitle = displayTitle,
            startedAt = nowMs - (listenedSeconds * 1000).toLong(),
            updatedAt = nowMs,
            startTime = (currentTime - listenedSeconds).coerceAtLeast(0.0),
            currentTime = currentTime,
            duration = duration,
            timeListening = listenedSeconds,
        )
    }

/** The newest queued progress row of one book. */
internal data class QueuedSpot(
    val rowId: Long,
    val rowTimestamp: String,
    val positionSeconds: Double,
    val isFinished: Boolean,
    val durationSeconds: Double,
    /** When the phone saved the spot, which is when the listening happened. */
    val timestampMs: Long,
)

/**
 * What one delivery sends: [sessions] in the order the server applies them,
 * newest first (see [newestFirst]), and which of them carries the queued
 * spot, if any.
 */
internal data class OfflineDeliveryPlan(
    val sessions: List<OfflineListeningSessionEntity>,
    val carrierIndex: Int?,
)

/**
 * Plan one book's delivery. Every session with listening the server lacks
 * goes. The queued spot rides on the latest session when it came after it
 * (and soon enough to belong to it), or on a session of its own with no
 * listening time when there is none. A queued spot older than a session's
 * spot claims nothing, because the session's spot is the phone's later one.
 * A finished spot is sent at the end of the book, where the server marks a
 * book finished. A spot-only session's id comes from the row, so sending the
 * same row twice is one session on the server.
 */
internal fun offlineDelivery(
    itemId: String,
    queued: QueuedSpot?,
    stored: List<OfflineListeningSessionEntity>,
): OfflineDeliveryPlan {
    val unsynced = stored.filter { it.timeListening > it.syncedTimeListening }
    if (queued == null) return OfflineDeliveryPlan(unsynced.newestFirst(), carrierIndex = null)

    val position = if (queued.isFinished && queued.durationSeconds > 0.0) {
        maxOf(queued.positionSeconds, queued.durationSeconds)
    } else {
        queued.positionSeconds
    }
    val newest = stored.maxByOrNull { it.updatedAt }
    val sameStop = newest != null && sessionRecordedWithQueuedSpot(newest, queued)
    if (newest != null && newest.updatedAt > queued.timestampMs && !sameStop) {
        return OfflineDeliveryPlan(unsynced.newestFirst(), carrierIndex = null)
    }
    val carrier = if (newest != null && (sameStop || queued.timestampMs - newest.updatedAt <= OFFLINE_SESSION_GAP_MS)) {
        newest.copy(
            updatedAt = maxOf(newest.updatedAt, queued.timestampMs),
            currentTime = position,
            duration = if (queued.durationSeconds > 0.0) queued.durationSeconds else newest.duration,
        )
    } else {
        OfflineListeningSessionEntity(
            id = UUID.nameUUIDFromBytes("$itemId:${queued.rowId}:${queued.rowTimestamp}".toByteArray()).toString(),
            itemId = itemId,
            startedAt = queued.timestampMs,
            updatedAt = queued.timestampMs,
            startTime = position,
            currentTime = position,
            duration = queued.durationSeconds,
        )
    }
    val sessions = (unsynced.filterNot { it.id == carrier.id } + carrier).newestFirst()
    return OfflineDeliveryPlan(sessions, carrierIndex = sessions.indexOfFirst { it.id == carrier.id })
}

/**
 * Whether [session] is the listening recorded with [queued] by the same
 * pause or stop. Offline, a stop queues its spot and then records its
 * listening, milliseconds later, at the same spot. That session is the
 * spot's carrier even though it is newer, or a finished spot queued that
 * way never rode on anything and its finished flag never reached the
 * server (#118 final review).
 */
internal fun sessionRecordedWithQueuedSpot(session: OfflineListeningSessionEntity, queued: QueuedSpot): Boolean =
    session.updatedAt >= queued.timestampMs &&
        session.updatedAt - queued.timestampMs <= OFFLINE_SESSION_GAP_MS &&
        kotlin.math.abs(session.currentTime - queued.positionSeconds) <= SAME_SPOT_TOLERANCE_SECONDS

/**
 * Whether the server holds the finished spot sent as [sentPositionSeconds]
 * without its finished mark. Audiobookshelf dates progress it creates, and
 * progress from an open session, by when it arrived, so it refuses the same
 * spot sent again as older than what it has. Anything else it holds is
 * another device's word and stands.
 */
internal fun serverLacksOurFinishedMark(server: UserProgress, sentPositionSeconds: Double): Boolean =
    !server.isFinished &&
        kotlin.math.abs(serverProgressPositionSeconds(server, durationSeconds = null) - sentPositionSeconds) <=
        SAME_SPOT_TOLERANCE_SECONDS

/**
 * Whether all the server has is progress it created from one of [older], the
 * phone's own earlier sessions whose spot it took in this delivery, while it
 * refused a newer one for its id. The older one was dated by when it arrived,
 * so the newer spot sent again lost to it. The same position alone proves
 * nothing: another device may have stopped there too.
 */
internal fun serverHasOnlyOurOlderSpot(
    server: ServerProgressRead.Found,
    older: List<OfflineListeningSessionEntity>,
): Boolean {
    if (!server.untouched || server.progress.isFinished) return false
    val held = serverProgressPositionSeconds(server.progress, durationSeconds = null)
    return older.any { kotlin.math.abs(it.currentTime - held) < 0.01 }
}

/**
 * This session as a new one of [owner]'s, for an id the server holds under
 * another user. Only listening not yet sent moves over: the rest was counted
 * under the old id. The new id comes from the old one, so doing this twice
 * gives the same session, and a queued spot sent on its own (whose id is not
 * stored) finds its new id again after a restart.
 */
internal fun OfflineListeningSessionEntity.underNewId(owner: String): OfflineListeningSessionEntity {
    val unsent = (timeListening - syncedTimeListening).coerceAtLeast(0.0)
    val partlySent = syncedTimeListening > 0.0
    return copy(
        id = UUID.nameUUIDFromBytes("$id:$owner".toByteArray()).toString(),
        startedAt = if (partlySent) maxOf(startedAt, updatedAt - (unsent * 1000).toLong()) else startedAt,
        startTime = if (partlySent) maxOf(startTime, currentTime - unsent) else startTime,
        timeListening = unsent,
        syncedTimeListening = 0.0,
    )
}

/** Spots this close are the same spot. */
internal const val SAME_SPOT_TOLERANCE_SECONDS = 1.0

/**
 * The order one delivery sends a book's sessions in. Audiobookshelf refuses
 * a session dated earlier than the progress it holds. Progress it creates
 * (the book had none) is stamped with the time it does so, not the
 * session's, so oldest first left a book with no server progress on the
 * oldest spot, every later session refused. An update takes the session's
 * own date. Sent newest first, the newest spot is the one that can land
 * (when nothing newer is on the server) in both cases, and the older
 * sessions are refused for progress but still saved for listening stats.
 */
private fun List<OfflineListeningSessionEntity>.newestFirst(): List<OfflineListeningSessionEntity> =
    sortedByDescending { it.updatedAt }

private val SESSION_DATE_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.US)
private val SESSION_DAY_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("EEEE", Locale.US)

/** The offline session sync's shape of one session, dated in the server's time ([shiftMs]) on the phone's calendar. */
internal fun OfflineListeningSessionEntity.toApiLocalSession(
    zone: ZoneId = ZoneId.systemDefault(),
    shiftMs: Long = 0L,
): ApiLocalSession {
    // In the server's time. 0 is "as old as can be" and stays 0.
    fun server(ms: Long): Long = if (ms > 0L) ms + shiftMs else ms
    val sentStartedAt = server(startedAt)
    val sentUpdatedAt = server(updatedAt)
    val day = Instant.ofEpochMilli(sentUpdatedAt).atZone(zone)
    return ApiLocalSession(
        id = id,
        libraryItemId = itemId,
        displayTitle = displayTitle,
        duration = duration,
        startTime = startTime,
        currentTime = currentTime,
        timeListening = timeListening,
        startedAt = sentStartedAt,
        updatedAt = sentUpdatedAt,
        date = SESSION_DATE_FORMAT.format(day),
        dayOfWeek = SESSION_DAY_FORMAT.format(day),
    )
}
