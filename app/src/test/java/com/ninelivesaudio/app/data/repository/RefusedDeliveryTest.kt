package com.ninelivesaudio.app.data.repository

import androidx.room.InvalidationTracker
import com.ninelivesaudio.app.data.local.AppDatabase
import com.ninelivesaudio.app.data.local.dao.AudioBookDao
import com.ninelivesaudio.app.data.local.dao.OfflineListeningSessionDao
import com.ninelivesaudio.app.data.local.dao.PendingProgressDao
import com.ninelivesaudio.app.data.local.dao.PlaybackProgressDao
import com.ninelivesaudio.app.data.local.dao.ServerProgressRecordDao
import com.ninelivesaudio.app.data.local.entity.OfflineListeningSessionEntity
import com.ninelivesaudio.app.data.local.entity.PendingProgressEntity
import com.ninelivesaudio.app.data.remote.CredentialLoginResult
import com.ninelivesaudio.app.data.remote.FakeAudiobookshelf
import com.ninelivesaudio.app.data.remote.Generation
import com.ninelivesaudio.app.data.remote.ProgressAccountScope
import com.ninelivesaudio.app.data.remote.ServerClock
import com.ninelivesaudio.app.data.remote.SignedInApp
import com.ninelivesaudio.app.domain.util.toIso8601
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A server that refuses one book's listening because the user lost access to
 * it (Audiobookshelf 3.0) must not cost the user that listening, hold up other
 * books, or be asked again on every check. A book that is really gone keeps
 * its old handling.
 */
class RefusedDeliveryTest {

    private val refused = """{"id":"s","success":false,"statusCode":403,"error":"User does not have access to this library item"}"""
    private val gone = """{"id":"s","success":false,"error":"Media item not found"}"""

    private class Phone(app: SignedInApp) {
        val rows = CopyOnWriteArrayList<PendingProgressEntity>()
        val sessions = CopyOnWriteArrayList<OfflineListeningSessionEntity>()

        val repository = ProgressRepository(
            database = NoDatabase(),
            playbackProgressDao = dao { _, _ -> null },
            pendingProgressDao = dao { name, args ->
                when (name) {
                    "getItemIdsForUser" -> rows.filter { it.userId == args[0] }.map { it.itemId }.distinct()
                    "getCountForItem" -> rows.count { it.itemId == args[0] }
                    "getForItemForUser" -> rows.filter { it.itemId == args[0] && it.userId == args[1] }
                    "deleteByItemIdForUser" -> rows.removeIf { it.itemId == args[0] && it.userId == args[1] }
                    else -> Unit
                }
            },
            offlineSessionDao = dao { name, args ->
                when (name) {
                    "getItemIdsWithUnsynced" ->
                        sessions.filter { it.userId == args[0] && it.timeListening > it.syncedTimeListening }.map { it.itemId }
                    "getUnsyncedCountForItem" -> unsentSessions(args[0])
                    "getForItemForUser" -> sessions.filter { it.itemId == args[0] && it.userId == args[1] }
                    "upsert" -> (args[0] as OfflineListeningSessionEntity).let { new ->
                        sessions.removeIf { it.id == new.id }
                        sessions += new
                    }
                    "deleteForItemForUser" -> sessions.removeIf { it.itemId == args[0] && it.userId == args[1] }
                    else -> Unit
                }
            },
            serverRecordDao = dao { name, _ -> if (name.startsWith("held")) emptyList<String>() else Unit },
            audioBookDao = dao { name, _ -> if (name == "getProgressStates") emptyList<Any>() else null },
            apiService = app.api,
            serverClock = ServerClock(app.settings),
            accountScope = ProgressAccountScope(app.settings, app.api),
        )

        fun listenedTo(book: String) {
            val at = 1_794_693_600_000L
            rows += PendingProgressEntity(
                id = rows.size + 1L, itemId = book, currentTime = 90.0, duration = 3_600.0,
                isAtomic = 1, timestamp = at.toIso8601(), userId = "user-1",
            )
            sessions.removeIf { it.itemId == book }
            sessions += OfflineListeningSessionEntity(
                id = "session-$book", itemId = book, startedAt = at - 60_000, updatedAt = at - 1_000,
                currentTime = 90.0, duration = 3_600.0, timeListening = 60.0, userId = "user-1",
            )
        }

        fun unsent(book: String) = rows.count { it.itemId == book } to
            unsentSessions(book)

        private fun unsentSessions(book: Any?) =
            sessions.count { it.itemId == book && it.timeListening > it.syncedTimeListening }

        suspend fun flush() = repository.flushPendingProgress(onServerSpot = {})
    }

    private fun onPhone(block: suspend (FakeAudiobookshelf, Phone) -> Unit) =
        FakeAudiobookshelf(Generation.RENEWABLE_ONLY).use { server ->
            runBlocking {
                val app = SignedInApp()
                assertEquals(CredentialLoginResult.SUCCESS, app.api.login(server.url, "reader", "pw"))
                block(server, Phone(app))
            }
        }

    @Test
    fun `a refused book keeps its listening while the others are delivered`() = onPhone { server, phone ->
        listOf("lost", "mine").forEach(phone::listenedTo)
        server.sessionFailures["lost"] = refused

        assertFalse(phone.flush())

        assertEquals(1 to 1, phone.unsent("lost"))
        assertEquals(0 to 0, phone.unsent("mine"))
        assertFalse(phone.repository.serverSaidGone("lost"))
    }

    @Test
    fun `a refused book is not offered again on every check, but opening it asks at once`() = onPhone { server, phone ->
        phone.listenedTo("lost")
        server.sessionFailures["lost"] = refused
        repeat(4) { phone.flush() }
        assertEquals(listOf("lost"), server.sessionSyncs)

        // Access came back, and the user opened the book.
        server.sessionFailures.clear()
        phone.repository.deliverAndReadServerProgress("lost")
        assertEquals(0 to 0, phone.unsent("lost"))

        phone.listenedTo("lost")
        assertTrue(phone.flush())
        assertEquals(3, server.sessionSyncs.size)
    }

    @Test
    fun `a book the server no longer has still drops its listening`() = onPhone { server, phone ->
        phone.listenedTo("deleted")
        server.sessionFailures["deleted"] = gone
        assertTrue(phone.flush())
        assertEquals(0 to 0, phone.unsent("deleted"))
        assertTrue(phone.repository.serverSaidGone("deleted"))
    }

    @Test
    fun `a refusal lapses after an hour and only holds back the user it was for`() {
        val refusals = RefusedDeliveries()
        refusals.refused("user-1", "book", nowMs = 1_000)
        assertFalse(refusals.mayTry("user-1", "book", 1_000 + REFUSED_DELIVERY_PAUSE_MS - 1))
        assertTrue(refusals.mayTry("user-1", "book", 1_000 + REFUSED_DELIVERY_PAUSE_MS))
        assertTrue(refusals.mayTry("user-2", "book", 1_000))
        assertTrue(refusals.mayTry("user-1", "other", 1_000))
    }
}

/** A DAO that answers by method name. The arguments leave out the coroutine's own. */
private inline fun <reified T> dao(crossinline answer: (String, List<Any?>) -> Any?): T =
    Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, args ->
        answer(method.name, args.orEmpty().toList().dropLast(1))
    } as T

/** Runs transactions with nothing behind them. */
@Suppress("OVERRIDE_DEPRECATION")
private class NoDatabase : AppDatabase() {
    private val executor = Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
    override val transactionExecutor: Executor get() = executor
    override fun beginTransaction() = Unit
    override fun setTransactionSuccessful() = Unit
    override fun endTransaction() = Unit
    override fun createInvalidationTracker(): InvalidationTracker = InvalidationTracker(this, "none")
    override fun clearAllTables() = Unit
    override fun libraryDao() = TODO()
    override fun audioBookDao() = TODO()
    override fun downloadItemDao() = TODO()
    override fun playbackProgressDao() = TODO()
    override fun pendingProgressDao() = TODO()
    override fun localListeningSessionDao() = TODO()
    override fun localBookmarkDao() = TODO()
    override fun libraryAuthorDao() = TODO()
    override fun offlineListeningSessionDao() = TODO()
    override fun serverProgressRecordDao() = TODO()
}
