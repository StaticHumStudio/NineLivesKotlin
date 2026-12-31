package com.ninelivesaudio.app.service.download

import com.ninelivesaudio.app.domain.model.AudioBook
import com.ninelivesaudio.app.domain.model.DownloadItem
import com.ninelivesaudio.app.domain.model.DownloadStatus
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * Tapping Download on a paused or failed book used to add a second row for it,
 * and a trial that ended left the waiting books Queued forever.
 */
class BookRowsTest {

    private fun row(
        id: String,
        status: DownloadStatus,
        startedAt: Long = 0,
        files: List<String> = listOf("ino"),
        bytes: Long = 0,
        book: String = "book",
    ) = DownloadItem(
        id = id,
        audioBookId = book,
        status = status,
        startedAt = startedAt,
        filesToDownload = files,
        downloadedBytes = bytes,
    )

    private fun tap(vararg rows: DownloadItem, engine: String? = null, downloaded: Boolean = false) =
        planDownloadTap(rows.toList(), engine, downloaded)

    @Test
    fun `a book with no row starts a new download`() {
        assertEquals(DownloadTap.Claim(null), tap())
    }

    @Test
    fun `a paused or failed book resumes the row it has`() {
        for (status in listOf(DownloadStatus.Paused, DownloadStatus.Failed)) {
            val row = row("a", status, bytes = 5)
            assertEquals(DownloadTap.Resume(row), tap(row))
        }
    }

    @Test
    fun `a book in the queue, running or finished is left as it is`() {
        for (status in listOf(
            DownloadStatus.Queued,
            DownloadStatus.Preparing,
            DownloadStatus.Downloading,
            DownloadStatus.Completed,
        )) {
            val row = row("a", status, files = emptyList())
            assertEquals(DownloadTap.Existing(row), tap(row))
        }
    }

    @Test
    fun `a failed row with no track list fetches one under the same row`() {
        val row = row("a", DownloadStatus.Failed, files = emptyList())
        assertEquals(DownloadTap.Claim(row), tap(row))
    }

    @Test
    fun `a stopped row with bytes but no track list keeps its bytes`() {
        val row = row("a", DownloadStatus.Paused, files = emptyList(), bytes = 5)
        assertEquals(DownloadTap.Resume(row), tap(row))
    }

    @Test
    fun `with duplicates the engine's row wins, then the newest`() {
        val old = row("old", DownloadStatus.Downloading, startedAt = 1)
        val new = row("new", DownloadStatus.Paused, startedAt = 2)
        assertEquals(DownloadTap.Existing(old), tap(old, new, engine = "old"))
        assertEquals(DownloadTap.Resume(new), tap(old, new))
    }

    @Test
    fun `a resumed duplicate takes over the bytes of the ones dropped`() {
        val old = row("old", DownloadStatus.Paused, startedAt = 1, bytes = 9)
        val new = row("new", DownloadStatus.Paused, startedAt = 2, files = emptyList())
        assertEquals(DownloadTap.Resume(new.copy(downloadedBytes = 9)), tap(old, new))
        assertEquals(listOf(old), duplicateRows(listOf(old, new), keptId = "new"))
    }

    @Test
    fun `a finished book is not downloaded again for a newer leftover`() {
        val done = row("done", DownloadStatus.Completed, startedAt = 1)
        val left = row("left", DownloadStatus.Paused, startedAt = 2)
        assertEquals(DownloadTap.Existing(done), tap(done, left, downloaded = true))
        assertEquals(listOf(left), duplicateRows(listOf(done, left), keptId = "done"))
        assertEquals(emptyList<DownloadItem>(), duplicateRows(listOf(done, left), keptId = "left"))
    }

    @Test
    fun `when a trial ends every other book in the queue stands down`() {
        val keep = row("keep", DownloadStatus.Queued, book = "winner")
        val waiting = row("waiting", DownloadStatus.Queued, book = "b")
        val running = row("running", DownloadStatus.Downloading, book = "c")
        val others = listOf(DownloadStatus.Paused, DownloadStatus.Completed, DownloadStatus.Failed, DownloadStatus.Preparing)
            .map { row("x$it", it, book = "d") }
        assertEquals(listOf(waiting, running), slotLosers(listOf(keep, waiting, running) + others, "winner"))
    }

    @Test
    fun `a waiting book is paused without stopping the engine on another`() = runBlocking {
        var saved = row("waiting", DownloadStatus.Queued)
        val stopped = pauseOnceEngineIsOff(
            ownership = DownloadOwnership(),
            audioBookId = saved.audioBookId,
            rowIsDownloading = { saved.status == DownloadStatus.Downloading },
            stopEngine = { error("the winner's engine must keep going") },
            readRow = { saved.takeIf { isDownloadable(it.status) } },
            readBook = { AudioBook(id = it) },
            writeRow = { saved = it },
        )
        assertFalse(stopped)
        assertEquals(DownloadStatus.Paused, saved.status)
    }
}
