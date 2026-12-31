package com.ninelivesaudio.app.service

import android.media.session.MediaController
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.SilenceMediaSource
import androidx.media3.session.MediaSession
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Android Auto asks for a book that cannot load while another one is open,
 * over a real session and player. Media3 decides what an answer does to the
 * player, so only the real pair shows whether the open book survives it.
 */
@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class AutoFailedLoadInstrumentedTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var player: ExoPlayer
    private lateinit var session: MediaSession

    /** Null for an end that has nothing to finish. */
    private val ends = mutableListOf<PlaybackTermination?>()
    private var loadsAsked = 0

    @Before
    fun openBook() = onMain {
        val context = instrumentation.targetContext
        player = ExoPlayer.Builder(context).build()
        player.volume = 0f
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED) {
                    ends += terminationAtPlayerEnd(player.mediaItemCount, bookLoading = false, retainedBookLive = true)
                }
            }
        })
        val track = SilenceMediaSource.Factory().setDurationUs(TRACK_MS * 1_000)
        player.setMediaSources(listOf(track.createMediaSource(), track.createMediaSource()), 1, SPOT_MS)
        player.prepare()
        session = MediaSession.Builder(context, player)
            .setId("auto-failed-load")
            .setCallback(object : MediaSession.Callback {
                override fun onSetMediaItems(
                    mediaSession: MediaSession,
                    controller: MediaSession.ControllerInfo,
                    mediaItems: MutableList<MediaItem>,
                    startIndex: Int,
                    startPositionMs: Long,
                ) = autoLoadResult(scope, { player }) {
                    loadsAsked++
                    false
                }
            })
            .build()
    }

    @After
    fun close() = onMain {
        scope.cancel()
        session.release()
        player.release()
    }

    @Test
    fun aFailedLoadLeavesAPlayingBookPlayingAtItsSpot() = failedLoadKeepsTheOpenBook(playing = true)

    @Test
    fun aFailedLoadLeavesAPausedBookPausedAtItsSpot() = failedLoadKeepsTheOpenBook(playing = false)

    private fun failedLoadKeepsTheOpenBook(playing: Boolean) {
        onMain { player.playWhenReady = playing }
        waitFor { player.playbackState == Player.STATE_READY }

        askForBook("book_missing")
        waitFor { loadsAsked == 1 }
        // The answer is applied, or not, in a later turn of the main thread.
        repeat(3) { settle() }

        onMain {
            assertEquals(emptyList<PlaybackTermination?>(), ends)
            assertEquals(2, player.mediaItemCount)
            assertEquals(1, player.currentMediaItemIndex)
            assertTrue("spot was ${player.currentPosition}", player.currentPosition >= SPOT_MS)
            assertEquals(playing, player.playWhenReady)
            assertEquals(Player.STATE_READY, player.playbackState)
        }
    }

    @Test
    fun emptyingThePlayerIsNotACompletedBookButReachingTheEndIs() {
        waitFor { player.playbackState == Player.STATE_READY }
        onMain { player.setMediaItems(emptyList(), 0, 0L) }
        waitFor { ends.size == 1 }
        assertEquals(listOf(PlaybackTermination.ERROR), ends)

        onMain {
            player.setMediaSource(SilenceMediaSource.Factory().setDurationUs(200_000).createMediaSource())
            player.prepare()
            player.play()
        }
        waitFor { ends.size == 2 }
        assertEquals(PlaybackTermination.COMPLETED, ends.last())
    }

    /** The way Android Auto asks: the platform session's play from media id. */
    private fun askForBook(mediaId: String) {
        MediaController(instrumentation.targetContext, session.platformToken)
            .transportControls.playFromMediaId(mediaId, null)
    }

    private fun onMain(block: () -> Unit) = instrumentation.runOnMainSync(block)

    private fun settle() {
        Thread.sleep(50)
        instrumentation.waitForIdleSync()
    }

    private fun waitFor(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        var met = false
        while (!met && System.currentTimeMillis() < deadline) {
            settle()
            onMain { met = condition() }
        }
        assertTrue("timed out waiting on the player", met)
    }

    private companion object {
        const val TRACK_MS = 600_000L
        const val SPOT_MS = 40_000L
    }
}
