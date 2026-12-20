package com.tsf.music.core.search

import com.tsf.music.core.model.ReasonLines
import com.tsf.music.core.model.RescueRung
import com.tsf.music.core.model.SearchReasonCode
import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import com.tsf.music.core.network.FetchFn
import com.tsf.music.core.network.FetchResponse
import com.tsf.music.core.network.NetworkRuntime
import com.tsf.music.core.network.clearLrclibCachesForTests
import com.tsf.music.core.network.clearYtCaches
import com.tsf.music.core.network.resetYtKillSwitch
import com.tsf.music.core.network.setYtFetch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.util.ArrayList
import java.util.concurrent.atomic.AtomicInteger

/** B27 engine orchestrator integration locks (entity_artist_zero_lock + S0–S5 wiring). */
class SearchEngineTest {
    private class TestDeps(
        val kv: MutableMap<String, Any?> = LinkedHashMap(),
    ) : EngineDeps {
        override suspend fun <T> kvGet(key: String): T? {
            @Suppress("UNCHECKED_CAST")
            return kv[key] as? T
        }

        override suspend fun kvSet(key: String, value: Any?) {
            kv[key] = value
        }

        override suspend fun eventsSince(ts: Long): List<LearnEvent> = emptyList()
        override fun disabled(): Boolean = false
    }

    @BeforeEach
    fun setUp() {
        NetworkRuntime.resetForTests()
        setYtFetch(null)
        resetYtKillSwitch()
        clearYtCaches()
        clearLrclibCachesForTests()
        clearSearchCaches()
        registerArtistLexicon(listOf("arijit singh", "atif aslam", "pritam", "mithoon"))
        registerVibeVocab(listOf("sad", "chill", "happy"))
        registerLyricMarkers(listOf("lyrics", "bol", "lyric", "lines", "line", "song with"))
        buildLexicon(emptyList())
    }

    @AfterEach
    fun tearDown() {
        setYtFetch(null)
        clearYtCaches()
        clearLrclibCachesForTests()
        clearSearchCaches()
        NetworkRuntime.resetForTests()
    }

    private fun saavnOnlyFetch(bodyFor: (String) -> String?): FetchFn = FetchFn { url, _, _ ->
        when {
            url.contains("search.getResults") -> {
                val q = queryParams(url)["q"] ?: ""
                FetchResponse(200, bodyFor(q) ?: """{"results":[]}""")
            }
            url.contains("itunes.apple.com") -> FetchResponse(200, """{"results":[]}""")
            url.contains("lrclib.net") -> FetchResponse(200, "[]")
            else -> FetchResponse(200, "{}")
        }
    }

    @Test
    @DisplayName("B27: entity_artist_zero_lock — artist-only query paints early and keeps its own artist rows")
    fun b27EntityArtistZeroLock() {
        val rows = listOf(
            saavnSongJson("th1", "Tum Hi Ho", "Arijit Singh", playCount = 395_133_440L, has320 = true, year = "2013"),
            saavnSongJson("ch1", "Channa Mereya", "Arijit Singh", playCount = 280_123_456L, has320 = true, year = "2016"),
            saavnSongJson("kh1", "Kesariya", "Arijit Singh", playCount = 221_249_999L, has320 = true, year = "2022"),
            saavnSongJson("ra1", "Raabta", "Arijit Singh", playCount = 52_490_000L, has320 = true, year = "2012"),
            saavnSongJson("ag1", "Agar Tum Saath Ho", "Arijit Singh", playCount = 90_111_111L, has320 = true, year = "2015"),
            saavnSongJson("ij1", "Ijazat", "Arijit Singh", playCount = 410_222L, has320 = true, year = "2014"),
            saavnSongJson("hv1", "Hawayein", "Arijit Singh", playCount = 880_123L, has320 = true, year = "2017"),
            saavnSongJson("gl1", "Gerua", "Arijit Singh", playCount = 340_555L, has320 = true, year = "2015"),
        )
        val body = saavnResultsBody(*rows.toTypedArray())
        NetworkRuntime.fetchImpl = saavnOnlyFetch { body }

        var earlyCount = -1
        val res = runBlocking {
            searchMusicV2("arijit", SearchV2Options(onEarly = { earlyCount = it.tracks.size }))
        }
        assertTrue(earlyCount > 0)
        assertTrue(res.tracks.isNotEmpty())
        assertTrue(res.tracks.any { it.artist.lowercase().contains("arijit") })
    }

    @Test
    @DisplayName("B27: genuine junk still ends honest-zero after the relaxation ladder")
    fun b27HonestZeroJunk() {
        val unrelated = saavnResultsBody(
            saavnSongJson("zz1", "Totally Unrelated Song", "Somebody Else", playCount = 12L),
            saavnSongJson("zz2", "Another Unrelated Tune", "Someone Else", playCount = 34L),
        )
        NetworkRuntime.fetchImpl = saavnOnlyFetch { q ->
            if (q == "zzz qqq unheard thing") unrelated else null
        }
        val res = runBlocking { searchMusicV2("zzz qqq unheard thing") }
        assertTrue(res.tracks.isEmpty())
    }

    @Test
    @DisplayName("B27: browse cacheKey q:|k:browse, zero tracks, latencyMs=0, zero provider probes")
    fun b27BrowseShortCircuit() {
        val calls = AtomicInteger(0)
        NetworkRuntime.fetchImpl = FetchFn { _, _, _ ->
            calls.incrementAndGet()
            FetchResponse(200, "{}")
        }
        val emptyPlan = planSearch("")
        assertEquals("browse", emptyPlan.kind)
        assertEquals("q:|k:browse", emptyPlan.cacheKey)

        val res = runBlocking { searchMusicV2("") }
        assertTrue(res.tracks.isEmpty())
        assertEquals(0L, res.latencyMs)
        assertFalse(res.degraded)
        assertEquals("browse", res.plan?.kind)
        assertEquals(0, calls.get())

        val single = runBlocking { searchMusicV2("a") }
        assertTrue(single.tracks.isEmpty())
        assertEquals("q:a|k:browse", planSearch("a").cacheKey)
        assertEquals(0, calls.get())
    }

    @Test
    @DisplayName("B27: SIG rescued paint contract — early organic cover, rescued row rank 1 MATCHES_SEARCH")
    fun b27RescuedPaintContract() {
        val ytmBody = ytShelfBody(
            listOf(
                ytRowJson(
                    "WTLLym2wzIM",
                    "Tu Chahiye",
                    "Song • Pritam, Atif Aslam & Amitabh Bhattacharya • 3:51",
                ),
            ),
        )
        val organicCover = saavnResultsBody(
            saavnSongJson("saavn-cover", "Tu Chahiye", "Mithoon", playCount = 100_000L, has320 = true, year = "2015"),
        )
        NetworkRuntime.fetchImpl = FetchFn { url, _, _ ->
            when {
                url.contains("search.getResults") -> FetchResponse(200, organicCover)
                url.contains("itunes.apple.com") -> FetchResponse(200, """{"results":[]}""")
                url.contains("lrclib.net") -> FetchResponse(200, "[]")
                url.contains("youtubei/v1/search") -> FetchResponse(200, ytmBody)
                url.contains("youtubei/v1/player") -> FetchResponse(
                    200,
                    ytPlayerBody(
                        "OK",
                        audioUrl = "https://rr1.example.googlevideo.com/videoplayback?eid=WTLLym2wzIM140",
                    ),
                )
                else -> FetchResponse(200, "{}")
            }
        }

        val earlyTracks = ArrayList<Track>()
        val res = runBlocking {
            searchMusicV2(
                "tu chaiye atif aslam",
                SearchV2Options(onEarly = { earlyTracks.addAll(it.tracks) }),
            )
        }
        assertTrue(earlyTracks.isNotEmpty())
        assertTrue(earlyTracks.none { it.rescued })
        assertEquals("rescued", res.sigState)
        assertTrue(res.tracks.isNotEmpty())
        val top = res.tracks.first()
        assertTrue(top.rescued)
        assertEquals(RescueRung.YOUTUBE, top.rescueRung)
        assertEquals(TrackSource.YOUTUBE, top.source)
        assertNotNull(top.streamUrl)
        assertEquals("MATCHES_SEARCH", top.reasonCode)
        assertEquals(ReasonLines.forSearchCode(SearchReasonCode.MATCHES_SEARCH), top.reason)
    }

    @Test
    @DisplayName("B27: thin result recovers via S4 relaxation rung and reports relaxedFrom/relaxedQuery")
    fun b27ThinRecoveryLadder() {
        val relaxedBody = saavnResultsBody(
            saavnSongJson("k1", "Kesariya", "Arijit Singh", playCount = 221_249_999L, has320 = true, year = "2022"),
            saavnSongJson("k2", "Kesariya Mashup", "Pritam", playCount = 1_234_567L, has320 = true, year = "2022"),
        )
        NetworkRuntime.fetchImpl = saavnOnlyFetch { q ->
            if (q == "kesariya") relaxedBody else null
        }
        val res = runBlocking { searchMusicV2("kesariya song") }
        assertEquals(2, res.tracks.size)
        assertEquals("kesariya song", res.relaxedFrom)
        assertEquals("kesariya", res.relaxedQuery)
    }

    @Test
    @DisplayName("B27: lyric fragment memory injects remembered pick at rank 1 with YOUR_PAST_CLICK")
    fun b27LyricFragmentMemory() {
        val deps = TestDeps()
        val normalized = "tum hi ho"
        deps.kv[FRAGMENT_KEY] = mapOf(
            normalized to ResolvedFragment(
                trackId = "saavn-mem",
                saavnId = "mem",
                title = "Tum Hi Ho Bandhu",
                artist = "Arijit Singh",
                at = NetworkRuntime.nowMs(),
            ),
        )
        val body = saavnResultsBody(
            saavnSongJson(
                "other",
                "Tum Hi Ho",
                "Mithoon, Arijit Singh",
                playCount = 371_299_372L,
                has320 = true,
                year = "2013",
                lyricsSnippet = "Tere Bina Kya Wajood Mera",
            ),
            saavnSongJson(
                "mem",
                "Tum Hi Ho Bandhu",
                "Arijit Singh",
                playCount = 1000L,
                has320 = true,
                year = "2011",
            ),
        )
        NetworkRuntime.fetchImpl = saavnOnlyFetch { body }

        val res = runBlocking {
            searchMusicV2("\"tum hi ho\"", SearchV2Options(deps = deps))
        }
        assertEquals(2, res.tracks.size)
        val top = res.tracks.first()
        assertEquals("saavn-mem", top.id)
        assertEquals("YOUR_PAST_CLICK", top.reasonCode)
        assertEquals(ReasonLines.forSearchCode(SearchReasonCode.YOUR_PAST_CLICK), top.reason)
        assertEquals("saavn-other", res.tracks[1].id)
    }

    @Test
    @DisplayName("B27: lyric origin from LRCLIB resolves its catalog row, boosts +2.5 and marks LYRIC_MATCH")
    fun b27OriginBoost() {
        val line = "hum tere bin ab reh nahi sakte"
        val lrclibBody = """[{"trackName":"Tum Hi Ho","artistName":"Arijit Singh",
            "plainLyrics":${jsonStr("$line\ntere bina kya wajood mera")},"syncedLyrics":""}]"""
        val organicBody = saavnResultsBody(
            saavnSongJson("other", "Hum Tere Bin", "Someone Else", playCount = 10_000L, has320 = true, year = "2015"),
        )
        val originBody = saavnResultsBody(
            saavnSongJson("origin", "Tum Hi Ho", "Arijit Singh", playCount = 1000L, has320 = true, year = "2013"),
        )
        NetworkRuntime.fetchImpl = FetchFn { url, _, _ ->
            when {
                url.contains("lrclib.net") -> FetchResponse(200, lrclibBody)
                url.contains("search.getResults") -> {
                    val q = queryParams(url)["q"] ?: ""
                    if (q == "Tum Hi Ho Arijit Singh") {
                        FetchResponse(200, originBody)
                    } else {
                        FetchResponse(200, organicBody)
                    }
                }
                url.contains("itunes.apple.com") -> FetchResponse(200, """{"results":[]}""")
                else -> FetchResponse(200, "{}")
            }
        }

        val res = runBlocking { searchMusicV2(line) }
        assertEquals(2, res.tracks.size)
        val top = res.tracks.first()
        assertEquals("saavn-origin", top.id)
        assertTrue(top.lyricMatch)
        assertEquals(line, top.matchedLine)
        assertEquals("LYRIC_MATCH", top.reasonCode)
        assertEquals(ReasonLines.forSearchCode(SearchReasonCode.LYRIC_MATCH), top.reason)
        assertEquals("saavn-other", res.tracks[1].id)
    }
}
