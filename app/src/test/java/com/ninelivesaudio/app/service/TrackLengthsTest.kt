package com.ninelivesaudio.app.service

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** A missing track length is worked out or refused, never guessed at. */
class TrackLengthsTest {

    private val reads = mutableListOf<Int>()

    private fun reader(vararg found: Pair<Int, Double>): suspend (Int) -> Double = { track ->
        reads += track
        found.toMap()[track] ?: 0.0
    }

    @Test
    fun `known lengths are used as they are and no file is read`() = runBlocking {
        val lengths = resolveTrackLengths(listOf(300.0, 200.0, 100.0), bookSeconds = 0.0, read = reader())!!
        assertEquals(listOf(300.0, 500.0, 600.0), lengths.endsSeconds)
        assertFalse(lengths.recovered)
        assertTrue(reads.isEmpty())
    }

    @Test
    fun `only the files with no length are read`() = runBlocking {
        val lengths = resolveTrackLengths(listOf(300.0, 0.0, 100.0), bookSeconds = 400.0, read = reader(1 to 200.0))!!
        assertEquals(listOf(300.0, 500.0, 600.0), lengths.endsSeconds)
        assertTrue(lengths.recovered)
        assertEquals(listOf(1), reads)
    }

    @Test
    fun `one unreadable length is what the rest leave of the book`() = runBlocking {
        val lengths = resolveTrackLengths(listOf(300.0, 0.0, 100.0), bookSeconds = 600.0, read = reader())!!
        assertEquals(listOf(300.0, 500.0, 600.0), lengths.endsSeconds)
    }

    @Test
    fun `two missing lengths work when a read leaves one gap`() = runBlocking {
        val lengths = resolveTrackLengths(listOf(0.0, 0.0, 100.0), bookSeconds = 600.0, read = reader(0 to 300.0))!!
        assertEquals(listOf(300.0, 500.0, 600.0), lengths.endsSeconds)
    }

    @Test
    fun `two or all lengths missing refuses the book`() = runBlocking {
        assertNull(resolveTrackLengths(listOf(300.0, 0.0, 0.0), bookSeconds = 600.0, read = reader()))
        assertNull(resolveTrackLengths(listOf(0.0, 0.0), bookSeconds = 600.0, read = reader()))
    }

    @Test
    fun `a book length that leaves nothing for the gap refuses the book`() = runBlocking {
        // Unknown, shorter than the rest, the plain sum of the rest, and that sum with rounding noise.
        for (book in listOf(0.0, 350.0, 400.0, 400.0000001)) {
            assertNull(resolveTrackLengths(listOf(300.0, 0.0, 100.0), bookSeconds = book, read = reader()))
        }
    }

    @Test
    fun `a gap is not worked out while a file of the book is missing`() = runBlocking {
        assertNull(resolveTrackLengths(listOf(300.0, 0.0), bookSeconds = 600.0, everyFilePresent = false, read = reader()))
        assertNull(resolveTrackLengths(listOf(0.0), bookSeconds = 600.0, everyFilePresent = false, read = reader()))
    }

    @Test
    fun `a single file with no length anywhere still plays`() = runBlocking {
        assertEquals(emptyList<Double>(), resolveTrackLengths(listOf(0.0), bookSeconds = 0.0, read = reader())!!.endsSeconds)
        assertEquals(listOf(600.0), resolveTrackLengths(listOf(0.0), bookSeconds = 600.0, read = reader())!!.endsSeconds)
    }

    @Test
    fun `recovered lengths lift a book length that missed them`() {
        // A spot past the short length would otherwise read as finished.
        assertEquals(900.seconds, bookLengthWithTracks(600.seconds, TrackLengths(listOf(300.0, 600.0, 900.0), recovered = true)))
        assertEquals(600.seconds, bookLengthWithTracks(600.seconds, TrackLengths(listOf(300.0, 599.0), recovered = true)))
        assertEquals(600.seconds, bookLengthWithTracks(600.seconds, TrackLengths(listOf(300.0, 900.0), recovered = false)))
        assertEquals(Duration.ZERO, bookLengthWithTracks(Duration.ZERO, TrackLengths(emptyList(), recovered = true)))
    }

    @Test
    fun `only a single file of unknown length takes the player's length`() {
        assertEquals(300.seconds, lengthFromPlayer(Duration.ZERO, mediaItemCount = 1, playerLengthMs = 300_000))
        assertNull(lengthFromPlayer(200.seconds, mediaItemCount = 1, playerLengthMs = 300_000))
        assertNull(lengthFromPlayer(Duration.ZERO, mediaItemCount = 2, playerLengthMs = 300_000))
        assertNull(lengthFromPlayer(Duration.ZERO, mediaItemCount = 1, playerLengthMs = androidx.media3.common.C.TIME_UNSET))
    }
}
