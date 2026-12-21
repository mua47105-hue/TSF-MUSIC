package com.tsf.music.core.mindbeat

import kotlinx.coroutines.CancellationException

import com.tsf.music.core.model.SourceSurface
import com.tsf.music.core.model.Track
import kotlin.math.ceil

/**
 * Daily Mixes v2 (§9.5) — two-axis + same-day drift.
 * Ported verbatim from `src/ai/surfaces/mixes.ts`.
 */

data class MixAxis(
    val cluster: String,
    val clusterArtists: List<String>,
    val mood: String,
    val moodEnergy: Double,
    val moodValence: Double,
)

data class DailyMixV2(
    val id: String,
    val title: String,
    val subtitle: String,
    val artwork: String,
    val tracks: List<Track>,
    val clusterLabel: String,
    val moodLabel: String,
)

/** Cluster crosses available for this profile (§6.5 → mixes). */
fun mixAxes(profile: TasteProfile): List<MixAxis> {
    val out = mutableListOf<MixAxis>()
    val clusters = profile.clusters.artistClusters.take(4)
    val moods = profile.clusters.moodCells.take(4)
    for (c in clusters) {
        val mood = moods.firstOrNull() ?: break
        val clusterArtists = c.artistIds.take(6)
        out.add(
            MixAxis(
                cluster = c.label,
                clusterArtists = clusterArtists,
                mood = mood.label,
                moodEnergy = mood.energyCenter,
                moodValence = mood.valenceCenter,
            ),
        )
        val alt = if (moods.size > 1) moods[c.artistIds.size % moods.size] else null
        if (alt != null && alt.id != mood.id) {
            out.add(
                MixAxis(
                    cluster = c.label,
                    clusterArtists = clusterArtists,
                    mood = alt.label,
                    moodEnergy = alt.energyCenter,
                    moodValence = alt.valenceCenter,
                ),
            )
        }
    }
    return out.take(Cadence.MIXES_MAX)
}

/**
 * Inline surface candidate shape (the surface files build candidates without
 * a genre field, matching `src/ai/surfaces/{mixes,daylist,ontherise,weekly}.ts`).
 */
internal fun surfaceCandidate(track: Track, pool: CandidatePool): Candidate = Candidate(
    trackId = track.id,
    artist = track.artist,
    artistId = track.artistId,
    language = track.language,
    features = estimateFeatures(artist = track.artist, title = track.title, album = track.album),
    pool = pool,
)

suspend fun buildDailyMixesV2(
    ctx: SurfaceCtx,
    yesterdayIds: Set<String>,
    disabled: Boolean = false,
): List<DailyMixV2> {
    if (disabled) return emptyList()
    val api = ctx.api
    val profile = ctx.profile
    val session = ctx.session
    val now = ctx.now
    val axes = mixAxes(profile)
    if (axes.isEmpty()) return emptyList()

    val serveRecency = buildServeRecency(ctx.listens)
    val dayKind = dayKindOf(now)
    val block = blockOf(now, dayKind, profile.boundaries.toBoundaryOffsets())
    val mixes = mutableListOf<DailyMixV2>()

    for (axis in axes) {
        val trackById = LinkedHashMap<String, Track>()

        // Core pool: the cluster's artists (60%).
        val coreCandidates = mutableListOf<Candidate>()
        for (a in axis.clusterArtists.take(4)) {
            val tracks = api.artistTracks(a, 8)
            tracks.forEach { trackById[it.id] = it }
            coreCandidates.addAll(tracks.map { surfaceCandidate(it, CandidatePool.AFFINITY) })
        }

        // Bridge pool: co-play artist neighbors (25%).
        val bridgeCandidates = mutableListOf<Candidate>()
        val neighborArtists = mutableListOf<String>()
        for (a in axis.clusterArtists.take(3)) {
            val neighbors = profile.coplayArtists[a]?.entries
                ?.sortedByDescending { it.value }
                ?.take(2)
                ?: emptyList()
            for ((n, _) in neighbors) {
                if (!neighborArtists.contains(n)) neighborArtists.add(n)
            }
        }
        for (a in neighborArtists.take(3)) {
            val tracks = api.artistTracks(a, 6)
            tracks.forEach { trackById[it.id] = it }
            bridgeCandidates.addAll(tracks.map { surfaceCandidate(it, CandidatePool.NEIGHBORHOOD) })
        }

        // Fresh pool: never-heard exploratory search (15%).
        val freshCandidates = mutableListOf<Candidate>()
        val leadArtist = axis.clusterArtists.firstOrNull()
        if (!leadArtist.isNullOrEmpty()) {
            val tracks = runCatchingCancellable { api.search("$leadArtist songs", 10) }.getOrNull()
            if (tracks != null) {
                tracks.forEach { trackById[it.id] = it }
                val unheard = tracks.filter { !serveRecency.containsKey(it.id) }
                freshCandidates.addAll(unheard.map { surfaceCandidate(it, CandidatePool.DISCOVERY) })
            }
        }

        val all = coreCandidates + bridgeCandidates + freshCandidates
        if (all.size < 6) continue

        val ranked = decide(
            all,
            DecisionContext(
                surface = SourceSurface.DAILY_MIX,
                block = block,
                dayKind = dayKind,
                seedTrackIds = emptyList(),
                seedArtists = axis.clusterArtists.take(3),
                requested = 12,
            ),
            EngineDeps(profile = profile, session = session, now = now, banditArms = ctx.banditArms),
            DecideOptions(serveRecency = serveRecency),
        )

        // Assemble the 60/25/15 split with ≤30% yesterday repeat.
        val coreShare = Cadence.MIX_CORE_BRIDGE_FRESH[0]
        val bridgeShare = Cadence.MIX_CORE_BRIDGE_FRESH[1]
        val total = minOf(10, ranked.size)
        val coreN = Math.round(total * coreShare).toInt()
        val bridgeN = Math.round(total * bridgeShare).toInt()

        val picks = mutableListOf<Track>()
        var yesterdayCount = 0
        val maxYesterday = ceil(total * Cadence.MIX_MAX_REPEAT_FROM_YESTERDAY).toInt()

        suspend fun take(n: Int, pools: List<CandidatePool>) {
            var remaining = n
            for (c in ranked) {
                if (remaining <= 0 || picks.size >= total) break
                if (picks.any { it.id == c.trackId }) continue
                if (c.pool !in pools) continue
                val track = trackById[c.trackId] ?: continue
                val isYesterday = yesterdayIds.contains(c.trackId)
                if (isYesterday && yesterdayCount >= maxYesterday) continue
                if (isYesterday) yesterdayCount += 1
                picks.add(
                    track.copy(
                        isRecommended = true,
                        reason = reasonLine(c.reasonCode, track.artist.split(" feat")[0]),
                        reasonCode = c.reasonCode.wire,
                        exploration = c.explorationSlot,
                    ),
                )
                ctx.onExposure?.invoke(
                    c.trackId,
                    SourceSurface.DAILY_MIX,
                    picks.size,
                    c.explorationSlot,
                )
                remaining -= 1
            }
        }

        take(coreN, listOf(CandidatePool.AFFINITY))
        take(bridgeN, listOf(CandidatePool.NEIGHBORHOOD))
        take(
            total - picks.size,
            listOf(
                CandidatePool.AFFINITY,
                CandidatePool.NEIGHBORHOOD,
                CandidatePool.DAYPART,
                CandidatePool.CULTURAL,
                CandidatePool.DISCOVERY,
            ),
        )

        if (picks.size < 4) continue

        mixes.add(
            DailyMixV2(
                id = "mix-${axis.cluster.lowercase().replace(Regex("\\s+"), "-")}-${axis.mood}",
                title = "${axis.cluster} Mix",
                subtitle = "${axis.mood} · ${picks.size} songs",
                artwork = picks[0].artwork,
                tracks = picks,
                clusterLabel = axis.cluster,
                moodLabel = axis.mood,
            ),
        )
    }

    // Rank mixes by strongest cluster affinity.
    return mixes
        .map { m ->
            val strength = m.tracks.take(3)
                .maxOfOrNull { artistAffinity(profile, it.artist, now) }
                ?.coerceAtLeast(0.0)
                ?: 0.0
            m to strength
        }
        .sortedByDescending { it.second }
        .take(maxOf(Cadence.MIXES_MIN, minOf(mixes.size, Cadence.MIXES_MAX)))
        .map { it.first }
}

/** Mixes refresh cadence: nightly + after every 3rd session (§9.5). */
fun shouldRefreshMixes(lastBuildTs: Long, sessionsSinceBuild: Int, now: Long): Boolean {
    val dayChanged = dayKeyOf(lastBuildTs) != dayKeyOf(now)
    return dayChanged || sessionsSinceBuild >= Cadence.REFRESH_AFTER_SESSIONS
}

/**
 * Same-day cache mirroring `Mindbeat.dailyMixes` (§9.5): the cached day is
 * served byte-identically until midnight or every-3rd-session refresh.
 */
class DailyMixesCache(
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    data class Entry(
        val at: Long,
        val mixes: List<DailyMixV2>,
        val yesterdayIds: Set<String>,
    )

    private var entry: Entry? = null

    fun peek(): Entry? = entry

    fun clear() {
        entry = null
    }

    suspend fun getOrBuild(
        sessionsSinceBuild: Int,
        force: Boolean = false,
        build: suspend (Set<String>) -> List<DailyMixV2>,
    ): List<DailyMixV2> {
        val now = clock()
        val cached = entry
        val since = if (cached != null) sessionsSinceBuild else 99
        if (!force && cached != null && !shouldRefreshMixes(cached.at, since, now)) {
            return cached.mixes
        }
        val yesterdayIds = cached?.mixes
            ?.flatMap { m -> m.tracks.map { it.id } }
            ?.toSet()
            ?: emptySet()
        return try {
            val mixes = build(yesterdayIds)
            if (mixes.isNotEmpty()) {
                entry = Entry(now, mixes, yesterdayIds)
            }
            mixes
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            entry?.mixes ?: emptyList()
        }
    }
}
