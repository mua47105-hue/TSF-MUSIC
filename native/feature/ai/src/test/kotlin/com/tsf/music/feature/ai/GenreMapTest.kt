package com.tsf.music.feature.ai

import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.math.hypot

/**
 * F26 locks — exact port of `tests/wave5_genre_locks.test.ts`:
 * deterministic seeded map, literal radii bands, measured separation,
 * mulberry32 sequence, affine view transform, tap classification and
 * the cached negative art probe.
 */
class GenreMapTest {

    @Test
    @DisplayName("F26: same genres + same seed produce the identical map bubble for bubble")
    fun mapIsDeterministic() {
        val a = genreMapLayout(null, 1994)
        val b = genreMapLayout(null, 1994)
        assertEquals(26, a.size)
        assertEquals(26, GENRE_PRIORS.size)
        for ((genre, bubble) in a) {
            val twin = b.getValue(genre)
            assertEquals(bubble.x, twin.x, 0.0)
            assertEquals(bubble.y, twin.y, 0.0)
            assertEquals(bubble.radius, twin.radius, 0.0)
        }
    }

    @Test
    @DisplayName("F26: a different seed moves the map (the seed is load-bearing)")
    fun differentSeedMovesMap() {
        val a = genreMapLayout(null, 1994)
        val b = genreMapLayout(null, 777)
        val moved = GENRE_PRIORS.keys.any { g ->
            a.getValue(g).x != b.getValue(g).x || a.getValue(g).y != b.getValue(g).y
        }
        assertTrue(moved)
    }

    @Test
    @DisplayName("F26: explicit subset places exactly those bubbles and uses the neutral prior")
    fun explicitSubsetAndNeutralPrior() {
        val map = genreMapLayout(listOf("metal", "not-a-genre"), 5)
        assertEquals(2, map.size)
        assertEquals(48.0 + 52.0 * 0.9, map.getValue("metal").radius, 1e-9)
        assertEquals(48.0 + 52.0 * 0.5, map.getValue("not-a-genre").radius, 1e-9)
        assertEquals(0.5, map.getValue("not-a-genre").energy, 1e-9)
        assertEquals(0.5, map.getValue("not-a-genre").valence, 1e-9)
    }

    @Test
    @DisplayName("F26: every bubble sits inside the map and relaxation leaves positive clearance")
    fun wallsAndSeparation() {
        val map = genreMapLayout(null, 1994)
        for (b in map.values) {
            assertTrue(b.x >= b.radius)
            assertTrue(b.x <= GenreExplorerSpec.SPACE - b.radius)
            assertTrue(b.y >= b.radius)
            assertTrue(b.y <= GenreExplorerSpec.SPACE - b.radius)
        }
        val bubbles = map.values.toList()
        var worst = Double.POSITIVE_INFINITY
        for (i in bubbles.indices) {
            for (j in i + 1 until bubbles.size) {
                val a = bubbles[i]
                val b = bubbles[j]
                val dist = hypot(a.x - b.x, a.y - b.y)
                worst = minOf(worst, dist - (a.radius + b.radius))
            }
        }
        assertTrue(worst > 0.0, "worst clearance was $worst")
    }

    @Test
    @DisplayName("F26: radii follow the energy prior literal bands")
    fun radiiFollowEnergyPrior() {
        val map = genreMapLayout(null, 1994)
        assertEquals(94.8, map.getValue("metal").radius, 1e-9)
        assertEquals(76.6, map.getValue("bollywood").radius, 1e-9)
        assertEquals(54.24, map.getValue("sleep").radius, 1e-9)
        assertTrue(map.getValue("metal").radius > map.getValue("bollywood").radius)
        assertTrue(map.getValue("bollywood").radius > map.getValue("sleep").radius)
    }

    @Test
    @DisplayName("F26: mulberry32 is a literal reproducible sequence")
    fun mulberry32Sequence() {
        val rand = mulberry32(1)
        assertEquals(0.6270739405881613, rand(), 1e-15)
        assertEquals(0.002735721180215478, rand(), 1e-15)
        assertEquals(0.5274470399599522, rand(), 1e-15)
    }

    @Test
    @DisplayName("F26: mapToScreen is the documented affine math")
    fun mapToScreenAffineMath() {
        val bubble = GenreBubble("x", x = 500.0, y = 400.0, radius = 95.0, energy = 0.5, valence = 0.5)
        val at = mapToScreen(bubble, 1.0, 0.0, 0.0, 340.0)
        assertEquals(95.0 * 2.0 * 0.34, at.size, 1e-9)
        assertEquals((500.0 - 95.0) * 0.34, at.left, 1e-9)
        assertEquals((400.0 - 95.0) * 0.34, at.top, 1e-9)
        val zoomed = mapToScreen(bubble, 2.0, 10.0, -20.0, 340.0)
        assertEquals(95.0 * 2.0 * 0.68, zoomed.size, 1e-9)
        assertEquals((500.0 - 95.0) * 0.68 + 10.0, zoomed.left, 1e-9)
        assertEquals((400.0 - 95.0) * 0.68 - 20.0, zoomed.top, 1e-9)
    }

    @Test
    @DisplayName("F26: tap classification uses both double thresholds and hit-testing uses the same transform")
    fun tapClassificationAndHitTest() {
        assertTrue(isTap(6.0, 500L))
        assertFalse(isTap(6.01, 100L))
        assertFalse(isTap(1.0, 501L))
        val map = genreMapLayout(listOf("bollywood"), 1994)
        val bubble = map.getValue("bollywood")
        val screen = mapToScreen(bubble, 1.0, 0.0, 0.0, 340.0)
        val cx = screen.left + screen.size / 2.0
        val cy = screen.top + screen.size / 2.0
        assertEquals(bubble, hitTestGenreBubble(map, cx, cy, 1.0, 0.0, 0.0, 340.0))
        assertNull(hitTestGenreBubble(map, cx + screen.size, cy + screen.size, 1.0, 0.0, 0.0, 340.0))
        val (px, py) = clampPan(999.0, -999.0)
        assertEquals(260.0, px, 0.0)
        assertEquals(-260.0, py, 0.0)
    }

    @Test
    @DisplayName("F26: genre art cache records misses as truth and never re-probes")
    fun artCacheNegativeCaching() {
        val cache = mutableMapOf<String, String>()
        val first = cachedGenreArt(cache, "metal")
        assertEquals("", first.uri)
        assertTrue(first.needsProbe)
        storeGenreArt(cache, "metal", null)
        val second = cachedGenreArt(cache, "metal")
        assertFalse(second.needsProbe)
        assertEquals("", second.uri)
        storeGenreArt(cache, "bollywood", "https://example.test/art.jpg")
        assertEquals("https://example.test/art.jpg", cachedGenreArt(cache, "bollywood").uri)
        assertNotNull(cache["metal"])
    }

    @Test
    @DisplayName("F26: genre explorer constants pin the shipped literal table")
    fun constantsAreLiteral() {
        assertEquals(1000.0, GenreExplorerSpec.SPACE, 0.0)
        assertEquals(340.0, GenreExplorerSpec.VIEWPORT, 0.0)
        assertEquals(1994, GenreExplorerSpec.MAP_SEED)
        assertEquals(0.6, GenreExplorerSpec.MIN_ZOOM, 0.0)
        assertEquals(3.0, GenreExplorerSpec.MAX_ZOOM, 0.0)
        assertEquals(0.15, GenreExplorerSpec.PAN_DAMPING, 0.0)
        assertEquals(260.0, GenreExplorerSpec.PAN_CLAMP_PX, 0.0)
        assertEquals(6.0, GenreExplorerSpec.TAP_SLOP_PX, 0.0)
        assertEquals(500L, GenreExplorerSpec.TAP_MAX_MS)
        assertEquals(48.0, GenreExplorerSpec.MIN_RADIUS, 0.0)
        assertEquals(100.0, GenreExplorerSpec.MAX_RADIUS, 0.0)
        assertEquals(40, GenreExplorerSpec.RELAX_PASSES)
        assertEquals(12.0, GenreExplorerSpec.RELAX_GAP, 0.0)
        assertEquals(16, GenreExplorerSpec.ROWS_PER_GENRE)
        assertEquals(44.0, GenreExplorerSpec.ART_MIN_SIZE, 0.0)
        assertEquals(7919, GenreExplorerSpec.ART_PROBE_SEED)
        assertEquals(3, GenreExplorerSpec.ART_PROBE_ROWS_MIN)
        assertEquals(2, GenreExplorerSpec.ART_PROBE_ROWS_JITTER)
        assertEquals(0.55, GenreExplorerSpec.BUBBLE_OPACITY_BASE, 0.0)
        assertEquals(0.4, GenreExplorerSpec.BUBBLE_OPACITY_SPAN, 0.0)
        assertEquals("Genre Explorer", GenreExplorerSpec.MAP_HEADER)
        assertEquals("DRAG TO PAN · PINCH TO ZOOM · TAP A BUBBLE TO PLAY", GenreExplorerSpec.MAP_HINT)
        assertEquals(
            "SAME SEED, SAME MAP — THE TAXONOMY IS THE APP\u2019S GENRE TRUTH (GENRE PRIORS)",
            GenreExplorerSpec.MAP_FOOT,
        )
        assertEquals("THE MAP IS QUIET RIGHT NOW — TRY AGAIN", GenreExplorerSpec.MAP_QUIET)
    }

    @Test
    @DisplayName("F26: the map viewport is a fixed 340 square at every width")
    fun fixedViewport() {
        assertEquals(340.0, genreViewportFor(320.0), 0.0)
        assertEquals(340.0, genreViewportFor(340.0), 0.0)
        assertEquals(340.0, genreViewportFor(412.0), 0.0)
        assertEquals(340.0, genreViewportFor(800.0), 0.0)
        assertEquals(340.0, genreViewportFor(1200.0), 0.0)
        assertEquals(340.0, genreViewportFor(Double.NaN), 0.0)
        assertEquals(340.0, genreViewportFor(Double.POSITIVE_INFINITY), 0.0)
        assertEquals(340.0, GenreExplorerSpec.VIEWPORT, 0.0)
    }

    @Test
    @DisplayName("F26: bubble opacity is the literal 0.55 + energy * 0.4 formula")
    fun bubbleOpacityFormula() {
        assertEquals(0.55f, genreBubbleOpacity(0.0), 1e-6f)
        assertEquals(0.75f, genreBubbleOpacity(0.5), 1e-6f)
        assertEquals(0.95f, genreBubbleOpacity(1.0), 1e-6f)
        assertEquals(0.55f + 0.12f * 0.4f, genreBubbleOpacity(0.12), 1e-6f)
        assertEquals(0.55f + 0.9f * 0.4f, genreBubbleOpacity(0.9), 1e-6f)
        assertEquals(0.55f + 0.9f * 0.4f, genreBubbleOpacity(mapBubbleEnergy("metal")), 1e-6f)
    }

    private fun mapBubbleEnergy(genre: String): Double =
        genreMapLayout(null, GenreExplorerSpec.MAP_SEED).getValue(genre).energy

    @Test
    @DisplayName("F26: art probe seed and row count are deterministic per genre")
    fun artProbeDeterministic() {
        assertEquals(9 * 7919, genreProbeSeed("bollywood"))
        assertEquals(5 * 7919, genreProbeSeed("metal"))
        assertEquals(7 * 7919, genreProbeSeed("hip-hop"))
        assertEquals(4, genreProbeRowCount("bollywood"))
        assertEquals(3, genreProbeRowCount("metal"))
        assertEquals(3, genreProbeRowCount("sleep"))
        assertEquals(4, genreProbeRowCount("hip-hop"))
        for ((genre, _) in GENRE_PRIORS) {
            val count = genreProbeRowCount(genre)
            assertTrue(count in 3..4, "probe rows for $genre out of range: $count")
            assertEquals(count, genreProbeRowCount(genre))
        }
    }

    @Test
    @DisplayName("F26: genre tap outcomes map to the exact honest copy")
    fun genrePlayToastCopy() {
        assertEquals(
            "BOLLYWOOD · 12 SONGS",
            genrePlayToast(GenrePlayOutcome.Queued("bollywood", 12)),
        )
        assertEquals(
            "NO METAL ROWS IN THE CATALOG YET",
            genrePlayToast(GenrePlayOutcome.NoRows("metal")),
        )
        assertEquals(
            "COULD NOT START SLEEP — NOTHING RESOLVED",
            genrePlayToast(GenrePlayOutcome.QueueFailed("sleep")),
        )
        assertEquals(
            "THE MAP IS QUIET RIGHT NOW — TRY AGAIN",
            genrePlayToast(GenrePlayOutcome.Caught),
        )
        assertEquals("BOLLYWOOD", GenreExplorerSpec.upper("bollywood"))
        assertEquals("NO BOLLYWOOD ROWS IN THE CATALOG YET", GenreExplorerSpec.noRowsMessage("bollywood"))
        assertEquals(
            "COULD NOT START HIP-HOP — NOTHING RESOLVED",
            GenreExplorerSpec.queueFailedMessage("hip-hop"),
        )
        assertEquals("HIP-HOP · 16 SONGS", GenreExplorerSpec.queuedMessage("hip-hop", 16))
    }

    private fun testTrack(id: String): Track = Track(
        id = id,
        title = "Song $id",
        artist = "Artist",
        artwork = "",
        duration = 180.0,
        source = TrackSource.SAAVN,
    )

    @Test
    @DisplayName("F26: genre tap searches clean rows, queues at 0, and reports the resolved count")
    fun genrePlayOutcomeExactFlow() {
        val calls = mutableListOf<String>()
        val rows = listOf(testTrack("1"), testTrack("2"), testTrack("3"))
        val host = object : GenrePlaybackHost {
            override suspend fun searchRows(query: String, limit: Int): List<Track> {
                calls.add("search:$query:$limit")
                return rows
            }

            override suspend fun playQueue(tracks: List<Track>, startIndex: Int): Int {
                calls.add("queue:${tracks.size}:$startIndex")
                return 12
            }
        }
        val outcome = runBlocking { playGenreOutcome("bollywood", host) }
        assertEquals(GenrePlayOutcome.Queued("bollywood", 12), outcome)
        assertEquals(listOf("search:bollywood songs:16", "queue:3:0"), calls)
    }

    @Test
    @DisplayName("F26: genre tap reports empty rows, zero resolved, generic failure and rethrows cancellation")
    fun genrePlayOutcomeFailuresAndCancellation() {
        val rows = listOf(testTrack("1"))
        var queueCalled = false
        val emptyHost = object : GenrePlaybackHost {
            override suspend fun searchRows(query: String, limit: Int): List<Track> = emptyList()

            override suspend fun playQueue(tracks: List<Track>, startIndex: Int): Int {
                queueCalled = true
                return 1
            }
        }
        assertEquals(
            GenrePlayOutcome.NoRows("metal"),
            runBlocking { playGenreOutcome("metal", emptyHost) },
        )
        assertFalse(queueCalled)

        val zeroHost = object : GenrePlaybackHost {
            override suspend fun searchRows(query: String, limit: Int): List<Track> = rows
            override suspend fun playQueue(tracks: List<Track>, startIndex: Int): Int = 0
        }
        assertEquals(
            GenrePlayOutcome.QueueFailed("sleep"),
            runBlocking { playGenreOutcome("sleep", zeroHost) },
        )

        val throwingHost = object : GenrePlaybackHost {
            override suspend fun searchRows(query: String, limit: Int): List<Track> =
                throw IllegalStateException("offline")

            override suspend fun playQueue(tracks: List<Track>, startIndex: Int): Int = 1
        }
        assertEquals(
            GenrePlayOutcome.Caught,
            runBlocking { playGenreOutcome("jazz", throwingHost) },
        )

        val cancelledHost = object : GenrePlaybackHost {
            override suspend fun searchRows(query: String, limit: Int): List<Track> =
                throw CancellationException("leaving screen")

            override suspend fun playQueue(tracks: List<Track>, startIndex: Int): Int = 1
        }
        var cancelled = false
        try {
            runBlocking { playGenreOutcome("jazz", cancelledHost) }
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled, "CancellationException must propagate, never become Caught")
    }
}
