package com.ninelivesaudio.app.service

import com.ninelivesaudio.app.domain.model.Chapter
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.DurationUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NextChapterTargetTest {

    private val chapters = listOf(
        Chapter(id = 0, start = 0.0, end = 10.0005),
        Chapter(id = 1, start = 10.0005, end = 200.0),
        Chapter(id = 2, start = 200.0, end = 300.0),
    )

    @Test
    fun `a middle chapter goes to the one after it`() {
        assertEquals(1, nextChapterTarget(chapters, 5.seconds, 300.seconds))
        assertEquals(2, nextChapterTarget(chapters, 10.001.seconds, 300.seconds))
    }

    @Test
    fun `the last chapter has nowhere to go, up to and past its end`() {
        listOf(200.0, 250.0, 300.0, 301.0).forEach {
            assertEquals(-1, nextChapterTarget(chapters, it.seconds, 300.seconds))
        }
    }

    @Test
    fun `an empty chapter marked at the very end of the book is not a place to go`() {
        val marked = chapters + Chapter(id = 3, start = 300.0, end = 300.0)
        assertEquals(-1, nextChapterTarget(marked, 250.seconds, 300.seconds))
        // Same when the length is not known, by the last chapter's end.
        assertEquals(-1, nextChapterTarget(marked, 250.seconds, Duration.ZERO))
    }

    @Test
    fun `an end marker a moment before the measured end is not a place to go either`() {
        val marked = chapters + Chapter(id = 3, start = 300.0, end = 300.02)
        assertEquals(-1, nextChapterTarget(marked, 250.seconds, 300.02.seconds))
    }

    @Test
    fun `a short last chapter with something in it can still be reached`() {
        val short = chapters + Chapter(id = 3, start = 300.0, end = 301.5)
        assertEquals(3, nextChapterTarget(short, 250.seconds, 301.5.seconds))
    }

    @Test
    fun `chapters that arrive with a late session are taken in order, once, for the same playback`() {
        val late = chapters.reversed()
        assertEquals(chapters, lateSessionChapters(emptyList(), late, stillCurrent = true))
        assertEquals(null, lateSessionChapters(emptyList(), late, stillCurrent = false))
        assertEquals(null, lateSessionChapters(chapters, late, stillCurrent = true))
        assertEquals(null, lateSessionChapters(emptyList(), emptyList(), stillCurrent = true))
    }

    @Test
    fun `a gap between chapters goes to the chapter after the gap`() {
        val gapped = listOf(Chapter(id = 0, start = 0.0, end = 10.0), Chapter(id = 1, start = 20.0, end = 30.0))
        assertEquals(1, nextChapterTarget(gapped, 15.seconds, 30.seconds))
    }

    @Test
    fun `no chapters means no target`() {
        assertEquals(-1, nextChapterTarget(emptyList(), 5.seconds, 300.seconds))
    }

    @Test
    fun `a chapter start rounds up to the millisecond, never into the chapter before`() {
        assertEquals(10_001L, chapterStartMs(10.0005))
        assertEquals(200_000L, chapterStartMs(200.0))
        // 8.2 * 1000 is 8199.999 in a Double, and cutting that short lands early.
        assertEquals(8_200L, chapterStartMs(8.2))
    }

    @Test
    fun `a chapter start inside a later file still lands in its chapter`() {
        // Player position = the file's start in the book + whole milliseconds.
        listOf(10.0009 to 9.9995, 12.345 to 10.1, 1234.567891 to 1234.567891, 350.0005 to 200.37)
            .forEach { (start, trackStart) ->
                val withinMs = positionInTrackMs(chapterStartMs(start).milliseconds, trackStart)
                val landed = (trackStart.seconds + withinMs.milliseconds).toDouble(DurationUnit.SECONDS)
                assertTrue("$start landed at $landed", landed >= start && landed < start + 0.003)
            }
    }

    @Test
    fun `reopening a spot in a later file does not creep`() {
        val spot = 200.37.seconds + 4_321.milliseconds
        assertEquals(4_321L, positionInTrackMs(spot, 200.37))
        assertEquals(0L, positionInTrackMs(200.seconds, 200.37))
    }
}
