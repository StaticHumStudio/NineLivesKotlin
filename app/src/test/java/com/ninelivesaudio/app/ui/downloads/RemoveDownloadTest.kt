package com.ninelivesaudio.app.ui.downloads

import com.ninelivesaudio.app.ui.bookdetail.BookDetailViewModel.DownloadButtonState
import com.ninelivesaudio.app.ui.bookdetail.removeDownloadStillApplies
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** One tap used to delete a download (D-05). Now it asks, naming the book. */
class RemoveDownloadTest {

    @Test
    fun `the question names the book and says the place is kept`() {
        val body = RemoveDownloadCopy.body("The Low Hum")

        assertTrue(body, body.contains("\"The Low Hum\""))
        assertTrue(body, body.contains("Your place in the book is kept."))
        assertEquals("Remove download for \"The Low Hum\"", RemoveDownloadCopy.iconLabel("The Low Hum"))
        assertTrue(RemoveDownloadCopy.body(" ").contains("files for this book"))
    }

    @Test
    fun `the question goes once the book is no longer downloaded`() {
        for (state in DownloadButtonState.entries) {
            assertEquals(
                "$state",
                state == DownloadButtonState.COMPLETED,
                removeDownloadStillApplies(isLoading = false, downloadState = state),
            )
        }
    }

    /** After process death the page starts empty, which is not the same as not downloaded. */
    @Test
    fun `the question waits for a page that is still loading`() {
        assertTrue(removeDownloadStillApplies(isLoading = true, downloadState = DownloadButtonState.NONE))
        assertFalse(removeDownloadStillApplies(isLoading = false, downloadState = DownloadButtonState.NONE))
    }
}
