package com.tsf.music.core.mindbeat

import kotlinx.coroutines.CancellationException

import com.tsf.music.core.model.ReasonCode
import com.tsf.music.core.model.SourceSurface
import com.tsf.music.core.model.Track

/**
 * On the Rise (§9.6) — the discovery flagship.
 * Ported verbatim from `src/ai/surfaces/ontherise.ts`.
 */

data class RisePick(
    val track: Track,
    val viaArtist: String,
) {
    val id: String get() = track.id
    val title: String get() = track.title
    val artist: String get() = track.artist
    val reason: String? get() = track.reason
    val reasonCode: String? get() = track.reasonCode
    val exploration: Boolean get() = track.exploration
    val isRecommended: Boolean get() = track.isRecommended
}

data class OnTheRiseCard(
    val id: String,
    val title: String,
    val subtitle: String,
    val tracks: List<RisePick>,
)

suspend fun buildOnTheRise(
    ctx: SurfaceCtx,
    count: Int = 25,
    disabled: Boolean = false,
): OnTheRiseCard? {
    if (disabled) return null
    val api = ctx.api
    val profile = ctx.profile
    val session = ctx.session
    val now = ctx.now
    val serveRecency = buildServeRecency(ctx.listens)

    // Seed-of-seed: strongest co-play neighbors of the user's top artists.
    val topArtists = profile.artists.entries
        .sortedByDescending { it.value.w }
        .take(4)
        .map { it.key }
    if (topArtists.isEmpty()) return null

    val secondRing = mutableListOf<Pair<String, String>>() // via to artist
    for (a in topArtists) {
        val neighbors = profile.coplayArtists[a]?.entries
            ?.sortedByDescending { it.value }
            ?.take(3)
            ?: emptyList()
        for ((n, w) in neighbors) {
            if (w > 0.02 && !topArtists.contains(n)) secondRing.add(a to n)
        }
    }
    if (secondRing.isEmpty()) return null

    val pools = mutableListOf<Candidate>()
    val trackById = LinkedHashMap<String, Track>()
    for ((_, artist) in secondRing.take(6)) {
        val tracks = api.artistTracks(artist, 8)
        for (t in tracks) {
            if (serveRecency.containsKey(t.id)) continue // only never-recently-played
            trackById[t.id] = t
            pools.add(surfaceCandidate(t, CandidatePool.DISCOVERY))
        }
    }
    if (pools.size < 5) return null

    val viaById = LinkedHashMap<String, String>()
    for ((via, artist) in secondRing) viaById[artist] = via

    val dayKind = dayKindOf(now)
    val ranked = decide(
        pools,
        DecisionContext(
            surface = SourceSurface.ON_THE_RISE,
            block = blockOf(now, dayKind, profile.boundaries.toBoundaryOffsets()),
            dayKind = dayKind,
            seedTrackIds = emptyList(),
            seedArtists = topArtists,
            requested = count,
        ),
        EngineDeps(profile = profile, session = session, now = now, banditArms = ctx.banditArms),
        DecideOptions(serveRecency = serveRecency, forceExploration = true),
    )

    val picks = mutableListOf<RisePick>()
    for (c in ranked) {
        val track = trackById[c.trackId] ?: continue
        val via = viaArtistOf(c.artist, viaById)
        val enriched = track.copy(
            reason = reasonLine(ReasonCode.NEIGHBOR, via),
            reasonCode = ReasonCode.NEIGHBOR.wire,
            exploration = true,
        )
        picks.add(RisePick(enriched, via))
        ctx.onExposure?.invoke(c.trackId, SourceSurface.ON_THE_RISE, picks.size, true)
    }
    if (picks.size < 5) return null

    val week = Math.floorDiv(now, 7 * 86_400_000L)
    return OnTheRiseCard(
        id = "on-the-rise-$week",
        title = "On the Rise",
        subtitle = "New finds from around ${surfaceTitleCase(topArtists[0])} · fresh every week",
        tracks = picks.take(count),
    )
}

private fun viaArtistOf(artist: String, viaById: Map<String, String>): String =
    surfaceTitleCase(viaById[artist.lowercase()] ?: artist)

/** Seven-day-cached card mirroring `Mindbeat.onTheRise` (§9.6). */
class OnTheRiseCache(
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    data class Entry(val at: Long, val card: OnTheRiseCard?)

    private var entry: Entry? = null

    fun peek(): Entry? = entry

    fun clear() {
        entry = null
    }

    suspend fun getOrBuild(
        force: Boolean = false,
        build: suspend () -> OnTheRiseCard?,
    ): OnTheRiseCard? {
        val now = clock()
        val cached = entry
        if (!force && cached != null && now - cached.at < 7 * 86_400_000L) return cached.card
        return try {
            val card = build()
            entry = Entry(now, card)
            card
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            entry?.card
        }
    }
}
