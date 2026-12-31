package com.ninelivesaudio.app.service.download

import com.ninelivesaudio.app.data.remote.TokenValidationResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Opening the app restarts a stopped queue, but a drain that cannot reach the
 * server or log in burns each book's retries and marks it Failed. So the
 * restart waits for both, for as long as the app stays open.
 */
class QueueRestartTest {

    private suspend fun settle() = repeat(20) { yield() }

    private fun restarts(
        foreground: Boolean,
        reachable: Boolean,
        signedIn: Boolean,
        change: suspend (MutableStateFlow<Boolean>, MutableStateFlow<Boolean>, MutableStateFlow<Int?>) -> Unit = { _, _, _ -> },
    ): Int = runBlocking {
        val inForeground = MutableStateFlow(foreground)
        val serverReachable = MutableStateFlow(reachable)
        val login = MutableStateFlow(if (signedIn) 1 else null)
        var count = 0
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            restartQueueWhenServerIsReady(inForeground, serverReachable, login) { count += 1 }
        }
        settle()
        change(inForeground, serverReachable, login)
        settle()
        job.cancel()
        count
    }

    @Test
    fun `an app open with the server answering and a login restarts once`() {
        assertEquals(1, restarts(foreground = true, reachable = true, signedIn = true))
    }

    @Test
    fun `an app open without the server or a login restarts nothing`() {
        assertEquals(0, restarts(foreground = true, reachable = false, signedIn = true))
        assertEquals(0, restarts(foreground = true, reachable = true, signedIn = false))
    }

    @Test
    fun `the server coming back while the app is open restarts the queue`() {
        assertEquals(
            1,
            restarts(foreground = true, reachable = false, signedIn = true) { _, server, _ -> server.value = true },
        )
    }

    @Test
    fun `the server coming back in the background waits for the next open`() {
        assertEquals(
            0,
            restarts(foreground = false, reachable = false, signedIn = true) { _, server, _ -> server.value = true },
        )
        assertEquals(
            1,
            restarts(foreground = false, reachable = true, signedIn = true) { app, _, _ -> app.value = true },
        )
    }

    @Test
    fun `every app open gets its own try`() {
        assertEquals(
            2,
            restarts(foreground = true, reachable = true, signedIn = true) { app, _, _ ->
                app.value = false
                settle()
                app.value = true
            },
        )
    }

    /** A rejected login is only worth asking about again once it changes. */
    @Test
    fun `logging in again while the app is open gets a new try`() {
        assertEquals(
            2,
            restarts(foreground = true, reachable = true, signedIn = true) { _, _, login -> login.value = 2 },
        )
    }

    @Test
    fun `only a clear yes passes and only a rejected login is final`() = runBlocking {
        suspend fun readiness(probe: Boolean, login: TokenValidationResult) =
            serverReadyForQueue(signedIn = true, probeServer = { probe }, checkLogin = { login })
        assertEquals(QueueReadiness.READY, readiness(true, TokenValidationResult.VALID))
        assertEquals(QueueReadiness.TRY_LATER, readiness(false, TokenValidationResult.VALID))
        assertEquals(QueueReadiness.TRY_LATER, readiness(true, TokenValidationResult.UNREACHABLE))
        assertEquals(QueueReadiness.NO, readiness(true, TokenValidationResult.INVALID))
    }

    /** Runs the retries with [answers] in order, returning the waits and the restarts. */
    private fun retries(
        vararg answers: QueueReadiness,
        hasWork: (asked: Int) -> Boolean = { true },
    ): Pair<List<Long>, Int> = runBlocking {
        val waits = mutableListOf<Long>()
        var asked = 0
        var restarted = 0
        restartQueueOnceReady(
            hasWork = { hasWork(asked) },
            readiness = { answers[asked++] },
            sleep = { waits += it },
            restart = { restarted += 1 },
        )
        waits to restarted
    }

    @Test
    fun `a server that answers but cannot check the login yet is asked again, less and less often`() {
        val later = QueueReadiness.TRY_LATER
        assertEquals(
            listOf(15_000L, 30_000L, 60_000L, 120_000L, 120_000L) to 1,
            retries(later, later, later, later, later, QueueReadiness.READY),
        )
    }

    @Test
    fun `a rejected login is not asked about again`() {
        assertEquals(emptyList<Long>() to 0, retries(QueueReadiness.NO))
    }

    @Test
    fun `the retries stop once the queue is paused or empty`() {
        assertEquals(
            listOf(15_000L) to 0,
            retries(QueueReadiness.TRY_LATER, QueueReadiness.READY, hasWork = { asked -> asked == 0 }),
        )
    }

    @Test
    fun `leaving the app cancels a waiting retry`() = runBlocking {
        val inForeground = MutableStateFlow(true)
        val wait = CompletableDeferred<Unit>()
        var asked = 0
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            restartQueueWhenServerIsReady(inForeground, MutableStateFlow(true), MutableStateFlow(1)) {
                restartQueueOnceReady(
                    hasWork = { true },
                    readiness = { asked += 1; QueueReadiness.TRY_LATER },
                    sleep = { wait.await() },
                    restart = {},
                )
            }
        }
        settle()
        assertEquals(1, asked)
        inForeground.value = false
        settle()
        wait.complete(Unit)
        settle()
        assertEquals(1, asked)
        job.cancel()
    }

    @Test
    fun `signed out sends no request at all`() = runBlocking {
        var requests = 0
        val ready = serverReadyForQueue(
            signedIn = false,
            probeServer = { requests += 1; true },
            checkLogin = { requests += 1; TokenValidationResult.VALID },
        )
        assertEquals(QueueReadiness.NO, ready)
        assertEquals(0, requests)
    }
}
