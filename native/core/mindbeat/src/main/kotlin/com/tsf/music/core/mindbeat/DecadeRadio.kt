package com.tsf.music.core.mindbeat

import com.tsf.music.core.model.Track
import kotlin.math.floor

/**
 * DECADE RADIO (MAGNUM OPUS · F16) pure core — exact port of
 * `src/ai/decadeRadio.ts`. Deterministic three-rung ladder for a year
 * (exact year → decade → decade bollywood); year filtering keeps rows
 * without year metadata honestly.
 */

data class QueryLadder(
    /** the exact-year rung, e.g. "1994 hits" */
    val exact: String,
    /** the decade rung, e.g. "90s hits" */
    val decade: String,
    /** the genre rung, e.g. "90s bollywood" */
    val genre: String,
    /** the decade bucket (1994 → 1990) */
    val decadeStart: Int,
)

private fun decadeName(decadeStart: Int): String {
    val d2 = floor((decadeStart % 100) / 10.0).toInt()
    val names = mapOf(
        0 to "00s",
        1 to "10s",
        2 to "20s",
        9 to "90s",
        8 to "80s",
        7 to "70s",
        6 to "60s",
    )
    return names[d2] ?: "${decadeStart}s"
}

/** THE LADDER (pure, deterministic): year in → the three search rungs. */
fun decadeQuery(year: Int): QueryLadder {
    val y = maxOf(DecadeRadio.MIN_YEAR, minOf(DecadeRadio.MAX_YEAR, floor(year.toDouble()).toInt()))
    val decadeStart = (y / 10) * 10
    val name = decadeName(decadeStart)
    return QueryLadder(
        exact = "$y hits",
        decade = "$name hits",
        genre = "$name bollywood",
        decadeStart = decadeStart,
    )
}

/**
 * Year filtering (pure): a row WITH a year must sit inside the decade;
 * a row WITHOUT a year stays (honest about missing metadata).
 */
fun inDecade(track: Track, decadeStart: Int): Boolean = inDecade(track.year, decadeStart)

fun inDecade(year: Int?, decadeStart: Int): Boolean {
    if (year == null || year <= 0) return true
    return (year / 10) * 10 == decadeStart
}
