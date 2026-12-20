package com.tsf.music.core.search

import com.tsf.music.core.model.RescueRung
import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import com.tsf.music.core.network.AbortController
import com.tsf.music.core.network.FetchFn
import com.tsf.music.core.network.FetchResponse
import com.tsf.music.core.network.NetworkRuntime
import com.tsf.music.core.network.clearLrclibCachesForTests
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger

/** B10–B13 verify/cluster/lyric locks (`tests/ai/search_rank.test.ts` fixture). */
class SearchVerifyTest {
    private val artists = listOf("arijit singh", "shreya ghoshal", "pritam", "badshah")

    private fun track(
        id: String,
        title: String,
        artist: String = "Unknown",
        artistsFull: List<String>? = null,
        playCount: Long? = null,
        year: Int? = null,
        snippet: String? = null,
        source: TrackSource = TrackSource.SAAVN,
        rescued: Boolean = false,
        rescueRung: RescueRung? = null,
    ) = Track(
        id = id,
        title = title,
        artist = artist,
        artwork = "",
        duration = 257.0,
        source = source,
        artistsFull = artistsFull,
        playCount = playCount,
        year = year,
        lyricsSnippet = snippet,
        rescued = rescued,
        rescueRung = rescueRung,
    )

    private val thhPool: List<Track> = listOf(
        track("saavn-1", "Tum Hi Ho", "Mithoon, Arijit Singh", listOf("Mithoon", "Arijit Singh"), 371_299_372L, 2013, "Tere Bina Kya Wajood Mera"),
        track("saavn-2", "Tum Hi Ho (From \"Aashiqui 2\")", "Mithoon, Arijit Singh", listOf("Mithoon", "Arijit Singh"), 371_300_737L, 2025),
        track("saavn-3", "Tum Hi Ho (From \"Aashiqui 2\")", "Mithoon, Arijit Singh", listOf("Mithoon", "Arijit Singh"), 371_300_737L, 2026),
        track("saavn-4", "Tum Hi Ho - Cover", "Shahid Mallya", listOf("Shahid Mallya"), 1_204_533L, 2019),
        track("saavn-5", "Tum Hi Ho Bandhu", "Pritam, Shreya Ghoshal", listOf("Pritam", "Shreya Ghoshal"), 58_201_994L, 2011),
    )

    @BeforeEach
    fun setUp() {
        NetworkRuntime.resetForTests()
        clearLrclibCachesForTests()
        registerArtistLexicon(artists)
        registerVibeVocab(listOf("sad", "chill", "happy"))
        buildLexicon(emptyList())
    }

    @AfterEach
    fun tearDown() {
        clearLrclibCachesForTests()
        NetworkRuntime.resetForTests()
    }

    @Test
    @DisplayName("B10: mergePools id-dedupes keeping best poolRank + dual-pool marker; empty ids skipped")
    fun b10MergePools() {
        val a = track("dup", "Song A", playCount = 10)
        val b = track("b", "Song B")
        val aLater = track("dup", "Song A revised", playCount = 500)
        val combined = mergePools(
            listOf(
                Pool("p1", listOf(b, track("", "Anon"), a)),
                Pool("p2", listOf(aLater, track("c", "Song C"))),
                Pool("p3", listOf(track("dup", "Song A worst", playCount = 1))),
            ),
        )
        // insertion order preserved: dup first seen in p1, plus b, c
        assertEquals(listOf("b", "dup", "c"), combined.map { it.id })
        val dup = combined.first { it.id == "dup" }
        // p2 is earlier (index 0) than p1 (index 2) -> better rank kept + marker recorded
        assertEquals(0, dup.poolRank)
        assertEquals("p1+p2", dup.pool)
        // p3 rank 0 is NOT < current 0, so ignored
        // (the earlier-seen row object is kept; only rank + pool marker update)
        assertEquals("Song A", dup.title)
        assertEquals(10L, dup.playCount)
    }

    @Test
    @DisplayName("B10: verifySet reconcile is rescue-aware — rescued twin cannot evict playable organic row")
    fun b10VerifySetRescueAware() = runBlocking {
        val organic = track("saavn-1", "Tu Chahiye", "Atif Aslam", listOf("Atif Aslam"), 100_000_000L)
        val rescued = track(
            "yt-1", "Tu Chahiye", "Atif Aslam", listOf("Atif Aslam"), 500L,
            source = TrackSource.YOUTUBE, rescued = true, rescueRung = RescueRung.YOUTUBE,
        )
        val plan = planSearch("tu chahiye atif aslam")

        // organic-only before rescued in input: rescued dropped, organic survives
        val v1 = verifySet(plan, listOf(Pool("p1", listOf(organic, rescued))))
        assertEquals(listOf("saavn-1"), v1.rows.map { it.id })

        // rescued first in input: reconcile still runs organic-first, then merge
        // order is restored — the organic row survives.
        val v2 = verifySet(plan, listOf(Pool("p1", listOf(rescued, organic))))
        assertEquals(listOf("saavn-1"), v2.rows.map { it.id })
        assertEquals(1, v2.clusters)

        // only rescued row: kept
        val v3 = verifySet(plan, listOf(Pool("p1", listOf(rescued))))
        assertEquals(listOf("yt-1"), v3.rows.map { it.id })
        assertTrue(v3.rows[0].rescued)

        // rescued row with distinct artist credit is not a twin: both stay
        val other = track(
            "yt-2", "Tu Chahiye", "Some Cover Artist", listOf("Some Cover Artist"), 200L,
            source = TrackSource.YOUTUBE, rescued = true, rescueRung = RescueRung.YOUTUBE,
        )
        val v4 = verifySet(plan, listOf(Pool("p1", listOf(organic, other))))
        assertEquals(setOf("saavn-1", "yt-2"), v4.rows.map { it.id }.toSet())
    }

    @Test
    @DisplayName("B11: clusterVersions collapses same titleKey + surname overlap, keeps cover/Bandhu separate, representative poolRank→plays→year")
    fun b11ClusterVersions() {
        val merged = mergePools(listOf(Pool("p1", thhPool)))
        val clustered = clusterVersions(merged)
        val thh = clustered.filter {
            val t = it.title.lowercase()
            t.startsWith("tum hi ho") && !t.contains("bandhu") && !t.contains("cover")
        }
        assertEquals(1, thh.size)
        assertEquals("saavn-1", thh[0].id)
        assertEquals(3, thh[0].track.versionCount)
        assertTrue(clustered.any { it.id == "saavn-4" })
        assertTrue(clustered.any { it.id == "saavn-5" })

        // surname overlap union: Mithoon-only row + [Arijit Singh, Mithoon] merge; different cover does not
        val rows = mergePools(
            listOf(
                Pool(
                    "p1",
                    listOf(
                        track("m1", "Tum Hi Ho", "Mithoon", listOf("Mithoon"), 10L),
                        track("m2", "Tum Hi Ho (From \"Aashiqui 2\")", "Arijit Singh, Mithoon", listOf("Arijit Singh", "Mithoon"), 50L),
                        track("m3", "Tum Hi Ho", "Shahid Mallya", listOf("Shahid Mallya"), 99_999L),
                    ),
                ),
            ),
        )
        val clusters = clusterVersions(rows)
        val mergedIds = clusters.filter {
            it.title.lowercase().startsWith("tum hi ho") && !it.artist.contains("Shahid")
        }
        assertEquals(1, mergedIds.size)
        // representative = best poolRank, then playCount desc
        assertEquals("m1", mergedIds[0].id)
        assertEquals(2, mergedIds[0].track.versionCount)
        assertTrue(clusters.any { it.id == "m3" })

        // tiebreak: same titleKey, same surname "singh", same poolRank -> playCount desc, then year asc
        val ties = listOf(
            Candidate(track("t-a", "Kaise Hua", "A Singh", listOf("A Singh"), 20L, 2021), 0, "p1"),
            Candidate(track("t-b", "Kaise Hua", "B Singh", listOf("B Singh"), 20L, 2020), 0, "p1"),
            Candidate(track("t-c", "Kaise Hua", "C Singh", listOf("C Singh"), 50L, 2022), 0, "p1"),
        )
        val picked = clusterVersions(ties)
        assertEquals(1, picked.size)
        assertEquals("t-c", picked[0].id)
        assertEquals(3, picked[0].track.versionCount)

        val tiesNoPlays = listOf(
            Candidate(track("y-late", "Kaise Hua", "A Singh", listOf("A Singh"), 0L, 2022), 0, "p1"),
            Candidate(track("y-early", "Kaise Hua", "B Singh", listOf("B Singh"), 0L, 2020), 0, "p1"),
        )
        assertEquals("y-early", clusterVersions(tiesNoPlays)[0].id)

        // output sorted by poolRank
        val outOrder = clusterVersions(
            listOf(
                Candidate(track("b", "Song B"), 1, "p1"),
                Candidate(track("a", "Song A"), 0, "p1"),
            ),
        )
        assertEquals(listOf("a", "b"), outOrder.map { it.id })
    }

    private val thhCandidate: List<Candidate> = listOf(thhPool).map { ts ->
        ts.mapIndexed { i, t -> Candidate(t, i, "p1") }
    }.flatten()

    @Test
    @DisplayName("B12: snippetEcho V1 = fraction of ≥3-char fragment tokens matched as words in snippet+title")
    fun b12SnippetEcho() {
        val plan = planSearch("hum tere bin ab reh nahi sakte")
        assertEquals("lyric_fragment", plan.kind)
        val original = thhCandidate.first { it.id == "saavn-1" }
        val bandhu = thhCandidate.first { it.id == "saavn-5" }
        // fragment distinctive tokens: hum, tere, bin, reh, nahi, sakte (6)
        assertEquals(1.0 / 6.0, snippetEcho(plan, original), 1e-9)
        assertEquals(0.0, snippetEcho(plan, bandhu), 1e-9)
        assertTrue(snippetEcho(plan, original) > snippetEcho(plan, bandhu))

        val full = Candidate(track("x", "Tum Hi Ho", snippet = "Hum tere bin ab reh nahi sakte"), 0, "p1")
        assertEquals(1.0, snippetEcho(plan, full), 1e-9)

        // word membership, not substring: "bina" must not match "bin"
        val substringOnly = Candidate(track("y", "Tum Hi Ho", snippet = "bina"), 0, "p1")
        assertEquals(0.0, snippetEcho(plan, substringOnly), 1e-9)

        // only lyric_fragment plans score
        assertEquals(0.0, snippetEcho(planSearch("tum hi ho"), full), 1e-9)
        assertEquals(0.0, snippetEcho(planSearch("sad songs"), full), 1e-9)

        // title words count too
        val titleHit = Candidate(track("z", "Hum Tere"), 0, "p1")
        assertEquals(2.0 / 6.0, snippetEcho(plan, titleHit), 1e-9)
    }

    @Test
    @DisplayName("B13: verifyLyrics V2 word-membership containment ≥70%, matched line, top-3, abort/non-throwing")
    fun b13VerifyLyrics() = runBlocking {
        val plan = planSearch("hum tere bin ab reh nahi sakte")
        assertEquals("lyric_fragment", plan.kind)
        var calls = AtomicInteger(0)
        NetworkRuntime.fetchImpl = FetchFn { url, _, _ ->
            calls.incrementAndGet()
            assertTrue(url.contains("lrclib.net"), "unexpected url $url")
            FetchResponse(
                200,
                """[{"plainLyrics":"Some intro line\nHum tere bin ab reh nahi sakte\nTere bina kya wajood mera"}]""",
            )
        }
        val verdicts = verifyLyrics(plan, thhCandidate)
        assertEquals(setOf("saavn-1", "saavn-2", "saavn-3"), verdicts.keys)
        val v1 = verdicts["saavn-1"]
        assertNotNull(v1)
        assertTrue(v1!!.matched)
        assertEquals("Hum tere bin ab reh nahi sakte", v1.line)
        assertNull(verdicts["saavn-5"])
        // 3 unique LRCLIB keys across the top-3 rows; 4th+ rows never queried
        assertTrue(calls.get() in 2..3, "calls=${calls.get()}")

        // top-3 bound with 4 distinct rows: the 4th row is never fetched
        clearLrclibCachesForTests()
        val urls = java.util.Collections.synchronizedList(ArrayList<String>())
        NetworkRuntime.fetchImpl = FetchFn { url, _, _ ->
            urls.add(url)
            FetchResponse(
                200,
                """[{"plainLyrics":"hum tere bin ab reh nahi sakte"}]""",
            )
        }
        val four = (1..4).map { i ->
            Candidate(track("q$i", "Distinct Title $i", listOf("Artist $i").first(), listOf("Artist $i")), i - 1, "p1")
        }
        val topVerdicts = verifyLyrics(plan, four)
        assertEquals(3, topVerdicts.size)
        assertFalse(topVerdicts.containsKey("q4"))
        assertEquals(3, urls.size)
        assertFalse(urls.any { it.contains("Distinct+Title+4") || it.contains("Distinct%20Title%204") })

        // word membership: "dramatic" must not satisfy "ram"
        clearLrclibCachesForTests()
        val ramPlan = planSearch("ram ki dhun sabsejo tak jaaye")
        assertEquals("lyric_fragment", ramPlan.kind)
        NetworkRuntime.fetchImpl = FetchFn { _, _, _ ->
            FetchResponse(200, """[{"plainLyrics":"dhun sabsejo tak dramatic continues"}]""")
        }
        val rows = listOf(Candidate(track("r1", "Unique Song R1", artistsFull = listOf("Artist R1")), 0, "p1"))
        assertTrue(verifyLyrics(ramPlan, rows).isEmpty())

        clearLrclibCachesForTests()
        NetworkRuntime.fetchImpl = FetchFn { _, _, _ ->
            FetchResponse(200, """[{"plainLyrics":"dhun sabsejo tak jaaye ram"}]""")
        }
        val okRam = verifyLyrics(ramPlan, rows)
        assertEquals(1, okRam.size)
        assertTrue(okRam["r1"]!!.matched)

        // aborted signal: zero fetches, empty map immediately
        clearLrclibCachesForTests()
        val abortedCalls = AtomicInteger(0)
        NetworkRuntime.fetchImpl = FetchFn { _, _, _ ->
            abortedCalls.incrementAndGet()
            FetchResponse(200, "[]")
        }
        val ctrl = AbortController()
        ctrl.abort()
        assertTrue(verifyLyrics(plan, thhCandidate, ctrl.signal).isEmpty())
        assertEquals(0, abortedCalls.get())

        // non-throwing on provider failure / malformed payload
        clearLrclibCachesForTests()
        NetworkRuntime.fetchImpl = FetchFn { _, _, _ -> FetchResponse(500, "boom") }
        assertTrue(verifyLyrics(plan, thhCandidate).isEmpty())

        // non-lyric plan short-circuits with zero calls
        clearLrclibCachesForTests()
        val zero = AtomicInteger(0)
        NetworkRuntime.fetchImpl = FetchFn { _, _, _ ->
            zero.incrementAndGet()
            FetchResponse(200, "[]")
        }
        assertTrue(verifyLyrics(planSearch("tum hi ho"), thhCandidate).isEmpty())
        assertEquals(0, zero.get())
        assertFalse(verifyLyrics(plan, emptyList()).isNotEmpty())
    }
}
