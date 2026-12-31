package com.ninelivesaudio.app.ui.bookdetail

import com.ninelivesaudio.app.service.PlaybackEvent
import com.ninelivesaudio.app.service.TRACK_LENGTHS_UNKNOWN_ERROR
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * A book refused for its unknown file lengths said so, and the page added
 * "Check its source in Settings", which points the wrong way.
 */
class FailedLoadNoticeTest {

    private val events = MutableSharedFlow<PlaybackEvent>(extraBufferCapacity = 16)

    @Test
    fun `a load the player explained adds no line of its own`() = runBlocking {
        val load = loadHearingWhy(events) {
            events.tryEmit(PlaybackEvent.Error(TRACK_LENGTHS_UNKNOWN_ERROR))
            false
        }

        assertEquals(HeardLoad(loaded = false, reasonShown = true), load)
        assertNull(failedLoadNotice(load.reasonShown))
    }

    @Test
    fun `a load that failed without a word still gets the page's line`() = runBlocking {
        val load = loadHearingWhy(events) {
            events.tryEmit(PlaybackEvent.TrackChanged(0))
            false
        }

        assertEquals(HeardLoad(loaded = false, reasonShown = false), load)
        assertNotNull(failedLoadNotice(load.reasonShown))
    }

    @Test
    fun `listening ends with the load`() = runBlocking {
        assertEquals(HeardLoad(loaded = true, reasonShown = false), loadHearingWhy(events) { true })
        assertEquals(0, events.subscriptionCount.value)
    }
}
