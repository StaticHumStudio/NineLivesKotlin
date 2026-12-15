package com.ninelivesaudio.app.service

import com.ninelivesaudio.app.entitlement.FreeTier
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackSpeedMemoryTest {

    /**
     * Runs [block] with a memory whose writes land in [Harness.writes]. The
     * writer lives in its own scope on the test's event loop, cancelled at the
     * end so runBlocking does not wait on it forever.
     */
    private fun withMemory(
        write: suspend Harness.(Float) -> Unit = {},
        block: suspend Harness.() -> Unit,
    ) = runBlocking {
        val writerScope = CoroutineScope(coroutineContext + Job())
        val harness = Harness()
        harness.memory = PlaybackSpeedMemory(
            scope = writerScope,
            write = { speed ->
                harness.write(speed)
                harness.writes.send(speed)
            },
            onWriteFailed = { harness.failures += it },
        )
        try {
            harness.block()
        } finally {
            writerScope.cancel()
        }
    }

    private class Harness {
        lateinit var memory: PlaybackSpeedMemory
        val writes = Channel<Float>(Channel.UNLIMITED)
        val failures = mutableListOf<Exception>()

        suspend fun nextWrite(): Float = withTimeout(5_000) { writes.receive() }

        /**
         * A request as PlaybackManager makes it: the raw value plus the real
         * clamp (FreeTier.effectiveSpeed, which is what clampSpeed calls), so
         * the clamp-then-remember order is the production one.
         */
        fun pick(requested: Float, isUnlocked: Boolean = false): Float =
            memory.onListenerRequest(requested) { FreeTier.effectiveSpeed(it, isUnlocked) }

        /**
         * Proves nothing else was written before this point. First lets any
         * queued write run (the test runs on one thread, so yielding is enough)
         * and checks none arrived. Then a fresh, distinct change must be the
         * very next write, which proves the writer is still alive.
         */
        suspend fun assertNoWriteBefore(sentinel: Float) {
            repeat(20) { yield() }
            assertTrue("unexpected write", writes.tryReceive().isFailure)
            pick(sentinel)
            assertEquals(sentinel, nextWrite(), 0.0f)
        }
    }

    @Test
    fun `a new speed is saved`() = withMemory {
        pick(1.5f)
        assertEquals(1.5f, nextWrite(), 0.0f)
    }

    @Test
    fun `the same speed twice is saved once`() = withMemory {
        pick(1.5f)
        assertEquals(1.5f, nextWrite(), 0.0f)
        pick(1.5f)
        assertNoWriteBefore(2.0f)
    }

    @Test
    fun `non-finite requests play at normal speed but are never saved and do not count as a pick`() = withMemory {
        listOf(false, true).forEach { unlocked ->
            listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY).forEach { bad ->
                assertEquals(1.0f, pick(bad, unlocked), 0.0f)
            }
        }
        assertTrue(memory.needsRestore)
        assertNoWriteBefore(1.25f)
    }

    /**
     * The reviewed bug: saved 1.75x, cold start, a controller sends NaN before
     * the first book loads. Playback at 1.0 is right, but the saved 1.75 must
     * survive and still be restored.
     */
    @Test
    fun `a garbage request before the first load does not cancel the restore`() = withMemory {
        assertEquals(1.0f, pick(Float.NaN, isUnlocked = true), 0.0f)
        assertEquals(1.75f, memory.restoreFrom(1.75)!!, 0.0f)
        assertNoWriteBefore(2.0f)
    }

    /** A finite request past the engine range is a real pick of the nearest end. */
    @Test
    fun `an out-of-range request saves the clamped speed`() = withMemory {
        assertEquals(3.0f, pick(5.0f), 0.0f)
        assertEquals(3.0f, nextWrite(), 0.0f)
        assertEquals(0.5f, pick(0.1f), 0.0f)
        assertEquals(0.5f, nextWrite(), 0.0f)
        assertFalse(memory.needsRestore)
    }

    @Test
    fun `a burst of changes saves only the newest once the writer catches up`() {
        val firstStarted = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        withMemory(
            write = { speed ->
                if (speed == 1.5f) {
                    firstStarted.complete(Unit)
                    release.await()
                }
            },
        ) {
            pick(1.5f)
            withTimeout(5_000) { firstStarted.await() }
            pick(2.0f)
            pick(2.5f)
            release.complete(Unit)
            assertEquals(1.5f, nextWrite(), 0.0f)
            assertEquals(2.5f, nextWrite(), 0.0f)
            assertNoWriteBefore(0.75f)
        }
    }

    @Test
    fun `a failed save is reported and later changes still save`() = withMemory(
        write = { speed -> if (speed == 1.5f) error("disk full") },
    ) {
        pick(1.5f)
        withTimeout(5_000) { while (failures.isEmpty()) yield() }
        pick(2.0f)
        assertEquals(2.0f, nextWrite(), 0.0f)
        assertEquals(1, failures.size)
    }

    @Test
    fun `the saved speed is restored once and not saved back`() = withMemory {
        assertTrue(memory.needsRestore)
        assertEquals(1.75f, memory.restoreFrom(1.75)!!, 0.0f)
        assertFalse(memory.needsRestore)
        assertNull(memory.restoreFrom(2.0))
        // Restoring is not a change, so playing on at the restored speed
        // costs no write.
        pick(1.75f)
        assertNoWriteBefore(1.0f)
    }

    @Test
    fun `a pick made this launch wins over the saved speed`() = withMemory {
        pick(1.25f)
        assertNull(memory.restoreFrom(2.0))
        assertEquals(1.25f, nextWrite(), 0.0f)
    }

    @Test
    fun `an unusable saved speed is not restored`() {
        listOf(Double.NaN, Double.POSITIVE_INFINITY, 0.1, 9.0).forEach { stored ->
            withMemory {
                assertNull("$stored", memory.restoreFrom(stored))
            }
        }
    }
}
