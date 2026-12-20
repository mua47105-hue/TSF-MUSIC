package com.tsf.music.core.mindbeat

/**
 * BAR 3.7 — the dynamic feed query builder + session-aware search vibe
 * context, ported verbatim from `feedSongQueries()` and
 * `searchVibeContext()` in `src/ai/mindbeat.ts`.
 */

private val FEED_VIBE_WORDS: Map<String, List<String>> = mapOf(
    "WIND_DOWN" to listOf("lofi", "soft", "melancholy", "unplugged"),
    "PEAK" to listOf("party", "workout", "high energy"),
    "FLOW" to listOf("hits", "vibes"),
    "SKIP_STORM" to listOf("calm", "smooth"),
)

/**
 * Dynamic song queries for the endless home feed: read from the profile's
 * real genre/language affinities + the session vibe. Empty yield (cold
 * start, kill switch) ⇒ the pager falls back to the legacy hardcoded
 * ladder ("top songs") — byte-identical behavior.
 */
fun feedSongQueries(
    profile: TasteProfile,
    session: SessionState,
    disabled: Boolean = false,
): List<String> {
    if (disabled) return emptyList()
    val queries = mutableListOf<String>()
    val vibe = session.vibe.wire
    val moodWords = FEED_VIBE_WORDS[vibe] ?: emptyList()
    // Real genre affinities only (the __mood keys are internal buckets).
    val genres = profile.genres.entries
        .filter { !it.key.startsWith("__") && it.value.w > 0.5 }
        .sortedByDescending { it.value.w }
        .take(3)
        .map { it.key }
    val langs = profile.languages.entries
        .sortedByDescending { it.value.w }
        .take(2)
        .map { it.key }
    // The mind-reading combos: mood × genre × language.
    for (g in genres) {
        if (moodWords.isNotEmpty()) queries.add("${moodWords[0]} $g")
        queries.add("$g songs")
    }
    for (l in langs) {
        if (moodWords.size > 1) queries.add("${moodWords[1]} $l songs")
        queries.add("$l ${if (vibe == "PEAK") "party" else "hits"}")
    }
    // Honest dedup + cap — the pager walks this as a ladder.
    val seen = LinkedHashSet<String>()
    for (q in queries) {
        val normalized = q.replace(Regex("\\s+"), " ").trim()
        if (normalized.isNotEmpty()) seen.add(normalized)
    }
    return seen.take(12)
}

data class SearchVibeContext(
    val targetEnergy: Double,
    val maxBonus: Double,
)

/**
 * The search ranker's vibe context: the session's target energy and the
 * bonus ceiling. Null when the room gives no signal (WARMUP / cold start /
 * kill switch) — the ranker then behaves exactly as before.
 */
fun searchVibeContext(
    session: SessionState,
    disabled: Boolean = false,
): SearchVibeContext? {
    if (disabled) return null
    val target = SearchVibe.TARGET_ENERGY[session.vibe.wire] ?: return null
    return SearchVibeContext(targetEnergy = target, maxBonus = SearchVibe.MAX_BONUS)
}

/** Legacy feed ladder head — the pager's byte-identical fallback. */
const val LEGACY_FEED_FIRST_QUERY: String = "top songs"
