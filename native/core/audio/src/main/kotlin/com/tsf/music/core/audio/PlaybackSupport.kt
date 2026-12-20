package com.tsf.music.core.audio

import com.tsf.music.core.model.Track
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * Playback support pure cores ported 1:1 from `src/player/`:
 * likeBatch.ts (D12), queueOptimizer.ts (D11), saavnRescue.ts (D43),
 * spreadShuffle.ts (D44).
 */

// ── likeBatch.ts ────────────────────────────────────────────────────────
fun pickUnfavorited(tracks: List<Track>, favoriteIds: Set<String>): List<Track> {
    val seen = HashSet<String>()
    val fresh = ArrayList<Track>()
    for (t in tracks) {
        if (t.id.isEmpty()) continue
        if (favoriteIds.contains(t.id)) continue
        if (!seen.add(t.id)) continue
        fresh.add(t)
    }
    return fresh
}

// ── queueOptimizer.ts ───────────────────────────────────────────────────
data class VibeResult<T>(
    val order: List<T>,
    val largestStep: Double,
    val pinnedKept: Int,
)

fun energyOf(trackId: String, features: Map<String, Double>): Double {
    val e = features[trackId] ?: return QueueVibeTuning.MISSING_ENERGY
    if (!e.isFinite()) return QueueVibeTuning.MISSING_ENERGY
    return max(0.0, min(1.0, e))
}

private fun roundMs(v: Double): Double = Math.round(v * 1000.0) / 1000.0

fun largestEnergyStep(order: List<Track>, features: Map<String, Double>): Double {
    var maxStep = 0.0
    for (i in 1 until order.size) {
        val d = abs(energyOf(order[i].id, features) - energyOf(order[i - 1].id, features))
        if (d > maxStep) maxStep = d
    }
    return roundMs(maxStep)
}

fun stepWithinBound(largestStep: Double): Boolean =
    largestStep <= CadenceTuning.AI_MAX_ENERGY_STEP + 1e-9

fun optimizeQueueByVibe(
    tracks: List<Track>,
    features: Map<String, Double>,
    pinned: List<String>,
    seedEnergy: Double? = null,
): VibeResult<Track> {
    val pinnedSet = pinned.toSet()
    val pinnedKept = tracks.count { pinnedSet.contains(it.id) }
    val result = arrayOfNulls<Track>(tracks.size)
    val remaining = ArrayList<Track>()
    tracks.forEachIndexed { i, t ->
        if (pinnedSet.contains(t.id)) result[i] = t else remaining.add(t)
    }
    val seedValid = seedEnergy != null && seedEnergy.isFinite()
    var current = if (seedValid) {
        max(0.0, min(1.0, seedEnergy!!))
    } else if (remaining.isNotEmpty()) {
        remaining.sumOf { energyOf(it.id, features) } / remaining.size
    } else {
        QueueVibeTuning.MISSING_ENERGY
    }
    for (i in result.indices) {
        if (result[i] != null) continue
        if (remaining.isEmpty()) break
        var bestIdx = 0
        var bestDist = Double.POSITIVE_INFINITY
        var bestWithinIdx = -1
        var bestWithinDist = Double.POSITIVE_INFINITY
        for (j in remaining.indices) {
            val d = abs(energyOf(remaining[j].id, features) - current)
            if (d < bestDist) {
                bestDist = d
                bestIdx = j
            }
            if (d <= CadenceTuning.AI_MAX_ENERGY_STEP + 1e-9 && d < bestWithinDist) {
                bestWithinDist = d
                bestWithinIdx = j
            }
        }
        val picked = remaining.removeAt(if (bestWithinIdx >= 0) bestWithinIdx else bestIdx)
        result[i] = picked
        current = energyOf(picked.id, features)
    }
    val order = result.filterNotNull()
    val walkMax = largestEnergyStep(order, features)
    val seedStep = if (seedValid && order.isNotEmpty()) {
        abs(energyOf(order[0].id, features) - max(0.0, min(1.0, seedEnergy!!)))
    } else {
        0.0
    }
    return VibeResult(order, roundMs(max(walkMax, seedStep)), pinnedKept)
}

// ── saavnRescue.ts ──────────────────────────────────────────────────────
private const val SAAVN_FAILED_CAP = 200

fun saavnRescueId(t: Track): String? {
    if (t.source != com.tsf.music.core.model.TrackSource.SAAVN) return null
    val rawId = (t.saavnId ?: t.id.removePrefix("saavn-")).trim()
    return rawId.ifEmpty { null }
}

class SaavnRescue(
    private val fetchById: suspend (String) -> Track?,
) {
    private val failedIds = LinkedHashSet<String>()

    suspend fun resolveSaavnRow(t: Track): Track? {
        val rawId = saavnRescueId(t) ?: return null
        if (failedIds.contains(rawId)) return null
        val fresh = try {
            fetchById(rawId)
        } catch (t: Throwable) {
            rethrowCancellation(t)
            null
        }
        if (fresh == null) {
            failedIds.add(rawId)
            while (failedIds.size > SAAVN_FAILED_CAP) {
                val oldest = failedIds.firstOrNull() ?: break
                failedIds.remove(oldest)
            }
            return null
        }
        return fresh
    }

    fun failedCount(): Int = failedIds.size

    fun resetForTests() {
        failedIds.clear()
    }
}

// ── spreadShuffle.ts + seeded rng ───────────────────────────────────────
interface SpreadTrack {
    val id: String
    val artist: String
}

data class SpreadItem(override val id: String, override val artist: String) : SpreadTrack

/** FNV-1a 32-bit hash, matching `src/ai/core/time.ts` hash32. */
fun hash32(input: String): Int {
    var h = 2166136261.toInt()
    for (i in input.indices) {
        h = h xor input[i].code
        h *= 16777619
    }
    return h
}

fun hash32Unsigned(input: String): Long = hash32(input).toLong() and 0xFFFFFFFFL

/** mulberry32 seeded PRNG — deterministic, allocation-free generator. */
fun seededRandom(seed: Long): () -> Double {
    var a = seed.toInt()
    return {
        a = (a + 0x6d2b79f5).toInt()
        var t = (a xor (a ushr 15)) * (a or 1)
        t = (t + ((t xor (t ushr 7)) * (61 or t))) xor t
        val u = (t xor (t ushr 14)).toLong() and 0xFFFFFFFFL
        u / 4294967296.0
    }
}

fun seededRandom(seed: Int): () -> Double = seededRandom(seed.toLong() and 0xFFFFFFFFL)

private fun artistGroupKey(artist: String): String {
    val first = artist.split(Regex("[,&]")).firstOrNull()?.trim() ?: ""
    return first.lowercase().replace(Regex("\\s+"), " ")
}

private fun <T> fisherYatesInPlace(arr: MutableList<T>, rng: () -> Double) {
    for (i in arr.size - 1 downTo 1) {
        val j = floor(rng() * (i + 1)).toInt()
        val tmp = arr[i]
        arr[i] = arr[j]
        arr[j] = tmp
    }
}

/** Artist-spread shuffle: group, Fisher-Yates inside group, weighted interleave. */
fun <T : SpreadTrack> spreadShuffle(tracks: List<T>, rng: () -> Double): List<T> {
    if (tracks.isEmpty()) return emptyList()
    val groups = LinkedHashMap<String, MutableList<T>>()
    for (t in tracks) {
        val key = artistGroupKey(t.artist).ifEmpty { "\u0000unknown" }
        groups.getOrPut(key) { ArrayList() }.add(t)
    }
    for (g in groups.values) fisherYatesInPlace(g, rng)

    val remaining = LinkedHashMap<String, ArrayDeque<T>>()
    for ((k, v) in groups) remaining[k] = ArrayDeque(v)
    val lastPickTurn = HashMap<String, Int>()
    val out = ArrayList<T>(tracks.size)
    val total = tracks.size
    for (turn in 0 until total) {
        var bestKey: String? = null
        var bestWeight = -1.0
        for ((artist, group) in remaining) {
            if (group.isEmpty()) continue
            val since = turn - (lastPickTurn[artist] ?: -1)
            val jitter = 0.5 + rng()
            val weight = since * group.size * jitter
            if (weight > bestWeight) {
                bestWeight = weight
                bestKey = artist
            }
        }
        val key = bestKey ?: break
        val pickGroup = remaining[key]!!
        val track = pickGroup.removeFirst()
        if (pickGroup.isEmpty()) remaining.remove(key)
        lastPickTurn[key] = turn
        out.add(track)
    }
    return out
}

fun shuffleSeedFor(ids: List<String>, epochMs: Long, hash: (String) -> Int = ::hash32): Int =
    hash("${ids.joinToString(",")}|${Math.floorDiv(epochMs, SpreadShuffleTuning.SEED_BUCKET_MS)}")
