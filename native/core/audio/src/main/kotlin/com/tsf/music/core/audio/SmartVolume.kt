package com.tsf.music.core.audio

import kotlin.math.max
import kotlin.math.min

/**
 * Smart Volume — exact port of `src/player/smartVolume.ts`. Pure energy
 * curve (high-energy attenuation toward 0.82, quiet-track lift toward
 * 1.05, untouched in the middle), default ON, OFF re-applies 1.0
 * synchronously through the volume bus. Never touches device volume.
 */

fun smartVolumeMultiplier(energy: Double?): Double {
    if (energy == null || !energy.isFinite()) return 1.0
    val hi = SmartVolumeTuning.HIGH_ENERGY
    val lo = SmartVolumeTuning.LOW_ENERGY
    val hiFloor = SmartVolumeTuning.HIGH_FLOOR
    val loLift = SmartVolumeTuning.LOW_LIFT
    var m = 1.0
    if (energy > hi) {
        val span = max(1e-6, 1.0 - hi)
        m = 1.0 - ((energy - hi) / span) * (1.0 - hiFloor)
    } else if (energy < lo) {
        val span = max(1e-6, lo)
        m = 1.0 + ((lo - energy) / span) * (loLift - 1.0)
    }
    return max(SmartVolumeTuning.MIN, min(SmartVolumeTuning.MAX, m))
}

fun effectiveSmartMultiplier(energy: Double?, enabled: Boolean): Double =
    if (enabled) smartVolumeMultiplier(energy) else 1.0

class SmartVolumeController(
    private val bus: VolumeBus,
    private val getPersisted: suspend () -> Boolean? = { null },
    private val persist: suspend (Boolean) -> Unit = {},
) {
    var isActive: Boolean = SmartVolumeTuning.DEFAULT_ON
        private set
    var lastEnergy: Double? = null
        private set
    private var booted: Boolean = false
    private val listeners = LinkedHashSet<(Boolean) -> Unit>()

    fun subscribe(listener: (Boolean) -> Unit): () -> Unit {
        listeners.add(listener)
        return { listeners.remove(listener) }
    }

    fun loadPersisted(on: Boolean?) {
        if (on != null) {
            isActive = on
            listeners.toList().forEach { it(isActive) }
        }
    }

    /** One-shot boot read, idempotent (headless service calls lazily). */
    suspend fun init() {
        if (booted) return
        booted = true
        val v = try {
            getPersisted()
        } catch (t: Throwable) {
            rethrowCancellation(t)
            null
        }
        if (v != null) {
            isActive = v
            listeners.toList().forEach { it(isActive) }
        }
    }

    suspend fun setActive(on: Boolean) {
        isActive = on
        listeners.toList().forEach { it(isActive) }
        applyForTrack(lastEnergy)
        try {
            persist(on)
        } catch (t: Throwable) {
            rethrowCancellation(t)
            // storage failure never blocks the live volume apply
            Unit
        }
    }

    fun applyForTrack(energy: Double?): Double {
        lastEnergy = energy
        val m = effectiveSmartMultiplier(energy, isActive)
        bus.setSmartVolumeMultiplier(m)
        return m
    }

    fun resetForTests() {
        isActive = SmartVolumeTuning.DEFAULT_ON
        lastEnergy = null
        booted = false
        listeners.clear()
    }
}
