package com.tsf.music.core.audio

import kotlin.math.max
import kotlin.math.min

/**
 * Pure volume composition — port of `composeVolume` in
 * `src/player/volumeBus.ts`. Multiplier clamped to [0, SMART_VOLUME.max],
 * gain clamped to the ±6 dB linear band, fade to [0,1]; final ceiling is
 * the honest product band 1.05 × 10^(6/20). Legacy two-argument call is
 * `composeVolume(multiplier, fadeFactor)` with gain 1.0.
 */
fun composeVolume(
    multiplier: Double,
    fadeFactor: Double,
    gainFactor: Double = 1.0,
): Double {
    val m = max(0.0, min(SmartVolumeTuning.MAX, multiplier))
    val g = max(ReplayGainTuning.MIN_FACTOR, min(ReplayGainTuning.MAX_FACTOR, gainFactor))
    val f = max(0.0, min(1.0, fadeFactor))
    val v = m * g * f
    return max(0.0, min(SmartVolumeTuning.MAX * ReplayGainTuning.MAX_FACTOR, v))
}

/**
 * The single writer of player volume. Every volume-affecting feature
 * reports its factor here; the bus multiplies and writes once via the
 * injected [writeVolume] sink. Writes are deduplicated on the unchanged
 * product. Non-finite rogue factors degrade to 1.0 (a broken factor can
 * never poison the next write); negative factors clamp to 0.
 */
class VolumeBus(private val writeVolume: (Double) -> Unit = {}) {
    private val factors = LinkedHashMap<FadeOwner, Double>()
    private var multiplier: Double = 1.0
    private var rgFactor: Double = 1.0
    private var lastWritten: Double = 1.0
    var writeCount: Int = 0
        private set

    val lastWrittenVolume: Double get() = lastWritten

    private fun clamp01(v: Double): Double =
        if (!v.isFinite()) 1.0 else max(0.0, min(1.0, v))

    fun activeFadeFactor(): Double {
        for (owner in VOLUME_FADE_PRECEDENCE) {
            val f = factors[owner]
            if (f != null) return clamp01(f)
        }
        return 1.0
    }

    fun activeFadeOwner(): FadeOwner? {
        for (owner in VOLUME_FADE_PRECEDENCE) {
            if (factors.containsKey(owner)) return owner
        }
        return null
    }

    fun ownsFade(owner: FadeOwner): Boolean = activeFadeOwner() == owner

    private fun recompute() {
        val v = composeVolume(multiplier, activeFadeFactor(), rgFactor)
        if (v == lastWritten) return
        lastWritten = v
        writeCount += 1
        writeVolume(v)
    }

    fun setSmartVolumeMultiplier(m: Double) {
        multiplier = if (!m.isFinite()) 1.0 else max(0.0, min(SmartVolumeTuning.MAX, m))
        recompute()
    }

    fun setReplayGainFactor(factor: Double) {
        rgFactor = if (factor.isFinite()) {
            max(ReplayGainTuning.MIN_FACTOR, min(ReplayGainTuning.MAX_FACTOR, factor))
        } else {
            1.0
        }
        recompute()
    }

    fun setFadeFactor(owner: FadeOwner, factor: Double) {
        factors[owner] = clamp01(factor)
        recompute()
    }

    fun clearFadeFactor(owner: FadeOwner) {
        factors.remove(owner)
        recompute()
    }

    fun resetForTests() {
        factors.clear()
        multiplier = 1.0
        rgFactor = 1.0
        lastWritten = 1.0
        writeCount = 0
    }
}
