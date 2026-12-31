package com.ninelivesaudio.app.service.download

import com.ninelivesaudio.app.domain.model.DownloadItem
import com.ninelivesaudio.app.domain.model.DownloadStatus
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pausing the queue and then cancelling its last book used to leave the pause
 * on, so every later download said Queued and never started.
 */
class QueuePauseTest {

    private val saves = mutableListOf<Boolean>()

    private fun paused() = QueuePause(saved = true) { saves += it }

    private fun rows(vararg statuses: DownloadStatus) = statuses.mapIndexed { index, status ->
        DownloadItem(id = "row-$index", audioBookId = "book-$index", status = status)
    }

    @Test
    fun `an empty queue lifts the pause and saves that`() = runBlocking {
        val pause = paused()
        assertTrue(pause.liftIfNothingLeft { rows() })
        assertFalse(pause.paused.value)
        assertEquals(listOf(false), saves)
    }

    @Test
    fun `a queued or interrupted book keeps the pause the user set`() = runBlocking {
        for (status in listOf(DownloadStatus.Queued, DownloadStatus.Downloading)) {
            val pause = paused()
            assertFalse(pause.liftIfNothingLeft { rows(DownloadStatus.Failed, status) })
            assertTrue(pause.paused.value)
        }
        assertEquals(emptyList<Boolean>(), saves)
    }

    /** Resume on the whole queue would start none of these. */
    @Test
    fun `books paused on their own, failed, finished or still being claimed do not keep it`() = runBlocking {
        val pause = paused()
        assertTrue(
            pause.liftIfNothingLeft {
                rows(
                    DownloadStatus.Paused,
                    DownloadStatus.Failed,
                    DownloadStatus.Completed,
                    DownloadStatus.Cancelled,
                    DownloadStatus.Preparing,
                )
            },
        )
        assertFalse(pause.paused.value)
    }

    @Test
    fun `a queue that is not paused reads and saves nothing`() = runBlocking {
        val pause = QueuePause(saved = false) { saves += it }
        assertFalse(pause.liftIfNothingLeft { error("no need to look") })
        assertEquals(emptyList<Boolean>(), saves)
    }
}
