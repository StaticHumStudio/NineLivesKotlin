package com.ninelivesaudio.app.service.download

import com.ninelivesaudio.app.domain.model.DownloadItem
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

// ─── Pausing the whole queue ──────────────────────────────────────────────

/** Copy for a paused queue, on the Downloads screen and a book's page. */
object QueuePauseCopy {
    const val TITLE = "Downloads are paused"
    const val BODY = "Tap Resume to carry on."
    const val RESUME = "Resume"
    const val BOOK_NOTICE = "Downloads are paused. This book waits until you tap Resume in Downloads."
}

/**
 * Whether a queue pause still holds something back: a Queued or Downloading
 * row, the ones Resume would start. One that waits for Wi-Fi or for the free
 * slot counts, since it is still in the queue. A book paused on its own, a
 * failed one and a claim still fetching its details do not: Resume never
 * starts those.
 */
internal fun queuePauseHolds(rows: List<DownloadItem>): Boolean = selectNextDownload(rows) != null

/**
 * The pause the user put on the whole queue, saved through [save].
 *
 * It must never outlive the queue it holds. Left on over an empty queue, it
 * silently trapped every later download.
 */
internal class QueuePause(saved: Boolean, private val save: (Boolean) -> Unit) {
    private val _paused = MutableStateFlow(saved)
    val paused: StateFlow<Boolean> = _paused.asStateFlow()

    fun set(value: Boolean) {
        save(value)
        _paused.value = value
    }

    /** Lift the pause when [rows] leaves it nothing to hold. True when it was lifted. */
    suspend fun liftIfNothingLeft(rows: suspend () -> List<DownloadItem>): Boolean {
        if (!_paused.value || queuePauseHolds(rows())) return false
        set(false)
        return true
    }
}
