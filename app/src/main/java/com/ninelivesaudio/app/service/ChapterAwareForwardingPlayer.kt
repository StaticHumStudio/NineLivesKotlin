package com.ninelivesaudio.app.service

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import com.ninelivesaudio.app.domain.model.Chapter

/**
 * A ForwardingPlayer that overrides position and duration to return
 * chapter-relative values. This makes the Media3 notification seek bar
 * show the current chapter's progress instead of the entire book.
 *
 * When [currentChapter] is null (e.g. no chapters), all methods fall
 * through to the wrapped player, preserving the existing behaviour.
 */
@OptIn(UnstableApi::class)
class ChapterAwareForwardingPlayer(
    player: Player,
) : ForwardingPlayer(player) {

    /** Updated by PlaybackManager whenever the chapter changes. */
    var currentChapter: Chapter? = null

    /** Full chapter list, updated by PlaybackManager when a book is loaded. */
    var chapters: List<Chapter> = emptyList()

    /** Index into [chapters] for the current chapter, updated by PlaybackManager. */
    var currentChapterIndex: Int = -1

    /** Updated by PlaybackManager during position polling (absolute book position in ms). */
    var absolutePositionMs: Long = 0L

    /**
     * A finished book reopened parked at its end. The wrapped player waits at
     * 0:00 (Play starts the book over), so a book without chapters reports the
     * end here instead, and a controller seek goes through [seekHandler],
     * which keeps a seek to the end from finishing the book again.
     */
    var parkedAtEnd: Boolean = false

    /**
     * Delegates a track-indexed seek on a parked or just finished book back to
     * PlaybackManager, which turns the track position into a book position.
     */
    var indexedSeekHandler: ((Int, Long) -> Unit)? = null

    /**
     * Lambda that delegates a chapter-relative seek back to PlaybackManager,
     * which knows how to translate an absolute position into the correct
     * ExoPlayer track + offset.
     */
    var seekHandler: ((Long) -> Unit)? = null

    /** Book-aware skip callbacks used by Android Auto and other controllers. */
    var seekBackHandler: (() -> Unit)? = null
    var seekForwardHandler: (() -> Unit)? = null

    /**
     * Previous chapter, routed to PlaybackManager so the notification, media
     * keys and Android Auto run the exact same code as the in app button.
     */
    var previousChapterHandler: (() -> Unit)? = null

    /**
     * Next chapter, routed the same way. PlaybackManager does nothing in the
     * last chapter, whose end is the end of the book.
     */
    var nextChapterHandler: (() -> Unit)? = null

    /**
     * Clamps a requested speed by entitlement. Set by PlaybackManager.
     *
     * The MediaSession is built on THIS player, so Android Auto, the media
     * notification, Assistant, and any other controller call straight through
     * here and never touch PlaybackManager.setSpeed(). Without this the UI gate
     * and the setter clamp are both bypassable by anyone with a car stereo.
     */
    var speedClamp: ((Float) -> Float) = { it }

    /**
     * Play and pause from any controller (headset, notification, Android
     * Auto), routed to PlaybackManager so they run the same code as the in
     * app button, including the check of the server's spot before a resume
     * (#118). PlaybackManager drives the wrapped player directly, so this
     * never loops.
     */
    var playHandler: (() -> Unit)? = null
    var pauseHandler: (() -> Unit)? = null

    override fun play() {
        playHandler?.invoke() ?: super.play()
    }

    override fun pause() {
        pauseHandler?.invoke() ?: super.pause()
    }

    override fun setPlayWhenReady(playWhenReady: Boolean) {
        val handler = if (playWhenReady) playHandler else pauseHandler
        if (handler != null) handler() else super.setPlayWhenReady(playWhenReady)
    }

    override fun setPlaybackSpeed(speed: Float) {
        super.setPlaybackSpeed(speedClamp(speed))
    }

    override fun setPlaybackParameters(playbackParameters: androidx.media3.common.PlaybackParameters) {
        // Controllers can set speed either way. Clamping only one of them leaves
        // the other as an open door.
        super.setPlaybackParameters(
            playbackParameters.withSpeed(speedClamp(playbackParameters.speed))
        )
    }

    // ─── Position / Duration Overrides ──────────────────────────────────

    override fun getCurrentPosition(): Long {
        val ch = currentChapter ?: return parkedEndPositionMs() ?: super.getCurrentPosition()
        val chapterStartMs = chapterStartMs(ch.start)
        return (absolutePositionMs - chapterStartMs).coerceAtLeast(0L)
    }

    /** The end of a parked single file book without chapters, when its length is known. */
    private fun parkedEndPositionMs(): Long? {
        if (!parkedAtEnd || super.getMediaItemCount() != 1) return null
        return super.getDuration().takeIf { it != C.TIME_UNSET && it > 0L }
    }

    override fun getDuration(): Long {
        val ch = currentChapter ?: return super.getDuration()
        return (ch.durationSeconds * 1000).toLong()
    }

    override fun getContentDuration(): Long = getDuration()

    override fun getContentPosition(): Long = getCurrentPosition()

    override fun getBufferedPosition(): Long {
        val ch = currentChapter ?: return super.getBufferedPosition()
        val chapterDurationMs = (ch.durationSeconds * 1000).toLong()
        val currentPos = getCurrentPosition()
        val bufferedAhead = (super.getBufferedPosition() - super.getCurrentPosition()).coerceAtLeast(0L)
        return (currentPos + bufferedAhead).coerceIn(0L, chapterDurationMs)
    }

    override fun getContentBufferedPosition(): Long = getBufferedPosition()

    // ─── Seek Override ──────────────────────────────────────────────────

    override fun seekTo(positionMs: Long) {
        val ch = currentChapter
        if (ch == null) {
            val handler = seekHandler
            // Parked, the player sits on its first item, so this position is
            // also the book's.
            when {
                parkedAtEnd && handler != null -> handler(positionMs)
                // Finished, the player sits on its last item, so go by track.
                justFinished() -> seekTo(super.getCurrentMediaItemIndex(), positionMs)
                else -> super.seekTo(positionMs)
            }
            return
        }

        // Clamp to chapter bounds
        val chapterDurationMs = (ch.durationSeconds * 1000).toLong()
        val clamped = positionMs.coerceIn(0L, chapterDurationMs)

        // Convert to absolute book position
        val chapterStartMs = chapterStartMs(ch.start)
        val absoluteMs = chapterStartMs + clamped

        val handler = seekHandler
        if (handler != null) {
            handler(absoluteMs)
        } else {
            super.seekTo(absoluteMs)
        }
    }

    override fun seekTo(mediaItemIndex: Int, positionMs: Long) {
        if (currentChapter != null) {
            // Chapter mode: interpret positionMs as chapter-relative
            seekTo(positionMs)
        } else {
            // No chapters: pass through to the real player with the track
            // index intact. Parked, it goes through the book's seek, which
            // keeps a seek to the end from finishing the book again. Just
            // finished, the book's seek claims it from the sync first.
            val handler = indexedSeekHandler
            if ((parkedAtEnd || justFinished()) && handler != null) handler(mediaItemIndex, positionMs)
            else super.seekTo(mediaItemIndex, positionMs)
        }
    }

    /**
     * Media3 answers a controller's Play on a finished book with this, then
     * play(). Passed on, it took the player off its end, and play() resumed the
     * last file there unclaimed. play() alone starts the book over from 0:00,
     * claimed. With no play() after it, the book stays finished at its end.
     */
    override fun seekToDefaultPosition() {
        if (!justFinished()) super.seekToDefaultPosition()
    }

    /** A pick from a controller's queue. Just finished, it claims the book like any seek. */
    override fun seekToDefaultPosition(mediaItemIndex: Int) {
        val handler = indexedSeekHandler
        if (justFinished() && handler != null) handler(mediaItemIndex, 0L)
        else super.seekToDefaultPosition(mediaItemIndex)
    }

    /** Whether the book played to its end and still sits there. */
    private fun justFinished(): Boolean = super.getPlaybackState() == Player.STATE_ENDED

    override fun seekBack() {
        seekBackHandler?.invoke() ?: super.seekBack()
    }

    override fun seekForward() {
        seekForwardHandler?.invoke() ?: super.seekForward()
    }

    // ─── Chapter Skip (Android Auto next/previous buttons) ─────────────

    override fun seekToNext() {
        if (chapters.isEmpty()) super.seekToNext() else nextChapterHandler?.invoke()
    }

    /** Next file to the player, but in a book with chapters Next is a chapter. */
    override fun seekToNextMediaItem() {
        if (chapters.isEmpty()) super.seekToNextMediaItem() else nextChapterHandler?.invoke()
    }

    override fun seekToPrevious() {
        val ch = currentChapter
        if (ch != null) previousChapterHandler?.let { it(); return }
        val handler = seekHandler
        if (ch == null || handler == null) {
            // The player's own previous, from a finished file's end, is its start.
            if (ch == null && justFinished()) seekTo(super.getCurrentMediaItemIndex(), 0L) else super.seekToPrevious()
            return
        }
        val chapterStartMs = chapterStartMs(ch.start)
        val target = previousChapterTarget(
            currentIndex = currentChapterIndex,
            chapterCount = chapters.size,
            positionInChapterMs = absolutePositionMs - chapterStartMs,
        )
        val targetChapter = chapters.getOrNull(target)
        handler(if (targetChapter != null) chapterStartMs(targetChapter.start) else 0L)
    }

    /** Previous file. Just finished, it claims the book like any seek. */
    override fun seekToPreviousMediaItem() {
        val previous = super.getPreviousMediaItemIndex()
        val handler = indexedSeekHandler
        if (justFinished() && handler != null && previous != C.INDEX_UNSET) handler(previous, 0L)
        else super.seekToPreviousMediaItem()
    }

    override fun hasNextMediaItem(): Boolean {
        if (chapters.isNotEmpty()) return true
        return super.hasNextMediaItem()
    }

    override fun hasPreviousMediaItem(): Boolean {
        if (chapters.isNotEmpty()) return true
        return super.hasPreviousMediaItem()
    }

    // ─── Command Availability ───────────────────────────────────────────

    override fun isCommandAvailable(command: Int): Boolean {
        if (command == Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM) return true
        if (command == Player.COMMAND_SEEK_BACK) return true
        if (command == Player.COMMAND_SEEK_FORWARD) return true
        if (command == Player.COMMAND_SEEK_TO_NEXT) return chapters.isNotEmpty()
        if (command == Player.COMMAND_SEEK_TO_PREVIOUS) return chapters.isNotEmpty()
        return super.isCommandAvailable(command)
    }

    override fun getAvailableCommands(): Player.Commands {
        val builder = super.getAvailableCommands()
            .buildUpon()
            .add(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)
            .add(Player.COMMAND_SEEK_BACK)
            .add(Player.COMMAND_SEEK_FORWARD)
        if (chapters.isNotEmpty()) {
            builder.add(Player.COMMAND_SEEK_TO_NEXT)
            builder.add(Player.COMMAND_SEEK_TO_PREVIOUS)
        }
        return builder.build()
    }
}
