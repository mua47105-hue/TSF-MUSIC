package com.tsf.music.core.mindbeat

import com.tsf.music.core.model.SourceSurface
import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * Wave 4 L5a lock tests — C37 Autoplay Radio v2 + v2.1 fallback, ported
 * from `tests/ai/surfaces.test.ts` (radio dedup), `fix_v521_waveC_locks`
 * FIX-C1 and the invariant clause.
 */
class MindbeatSurfacesRadioTest {
    private val now = localTime(2025, 5, 11, 14, 0)
    private val dayMs = 86_400_000L

    private fun track(
        id: String,
        artist: String,
        title: String = "Song $id",
        source: TrackSource = TrackSource.SAAVN,
        previewOnly: Boolean = false,
    ): Track = Track(
        id = id,
        title = title,
        artist = artist,
        artwork = "",
        duration = 210.0,
        source = source,
        album = "$artist Album",
        previewOnly = previewOnly,
        language = "hindi",
        year = 2024,
    )

    private class FakeCatalog(
        val searchFn: (String, Int) -> List<Track>,
        val artistFn: (String, Int) -> List<Track>,
    ) : CatalogApi {
        val calls = mutableListOf<String>()

        override suspend fun search(query: String, limit: Int): List<Track> {
            calls.add("search|$query|$limit")
            return searchFn(query, limit)
        }

        override suspend fun artistTracks(artist: String, limit: Int): List<Track> {
            calls.add("artist|$artist|$limit")
            return artistFn(artist, limit)
        }

        override suspend fun trending(limit: Int): List<Track> = emptyList()
    }

    private fun multiArtistCatalog(): FakeCatalog = FakeCatalog(
        searchFn = { q, limit ->
            val tokens = q.lowercase().split(Regex("\\s+")).filter { it.length > 3 }
            val out = mutableListOf<Track>()
            for (a in listOf("arijit singh", "pritam", "adele", "eminem", "diljit dosanjh", "the weeknd")) {
                for (i in 0 until limit) {
                    val id = "search-${a.replace(" ", "-")}-$i"
                    if (tokens.any { "song" == it } || tokens.isEmpty()) {
                        out.add(track(id, a, "Kesariya Song $i"))
                    }
                }
            }
            out.distinctBy { it.id }.take(limit)
        },
        artistFn = { artist, limit ->
            val slug = artist.replace(" ", "-")
            (0 until limit).map { track("art-$slug-$it", artist) }
        },
    )

    private fun seedTrack() = track("seed-1", "arijit singh", "Kesariya Song (Live)", TrackSource.SAAVN)

    private fun radioProfile(): TasteProfile {
        val p = emptyProfile(now)
        val block = blockOf(now, dayKindOf(now), null)
        p.daypart["${block.wire}|${dayKindOf(now).wire}"] = BlockCell(
            artistWeights = mutableMapOf("pritam" to 0.9, "the weeknd" to 0.4),
            genreWeights = mutableMapOf(),
            energyMean = 0.5,
            energyStd = 0.15,
            valenceMean = 0.5,
            valenceStd = 0.15,
            sessionCount = 4,
        )
        return p
    }

    private fun radioSession(): SessionBrain {
        val brain = SessionBrain(now)
        brain.state.sessionArtists["pritam"] = 9.0
        brain.state.sessionArtists["the weeknd"] = 7.0
        brain.state.sessionArtists["adele"] = 6.0
        brain.state.sessionArtists["eminem"] = 4.0
        return brain
    }

    @Test
    @DisplayName("C37: radio v2 builds multi-seed pools with exact limits, drift every 5th slot and station payload")
    fun c37RadioV2PoolsAndDrift() = runBlocking {
        val catalog = multiArtistCatalog()
        val brain = radioSession()
        val exposures = mutableListOf<Triple<String, String, Int>>()
        val ctx = SurfaceCtx(
            api = catalog,
            profile = radioProfile(),
            session = brain.state,
            now = now,
            onExposure = { id, surface, rank, _ -> exposures.add(Triple(id, surface.wire, rank)) },
        )
        val r1 = buildRadioV2(ctx, seedTrack(), 12)
        assertTrue(r1.size >= 5, "need at least 5 picks to exercise the drift slot")
        // Pools: seed-artist(14), session top-3(8), daypart top-2(8), title-word(10).
        assertTrue(catalog.calls.contains("artist|arijit singh|14"))
        assertTrue(catalog.calls.contains("artist|pritam|8"))
        assertTrue(catalog.calls.contains("artist|the weeknd|8"))
        assertTrue(catalog.calls.contains("artist|adele|8"))
        assertFalse(catalog.calls.contains("artist|eminem|8"), "eminem is 4th session artist")
        assertFalse(catalog.calls.contains("artist|diljit dosanjh|8"))
        assertTrue(catalog.calls.contains("search|Kesariya Song|10"), "title-word search strips brackets and takes 2 words")

        // Every pick is recommended, reasoned, and 5th slot is drift FITS_BLOCK.
        for (t in r1) {
            assertTrue(t.isRecommended)
            assertTrue(!t.reason.isNullOrEmpty())
            assertTrue(!t.reasonCode.isNullOrEmpty())
        }
        assertEquals("FITS_BLOCK", r1[4].reasonCode)
        assertEquals(r1.size, exposures.size)
        r1.forEachIndexed { i, t ->
            assertEquals(t.id, exposures[i].first)
            assertEquals(SourceSurface.RADIO.wire, exposures[i].second)
            assertEquals(i + 1, exposures[i].third)
        }

        // Dedup: served ids are excluded on the next build (7d memory).
        r1.forEach { brain.served(it.id, now) }
        val ctx2 = ctx.copy(now = now + 60_000L, session = brain.state, onExposure = null)
        val r2 = buildRadioV2(ctx2, seedTrack(), 12)
        assertTrue(r2.isNotEmpty())
        assertTrue(r2.none { p -> r1.any { it.id == p.id } })

        // STATION_ENDED payload rounding.
        val payload = stationEndedPayload(12, 0.667)
        assertEquals(12, payload.tracksServed)
        assertEquals(0.67, payload.avgListenRatio, 1e-12)
        assertEquals(0.5, stationEndedPayload(5, 0.5).avgListenRatio, 1e-12)
    }

    @Test
    @DisplayName("C37: radio dedupSet/7d TTL boundary and seed exclusion")
    fun c37DedupBoundary() = runBlocking {
        val only = track("only-row", "pritam", "Only Row")
        val catalog = FakeCatalog(
            searchFn = { _, _ -> listOf(only) },
            artistFn = { _, _ -> listOf(only) },
        )
        val brain = SessionBrain(now)
        val ctx = SurfaceCtx(
            api = catalog,
            profile = emptyProfile(now),
            session = brain.state,
            now = now,
        )
        // No dedup entry → picked (seed is different id).
        assertEquals(listOf("only-row"), buildRadioV2(ctx, seedTrack(), 5).map { it.id })
        // Served 1d ago → blocked.
        brain.served("only-row", now - dayMs)
        assertTrue(buildRadioV2(ctx, seedTrack(), 5).isEmpty())
        // Served 8d ago → outside 7d TTL → eligible again.
        brain.state.dedupSet["only-row"] = now - 8 * dayMs
        assertEquals(listOf("only-row"), buildRadioV2(ctx, seedTrack(), 5).map { it.id })
        // Seed id is always excluded.
        val seedCatalog = FakeCatalog(
            searchFn = { _, _ -> listOf(seedTrack()) },
            artistFn = { _, _ -> listOf(seedTrack()) },
        )
        val seedCtx = ctx.copy(api = seedCatalog, session = SessionBrain(now).state)
        assertTrue(buildRadioV2(seedCtx, seedTrack(), 5).isEmpty())
    }

    @Test
    @DisplayName("C37: v2.1 fallback ladder never empties when intelligence is off/cold and stays clean")
    fun c37LegacyFallback() = runBlocking {
        val rows = mutableListOf<Track>()
        rows.add(seedTrack()) // must be excluded
        rows.add(track("yt-row", "seed artist", source = TrackSource.YOUTUBE))
        rows.add(track("preview-row", "seed artist", previewOnly = true))
        rows.add(track("dirty-row", "seed artist", "Fuck this song"))
        rows.add(track("dup-1", "seed artist", "Good Song"))
        rows.add(track("dup-1", "seed artist", "Good Song")) // duplicate id
        rows.add(track("good-2", "seed artist", "Good Song 2"))
        val catalog = FakeCatalog(
            searchFn = { _, _ -> rows },
            artistFn = { _, _ -> throw RuntimeException("catalog down") },
        )
        val out = legacyRadio(catalog, seedTrack(), 10)
        assertTrue(out.isNotEmpty())
        assertTrue(out.none { it.id == "seed-1" || it.id == "yt-row" || it.id == "preview-row" || it.id == "dirty-row" })
        assertEquals(listOf("dup-1", "good-2"), out.map { it.id })
        // Disabled/empty v2 result drops through to this fallback (never emptier).
        assertEquals(legacyRadio(catalog, seedTrack(), 10).map { it.id }, out.map { it.id })
    }
}
