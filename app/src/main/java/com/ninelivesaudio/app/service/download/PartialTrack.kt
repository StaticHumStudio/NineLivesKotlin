package com.ninelivesaudio.app.service.download

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.Request
import okhttp3.Response
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption

// ─── Half downloaded tracks ───────────────────────────────────────────────
//
// A stopped download keeps its `.part` file and asks the server for the rest
// later. A corrupted book is worse than a restarted download, so the bytes on
// disk only count when a note beside them says what they are, and the server
// confirms it still has that same file. Any doubt starts the track over.

/** Bytes between two safe points. A killed app or a dead battery loses at most this much. */
internal const val PARTIAL_SAFE_POINT_BYTES = 16L * 1024 * 1024

private const val BUFFER_SIZE = 81_920 // 80 KB

/**
 * What the note beside a `.part` file says about it.
 *
 * [itemId] and [ino] name the server's file, so two books sharing an old
 * folder never continue each other's track, and so cleanup can tell our files
 * from a browser's. [etag] and [totalBytes] are the version being downloaded.
 * [safeBytes] is how much of the `.part` was on the disk for certain.
 */
@Serializable
internal data class PartialNote(
    val itemId: String,
    val ino: String,
    val etag: String? = null,
    val totalBytes: Long = -1,
    val safeBytes: Long = 0,
)

/** Continue at byte [offset] of the [totalBytes] long version [etag]. */
internal data class ResumePoint(val offset: Long, val etag: String, val totalBytes: Long)

/** The phone's storage failed, not the network. */
internal class PartialStorageException(cause: IOException) : IOException(cause.message, cause)

private const val NOTE_SUFFIX = ".resume.part"

internal fun partFileName(trackName: String) = "$trackName.part"

/** Ends in `.part` as well, so everything that skips partial files skips the note. */
internal fun partialNoteName(trackName: String) = trackName + NOTE_SUFFIX

private fun readPartialNote(file: File): PartialNote? =
    runCatching { Json.decodeFromString<PartialNote>(file.readText()) }.getOrNull()

/** The `.part` file of [fileName] in [dir] and its note, for the server's file [ino] of [itemId]. */
internal class PartialTrack(dir: File, fileName: String, private val itemId: String, private val ino: String) {
    val part = File(dir, partFileName(fileName))
    private val noteFile = File(dir, partialNoteName(fileName))

    private fun trustedNote(): PartialNote? = readPartialNote(noteFile)?.takeIf {
        it.itemId == itemId && it.ino == ino && !it.etag.isNullOrEmpty() &&
            it.safeBytes in 1..it.totalBytes && part.length() >= it.safeBytes
    }

    /**
     * Where to continue, or null to start over. Never past the last byte, so a
     * track that was already complete still gets the server's confirmation.
     */
    fun resumePoint(): ResumePoint? = trustedNote()
        ?.let { ResumePoint(minOf(it.safeBytes, it.totalBytes - 1), it.etag.orEmpty(), it.totalBytes) }
        ?.takeIf { it.offset > 0 }

    /** After a stop: the bytes worth keeping. Without any, nothing stays on disk. */
    fun keepIfUsable(): Long {
        val bytes = trustedNote()?.safeBytes ?: 0L
        if (bytes == 0L) discard()
        return bytes
    }

    /** The note goes last, so an interruption never leaves a `.part` nobody can place. */
    fun discard() {
        part.delete()
        forgetNote()
    }

    /** The track is finished, so there is nothing left to describe. */
    fun forgetNote() {
        noteFile.delete()
    }

    /** Write from [offset], dropping whatever the `.part` holds past it. */
    fun open(offset: Long, etag: String?, totalBytes: Long, safePointBytes: Long): Writer {
        // The note comes first. An old one must never describe new bytes.
        val note = PartialNote(itemId, ino, etag.takeIf { totalBytes > 0 }, totalBytes, offset)
        val noted = writeNote(note)
        if (!noted) noteFile.delete()
        return storage {
            val file = FileOutputStream(part, true)
            try {
                file.channel.truncate(offset)
            } catch (e: IOException) {
                file.close()
                throw e
            }
            Writer(file, note.takeIf { noted && it.etag != null }, offset, safePointBytes)
        }
    }

    private fun writeNote(note: PartialNote): Boolean = try {
        FileOutputStream(noteFile).use {
            it.write(Json.encodeToString(PartialNote.serializer(), note).toByteArray())
            it.fd.sync()
        }
        true
    } catch (_: IOException) {
        false
    }

    /** [note] is null when these bytes can never be continued. */
    inner class Writer(
        private val file: FileOutputStream,
        private var note: PartialNote?,
        offset: Long,
        private val safePointBytes: Long,
    ) {
        private val output = file.buffered()
        var bytes = offset
            private set

        fun write(buffer: ByteArray, count: Int) {
            storage { output.write(buffer, 0, count) }
            bytes += count
            if (bytes - (note?.safeBytes ?: return) >= safePointBytes) storage { markSafe() }
        }

        /** The bytes reach the disk before the note counts them. */
        private fun markSafe() {
            output.flush()
            val current = note ?: return
            if (current.safeBytes == bytes) return
            file.fd.sync()
            val next = current.copy(safeBytes = bytes)
            // A note that can't be written may be half written. Without one the
            // track starts over, which is safe.
            if (writeNote(next)) note = next else { noteFile.delete(); note = null }
        }

        fun close() = storage { output.use { markSafe() } }
    }
}

private inline fun <T> storage(block: () -> T): T = try {
    block()
} catch (e: IOException) {
    throw PartialStorageException(e)
}

/**
 * Stream one track into [track], continuing what is there when the server
 * confirms it is the same file. [onBytes] gets the bytes of the track on disk
 * so far, and stops the download by returning false, which is then the result.
 *
 * When it throws or stops, the bytes so far stay with their note. Only a
 * storage error drops them: a full phone needs the room back.
 */
internal suspend fun fetchTrack(
    client: Call.Factory,
    request: Request,
    track: PartialTrack,
    safePointBytes: Long = PARTIAL_SAFE_POINT_BYTES,
    onBytes: suspend (Long) -> Boolean,
): Boolean {
    val resume = track.resumePoint()
    if (resume != null) {
        fetchOnce(client, request.continuing(resume), resume, track, safePointBytes, onBytes)?.let { return it }
        // The server has a different file now, or can't say.
        track.discard()
    }
    return checkNotNull(fetchOnce(client, request, null, track, safePointBytes, onBytes))
}

private fun Request.continuing(resume: ResumePoint): Request = newBuilder()
    .header("Range", "bytes=${resume.offset}-")
    .header("If-Range", resume.etag)
    .header("Accept-Encoding", "identity")
    .build()

/** One request. Null when [resume] was refused, so the caller asks again for the whole file. */
private suspend fun fetchOnce(
    client: Call.Factory,
    request: Request,
    resume: ResumePoint?,
    track: PartialTrack,
    safePointBytes: Long,
    onBytes: suspend (Long) -> Boolean,
): Boolean? {
    val call = client.newCall(request)
    // A cancel (pause, cancel, delete, a stopped drain) cancels the call, which
    // frees a read stuck on a stalled server at once instead of at the read
    // timeout. See closeOnCancel.
    return closeOnCancel(Closeable { call.cancel() }) {
        call.execute().use { response ->
            val continues = resume != null && continuesFrom(response, resume)
            if (resume != null && !continues && (response.code == 206 || response.code == 416)) {
                return@closeOnCancel null
            }
            // Part of a file nobody asked a part of is no use either.
            if (!response.isSuccessful || (response.code == 206 && !continues)) {
                throw IOException("HTTP ${response.code}")
            }
            val body = response.body ?: throw IOException("HTTP ${response.code}")
            val start = if (continues) checkNotNull(resume).offset else 0L
            val total = if (continues) checkNotNull(resume).totalBytes else body.contentLength()
            val etag = response.header("ETag").takeIf { response.header("Content-Encoding") == null }
            try {
                val writer = track.open(start, etag, total, safePointBytes)
                val finished = try {
                    var goOn = onBytes(writer.bytes)
                    val input = body.byteStream()
                    val buffer = ByteArray(BUFFER_SIZE)
                    while (goOn) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        currentCoroutineContext().ensureActive()
                        writer.write(buffer, count)
                        goOn = onBytes(writer.bytes)
                    }
                    goOn
                } finally {
                    writer.close()
                }
                if (finished && total >= 0 && writer.bytes != total) {
                    if (writer.bytes > total) track.discard()
                    throw IOException("got ${writer.bytes} of $total bytes")
                }
                finished
            } catch (e: PartialStorageException) {
                track.discard()
                throw e
            }
        }
    }
}

private val CONTENT_RANGE = Regex("""bytes (\d+)-(\d+)/(\d+)""")

/**
 * Whether [response] carries exactly the bytes after [resume] of the same
 * file. If-Range asks the server to check, but a proxy may ignore it, so the
 * version and the size on the answer have to match too.
 */
internal fun continuesFrom(response: Response, resume: ResumePoint): Boolean {
    if (response.code != 206 || response.header("Content-Encoding") != null) return false
    if (response.header("ETag") != resume.etag) return false
    val range = CONTENT_RANGE.matchEntire(response.header("Content-Range")?.trim().orEmpty()) ?: return false
    val (first, last, total) = range.destructured.toList().map { it.toLongOrNull() ?: return false }
    val length = response.body?.contentLength() ?: return false
    return first == resume.offset && total == resume.totalBytes && last < total &&
        (length < 0 || length == last - first + 1)
}

// ─── Leftovers ────────────────────────────────────────────────────────────

/** Every partial track in [folder] with a readable note: whose it is, and its two files. */
private fun notedPartials(folder: File): List<Pair<PartialNote, List<File>>> =
    folder.listFiles { file -> file.name.endsWith(NOTE_SUFFIX) }.orEmpty()
        .filter { Files.isRegularFile(it.toPath(), LinkOption.NOFOLLOW_LINKS) }
        .mapNotNull { file ->
            val note = readPartialNote(file) ?: return@mapNotNull null
            note to listOf(File(folder, partFileName(file.name.removeSuffix(NOTE_SUFFIX))), file)
        }

/** The partial tracks in [folder] whose notes name [itemId]. Nothing else, however much it looks like one. */
internal fun partialsOf(folder: File, itemId: String): List<File> =
    notedPartials(folder).filter { (note, _) -> note.itemId == itemId }.flatMap { (_, files) -> files }

/**
 * Remove partial tracks no download will ever continue: their book has no
 * unfinished download, or left the library. Cancel finds a partial by the
 * book's folder, which a new title, a new download folder or a removed book
 * hides from it. Returns how many files went.
 *
 * Looks one level into each of [roots], and each find is judged and removed
 * under the ownership lock, never in the folder the engine is writing.
 */
internal suspend fun sweepLeftoverPartials(reads: FolderReads, ownership: DownloadOwnership, roots: List<File>): Int {
    var removed = 0
    for (root in roots) {
        for (folder in root.listFiles { file -> file.isDirectory }.orEmpty()) {
            for (itemId in notedPartials(folder).map { (note, _) -> note.itemId }.distinct()) {
                ownership.whenEngineIsNotOn(itemId, folder) {
                    val wanted = reads.book(itemId) != null &&
                        reads.downloadRows().any { it.audioBookId == itemId && it.isUnfinished }
                    if (!wanted) {
                        removed += removeOwnPartials(DownloadLocation(root, folder, rootIsAppOwned = false), itemId)
                    }
                }
            }
        }
    }
    return removed
}
