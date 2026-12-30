package com.ninelivesaudio.app.service.download

import com.ninelivesaudio.app.data.remote.TokenValidationResult
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import java.util.UUID

// ─── Restarting the queue on app open ─────────────────────────────────────
//
// A drain with no server or no login uses up each book's retries and marks it
// Failed, so an automatic restart waits until both are there.

/**
 * Call [restart] once per app open, as soon as the server is reachable and
 * there is a login. That can be right away, or later while the app is still
 * open: the server flag is kept current by the connectivity monitor's own
 * checks. [login] is null when signed out and changes with every new login,
 * which gets a fresh try. Leaving the app, losing the server or a login change
 * cancels a [restart] still waiting.
 */
internal suspend fun restartQueueWhenServerIsReady(
    appInForeground: Flow<Boolean>,
    serverReachable: Flow<Boolean>,
    login: Flow<Int?>,
    restart: suspend () -> Unit,
) {
    appInForeground.collectLatest { inForeground ->
        if (!inForeground) return@collectLatest
        combine(serverReachable, login) { reachable, current -> current.takeIf { reachable } }
            .distinctUntilChanged()
            .collectLatest { current -> if (current != null) restart() }
    }
}

/**
 * The last check before a restart. The reachable flag can be left over from
 * before the app went to the background, so [probeServer] asks again (sharing
 * the check the app open already started), and [checkLogin] has the server
 * confirm the login. Asks nothing when signed out.
 */
internal suspend fun serverReadyForQueue(
    signedIn: Boolean,
    probeServer: suspend () -> Boolean,
    checkLogin: suspend () -> TokenValidationResult,
): QueueReadiness = when {
    !signedIn -> QueueReadiness.NO
    !probeServer() -> QueueReadiness.TRY_LATER
    else -> when (checkLogin()) {
        TokenValidationResult.VALID -> QueueReadiness.READY
        TokenValidationResult.INVALID -> QueueReadiness.NO
        TokenValidationResult.UNREACHABLE -> QueueReadiness.TRY_LATER
    }
}

/** Whether a restart may go ahead. [NO] stands until the login changes. */
internal enum class QueueReadiness { READY, TRY_LATER, NO }

/** Waits between tries. The last one repeats. */
private val RESTART_RETRY_DELAYS_MS = listOf(15_000L, 30_000L, 60_000L, 120_000L)

/**
 * Call [restart] once [readiness] says so. A server that is still starting up
 * can answer a ping before it can check a login, and nothing signals when that
 * changes, so TRY_LATER asks again after a growing wait. Gives up as soon as
 * there is nothing to restart for ([hasWork] false: paused or empty).
 */
internal suspend fun restartQueueOnceReady(
    hasWork: suspend () -> Boolean,
    readiness: suspend () -> QueueReadiness,
    sleep: suspend (Long) -> Unit = { delay(it) },
    restart: suspend () -> Unit,
) {
    var tries = 0
    while (hasWork()) {
        when (readiness()) {
            QueueReadiness.READY -> return restart()
            QueueReadiness.NO -> return
            QueueReadiness.TRY_LATER -> sleep(RESTART_RETRY_DELAYS_MS[minOf(tries++, RESTART_RETRY_DELAYS_MS.lastIndex)])
        }
    }
}

/**
 * One run of a drain worker. The work id alone is not enough: at the
 * foreground time limit WorkManager runs the same work again, and the first
 * run can still be unwinding.
 */
internal data class DrainRun(val workId: UUID, val attempt: Int)

/**
 * Which drain run is going, if any. Only the run that owns it can clear it, so
 * a replaced drain finishing late never marks its replacement as stopped.
 */
internal class RunningDrain {
    @Volatile
    private var owner: DrainRun? = null

    val isRunning: Boolean get() = owner != null

    @Synchronized
    fun start(run: DrainRun) {
        owner = run
    }

    /** True when [run] was the one going. */
    @Synchronized
    fun stop(run: DrainRun): Boolean {
        if (owner != run) return false
        owner = null
        return true
    }
}
