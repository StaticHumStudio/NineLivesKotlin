package com.ninelivesaudio.app.service.download

import com.ninelivesaudio.app.domain.model.AudioBook
import com.ninelivesaudio.app.domain.model.DownloadStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.random.Random

/** A stopped track continues only when the server confirms it is the same file, and starts over otherwise. */
class PartialTrackTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val old = Random(1).nextBytes(400_000)
    private val server = FakeServer(old, "W/\"old\"")
    private lateinit var dir: File

    @Before
    fun setUp() {
        dir = tempFolder.newFolder("book")
    }

    /** Serves one file like Audiobookshelf does, or like the broken proxies in front of it. */
    private class FakeServer(var file: ByteArray, var etag: String?) {
        var ignoresRange = false
        var ignoresIfRange = false
        var cutAfter: Int? = null
        var status: Int? = null
        /** The most bytes one 206 carries. Also answers 206 when no range was asked for. */
        var cap: Int? = null
        /** Bytes a 206 body has beyond (or short of) its Content-Range, with no Content-Length. */
        var bodyOff = 0
        val requests = mutableListOf<Request>()

        val client = OkHttpClient.Builder().addInterceptor { chain -> answer(chain.request()) }.build()

        private fun answer(request: Request): Response {
            requests += request
            val response = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("")
            etag?.let { response.header("ETag", it) }
            val from = request.header("Range")?.removePrefix("bytes=")?.removeSuffix("-")?.toInt()
                ?.takeUnless { ignoresRange || (!ignoresIfRange && request.header("If-Range") != etag) }
            status?.let { return response.code(it).body(body(ByteArray(0))).build() }
            if (from == null && cap == null) return response.code(200).body(body(file)).build()
            val first = from ?: 0
            if (first >= file.size) {
                return response.code(416).header("Content-Range", "bytes */${file.size}").body(body(ByteArray(0))).build()
            }
            val end = minOf(file.size, first + (cap ?: file.size))
            val sent = file.copyOfRange(first, end).let { it.copyOf(it.size + bodyOff) }
            return response.code(206).header("Content-Range", "bytes $first-${end - 1}/${file.size}")
                .body(body(sent, announced = bodyOff == 0)).build()
        }

        private fun body(bytes: ByteArray, announced: Boolean = true) = object : ResponseBody() {
            var left = cutAfter ?: Int.MAX_VALUE
            val source = object : ForwardingSource(Buffer().write(bytes)) {
                override fun read(sink: Buffer, byteCount: Long): Long {
                    if (left <= 0) throw IOException("connection lost")
                    return super.read(sink, minOf(byteCount, left.toLong())).also { if (it > 0) left -= it.toInt() }
                }
            }.buffer()
            override fun contentLength() = if (announced) bytes.size.toLong() else -1L
            override fun contentType(): MediaType? = null
            override fun source(): BufferedSource = source
        }
    }

    private fun track(itemId: String = "item", ino: String = "7") = PartialTrack(dir, "book.m4b", itemId, ino)
    private val part get() = File(dir, "book.m4b.part")
    private val note get() = File(dir, partialNoteName("book.m4b"))

    private fun fetch(track: PartialTrack = track(), onBytes: suspend (Long) -> Boolean = { true }) = runBlocking {
        fetchTrack(server.client, Request.Builder().url("http://abs.test/file").build(), track, 50_000, onBytes)
    }

    /** Stop the way a pause does, once [bytes] arrived. */
    private fun stopAfter(bytes: Long) {
        runCatching { fetch { if (it >= bytes) throw CancellationException("paused") else true } }
        assertTrue(track().keepIfUsable() >= bytes)
        server.requests.clear()
    }

    private fun assertFinishedAs(expected: ByteArray) = assertArrayEquals(expected, part.readBytes())

    @Test
    fun `a paused track asks only for the rest and shows where it was`() {
        stopAfter(200_000)
        val kept = part.length()

        val seen = mutableListOf<Long>()
        assertTrue(fetch { seen += it; true })

        assertFinishedAs(old)
        assertEquals(listOf("bytes=$kept-"), server.requests.map { it.header("Range") })
        assertEquals("W/\"old\"", server.requests.single().header("If-Range"))
        assertEquals(kept, seen.first())
    }

    @Test
    fun `a server that ignores Range sends the whole file and nothing is glued`() {
        stopAfter(200_000)
        server.ignoresRange = true
        assertTrue(fetch())
        assertFinishedAs(old)
    }

    @Test
    fun `a file replaced on the server starts over, at any size`() {
        for (size in listOf(400_000, 500_000, 100_000)) {
            for (blindProxy in listOf(false, true)) {
                server.file = old
                server.etag = "W/\"old\""
                stopAfter(200_000)
                val new = Random(size).nextBytes(size)
                server.file = new
                server.etag = "W/\"new\""
                server.ignoresIfRange = blindProxy
                assertTrue(fetch())
                assertFinishedAs(new)
                server.ignoresIfRange = false
                track().discard()
            }
        }
    }

    @Test
    fun `an answer that is not exactly the rest of the same file is refused`() {
        val resume = ResumePoint(100, "\"a\"", 1_000)
        fun answer(code: Int = 206, etag: String? = "\"a\"", range: String? = "bytes 100-999/1000", encoding: String? = null, length: Long = -1) =
            Response.Builder().request(Request.Builder().url("http://abs.test/").build())
                .protocol(Protocol.HTTP_1_1).message("").code(code)
                .apply { etag?.let { header("ETag", it) } }
                .apply { range?.let { header("Content-Range", it) } }
                .apply { encoding?.let { header("Content-Encoding", it) } }
                .build()
                .let { it.newBuilder().body(object : ResponseBody() {
                    override fun contentLength() = length
                    override fun contentType(): MediaType? = null
                    override fun source(): BufferedSource = Buffer()
                }).build() }

        assertTrue(continuesFrom(answer(), resume))
        assertFalse(continuesFrom(answer(code = 200), resume))
        assertFalse(continuesFrom(answer(etag = "\"b\""), resume))
        assertFalse(continuesFrom(answer(etag = null), resume))
        assertFalse(continuesFrom(answer(range = null), resume))
        assertFalse(continuesFrom(answer(range = "bytes 99-999/1000"), resume))
        assertFalse(continuesFrom(answer(range = "bytes 100-1000/1001"), resume))
        assertFalse(continuesFrom(answer(range = "bytes 100-999/*"), resume))
        assertFalse(continuesFrom(answer(encoding = "gzip"), resume))
        assertTrue(continuesFrom(answer(length = 900), resume))
        assertFalse(continuesFrom(answer(length = 899), resume))
        assertFalse(continuesFrom(answer(length = 901), resume))
    }

    @Test
    fun `a track that was already complete is confirmed with one byte`() {
        assertTrue(fetch())
        server.requests.clear()
        assertTrue(fetch())
        assertFinishedAs(old)
        assertEquals("bytes=${old.size - 1}-", server.requests.single().header("Range"))
    }

    @Test
    fun `bytes past the last safe point are dropped after a crash`() {
        stopAfter(200_000)
        val safe = part.length()
        part.appendBytes(ByteArray(30_000))
        assertTrue(fetch())
        assertFinishedAs(old)
        assertEquals("bytes=$safe-", server.requests.single().header("Range"))
    }

    @Test
    fun `safe points are noted while the track downloads`() {
        var noted = 0L
        runCatching {
            fetch {
                if (it >= 200_000) noted = Regex("\"safeBytes\":(\\d+)").find(note.readText())!!.groupValues[1].toLong()
                it < 200_000
            }
        }
        assertTrue("only $noted bytes were safe", noted >= 150_000)
    }

    @Test
    fun `a partial without a matching readable note starts over`() {
        val spoilers = listOf<() -> Unit>(
            { note.delete() },
            { note.writeText("{\"itemId\":\"it") },
            { part.writeBytes(ByteArray(10)) },
        )
        for (spoil in spoilers) {
            stopAfter(200_000)
            spoil()
            assertTrue(fetch())
            assertNull(server.requests.single().header("Range"))
            assertFinishedAs(old)
            track().discard()
        }
    }

    @Test
    fun `another book's or file's partial under the same name is not continued`() {
        for (other in listOf(track(itemId = "other"), track(ino = "8"))) {
            stopAfter(200_000)
            assertTrue(fetch(other))
            assertNull(server.requests.single().header("Range"))
            assertFinishedAs(old)
            other.discard()
        }
    }

    @Test
    fun `without a version from the server nothing is kept`() {
        server.etag = null
        runCatching { fetch { if (it >= 200_000) throw CancellationException("paused") else true } }
        assertEquals(0L, track().keepIfUsable())
        assertEquals(emptyList<String>(), dir.list()!!.toList())
    }

    @Test
    fun `a lost connection or a refused sign in keeps what arrived`() {
        server.cutAfter = 200_000
        assertTrue(runCatching { fetch() }.exceptionOrNull() is IOException)
        val kept = track().keepIfUsable()
        assertEquals(200_000L, kept)

        server.cutAfter = null
        server.status = 401
        assertTrue(runCatching { fetch() }.exceptionOrNull() is IOException)
        assertEquals(kept, track().keepIfUsable())

        server.status = null
        assertTrue(fetch())
        assertFinishedAs(old)
    }

    @Test
    fun `a server that caps each answer never gets a short file accepted`() {
        stopAfter(100_000)
        server.cap = 90_000
        var kept = part.length()
        var result = runCatching { fetch() }
        var shortAnswers = 0
        while (result.isFailure && shortAnswers < 10) {
            assertTrue(result.exceptionOrNull() is IOException)
            assertEquals(kept + 90_000, track().keepIfUsable())
            kept = part.length()
            shortAnswers++
            result = runCatching { fetch() }
        }
        assertTrue(result.getOrThrow())
        assertEquals(3, shortAnswers)
        assertFinishedAs(old)
    }

    @Test
    fun `part of a file nobody asked for is refused`() {
        server.cap = 100_000
        assertTrue(runCatching { fetch() }.exceptionOrNull() is IOException)
        assertEquals(emptyList<String>(), dir.list()!!.toList())
    }

    @Test
    fun `a rest shorter than announced is not accepted and continues later`() {
        stopAfter(200_000)
        val kept = part.length()
        server.bodyOff = -1_000
        assertTrue(runCatching { fetch() }.exceptionOrNull() is IOException)
        assertTrue(track().keepIfUsable() > kept)

        server.bodyOff = 0
        assertTrue(fetch())
        assertFinishedAs(old)
    }

    @Test
    fun `a rest longer than announced drops the track`() {
        stopAfter(200_000)
        server.bodyOff = 1_000
        assertTrue(runCatching { fetch() }.exceptionOrNull() is IOException)
        assertEquals(emptyList<String>(), dir.list()!!.toList())
    }

    @Test
    fun `a full disk drops the partial and its note`() {
        val full = File("/dev/full")
        assumeTrue(full.exists())
        Files.createSymbolicLink(part.toPath(), full.toPath())
        assertTrue(runCatching { fetch() }.exceptionOrNull() is PartialStorageException)
        assertEquals(emptyList<String>(), dir.list()!!.toList())
    }

    @Test
    fun `an old note does not survive a fresh start`() {
        for (writable in listOf(true, false)) {
            server.file = old
            server.etag = "W/\"old\""
            stopAfter(200_000)
            if (!writable) assertTrue(note.setWritable(false))
            server.file = Random(2).nextBytes(400_000)
            server.etag = "W/\"new\""
            var atStart: String? = null
            var first = true
            assertTrue(fetch {
                if (first) atStart = note.takeIf { it.exists() }?.readText()
                first = false
                true
            })
            assertFalse("old note left: $atStart", atStart.orEmpty().contains("old"))
            assertFinishedAs(server.file)
            track().discard()
        }
    }

    // ─── Leftovers ───────────────────────────────────────────────────────────

    private fun partial(folder: File, name: String, itemId: String) {
        folder.mkdirs()
        PartialTrack(folder, name, itemId, "1").open(0, "\"a\"", 100, 50).apply { write(ByteArray(60), 60) }.close()
    }

    @Test
    fun `cancel in a user's folder takes only this book's noted partials`() {
        val root = tempFolder.newFolder("Audiobooks")
        val folder = File(root, "Moby-Dick")
        partial(folder, "01.mp3", "A")
        partial(folder, "02.mp3", "B")
        File(folder, "holiday.zip.part").writeText("someone else's")
        File(folder, "00.mp3").writeText("finished")

        assertEquals(2, removeOwnPartials(DownloadLocation(root, folder, rootIsAppOwned = false), "A"))

        assertEquals(
            setOf("00.mp3", "02.mp3.part", partialNoteName("02.mp3"), "holiday.zip.part"),
            folder.list()!!.toSet(),
        )
    }

    @Test
    fun `the sweep removes only partials no download will continue`() = runBlocking {
        val root = tempFolder.newFolder("Audiobookshelf")
        for (id in listOf("paused", "failed", "norow", "nobook", "done", "running")) partial(File(root, id), "b.m4b", id)
        val rows = mapOf(
            "paused" to DownloadStatus.Paused, "failed" to DownloadStatus.Failed,
            "nobook" to DownloadStatus.Paused, "done" to DownloadStatus.Completed,
        )
        val reads = object : FolderReads {
            override suspend fun book(id: String) = AudioBook(id = id, title = id).takeIf { id != "nobook" }
            override suspend fun books(ids: List<String>) = ids.mapNotNull { book(it) }
            override suspend fun filePathBookIdsExcept(audioBookId: String) = emptyList<String>()
            override suspend fun localPathsExcept(audioBookId: String) = emptyList<String>()
            override suspend fun downloadRows() = rows.map { DownloadOwnerRow(it.key, it.value.ordinal) }
            override fun plannedLocation(book: AudioBook, startedWriting: Boolean) = error("not needed")
            override fun storedLocation(localPath: String) = null
            override suspend fun contentPathsExcept(audioBookId: String) = emptyMap<String, String>()
            override fun contentTrackFile(uri: String) = null
        }
        val ownership = DownloadOwnership()
        val row = com.ninelivesaudio.app.domain.model.DownloadItem(id = "d", audioBookId = "running")
        ownership.claim("d", "running", { File(root, "running") }, { row.copy(status = DownloadStatus.Queued) }, {})

        assertEquals(6, sweepLeftoverPartials(reads, ownership, listOf(root)))

        assertEquals(setOf("paused", "failed", "running"), root.list()!!.toSet())
    }
}
