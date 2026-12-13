package com.ninelivesaudio.app.service

import com.ninelivesaudio.app.entitlement.FreeTier
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch

/**
 * Remembers the speed a listener picked, so it comes back after the app is
 * killed and relaunched.
 *
 * One global speed for the whole app, not per book, and never synced to the
 * server. Free and paid installs alike.
 *
 * Fed from every place a listener can change speed: the in-app picker
 * (PlaybackManager.setSpeed) and every MediaSession controller (the clamp on
 * ChapterAwareForwardingPlayer). Never from the entitlement applier, which
 * only re-checks what is already playing and must never write a downgrade
 * over the stored choice.
 *
 * Writes only real changes. A repeat of the last known speed, or a value that
 * is not a finite speed inside the engine range, is dropped. Each change goes
 * to one background writer that saves only the latest value, so a listener
 * flicking through five speeds costs at most two writes, never five.
 *
 * Android-free so it runs as a plain unit test.
 */
internal class PlaybackSpeedMemory(
    private val scope: CoroutineScope,
    private val write: suspend (Float) -> Unit,
    private val onWriteFailed: (Exception) -> Unit = {},
) {
    private val pending = MutableStateFlow<Float?>(null)
    private var writer: Job? = null

    /** The speed last saved or restored. Null until either happens. */
    private var lastKnown: Float? = null

    /**
     * True once this launch has restored the saved speed, or once the
     * listener has picked one. Either way the saved copy must not be applied
     * again, because it would override a choice made in this launch.
     */
    private var settled = false

    /** Whether a restore would still do anything this launch. */
    val needsRestore: Boolean
        @Synchronized get() = !settled

    /** A listener chose [speed], already clamped to what this install plays. */
    @Synchronized
    fun onListenerSpeed(speed: Float) {
        if (!isStorable(speed)) return
        settled = true
        if (speed == lastKnown) return
        lastKnown = speed
        pending.value = speed
        if (writer == null) {
            writer = scope.launch {
                // StateFlow conflates: a slow write that falls behind picks up
                // only the newest value when it finishes.
                pending.filterNotNull().collect { latest ->
                    try {
                        write(latest)
                    } catch (cancellation: CancellationException) {
                        throw cancellation
                    } catch (e: Exception) {
                        onWriteFailed(e)
                    }
                }
            }
        }
    }

    /**
     * The saved speed to apply, once per launch. Null when a restore already
     * ran, when the listener already picked a speed this launch, or when the
     * saved value is not a usable speed. The caller still runs the result
     * through the entitlement clamp before playing it, and that clamped value
     * is never written back, so a stored choice survives a downgrade.
     */
    @Synchronized
    fun restoreFrom(stored: Double): Float? {
        if (settled) return null
        settled = true
        val speed = stored.toFloat()
        if (!isStorable(speed)) return null
        lastKnown = speed
        return speed
    }

    private fun isStorable(speed: Float): Boolean =
        speed.isFinite() && speed >= FreeTier.MIN_SPEED && speed <= FreeTier.MAX_SPEED
}
