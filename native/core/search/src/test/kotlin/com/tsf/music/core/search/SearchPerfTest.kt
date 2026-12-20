package com.tsf.music.core.search

import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import com.tsf.music.core.network.NetworkRuntime
import com.tsf.music.core.network.clearLrclibCachesForTests
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.math.floor

/**
 * Wave 4 L6 lock test — C49 search V2 latency budgets, ported from
 * `tests/ai/search_perf.test.ts`:
 *
 *   L1 S0 prepare          p50 < 3 ms    p95 < 8 ms
 *   L2 lexicon build       < 50 ms; snapshot restore < 40 ms (2× headroom)
 *   L3 cache-hit retrieve  < 15 ms
 *   L4 S2 verify 60 cands  p50 < 25 ms   p95 < 80 ms
 *   L5 lyric V1 60 cands   p50 < 10 ms   p95 < 25 ms
 *   L6 S3 rank 60 cands    p50 < 10 ms   p95 < 40 ms
 */
class SearchPerfTest {
    private val queries = listOf(
        "tum hi ho",
        "apna bana le arijit singh",
        "hum tere bin ab reh nahi sakte",
        "kun fya kun",
        "sad songs",
        "punjabi gym bangers",
        "अपना बना ले",
        "kesariya brahmastra",
        "arijit singh",
        "90s hindi heartbreak",
        "zz qq xx",
        "meri aashiqui ab tum hi ho bandhu version",
    )

    private val artists = listOf(
        "arijit singh", "shreya ghoshal", "sonu nigam", "kishore kumar", "lata mangeshkar",
        "atif aslam", "pritam", "mithoon", "diljit dosanjh", "ap dhillon", "guru randhawa",
        "karan aujla", "eminem", "linkin park", "imagine dragons", "drake", "the weeknd",
        "nusrat fateh ali khan", "kailash kher", "ar rahman", "a r rahman", "badshah",
    )

    private val vibeWords = listOf(
        "sad", "chill", "happy", "romantic", "party", "workout", "gym", "focus", "study",
        "sleep", "angry", "devotional", "hopeful", "bollywood", "punjabi", "pop", "rap",
        "rock", "lofi", "sufi", "classical", "ghazal", "instrumental", "retro", "90s",
        "hindi", "english", "heartbreak", "motivation", "calm", "upbeat", "dance",
    )

    private fun syntheticPool(n: Int, salt: String): List<Track> = (0 until n).map { i ->
        Track(
            id = "saavn-$salt$i",
            saavnId = "$salt$i",
            title = "Tum Hi Ho" + when {
                i % 7 == 0 -> " (From \"Aashiqui 2\")"
                i % 11 == 0 -> " Bandhu"
                else -> ""
            },
            artist = "Mithoon, Arijit Singh",
            artistsFull = listOf("Mithoon", "Arijit Singh"),
            artwork = "",
            duration = 257.0,
            source = TrackSource.SAAVN,
            previewOnly = false,
            playCount = 371_299_372L - i * 1000L,
            lyricsSnippet = if (i % 3 == 0) "Tere Bina Kya Wajood Mera" else null,
        )
    }

    private val pools = listOf(
        Pool("p1", syntheticPool(20, "a")),
        Pool("p2", syntheticPool(20, "b")),
        Pool("p3", syntheticPool(10, "c")),
        Pool("p4", syntheticPool(10, "d")),
    )

    @BeforeEach
    fun setUp() {
        NetworkRuntime.resetForTests()
        clearSearchCaches()
        clearLrclibCachesForTests()
        registerArtistLexicon(artists)
        registerVibeVocab(vibeWords)
        registerLyricMarkers(listOf("lyrics", "bol", "lyric", "lines", "line", "song with"))
        buildLexicon(listOf(artists, vibeWords, queries), queries.take(8))
    }

    @AfterEach
    fun tearDown() {
        clearSearchCaches()
        clearLrclibCachesForTests()
        NetworkRuntime.resetForTests()
    }

    private fun p50(xs: List<Double>): Double {
        val s = xs.sorted()
        return s.getOrElse(s.size / 2) { 0.0 }
    }

    private fun p95(xs: List<Double>): Double {
        val s = xs.sorted()
        return s.getOrElse(minOf(s.size - 1, floor(s.size * 0.95).toInt())) { 0.0 }
    }

    @Test
    @DisplayName("C49: S0 prepare p50 < 3 ms, p95 < 8 ms across 12 realistic queries × 20 reps")
    fun c49S0Plan() {
        // JIT warm-up (identical to a second page of typing in the app).
        repeat(3) { for (q in queries) planSearch(q) }
        val times = ArrayList<Double>()
        for (rep in 0 until 20) {
            for (q in queries) {
                val t0 = System.nanoTime()
                planSearch(q)
                times.add((System.nanoTime() - t0) / 1_000_000.0)
            }
        }
        println("[perf] L1 S0: p50=${"%.3f".format(p50(times))} ms p95=${"%.3f".format(p95(times))} ms")
        assertTrue(p50(times) < 3.0, "S0 p50 ${p50(times)} ms ≥ 3 ms")
        assertTrue(p95(times) < 8.0, "S0 p95 ${p95(times)} ms ≥ 8 ms")
    }

    @Test
    @DisplayName("C49: lexicon scratch build < 50 ms; snapshot restore < 40 ms (2× headroom)")
    fun c49LexiconBuildAndRestore() {
        // One warm build (the beforeAll equivalent) so the measured pass is not class-loading.
        buildLexicon(listOf(artists, queries), queries.take(8))
        val t0 = System.nanoTime()
        buildLexicon(listOf(artists, queries), queries.take(8))
        val buildMs = (System.nanoTime() - t0) / 1_000_000.0
        println("[perf] L2 lexicon scratch build: ${"%.1f".format(buildMs)} ms")
        assertTrue(buildMs < 50.0, "lexicon build $buildMs ms ≥ 50 ms")

        buildLexicon(listOf(artists, vibeWords, queries), queries.take(8))
        val snap = snapshotLexicon()
        assertTrue(restoreLexicon(snap)) // warm restore
        val t1 = System.nanoTime()
        assertTrue(restoreLexicon(snap))
        val restoreMs = (System.nanoTime() - t1) / 1_000_000.0
        println("[perf] L2 lexicon snapshot restore: ${"%.1f".format(restoreMs)} ms")
        assertTrue(restoreMs < 40.0, "lexicon restore $restoreMs ms ≥ 40 ms")
    }

    @Test
    @DisplayName("C49: cache-hit retrieve < 15 ms end-to-end")
    fun c49CacheHitRetrieve() = runBlocking {
        val plan = planSearch("cache probe tum hi ho")
        rememberResults(plan, pools[0].tracks)
        // Warm the path, then measure.
        assertTrue(retrieve(plan).cacheHit)
        val t0 = System.nanoTime()
        val res = retrieve(plan)
        val ms = (System.nanoTime() - t0) / 1_000_000.0
        println("[perf] L3 cache-hit retrieve: ${"%.3f".format(ms)} ms")
        assertTrue(res.cacheHit)
        assertTrue(ms < 15.0, "cache-hit retrieve $ms ms ≥ 15 ms")
        assertEquals(pools[0].tracks.size, res.pools.first().tracks.size)
    }

    @Test
    @DisplayName("C49: S2 verify 60 cands p50 < 25 ms, p95 < 80 ms")
    fun c49Verify() {
        val plan = planSearch("tum hi ho")
        verifySet(plan, pools) // warm
        val times = ArrayList<Double>()
        for (rep in 0 until 30) {
            val t0 = System.nanoTime()
            verifySet(plan, pools)
            times.add((System.nanoTime() - t0) / 1_000_000.0)
        }
        println("[perf] L4 verify: p50=${"%.3f".format(p50(times))} ms p95=${"%.3f".format(p95(times))} ms")
        assertTrue(p50(times) < 25.0, "verify p50 ${p50(times)} ms ≥ 25 ms")
        assertTrue(p95(times) < 80.0, "verify p95 ${p95(times)} ms ≥ 80 ms")
    }

    @Test
    @DisplayName("C49: S2 lyric V1 (60 cands) p50 < 10 ms, p95 < 25 ms")
    fun c49LyricV1() {
        val plan = planSearch("hum tere bin ab reh nahi sakte")
        val rows = mergePools(pools)
        assertEquals(60, rows.size)
        for (r in rows) snippetEcho(plan, r) // warm
        val times = ArrayList<Double>()
        for (rep in 0 until 30) {
            val t0 = System.nanoTime()
            for (r in rows) snippetEcho(plan, r)
            times.add((System.nanoTime() - t0) / 1_000_000.0)
        }
        println("[perf] L5 lyric V1: p50=${"%.3f".format(p50(times))} ms p95=${"%.3f".format(p95(times))} ms")
        assertTrue(p50(times) < 10.0, "lyric V1 p50 ${p50(times)} ms ≥ 10 ms")
        assertTrue(p95(times) < 25.0, "lyric V1 p95 ${p95(times)} ms ≥ 25 ms")
    }

    @Test
    @DisplayName("C49: S3 rank 60 cands p50 < 10 ms, p95 < 40 ms")
    fun c49Rank() {
        val plan = planSearch("tum hi ho")
        val rows = mergePools(pools)
        assertEquals(60, rows.size)
        val ctx = RankContext(engagement = mapOf("saavn-a3" to 0.8))
        rankRows(plan, rows, ctx) // warm
        val times = ArrayList<Double>()
        for (rep in 0 until 30) {
            val t0 = System.nanoTime()
            rankRows(plan, rows, ctx)
            times.add((System.nanoTime() - t0) / 1_000_000.0)
        }
        println("[perf] L6 rank: p50=${"%.3f".format(p50(times))} ms p95=${"%.3f".format(p95(times))} ms")
        assertTrue(p50(times) < 10.0, "rank p50 ${p50(times)} ms ≥ 10 ms")
        assertTrue(p95(times) < 40.0, "rank p95 ${p95(times)} ms ≥ 40 ms")
    }
}
