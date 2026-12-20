package com.tsf.music.core.mindbeat

import com.tsf.music.core.model.ReasonCode
import com.tsf.music.core.model.SourceSurface
import com.tsf.music.core.model.Track
import kotlin.math.abs

/**
 * Smart Shuffle v2 (§9.1) — vibe-lock + queue healing, ported verbatim
 * from `src/ai/surfaces/shuffle.ts`.
 *
 *   • per-slot Decision Engine calls with session context
 *   • vibe-lock: rec energy sits within ±(ENERGY_TOLERANCE + 0.05) of the
 *     CURRENT session energy (not the playlist's average)
 *   • queue healing: a skipped rec re-seeds away from its artist
 *   • hygiene: never played <24h, never a queue id, 7-day dedup
 *   • 2-strike retreat: tolerance × 0.5, injection cadence ÷ 2 floor 1
 */

data class ShufflePlan(
    /** How many recs to inject for this queue length (1:3 over >15 tracks). */
    val recCount: Int,
    /** Insert positions (indices in the upcoming window). */
    val insertEvery: Int,
)

data class ShuffleOptions(
    val healFrom: Track? = null,
    val retreat: Boolean = false,
)

fun planFor(queueLength: Int): ShufflePlan {
    if (queueLength < Cadence.SMART_SHUFFLE_MIN_TRACKS) {
        return ShufflePlan(
            recCount = maxOf(1, queueLength / 4),
            insertEvery = 4,
        )
    }
    return ShufflePlan(
        recCount = maxOf(2, queueLength / Cadence.SMART_SHUFFLE_RATIO),
        insertEvery = Cadence.SMART_SHUFFLE_RATIO,
    )
}

/**
 * Build the next batch of Smart Shuffle recommendations for the upcoming
 * window. [ShuffleOptions.healFrom] triggers queue healing: picks move
 * away from the skipped rec's artist immediately.
 */
suspend fun buildShuffleRecs(
    ctx: SurfaceCtx,
    upcoming: List<Track>,
    opts: ShuffleOptions = ShuffleOptions(),
    disabled: Boolean = false,
): List<Track> {
    if (disabled) return emptyList()
    val api = ctx.api
    val profile = ctx.profile
    val session = ctx.session
    val now = ctx.now
    val plan = planFor(upcoming.size)

    // V5.3.0 BAR 2 — the 2-strike retreat: while armed the vibe lock
    // tightens (tolerance × factor) and the injection cadence HALVES.
    val retreating = opts.retreat
    val tolerance = ENERGY_TOLERANCE + 0.05
    val tightTolerance = tolerance * ShuffleRetreat.TOLERANCE_FACTOR
    val recCount = if (retreating) {
        maxOf(1, plan.recCount / ShuffleRetreat.CADENCE_DIVISOR)
    } else {
        plan.recCount
    }
    val dayKind = dayKindOf(now)
    val block = blockOf(now, dayKind, profile.boundaries.toBoundaryOffsets())

    // Seeds: the user's own upcoming tracks (not other recs).
    val seedTracks = upcoming.filter { !it.isRecommended }.take(10)
    val seedArtists = seedTracks.map { it.artist }.distinct().take(4)

    // Pools: seed artists + top profile artists + daypart cell.
    val pools = mutableListOf<Candidate>()
    for (a in seedArtists) {
        pools.addAll(artistCandidates(api, a, CandidatePool.AFFINITY, 10))
    }
    val topArtists = profile.artists.entries
        .sortedByDescending { it.value.w }
        .take(3)
        .map { it.key }
        .filter { a -> seedArtists.none { s -> s.lowercase() == a } }
    for (a in topArtists) {
        pools.addAll(artistCandidates(api, a, CandidatePool.AFFINITY, 8))
    }
    val cell = profile.daypart["${block.wire}|${dayKind.wire}"]
    if (cell != null) {
        val cellArtists = cell.artistWeights.entries
            .sortedByDescending { it.value }
            .take(2)
            .map { it.key }
        for (a in cellArtists) {
            pools.addAll(artistCandidates(api, a, CandidatePool.DAYPART, 6))
        }
    }
    if (pools.isEmpty()) {
        pools.addAll(
            searchCandidates(api, seedArtists.firstOrNull() ?: "top hits", CandidatePool.DISCOVERY, 12),
        )
    }

    val trackById = LinkedHashMap<String, Track>()
    val seenArtists = (seedArtists + topArtists).distinct()
    for (a in seenArtists) {
        api.artistTracks(a, 12).forEach { trackById[it.id] = it }
    }
    if (trackById.isEmpty()) {
        api.search("top hits", 12).forEach { trackById[it.id] = it }
    }

    // Hygiene: exclude the queue itself + 24h plays + 7d dedup + healed artist.
    val exclude = upcoming.map { it.id }.toMutableSet()
    val serveRecency = buildServeRecency(ctx.listens)
    for ((id, ts) in serveRecency) {
        if (now - ts < 86_400_000L) exclude.add(id) // never a track played <24h
    }
    if (opts.healFrom != null) {
        // Queue healing: the skipped rec's artist is blocked for this batch.
        val healed = opts.healFrom.artist.lowercase()
        for ((id, t) in trackById) {
            if (t.artist.lowercase() == healed) exclude.add(id)
        }
    }

    val ranked = decide(
        pools,
        DecisionContext(
            surface = SourceSurface.SMART_SHUFFLE,
            block = block,
            dayKind = dayKind,
            seedTrackIds = seedTracks.take(3).map { it.id },
            seedArtists = seedArtists,
            requested = recCount + 2,
        ),
        EngineDeps(profile = profile, session = session, now = now, banditArms = ctx.banditArms),
        DecideOptions(excludeTrackIds = exclude, serveRecency = serveRecency),
    )

    // Vibe-lock: in FLOW/PEAK rec energy sits within ±allowedDelta of the
    // current session energy (× toleranceFactor while retreating).
    val sEnergy = sessionEnergyOf(session)
    val vibeLocked = session.vibe == VibeState.FLOW || session.vibe == VibeState.PEAK
    val allowedDelta = if (retreating) tightTolerance else tolerance
    val picks = mutableListOf<Track>()
    for (c in ranked) {
        if (vibeLocked && abs(c.features.energy - sEnergy) > allowedDelta) continue
        val track = trackById[c.trackId] ?: continue
        picks.add(
            track.copy(
                isRecommended = true,
                reason = reasonLine(c.reasonCode, track.artist.split(" feat")[0]),
                reasonCode = c.reasonCode.wire,
                exploration = c.explorationSlot,
            ),
        )
        ctx.onExposure?.invoke(c.trackId, SourceSurface.SMART_SHUFFLE, picks.size, c.explorationSlot)
        if (picks.size >= recCount) break
    }
    return picks
}
