package com.ninelivesaudio.app.ui.bookdetail

import com.ninelivesaudio.app.service.GENERIC_PLAYBACK_ERROR
import com.ninelivesaudio.app.service.PlaybackEvent
import com.ninelivesaudio.app.service.TRACK_LENGTHS_UNKNOWN_ERROR
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A book refused for its unknown file lengths said so, and the page added
 * "Check its source in Settings", which points the wrong way. The page now
 * repeats the player's reason, because the message on screen has no replay: a
 * load that fails while the app is behind another one would say nothing.
 */
class FailedLoadNoticeTest {

    private val events = MutableSharedFlow<PlaybackEvent>(extraBufferCapacity = 16)

    @Test
    fun `the page shows the reason the player gave`() = runBlocking {
        val load = loadHearingWhy(events) {
            events.tryEmit(PlaybackEvent.Error(TRACK_LENGTHS_UNKNOWN_ERROR))
            false
        }

        assertEquals(HeardLoad(loaded = false, reason = TRACK_LENGTHS_UNKNOWN_ERROR), load)
        assertEquals(TRACK_LENGTHS_UNKNOWN_ERROR, failedLoadNotice(load.reason))
    }

    @Test
    fun `a load that failed without a word gets the general line`() = runBlocking {
        val load = loadHearingWhy(events) {
            events.tryEmit(PlaybackEvent.TrackChanged(0))
            false
        }

        assertEquals(HeardLoad(loaded = false, reason = null), load)
        assertEquals("That book could not be loaded. Check its source in Settings.", failedLoadNotice(load.reason))
    }

    @Test
    fun `unknown lengths do not send anyone to the connection settings`() {
        assertFalse(noticeOffersSettings(TRACK_LENGTHS_UNKNOWN_ERROR))
        assertTrue(noticeOffersSettings(GENERIC_PLAYBACK_ERROR))
        assertTrue(noticeOffersSettings(failedLoadNotice(null)))
    }

    @Test
    fun `listening ends with the load`() = runBlocking {
        assertEquals(HeardLoad(loaded = true, reason = null), loadHearingWhy(events) { true })
        assertEquals(0, events.subscriptionCount.value)
    }
}
