package com.tsf.music.core.search

import com.tsf.music.core.model.Track
import com.tsf.music.core.network.AbortSignal

/**
 * SEARCH V2 engine contracts (shared by the orchestrator + prefetch).
 */

const val SIG_HIT: String = "hit"
const val SIG_RESCUED: String = "rescued"
const val SIG_PARTIAL: String = "partial"
const val SIG_ZERO: String = "zero"

/** Deps the engine needs from the host app (mindbeat on-device). */
interface EngineDeps : LearnDeps {
    fun artistAffinity(artist: String): Double = 0.0
    fun mutedArtists(): Set<String> = emptySet()
    /** BAR 3.8 — session vibe context (null when the room is quiet). */
    fun sessionVibe(): SessionVibe? = null
    /** BAR 3.8 — baked-energy lookup for the vibe alignment bonus. */
    fun trackEnergy(title: String, artist: String): Double? = null
}

data class SearchV2Result(
    val tracks: List<Track>,
    val degraded: Boolean = false,
    val plan: SearchPlan? = null,
    val topReason: String? = null,
    val corrected: String? = null,
    val relaxedFrom: String? = null,
    val relaxedQuery: String? = null,
    val latencyMs: Long = 0,
    val correlationId: String = "",
    val probes: List<String> = emptyList(),
    /** SIG (§3.1): the declared four-state outcome — the UI must show it */
    val sigState: String? = null,
    /** title-matching pool artists for the S-PARTIAL disambiguation chips */
    val partialArtists: List<String>? = null,
)

data class SearchV2Options(
    val signal: AbortSignal? = null,
    val deps: EngineDeps? = null,
    /** progressive paint: ranked primary pool before slow probes finish */
    val onEarly: ((SearchV2Result) -> Unit)? = null,
)

typealias SearchEngine = suspend (query: String, options: SearchV2Options) -> SearchV2Result
