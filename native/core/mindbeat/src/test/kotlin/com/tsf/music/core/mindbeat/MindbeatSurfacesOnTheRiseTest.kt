package com.tsf.music.core.mindbeat

import com.tsf.music.core.model.ListenGrade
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

/**
 * Wave 4 L5b lock tests — C40 On the Rise seed-of-seed chains (ported from
 * `tests/fix_v521_waveC_locks.test.ts` FIX-C1 and invariant clause).
 */
class MindbeatSurfacesOnTheRiseTest {
    private val now = localTime(2025, 5, 16, 14, 0) // Mon Jun 16 2025, afternoon
    private val dayMs = 86_400_000L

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

    private fun listen(trackId: String, artist: String, startedTs: Long): ListenRecord = ListenRecord(
        trackId = trackId,
        artist = artist,
        energy = 0.5,
        valence = 0.5,
        sessionId = "s-live",
        surface = SourceSurface.USER_QUEUE,
        startedTs = startedTs,
        listenedMs = 210_000.0,
        durationMs = 210_000.0,
        completionRatio = 1.0,
        grade = ListenGrade.COMPLETED,
        wasRecommended = false,
        explorationSlot = false,
    )

    private class FakeCatalog(
        val artistFn: suspend (String, Int) -> List<Track>,
    ) : CatalogApi {
        val calls = mutableListOf<Pair<String, Int>>()
        override suspend fun search(query: String, limit: Int): List<Track> = emptyList()
        override suspend fun artistTracks(artist: String, limit: Int): List<Track> {
            calls.add(artist to limit)
            return artistFn(artist, limit)
        }
        override suspend fun trending(limit: Int): List<Track> = emptyList()
    }

    private fun ringProfile(): TasteProfile {
        val p = emptyProfile(now)
        val weights = listOf(
            "seed-one" to 5.0,
            "seed-two" to 4.0,
            "seed-three" to 3.0,
            "seed-four" to 2.0,
            "seed-five" to 1.0,
        )
        for ((a, w) in weights) {
            p.artists[a] = AffinityEntry(w = w, lastEventTs = now, evidenceCount = 4)
        }
        p.exploration.epsilon = 0.1
        p.coplayArtists["seed-one"] = linkedMapOf(
            "n1" to 0.5,
            "n2" to 0.4,
            "n3" to 0.3,
            "n4" to 0.1,
        )
        p.coplayArtists["seed-two"] = linkedMapOf(
            "seed-one" to 0.9,
            "n7" to 0.5,
            "n5" to 0.2,
            "n6" to 0.02,
        )
        p.coplayArtists["seed-three"] = linkedMapOf(
            "n11" to 0.1,
            "n10" to 0.03,
            "n8" to 0.02,
        )
        p.coplayArtists["seed-four"] = linkedMapOf(
            "n12" to 0.3,
            "n13" to 0.2,
            "n14" to 0.1,
        )
        p.coplayArtists["seed-five"] = linkedMapOf("n15" to 0.9)
        return p
    }

    private fun ringCatalog(perArtist: Int = 4): FakeCatalog = FakeCatalog { artist, _ ->
        (0 until perArtist).map { track("$artist-t$it", artist) }
    }

    @Test
    @DisplayName("C40: On the Rise walks top-4 × top-3 coplay rings, excludes top/recent, prints viaArtist")
    fun c40RingsAndChains() = runBlocking {
        val profile = ringProfile()
        val catalog = ringCatalog(4)
        val listens = listOf(
            listen("n1-t1", "n1", now - 30 * dayMs),
            listen("n1-t0", "n1", now - 60_000L),
        )
        val exposures = mutableListOf<Triple<String, SourceSurface, Int>>()
        val ctx = SurfaceCtx(
            api = catalog,
            profile = profile,
            session = SessionBrain(now).state,
            now = now,
            listens = listens,
            onExposure = { id, surface, rank, _ -> exposures.add(Triple(id, surface, rank)) },
        )
        val card = buildOnTheRise(ctx, 25)
        assertNotNull(card)
        val c = card!!
        // Exactly the first ≤6 rings (top-3 neighbors of top-4 anchors, w>0.02, top excluded).
        assertEquals(
            listOf(
                "n1" to 8,
                "n2" to 8,
                "n3" to 8,
                "n7" to 8,
                "n5" to 8,
                "n11" to 8,
            ),
            catalog.calls.toList(),
        )
        assertTrue(c.tracks.size >= 5)
        assertFalse(c.tracks.any { it.id == "n1-t0" }) // recent play filtered out
        assertFalse(c.tracks.any { it.artist in setOf("seed-one", "seed-two", "seed-three", "seed-four", "seed-five") })

        val viaByArtist = mapOf(
            "n1" to "Seed-One",
            "n2" to "Seed-One",
            "n3" to "Seed-One",
            "n7" to "Seed-Two",
            "n5" to "Seed-Two",
            "n11" to "Seed-Three",
        )
        for (p in c.tracks) {
            assertEquals(viaByArtist[p.artist], p.viaArtist)
            assertEquals("NEIGHBOR", p.reasonCode)
            assertTrue(p.exploration)
            assertTrue(p.reason == reasonLine(com.tsf.music.core.model.ReasonCode.NEIGHBOR, p.viaArtist))
            assertTrue(p.reason?.contains(p.viaArtist) == true)
        }
        assertEquals("On the Rise", c.title)
        assertEquals("New finds from around Seed-One · fresh every week", c.subtitle)
        assertEquals("on-the-rise-${Math.floorDiv(now, 7 * dayMs)}", c.id)

        assertEquals(c.tracks.size, exposures.size)
        c.tracks.forEachIndexed { i, p ->
            assertEquals(p.id, exposures[i].first)
            assertEquals(SourceSurface.ON_THE_RISE, exposures[i].second)
            assertEquals(i + 1, exposures[i].third)
        }
    }

    @Test
    @DisplayName("C40: cold profile, missing edges, thin pool and <5 picks return honest null")
    fun c40HonestNulls() = runBlocking {
        val coldCatalog = ringCatalog()
        assertNull(
            buildOnTheRise(
                SurfaceCtx(
                    api = coldCatalog,
                    profile = emptyProfile(now),
                    session = SessionBrain(now).state,
                    now = now,
                ),
            ),
        )
        assertTrue(coldCatalog.calls.isEmpty())

        val noEdges = ringProfile().apply { coplayArtists.clear() }
        val noEdgeCatalog = ringCatalog()
        assertNull(
            buildOnTheRise(
                SurfaceCtx(
                    api = noEdgeCatalog,
                    profile = noEdges,
                    session = SessionBrain(now).state,
                    now = now,
                ),
            ),
        )
        assertTrue(noEdgeCatalog.calls.isEmpty())

        // Thin catalog: 6 rings × 4 rows, but fewer than 5 picks requested.
        val ctx = SurfaceCtx(
            api = ringCatalog(1),
            profile = ringProfile(),
            session = SessionBrain(now).state,
            now = now,
        )
        assertNull(buildOnTheRise(ctx, 4))

        // Explicit thin pool guard: single ring with only 4 never-played rows.
        val thinProfile = ringProfile().apply {
            coplayArtists.clear()
            coplayArtists["seed-one"] = linkedMapOf("only-neighbor" to 0.5)
        }
        val thinCatalog = FakeCatalog { artist, _ ->
            if (artist == "only-neighbor") (0 until 4).map { track("thin-$it", artist) } else emptyList()
        }
        assertNull(
            buildOnTheRise(
                SurfaceCtx(
                    api = thinCatalog,
                    profile = thinProfile,
                    session = SessionBrain(now).state,
                    now = now,
                ),
            ),
        )
    }

    @Test
    @DisplayName("C40: seven-day cache reuses the card and rebuilds after the TTL")
    fun c40SevenDayCache() = runBlocking {
        var clock = localTime(2025, 5, 16, 14, 0)
        val cache = OnTheRiseCache { clock }
        var builds = 0
        val sample = OnTheRiseCard(
            id = "on-the-rise-1",
            title = "On the Rise",
            subtitle = "New finds from around Seed-One · fresh every week",
            tracks = listOf(RisePick(track("a", "n1"), "Seed-One")),
        )
        val build: suspend () -> OnTheRiseCard? = {
            builds += 1
            sample
        }
        val first = cache.getOrBuild(build = build)
        clock += 6 * dayMs
        val second = cache.getOrBuild(build = build)
        assertSame(first, second)
        assertEquals(1, builds)

        clock += 1 * dayMs // exactly 7 days → stale
        cache.getOrBuild(build = build)
        assertEquals(2, builds)

        cache.getOrBuild(force = true, build = { throw IllegalStateException("offline") })
        assertSame(sample, cache.peek()?.card)
        cache.clear()
        assertNull(cache.peek())
    }
}
