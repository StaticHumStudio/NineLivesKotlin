package com.ninelivesaudio.app.service

import androidx.media3.common.Player
import androidx.media3.common.util.Util
import com.ninelivesaudio.app.domain.model.Chapter
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChapterAwareForwardingPlayerSeekTest {

    @Test
    fun `Auto seek buttons delegate to book-aware skip handlers`() {
        val player = ChapterAwareForwardingPlayer(noOpPlayer())
        val events = mutableListOf<String>()
        player.seekBackHandler = { events += "back" }
        player.seekForwardHandler = { events += "forward" }

        player.seekBack()
        player.seekForward()

        assertEquals(listOf("back", "forward"), events)
    }

    // A finished book reopens parked at its end (Jeff decided 2026-11-02).
    // The player waits at 0:00, so a book without chapters must still show
    // the end to the notification and Android Auto.
    @Test
    fun `a parked book without chapters shows its end, not the player's 0 00`() {
        val player = ChapterAwareForwardingPlayer(singleTrackPlayer(durationMs = 3_600_000L, positionMs = 0L))
        assertEquals(0L, player.currentPosition)
        player.parkedAtEnd = true
        assertEquals(3_600_000L, player.currentPosition)
        assertEquals(3_600_000L, player.contentPosition)
    }

    @Test
    fun `a parked book with chapters shows the end of its last chapter`() {
        val player = ChapterAwareForwardingPlayer(singleTrackPlayer(durationMs = 3_600_000L, positionMs = 0L))
        val last = Chapter(id = 1, start = 1_800.0, end = 3_600.0)
        player.chapters = listOf(Chapter(id = 0, start = 0.0, end = 1_800.0), last)
        player.currentChapter = last
        player.currentChapterIndex = 1
        player.absolutePositionMs = 3_600_000L
        player.parkedAtEnd = true
        assertEquals(1_800_000L, player.currentPosition)
        assertEquals(1_800_000L, player.duration)
    }

    @Test
    fun `a controller seek on a parked book without chapters goes through the book's seek`() {
        // Straight to the player, a seek to the end would end the book again.
        val player = ChapterAwareForwardingPlayer(singleTrackPlayer(durationMs = 3_600_000L, positionMs = 0L))
        val seeks = mutableListOf<Long>()
        player.seekHandler = { seeks += it }
        player.parkedAtEnd = true
        player.seekTo(3_600_000L)
        assertEquals(listOf(3_600_000L), seeks)
    }

    @Test
    fun `an indexed controller seek on a parked book without chapters goes through the book's seek`() {
        // Straight to the player, a seek into the last track's end would end the book again.
        val player = ChapterAwareForwardingPlayer(singleTrackPlayer(durationMs = 3_600_000L, positionMs = 0L))
        val seeks = mutableListOf<Pair<Int, Long>>()
        player.indexedSeekHandler = { index, ms -> seeks += index to ms }
        player.parkedAtEnd = true
        player.seekTo(2, 90_000L)
        assertEquals(listOf(2 to 90_000L), seeks)
    }

    // Straight to the player, the book would play without being claimed from the sync.
    @Test
    fun `controller seeks on a finished book without chapters go through the book's seek`() {
        val player = ChapterAwareForwardingPlayer(
            singleTrackPlayer(durationMs = 3_600_000L, positionMs = 3_600_000L, state = Player.STATE_ENDED, index = 2),
        )
        val seeks = mutableListOf<Pair<Int, Long>>()
        player.indexedSeekHandler = { index, ms -> seeks += index to ms }
        player.seekTo(90_000L)
        player.seekTo(1, 60_000L)
        player.seekToPrevious()
        assertEquals(listOf(2 to 90_000L, 1 to 60_000L, 2 to 0L), seeks)
    }

    // Media3 answers a controller's Play on a finished book with a seek to the
    // last file's start, then play(). The seek took the player off its end, so
    // play() resumed there unclaimed instead of starting the book over.
    @Test
    fun `a controller's Play on a finished book only reaches the book's play`() {
        val calls = mutableListOf<String>()
        val player = ChapterAwareForwardingPlayer(multiFilePlayer(calls, Player.STATE_ENDED))
        player.playHandler = { calls += "play" }
        player.indexedSeekHandler = { index, ms -> calls += "book seek $index $ms" }
        assertTrue(Util.handlePlayButtonAction(player))
        assertEquals(listOf("play"), calls)
    }

    @Test
    fun `file skips on a finished book go through the book's seek`() {
        val calls = mutableListOf<String>()
        val player = ChapterAwareForwardingPlayer(multiFilePlayer(calls, Player.STATE_ENDED))
        player.indexedSeekHandler = { index, ms -> calls += "book seek $index $ms" }
        player.seekToPreviousMediaItem()
        player.seekToDefaultPosition(0)
        assertEquals(listOf("book seek 1 0", "book seek 0 0"), calls)
    }

    @Test
    fun `default and file seeks on an unfinished book stay with the player`() {
        val calls = mutableListOf<String>()
        val player = ChapterAwareForwardingPlayer(multiFilePlayer(calls, Player.STATE_READY))
        player.indexedSeekHandler = { index, ms -> calls += "book seek $index $ms" }
        player.seekToDefaultPosition()
        player.seekToDefaultPosition(0)
        player.seekToPreviousMediaItem()
        assertEquals(listOf("seekToDefaultPosition", "seekToDefaultPosition", "seekToPreviousMediaItem"), calls)
    }

    // Next used to seek to the chapter's end, which in the last chapter is the
    // end of the book and marked it finished.
    @Test
    fun `both next commands on a book with chapters go to the chapter handler only`() {
        val calls = mutableListOf<String>()
        val player = nextPlayer(calls).apply {
            chapters = listOf(Chapter(id = 0, start = 0.0, end = 100.0))
            currentChapter = chapters[0]
            currentChapterIndex = 0
        }

        player.seekToNext()
        player.seekToNextMediaItem()
        // Between two chapters there is no current one, and it is still not a file skip.
        player.currentChapter = null
        player.seekToNext()

        assertEquals(listOf("chapter", "chapter", "chapter"), calls)
    }

    @Test
    fun `both next commands on a book without chapters stay with the player`() {
        val calls = mutableListOf<String>()
        val player = nextPlayer(calls)

        player.seekToNext()
        player.seekToNextMediaItem()

        assertEquals(listOf("seekToNext", "seekToNextMediaItem"), calls)
    }

    @Test
    fun `next stays available in the last chapter`() {
        // Hidden, a headset's next would skip a whole file instead.
        val player = nextPlayer(mutableListOf()).apply {
            chapters = listOf(Chapter(id = 0, start = 0.0, end = 100.0))
            currentChapter = chapters[0]
            currentChapterIndex = 0
        }
        assertTrue(player.isCommandAvailable(Player.COMMAND_SEEK_TO_NEXT))
    }

    @Test
    fun `a controller seek to a chapter's start stays in that chapter`() {
        val seeks = mutableListOf<Long>()
        val player = ChapterAwareForwardingPlayer(noOpPlayer()).apply {
            seekHandler = { seeks += it }
            currentChapter = Chapter(id = 1, start = 10.0005, end = 20.0)
        }
        player.seekTo(0L)
        assertEquals(listOf(10_001L), seeks)
    }

    private fun nextPlayer(calls: MutableList<String>) = ChapterAwareForwardingPlayer(
        Proxy.newProxyInstance(Player::class.java.classLoader, arrayOf(Player::class.java)) { _, method, _ ->
            if (method.name.startsWith("seek")) calls += method.name
            if (method.name == "getAvailableCommands") Player.Commands.EMPTY else null
        } as Player,
    ).apply {
        seekHandler = { calls += "seek" }
        nextChapterHandler = { calls += "chapter" }
    }

    /** Three files, on the last one. Records the seeks that reach the player itself. */
    private fun multiFilePlayer(calls: MutableList<String>, state: Int): Player = Proxy.newProxyInstance(
        Player::class.java.classLoader,
        arrayOf(Player::class.java),
    ) { _, method, _ ->
        if (method.name.startsWith("seek")) calls += method.name
        when (method.name) {
            "getPlaybackState" -> state
            "isCommandAvailable" -> true
            "getCurrentMediaItemIndex" -> 2
            "getPreviousMediaItemIndex" -> 1
            else -> null
        }
    } as Player

    private fun singleTrackPlayer(
        durationMs: Long,
        positionMs: Long,
        state: Int = Player.STATE_READY,
        index: Int = 0,
    ): Player = Proxy.newProxyInstance(
        Player::class.java.classLoader,
        arrayOf(Player::class.java),
    ) { _, method, _ ->
        when (method.name) {
            "getDuration", "getContentDuration" -> durationMs
            "getCurrentPosition", "getContentPosition" -> positionMs
            "getMediaItemCount" -> 1
            "getPlaybackState" -> state
            "getCurrentMediaItemIndex" -> index
            else -> when (method.returnType) {
                java.lang.Boolean.TYPE -> false
                java.lang.Integer.TYPE -> 0
                java.lang.Long.TYPE -> 0L
                java.lang.Float.TYPE -> 0f
                java.lang.Double.TYPE -> 0.0
                else -> null
            }
        }
    } as Player

    private fun noOpPlayer(): Player = Proxy.newProxyInstance(
        Player::class.java.classLoader,
        arrayOf(Player::class.java),
    ) { _, method, _ ->
        when (method.returnType) {
            java.lang.Boolean.TYPE -> false
            java.lang.Integer.TYPE -> 0
            java.lang.Long.TYPE -> 0L
            java.lang.Float.TYPE -> 0f
            java.lang.Double.TYPE -> 0.0
            else -> null
        }
    } as Player
}
