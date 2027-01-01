package com.ninelivesaudio.app.service.download

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

// ─── Losing the foreground service (Android 15 time limit) ────────────────
//
// Android 15 and up gives an app's dataSync foreground services six hours in
// the background per day. At the limit WorkManager stops the drain and queues
// it again at once, and Android then refuses the foreground service until the
// user opens the app. Without one, the drain would get about ten minutes at a
// time, and a stopped book continues its current file only when the server can
// confirm it is the same one, starting it over otherwise. So a refused drain ends,
// leaves every row as it was, and the next app open starts the queue again.

/**
 * The drain may not run in the foreground, so it has to stop.
 *
 * A CancellationException on purpose: the engine cleans up and lets those
 * through, where any other exception counts as a failed download attempt.
 */
internal class ForegroundLostException(cause: Throwable? = null) :
    CancellationException("Downloads may not run in the foreground right now") {
    init {
        if (cause != null) initCause(cause)
    }
}

/**
 * Run [promote] and throw [ForegroundLostException] when Android refuses it,
 * either out loud or by leaving [isForeground] false. A real cancel (pause,
 * cancel, a stopped worker) goes through untouched. It has to be caught first,
 * since on the JVM it is an IllegalStateException, like the refusal itself.
 */
internal suspend fun promoteOrStop(
    promote: suspend () -> Unit,
    isForeground: suspend () -> Boolean = { true },
) {
    try {
        promote()
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (refused: Exception) {
        throw ForegroundLostException(refused)
    }
    if (!isForeground()) throw ForegroundLostException()
}

/** WorkManager's foreground service. The class itself is not public API. */
private const val WORK_FOREGROUND_SERVICE = "androidx.work.impl.foreground.SystemForegroundService"

private val FOREGROUND_CONFIRM_TIMEOUT = 10.seconds
private val FOREGROUND_CONFIRM_POLL = 100.milliseconds

/**
 * Whether WorkManager's service really reached the foreground.
 *
 * When the app may start services from the background (a book is playing, or
 * its battery use is unrestricted), a used up time limit is only refused inside
 * WorkManager's service, which logs it and carries on. setForeground() then
 * looks fine while the download runs with no foreground service, so the
 * service itself is asked. It starts on the main thread a moment after
 * setForeground() returns, hence the short wait.
 *
 * Skipped before Android 15, which has no limit, and with the app on screen,
 * where the limit does not apply.
 */
internal suspend fun workReachedForeground(context: Context): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) return true
    if (ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return true
    val activityManager = context.getSystemService(ActivityManager::class.java) ?: return true
    return withTimeoutOrNull(FOREGROUND_CONFIRM_TIMEOUT) {
        while (!workServiceIsForeground(activityManager)) delay(FOREGROUND_CONFIRM_POLL)
        true
    } ?: false
}

// Deprecated for looking at other apps. It still returns the caller's own services.
@Suppress("DEPRECATION")
private fun workServiceIsForeground(activityManager: ActivityManager): Boolean =
    activityManager.getRunningServices(Int.MAX_VALUE)
        .any { it.service.className == WORK_FOREGROUND_SERVICE && it.foreground }

/** What the user opening the app means for the download queue. */
internal enum class AppOpenAction { NOTHING, REMEMBER, START_DRAIN }

/**
 * Opening the app lifts Android's time limit, so a queue with work left and
 * nobody running it starts again. A drain that is still running may be about
 * to stop because it was refused a moment earlier, so the open is remembered
 * for it (see [com.ninelivesaudio.app.service.DownloadManager.onForegroundLost]).
 * A pause always wins.
 */
internal fun appOpenAction(paused: Boolean, hasDownloadable: Boolean, drainRunning: Boolean): AppOpenAction = when {
    paused || !hasDownloadable -> AppOpenAction.NOTHING
    drainRunning -> AppOpenAction.REMEMBER
    else -> AppOpenAction.START_DRAIN
}
