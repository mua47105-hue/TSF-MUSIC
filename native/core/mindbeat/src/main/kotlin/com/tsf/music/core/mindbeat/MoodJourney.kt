package com.tsf.music.core.mindbeat

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.sign
import kotlin.math.sqrt

/**
 * MOOD JOURNEY (MAGNUM OPUS · F14) pure core — exact port of
 * `src/ai/moodJourney.ts`. `planMoodPath` walks linearly from `from`
 * toward `to` with each slot bounded by [MoodJourney.MAX_STEP] per axis;
 * `assignSlots` greedily matches unused candidates within
 * [MoodJourney.MAX_CANDIDATE_DISTANCE] and reports honest skipped slots.
 */

data class MoodSlot(
    val energy: Double,
    val valence: Double,
    /** 1-based slot index (for the honest UI when a slot is skipped). */
    val slot: Int,
)

private fun clamp01(v: Double): Double =
    if (v.isFinite()) maxOf(0.0, minOf(1.0, v)) else 0.0

private fun stepToward(from: Double, to: Double): Double {
    val d = to - from
    if (abs(d) <= MoodJourney.MAX_STEP) return clamp01(to)
    return clamp01(from + sign(d) * MoodJourney.MAX_STEP)
}

fun planMoodPath(from: MoodPoint, to: MoodPoint, count: Int): List<MoodSlot> {
    val n = maxOf(0, floor(count.toDouble()).toInt())
    if (n == 0) return emptyList()
    val out = ArrayList<MoodSlot>(n)
    var energy = clamp01(from.energy)
    var valence = clamp01(from.valence)
    for (i in 1..n) {
        energy = stepToward(energy, to.energy)
        valence = stepToward(valence, to.valence)
        out.add(MoodSlot(energy = energy, valence = valence, slot = i))
    }
    return out
}

/** Distance in the (energy, valence) proxy space (both axes weighted). */
fun moodDistance(a: MoodPoint, b: MoodPoint): Double {
    val de = a.energy - b.energy
    val dv = a.valence - b.valence
    return sqrt(de * de + dv * dv)
}

data class MoodPick<T>(val slot: MoodSlot, val track: T)

data class MoodAssignment<T>(
    val picks: List<MoodPick<T>>,
    val skippedSlots: List<Int>,
)

/** Greedy slot matcher (in slot order, nearest unused candidate). */
fun <T> assignSlots(
    slots: List<MoodSlot>,
    candidates: List<T>,
    idOf: (T) -> String,
    featureOf: (T) -> MoodPoint,
): MoodAssignment<T> {
    val used = HashSet<String>()
    val picks = mutableListOf<MoodPick<T>>()
    val skipped = mutableListOf<Int>()
    for (slot in slots) {
        var best: T? = null
        var bestId: String? = null
        var bestDist = Double.POSITIVE_INFINITY
        for (c in candidates) {
            val id = idOf(c)
            if (used.contains(id)) continue
            val d = moodDistance(MoodPoint(slot.energy, slot.valence), featureOf(c))
            if (d < bestDist) {
                bestDist = d
                best = c
                bestId = id
            }
        }
        if (best != null && bestDist <= MoodJourney.MAX_CANDIDATE_DISTANCE) {
            used.add(bestId!!)
            picks.add(MoodPick(slot, best))
        } else {
            skipped.add(slot.slot)
        }
    }
    return MoodAssignment(picks, skipped)
}
