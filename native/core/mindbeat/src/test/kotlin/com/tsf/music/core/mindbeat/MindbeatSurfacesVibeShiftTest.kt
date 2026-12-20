package com.tsf.music.core.mindbeat

import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.util.Locale

/**
 * Wave 4 L5c lock tests — C47 Vibe Shift ladder, ported from
 * `mindbeat.vibeShift()` in `src/ai/mindbeat.ts`.
 */
class MindbeatSurfacesVibeShiftTest {
    private val now = 1_750_000_000_000L

    @AfterEach
    fun tearDown() {
        resetFeatureTableForTests()
    }

    private fun track(id: String, title: String, artist: String): Track = Track(
        id = id,
        title = title,
        artist = artist,
        artwork = "",
        duration = 210.0,
        source = TrackSource.SAAVN,
        album = "$artist Album",
        language = "hindi",
        year = 2024,
    )

    private fun session(energy: Double): SessionState = SessionState(
        id = "s-vibe",
        startTs = now - 600_000L,
        daypart = BlockName.EVENING,
        dayKind = DayKind.WEEKDAY,
        window = mutableListOf(),
        sessionArtists = LinkedHashMap(),
        sessionGenres = LinkedHashMap(),
        energyTrajectory = mutableListOf(energy, energy, energy),
        instantRejects = mutableListOf(),
        completionRate = 0.0,
        dedupSet = LinkedHashMap(),
        vibe = VibeState.FLOW,
    )

    private fun profile(vararg artists: Pair<String, Double>): TasteProfile =
        emptyProfile(now).apply {
            for ((name, w) in artists) {
                artistsMapPut(name, w)
            }
        }

    private fun TasteProfile.artistsMapPut(name: String, w: Double) {
        artists[name] = AffinityEntry(w, now, 5, AffinitySource.HEART)
    }

    private class RecordingCatalog(
        val fn: (String, Int) -> List<Track>,
    ) : CatalogApi {
        val calls = mutableListOf<Pair<String, Int>>()
        override suspend fun search(query: String, limit: Int): List<Track> = emptyList()
        override suspend fun artistTracks(artist: String, limit: Int): List<Track> {
            calls.add(artist to limit)
            return fn(artist, limit)
        }
        override suspend fun trending(limit: Int): List<Track> = emptyList()
    }

    @Test
    @DisplayName("C47: low session energy targets upbeat 0.6–0.98; high session calms to 0.08–0.45; exclusions + dedup + flag + cap 3")
    fun c47EnergyRangesAndAffinityPool() = runBlocking {
        setFeatureTableForTests(
            MapFeatureTable(
                version = "t",
                bakedAt = "t",
                rows = mapOf(
                    recordingKeyOf("calm a", "seed artist") to BakedFeatures(0.2, 0.5, 0.3),
                    recordingKeyOf("calm b", "seed artist") to BakedFeatures(0.4, 0.5, 0.3),
                    recordingKeyOf("too calm", "seed artist") to BakedFeatures(0.05, 0.5, 0.3),
                    recordingKeyOf("calm edge", "seed artist") to BakedFeatures(0.08, 0.5, 0.3),
                    recordingKeyOf("loud a", "seed artist") to BakedFeatures(0.8, 0.5, 0.3),
                    recordingKeyOf("loud b", "seed artist") to BakedFeatures(0.7, 0.5, 0.3),
                    recordingKeyOf("loud c", "seed artist") to BakedFeatures(0.65, 0.5, 0.3),
                    recordingKeyOf("loud d", "seed artist") to BakedFeatures(0.9, 0.5, 0.3),
                ),
            ),
        )
        val prof = profile("seed artist" to 1.0)
        val seed = track("seed", "Seed Song", "Seed Artist")
        var rows = listOf(
            track("calm-a", "calm a", "Seed Artist"),
            track("loud-a", "loud a", "Seed Artist"),
            track("loud-b", "loud b", "Seed Artist"),
            track("loud-c", "loud c", "Seed Artist"),
            track("loud-d", "loud d", "Seed Artist"),
        )
        // Duplicate id across rows must dedup by id even with a different object.
        rows = rows + track("loud-b", "loud b", "Seed Artist")
        val catalog = RecordingCatalog { _, _ -> rows }
        val up = vibeShift(
            api = catalog,
            profile = prof,
            session = session(0.2),
            now = now,
            seed = seed,
            excludeIds = setOf("loud-a"),
        )
        assertEquals(listOf("loud-b", "loud-c", "loud-d"), up.map { it.id })
        assertTrue(up.all { it.isRecommended })
        assertEquals(listOf("Seed Artist" to 14), catalog.calls)

        // High session energy flips the target to calming 0.08–0.45.
        val calmRows = listOf(
            track("loud-a", "loud a", "Seed Artist"),
            track("calm-a", "calm a", "Seed Artist"),
            track("too-calm", "too calm", "Seed Artist"),
            track("calm-b", "calm b", "Seed Artist"),
            track("calm-edge", "calm edge", "Seed Artist"),
        )
        val calmCatalog = RecordingCatalog { _, _ -> calmRows }
        val down = vibeShift(
            api = calmCatalog,
            profile = prof,
            session = session(0.8),
            now = now,
            seed = seed,
            excludeIds = emptySet(),
        )
        assertEquals(listOf("calm-a", "calm-b", "calm-edge"), down.map { it.id })
        assertTrue(down.all { it.isRecommended })
    }

    @Test
    @DisplayName("C47: affinity pool is seed-primary + top-4 profile artists, deduped, artistTracks limit 14")
    fun c47ArtistPoolOrder() = runBlocking {
        val prof = profile(
            "first artist" to 1.0,
            "second artist" to 0.8,
            "third artist" to 0.6,
            "fourth artist" to 0.4,
            "fifth artist" to 0.2,
        )
        val catalog = RecordingCatalog { _, _ -> emptyList() }
        val out = vibeShift(
            api = catalog,
            profile = prof,
            session = session(0.2),
            now = now,
            seed = null,
            excludeIds = emptySet(),
        )
        assertTrue(out.isEmpty())
        assertEquals(
            listOf(
                "first artist" to 14,
                "second artist" to 14,
                "third artist" to 14,
                "fourth artist" to 14,
            ),
            catalog.calls,
        )

        // Seed's primary credit leads the pool; a comma credit is split on ,|&.
        val seedCatalog = RecordingCatalog { _, _ -> emptyList() }
        vibeShift(
            api = seedCatalog,
            profile = prof,
            session = session(0.2),
            now = now,
            seed = track("seed", "Seed Song", "Seed Act, Featured & Guest"),
            excludeIds = emptySet(),
        )
        assertEquals("Seed Act", seedCatalog.calls.first().first)
        assertEquals(14, seedCatalog.calls.first().second)
        // Seed Act appears once, followed by the four profile artists; then the
        // empty pool falls through to seed-artist deep cuts (limit 6) — same seed artist.
        assertEquals(
            listOf(
                "Seed Act" to 14,
                "first artist" to 14,
                "second artist" to 14,
                "third artist" to 14,
                "fourth artist" to 14,
                "Seed Act" to 6,
            ),
            seedCatalog.calls,
        )
    }

    @Test
    @DisplayName("C47: fallback ladder rung 2 — seed-artist deep cuts (limit 6, flagged, no energy filter)")
    fun c47SeedArtistDeepCuts() = runBlocking {
        setFeatureTableForTests(
            MapFeatureTable(
                version = "t",
                bakedAt = "t",
                rows = mapOf(
                    recordingKeyOf("calm a", "seed artist") to BakedFeatures(0.2, 0.5, 0.3),
                ),
            ),
        )
        val prof = profile("seed artist" to 1.0)
        val catalog = RecordingCatalog { _, limit ->
            if (limit == 14) {
                // Pool pass sees only a low-energy row on an up-shift session.
                listOf(track("calm-a", "calm a", "Seed Artist"))
            } else {
                listOf(
                    track("deep-a", "Too Calm Deep", "Seed Artist"),
                    track("deep-b", "Deep Cut B", "Seed Artist"),
                    track("deep-c", "Deep Cut C", "Seed Artist"),
                    track("deep-d", "Deep Cut D", "Seed Artist"),
                )
            }
        }
        val out = vibeShift(
            api = catalog,
            profile = prof,
            session = session(0.2),
            now = now,
            seed = track("seed", "Seed Song", "Seed Artist, Featured"),
            excludeIds = setOf("deep-a"),
        )
        assertEquals(listOf("deep-b", "deep-c", "deep-d"), out.map { it.id })
        assertTrue(out.all { it.isRecommended }, "deep cuts must be flagged recommended")
        assertEquals(
            listOf("Seed Artist" to 14, "Seed Artist" to 6),
            catalog.calls,
        )
    }

    @Test
    @DisplayName("C47: fallback ladder rung 3 — sound-alike from seed (limit 3, exclude + dedup + cap); kill switch/ledger gate empty")
    fun c47SoundAlikeFallbackAndGates() = runBlocking {
        val seed = track("seed", "Seed Song", "Seed Artist")
        val catalog = RecordingCatalog { _, _ -> emptyList() }
        val soundAlikeCalls = mutableListOf<Pair<Track, Int>>()
        val out = vibeShift(
            api = catalog,
            profile = emptyProfile(now),
            session = session(0.2),
            now = now,
            seed = seed,
            excludeIds = setOf("sa-a"),
            soundAlike = { s, n ->
                soundAlikeCalls.add(s to n)
                listOf(
                    track("sa-a", "Blocked Twin", "Twin Act"),
                    track("sa-b", "Twin B", "Twin Act"),
                    track("sa-b", "Twin B", "Twin Act"),
                    track("sa-c", "Twin C", "Twin Act"),
                    track("sa-d", "Twin D", "Twin Act"),
                )
            },
        )
        assertEquals(listOf("sa-b", "sa-c", "sa-d"), out.map { it.id })
        assertEquals(listOf(seed to 3), soundAlikeCalls)

        // Kill switch and unavailable ledger short-circuit before any catalog work.
        soundAlikeCalls.clear()
        catalog.calls.clear()
        assertTrue(
            vibeShift(
                api = catalog,
                profile = emptyProfile(now),
                session = session(0.2),
                now = now,
                seed = seed,
                excludeIds = emptySet(),
                disabled = true,
                soundAlike = { s, n -> soundAlikeCalls.add(s to n); emptyList() },
            ).isEmpty(),
        )
        assertTrue(
            vibeShift(
                api = catalog,
                profile = emptyProfile(now),
                session = session(0.2),
                now = now,
                seed = seed,
                excludeIds = emptySet(),
                ledgerAvailable = false,
                soundAlike = { s, n -> soundAlikeCalls.add(s to n); emptyList() },
            ).isEmpty(),
        )
        assertTrue(catalog.calls.isEmpty(), "gated vibeShift must not touch catalog")
        assertTrue(soundAlikeCalls.isEmpty(), "gated vibeShift must not touch sound-alike")

        // Sound-alike failure is observed, not silent, and degrades to honest empty.
        val errors = mutableListOf<String>()
        val failed = vibeShift(
            api = RecordingCatalog { _, _ -> emptyList() },
            profile = emptyProfile(now),
            session = session(0.2),
            now = now,
            seed = seed,
            excludeIds = emptySet(),
            soundAlike = { _, _ -> throw IllegalStateException("boom") },
            onPoolError = { stage, _ -> errors.add(stage) },
        )
        assertTrue(failed.isEmpty())
        assertEquals(listOf("vibeShift.soundAlike"), errors)
    }

    @Test
    @DisplayName("C47: muted profile artists never enter the affinity pool; primary artist split is case-insensitive dedup")
    fun c47MutedAndPrimarySplit() = runBlocking {
        val prof = profile(
            "first artist" to 1.0,
            "second artist" to 0.8,
            "third artist" to 0.6,
        )
        prof.corrections.mutedArtists.add("second artist")
        val catalog = RecordingCatalog { _, _ -> emptyList() }
        vibeShift(
            api = catalog,
            profile = prof,
            session = session(0.2),
            now = now,
            seed = track("seed", "Seed Song", "FIRST ARTIST & Guest"),
            excludeIds = emptySet(),
        )
        // Seed primary "FIRST ARTIST" dedupes against profile "first artist".
        assertTrue(catalog.calls.isNotEmpty())
        assertTrue(catalog.calls.none { it.first.lowercase(Locale.ROOT) == "second artist" })
        assertEquals(
            1,
            catalog.calls.count { it.first.lowercase(Locale.ROOT) == "first artist" && it.second == 14 },
        )
        assertTrue(catalog.calls.none { it.first.lowercase(Locale.ROOT) == "fifth artist" })
        assertFalse(catalog.calls.any { it.first.contains("&") || it.first.contains(",") })
    }
}
