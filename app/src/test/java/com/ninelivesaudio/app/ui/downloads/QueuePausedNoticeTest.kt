package com.ninelivesaudio.app.ui.downloads

import com.ninelivesaudio.app.domain.model.DownloadItem
import com.ninelivesaudio.app.domain.model.DownloadStatus
import com.ninelivesaudio.app.ui.bookdetail.BookDetailViewModel
import com.ninelivesaudio.app.ui.bookdetail.BookDetailViewModel.DownloadButtonState
import org.junit.Assert.assertEquals
import org.junit.Test

/** The notification used to be the only place that said the queue was paused or offered Resume. */
class QueuePausedNoticeTest {

    private fun downloads(paused: Boolean, status: DownloadStatus) = DownloadsViewModel.UiState(
        activeDownloads = listOf(DownloadsViewModel.DownloadUiItem(DownloadItem(id = "row", status = status))),
        queuePaused = paused,
    ).showQueuePaused

    @Test
    fun `Downloads offers Resume while the pause holds a listed book`() {
        assertEquals(true, downloads(paused = true, DownloadStatus.Queued))
        assertEquals(true, downloads(paused = true, DownloadStatus.Downloading))
        assertEquals(false, downloads(paused = true, DownloadStatus.Paused))
        assertEquals(false, downloads(paused = false, DownloadStatus.Queued))
    }

    @Test
    fun `a book waiting in a paused queue says so on its page`() {
        val told = DownloadButtonState.entries.filter {
            BookDetailViewModel.UiState(downloadState = it, queuePaused = true).waitingInPausedQueue
        }
        assertEquals(listOf(DownloadButtonState.QUEUED, DownloadButtonState.DOWNLOADING), told)
        assertEquals(false, BookDetailViewModel.UiState(downloadState = DownloadButtonState.QUEUED).waitingInPausedQueue)
    }
}
