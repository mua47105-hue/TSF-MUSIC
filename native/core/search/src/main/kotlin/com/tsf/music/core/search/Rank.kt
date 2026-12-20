package com.tsf.music.core.search

import com.tsf.music.core.model.ReasonLines
import com.tsf.music.core.model.SearchReasonCode
import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import java.util.Locale
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow

/**
 * SEARCH V2 · S3 — RANK (pure, deterministic, ≤40 ms for 60 cands).
 *
 * Exact Kotlin port of `src/search/rank.ts` (invariants B14–B18):
 *   score = 3.0·providerRank + 2.5·qm·(0.55+0.45·precision)
 *         + 2.0·artistMatch + 1.0·personalization + 1.2·engagement
 *         + 0.5·quality + lyricBonus + vibeBonus
 */

/** BAR 3.8 session-vibe constants (`SEARCH_VIBE` in constants.ts). */
const val SEARCH_VIBE_MAX_BONUS: Double = 0.5
val SEARCH_VIBE_TARGET_ENERGY: Map<String, Double> = mapOf(
    "PEAK" to 0.85,
    "FLOW" to 0.7,
    "WIND_DOWN" to 0.2,
)

/** Fixed closed-set reason lines (B17 — no invention). */
val REASON_LINES: Map<SearchReasonCode, String> =
    SearchReasonCode.entries.associateWith { ReasonLines.forSearchCode(it) }

data class SessionVibe(
    val targetEnergy: Double,
    val maxBonus: Double = SEARCH_VIBE_MAX_BONUS,
)

data class RankContext(
    /** query → (trackId → engagement 0..1, decayed) */
    val engagement: Map<String, Double> = emptyMap(),
    /** artist (lowercased) → affinity 0..N */
    val artistAffinity: Map<String, Double> = emptyMap(),
    /** lowercased muted artist names — demoted hard */
    val mutedArtists: Set<String> = emptySet(),
    val now: Long? = null,
    /** BAR 3.8 — session-vibe alignment (organic rows only, never lyrics) */
    val sessionVibe: SessionVibe? = null,
    /** Injected baked-energy lookup (kept injectable so rank stays pure). */
    val energyOf: ((Candidate) -> Double?)? = null,
)

data class RankedRow(
    val candidate: Candidate,
    val score: Double,
    val artistMatch: Double,
    val queryMatch: Double,
    val reasonCode: SearchReasonCode,
) {
    val track: Track get() = candidate.track
    val id: String get() = candidate.track.id
    val title: String get() = candidate.track.title
    val artist: String get() = candidate.track.artist
    val artistsFull: List<String>? get() = candidate.track.artistsFull
    val pool: String get() = candidate.pool
    val poolRank: Int get() = candidate.poolRank
}

private fun providerRankScore(poolRank: Int): Double =
    maxOf(0.15, 0.91.pow(poolRank))

/**
 * The tokens that must appear in a row's TITLE for it to count as a title
 * match: connector-stripped titleTokens, falling back to tokens.
 */
fun titleQueryTokens(plan: SearchPlan): List<String> {
    val stop = setOf("from", "the", "a", "an")
    val base = if (plan.titleTokens.isNotEmpty()) plan.titleTokens else plan.tokens
    return base.filter { it.length >= 2 && !stop.contains(it) && !TYPE_WORDS.contains(it) }
}

/** SIG M1.3 — original tokens + bounded ortho-variant tokens. */
fun acceptableTitleTokens(plan: SearchPlan): Set<String> {
    val orig = titleQueryTokens(plan)
    val set = LinkedHashSet(orig)
    val origSet = orig.toSet()
    for (v in plan.variants) {
        for (t in normalizeQuery(v).split(Regex("[^a-z0-9\\u0900-\\u097f]+"))) {
            if (t.length >= 2 && !TYPE_WORDS.contains(t) && !origSet.contains(t)) set.add(t)
        }
    }
    return set
}

/** Deterministic variant-aware hit count (one variant answers one miss). */
fun titleHitCount(origTokens: List<String>, acceptable: Set<String>, hay: Set<String>): Int {
    if (origTokens.isEmpty()) return 0
    val extras = acceptable.filter { !origTokens.contains(it) }.toMutableList()
    var hits = 0
    for (t in origTokens) {
        if (hay.contains(t)) {
            hits += 1
            continue
        }
        val vi = extras.indexOfFirst { hay.contains(it) }
        if (vi != -1) {
            extras.removeAt(vi)
            hits += 1
        }
    }
    return hits
}

/**
 * SIG M2.2 — word-boundary artist matching with the prefix-only rule.
 * "atif aslam" matches "Atif Aslam" and "Muhammad Atif Aslam" but NEVER
 * "Atif Aslam BD" (suffix junk).
 */
fun artistContains(creditLower: String, artistLower: String): Boolean {
    val credit = creditLower.split(Regex("[^a-z0-9\\u0900-\\u097f]+")).filter { it.isNotEmpty() }
    val target = artistLower.split(Regex("[^a-z0-9\\u0900-\\u097f]+")).filter { it.isNotEmpty() }
    if (target.isEmpty() || credit.isEmpty()) return false
    if (target.size > credit.size) return false
    outer@ for (i in 0..(credit.size - target.size)) {
        for (j in target.indices) {
            if (credit[i + j] != target[j]) continue@outer
        }
        // match found — everything before is a prefix (fine), everything
        // after must be EMPTY (suffix tokens make it a different credit)
        return i + target.size == credit.size
    }
    return false
}

private fun titleCoverage(plan: SearchPlan, row: Candidate, am: Double): Double {
    if (plan.kind == "entity_artist") return if (am >= 1) 1.0 else 0.0
    val wanted = titleQueryTokens(plan)
    if (wanted.isEmpty()) return 0.0
    val hay = normalizeQuery(row.title)
        .split(Regex("[^a-z0-9\\u0900-\\u097f]+"))
        .filter { it.isNotEmpty() }
        .toSet()
    val hits = titleHitCount(wanted, acceptableTitleTokens(plan), hay)
    return minOf(1.0, hits.toDouble() / wanted.size)
}

private fun artistMatchScore(plan: SearchPlan, row: Candidate): Double {
    if (plan.artistTokens.isEmpty()) return 0.0
    val credits = row.artistsFull?.takeIf { it.isNotEmpty() }
        ?: row.artist.split(Regex(",\\s*"))
    val featured = row.featuredArtists ?: emptyList()
    var score = 0.0
    for (a in plan.artistTokens) {
        val hit = credits.any { artistContains(normalizeQuery(it), a) } ||
            featured.any { artistContains(normalizeQuery(it), a) }
        if (hit) score += 1.0
    }
    return score
}

/** Fraction of the row's TITLE tokens the query actually asked for. */
private fun titlePrecision(plan: SearchPlan, row: Candidate): Double {
    val wanted = acceptableTitleTokens(plan)
    val titleTokens = normalizeQuery(row.title)
        .split(" ")
        .filter { it.length >= 2 }
    if (titleTokens.isEmpty()) return 0.0
    val matched = titleTokens.count { wanted.contains(it) }
    return matched.toDouble() / titleTokens.size
}

private fun personalization(ctx: RankContext, row: Candidate): Double {
    val list = row.artistsFull?.takeIf { it.isNotEmpty() } ?: listOf(row.artist)
    var best = 0.0
    for (a in list) {
        val v = ctx.artistAffinity[a.lowercase(Locale.ROOT)] ?: 0.0
        if (v > best) best = v
    }
    val capped = minOf(best, 2.5) / 2.5
    if (ctx.mutedArtists.isNotEmpty()) {
        for (a in list) {
            if (ctx.mutedArtists.contains(a.lowercase(Locale.ROOT))) return -0.5
        }
    }
    return capped
}

private fun qualityScore(row: Candidate): Double {
    var q = 0.0
    val plays = row.playCount
    if (plays != null && plays > 0) q += minOf(1.0, log10(plays.toDouble()) / 9.0)
    if (row.track.has320 != false && row.track.source == TrackSource.SAAVN) q += 0.15
    if (!row.track.previewOnly) q += 0.15
    return q
}

private fun pickReason(
    plan: SearchPlan,
    v2: Boolean,
    v1: Double,
    pers: Double,
    eng: Double,
    pr: Double,
    am: Double,
    qm: Double,
): SearchReasonCode {
    if (plan.kind == "lyric_fragment" && v2) return SearchReasonCode.LYRIC_MATCH
    if (eng >= 0.5) return SearchReasonCode.YOUR_PAST_CLICK
    if (pers >= 0.4) return SearchReasonCode.YOU_LISTEN
    if (plan.artistTokens.isNotEmpty()) {
        if (am >= 1 && qm >= 0.5) return SearchReasonCode.MATCHES_SEARCH
    } else if (v1 >= 0.5 || pr >= 0.99) {
        return SearchReasonCode.MATCHES_SEARCH
    }
    return SearchReasonCode.PROVIDER_TOP
}

/** Rank the verified set for a plan. Pure + deterministic. */
fun rankRows(
    plan: SearchPlan,
    rows: List<Candidate>,
    ctx: RankContext = RankContext(),
    lyricVerdicts: Map<String, LyricVerdict>? = null,
): List<RankedRow> {
    val scored = rows.map { row ->
        val pr = providerRankScore(row.poolRank)
        val am = artistMatchScore(plan, row)
        val qm = titleCoverage(plan, row, am)
        val pers = personalization(ctx, row)
        val eng = minOf(1.2, ctx.engagement[row.id] ?: 0.0)
        val qual = qualityScore(row)
        val precision = titlePrecision(plan, row)
        val v1 = if (plan.kind == "lyric_fragment") snippetEcho(plan, row) else 0.0
        val v2 = lyricVerdicts?.get(row.id)?.matched == true
        val lyricBonus = if (plan.kind == "lyric_fragment") {
            (if (v2) 2.0 else 0.0) + v1 * 1.0
        } else {
            0.0
        }
        // BAR 3.8 — session-vibe alignment bonus (organic rows only):
        // explicit-intent rows (artist named) qualify only when they ALSO
        // match the title; lyric mode is untouched.
        var vibeBonus = 0.0
        val vibe = ctx.sessionVibe
        val energyOf = ctx.energyOf
        if (vibe != null && plan.kind != "lyric_fragment" && energyOf != null) {
            val organic = plan.artistTokens.isEmpty() || (am >= 1 && qm >= 0.5)
            if (organic) {
                val e = energyOf(row)
                if (e != null) {
                    val alignment = 1.0 - abs(e - vibe.targetEnergy)
                    if (alignment > 0.0) vibeBonus = vibe.maxBonus * alignment
                }
            }
        }
        val score = 3.0 * pr +
            2.5 * qm * (0.55 + 0.45 * precision) +
            2.0 * am +
            1.0 * pers +
            1.2 * eng +
            0.5 * qual +
            lyricBonus +
            vibeBonus
        RankedRow(
            candidate = row,
            score = score,
            artistMatch = am,
            queryMatch = qm,
            reasonCode = pickReason(plan, v2, v1, pers, eng, pr, am, qm),
        )
    }.toMutableList()

    // DISAMBIGUATION OVERRIDE v2 (SIG M2.3): promotion requires BOTH axes —
    // artistMatch ≥ 1 AND title coverage ≥ 0.5.
    if (plan.artistTokens.isNotEmpty()) {
        val full = scored.filter { it.artistMatch >= 1 && it.queryMatch >= 0.5 }
        val cap = full.minOfOrNull { it.score } ?: Double.POSITIVE_INFINITY
        val titleOnlyCap = scored.filter { it.queryMatch >= 0.5 }
            .minOfOrNull { it.score } ?: Double.POSITIVE_INFINITY
        if (cap.isFinite()) {
            for (i in scored.indices) {
                val r = scored[i]
                if (r.artistMatch == 0.0 && r.score >= cap) {
                    scored[i] = r.copy(score = cap - 0.001)
                }
            }
        }
        if (titleOnlyCap.isFinite()) {
            for (i in scored.indices) {
                val r = scored[i]
                if (r.artistMatch >= 1 && r.queryMatch < 0.5 && r.score >= titleOnlyCap) {
                    scored[i] = r.copy(score = titleOnlyCap - 0.001)
                }
            }
        }
    }

    // RESCUE PROMOTION: rescued row that genuinely matches the title +0.75.
    for (i in scored.indices) {
        val r = scored[i]
        if (r.track.rescued && r.queryMatch >= 0.5) {
            scored[i] = r.copy(score = r.score + 0.75)
        }
    }

    // deterministic order: score desc, then trackId asc
    scored.sortWith(
        compareByDescending<RankedRow> { it.score }.thenBy { it.id },
    )
    return scored
}

/** Attach the closed-set reason line text to the track for display. */
fun withReasonLines(rows: List<RankedRow>): List<Track> =
    rows.map { r ->
        r.track.copy(
            reason = REASON_LINES[r.reasonCode],
            reasonCode = r.reasonCode.wire,
        )
    }
