package com.tsf.music.core.search

import com.tsf.music.core.model.Track

/**
 * SEARCH V2 · S4 — RECOVER (relaxation ladder for thin/zero results).
 *
 * Exact Kotlin port of `src/search/recover.ts` (invariant B22).
 * Rungs: dropRarest → stripTypeWords → bestFragment (engine caps at 2).
 */

const val THIN_THRESHOLD: Int = 3

data class RecoveryOutcome(
    val tracks: List<Track>,
    /** which rung produced the results (for the "Showing results for …" label) */
    val relaxedFrom: String? = null,
    /** the relaxed query actually searched */
    val relaxedQuery: String? = null,
    val didYouMean: List<String> = emptyList(),
)

/** idf-ish token rarity for drop-the-rarest selection. */
internal fun rarestToken(tokens: List<String>): String? {
    var rarest: String? = null
    var score = -1.0
    for (t in tokens) {
        val s = when {
            TYPE_WORDS.contains(t) -> 0.1
            t.length <= 2 -> 0.4
            t.length <= 4 -> 1.2
            else -> 2.0
        }
        if (s > score) {
            score = s
            rarest = t
        }
    }
    return rarest
}

/** Rung 1: drop the lowest-signal token (typos/garbage die here). */
fun dropRarest(plan: SearchPlan): SearchPlan? {
    val candidates = plan.tokens.filter { it.length >= 3 && !TYPE_WORDS.contains(it) }
    val drop = rarestToken(candidates) ?: return null
    if (plan.tokens.size <= 2) return null
    val kept = plan.tokens.filter { it != drop }
    if (kept.isEmpty()) return null
    return planSearch(kept.joinToString(" "))
}

/** Rung 2: strip type words ("asdf song" → "asdf"). */
fun stripTypeWords(plan: SearchPlan): SearchPlan? {
    val kept = plan.tokens.filter { !TYPE_WORDS.contains(it) }
    if (kept.isEmpty() || kept.size == plan.tokens.size) return null
    return planSearch(kept.joinToString(" "))
}

/** Rung 3: split — artist_title keeps its best window / artist only. */
fun bestFragment(plan: SearchPlan): SearchPlan? {
    val seed = plan.windows.firstOrNull()
        ?: if (plan.kind == "artist_title") plan.artistTokens.joinToString(" ") else ""
    if (seed.isEmpty() || seed == plan.normalized) return null
    return planSearch(seed)
}

val RELAXATION_RUNGS: List<(SearchPlan) -> SearchPlan?> = listOf(
    ::dropRarest,
    ::stripTypeWords,
    ::bestFragment,
)
