package com.ninelivesaudio.app.service

import org.junit.Assert.assertEquals
import org.junit.Test

class ResumeRewindTest {
    private val rewind = ResumeRewind()

    private fun smart(pausedMs: Long) = rewind.seconds("smart", 15, pausedMs)

    @Test
    fun `a pause without a seek still rewinds, more the longer it was`() {
        rewind.reset()
        assertEquals(listOf(0, 5, 15, 30, 60), listOf(29_000L, 30_000L, 120_000L, 600_000L, 3_600_000L).map(::smart))
        assertEquals(15, rewind.seconds("flat", 15, 1_000L))
    }

    @Test
    fun `play stays on a spot picked while paused, however long ago`() {
        rewind.reset()
        rewind.userSeeked()
        assertEquals(0, smart(7_200_000L))
        assertEquals(0, rewind.seconds("flat", 15, 7_200_000L))
    }

    @Test
    fun `a seek before the pause does not stop the rewind`() {
        // Also the sleep timer, which seeks back while playing and then pauses.
        rewind.userSeeked()
        rewind.reset()
        assertEquals(15, smart(300_000L))
    }
}
