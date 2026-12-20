package com.tsf.music.core.mindbeat

import com.tsf.music.core.model.SourceSurface
import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.math.ceil

/**
 * Wave 4 L5b lock tests — C38 Daily Mixes v2 (ported from
 * `tests/fix_v521_waveC_locks.test.ts` FIX-C1 and invariant clause).
 */
class MindbeatSurfacesMixesTest {
    private val now = localTime(2025, 5, 16, 14, 0) // Mon Jun 16 2025, afternoon

    private fun track(id: String, artist: String, title: String = "Song $id"): Track = Track(
        id = id,
        title = title,
        artist = artist,
        artwork = "https://art/$id",
        duration = 210.0,
        source = TrackSource.SAAVN,
        album = "$artist Album",
        language = "hindi",
        year = 2024,
    )

    private fun slug(artist: String): String = artist.replace(" ", "-")

    private fun profileFourClusters(): TasteProfile {
        val p = emptyProfile(now)
        p.clusters = Clusters(
            artistClusters = (0 until 4).map { i ->
                ArtistCluster(
                    id = "c$i",
                    label = "Cluster $i",
                    artistIds = listOf("artist-$i-a", "artist-$i-b", "artist-$i-c"),
                )
            }.toMutableList(),
            moodCells = listOf(
                MoodCell("m1", "Evening Glow", 0.6, 0.5, emptyList()),
                MoodCell("m2", "Late Night", 0.4, 0.4, emptyList()),
            ).toMutableList(),
        )
        return p
    }

    private class FakeCatalog(
        val artistFn: suspend (String, Int) -> List<Track>,
        val searchFn: suspend (String, Int) -> List<Track> = { _, _ -> emptyList() },
    ) : CatalogApi {
        override suspend fun search(query: String, limit: Int): List<Track> = searchFn(query, limit)
        override suspend fun artistTracks(artist: String, limit: Int): List<Track> = artistFn(artist, limit)
        override suspend fun trending(limit: Int): List<Track> = emptyList()
    }

    @Test
    @DisplayName("C38: mixAxes crosses 3–6 cluster×mood axes and builds recommended mixes")
    fun c38MixAxesAndBuild() = runBlocking {
        val profile = profileFourClusters()
        val axes = mixAxes(profile)
        assertEquals(6, axes.size) // capped at MIXES_MAX (6)
        assertEquals("Cluster 0", axes[0].cluster)
        assertEquals("Evening Glow", axes[0].mood)
        assertEquals("Late Night", axes[1].mood)
        assertEquals(listOf("artist-0-a", "artist-0-b", "artist-0-c"), axes[0].clusterArtists)

        val api = FakeCatalog(
            artistFn = { artist, limit ->
                (0 until minOf(limit, 8)).map { track("core-${slug(artist)}-$it", artist) }
            },
            searchFn = { _, limit ->
                (0 until limit).map { track("fresh-$it", "fresh artist $it") }
            },
        )
        val exposures = mutableListOf<Triple<String, SourceSurface, Int>>()
        val ctx = SurfaceCtx(
            api = api,
            profile = profile,
            session = SessionBrain(now).state,
            now = now,
            onExposure = { id, surface, rank, _ -> exposures.add(Triple(id, surface, rank)) },
        )
        val mixes = buildDailyMixesV2(ctx, emptySet())
        assertTrue(mixes.size in Cadence.MIXES_MIN..Cadence.MIXES_MAX)
        for (m in mixes) {
            assertTrue(m.tracks.size >= 4, "mix ${m.id} must ship ≥4 tracks")
            assertTrue(m.clusterLabel.isNotEmpty())
            assertTrue(m.moodLabel.isNotEmpty())
            assertTrue(m.subtitle.contains("${m.moodLabel} · ${m.tracks.size} songs"))
            assertTrue(m.id.startsWith("mix-"))
            for (t in m.tracks) {
                assertTrue(t.isRecommended)
                assertFalse(t.reason.isNullOrEmpty())
                assertFalse(t.reasonCode.isNullOrEmpty())
            }
        }
        // Every served pick emits a 1-based DAILY_MIX exposure.
        val served = mixes.flatMap { it.tracks }
        assertEquals(served.size, exposures.size)
        for (e in exposures) assertEquals(SourceSurface.DAILY_MIX, e.second)
        var lastRank = 0
        for (e in exposures) {
            if (e.third == 1) lastRank = 0
            assertTrue(e.third > lastRank)
            lastRank = e.third
        }
    }

    @Test
    @DisplayName("C38: 60/25/15 lanes, ≥6 pool rows, and ≤30% yesterday repeat hold")
    fun c38LaneSplitAndRepeatCap() = runBlocking {
        val coreArtists = listOf("core-a", "core-b", "core-c")
        val bridgeArtists = listOf("bridge-a", "bridge-b", "bridge-c")
        val profile = emptyProfile(now)
        profile.clusters = Clusters(
            artistClusters = mutableListOf(
                ArtistCluster("c1", "Core Cluster", coreArtists),
            ),
            moodCells = mutableListOf(MoodCell("m1", "Evening Glow", 0.6, 0.5, emptyList())),
        )
        profile.coplayArtists["core-a"] = linkedMapOf("bridge-a" to 5.0, "bridge-b" to 4.0)
        profile.coplayArtists["core-b"] = linkedMapOf("bridge-c" to 5.0)
        coreArtists.forEach { a ->
            profile.artists[a] = AffinityEntry(w = 2.0, lastEventTs = now, evidenceCount = 4)
        }

        fun catalogFor(coreRows: Int, bridgeRows: Int, freshRows: Int): FakeCatalog = FakeCatalog(
            artistFn = { artist, _ ->
                when {
                    artist in coreArtists -> (0 until coreRows).map { track("core-${slug(artist)}-$it", artist) }
                    artist in bridgeArtists -> (0 until bridgeRows).map { track("bridge-${slug(artist)}-$it", artist) }
                    else -> emptyList()
                }
            },
            searchFn = { _, limit ->
                (0 until minOf(freshRows, limit)).map { track("fresh-$it", "fresh artist $it") }
            },
        )

        val ctx = SurfaceCtx(
            api = catalogFor(2, 1, 3),
            profile = profile,
            session = SessionBrain(now).state,
            now = now,
        )
        val mixes = buildDailyMixesV2(ctx, emptySet())
        assertEquals(1, mixes.size)
        val tracks = mixes[0].tracks
        assertEquals(10, tracks.size)
        // Core 60% (6) → bridge 25% (3) → remaining fresh (1).
        assertTrue(tracks.take(6).all { it.id.startsWith("core-") }, "first 60% must be affinity core")
        assertTrue(tracks.subList(6, 9).all { it.id.startsWith("bridge-") }, "next 25% must be co-play bridge")
        assertTrue(tracks.last().id.startsWith("fresh-"), "fresh fills the reserved tail")
        assertEquals(6, tracks.count { it.id.startsWith("core-") })
        assertEquals(3, tracks.count { it.id.startsWith("bridge-") })
        assertEquals(1, tracks.count { it.id.startsWith("fresh-") })

        // Yesterday-repeat cap: 6 of the 10 pool rows were served yesterday.
        val yesterday = (coreArtists.flatMap { a -> (0 until 2).map { "core-${slug(a)}-$it" } }).toSet()
        val capped = buildDailyMixesV2(ctx, yesterday)
        assertTrue(capped.isNotEmpty())
        for (m in capped) {
            val repeated = m.tracks.count { it.id in yesterday }
            assertTrue(repeated <= ceil(m.tracks.size * Cadence.MIX_MAX_REPEAT_FROM_YESTERDAY).toInt())
            assertEquals(3, repeated)
        }
        // Maximal stress: every row was served yesterday → honest empty, never a breach.
        val allYesterday = (coreArtists.flatMap { a -> (0 until 2).map { "core-${slug(a)}-$it" } } +
            bridgeArtists.flatMap { a -> listOf("bridge-${slug(a)}-0") } +
            (0 until 3).map { "fresh-$it" }).toSet()
        val poisoned = buildDailyMixesV2(ctx, allYesterday)
        for (m in poisoned) {
            assertTrue(m.tracks.count { it.id in allYesterday } <= ceil(m.tracks.size * 0.3).toInt())
        }
        assertTrue(poisoned.isEmpty(), "closed fixture with no unheard rows must refuse to build")

        // Below 6 pool rows → no mix (≥6 pool rows rule).
        val thin = SurfaceCtx(
            api = catalogFor(1, 0, 2), // 3 core + 2 fresh = 5 rows
            profile = profile,
            session = SessionBrain(now).state,
            now = now,
        )
        assertTrue(buildDailyMixesV2(thin, emptySet()).isEmpty())
    }

    @Test
    @DisplayName("C38: nightly/every-3rd-session cadence and byte-identical same-day cache")
    fun c38RefreshCadenceAndCache() = runBlocking {
        val last = localTime(2025, 5, 10, 12, 0)
        assertFalse(shouldRefreshMixes(last, 0, localTime(2025, 5, 10, 23, 0)))
        assertFalse(shouldRefreshMixes(last, 2, localTime(2025, 5, 10, 23, 0)))
        assertTrue(shouldRefreshMixes(last, 3, localTime(2025, 5, 10, 23, 0)))
        assertTrue(shouldRefreshMixes(last, 0, localTime(2025, 5, 11, 0, 1)))

        var clock = localTime(2025, 5, 16, 14, 0)
        val cache = DailyMixesCache { clock }
        val built = mutableListOf<Int>()
        val sample = listOf(
            DailyMixV2(
                id = "mix-cached",
                title = "Cached Mix",
                subtitle = "Evening Glow · 4 songs",
                artwork = "art",
                tracks = emptyList(),
                clusterLabel = "Cached",
                moodLabel = "Evening Glow",
            ),
        )
        val build: suspend (Set<String>) -> List<DailyMixV2> = { prev ->
            built.add(prev.size)
            sample
        }
        val first = cache.getOrBuild(0, build = build)
        val second = cache.getOrBuild(2, build = build)
        assertSame(first, second) // byte-identical cached day
        assertEquals(listOf(0), built)

        // Every third session forces a rebuild; the previous mix ids become anchors.
        val third = cache.getOrBuild(3, build = build)
        assertSame(first, third)
        assertEquals(listOf(0, 0), built)

        // Midnight invalidates the cache even at zero sessions.
        clock = localTime(2025, 5, 17, 0, 1)
        cache.getOrBuild(0, build = build)
        assertEquals(3, built.size)
        assertNotNull(cache.peek())
        cache.clear()
        assertNull(cache.peek())
    }
}
