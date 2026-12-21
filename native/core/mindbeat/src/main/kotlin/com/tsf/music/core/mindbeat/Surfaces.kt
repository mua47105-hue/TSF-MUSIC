package com.tsf.music.core.mindbeat

import kotlinx.coroutines.CancellationException

import com.tsf.music.core.model.SourceSurface
import com.tsf.music.core.model.Track

/**
 * L5 — Surface layer shared context, ported from `src/ai/surfaces/deps.ts`.
 *
 * Surfaces never reach the network directly: they receive a [CatalogApi]
 * and a [SurfaceCtx]. The app injects the real JioSaavn adapter; replay
 * tests inject fixture fakes, keeping the whole surface layer runnable on
 * plain JVM.
 */

interface CatalogApi {
    suspend fun search(query: String, limit: Int = 20): List<Track>
    suspend fun artistTracks(artist: String, limit: Int = 14): List<Track>
    suspend fun trending(limit: Int = 20): List<Track>
}

data class SurfaceCtx(
    val api: CatalogApi,
    val profile: TasteProfile,
    val session: SessionState,
    val now: Long,
    /** Recent graded listens (7–180d) for dedup + trust stats. */
    val listens: List<ListenRecord> = emptyList(),
    /** Phase 3 — the bandit arm map (absent = pre-hydration). */
    val banditArms: Map<String, Arm>? = null,
    /** Emit REC_EXPOSURE for every served recommendation (survivorship-safe §5.1). */
    val onExposure: (suspend (trackId: String, surface: SourceSurface, rankInPool: Int, exploration: Boolean) -> Unit)? = null,
)

/** Track → engine candidate (proxy features attached). */
fun toCandidate(track: Track, pool: CandidatePool): Candidate = Candidate(
    trackId = track.id,
    artist = track.artist,
    artistId = track.artistId,
    language = track.language,
    genre = track.genre,
    features = estimateFeatures(artist = track.artist, title = track.title, album = track.album),
    pool = pool,
)

/**
 * Candidates from a search — RAW (no filterClean, no preview drop).
 * Filtering is the CALLER's law (v5.2.1 FIX-D5).
 */
suspend fun searchCandidates(
    api: CatalogApi,
    query: String,
    pool: CandidatePool,
    limit: Int = 20,
): List<Candidate> {
    return try {
        api.search(query, limit).map { toCandidate(it, pool) }
    } catch (t: Throwable) {
        if (t is CancellationException) throw t
        emptyList()
    }
}

suspend fun artistCandidates(
    api: CatalogApi,
    artist: String,
    pool: CandidatePool,
    limit: Int = 14,
): List<Candidate> {
    return try {
        api.artistTracks(artist, limit).map { toCandidate(it, pool) }
    } catch (t: Throwable) {
        if (t is CancellationException) throw t
        emptyList()
    }
}

/** Distinct-id filter applied to final track outputs. */
fun <T : Any> distinctTracks(tracks: List<T>, idOf: (T) -> String): List<T> {
    val seen = HashSet<String>()
    return tracks.filter { seen.add(idOf(it)) }
}

/** Distinct [Track] helper matching TS `distinctTracks<T extends {id}>`. */
fun distinctTrackIds(tracks: List<Track>): List<Track> = distinctTracks(tracks) { it.id }

/** JS `s.replace(/\b\w/g, c => c.toUpperCase())` used by daylist/on-the-rise. */
internal fun surfaceTitleCase(s: String): String =
    Regex("\\b\\w").replace(s) { it.value.uppercase(java.util.Locale.ROOT) }

/** Adapt the profile's learned boundary offsets for [blockOf]. */
fun Boundaries.toBoundaryOffsets(): BoundaryOffsets = BoundaryOffsets(
    weekday = weekday.toMap(),
    weekend = weekend.toMap(),
)
