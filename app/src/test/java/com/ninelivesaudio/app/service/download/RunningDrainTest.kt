package com.ninelivesaudio.app.service.download

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

/**
 * A replaced drain can still be unwinding when the new one starts. Its late
 * cleanup must not mark the new drain as stopped, or the next app open would
 * replace a healthy drain and throw away its partial file.
 */
class RunningDrainTest {

    private val running = RunningDrain()
    private val old = DrainRun(UUID.randomUUID(), attempt = 1)

    @Test
    fun `a drain that stops is no longer running`() {
        running.start(old)
        assertTrue(running.isRunning)
        assertTrue(running.stop(old))
        assertFalse(running.isRunning)
    }

    @Test
    fun `a replaced drain's late stop leaves the new drain running`() {
        val new = DrainRun(UUID.randomUUID(), attempt = 1)
        running.start(old)
        running.start(new)
        assertFalse(running.stop(old))
        assertTrue(running.isRunning)
    }

    /** At the time limit WorkManager runs the same work again, under the same id. */
    @Test
    fun `an earlier attempt's late stop leaves the rerun running`() {
        running.start(old)
        running.start(old.copy(attempt = 2))
        assertFalse(running.stop(old))
        assertTrue(running.isRunning)
    }

    /** finishDrainOrContinue clears it early, doWork's finally comes later. */
    @Test
    fun `a drain that stopped early does not clear the one that followed`() {
        val next = DrainRun(UUID.randomUUID(), attempt = 1)
        running.start(old)
        assertTrue(running.stop(old))
        assertFalse(running.isRunning)
        running.start(next)
        running.stop(old)
        assertTrue(running.isRunning)
    }
}
