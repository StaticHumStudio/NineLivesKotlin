package com.ninelivesaudio.app.service.download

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
 * checks, so nothing here polls. Leaving the app stops the wait.
 */
internal suspend fun restartQueueWhenServerIsReady(
    appInForeground: Flow<Boolean>,
    serverReachable: Flow<Boolean>,
    signedIn: Flow<Boolean>,
    restart: suspend () -> Unit,
) {
    appInForeground.collectLatest { inForeground ->
        if (!inForeground) return@collectLatest
        combine(serverReachable, signedIn) { reachable, login -> reachable && login }
            .distinctUntilChanged()
            .collectLatest { ready -> if (ready) restart() }
    }
}

/**
 * The last check before a restart. The reachable flag can be left over from
 * before the app went to the background, so [probeServer] asks again (sharing
 * the check the app open already started), and [loginAccepted] has the server
 * confirm the login. Asks nothing when signed out.
 */
internal suspend fun serverReadyForQueue(
    signedIn: Boolean,
    probeServer: suspend () -> Boolean,
    loginAccepted: suspend () -> Boolean,
): Boolean = signedIn && probeServer() && loginAccepted()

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
