package com.ninelivesaudio.app.service

import com.ninelivesaudio.app.domain.model.Chapter
import kotlin.math.ceil
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.DurationUnit

/**
 * Which chapter a Next press should land on (at its start), or -1 to stay put.
 *
 * The last chapter has nowhere to go: its end is the book's end, and seeking
 * there marks the book finished. An end marker is no target for the same
 * reason: a chapter starting so close to the end that its start already counts
 * as finished (see [positionCountsAsFinished]). Going by the chapter starts
 * also covers a position in a gap between two chapters.
 */
internal fun nextChapterTarget(chapters: List<Chapter>, position: Duration, bookLength: Duration): Int {
    val seconds = position.toDouble(DurationUnit.SECONDS)
    val end = if (bookLength > Duration.ZERO) bookLength.toDouble(DurationUnit.SECONDS) else chapters.lastOrNull()?.end ?: 0.0
    val next = chapters.indexOfFirst { it.start > seconds }
    return if (next >= 0 && !positionCountsAsFinished(chapters[next].start, end)) next else -1
}

/**
 * The chapters a server session brought for a book that is already playing, in
 * order, or null to leave the book as it is: it has chapters, or another
 * playback took over while the session opened.
 */
internal fun lateSessionChapters(
    current: List<Chapter>,
    fromSession: List<Chapter>,
    stillCurrent: Boolean,
): List<Chapter>? =
    if (stillCurrent && current.isEmpty() && fromSession.isNotEmpty()) fromSession.sortedBy { it.start } else null

/**
 * A chapter start in the whole milliseconds a player seeks by. Rounded up,
 * because cutting it short lands in the end of the chapter before.
 */
internal fun chapterStartMs(startSeconds: Double): Long = ceil(startSeconds * 1000).toLong()

/**
 * Where [position] in the book falls in the file that starts at
 * [trackStartSeconds]. Rounded up for the same reason as [chapterStartMs].
 */
internal fun positionInTrackMs(position: Duration, trackStartSeconds: Double): Long {
    val within = (position - trackStartSeconds.seconds).coerceAtLeast(Duration.ZERO)
    val ms = within.inWholeMilliseconds
    return if (ms.milliseconds < within) ms + 1 else ms
}
