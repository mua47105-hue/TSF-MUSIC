package com.tsf.music.core.search

import kotlinx.coroutines.CancellationException

import com.tsf.music.core.model.RescueRung
import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import com.tsf.music.core.model.YtKind
import com.tsf.music.core.network.AbortSignal
import com.tsf.music.core.network.NetworkRuntime
import com.tsf.music.core.network.ResolveOutcome
import com.tsf.music.core.network.getAlbumTracks
import com.tsf.music.core.network.searchAlbumResults
import com.tsf.music.core.network.searchItunes
import com.tsf.music.core.network.searchSaavn
import com.tsf.music.core.network.ytAvailable
import com.tsf.music.core.network.ytResolveStream
import com.tsf.music.core.network.ytSearchMusic

/**
 * SEARCH V2 · SIG RESCUE (SEARCH-INTENT-RESCUE-PLAN §3.5, M3/M4).
 *
 * Exact Kotlin port of `src/search/rescue.ts` (invariants B19–B21).
 * Rungs: youtube → itunes → variant → album; first verified hit wins.
 */

/** AUTHORITY FLOOR — canonical-release popularity bar (src/search/rescue.ts). */
const val AUTHORITY_FLOOR: Long = 250_000L

/**
 * TITLE-ONLY AUTHORITY GAP: ≥1 title-matching row and every one of the
 * first 6 sits below the authority floor.
 */
fun titleAuthorityMissing(rows: List<RankedRow>): Boolean {
    val matching = rows.filter { it.queryMatch >= 0.5 }
    if (matching.isEmpty()) return false
    return matching.take(6).all { (it.track.playCount ?: 0L) < AUTHORITY_FLOOR }
}

/**
 * Does THIS row carry enough weight to be the rescue answer?
 * Artist plans: true. iTunes: exempt. YouTube: unknown playCount allowed,
 * known-small rejected. JioSaavn routes need the floor.
 */
internal fun rescueRowAuthoritative(plan: SearchPlan, t: Track): Boolean {
    if (plan.artistTokens.isNotEmpty()) return true
    if (t.source == TrackSource.ITUNES) return true
    if (t.source == TrackSource.YOUTUBE) {
        val pc = t.playCount
        return pc == null || pc >= AUTHORITY_FLOOR
    }
    return (t.playCount ?: 0L) >= AUTHORITY_FLOOR
}

data class RescueDeps(
    val disabled: (() -> Boolean)? = null,
    val signal: AbortSignal? = null,
    /** deadline for the WHOLE ladder (ms epoch) — rungs check before firing */
    val deadline: Long? = null,
)

data class RescueOutcome(
    val tracks: List<Track>,
    val rung: RescueRung? = null,
    val attempted: List<RescueRung> = emptyList(),
)

/** SIG M3 — is the specific intent still unmet after the first rank? */
fun sigUnmet(plan: SearchPlan, rows: List<RankedRow>): Boolean {
    if (plan.kind != "artist_title" || plan.artistTokens.isEmpty()) return false
    if (rows.isEmpty()) return true
    return rows.none { it.artistMatch >= 1 && it.queryMatch >= 0.5 }
}

/**
 * Dual-axis verification for rescue rows. Title side is ortho-aware.
 */
fun verifyRescueRow(plan: SearchPlan, track: Track): Boolean {
    val orig = titleQueryTokens(plan)
    val hay = normalizeQuery(track.title)
        .split(Regex("[^a-z0-9\\u0900-\\u097f]+"))
        .filter { it.isNotEmpty() }
        .toSet()
    if (plan.artistTokens.isEmpty()) {
        if (orig.isEmpty()) return true
        val hits = titleHitCount(orig, acceptableTitleTokens(plan), hay)
        return hits.toDouble() / orig.size >= 0.5
    }
    val hits = titleHitCount(orig, acceptableTitleTokens(plan), hay)
    val titleOk = orig.isNotEmpty() && hits.toDouble() / orig.size >= 0.5
    val credits = track.artistsFull?.takeIf { it.isNotEmpty() }
        ?: track.artist.split(Regex(",\\s*"))
    val artistOk = plan.artistTokens.any { a ->
        credits.any { c -> artistContains(normalizeQuery(c), a) }
    }
    return titleOk && artistOk
}

private fun within(deadline: Long?): Boolean =
    deadline == null || NetworkRuntime.nowMs() < deadline

private fun mark(track: Track, rung: RescueRung): Track =
    track.copy(rescued = true, rescueRung = rung)

internal val RUNG_PICK_DEMOTIONS =
    Regex(
        "\\b(slowed|reverb|lofi|lo-fi|remix|nightcore|8d|bass ?boosted|sped ?up|unplugged|cover|karaoke|instrumental|tribute|reaction|lofi mix)\\b",
        RegexOption.IGNORE_CASE,
    )

/**
 * Deterministic best-first order for candidate rescue rows:
 *  1. non-demoted titles before edit-class junk
 *  2. song-kind before video-kind
 *  3. popularity desc (stable for metric-less rows)
 */
internal fun bestFirst(rows: List<Track>): List<Track> =
    rows.sortedWith(
        compareBy<Track> { if (RUNG_PICK_DEMOTIONS.containsMatchIn(it.title)) 1 else 0 }
            .thenBy { if (it.ytKind == YtKind.VIDEO) 1 else 0 }
            .thenByDescending { it.playCount ?: 0L },
    )

private fun youtubeIdOf(t: Track): String =
    t.youtubeId ?: if (t.id.startsWith("yt-")) t.id.removePrefix("yt-") else t.id

/** R0 — YouTube full-length: search → verify → resolve stream. */
private suspend fun rungYoutube(plan: SearchPlan, deps: RescueDeps): List<Track> {
    if (!ytAvailable() || !within(deps.deadline)) return emptyList()
    val q = "${plan.titleTokens.joinToString(" ")} ${plan.artistTokens.joinToString(" ")}".trim()
    if (q.isEmpty()) return emptyList()
    val res = try {
        ytSearchMusic(q, 10, deps.signal)
    } catch (t: Throwable) {
        if (t is CancellationException) throw t
        NetworkRuntime.bestEffortFailure("search.rescue.youtubeSearch", t)
        return emptyList()
    }
    val verified = bestFirst(
        res.tracks.filter { verifyRescueRow(plan, it) && rescueRowAuthoritative(plan, it) },
    )
    if (verified.isEmpty()) return emptyList()
    // P1-2: systemic verdict (bot-walled / kill-switched) is remembered.
    var systemic = false
    for (t in verified.take(3)) {
        val out = try {
            ytResolveStream(youtubeIdOf(t), deps.signal)
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            NetworkRuntime.bestEffortFailure("search.rescue.youtubeResolve", e)
            ResolveOutcome(false, reason = "network")
        }
        val audioUrl = out.audio?.url
        if (out.ok && !audioUrl.isNullOrEmpty()) {
            return listOf(mark(t.copy(streamUrl = audioUrl), RescueRung.YOUTUBE))
        }
        if (out.reason == "bot-walled" || out.reason == "disabled") systemic = true
    }
    // TITLE-ONLY FALLBACK — only when not systemic.
    if (plan.artistTokens.isEmpty() && !systemic) {
        return listOf(mark(verified[0], RescueRung.YOUTUBE))
    }
    return emptyList()
}

/** R1 — iTunes preview: search → verify. */
private suspend fun rungItunes(plan: SearchPlan, deps: RescueDeps): List<Track> {
    if (!within(deps.deadline)) return emptyList()
    val q = "${plan.titleTokens.joinToString(" ")} ${plan.artistTokens.joinToString(" ")}".trim()
    if (q.isEmpty()) return emptyList()
    val rows = try {
        searchItunes(q, 10, deps.signal)
    } catch (t: Throwable) {
        if (t is CancellationException) throw t
        NetworkRuntime.bestEffortFailure("search.rescue.itunes", t)
        return emptyList()
    }
    return rows.filter { verifyRescueRow(plan, it) }.map { mark(it, RescueRung.ITUNES) }
}

/** R3 — variant spellings against JioSaavn. */
private suspend fun rungVariant(plan: SearchPlan, deps: RescueDeps): List<Track> {
    if (!within(deps.deadline)) return emptyList()
    for (v in plan.variants.take(2)) {
        val q = if (plan.artistTokens.isNotEmpty()) {
            "$v ${plan.artistTokens.joinToString(" ")}"
        } else {
            v
        }
        val rows = try {
            searchSaavn(q, 15, deps.signal)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            NetworkRuntime.bestEffortFailure("search.rescue.variant", t)
            emptyList()
        }
        val verified = rows.filter {
            verifyRescueRow(plan, it) && rescueRowAuthoritative(plan, it)
        }
        if (verified.isNotEmpty()) return verified.map { mark(it, RescueRung.VARIANT) }
    }
    return emptyList()
}

/** R2 — album route (full length). */
private suspend fun rungAlbum(plan: SearchPlan, deps: RescueDeps): List<Track> {
    if (!within(deps.deadline)) return emptyList()
    val q = if (plan.artistTokens.isNotEmpty()) {
        plan.artistTokens.joinToString(" ")
    } else {
        plan.titleTokens.joinToString(" ")
    }
    val albums = try {
        searchAlbumResults(q, 3, deps.signal)
    } catch (t: Throwable) {
        if (t is CancellationException) throw t
        NetworkRuntime.bestEffortFailure("search.rescue.albumSearch", t)
        emptyList()
    }
    for (alb in albums.take(3)) {
        if (!within(deps.deadline)) break
        val tracks = try {
            getAlbumTracks(alb.id)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            NetworkRuntime.bestEffortFailure("search.rescue.albumTracks", t)
            emptyList()
        }
        val verified = tracks.filter {
            verifyRescueRow(plan, it) && rescueRowAuthoritative(plan, it)
        }
        if (verified.isNotEmpty()) return verified.map { mark(it, RescueRung.ALBUM) }
    }
    return emptyList()
}

private val RUNGS: List<Pair<RescueRung, suspend (SearchPlan, RescueDeps) -> List<Track>>> = listOf(
    RescueRung.YOUTUBE to ::rungYoutube,
    RescueRung.ITUNES to ::rungItunes,
    RescueRung.VARIANT to ::rungVariant,
    RescueRung.ALBUM to ::rungAlbum,
)

/**
 * Run the ladder. First rung producing ≥1 verified row wins. Never
 * throws; never runs past `deadline` (default: 3 s from call).
 */
suspend fun runRescueLadder(
    plan: SearchPlan,
    deps: RescueDeps = RescueDeps(),
): RescueOutcome {
    val deadline = deps.deadline ?: (NetworkRuntime.nowMs() + 3000)
    val attempted = ArrayList<RescueRung>()
    for ((rung, fire) in RUNGS) {
        if (deps.signal?.aborted == true || !within(deadline)) break
        attempted.add(rung)
        try {
            val tracks = fire(plan, deps.copy(deadline = deadline))
            if (tracks.isNotEmpty()) {
                return RescueOutcome(tracks = tracks, rung = rung, attempted = attempted)
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            // rung failure = no row; report it and keep climbing
            NetworkRuntime.bestEffortFailure("search.rescue.rung.${rung.wire}", t)
        }
    }
    return RescueOutcome(tracks = emptyList(), rung = null, attempted = attempted)
}
