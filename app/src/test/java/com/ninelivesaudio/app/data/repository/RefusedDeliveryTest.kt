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
import com.ninelivesaudio.app.data.remote.SessionTokens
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

    private fun onPhone(generation: Generation = Generation.RENEWABLE_ONLY, block: suspend (FakeAudiobookshelf, Phone) -> Unit) =
        FakeAudiobookshelf(generation).use { server ->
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

    /** Adds a session heard at 40 s an hour before the one there is. */
    private fun Phone.olderSessionToo() {
        val newer = sessions.single()
        sessions += newer.copy(id = "older", currentTime = 40.0, updatedAt = newer.updatedAt - 3_600_000)
    }

    /**
     * One book's progress the way Audiobookshelf keeps it: dated by arrival
     * when a session creates it, then moved only by a session at least as new.
     * Session ids in [taken] are another user's.
     */
    private inner class ServerBook(private val server: FakeAudiobookshelf, private val taken: Set<String> = emptySet()) {
        val arrivals = 1_794_694_000_000L
        var at: Double? = null
        var date = 0L
        var finished = false
        /** Answers one session in place of the book. Null from it means answer normally. */
        var instead: (id: String) -> String? = { null }
        var patchStatus = 200

        /**
         * Makes the book one with progress at 1 s on a server 5 hours behind
         * UTC (seen on 2.39.0 and 3.0.1): a session's date is stored 5 hours
         * early, its end spot finishes the book, and a mark on a finished
         * book saves nothing.
         */
        fun behindUtc() = apply { at = 1.0; date = 1_794_600_000_000L; lagMs = 5 * 3_600_000L }
        private var lagMs = 0L

        init {
            server.onSession = { id -> instead(id) ?: if (id in taken) notOurs else land(id) }
            server.onProgress = { method, _ ->
                if (method == "PATCH" && patchStatus == 200 && !(finished && lagMs > 0)) { finished = true; at = 3_600.0; date = arrivals }
                when {
                    method == "PATCH" -> patchStatus to ""
                    at == null -> 404 to ""
                    else -> 200 to """{"libraryItemId":"book","currentTime":$at,"isFinished":$finished,"lastUpdate":$date}"""
                }
            }
        }

        fun land(id: String): String {
            val (position, updatedAt) = Regex(""""id":"$id",.*?"currentTime":([0-9.]+).*?"updatedAt":([0-9]+)""")
                .find(server.syncs().last().body)!!.destructured
            val takes = at == null || updatedAt.toLong() >= date
            if (takes) {
                date = if (at == null) arrivals else updatedAt.toLong() - lagMs
                at = position.toDouble()
                if (lagMs > 0) finished = position.toDouble() > 3_590
            }
            return """{"id":"$id","success":true,"progressSynced":$takes}"""
        }
    }

    private fun FakeAudiobookshelf.syncs() = requests("/api/session/local-all")

    /** The session ids of each sync, in order. */
    private fun FakeAudiobookshelf.sentIds() =
        syncs().map { sync -> Regex(""""id":"([^"]+)","libraryItemId"""").findAll(sync.body).map { it.groupValues[1] }.toList() }

    private fun newId(id: String) = OfflineListeningSessionEntity(id, "book", startedAt = 0, updatedAt = 0).underNewId("user-1").id

    @Test
    fun `the newest spot is settled before older listening goes, whoever's the ids are`() {
        listOf(emptySet(), setOf("session-book"), setOf("older"), setOf("session-book", "older")).forEach { taken ->
            for (finished in listOf(false, true)) onPhone { server, phone ->
                if (finished) phone.finished("book") else phone.listenedTo("book")
                phone.olderSessionToo()
                val book = ServerBook(server, taken)

                assertTrue(phone.flush())

                val order = listOf("session-book", "older").flatMap { if (it in taken) listOf(it, newId(it)) else listOf(it) }
                assertEquals(order.map(::listOf), server.sentIds())
                assertEquals(if (finished) 3_600.0 else 90.0, book.at!!, 0.0)
                assertEquals(finished, book.finished)
                assertEquals(if (finished) 1 else 0, server.finishedRequests())
                assertEquals(listOf(60.0, 60.0), server.listened(refusing = taken).values.toList())
                assertEquals(0 to 0, phone.unsent("book"))
            }
        }
    }

    @Test
    fun `another device's progress stands, before the delivery and between its requests`() {
        for (behindUtc in listOf(false, true)) for (between in listOf(false, true)) for (finished in listOf(false, true)) onPhone { server, phone ->
            if (finished) phone.finished("book") else phone.listenedTo("book")
            phone.olderSessionToo()
            val book = ServerBook(server, taken = setOf("session-book"))
            if (behindUtc) book.behindUtc()
            fun otherDevice() { book.at = 700.0; book.finished = false; book.date = book.arrivals + 5_000 }
            if (between) book.instead = { id -> if (id == "older") otherDevice(); null } else otherDevice()

            assertTrue(phone.flush())

            assertEquals(700.0, book.at!!, 0.0)
            assertFalse(book.finished)
            assertEquals(0 to 0, phone.unsent("book"))
        }
    }

    @Test
    fun `older listening that gets no answer or is refused keeps the whole book for the next try`() {
        listOf("no answer", refused).forEach { answer ->
            onPhone { server, phone ->
                phone.finished("book")
                phone.olderSessionToo()
                val book = ServerBook(server, taken = setOf("session-book"))
                book.instead = { id -> answer.takeIf { id == "older" } }
                assertFalse(phone.flush())
                assertEquals(1 to 1, phone.unsent("book"))

                book.instead = { null }
                phone.repository.deliverAndReadServerProgress("book")
                assertEquals(0 to 0, phone.unsent("book"))
                assertTrue(book.finished)
                assertEquals(3_600.0, book.at!!, 0.0)
                assertEquals(mapOf(newId("session-book") to 60.0, "older" to 60.0), server.listened(refusing = setOf("session-book")))
            }
        }
    }

    @Test
    fun `a book that is gone at either request is dropped`() {
        for (at in listOf("session-book", "older")) for (finished in listOf(false, true)) onPhone { server, phone ->
            if (finished) phone.finished("book") else phone.listenedTo("book")
            phone.olderSessionToo()
            ServerBook(server).instead = { id -> gone.takeIf { id == at } }
            assertTrue(phone.flush())
            assertEquals(0 to 0, phone.unsent("book"))
            assertTrue(phone.repository.serverSaidGone("book"))
            assertEquals(0, server.finishedRequests())
        }
    }

    @Test
    fun `a finish survives an older session that lands over it`() {
        for (taken in listOf(emptySet(), setOf("session-book"))) onPhone { server, phone ->
            phone.finished("book")
            phone.olderSessionToo()
            val book = ServerBook(server, taken).behindUtc()

            assertTrue(phone.flush())

            assertTrue(book.finished)
            assertEquals(3_600.0, book.at!!, 0.0)
            assertEquals(1, server.finishedRequests())
            assertEquals(listOf(60.0, 60.0), server.listened(refusing = taken).values.toList())
            assertEquals(0 to 0, phone.unsent("book"))
        }
    }

    @Test
    fun `a finish waits for an older session that landed over it without an answer`() = onPhone { server, phone ->
        phone.finished("book")
        phone.olderSessionToo()
        val book = ServerBook(server).behindUtc()
        book.instead = { id -> if (id == "older") { book.land(id); "no answer" } else null }
        assertFalse(phone.flush())
        assertEquals(40.0, book.at!!, 0.0)
        assertEquals(1 to 1, phone.unsent("book"))
        assertEquals(0, server.finishedRequests())

        book.instead = { null }
        assertTrue(phone.flush())
        assertTrue(book.finished)
        assertEquals(3_600.0, book.at!!, 0.0)
        assertEquals(0 to 0, phone.unsent("book"))
        assertEquals(mapOf("session-book" to 60.0, "older" to 60.0), server.listened(refusing = emptySet()))
    }

    @Test
    fun `a mark that failed after the older session landed goes on the next try, unless another device came in`() {
        for (behindUtc in listOf(false, true)) for (otherDevice in listOf(false, true)) onPhone { server, phone ->
            phone.finished("book")
            phone.olderSessionToo()
            val book = ServerBook(server)
            if (behindUtc) book.behindUtc()
            book.patchStatus = 500
            assertFalse(phone.flush())
            // Behind UTC the older spot won. Elsewhere the end spot stands.
            assertEquals(if (behindUtc) 40.0 else 3_600.0, book.at!!, 0.0)
            assertFalse(book.finished)
            assertEquals(1 to 0, phone.unsent("book"))

            book.patchStatus = 200
            if (otherDevice) { book.at = 700.0; book.date = book.arrivals + 5_000 }
            assertTrue(phone.flush())
            assertEquals(!otherDevice, book.finished)
            assertEquals(if (otherDevice) 700.0 else 3_600.0, book.at!!, 0.0)
            assertEquals(if (otherDevice) 1 else 2, server.finishedRequests())
            assertEquals(mapOf("session-book" to 60.0, "older" to 60.0), server.listened(refusing = emptySet()))
            assertEquals(0 to 0, phone.unsent("book"))
        }
    }

    /** The other device's own offline listening can arrive in between, dated too early as well. */
    @Test
    fun `a finish the server turned down is not marked because an older session landed`() = onPhone { server, phone ->
        phone.finished("book")
        phone.olderSessionToo()
        val book = ServerBook(server).behindUtc()
        book.at = 700.0
        book.date = book.arrivals + 5_000
        book.instead = { id -> if (id == "older") book.date = 1_794_600_000_000L; null }
        assertTrue(phone.flush())
        assertEquals(40.0, book.at!!, 0.0)
        assertEquals(0, server.finishedRequests())
    }

    @Test
    fun `a finish waits when the server cannot be read after the older session`() = onPhone { server, phone ->
        phone.finished("book")
        phone.olderSessionToo()
        val book = ServerBook(server)
        val answers = server.onProgress
        server.onProgress = { _, _ -> 500 to "" }
        assertFalse(phone.flush())
        assertEquals(1 to 0, phone.unsent("book"))
        assertEquals(0, server.finishedRequests())

        server.onProgress = answers
        assertTrue(phone.flush())
        assertTrue(book.finished)
    }

    /** The stop queued its spot just before its session, as the player does. The track sum can run short. */
    @Test
    fun `a finish whose mark fails is not lost, also when it stopped short of the book's length`() = onPhone { server, phone ->
        phone.finished("book")
        phone.olderSessionToo()
        phone.rows.replaceAll { it.copy(currentTime = 3_597.0) }
        phone.sessions.replaceAll { if (it.id == "older") it else it.copy(currentTime = 3_597.0, updatedAt = it.updatedAt + 1_005) }
        val book = ServerBook(server, taken = setOf("session-book"))
        book.patchStatus = 500
        repeat(2) { assertFalse(phone.flush()) }
        // The older session landed before the mark was tried.
        assertEquals(1 to 0, phone.unsent("book"))

        book.patchStatus = 200
        assertTrue(phone.flush())
        assertEquals(3, server.finishedRequests())
        assertTrue(book.finished)
        assertEquals(0 to 0, phone.unsent("book"))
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
    fun `a user who signs in while the server's progress is read gets no write`() = onPhone { server, phone ->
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

    @Test
    fun `a user who signs in between the check and the request is not sent it`() = onPhone { server, phone ->
        phone.listenedTo("book")
        // The ping is the last thing before the check, which reads the user id.
        server.beforePingAnswer = {
            server.beforePingAnswer = {}
            phone.app.prefs.afterRead = { key ->
                if ("user" in key.lowercase()) { phone.app.prefs.afterRead = {}; phone.otherUserSignsIn(server) }
            }
        }
        assertFalse(phone.flush())
        assertEquals(FakeAudiobookshelf.API_KEY_USER, phone.app.settings.getAuthUserId())
        assertEquals(emptyList<String>(), server.sentAsOtherUser())
        assertEquals(1 to 1, phone.unsent("book"))
    }

    /** A sign-in puts its token in use first and stores it, without the old user id, after. */
    @Test
    fun `a sign-in that is only half done is not sent the last user's listening`() {
        // With the other user's lasting token, and with one that is renewed.
        listOf(null, SessionTokens(FakeAudiobookshelf.API_KEY, refreshToken = "other")).forEach { tokens ->
            onPhone { server, phone ->
                phone.listenedTo("book")
                phone.app.auth.setToken(FakeAudiobookshelf.API_KEY, server.url, tokens)
                assertFalse(phone.flush())
                assertEquals(emptyList<String>(), server.sentAsOtherUser())
                assertEquals(1 to 1, phone.unsent("book"))
            }
        }
    }

    @Test
    fun `a token that runs out during a delivery is renewed, and the lasting kinds just go`() {
        // Before the first request, and between the spot and its finished mark.
        for (spotLanded in listOf(false, true)) onPhone { server, phone ->
            phone.finished("book")
            phone.olderSessionToo()
            val book = ServerBook(server)
            if (spotLanded) book.instead = { server.expireAccessTokens(); book.instead = { null }; null } else server.expireAccessTokens()
            assertTrue(phone.flush())
            assertEquals(0 to 0, phone.unsent("book"))
            assertTrue(book.finished)
            assertEquals(1, server.requests("/auth/refresh").size)
        }
        onPhone { server, phone ->
            phone.finished("book")
            phone.rows.replaceAll { it.copy(userId = FakeAudiobookshelf.API_KEY_USER) }
            phone.sessions.replaceAll { it.copy(userId = FakeAudiobookshelf.API_KEY_USER) }
            phone.otherUserSignsIn(server)
            assertTrue(phone.flush())
            assertEquals(listOf("/api/session/local-all", "/api/me/progress/book"), server.sentAsOtherUser())
        }
        onPhone(Generation.LEGACY) { server, phone ->
            phone.finished("book")
            assertTrue(phone.flush())
            assertEquals(0 to 0, phone.unsent("book"))
            assertEquals(1, server.finishedRequests())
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
