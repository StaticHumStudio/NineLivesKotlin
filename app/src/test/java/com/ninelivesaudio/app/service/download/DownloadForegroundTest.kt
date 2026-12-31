package com.ninelivesaudio.app.service.download

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.Closeable

/**
 * Android gives background downloads about six hours a day. After that it
 * refuses the foreground service until the user opens the app, and the queue
 * has to stop cleanly and start again on that open.
 */
class DownloadForegroundTest {

    private suspend fun caught(block: suspend () -> Unit): Throwable? =
        try {
            block()
            null
        } catch (e: Throwable) {
            e
        }

    @Test
    fun `a refused promotion stops the drain`() = runBlocking {
        // What Android throws is an IllegalStateException subclass.
        val refusal = IllegalStateException("Time limit already exhausted")
        val thrown = caught { promoteOrStop(promote = { throw refusal }) }
        assertTrue("got $thrown", thrown is ForegroundLostException)
        assertSame(refusal, thrown?.cause)
    }

    @Test
    fun `a pause or cancel during promotion is not mistaken for a refusal`() = runBlocking {
        // On the JVM a CancellationException is an IllegalStateException too.
        val cancel = CancellationException("paused")
        val thrown = caught { promoteOrStop(promote = { throw cancel }) }
        assertSame(cancel, thrown)
    }

    @Test
    fun `a promotion Android quietly dropped stops the drain`() = runBlocking {
        val thrown = caught { promoteOrStop(promote = {}, isForeground = { false }) }
        assertTrue("got $thrown", thrown is ForegroundLostException)
    }

    @Test
    fun `a promotion that took carries on`() = runBlocking {
        assertEquals(null, caught { promoteOrStop(promote = {}, isForeground = { true }) })
    }

    /**
     * The engine treats any other exception from a progress update as a failed
     * attempt, retries, then marks the book Failed. A lost foreground has to
     * pass through as a cancellation and still be recognizable at the top.
     */
    @Test
    fun `a refusal during a progress update passes the engine as a cancellation`() = runBlocking {
        var countedAsFailure = false
        val thrown = caught {
            withContext(Dispatchers.IO) {
                try {
                    closeOnCancel(Closeable {}) {
                        promoteOrStop(promote = { throw IllegalStateException("not allowed") })
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    countedAsFailure = true
                }
            }
        }
        assertFalse(countedAsFailure)
        assertTrue("got $thrown", thrown is ForegroundLostException)
    }

    @Test
    fun `opening the app starts an idle queue`() {
        assertEquals(
            AppOpenAction.START_DRAIN,
            appOpenAction(paused = false, hasDownloadable = true, drainRunning = false),
        )
    }

    @Test
    fun `opening the app during a drain leaves it alone but is remembered`() {
        assertEquals(
            AppOpenAction.REMEMBER,
            appOpenAction(paused = false, hasDownloadable = true, drainRunning = true),
        )
    }

    @Test
    fun `opening the app never overrides a pause`() {
        for (running in listOf(true, false)) {
            assertEquals(
                AppOpenAction.NOTHING,
                appOpenAction(paused = true, hasDownloadable = true, drainRunning = running),
            )
        }
    }

    @Test
    fun `opening the app with nothing to download does nothing`() {
        for (running in listOf(true, false)) {
            assertEquals(
                AppOpenAction.NOTHING,
                appOpenAction(paused = false, hasDownloadable = false, drainRunning = running),
            )
        }
    }
}
