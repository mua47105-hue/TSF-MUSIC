package com.tsf.music.core.audio

import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

const val CROSSFADE_KEY: String = "tsf.crossfade.v1"

/**
 * Crossfade math + ramp state — exact port of `src/player/crossfade.ts`.
 * Equal-power cosine out-gain `cos(p·π/2)` by default, linear legacy
 * selectable; 0 s is a byte-exact no-op; ticks are fed from the service's
 * progress events and report through the volume bus.
 */

fun clampCrossfadeSeconds(value: Any?): Int {
    val n = when (value) {
        is Number -> value.toDouble()
        is String -> {
            val raw = value.trim()
            if (raw.isEmpty()) 0.0 else raw.toDoubleOrNull() ?: Double.NaN
        }
        else -> Double.NaN
    }
    if (!n.isFinite()) return 0
    val rounded = jsRound(n)
    return max(0, min(CrossfadeTuning.MAX_SECONDS.toLong(), rounded)).toInt()
}

/** Equal-power out-gain: cos(p·π/2); linear legacy = 1−p. */
fun fadeCurveFactor(
    progress: Double,
    curve: String = CrossfadeTuning.CURVE,
): Double {
    val p = max(0.0, min(1.0, progress))
    if (curve == "linear") return 1.0 - p
    if (p >= 1.0) return 0.0
    return cos((p * Math.PI) / 2.0)
}

/** Equal-power in-gain paired with [fadeCurveFactor]: sin(p·π/2). */
fun fadeCurveInFactor(
    progress: Double,
    curve: String = CrossfadeTuning.CURVE,
): Double {
    val p = max(0.0, min(1.0, progress))
    if (curve == "linear") return p
    if (p >= 1.0) return 1.0
    return sin((p * Math.PI) / 2.0)
}

fun fadeFactorFor(positionSec: Double, durationSec: Double, fadeSeconds: Double): Double {
    if (!(fadeSeconds > 0.0) || !(durationSec > 0.0)) return 1.0
    val remaining = durationSec - positionSec
    if (remaining >= fadeSeconds) return 1.0
    if (remaining <= 0.0) return 0.0
    val progress = 1.0 - remaining / fadeSeconds
    return fadeCurveFactor(progress)
}

/**
 * Dual-player ramp contract (D21): when the outgoing player A is in the
 * final fade window, A ramps down on the selected curve while incoming B
 * ramps up on the paired equal-power curve; at p=1 handoff to B is exact
 * (A silent, B unity) and for linear the gains sum to 1 (no dip).
 */
data class DualRampGains(val gainA: Double, val gainB: Double)

fun dualRampAt(
    progress: Double,
    curve: String = CrossfadeTuning.CURVE,
): DualRampGains {
    val p = max(0.0, min(1.0, progress))
    return DualRampGains(
        gainA = fadeCurveFactor(p, curve),
        gainB = fadeCurveInFactor(p, curve),
    )
}

/** Tracks a single active crossfade over two players (pure scheduling). */
class DualCrossfadeCoordinator(
    private val curve: String = CrossfadeTuning.CURVE,
) {
    var progress: Double = 0.0
        private set
    var gainA: Double = 1.0
        private set
    var gainB: Double = 0.0
        private set
    var handoffComplete: Boolean = false
        private set

    fun begin(): Unit {
        progress = 0.0
        gainA = 1.0
        gainB = 0.0
        handoffComplete = false
    }

    /** Advance the ramp to p ∈ [0,1]; returns the gains to apply. */
    fun advance(p: Double): DualRampGains {
        val safe = max(0.0, min(1.0, if (p.isFinite()) p else 0.0))
        progress = safe
        val g = dualRampAt(safe, curve)
        gainA = g.gainA
        gainB = g.gainB
        handoffComplete = safe >= 1.0
        return g
    }

    fun reset(): Unit {
        progress = 0.0
        gainA = 1.0
        gainB = 0.0
        handoffComplete = false
    }
}

class CrossfadeEngine(
    private val bus: VolumeBus,
    private val persist: suspend (Int) -> Unit = {},
    private val curve: String = CrossfadeTuning.CURVE,
) {
    var seconds: Int = CrossfadeTuning.DEFAULT_SECONDS
        private set
    private var lastPositionSec: Double = -1.0
    private var lastApplied: Double = 1.0

    fun loadPersisted(seconds: Any?) {
        if (seconds != null) this.seconds = clampCrossfadeSeconds(seconds)
    }

    suspend fun setSeconds(v: Any?) {
        seconds = clampCrossfadeSeconds(v)
        if (seconds == 0) resetRamp()
        if (seconds > 0 || v != null) {
            try {
                persist(seconds)
            } catch (t: Throwable) {
                rethrowCancellation(t)
                Unit
            }
        }
    }

    /**
     * Feeds the ramp from a playback progress tick.
     *
     * When [applyBusFade] is true (single-deck playback) the fade factor is
     * written to the [VolumeBus] as [FadeOwner.CROSSFADE]. When a dual-deck
     * [CrossfadeSurface] owns the equal-power per-deck ramp (D21), callers
     * pass false: the two deck gains already carry `cos`/`sin`, so also
     * applying the same `cos` fade on the bus would stack to `cos²`/`cos·sin`
     * (a −3 dB dip and near-silent incoming deck at handoff, #174). Any
     * stale bus-owned crossfade fade is released so the bus supplies only
     * the base `smartVolume × replayGain × sleep/focus` product.
     */
    fun tick(positionSec: Double, durationSec: Double, applyBusFade: Boolean = true) {
        if (positionSec < lastPositionSec - CrossfadeTuning.BACK_JUMP_TOLERANCE_SEC) {
            resetRamp()
        }
        lastPositionSec = positionSec
        if (seconds <= 0) return
        if (!applyBusFade) {
            if (lastApplied != 1.0) {
                lastApplied = 1.0
                bus.clearFadeFactor(FadeOwner.CROSSFADE)
            }
            return
        }
        val f = fadeFactor(positionSec, durationSec)
        if (f == lastApplied) return
        lastApplied = f
        if (f >= 1.0) bus.clearFadeFactor(FadeOwner.CROSSFADE)
        else bus.setFadeFactor(FadeOwner.CROSSFADE, f)
    }

    fun fadeFactor(positionSec: Double, durationSec: Double): Double =
        fadeFactorFor(positionSec, durationSec, seconds.toDouble())

    fun resetRamp() {
        lastPositionSec = -1.0
        lastApplied = 1.0
        bus.clearFadeFactor(FadeOwner.CROSSFADE)
    }

    fun resetForTests() {
        seconds = CrossfadeTuning.DEFAULT_SECONDS
        resetRamp()
    }
}
