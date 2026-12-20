package com.tsf.music.core.mindbeat

import com.tsf.music.core.model.GradeWeights
import com.tsf.music.core.model.ListenGrade
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * THE THOMPSON-SAMPLING BANDIT (Phase 3) — pure arm math ported from
 * `src/ai/core/bandit.ts`. The stateful Bandit store lives in [BanditStore].
 *
 * Arms: `t:<trackId>` (powers hard veto + freshness), `a:<artistKey>`
 * (ranking + onboarding seeds), `s:<shelfId>:<block>` (shelf calibration).
 */

data class Arm(
    var alpha: Double,
    var beta: Double,
    /** Last-update epoch ms — drives exponential decay toward the prior. */
    var ts: Long? = null,
)

fun freshArm(): Arm = Arm(Bandit.PRIOR_STRENGTH, Bandit.PRIOR_STRENGTH)

fun artistArmKey(artist: String): String = "a:${artist.trim().lowercase()}"

fun trackArmKey(trackId: String): String = "t:$trackId"

fun shelfArmKey(shelfId: String, block: String): String = "s:$shelfId:$block"

/**
 * One arm's evidence decayed toward the uniform prior by elapsed time:
 * α' = 1 + (α−1)·0.5^(Δt/τ), β' likewise (τ = HALF_LIFE.banditArm days).
 * Δt ≤ 0 or missing ts ⇒ the arm unchanged. Sequential decays compound
 * because each carries ts = nowMs.
 */
fun decayArm(arm: Arm, nowMs: Long, prior: Double = Bandit.PRIOR_STRENGTH): Arm {
    val ts = arm.ts ?: return arm
    val dtDays = (nowMs - ts).toDouble() / 86_400_000.0
    if (dtDays <= 0.0) return arm
    val factor = 0.5.pow(dtDays / HalfLife.BANDIT_ARM)
    return Arm(
        alpha = prior + (arm.alpha - prior) * factor,
        beta = prior + (arm.beta - prior) * factor,
        ts = nowMs,
    )
}

data class GradeEvidence(val positive: Boolean, val w: Double)

/** Grade → (positive?, weight), all derived from GRADE_WEIGHTS. */
fun gradeEvidence(grade: ListenGrade): GradeEvidence = when (grade) {
    ListenGrade.COMPLETED -> GradeEvidence(true, GradeWeights.COMPLETED)
    ListenGrade.REPLAY -> GradeEvidence(true, GradeWeights.COMPLETED + GradeWeights.REPLAY_BONUS)
    ListenGrade.HEART -> GradeEvidence(true, GradeWeights.HEART)
    ListenGrade.DOWNLOAD -> GradeEvidence(true, GradeWeights.DOWNLOAD)
    ListenGrade.LATE_SKIP -> GradeEvidence(true, GradeWeights.LATE_SKIP)
    ListenGrade.HEART_CONTRADICT -> GradeEvidence(false, GradeWeights.HEART - GradeWeights.HEART_CONTRADICT)
    ListenGrade.MID_SKIP -> GradeEvidence(false, -GradeWeights.MID_SKIP)
    ListenGrade.EARLY_SKIP -> GradeEvidence(false, -GradeWeights.EARLY_SKIP)
    ListenGrade.INSTANT_REJECT -> GradeEvidence(false, -GradeWeights.INSTANT_REJECT)
    ListenGrade.NOT_FOR_ME -> GradeEvidence(false, -GradeWeights.NOT_FOR_ME_TRACK)
}

/** Deterministic Box-Muller normal from a uniform stream. */
private fun normalFrom(rng: () -> Double): Double {
    val u = maxOf(1e-12, rng())
    val v = rng()
    return sqrt(-2.0 * ln(u)) * cos(2.0 * Math.PI * v)
}

/** Deterministic gamma variate (Marsaglia-Tsang), shape > 0. */
internal fun gammaFrom(rng: () -> Double, shape: Double): Double {
    if (shape < 1.0) {
        // Boost: G(shape) = G(shape+1) · U^(1/shape)
        val u = maxOf(1e-12, rng())
        return gammaFrom(rng, shape + 1.0) * u.pow(1.0 / shape)
    }
    val d = shape - 1.0 / 3.0
    val c = 1.0 / sqrt(9.0 * d)
    for (i in 0 until 128) {
        val x = normalFrom(rng)
        val v = (1.0 + c * x).pow(3)
        if (v <= 0.0) continue
        val u = maxOf(1e-12, rng())
        if (ln(u) < 0.5 * x * x + d - d * ln(v)) return d * v
    }
    return d // unreachable in practice; deterministic fallback = mean
}

/**
 * One θ ~ Beta(α, β) draw, fully deterministic given the rng stream.
 * Marsaglia-Tsang gamma pairs; α=β=1 short-circuits to the uniform draw.
 */
fun sampleBetaTheta(rng: () -> Double, arm: Arm): Double {
    val alpha = arm.alpha
    val beta = arm.beta
    if (!(alpha > 0.0) || !(beta > 0.0)) return 0.5
    if (alpha == 1.0 && beta == 1.0) return rng()
    val g1 = gammaFrom(rng, alpha)
    val g2 = gammaFrom(rng, beta)
    val sum = g1 + g2
    if (sum <= 0.0) return alpha / (alpha + beta)
    return clamp(g1 / sum, 0.0, 1.0)
}

/** BAR 2.1 — reject-rate math for the hard veto. */
fun rejectRate(arm: Arm): Double {
    val total = arm.alpha + arm.beta
    if (total <= 0.0) return 0.0
    return arm.beta / total
}

/** Net evidence above the prior (α+β−2): how much this arm has LEARNED. */
fun armEvidence(arm: Arm): Double = arm.alpha + arm.beta - 2.0 * Bandit.PRIOR_STRENGTH

/** BAR 2.1 — the hard-veto predicate (>75% reject rate with ≥3 net evidence). */
fun isArmVetoed(arm: Arm): Boolean =
    armEvidence(arm) >= Bandit.VETO_MIN_EVIDENCE && rejectRate(arm) > Bandit.VETO_REJECT_RATE
