package com.ninelivesaudio.app.service

import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import java.lang.reflect.Proxy
import java.util.concurrent.ExecutionException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * A book Android Auto could not load leaves the playing book alone. The same
 * chain runs against a real session and player in AutoFailedLoadInstrumentedTest.
 */
class AutoFailedLoadTest {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val playing = listOf(track("one"), track("two"))

    @Test
    fun `a failed load answers with a failure, never with a queue`() {
        // Any queue at all, an empty one included, replaces what is playing.
        assertThrows(ExecutionException::class.java) {
            autoLoadResult(scope, { playerHolding(playing) }) { false }.get()
        }
    }

    @Test
    fun `a load that left no player or an empty one is a failure too`() {
        assertThrows(ExecutionException::class.java) { autoLoadResult(scope, { null }) { true }.get() }
        assertThrows(ExecutionException::class.java) {
            autoLoadResult(scope, { playerHolding(emptyList()) }) { true }.get()
        }
    }

    @Test
    fun `a loaded book answers with the player's queue and spot`() {
        val result = autoLoadResult(scope, { playerHolding(playing) }) { true }.get()
        assertEquals(listOf("one", "two"), result.mediaItems.map { it.mediaId })
        assertEquals(1, result.startIndex)
        assertEquals(40_000L, result.startPositionMs)
    }

    @Test
    fun `a player that ends with its tracks still there completed the book`() {
        assertEquals(
            PlaybackTermination.COMPLETED,
            terminationAtPlayerEnd(mediaItemCount = 2, bookLoading = false, retainedBookLive = true),
        )
    }

    @Test
    fun `a playing book whose player was emptied is cut off, not completed`() {
        assertEquals(
            PlaybackTermination.ERROR,
            terminationAtPlayerEnd(mediaItemCount = 0, bookLoading = false, retainedBookLive = true),
        )
    }

    @Test
    fun `an empty player with nothing playing has nothing to finish`() {
        // A stopped book, or no book, whose empty player a controller prepares.
        assertNull(terminationAtPlayerEnd(mediaItemCount = 0, bookLoading = false, retainedBookLive = false))
        // The same prepare while a load is about to fill the player.
        assertNull(terminationAtPlayerEnd(mediaItemCount = 0, bookLoading = true, retainedBookLive = false))
        assertNull(terminationAtPlayerEnd(mediaItemCount = 0, bookLoading = true, retainedBookLive = true))
    }

    private fun track(id: String) = MediaItem.Builder().setMediaId(id).build()

    private fun playerHolding(items: List<MediaItem>): Player = Proxy.newProxyInstance(
        Player::class.java.classLoader,
        arrayOf(Player::class.java),
    ) { _, method, args ->
        when (method.name) {
            "getMediaItemCount" -> items.size
            "getMediaItemAt" -> items[args[0] as Int]
            "getCurrentMediaItemIndex" -> 1
            "getCurrentPosition" -> 40_000L
            else -> error("unexpected ${method.name}")
        }
    } as Player
}
