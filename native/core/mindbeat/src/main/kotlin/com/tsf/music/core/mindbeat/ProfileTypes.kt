package com.tsf.music.core.mindbeat

/**
 * MINDBEAT profile read/write shapes — ported from `src/ai/core/types.ts`
 * (AffinityEntry, BlockCell, MoodCell, ArtistCluster, SkipProfileEntry,
 * ExplorationState, Corrections, TasteProfile).
 */

enum class AffinitySource(val wire: String) {
    ORGANIC("organic"),
    HEART("heart"),
    ONBOARDING("onboarding"),
    CORRECTION("correction"),
}

data class AffinityEntry(
    var w: Double,
    var lastEventTs: Long,
    var evidenceCount: Int,
    var source: AffinitySource = AffinitySource.ORGANIC,
)

data class BlockCell(
    var artistWeights: MutableMap<String, Double>,
    var genreWeights: MutableMap<String, Double>,
    var energyMean: Double,
    var energyStd: Double,
    var valenceMean: Double,
    var valenceStd: Double,
    var sessionCount: Int,
)

data class MoodCell(
    val id: String,
    val label: String,
    val energyCenter: Double,
    val valenceCenter: Double,
    val trackIds: List<String>,
)

data class ArtistCluster(
    val id: String,
    val label: String,
    val artistIds: List<String>,
)

data class SkipProfileEntry(
    /** 10 deciles, counts (the read layer normalizes). */
    var buckets: MutableList<Int>,
    var listens: Int,
)

data class ExplorationState(
    var epsilon: Double,
    var noveltyServed: Int,
    var noveltyConverted: Int,
    var lastScheduleTs: Long,
    var crossLanguageStreak: Int,
)

data class Corrections(
    var mutedArtists: MutableList<String> = mutableListOf(),
    var mutedTracks: MutableList<String> = mutableListOf(),
    var boosts: MutableMap<String, Double> = mutableMapOf(),
    var wrongLabels: MutableList<String> = mutableListOf(),
)

data class PreferenceMoment(
    var mean: Double,
    var std: Double,
)

data class TempoDist(
    var slow: Double,
    var mid: Double,
    var fast: Double,
)

data class ProxyStats(
    var energyPref: PreferenceMoment,
    var valencePref: PreferenceMoment,
    var tempoDist: TempoDist,
)

data class Clusters(
    var artistClusters: MutableList<ArtistCluster> = mutableListOf(),
    var moodCells: MutableList<MoodCell> = mutableListOf(),
)

data class Boundaries(
    var weekday: MutableMap<BlockName, Int> = mutableMapOf(),
    var weekend: MutableMap<BlockName, Int> = mutableMapOf(),
) {
    fun forDay(dayKind: DayKind): MutableMap<BlockName, Int> = when (dayKind) {
        DayKind.WEEKDAY -> weekday
        DayKind.WEEKEND -> weekend
    }
}

data class TasteProfile(
    var builtAt: Long,
    var sessionCount: Int,
    val artists: MutableMap<String, AffinityEntry>,
    val genres: MutableMap<String, AffinityEntry>,
    val languages: MutableMap<String, AffinityEntry>,
    val eras: MutableMap<String, AffinityEntry>,
    var proxy: ProxyStats,
    val daypart: MutableMap<String, BlockCell>,
    val activities: MutableMap<String, Map<String, Any?>>,
    val skipProfiles: MutableMap<String, SkipProfileEntry>,
    var coplayTracks: MutableMap<String, MutableMap<String, Double>>,
    var coplayArtists: MutableMap<String, MutableMap<String, Double>>,
    var flowTracks: MutableMap<String, MutableMap<String, Double>>,
    var clusters: Clusters,
    var exploration: ExplorationState,
    var corrections: Corrections,
    var boundaries: Boundaries,
)

data class BuildOptions(
    val now: Long,
    /** Onboarding Pick-5 seeds (artist names), weight 3.0 each (§6.7). */
    val onboardingSeeds: List<String> = emptyList(),
    /** Onboarding genre picks — softer affinity hints (§6.7). */
    val onboardingGenres: List<String> = emptyList(),
    /** When the seeds were first picked (decay anchor). */
    val onboardingSeedTs: Long? = null,
    /** Carried-over explicit corrections (boost/mute/wrong). */
    val corrections: Corrections? = null,
    /** First-ever-build flag (cold start defaults). */
    val isColdStart: Boolean = false,
)

data class ArtistRank(
    val artist: String,
    val w: Double,
)
