package com.tsf.music.core.mindbeat

import com.tsf.music.core.model.ListenGrade
import com.tsf.music.core.model.SourceSurface
import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.math.abs

/**
 * Wave 4 L5a lock tests — C36 Smart Shuffle v2 (ported from
 * `tests/fix_v521_waveC_locks.test.ts` FIX-C1 and invariant clause).
 */
class MindbeatSurfacesShuffleTest {
    private val now = localTime(2025, 5, 11, 14, 0)
    private val dayMs = 86_400_000L

    private fun track(
        id: String,
        artist: String,
        title: String = "Song $id",
        language: String = "hindi",
    ): Track = Track(
        id = id,
        title = title,
        artist = artist,
        artwork = "",
        duration = 210.0,
        source = TrackSource.SAAVN,
        album = "$artist Album",
        language = language,
        year = 2024,
    )

    private fun listen(
        trackId: String,
        artist: String,
        startedTs: Long,
        ratio: Double = 1.0,
        energy: Double = 0.5,
    ): ListenRecord {
        val durationMs = 210_000.0
        return ListenRecord(
            trackId = trackId,
            artist = artist,
            energy = energy,
            valence = 0.5,
            sessionId = "s-live",
            surface = SourceSurface.USER_QUEUE,
            startedTs = startedTs,
            listenedMs = Math.round(durationMs * ratio).toDouble(),
            durationMs = durationMs,
            completionRatio = ratio,
            grade = if (ratio >= 0.95) ListenGrade.COMPLETED else ListenGrade.EARLY_SKIP,
            wasRecommended = false,
            explorationSlot = false,
        )
    }

    private class FakeCatalog(
        private val artistFn: (String, Int) -> List<Track>,
        private val searchFn: (String, Int) -> List<Track> = { _, _ -> emptyList() },
        private val trendingFn: (Int) -> List<Track> = { emptyList() },
    ) : CatalogApi {
        val artistCalls = mutableListOf<Pair<String, Int>>()

        override suspend fun search(query: String, limit: Int): List<Track> = searchFn(query, limit)

        override suspend fun artistTracks(artist: String, limit: Int): List<Track> {
            artistCalls.add(artist to limit)
            return artistFn(artist, limit)
        }

        override suspend fun trending(limit: Int): List<Track> = trendingFn(limit)
    }

    private fun profileWithTop(vararg artists: String): TasteProfile {
        val p = emptyProfile(now)
        artists.forEachIndexed { i, a ->
            p.artists[a] = AffinityEntry(w = 1.0 - i * 0.1, lastEventTs = now, evidenceCount = 4)
        }
        return p
    }

    private fun multiArtistCatalog(): FakeCatalog = FakeCatalog(
        artistFn = { artist, limit ->
            val slug = artist.replace(" ", "-")
            (0 until limit).map { track("rec-$slug-$it", artist) }
        },
    )

    @Test
    @DisplayName("C36: planFor uses 1:3 above 15 tracks and max(1, floor(n/4)) below")
    fun c36PlanFor() {
        val small = planFor(8)
        assertEquals(maxOf(1, 8 / 4), small.recCount)
        assertEquals(4, small.insertEvery)

        val big = planFor(30)
        assertEquals(maxOf(2, 30 / Cadence.SMART_SHUFFLE_RATIO), big.recCount)
        assertEquals(Cadence.SMART_SHUFFLE_RATIO, big.insertEvery)
        assertEquals(3, planFor(15).insertEvery)
        assertEquals(5, planFor(15).recCount)
        assertEquals(1, planFor(3).recCount)

        // Vibe tolerance and retreat factor arithmetic.
        assertEquals(0.25, ENERGY_TOLERANCE + 0.05, 1e-12)
        assertEquals(0.125, (ENERGY_TOLERANCE + 0.05) * ShuffleRetreat.TOLERANCE_FACTOR, 1e-12)
    }

    @Test
    @DisplayName("C36: shuffle injects reasoned recommended picks, excludes queue, emits exposures")
    fun c36BuildShuffleRecs() = runBlocking {
        val profile = profileWithTop("pritam", "shreya ghoshal", "diljit dosanjh")
        val upcoming = (0 until 16).map { track("up-$it", "arijit singh") }
        val exposures = mutableListOf<String>()
        val ctx = SurfaceCtx(
            api = multiArtistCatalog(),
            profile = profile,
            session = SessionBrain(now).state,
            now = now,
            onExposure = { id, surface, rank, exploration ->
                exposures.add("$id|${surface.wire}|$rank|$exploration")
            },
        )
        val recs = buildShuffleRecs(ctx, upcoming)
        assertEquals(5, recs.size)
        for (r in recs) {
            assertTrue(r.isRecommended)
            assertTrue(!r.reason.isNullOrEmpty())
            assertTrue(!r.reasonCode.isNullOrEmpty())
            assertTrue(upcoming.none { it.id == r.id })
        }
        // Every served rec emitted exactly one exposure at its 1-based rank.
        assertEquals(recs.size, exposures.size)
        recs.forEachIndexed { i, r ->
            val parts = exposures[i].split("|")
            assertEquals(r.id, parts[0])
            assertEquals(SourceSurface.SMART_SHUFFLE.wire, parts[1])
            assertEquals((i + 1).toString(), parts[2])
        }
    }

    @Test
    @DisplayName("C36: hygiene blocks queue ids and <24h plays, 7d dedup frees after window")
    fun c36Hygiene() = runBlocking {
        val only = track("only-cand", "pritam")
        val catalog = FakeCatalog(artistFn = { _, _ -> listOf(only) })
        val upcoming = (0 until 16).map { track("up-$it", "arijit singh") }

        suspend fun run(listens: List<ListenRecord>, up: List<Track> = upcoming): List<Track> =
            buildShuffleRecs(
                SurfaceCtx(
                    api = catalog,
                    profile = emptyProfile(now),
                    session = SessionBrain(now).state,
                    now = now,
                    listens = listens,
                ),
                up,
            )

        // Baseline: eligible.
        assertEquals(listOf("only-cand"), run(emptyList()).map { it.id })
        // Played 1h ago → hard <24h block.
        assertTrue(run(listOf(listen("only-cand", "pritam", now - 3_600_000L))).isEmpty())
        // Played 3d ago → inside 7d replay window (decide freshness) block.
        assertTrue(run(listOf(listen("only-cand", "pritam", now - 3 * dayMs))).isEmpty())
        // Played 8d ago → outside the 7d window, eligible again.
        assertEquals(listOf("only-cand"), run(listOf(listen("only-cand", "pritam", now - 8 * dayMs))).map { it.id })

        // Queue itself is never re-recommended.
        val queueWithOnly = listOf(only) + upcoming.drop(1)
        assertTrue(run(emptyList(), queueWithOnly).isEmpty())
    }

    @Test
    @DisplayName("C36: queue healing excludes the skipped artist; retreat halves cadence and tightens tolerance")
    fun c36HealingAndRetreat() = runBlocking {
        // Healing: all candidate rows belong to eminem; healFrom eminem ⇒ none.
        val eminemRows = (0 until 8).map { track("heal-$it", "eminem") }
        val catalog = FakeCatalog(artistFn = { _, _ -> eminemRows })
        val upcoming = (0 until 16).map { track("up-$it", "arijit singh") }
        val brain = SessionBrain(now)
        val baseCtx = SurfaceCtx(
            api = catalog,
            profile = emptyProfile(now),
            session = brain.state,
            now = now,
        )
        assertTrue(buildShuffleRecs(baseCtx, upcoming).isNotEmpty())
        val healed = buildShuffleRecs(baseCtx, upcoming, ShuffleOptions(healFrom = track("skip", "eminem")))
        assertTrue(healed.isEmpty())

        // Retreat cadence: 16 upcoming ⇒ plan 5, retreat ⇒ floor(5/2)=2.
        val profile = profileWithTop("pritam", "shreya ghoshal", "diljit dosanjh")
        val wideCtx = SurfaceCtx(
            api = multiArtistCatalog(),
            profile = profile,
            session = SessionBrain(now).state,
            now = now,
        )
        val normal = buildShuffleRecs(wideCtx, upcoming)
        val retreat = buildShuffleRecs(wideCtx, upcoming, ShuffleOptions(retreat = true))
        assertEquals(5, normal.size)
        assertEquals(2, retreat.size)

        // Tolerance tightening under FLOW: session energy 0.55; adele rows
        // at 0.35 (Δ=0.2) pass normal ±0.25 but fail retreat ±0.125.
        val flowBrain = SessionBrain(now)
        repeat(4) { i ->
            flowBrain.push(
                listen(
                    trackId = "flow-$i",
                    artist = "flow-artist",
                    startedTs = now - (4 - i) * 220_000L,
                    ratio = 1.0,
                    energy = 0.55,
                ),
            )
        }
        assertEquals(VibeState.FLOW, flowBrain.state.vibe)
        assertEquals(0.55, sessionEnergyOf(flowBrain.state), 1e-12)
        val adeleRows = (0 until 8).map { track("adele-$it", "adele") }
        val flowCtx = SurfaceCtx(
            api = FakeCatalog(artistFn = { _, _ -> adeleRows }),
            profile = emptyProfile(now),
            session = flowBrain.state,
            now = now,
        )
        val normalFlow = buildShuffleRecs(flowCtx, upcoming)
        assertTrue(normalFlow.isNotEmpty())
        assertTrue(normalFlow.all { abs(estimateFeatures(artist = "adele").energy - 0.55) <= 0.25 + 1e-12 })
        val retreatFlow = buildShuffleRecs(flowCtx, upcoming, ShuffleOptions(retreat = true))
        assertTrue(retreatFlow.isEmpty())
    }
}
