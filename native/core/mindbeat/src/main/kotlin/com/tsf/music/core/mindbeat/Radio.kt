package com.tsf.music.core.mindbeat

import kotlinx.coroutines.CancellationException

import com.tsf.music.core.model.ReasonCode
import com.tsf.music.core.model.SourceSurface
import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import com.tsf.music.core.model.SafetyFilter
import kotlin.math.abs

/**
 * Autoplay Radio v2 (§9.2) — multi-seed, drift-controlled, dedup-aware.
 * Ported verbatim from `src/ai/surfaces/radio.ts`, plus the v2.1 legacy
 * single-artist fallback (`src/ai/engine.ts` getRadio) used by the
 * intelligence-off/empty-yield ladder.
 */

data class StationEndedPayload(
    val tracksServed: Int,
    val avgListenRatio: Double,
)

private val BRACKETED_SEGMENT = Regex("""[(\[].*?[)\]]""")
private val WHITESPACE_SPLIT = Regex("""\s+""")

suspend fun buildRadioV2(
    ctx: SurfaceCtx,
    seed: Track,
    count: Int = 12,
    disabled: Boolean = false,
): List<Track> {
    if (disabled) return emptyList()
    val api = ctx.api
    val profile = ctx.profile
    val session = ctx.session
    val now = ctx.now
    val dayKind = dayKindOf(now)
    val block = blockOf(now, dayKind, profile.boundaries.toBoundaryOffsets())

    // ── Candidate pools (always ≥3× the requested size, §8.2) ─────────
    val pools = mutableListOf<Candidate>()

    // 1. Seed artist (affinity pool).
    pools.addAll(artistCandidates(api, seed.artist, CandidatePool.AFFINITY, 14))

    // 2. Session window artists (session-true neighborhood).
    val sessionArtists = session.sessionArtists.entries
        .sortedByDescending { it.value }
        .take(3)
        .map { it.key }
    for (a in sessionArtists) {
        if (a.lowercase() == seed.artist.lowercase()) continue
        pools.addAll(artistCandidates(api, a, CandidatePool.NEIGHBORHOOD, 8))
    }

    // 3. Daypart cell artists (time-true).
    val cell = profile.daypart["${block.wire}|${dayKind.wire}"]
    if (cell != null) {
        val cellArtists = cell.artistWeights.entries
            .sortedByDescending { it.value }
            .take(2)
            .map { it.key }
        for (a in cellArtists) {
            pools.addAll(artistCandidates(api, a, CandidatePool.DAYPART, 8))
        }
    }

    // 4. Discovery: title-word search (v1's trick, kept as a drift source).
    val titleWords = seed.title
        .replace(BRACKETED_SEGMENT, "")
        .split(WHITESPACE_SPLIT)
        .filter { it.length > 3 }
        .take(2)
    if (titleWords.isNotEmpty()) {
        pools.addAll(
            searchCandidates(api, titleWords.joinToString(" "), CandidatePool.DISCOVERY, 10),
        )
    }

    // Map candidates back to their Track objects.
    val trackById = LinkedHashMap<String, Track>()
    api.artistTracks(seed.artist, 14).forEach { trackById[it.id] = it }
    for (a in sessionArtists) api.artistTracks(a, 8).forEach { trackById[it.id] = it }
    if (titleWords.isNotEmpty()) {
        api.search(titleWords.joinToString(" "), 10).forEach { trackById[it.id] = it }
    }

    // ── Dedup memory: 7-day hard blocklist (§7.1 dedupSet + listens) ──
    val serveRecency = buildServeRecency(ctx.listens)
    val exclude = mutableSetOf(seed.id)
    val ttlMs = Cadence.RADIO_DEDUP_TTL_DAYS * 86_400_000L
    for ((id, ts) in session.dedupSet) {
        if (now - ts < ttlMs) exclude.add(id)
    }
    for ((id, ts) in serveRecency) {
        if (now - ts < ttlMs) exclude.add(id)
    }

    // ── Decide ────────────────────────────────────────────────────────
    val ranked = decide(
        pools,
        DecisionContext(
            surface = SourceSurface.RADIO,
            block = block,
            dayKind = dayKind,
            seedTrackIds = listOf(seed.id),
            seedArtists = listOf(seed.artist) + sessionArtists,
            requested = count,
        ),
        EngineDeps(profile = profile, session = session, now = now, banditArms = ctx.banditArms),
        DecideOptions(excludeTrackIds = exclude, serveRecency = serveRecency),
    )

    // ── Drift: every 5th slot swaps toward an adjacent mood cell ─────
    val picks = mutableListOf<Track>()
    for (i in ranked.indices) {
        val c = ranked[i]
        val track = trackById[c.trackId] ?: continue
        var code = c.reasonCode
        if ((i + 1) % Cadence.RADIO_DRIFT_EVERY == 0 && i > 0) {
            // Drift slot: prefer the adjacent-mood candidate further down.
            val alt = ranked.withIndex().firstOrNull { (j, x) ->
                j > i &&
                    abs(x.features.energy - c.features.energy) >= 0.2 &&
                    trackById.containsKey(x.trackId) &&
                    picks.none { p -> p.id == x.trackId }
            }
            if (alt != null) {
                val altTrack = trackById.getValue(alt.value.trackId)
                picks.add(withRadioReason(altTrack, ReasonCode.FITS_BLOCK, alt.value.explorationSlot))
                ctx.onExposure?.invoke(
                    alt.value.trackId,
                    SourceSurface.RADIO,
                    i + 1,
                    alt.value.explorationSlot,
                )
                continue
            }
            code = ReasonCode.FITS_BLOCK
        }
        picks.add(withRadioReason(track, code, c.explorationSlot))
        ctx.onExposure?.invoke(c.trackId, SourceSurface.RADIO, i + 1, c.explorationSlot)
    }

    return picks.take(count)
}

private fun withRadioReason(track: Track, code: ReasonCode?, exploration: Boolean): Track {
    val safeCode = code ?: ReasonCode.FRESH_FIND
    return track.copy(
        isRecommended = true,
        reason = reasonLine(safeCode, track.artist.split(" feat")[0]),
        reasonCode = safeCode.wire,
        exploration = exploration,
    )
}

/** STATION_ENDED bookkeeping for the service (§5.1). */
fun stationEndedPayload(tracksServed: Int, avgListenRatio: Double): StationEndedPayload =
    StationEndedPayload(
        tracksServed = tracksServed,
        avgListenRatio = Math.round(avgListenRatio * 100.0) / 100.0,
    )

/**
 * v2.1 fallback ladder (`src/ai/engine.ts` getRadio): single-artist pool
 * with a title-word top-up, seed-excluded, clean, non-preview Saavn rows.
 * Never emptier than v2.1 when the intelligence layer is disabled/cold.
 */
suspend fun legacyRadio(
    api: CatalogApi,
    seed: Track,
    count: Int = 12,
): List<Track> {
    val pools = mutableListOf<List<Track>>()
    runCatchingCancellable { api.artistTracks(seed.artist, 12) }.getOrNull()?.let { pools.add(it) }
    val titleWords = seed.title
        .replace(BRACKETED_SEGMENT, "")
        .split(WHITESPACE_SPLIT)
        .filter { it.length > 3 }
        .take(3)
    if (titleWords.size >= 2 || pools.getOrNull(0)?.isEmpty() == true || pools.isEmpty()) {
        runCatchingCancellable {
            api.search(titleWords.joinToString(" ").ifEmpty { seed.title }, 12)
        }.getOrNull()?.let { pools.add(it) }
    }
    val seen = HashSet<String>()
    val merged = pools.flatten().filter { seen.add(it.id) }
        .filter { it.id != seed.id && it.source == TrackSource.SAAVN }
        .filter { !it.previewOnly }
    return SafetyFilter.filterClean(merged).take(count)
}
