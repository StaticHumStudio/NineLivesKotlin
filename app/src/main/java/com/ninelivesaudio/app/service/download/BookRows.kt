package com.ninelivesaudio.app.service.download

import com.ninelivesaudio.app.domain.model.DownloadItem
import com.ninelivesaudio.app.domain.model.DownloadStatus

// ─── One download row per book ────────────────────────────────────────────

/** What a Download tap does with the rows its book already has. */
internal sealed interface DownloadTap {
    /** Nothing to start. The book is waiting, fetching its details, running or finished. */
    data class Existing(val row: DownloadItem) : DownloadTap

    /** Paused or failed: queue [row] again. */
    data class Resume(val row: DownloadItem) : DownloadTap

    /**
     * Fetch the book's track list first, which is what a new download does.
     * [previous] is a stopped row that never got a track list. The claim
     * reuses it, so the book still has one row.
     */
    data class Claim(val previous: DownloadItem?) : DownloadTap
}

/**
 * Decide a Download tap from every row the book has.
 *
 * Older versions added a row on each tap, so upgraded installs can hold
 * several. The one that counts is the row the engine is on
 * ([engineDownloadId]), then a finished one whose files are on the phone
 * ([bookIsDownloaded]), then the newest.
 */
internal fun planDownloadTap(
    rows: List<DownloadItem>,
    engineDownloadId: String?,
    bookIsDownloaded: Boolean,
): DownloadTap {
    val row = rows.firstOrNull { it.id == engineDownloadId }
        ?: rows.firstOrNull { bookIsDownloaded && it.status == DownloadStatus.Completed }
        ?: rows.maxByOrNull { it.startedAt ?: Long.MIN_VALUE }
        ?: return DownloadTap.Claim(previous = null)
    return when (row.status) {
        DownloadStatus.Queued,
        DownloadStatus.Downloading,
        DownloadStatus.Preparing,
        DownloadStatus.Completed -> DownloadTap.Existing(row)

        DownloadStatus.Paused,
        DownloadStatus.Failed -> {
            // Bytes on record decide which folder the engine goes back to, so
            // a duplicate about to be dropped hands them over.
            val bytes = rows.maxOf { it.downloadedBytes }
            if (row.filesToDownload.isEmpty() && bytes == 0L) {
                DownloadTap.Claim(previous = row)
            } else {
                DownloadTap.Resume(row.copy(downloadedBytes = bytes))
            }
        }

        DownloadStatus.Cancelled -> DownloadTap.Claim(previous = row)
    }
}

/** The leftover rows to drop once [keptId] speaks for the book. A finished row is never dropped. */
internal fun duplicateRows(rows: List<DownloadItem>, keptId: String): List<DownloadItem> =
    rows.filter { it.id != keptId && it.status != DownloadStatus.Completed }

/** Whether the queue would still download this row: the statuses `getDownloadable` reads. */
internal fun isDownloadable(status: DownloadStatus): Boolean =
    status == DownloadStatus.Queued || status == DownloadStatus.Downloading

/**
 * The rows to pause when a free install keeps only [winner]: every other book
 * still in the queue. The drain runs the winner alone, so a waiting book left
 * Queued would sit there forever.
 */
internal fun slotLosers(rows: List<DownloadItem>, winner: String?): List<DownloadItem> =
    rows.filter { isDownloadable(it.status) && it.audioBookId != winner }
