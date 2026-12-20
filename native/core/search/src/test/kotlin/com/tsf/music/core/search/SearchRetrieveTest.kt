package com.tsf.music.core.search

import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import com.tsf.music.core.network.AbortController
import com.tsf.music.core.network.FetchFn
import com.tsf.music.core.network.FetchResponse
import com.tsf.music.core.network.NetworkRuntime
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

class SearchRetrieveTest {
    private val artists = listOf("arijit singh", "atif aslam", "pritam", "badshah")

    @BeforeEach
    fun setUp() {
        NetworkRuntime.resetForTests()
        clearSearchCaches()
        registerArtistLexicon(artists)
        registerVibeVocab(listOf("sad", "chill", "punjabi", "happy"))
        buildLexicon(listOf(artists, listOf("tum hi ho", "kun faya kun", "arijit singh")))
    }

    @AfterEach
    fun tearDown() {
        clearSearchCaches()
        NetworkRuntime.resetForTests()
    }

    private fun mkTrack(id: String, title: String = "Song $id"): Track = Track(
        id = id,
        title = title,
        artist = "Artist",
        artwork = "",
        duration = 200.0,
        source = TrackSource.SAAVN,
    )

    @Test
    @DisplayName("B9: probesFor composition per kind, unique cap 4 (lyric 3), connector-free artist_title")
    fun b9ProbeComposition() {
        assertEquals(listOf("tum hi ho"), probesFor(planSearch("tum hi ho")))
        val ortho = probesFor(planSearch("tu chaiye"))
        assertTrue(ortho.size <= 4)
        assertEquals(ortho.size, ortho.toSet().size)
        assertTrue(ortho.containsAll(listOf("tu chaiye", "tu chahiye")))
        assertEquals(
            listOf("pritam songs", "pritam"),
            probesFor(planSearch("pritam")),
        )
        val at = planSearch("apna bana le arijit singh")
        assertEquals("artist_title", at.kind)
        val atProbes = probesFor(at)
        assertTrue(atProbes.contains("apna bana le"))
        assertTrue(atProbes.contains("apna bana le arijit singh"))
        assertTrue(atProbes.size <= 4)

        val conn = probesFor(planSearch("tu chaiye of atif aslam"))
        assertTrue(conn.none { it.split(" ").contains("of") })
        assertTrue(conn.all { !it.contains(" of ") })

        val lyric = probesFor(planSearch("hum tere bin ab reh nahi sakte"))
        assertTrue(lyric.size in 2..3)
        assertEquals(lyric.size, lyric.toSet().size)
        assertEquals(planSearch("hum tere bin ab reh nahi sakte").normalized, lyric[0])
        assertEquals(listOf(""), probesFor(planSearch("")))
    }

    @Test
    @DisplayName("B9: corrected typo rides as extra probe, never auto-applied")
    fun b9CorrectedProbe() = runBlocking {
        val plan = planSearch("arjit sing tum hi ho")
        assertEquals("arjit sing tum hi ho", plan.normalized)
        val fixed = correctedQuery(plan)
        assertNotNull(fixed)
        assertTrue(fixed!!.contains("arijit"))
        val qs = Collections.synchronizedList(ArrayList<String>())
        NetworkRuntime.fetchImpl = FetchFn { url, _, _ ->
            if (url.contains("search.getResults")) {
                qs.add(queryParams(url)["q"] ?: "")
                FetchResponse(200, saavnResultsBody())
            } else if (url.contains("autocomplete.get")) {
                FetchResponse(200, """{"data":{}}""")
            } else if (url.contains("itunes.apple.com")) {
                FetchResponse(200, """{"results":[]}""")
            } else {
                FetchResponse(200, "{}")
            }
        }
        val res = retrieve(plan)
        assertEquals(
            listOf("arjit sing tum hi ho", fixed),
            res.probes,
        )
        // Probes run concurrently (#26), so network arrival order is not
        // deterministic; both raw + corrected queries must be issued once.
        assertEquals(setOf("arjit sing tum hi ho", fixed), qs.toSet())
        assertTrue(qs.contains("arjit sing tum hi ho"))
        assertTrue(qs.contains(fixed))
        assertFalse(res.cacheHit)
        // plan itself untouched
        assertEquals(listOf("arjit", "sing", "tum", "hi", "ho"), plan.tokens)
    }

    @Test
    @DisplayName("B9: LRU-200 result cache @10min TTL refreshes recency and evicts oldest")
    fun b9LruCacheAndTtl() = runBlocking {
        var clock = 1_000_000L
        NetworkRuntime.now = { clock }
        NetworkRuntime.fetchImpl = FetchFn { url, _, _ ->
            when {
                url.contains("autocomplete.get") -> FetchResponse(200, """{"data":{}}""")
                url.contains("itunes.apple.com") -> FetchResponse(200, """{"results":[]}""")
                url.contains("search.getResults") -> FetchResponse(200, saavnResultsBody())
                else -> FetchResponse(200, "{}")
            }
        }
        for (i in 0 until 205) {
            val p = planSearch("cache song $i")
            rememberResults(p, listOf(mkTrack("id-$i")))
        }
        assertEquals(200, cacheSize())
        // refresh q5 recency, then insert q205 -> q6 is evicted, q5 survives
        val p5 = planSearch("cache song 5")
        val hit5 = retrieve(p5)
        assertTrue(hit5.cacheHit)
        assertEquals(listOf("id-5"), hit5.pools.single().tracks.map { it.id })
        rememberResults(planSearch("cache song 205"), listOf(mkTrack("id-205")))
        assertTrue(retrieve(p5).cacheHit)
        val p6 = planSearch("cache song 6")
        assertFalse(retrieve(p6).cacheHit)

        // TTL: 10 minutes exact expiry
        clearSearchCaches()
        clock = 5_000_000L
        val p = planSearch("ttl probe")
        rememberResults(p, listOf(mkTrack("ttl-1")))
        clock += CACHE_TTL_MS - 1
        assertTrue(retrieve(p).cacheHit)
        clock += 2 // past 10 min from inserted at
        assertFalse(retrieve(p).cacheHit)
        assertEquals(0, cacheSize()) // evicted on expiry
    }

    @Test
    @DisplayName("B9: in-flight dedupe by cacheKey and slot clears on settle")
    fun b9InFlightDedupe() = runBlocking {
        val calls = AtomicInteger(0)
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        NetworkRuntime.fetchImpl = FetchFn { url, _, _ ->
            when {
                url.contains("search.getResults") -> {
                    calls.incrementAndGet()
                    started.complete(Unit)
                    withTimeout(3000) { gate.await() }
                    FetchResponse(
                        200,
                        saavnResultsBody(saavnSongJson("d1", "Tum Hi Ho", "Arijit Singh", playCount = 1000)),
                    )
                }
                url.contains("autocomplete.get") -> FetchResponse(200, """{"data":{}}""")
                url.contains("itunes.apple.com") -> FetchResponse(200, """{"results":[]}""")
                else -> FetchResponse(200, "{}")
            }
        }
        val plan = planSearch("tum hi ho")
        val first = async(Dispatchers.Default) { retrieve(plan) }
        withTimeout(3000) { started.await() }
        delay(30)
        val second = async(Dispatchers.Default) { retrieve(plan) }
        delay(60)
        gate.complete(Unit)
        val r1 = withTimeout(3000) { first.await() }
        val r2 = withTimeout(3000) { second.await() }
        assertEquals(1, calls.get())
        val hits = listOf(r1, r2)
        assertEquals(1, hits.count { it.cacheHit })
        val flat = hits.flatMap { r -> r.pools.flatMap { it.tracks } }.map { it.id }.toSet()
        assertEquals(setOf("saavn-d1"), flat)
        // slot cleared after settle: next cold retrieve fires again
        delay(80)
        val third = retrieve(plan)
        assertFalse(third.cacheHit)
        assertEquals(2, calls.get())
    }

    @Test
    @DisplayName("B9: autocomplete + topQuery resolve concurrently with search probes (wall = max)")
    fun b9AutocompleteConcurrent() = runBlocking {
        val searchStarted = CompletableDeferred<Unit>()
        val acStarted = CompletableDeferred<Unit>()
        val detailsCalled = AtomicInteger(0)
        NetworkRuntime.fetchImpl = FetchFn { url, _, _ ->
            when {
                url.contains("search.getResults") -> {
                    searchStarted.complete(Unit)
                    withTimeout(3000) { acStarted.await() }
                    FetchResponse(
                        200,
                        saavnResultsBody(saavnSongJson("s1", "Tum Hi Ho", "Arijit Singh", playCount = 10)),
                    )
                }
                url.contains("autocomplete.get") -> {
                    acStarted.complete(Unit)
                    withTimeout(3000) { searchStarted.await() }
                    FetchResponse(
                        200,
                        """{"topquery":{"data":[{"id":"tq1","title":"Tum Hi Ho","type":"song","subtitle":"Arijit Singh"}]}}""",
                    )
                }
                url.contains("song.getDetails") -> {
                    detailsCalled.incrementAndGet()
                    FetchResponse(
                        200,
                        """{"songs":[${saavnSongJson("tq1", "Tum Hi Ho", "Arijit Singh", playCount = 99)}]}""",
                    )
                }
                url.contains("itunes.apple.com") -> FetchResponse(200, """{"results":[]}""")
                else -> FetchResponse(200, "{}")
            }
        }
        val plan = planSearch("tum hi ho")
        val res = withTimeout(3000) { retrieve(plan) }
        assertTrue(acStarted.isCompleted)
        assertTrue(searchStarted.isCompleted)
        assertEquals(1, detailsCalled.get())
        assertNotNull(res.autocomplete)
        assertNotNull(res.topQueryTrack)
        assertEquals("saavn-tq1", res.topQueryTrack?.id)
        assertTrue(res.pools.any { it.pool == "topquery" && it.tracks.map { t -> t.id } == listOf("saavn-tq1") })
    }

    @Test
    @DisplayName("B9 #26: probe fan-out launches probes concurrently (wall-time = max probe)")
    fun b9ProbeFanOutIsParallel() = runBlocking {
        val inFlight = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        val bothStarted = CompletableDeferred<Unit>()
        NetworkRuntime.fetchImpl = FetchFn { url, _, _ ->
            when {
                url.contains("search.getResults") -> {
                    val now = inFlight.incrementAndGet()
                    maxConcurrent.updateAndGet { prev -> maxOf(prev, now) }
                    if (now >= 2) bothStarted.complete(Unit)
                    withTimeoutOrNull(1500) { bothStarted.await() }
                    inFlight.decrementAndGet()
                    FetchResponse(
                        200,
                        saavnResultsBody(
                            saavnSongJson("p$now", "Song $now", "Artist", playCount = 10),
                        ),
                    )
                }
                url.contains("autocomplete.get") -> FetchResponse(200, """{"data":{}}""")
                url.contains("itunes.apple.com") -> FetchResponse(200, """{"results":[]}""")
                else -> FetchResponse(200, "{}")
            }
        }
        val plan = planSearch("pritam")
        assertEquals(listOf("pritam songs", "pritam"), probesFor(plan))
        val res = withTimeout(4000) { retrieve(plan) }
        assertEquals(2, maxConcurrent.get(), "both Saavn probes must be in flight together")
        assertEquals(setOf("saavn-p1", "saavn-p2"), res.pools.flatMap { it.tracks }.map { it.id }.toSet())
    }

    @Test
    @DisplayName("B9: iTunes top-up only when merged unique ids <8")
    fun b9ItunesTopUpThreshold() = runBlocking {
        var itunesCalls = AtomicInteger(0)
        var rowCount = 8
        val itunesTerm = Collections.synchronizedList(ArrayList<String>())
        NetworkRuntime.fetchImpl = FetchFn { url, _, _ ->
            when {
                url.contains("search.getResults") -> {
                    val rows = Array(rowCount) { i ->
                        saavnSongJson("u$i", "Song $i", "Artist $i", playCount = 100)
                    }
                    FetchResponse(200, saavnResultsBody(*rows))
                }
                url.contains("autocomplete.get") -> FetchResponse(200, """{"data":{}}""")
                url.contains("itunes.apple.com") -> {
                    itunesCalls.incrementAndGet()
                    itunesTerm.add(queryParams(url)["term"] ?: "")
                    val q = queryParams(url)
                    assertEquals("20", q["limit"])
                    FetchResponse(
                        200,
                        """{"results":[{"trackId":77,"trackName":"Tu Chahiye","artistName":"Atif Aslam",
                            "previewUrl":"https://p/77.m4a","artworkUrl100":"https://a/100x100bb.jpg"}]}""",
                    )
                }
                else -> FetchResponse(200, "{}")
            }
        }
        val plan = planSearch("tum hi ho")
        val eight = retrieve(plan)
        assertEquals(0, itunesCalls.get())
        assertTrue(eight.pools.none { it.pool == "itunes" })
        assertTrue(eight.pools.flatMap { it.tracks }.map { it.id }.toSet().size >= 8)

        clearSearchCaches()
        rowCount = 2
        val two = retrieve(plan)
        assertEquals(1, itunesCalls.get())
        assertEquals(listOf("tum hi ho"), itunesTerm)
        val itunesPool = two.pools.firstOrNull { it.pool == "itunes" }
        assertNotNull(itunesPool)
        assertEquals("itunes-77", itunesPool?.tracks?.first()?.id)
    }

    @Test
    @DisplayName("B9: top-10 rows feed lexicon, later rows do not")
    fun b9Top10FeedsLexicon() = runBlocking {
        buildLexicon(emptyList())
        assertEquals(0, lexiconSize())
        NetworkRuntime.fetchImpl = FetchFn { url, _, _ ->
            when {
                url.contains("search.getResults") -> {
                    val rows = Array(12) { i ->
                        val title = if (i < 10) "fedhead$i alpha" else "fedtail$i omega"
                        saavnSongJson("f$i", title, "Feed Artist $i", playCount = 1000)
                    }
                    FetchResponse(200, saavnResultsBody(*rows))
                }
                url.contains("autocomplete.get") -> FetchResponse(200, """{"data":{}}""")
                url.contains("itunes.apple.com") -> FetchResponse(200, """{"results":[]}""")
                else -> FetchResponse(200, "{}")
            }
        }
        val plan = planSearch("tum hi ho")
        val res = retrieve(plan)
        assertEquals("p1", res.pools.first().pool)
        val snapshot = snapshotLexicon()
        assertTrue(snapshot.contains("fedhead0"))
        assertTrue(snapshot.contains("fedhead9"))
        assertFalse(snapshot.contains("fedtail10"))
        assertFalse(snapshot.contains("fedtail11"))
        assertTrue(lexiconSize() > 0)
    }

    @Test
    @DisplayName("B9: aborted generation makes zero provider fetches and skips iTunes top-up")
    fun b9AbortedGeneration() = runBlocking {
        val calls = AtomicInteger(0)
        NetworkRuntime.fetchImpl = FetchFn { _, _, _ ->
            calls.incrementAndGet()
            FetchResponse(200, """{"results":[]}""")
        }
        val ctrl = AbortController()
        ctrl.abort()
        val plan = planSearch("tum hi ho")
        val res = retrieve(plan, 30, ctrl.signal)
        assertEquals(0, calls.get())
        assertTrue(res.pools.none { it.pool == "itunes" })
        assertTrue(res.pools.flatMap { it.tracks }.isEmpty())
        assertTrue(res.probes.isNotEmpty())
    }
}
