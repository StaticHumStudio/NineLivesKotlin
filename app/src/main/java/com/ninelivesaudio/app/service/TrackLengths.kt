package com.ninelivesaudio.app.service

import com.ninelivesaudio.app.domain.model.AudioBook
import com.ninelivesaudio.app.domain.model.Chapter
import kotlin.math.abs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.DurationUnit

/**
 * Where each file of a book ends, in seconds from the start of the book. Empty
 * only for a single file nobody knows the length of. [recovered] when a length
 * was missing and had to be worked out.
 */
internal class TrackLengths(val endsSeconds: List<Double>, val recovered: Boolean)

/** A gap shorter than this is rounding in the book's length, not a file. */
private const val SHORTEST_GAP_SECONDS = 1.0

/**
 * The lengths of a book's files, or null when they cannot be worked out. A
 * book position only means something when every file before it has a length,
 * so a book of several files with an unknown one must not play: it would open
 * in the wrong place and save that over the listener's real one.
 *
 * Zero in [known] is a missing length. Only those files are [read]. If one is
 * still missing, it is what the others leave of [bookSeconds]. That needs the
 * whole book, so [everyFilePresent] is false when a file could not be found.
 */
internal suspend fun resolveTrackLengths(
    known: List<Double>,
    bookSeconds: Double,
    everyFilePresent: Boolean = true,
    read: suspend (track: Int) -> Double,
): TrackLengths? {
    if (known.all { it > 0.0 }) return TrackLengths(trackEnds(known), recovered = false)
    val filled = known.mapIndexed { track, seconds -> if (seconds > 0.0) seconds else read(track) }
    val gaps = filled.count { it <= 0.0 }
    if (gaps == 0) return TrackLengths(trackEnds(filled), recovered = true)
    if (!everyFilePresent) return null
    val gapSeconds = bookSeconds - filled.filter { it > 0.0 }.sum()
    if (gaps == 1 && gapSeconds >= SHORTEST_GAP_SECONDS) {
        return TrackLengths(trackEnds(filled.map { if (it > 0.0) it else gapSeconds }), recovered = true)
    }
    return if (known.size == 1) TrackLengths(emptyList(), recovered = false) else null
}

private fun trackEnds(lengths: List<Double>): List<Double> {
    var end = 0.0
    return lengths.map { end += it; end }
}

/**
 * The book's length once its files are measured. A scan or server that missed
 * a file's length left it out of the book's too, and a spot past that short
 * length would read as the end of the book.
 */
internal fun bookLengthWithTracks(bookLength: Duration, tracks: TrackLengths): Duration =
    if (tracks.recovered) maxOf(bookLength, (tracks.endsSeconds.lastOrNull() ?: 0.0).seconds) else bookLength

/**
 * The player's own length for a book that has none, or null to leave it. Only
 * for a single file, since the player reports the current file and not the book.
 */
internal fun lengthFromPlayer(bookLength: Duration, mediaItemCount: Int, playerLengthMs: Long): Duration? =
    if (bookLength <= Duration.ZERO && mediaItemCount == 1 && playerLengthMs > 0L) playerLengthMs.milliseconds else null

/** Two times this close are the same one, give or take how the database stores them. */
private const val SAME_TIME_SECONDS = 0.01

/**
 * [chapters] moved to where the files really end, or null to leave them. A
 * folder scan makes one chapter per file, so a file it could not measure left
 * an empty chapter and put every later one too early. Only chapters that still
 * match the scan's lengths are moved. Server chapters never are.
 */
internal fun scannedChaptersWithLengths(
    book: AudioBook,
    chapters: List<Chapter>,
    endsSeconds: List<Double>,
): List<Chapter>? {
    val scanned = book.audioFiles.sortedBy { it.index }.map { it.duration.toDouble(DurationUnit.SECONDS) }
    if (!book.isLocal || scanned.none { it <= 0.0 }) return null
    if (chapters.size != scanned.size || endsSeconds.size != scanned.size) return null
    val scannedSpans = (listOf(0.0) + trackEnds(scanned)).zipWithNext()
    val onePerFile = chapters.zip(scannedSpans).all { (chapter, span) ->
        abs(chapter.start - span.first) < SAME_TIME_SECONDS && abs(chapter.end - span.second) < SAME_TIME_SECONDS
    }
    if (!onePerFile) return null
    return chapters.zip((listOf(0.0) + endsSeconds).zipWithNext()) { chapter, (start, end) ->
        chapter.copy(start = start, end = end)
    }
}
