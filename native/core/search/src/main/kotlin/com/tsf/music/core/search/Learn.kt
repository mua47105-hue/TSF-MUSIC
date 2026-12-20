package com.tsf.music.core.search

import kotlinx.coroutines.CancellationException

import com.tsf.music.core.model.Track
import com.tsf.music.core.network.NetworkRuntime
import kotlin.math.exp
import kotlin.math.ln

/**
 * SEARCH V2 · S5 — LEARN (async, AFTER paint — 0 ms on critical path).
 *
 * Exact Kotlin port of `src/search/learn.ts` (invariant B23):
 *   • fragment→track kv cache (repeat lyric searches ≈ instant)
 *   • engagement reads for the ranker (same normalized query, 21d half-life)
 *   • sourceTrust.search feeding (clicked track ≥30% listen = credit)
 *   • kill switch (`disabled`) pauses every S5 write
 */

const val FRAGMENT_KEY: String = "searchResolves"
const val ENGAGEMENT_WINDOW_DAYS: Int = 21
const val HALF_LIFE_DAYS: Int = 21
const val MAX_RESOLVES: Int = 500

data class ResolvedFragment(
    val trackId: String,
    val saavnId: String? = null,
    val title: String,
    val artist: String,
    val at: Long,
)

data class LearnEvent(
    val type: String,
    val ts: Long,
    val trackId: String? = null,
    val payload: Map<String, Any?> = emptyMap(),
)

data class ListenEvidence(
    val trackId: String,
    val ts: Long,
    val ratio: Double,
)

/** Minimal kv + event-reader interfaces — satisfied by the host facade. */
interface LearnDeps {
    suspend fun <T> kvGet(key: String): T?
    suspend fun kvSet(key: String, value: Any?)
    suspend fun eventsSince(ts: Long): List<LearnEvent>
    fun disabled(): Boolean
}

/** Persist a fragment→track resolution (called on click). */
suspend fun rememberResolve(
    deps: LearnDeps,
    normalizedQuery: String,
    track: Track,
) {
    if (deps.disabled()) return
    try {
        val map = (deps.kvGet<Map<String, ResolvedFragment>>(FRAGMENT_KEY) ?: emptyMap()).toMutableMap()
        map[normalizedQuery] = ResolvedFragment(
            trackId = track.id,
            saavnId = track.saavnId,
            title = track.title,
            artist = track.artist,
            at = NetworkRuntime.nowMs(),
        )
        val keys = map.keys.toList()
        if (keys.size > MAX_RESOLVES) {
            // evict oldest
            keys.sortedBy { map[it]?.at ?: 0L }
                .take(keys.size - MAX_RESOLVES)
                .forEach { map.remove(it) }
        }
        deps.kvSet(FRAGMENT_KEY, map)
    } catch (t: Throwable) {
        if (t is CancellationException) throw t
        NetworkRuntime.bestEffortFailure("search.learn.rememberResolve", t)
    }
}

/** Look up a remembered resolution for a normalized query. */
suspend fun recallResolve(
    deps: LearnDeps,
    normalizedQuery: String,
): ResolvedFragment? {
    return try {
        val map = deps.kvGet<Map<String, ResolvedFragment>>(FRAGMENT_KEY) ?: emptyMap()
        map[normalizedQuery]
    } catch (t: Throwable) {
        if (t is CancellationException) throw t
        NetworkRuntime.bestEffortFailure("search.learn.recallResolve", t)
        null
    }
}

/**
 * Engagement for the ranker: trackId → 0..1.2, computed from correlated
 * SEARCH_CLICK events for the SAME normalized query, decayed by a 21-day
 * half-life. 0.6/click (decayed), cap 1.2.
 */
suspend fun engagementForQuery(
    deps: LearnDeps,
    normalizedQuery: String,
    now: Long = NetworkRuntime.nowMs(),
): Map<String, Double> {
    return try {
        if (deps.disabled()) return emptyMap()
        val since = now - ENGAGEMENT_WINDOW_DAYS * 24L * 3600L * 1000L
        val events = deps.eventsSince(since)
        val out = LinkedHashMap<String, Double>()
        val lambda = ln(2.0) / (HALF_LIFE_DAYS * 24.0 * 3600.0 * 1000.0)
        for (e in events) {
            if (e.type != "SEARCH_CLICK" || e.trackId == null) continue
            val q = e.payload["normalizedQuery"] as? String ?: continue
            if (q != normalizedQuery) continue
            val age = now - e.ts
            val decay = exp(-lambda * age)
            out[e.trackId] = minOf(1.2, (out[e.trackId] ?: 0.0) + 0.6 * decay)
        }
        out
    } catch (t: Throwable) {
        if (t is CancellationException) throw t
        NetworkRuntime.bestEffortFailure("search.learn.engagementForQuery", t)
        emptyMap()
    }
}

/**
 * sourceTrust.search feeding: search-clicked tracks that reach ≥30%
 * listen credit the channel.
 */
fun credibleSearchClicks(
    events: List<LearnEvent>,
    listensSince: List<ListenEvidence>,
): Set<String> {
    val clicked = HashSet<String>()
    for (e in events) {
        if (e.type == "SEARCH_CLICK" && e.trackId != null) clicked.add(e.trackId)
    }
    val credited = LinkedHashSet<String>()
    for (l in listensSince) {
        if (clicked.contains(l.trackId) && l.ratio * 100.0 >= 30.0) credited.add(l.trackId)
    }
    return credited
}
