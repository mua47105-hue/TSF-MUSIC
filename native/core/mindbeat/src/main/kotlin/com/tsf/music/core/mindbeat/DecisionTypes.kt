package com.tsf.music.core.mindbeat

import com.tsf.music.core.model.ReasonCode

/**
 * L4 decision-engine shapes — ported from `src/ai/core/types.ts`
 * (TrackFeatures, Candidate, DecisionContext, ScoredPick, EngineDeps,
 * DecideOptions, RankedCandidate).
 */

enum class TempoClass(val wire: String) {
    SLOW("slow"),
    MID("mid"),
    FAST("fast"),
}

enum class FeatureSource(val wire: String) {
    PRIOR("prior"),
    METADATA("metadata"),
    CALIBRATED("calibrated"),
    DATASET("dataset"),
    LYRIC("lyric"),
}

data class TrackFeatures(
    val energy: Double,
    val valence: Double,
    val tempoClass: TempoClass,
    val confidence: Double,
    val source: FeatureSource,
)

/** Structural view shared by [Candidate] and [RankedCandidate]. */
interface CandidateLike {
    val trackId: String
    val artist: String
    val features: TrackFeatures
    val sharedTagDims: Int?
}

enum class CandidatePool(val wire: String) {
    AFFINITY("affinity"),
    NEIGHBORHOOD("neighborhood"),
    DAYPART("daypart"),
    CULTURAL("cultural"),
    DISCOVERY("discovery"),
}

data class Candidate(
    override val trackId: String,
    override val artist: String,
    val artistId: String? = null,
    val language: String? = null,
    val genre: String? = null,
    val era: String? = null,
    override val features: TrackFeatures,
    val pool: CandidatePool,
    /** Set by the similarity pass: shared tag dimensions with the seed. */
    override val sharedTagDims: Int? = null,
) : CandidateLike

data class DecisionContext(
    val surface: com.tsf.music.core.model.SourceSurface,
    val block: BlockName,
    val dayKind: DayKind,
    val seedTrackIds: List<String>,
    val seedArtists: List<String>,
    val requested: Int,
)

data class ScoredPick(
    val trackId: String,
    val artist: String,
    val score: Double,
    val reasonCode: ReasonCode,
    val explorationSlot: Boolean,
)

data class EngineDeps(
    val profile: TasteProfile,
    val session: SessionState,
    val now: Long,
    /** Optional bandit arm map (pre-hydration/tests ⇒ no bandit). */
    val banditArms: Map<String, Arm>? = null,
)

data class SourceTrustStat(
    val completed: Int,
    val exposed: Int,
)

data class DecideOptions(
    /** Surface-supplied hard blocks (already-served ids this queue, etc.). */
    val excludeTrackIds: Set<String> = emptySet(),
    /** Per-surface historical completion: surface wire → [completed, exposed]. */
    val sourceTrust: Map<String, SourceTrustStat> = emptyMap(),
    /** trackId → last-served ts — feeds Freshness + BACK_FOR_MORE. */
    val serveRecency: Map<String, Long> = emptyMap(),
    /** Force exploration on/off (Discovery surface forces on). */
    val forceExploration: Boolean = false,
)

data class RankedCandidate(
    override val trackId: String,
    override val artist: String,
    val artistId: String?,
    val language: String?,
    val genre: String?,
    val era: String?,
    override val features: TrackFeatures,
    val pool: CandidatePool,
    override val sharedTagDims: Int?,
    val score: Double,
    var reasonCode: ReasonCode,
    var explorationSlot: Boolean,
    /** BAR 2.1 hard-veto flag: excluded from every serving pool. */
    val vetoed: Boolean,
) : CandidateLike {
    companion object {
        fun from(c: Candidate, score: Double, vetoed: Boolean): RankedCandidate = RankedCandidate(
            trackId = c.trackId,
            artist = c.artist,
            artistId = c.artistId,
            language = c.language,
            genre = c.genre,
            era = c.era,
            features = c.features,
            pool = c.pool,
            sharedTagDims = c.sharedTagDims,
            score = score,
            reasonCode = ReasonCode.FRESH_FIND,
            explorationSlot = false,
            vetoed = vetoed,
        )
    }
}
