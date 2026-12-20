package com.tsf.music.core.mindbeat

import com.tsf.music.core.model.ListenGrade
import com.tsf.music.core.model.SafetyFilter
import com.tsf.music.core.model.SourceSurface
import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.time.Instant
import kotlin.math.ceil

/**
 * Wave 4 L5b lock tests — C41 THE WEEKLY CRATE (ported from
 * `tests/ai/weekly_locks.test.ts` W6b and invariant clause).
 */
class MindbeatSurfacesWeeklyTest {
    // 2026-10-03 is a Saturday inside ISO week 40 (Mon Sep 28 – Sun Oct 4).
    private val now = utc("2026-10-03T12:00:00Z")
    private val dayMs = 86_400_000L

    private fun utc(iso: String): Long = Instant.parse(iso).toEpochMilli()

    private val anchors = listOf(
        "arijit singh", "shreya ghoshal", "pritam",
        "diljit dosanjh", "ap dhillon", "guru randhawa",
    )
    private val neighbors = listOf(
        "jubin nautiyal", "kailash kher", "kishore kumar",
        "karan aujla", "the weeknd", "drake",
    )

    private fun track(
        id: String,
        artist: String,
        extra: Track.() -> Track = { this },
    ): Track = Track(
        id = id,
        title = "Crate Item $id",
        artist = artist,
        album = "$artist Album",
        artwork = "",
        duration = 200.0,
        source = TrackSource.SAAVN,
        language = "hindi",
    ).extra()

    private fun listenOf(track: Track, ts: Long): ListenRecord = ListenRecord(
        trackId = track.id,
        artist = track.artist,
        title = track.title,
        language = track.language,
        energy = 0.5,
        valence = 0.5,
        sessionId = "s-fix",
        surface = SourceSurface.USER_QUEUE,
        startedTs = ts,
        listenedMs = 120_000.0,
        durationMs = 200_000.0,
        completionRatio = 0.6,
        grade = ListenGrade.COMPLETED,
        wasRecommended = false,
        explorationSlot = false,
    )

    private fun crateProfile(): TasteProfile {
        val p = emptyProfile(now)
        p.clusters = Clusters(
            artistClusters = mutableListOf(
                ArtistCluster(
                    id = "c1",
                    label = "Arijit Singh",
                    artistIds = listOf("arijit singh", "shreya ghoshal", "pritam"),
                ),
                ArtistCluster(
                    id = "c2",
                    label = "Diljit Dosanjh",
                    artistIds = listOf("diljit dosanjh", "ap dhillon", "guru randhawa"),
                ),
            ),
            moodCells = mutableListOf(
                MoodCell("m1", "Evening Glow", 0.6, 0.5, emptyList()),
            ),
        )
        p.coplayArtists = linkedMapOf(
            "arijit singh" to linkedMapOf("jubin nautiyal" to 5.0, "kailash kher" to 4.0),
            "diljit dosanjh" to linkedMapOf("karan aujla" to 5.0, "drake" to 4.0),
        )
        return p
    }

    private class FakeCatalog(
        val artistFn: suspend (String, Int) -> List<Track>,
        val searchFn: suspend (String, Int) -> List<Track> = { _, _ -> emptyList() },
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

    private fun crateApi(
        perArtist: Int = 10,
        artistOverride: (suspend (String, Int) -> List<Track>)? = null,
    ): FakeCatalog = FakeCatalog(
        artistFn = { artist, limit ->
            if (artistOverride != null) {
                artistOverride(artist, limit)
            } else if ((anchors + neighbors).contains(artist.lowercase())) {
                val slug = artist.replace(Regex("\\s+"), "-")
                (0 until minOf(perArtist, limit)).map { track("crate-$slug-$it", artist) }
            } else {
                emptyList()
            }
        },
        searchFn = { q, limit ->
            val lower = q.lowercase()
            if (anchors.any { lower.contains(it.substringBefore(" ")) }) {
                (0 until minOf(12, limit)).map { track("fresh-${q.take(4)}-$it", "fresh artist $it") }
            } else {
                emptyList()
            }
        },
    )

    private fun crateCtx(
        api: CatalogApi = crateApi(),
        profile: TasteProfile = crateProfile(),
        listens: List<ListenRecord> = emptyList(),
        onExposure: ((String, SourceSurface, Int, Boolean) -> Unit)? = null,
    ): SurfaceCtx = SurfaceCtx(
        api = api,
        profile = profile,
        session = SessionBrain(now).state,
        now = now,
        listens = listens,
        onExposure = onExposure,
    )

    @Test
    @DisplayName("C41: ISO week math is Monday-based, locks year-edge W53 and labels the Monday")
    fun c41IsoWeekMath() {
        // Same week across Mon/Sat/Sun.
        assertEquals("2026-W40", weekKeyOf(utc("2026-09-28T00:00:00Z")))
        assertEquals("2026-W40", weekKeyOf(utc("2026-10-03T23:00:00Z")))
        assertEquals("2026-W40", weekKeyOf(utc("2026-10-04T22:00:00Z")))
        // Monday rollover opens a new week.
        assertEquals("2026-W41", weekKeyOf(utc("2026-10-05T06:00:00Z")))
        // Year edge: Jan 1 2027 (Fri) belongs to the week whose Thursday is
        // Dec 31 2026 → both sit in 2026-W53; 2027's first Thursday is W01.
        assertEquals("2026-W53", weekKeyOf(utc("2026-12-31T12:00:00Z")))
        assertEquals("2026-W53", weekKeyOf(utc("2027-01-01T12:00:00Z")))
        assertEquals("2027-W01", weekKeyOf(utc("2027-01-07T12:00:00Z")))

        // weekMonday(NOW) = Mon Sep 28 2026 00:00 UTC.
        assertEquals(utc("2026-09-28T00:00:00Z"), weekMonday(now))
        assertEquals("Week of Sep 28", weekLabel(now))
    }

    @Test
    @DisplayName("C41: weekly crate is a 20–30 edition with week identity, reserved discovery lane and honest reasons")
    fun c41HappyPathAndReservedDiscovery() = runBlocking {
        val exposures = mutableListOf<Pair<String, SourceSurface>>()
        val catalog = crateApi()
        val crate = buildWeeklyCrate(
            crateCtx(
                api = catalog,
                onExposure = { id, surface, _, _ -> exposures.add(id to surface) },
            ),
            emptySet(),
        )
        assertNotNull(crate)
        val c = crate!!
        assertTrue(c.tracks.size in 20..30, "edition must ship 20–30 tracks, got ${c.tracks.size}")
        assertEquals("2026-W40", c.weekKey)
        assertEquals("weekly-crate-2026-w40", c.id)
        assertEquals("The Weekly Crate", c.title)
        assertTrue(c.subtitle.contains("Week of Sep 28"))
        assertTrue(c.subtitle.contains("${c.tracks.size} tracks"))
        assertEquals("", c.artwork)
        for (t in c.tracks) {
            assertTrue(t.isRecommended)
            assertTrue((t.reason?.length ?: 0) > 4, "honest reason on every row")
            assertTrue(t.reasonCode?.isNotEmpty() == true)
        }
        // Every served pick reports a weekly_crate exposure.
        assertEquals(c.tracks.size, exposures.size)
        assertTrue(exposures.all { it.second == SourceSurface.WEEKLY_CRATE })
        assertEquals(c.tracks.map { it.id }, exposures.map { it.first })

        // Reads match TS surface limits: anchors' catalogs at 10, co-play at 8,
        // search at 12, and only anchors.take(2) feed neighbor/search pools.
        assertTrue(catalog.calls.any { it == "artist|arijit singh|10" })
        assertTrue(catalog.calls.any { it == "artist|jubin nautiyal|8" })
        assertTrue(catalog.calls.any { it == "search|arijit singh songs|12" })
        assertFalse(catalog.calls.any { it == "search|pritam songs|12" })

        // Reserved discovery lane: discovery picks are not leftovers.
        val fresh = c.tracks.count { it.id.startsWith("fresh-") }
        assertTrue(fresh >= 5, "reserved discovery lane must hold ≥5 fresh picks, got $fresh")
    }

    @Test
    @DisplayName("C41: ≤30% of last week's edition can return and unheard excludes 90-day listens")
    fun c41PrevWeekCapAndUnheard90d() = runBlocking {
        // Poison the pool: EVERY id the fixture API can serve belongs to last week.
        val allIds = mutableSetOf<String>()
        for (a in anchors + neighbors) {
            for (i in 0 until 10) allIds.add("crate-${a.replace(Regex("\\s+"), "-")}-$i")
        }
        for (a in anchors) {
            for (i in 0 until 12) allIds.add("fresh-${a.take(4)}-$i")
        }
        val capped = buildWeeklyCrate(crateCtx(), allIds)
        assertNotNull(capped)
        val repeated = capped!!.tracks.count { it.id in allIds }
        assertTrue(repeated <= ceil(30 * Cadence.WEEKLY_MAX_PREV_REPEAT).toInt())
        assertEquals(ceil(30 * Cadence.WEEKLY_MAX_PREV_REPEAT).toInt(), repeated)

        // Heard 30 days ago = NOT unheard, even though outside the 7d serve window.
        val heard = track("fresh-arij-0", "fresh artist 0")
        val listens = listOf(listenOf(heard, now - 30 * dayMs))
        val crate = buildWeeklyCrate(crateCtx(listens = listens), emptySet())
        assertNotNull(crate)
        assertFalse(crate!!.tracks.any { it.id == "fresh-arij-0" })
    }

    @Test
    @DisplayName("C41: unknown artists sort first in discovery and the safety filter holds across every lane")
    fun c41DiscoverySortAndSafetyFilter() = runBlocking {
        val knownTrack = track("known-1", "Known Artist")
        val unknownEnglish = track("new-en", "New Artist").copy(language = "english")
        val unknownHindi = track("new-hi", "Another New").copy(language = "hindi")
        val sorted = sortUnheardForDiscovery(
            listOf(knownTrack, unknownEnglish, unknownHindi),
            knownArtists = setOf("known artist"),
            topLang = "hindi",
        )
        assertEquals(listOf("new-hi", "new-en", "known-1"), sorted.map { it.id })

        // Poison the catalog: explicit track in the CORE pool.
        val poison = track("crate-arijit-singh-0", "arijit singh").copy(
            title = "Explicit Banger",
            explicit = true,
        )
        val baseApi = crateApi()
        val poisonedApi = crateApi(
            artistOverride = { artist, limit ->
                val base = baseApi.artistTracks(artist, limit)
                if (artist.lowercase() == "arijit singh") listOf(poison) + base.drop(1) else base
            },
        )
        val crate = buildWeeklyCrate(crateCtx(api = poisonedApi), emptySet())
        assertNotNull(crate)
        for (t in crate!!.tracks) {
            assertFalse(t.explicit, "explicit flag must never ship in the crate")
            assertFalse(SafetyFilter.hasBlockedTerm(t.title))
            assertFalse(SafetyFilter.hasBlockedTerm(t.artist))
        }
        assertFalse(crate.tracks.any { it.id == poison.id })
    }

    @Test
    @DisplayName("C41: cold profile and thin catalog return honest null (no filler crate)")
    fun c41ColdAndThinNulls() = runBlocking {
        assertNull(buildWeeklyCrate(crateCtx(profile = emptyProfile(now)), emptySet()))

        val emptyApi = FakeCatalog(artistFn = { _, _ -> emptyList() })
        assertNull(buildWeeklyCrate(crateCtx(api = emptyApi), emptySet()))
    }
}
