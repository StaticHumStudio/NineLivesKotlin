package com.ninelivesaudio.app.service.download

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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
        change: suspend (MutableStateFlow<Boolean>, MutableStateFlow<Boolean>, MutableStateFlow<Boolean>) -> Unit = { _, _, _ -> },
    ): Int = runBlocking {
        val inForeground = MutableStateFlow(foreground)
        val serverReachable = MutableStateFlow(reachable)
        val login = MutableStateFlow(signedIn)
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

    @Test
    fun `a stale reachable flag or a rejected login does not pass`() = runBlocking {
        assertTrue(serverReadyForQueue(signedIn = true, probeServer = { true }, loginAccepted = { true }))
        assertFalse(serverReadyForQueue(signedIn = true, probeServer = { false }, loginAccepted = { true }))
        assertFalse(serverReadyForQueue(signedIn = true, probeServer = { true }, loginAccepted = { false }))
    }

    @Test
    fun `signed out sends no request at all`() = runBlocking {
        var requests = 0
        val ready = serverReadyForQueue(
            signedIn = false,
            probeServer = { requests += 1; true },
            loginAccepted = { requests += 1; true },
        )
        assertFalse(ready)
        assertEquals(0, requests)
    }
}
