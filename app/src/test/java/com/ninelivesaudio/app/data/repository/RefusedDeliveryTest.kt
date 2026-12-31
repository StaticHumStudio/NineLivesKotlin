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
import okhttp3.Headers
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A server that refuses one book's listening because the user lost access to
 * it (Audiobookshelf 3.0), or because its session id is another user's, must
 * not cost the user that listening, hold up other books, or be asked again on
 * every check. A book that is really gone keeps its old handling.
 */
class RefusedDeliveryTest {

    private val refused = """{"id":"s","success":false,"statusCode":403,"error":"User does not have access to this library item"}"""
    private val gone = """{"id":"s","success":false,"error":"Media item not found"}"""

    private class Phone(val app: SignedInApp) {
        /** Runs when a session has been written to the phone's database. */
        @Volatile var onSessionSaved: () -> Unit = {}
        val clock = ServerClock(app.settings)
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
                        onSessionSaved()
                    }
                    "deleteById" -> sessions.removeIf { it.id == args[0] }
                    "deleteForItemForUser" -> sessions.removeIf { it.itemId == args[0] && it.userId == args[1] }
                    else -> Unit
                }
            },
            serverRecordDao = dao { name, _ -> if (name.startsWith("held")) emptyList<String>() else Unit },
            audioBookDao = dao { name, _ -> if (name == "getProgressStates") emptyList<Any>() else null },
            apiService = app.api,
            serverClock = clock,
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

        /** Played to its end with no server around. */
        fun finished(book: String) {
            listenedTo(book)
            rows.replaceAll { if (it.itemId == book) it.copy(currentTime = 3_599.6, isFinished = 1) else it }
            sessions.replaceAll { if (it.itemId == book) it.copy(currentTime = 3_599.6) else it }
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

    private val keptOwn = """{"id":"s","success":true,"progressSynced":false}"""

    private fun progress(at: Double, finished: Boolean = false) =
        200 to """{"libraryItemId":"book","currentTime":$at,"progress":0.5,"isFinished":$finished,"lastUpdate":1794694000000}"""

    private fun FakeAudiobookshelf.finishedRequests() =
        requests("/api/me/progress/book").count { it.method == "PATCH" && "\"isFinished\":true" in it.body }

    /**
     * A server with no progress for a book dates the spot when it arrives, so
     * the same finish sent again is older than what the server then has.
     */
    @Test
    fun `a finished mark that failed is sent again when the server still has our spot`() = onPhone { server, phone ->
        phone.finished("book")
        var held = progress(3_600.0)
        var patchAnswer = 500 to ""
        server.onProgress = { method, _ ->
            if (method != "PATCH") held else patchAnswer.also { if (it.first == 200) held = progress(3_600.0, finished = true) }
        }
        assertFalse(phone.flush())
        assertEquals(1, phone.unsent("book").first)

        // The spot landed. From here on the server refuses it as old.
        server.sessionFailures["book"] = keptOwn
        assertFalse(phone.flush())
        assertEquals(1, phone.unsent("book").first)

        patchAnswer = 200 to ""
        assertTrue(phone.flush())
        assertEquals(0 to 0, phone.unsent("book"))
        assertEquals(3, server.finishedRequests())
    }

    @Test
    fun `a finish the server refused for another device's progress is not forced on it`() {
        listOf(progress(1_200.0), progress(0.0), progress(3_600.0, finished = true), 404 to "").forEach { held ->
            onPhone { server, phone ->
                phone.finished("book")
                server.sessionFailures["book"] = keptOwn
                server.onProgress = { _, _ -> held }

                assertTrue(phone.flush())

                assertEquals(0 to 0, phone.unsent("book"))
                assertEquals(0, server.finishedRequests())
            }
        }
    }

    @Test
    fun `a refused finish waits when the server's progress cannot be read`() = onPhone { server, phone ->
        phone.finished("book")
        server.sessionFailures["book"] = keptOwn
        server.onProgress = { _, _ -> 500 to "" }

        assertFalse(phone.flush())

        // The listening landed. Only the finished spot is still to go.
        assertEquals(1 to 0, phone.unsent("book"))
        assertEquals(0, server.finishedRequests())
    }

    private val notOurs = """{"id":"s","success":false,"statusCode":403,"error":"Unauthorized"}"""

    /** What the server counts per session: a later delivery of an id replaces the earlier one. */
    private fun FakeAudiobookshelf.listened(refusing: Set<String>) = requests("/api/session/local-all")
        .flatMap { Regex(""""id":"([^"]+)","libraryItemId".*?"timeListening":([0-9.]+)""").findAll(it.body) }
        .associate { it.groupValues[1] to it.groupValues[2].toDouble() } - refusing

    @Test
    fun `listening under another user's session id goes once under a new id`() = onPhone { server, phone ->
        phone.listenedTo("book")
        server.onSession = { id -> notOurs.takeIf { id == "session-book" } }

        assertTrue(phone.flush())

        assertEquals(0 to 0, phone.unsent("book"))
        val renamed = phone.sessions.single()
        assertEquals(mapOf(renamed.id to 60.0), server.listened(refusing = setOf("session-book")))

        // Listening that carries on from there stays in the new session.
        phone.sessions[0] = renamed.copy(timeListening = 75.0)
        assertTrue(phone.flush())
        assertEquals(mapOf(renamed.id to 75.0), server.listened(refusing = setOf("session-book")))
    }

    @Test
    fun `only the unsent part of a partly sent session moves to the new id`() = onPhone { server, phone ->
        phone.listenedTo("book")
        phone.sessions[0] = phone.sessions[0].copy(syncedTimeListening = 45.0)
        server.onSession = { id -> notOurs.takeIf { id == "session-book" } }

        assertTrue(phone.flush())

        assertEquals(listOf(15.0), server.listened(refusing = setOf("session-book")).values.toList())
        assertEquals(75.0, phone.sessions.single().startTime, 0.0)
    }

    @Test
    fun `a new id that never got its answer is the one sent next time`() = onPhone { server, phone ->
        phone.listenedTo("book")
        server.onSession = { id -> if (id == "session-book") notOurs else "no answer" }
        assertFalse(phone.flush())

        assertEquals(1 to 1, phone.unsent("book"))
        val renamed = phone.sessions.single().id
        assertFalse(renamed == "session-book")

        server.onSession = null
        assertTrue(phone.flush())
        assertEquals(mapOf(renamed to 60.0), server.listened(refusing = setOf("session-book")))
        assertEquals(0 to 0, phone.unsent("book"))
    }

    @Test
    fun `a queued spot whose own id is another user's keeps the same new id every time`() = onPhone { server, phone ->
        phone.listenedTo("book")
        phone.sessions.clear()
        val ids = mutableListOf<String>()
        server.onSession = { id -> ids += id; if (id == ids[0]) notOurs else "no answer" }
        repeat(2) { assertFalse(phone.flush()) }
        assertEquals(listOf(ids[0], ids[1], ids[0], ids[1]), ids)
        assertFalse(ids[0] == ids[1])
        assertEquals(1, phone.unsent("book").first)
    }

    @Test
    fun `a refusal in words not known here keeps everything as it was`() = onPhone { server, phone ->
        phone.listenedTo("book")
        val before = phone.sessions.toList()
        server.sessionFailures["book"] = notOurs.replace("Unauthorized", "Not today")

        assertFalse(phone.flush())

        assertEquals(before, phone.sessions.toList())
        assertEquals(1 to 1, phone.unsent("book"))
        assertEquals(1, server.sessionSyncs.size)
    }

    private val created = 1_794_694_000_000L
    private fun created(at: Double, lastUpdate: Long = created) =
        200 to """{"libraryItemId":"book","currentTime":$at,"isFinished":false,"startedAt":$created,"lastUpdate":$lastUpdate}"""

    /** A newer session refused for its id while [Phone]'s older one lands. Answers the newer one as listened to. */
    private fun Phone.newerRefusedOlderLands(server: FakeAudiobookshelf, afterRead: String = keptOwn): OfflineListeningSessionEntity {
        listenedTo("book")
        val newer = olderSessionToo()
        server.onSession = { id ->
            val read = server.requests("/api/me/progress/book").isNotEmpty()
            when {
                id == newer.id -> notOurs
                read -> afterRead
                // The server creates its progress from the older one, once.
                id == "older" && server.sessionSyncs.size == 1 -> tookSpot
                else -> keptOwn
            }
        }
        return newer
    }

    private val tookSpot = """{"id":"s","success":true,"progressSynced":true}"""

    /** Adds a session heard at 40 s an hour before the one there is, which is returned. */
    private fun Phone.olderSessionToo(alreadySent: Boolean = false): OfflineListeningSessionEntity {
        val newer = sessions.single()
        sessions += newer.copy(
            id = "older", currentTime = 40.0, updatedAt = newer.updatedAt - 3_600_000,
            syncedTimeListening = if (alreadySent) newer.timeListening else 0.0,
        )
        return newer
    }

    private fun FakeAudiobookshelf.progressWrites() = requests("/api/me/progress/book").count { it.method == "PATCH" }

    /** The id, date and listening time of each session in the last sync. */
    private fun FakeAudiobookshelf.lastSync() = requests("/api/session/local-all").last().body.let { body ->
        fun all(field: String) = Regex(""""$field":"?([^",}]+)""").findAll(body).map { it.groupValues[1] }.toList()
        // The device info in the same request has none of these.
        Triple(all("id"), all("updatedAt").map { it.toLong() }, all("timeListening").map { it.toDouble() })
    }

    /**
     * The server takes the older of two sessions and refuses the newer one's
     * id. It dates the progress it creates by now, so the newer spot loses to
     * the phone's own older one when it goes again. It then goes dated as the
     * progress just read, which the server refuses if anything newer landed.
     */
    @Test
    fun `a newer spot does not lose to our own older session`() {
        listOf(
            created(40.0) to true,
            // Another device moved it since, or put it somewhere else.
            created(40.0, lastUpdate = created + 5_000) to false,
            created(700.0) to false,
        ).forEach { (answer, goesAgain) ->
            onPhone { server, phone ->
                val newer = phone.newerRefusedOlderLands(server)
                server.onProgress = { _, _ -> answer }

                assertTrue(phone.flush())

                assertEquals(if (goesAgain) 3 else 2, server.sessionSyncs.size)
                assertEquals(0, server.progressWrites())
                assertEquals(0 to 0, phone.unsent("book"))
                if (goesAgain) {
                    val (ids, dates, listened) = server.lastSync()
                    val renamed = newer.underNewId("user-1").id
                    assertEquals(listOf(renamed, renamed), ids)
                    // Its own date goes last, so the listening stays on its own day.
                    assertEquals(listOf(created, 1_794_693_600_000L), dates)
                    assertEquals(listOf(60.0, 60.0), listened)
                }
            }
        }
    }

    @Test
    fun `a finish does not lose to our own older session`() = onPhone { server, phone ->
        val newer = phone.newerRefusedOlderLands(server)
        phone.finished("book")
        phone.olderSessionToo()
        assertEquals(newer.id, phone.sessions.first().id)
        server.onProgress = { method, _ -> if (method == "PATCH") 200 to "" else created(40.0) }
        assertTrue(phone.flush())
        assertEquals(1, server.finishedRequests())
        assertEquals(0 to 0, phone.unsent("book"))
    }

    /** Two devices can stop at the same place. Only an older session this delivery saw land is ours. */
    @Test
    fun `another device's new progress where an older session of ours stopped stands`() {
        for (finished in listOf(false, true)) for (idRefused in listOf(false, true)) for (alreadySent in listOf(false, true)) {
            onPhone { server, phone ->
                val case = "finished $finished, id refused $idRefused, older already sent $alreadySent"
                if (finished) phone.finished("book") else phone.listenedTo("book")
                val newer = phone.olderSessionToo(alreadySent)
                server.onSession = { id -> if (idRefused && id == newer.id) notOurs else keptOwn }
                server.onProgress = { method, _ -> if (method == "PATCH") 200 to "" else created(40.0) }

                assertTrue(case, phone.flush())

                assertEquals(case, if (idRefused) 2 else 1, server.sessionSyncs.size)
                assertEquals(case, 0, server.progressWrites())
                assertEquals(case, 0 to 0, phone.unsent("book"))
            }
        }
    }

    @Test
    fun `an app that never saw the older session land leaves the server's spot, and the time still counts once`() = onPhone { server, phone ->
        phone.listenedTo("book")
        val newer = phone.olderSessionToo()
        server.onSession = { id -> if (id == newer.id) notOurs else if (server.sessionSyncs.size == 1) tookSpot else "no answer" }
        server.onProgress = { _, _ -> created(40.0) }
        assertFalse(phone.flush())
        assertEquals(1 to 2, phone.unsent("book"))

        server.onSession = { keptOwn }
        assertTrue(phone.flush())
        assertEquals(3, server.sessionSyncs.size)
        assertEquals(0, server.progressWrites())
        assertEquals(0 to 0, phone.unsent("book"))
        assertEquals(
            mapOf(newer.underNewId("user-1").id to 60.0, "older" to 60.0),
            server.listened(refusing = setOf(newer.id)),
        )
    }

    @Test
    fun `the date sent again is the server's own when the phone's clock is wrong`() = onPhone { server, phone ->
        // The phone runs a day ahead.
        val (phoneMs, serverDate) = 1_794_780_000_500L to java.util.Date(1_794_780_000_000L - 86_400_000L)
        phone.clock.observe(
            Response.Builder().request(Request.Builder().url(server.url).build()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").headers(Headers.Builder().set("Date", serverDate).build())
                .sentRequestAtMillis(phoneMs).receivedResponseAtMillis(phoneMs).build(),
            elapsedNowMs = 0L,
        )
        phone.newerRefusedOlderLands(server)
        server.onProgress = { _, _ -> created(40.0) }
        assertTrue(phone.flush())
        assertEquals(listOf(created, 1_794_693_600_000L - 86_400_000L), server.lastSync().second)
    }

    @Test
    fun `a newer spot that gets no answer when it goes again stays queued`() = onPhone { server, phone ->
        phone.newerRefusedOlderLands(server, afterRead = "no answer")
        server.onProgress = { _, _ -> created(40.0) }
        assertFalse(phone.flush())
        assertEquals(1 to 0, phone.unsent("book"))
        assertEquals(0, server.progressWrites())
    }

    // ─── Another user signs in while a delivery runs ─────────────────────

    private fun Phone.otherUserSignsIn(server: FakeAudiobookshelf) = runBlocking {
        assertTrue(app.api.loginWithToken(server.url, FakeAudiobookshelf.API_KEY))
        assertEquals(FakeAudiobookshelf.API_KEY_USER, app.settings.getAuthUserId())
    }

    private fun FakeAudiobookshelf.sentAsOtherUser() = seen.filter {
        it.bearer == FakeAudiobookshelf.API_KEY && (it.path == "/api/session/local-all" || it.method == "PATCH")
    }.map { it.path }

    private fun Phone.partlySent() {
        listenedTo("book")
        sessions[0] = sessions[0].copy(syncedTimeListening = 45.0)
    }

    @Test
    fun `a user who signs in before the first send is not sent the last user's listening`() = onPhone { server, phone ->
        phone.partlySent()
        val before = phone.sessions.toList()
        server.onSession = { notOurs }
        server.beforePingAnswer = { server.beforePingAnswer = {}; phone.otherUserSignsIn(server) }

        assertFalse(phone.flush())

        assertEquals(FakeAudiobookshelf.API_KEY_USER, phone.app.settings.getAuthUserId())
        assertEquals(emptyList<String>(), server.sentAsOtherUser())
        assertEquals(before, phone.sessions.toList())
        assertEquals(1 to 1, phone.unsent("book"))
    }

    @Test
    fun `an answer that arrives after another user signed in changes nothing on the phone`() {
        listOf(notOurs, refused, gone, keptOwn).forEach { answer ->
            onPhone { server, phone ->
                phone.partlySent()
                val before = phone.sessions.toList()
                server.onSession = { phone.otherUserSignsIn(server); answer }

                assertFalse(phone.flush())

                assertEquals(emptyList<String>(), server.sentAsOtherUser())
                assertEquals(before, phone.sessions.toList())
                assertEquals(1 to 1, phone.unsent("book"))
                assertFalse(phone.repository.serverSaidGone("book"))
            }
        }
    }

    @Test
    fun `a user who signs in just before the new id goes out is not sent it`() = onPhone { server, phone ->
        phone.listenedTo("book")
        server.onSession = { id -> notOurs.takeIf { id == "session-book" } }
        phone.onSessionSaved = { phone.onSessionSaved = {}; phone.otherUserSignsIn(server) }

        assertFalse(phone.flush())

        assertEquals(emptyList<String>(), server.sentAsOtherUser())
        assertEquals(1 to 1, phone.unsent("book"))
        assertEquals("user-1", phone.sessions.single().userId)
    }

    @Test
    fun `a user who signs in while the server's progress is read gets no write`() {
        onPhone { server, phone ->
            phone.finished("book")
            server.sessionFailures["book"] = keptOwn
            server.onProgress = { method, _ ->
                if (method == "GET") phone.otherUserSignsIn(server)
                progress(3_600.0)
            }
            assertFalse(phone.flush())
            assertEquals(emptyList<String>(), server.sentAsOtherUser())
            assertEquals(1, phone.unsent("book").first)
        }
        onPhone { server, phone ->
            phone.newerRefusedOlderLands(server)
            server.onProgress = { _, _ -> phone.otherUserSignsIn(server); created(40.0) }
            assertFalse(phone.flush())
            assertEquals(emptyList<String>(), server.sentAsOtherUser())
            assertEquals(1, phone.unsent("book").first)
        }
    }

    @Test
    fun `a user the phone has to ask the server for is delivered, and one it cannot find is not`() = onPhone { server, phone ->
        phone.listenedTo("book")
        suspend fun forgetUser() = phone.app.settings.run {
            val token = getAuthToken()!!
            saveAuthToken(token, server.url, getSessionTokens(token))
            assertEquals(null, getAuthUserId())
        }
        forgetUser()
        assertTrue(phone.flush())
        assertEquals(0 to 0, phone.unsent("book"))
        assertEquals(1, server.sessionSyncs.size)

        phone.listenedTo("book")
        forgetUser()
        server.expireAccessTokens()
        server.onRefresh = { 500 to "" }
        assertFalse(phone.flush())
        assertEquals(1 to 1, phone.unsent("book"))
        assertEquals(1, server.sessionSyncs.size)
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
