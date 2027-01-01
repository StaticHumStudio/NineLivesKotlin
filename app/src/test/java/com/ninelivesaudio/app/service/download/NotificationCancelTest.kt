package com.ninelivesaudio.app.service.download

import com.ninelivesaudio.app.domain.model.DownloadItem
import com.ninelivesaudio.app.domain.model.DownloadStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The notification's Cancel used to pick "the next download", which is not the
 * book it names when an older one is also marked Downloading.
 */
class NotificationCancelTest {

    private fun row(id: String, status: DownloadStatus, startedAt: Long = 0) =
        DownloadItem(id = id, audioBookId = "book-$id", status = status, startedAt = startedAt)

    @Test
    fun `it cancels the row it names while an older one is also downloading`() {
        val rows = listOf(
            row("older", DownloadStatus.Downloading, startedAt = 1),
            row("shown", DownloadStatus.Downloading, startedAt = 2),
        )
        assertEquals("shown", notificationCancelTarget("shown", rows)?.id)
    }

    @Test
    fun `a book that stopped since the notification was posted is still cancelled`() {
        for (status in listOf(DownloadStatus.Queued, DownloadStatus.Paused, DownloadStatus.Failed)) {
            assertEquals("a", notificationCancelTarget("a", listOf(row("a", status)))?.id)
        }
    }

    @Test
    fun `a removed or finished row cancels nothing`() {
        val rows = listOf(
            row("done", DownloadStatus.Completed),
            row("other", DownloadStatus.Downloading),
        )
        assertNull(notificationCancelTarget("gone", rows))
        assertNull(notificationCancelTarget("done", rows))
    }

    /** A notification posted by an older version names no book. */
    @Test
    fun `a notification without an id cancels nothing`() {
        assertNull(notificationCancelTarget(null, listOf(row("a", DownloadStatus.Downloading))))
    }
}
