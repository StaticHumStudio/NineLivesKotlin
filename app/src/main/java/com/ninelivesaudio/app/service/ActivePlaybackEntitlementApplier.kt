package com.ninelivesaudio.app.service

import com.ninelivesaudio.app.domain.model.AppSettings
import com.ninelivesaudio.app.entitlement.FreeTier

/**
 * The rendering capabilities an entitlement transition may change.
 *
 * There is deliberately no seek or position setter here. Keeping that power
 * out of the interface makes the no-position-movement contract structural.
 */
internal interface ActivePlaybackRenderTarget {
    var speed: Float
    var equalizerEnabled: Boolean
    var volumeBoostGain: Int
    var silenceSkippingEnabled: Boolean
}

internal object ActivePlaybackEntitlementApplier {
    fun apply(settings: AppSettings, isUnlocked: Boolean, target: ActivePlaybackRenderTarget) {
        // Speed is checked against what is playing right now, not the stored
        // setting. The stored copy is saved in the background and can lag a
        // fresh pick by a moment, so applying it could undo a change the
        // listener just made, mid-chapter, the moment their trial ends. Every
        // speed is free (2026-12-13), so this keeps whatever they picked.
        // Nothing here saves: a downgrade never writes over the stored choice.
        target.speed = FreeTier.effectiveSpeed(target.speed, isUnlocked)
        target.equalizerEnabled = settings.eqEnabled
        target.volumeBoostGain = settings.volumeBoostGain
        target.silenceSkippingEnabled = settings.skipSilenceEnabled
    }
}
