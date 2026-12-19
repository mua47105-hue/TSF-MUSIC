package com.tsf.music.core.network

import com.tsf.music.core.model.RescueRung
import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Search gate locks (A36–A39) against `src/api/music.ts`,
 * `src/search/retrieve.ts`, `src/search/rescue.ts`, `src/search/recover.ts`
 * and the TS regression locks (`tests/ai/search_sig_e2e.test.ts`,
 * `tests/ai/search_yt_locks.test.ts`, `tests/ai/entity_artist_zero_lock.test.ts`,
 * `tests/ai/search_perf.test.ts`).
 *
 * Every provider request is served by the injected fetch seam — no network.
 */
class SearchGateTest {

    @AfterEach
    fun tearDown() {
        clearSearchCaches()
        NetworkRuntime.resetForTests()
        clearLrclibCachesForTests()
        clearYtCaches()
        resetYtKillSwitch()
        resetYtSession()
        setYtFetch(null)
        setPoTokenProvider(null)
        resetSaavnMemosForTests()
        clearArtistCachesForTests()
        registerArtistLexicon(ARTIST_SEEDS.map { it.name })
        registerVibeVocab(emptyList())
    }

    // ── fixtures ──────────────────────────────────────────────────────────

    private val visitorBody = """{"responseContext":{"visitorData":"visitor-test"}}"""
    private val ytmCanonicalBody = ytShelfBody(
        listOf(ytRowJson("WTLLym2wzIM", "Tu Chahiye", "Song • Pritam, Atif Aslam & Amitabh Bhattacharya • 3:51")),
    )
    private val playerOkBody =
        ytPlayerBody("OK", audioUrl = "https://media.example/WTLLym2wzIM.m4a")
    private val itunesHitBody = """{"results":[{"trackId":9001,
        "trackName":${jsonStr("Tu Chahiye (From \"Bajrangi Bhaijaan\")")},
        "artistName":"Atif Aslam","collectionName":"Hits of Atif Aslam",
        "previewUrl":"https://audio-ssl.itunes.apple.com/preview/9001.m4a",
        "artworkUrl100":"https://is1-ssl.mzstatic.com/image/100x100bb.jpg"}]}"""

    private val junkResultsBody: String = saavnResultsBody(
        saavnSongJson("om1", "O'Meri Laila", "Atif Aslam", playCount = 39_513_344L, has320 = true),
        saavnSongJson("km1", "Kon Mayate", "Atif Aslam BD", playCount = 280L, has320 = true),
        saavnSongJson("ad1", "Tu Chahiye", "A.R. Dixit", playCount = 22_124L, has320 = true),
        saavnSongJson("sp1", "Tu Chaiye", "SPECRO", playCount = 56L, has320 = true),
        saavnSongJson("rk1", "Na Tu Chaiye", "Rock Hussain", playCount = 52_490L, has320 = true),
        saavnSongJson("pv1", "Tu Chahiye Mujhe", "Payal Jain", playCount = 901L, has320 = true),
        saavnSongJson("mr1", "Marhami Haan Tu Chahiye", "Akshay Gemini", playCount = 410L, has320 = true),
        saavnSongJson("zh1", "Tu Chahiye!", "Zohaan", playCount = 88L, has320 = true),
        saavnSongJson("ab1", "Tu Chahiye", "Abir Faraz", playCount = 1_500L, has320 = true),
        saavnSongJson("sd1", "Tu Chahiye", "Sahil Dahiya Wrld", playCount = 340L, has320 = true),
    )

    private val thinPoolBody: String = saavnResultsBody(
        saavnSongJson("ad1", "Tu Chahiye", "A.R. Dixit", playCount = 22_124L, has320 = true),
    )

    private val relaxedJunkBody: String = saavnResultsBody(
        saavnSongJson("rj1", "Tum Hi Ho", "Arijit Singh", playCount = 500_000_000L, has320 = true),
        saavnSongJson("rj2", "Kesariya", "Arijit Singh", playCount = 400_000_000L, has320 = true),
        saavnSongJson("rj3", "Apna Bana Le", "Arijit Singh", playCount = 300_000_000L, has320 = true),
        saavnSongJson("rj4", "Raatan Lambiyan", "Jubin Nautiyal", playCount = 200_000_000L, has320 = true),
        saavnSongJson("rj5", "Kalank Title Track", "Arijit Singh", playCount = 100_000_000L, has320 = true),
    )

    private fun isYtSearch(url: String): Boolean = url.contains("youtubei/v1/search")
    private fun isYtPlayer(url: String): Boolean = url.contains("youtubei/v1/player")

    /** Organic SIG router: JioSaavn = JUNK pool, iTunes empty by default. */
    private fun sigOrganicFetch(
        itunesBody: String = """{"results":[]}""",
        yt: (String, FetchInit) -> FetchResponse? = { _, _ -> null },
    ): FetchFn = FetchFn { url, init, _ ->
        when {
            url.contains("jiosaavn.com") -> when (queryParams(url)["__call"]) {
                "search.getResults" -> FetchResponse(200, junkResultsBody)
                "autocomplete.get" -> FetchResponse(200, """{"data":{}}""")
                "search.getAlbumResults" -> FetchResponse(200, """{"results":[]}""")
                else -> FetchResponse(200, "{}")
            }
            url.contains("itunes.apple.com") -> FetchResponse(200, itunesBody)
            url.contains("/visitor_id") -> FetchResponse(200, visitorBody)
            else -> yt(url, init) ?: FetchResponse(200, "{}")
        }
    }

    private fun registerAtifLexicon() {
        registerArtistLexicon(ARTIST_SEEDS.map { it.name } + listOf("Atif Aslam"))
    }

    private class MapLearnDeps : EngineDeps {
        val kv = HashMap<String, JsonElement>()
        override suspend fun kvGet(key: String): JsonElement? = kv[key]
        override suspend fun kvSet(key: String, value: JsonElement) {
            kv[key] = value
        }
        override suspend fun eventsSince(ts: Long): List<SearchEvent> = emptyList()
        override fun disabled(): Boolean = false
    }

    // ── A36 ───────────────────────────────────────────────────────────────

    @Test
    @DisplayName("A36: legacy searchMusic — saavn-first ≥8 shortcut, iTunes dedupe merge, degraded only when saavn empty")
    fun a36LegacySearchShortcutAndMerge() = runBlocking {
        var mode = "many"
        var saavnCalls = 0
        var itunesCalls = 0
        val urls = Collections.synchronizedList(ArrayList<String>())
        NetworkRuntime.fetchImpl = FetchFn { url, _, _ ->
            urls.add(url)
            when {
                url.contains("search.getResults") -> {
                    saavnCalls += 1
                    when (mode) {
                        "many" -> FetchResponse(
                            200,
                            saavnResultsBody(
                                *Array(8) { i ->
                                    saavnSongJson("s${i + 1}", "Song ${i + 1}", "Artist ${i + 1}", playCount = 1000L)
                                },
                            ),
                        )
                        "partial" -> FetchResponse(
                            200,
                            saavnResultsBody(
                                saavnSongJson("s1", "Tu Chahiye", "Atif Aslam", playCount = 10L),
                                saavnSongJson("s2", "Other Song", "Artist Two", playCount = 10L),
                            ),
                        )
                        "empty" -> FetchResponse(200, """{"results":[]}""")
                        else -> throw FetchException("saavn down")
                    }
                }
                url.contains("itunes.apple.com") -> {
                    itunesCalls += 1
                    if (mode == "empty") {
                        FetchResponse(200, """{"results":[]}""")
                    } else {
                        FetchResponse(
                            200,
                            """{"results":[
                                {"trackId":1,"trackName":"  tu chahiye ","artistName":"ATIF ASLAM","previewUrl":"https://p/1.m4a"},
                                {"trackId":2,"trackName":"New Hit","artistName":"Artist Three","previewUrl":"https://p/2.m4a"}
                            ]}""",
                        )
                    }
                }
                else -> FetchResponse(200, "{}")
            }
        }

        // Empty/whitespace: zero provider calls, empty, not degraded.
        val blank = searchMusic("   ")
        assertTrue(blank.tracks.isEmpty())
        assertFalse(blank.degraded)
        assertEquals(0, saavnCalls + itunesCalls)

        // >= 8 Saavn rows return immediately: no iTunes shortcut.
        val many = searchMusic("many query")
        assertEquals(8, many.tracks.size)
        assertFalse(many.degraded)
        assertEquals(1, saavnCalls)
        assertEquals(0, itunesCalls)
        assertEquals("search.getResults", queryParams(urls.last())["__call"])
        assertEquals("many query", queryParams(urls.last())["q"])

        // < 8 Saavn rows merge iTunes deduped by lowercase-trimmed title|artist.
        mode = "partial"
        val merged = searchMusic("partial query")
        assertEquals(listOf("saavn-s1", "saavn-s2", "itunes-2"), merged.tracks.map { it.id })
        assertFalse(merged.degraded)
        assertEquals(1, itunesCalls)

        // Saavn failure/empty + iTunes rows => degraded true; both empty => false.
        mode = "throw"
        val failed = searchMusic("saavn down")
        assertEquals(listOf("itunes-1", "itunes-2"), failed.tracks.map { it.id })
        assertTrue(failed.degraded)
        assertEquals(2, itunesCalls)
        mode = "empty"
        val empty = searchMusic("nothing")
        assertTrue(empty.tracks.isEmpty())
        assertFalse(empty.degraded)
        assertEquals(3, itunesCalls)
    }

    // ── A37 ───────────────────────────────────────────────────────────────

    @Test
    @DisplayName("A37: cache-first repeat answers with zero fetches, <15ms, probes empty; 10-min TTL expiry refetches")
    fun a37CacheFirstAndTtl() = runBlocking {
        var clock = 10_000_000L
        NetworkRuntime.now = { clock }
        val fetchCount = AtomicInteger(0)
        NetworkRuntime.fetchImpl = FetchFn { url, _, _ ->
            fetchCount.incrementAndGet()
            when {
                url.contains("search.getResults") -> FetchResponse(
                    200,
                    saavnResultsBody(
                        saavnSongJson("c1", "Tum Hi Ho", "Arijit Singh", playCount = 1_000_000L, has320 = true),
                        saavnSongJson("c2", "Tum Hi Ho Dil Se", "Arijit Singh", playCount = 900_000L, has320 = true),
                    ),
                )
                url.contains("autocomplete") -> FetchResponse(200, """{"data":{}}""")
                url.contains("itunes.apple.com") -> FetchResponse(200, """{"results":[]}""")
                else -> FetchResponse(200, "{}")
            }
        }
        val first = searchMusicV2("tum hi ho")
        assertEquals(listOf("saavn-c1", "saavn-c2"), first.tracks.map { it.id })
        assertEquals("hit", first.sigState)
        assertNull(first.corrected)
        val coldFetches = fetchCount.get()
        assertTrue(coldFetches > 0)
        assertFalse(first.probes.isEmpty())
        assertEquals(1, searchCacheSize())

        // Repeat within TTL: zero fetches, probes empty, latency 0 (<15ms).
        fetchCount.set(0)
        val second = searchMusicV2("tum hi ho")
        assertEquals(0, fetchCount.get(), "cache hit must not touch providers")
        assertEquals(first.tracks.map { it.id }, second.tracks.map { it.id })
        assertTrue(second.probes.isEmpty())
        assertTrue(second.latencyMs < 15L)
        assertEquals(0L, second.latencyMs)
        assertEquals("hit", second.sigState)
        assertEquals(first.tracks.first().reason, second.tracks.first().reason)

        // 10min - 1ms still cached; exactly 10min expires and refetches.
        clock = 10_000_000L + 10L * 60L * 1000L - 1
        val stillCached = searchMusicV2("tum hi ho")
        assertEquals(0, fetchCount.get())
        assertEquals(2, stillCached.tracks.size)
        clock = 10_000_000L + 10L * 60L * 1000L
        val refreshed = searchMusicV2("tum hi ho")
        assertTrue(fetchCount.get() > 0, "expired cache entry must refetch")
        assertEquals(2, refreshed.tracks.size)
    }
    @Test
    @DisplayName("A37: lyric plans fire LRCLIB fragment probe in parallel with organic probes; origin probe + LYRIC_MATCH boost")
    fun a37LyricParallelAndOriginBoost() = runBlocking {
        val clock = 20_000_000L
        NetworkRuntime.now = { clock }
        val lrclibArrived = CompletableDeferred<Unit>()
        val saavnArrived = CompletableDeferred<Unit>()
        val saavnQueries = Collections.synchronizedList(ArrayList<String>())
        var lrclibSeen = 0
        var saavnSeen = 0
        val lock = Any()
        NetworkRuntime.fetchImpl = FetchFn { url, _, _ ->
            when {
                url.contains("lrclib.net") -> {
                    val q = queryParams(url)["q"] ?: ""
                    assertEquals("dil diyan gallan lyrics", q)
                    val both = synchronized(lock) {
                        lrclibSeen += 1
                        lrclibArrived.complete(Unit)
                        saavnSeen > 0
                    }
                    // Parallel probe lock: neither call completes unless both are in flight.
                    if (!both) withTimeout(3_000L) { saavnArrived.await() }
                    FetchResponse(
                        200,
                        """[{"trackName":"Dil Diyan Gallan","artistName":"Atif Aslam",
                            "plainLyrics":"Dil diyan gallan\nKoi tujh sa kahaan"}]""",
                    )
                }
                url.contains("search.getResults") -> {
                    val q = queryParams(url)["q"] ?: ""
                    saavnQueries.add(q)
                    if (q == "Dil Diyan Gallan Atif Aslam") {
                        FetchResponse(
                            200,
                            saavnResultsBody(
                                saavnSongJson("ob1", "Dil Diyan Gallan", "Atif Aslam", playCount = 1_000L, has320 = true),
                            ),
                        )
                    } else {
                        val both = synchronized(lock) {
                            saavnSeen += 1
                            saavnArrived.complete(Unit)
                            lrclibSeen > 0
                        }
                        if (!both) withTimeout(3_000L) { lrclibArrived.await() }
                        FetchResponse(
                            200,
                            saavnResultsBody(
                                saavnSongJson("cov1", "Dil Diyan Gallan", "Cover Singer", playCount = 500_000_000L, has320 = true),
                                saavnSongJson("oth1", "Koi Baat", "Other Artist", playCount = 100_000L, has320 = true),
                            ),
                        )
                    }
                }
                url.contains("autocomplete") -> FetchResponse(200, """{"data":{}}""")
                url.contains("itunes.apple.com") -> FetchResponse(200, """{"results":[]}""")
                else -> FetchResponse(200, "{}")
            }
        }
        val res = searchMusicV2("dil diyan gallan lyrics")
        assertEquals("lyric_fragment", res.plan.kind)
        assertTrue(saavnQueries.contains("Dil Diyan Gallan Atif Aslam"), "saavn queries: $saavnQueries")
        assertEquals("saavn-ob1", res.tracks.first().id)
        assertTrue(res.tracks.first().lyricMatch)
        assertEquals("LYRIC_MATCH", res.tracks.first().reasonCode)
        assertEquals("Matches the lyric you typed", res.tracks.first().reason)
        assertEquals("Dil diyan gallan", res.tracks.first().matchedLine)
        val cover = res.tracks.firstOrNull { it.id == "saavn-cov1" }
        assertNotNull(cover)
        assertFalse(cover!!.lyricMatch)
        assertTrue(res.probes.contains("dil diyan gallan lyrics"))
    }

    @Test
    @DisplayName("A37: correctedQuery is null without corrections and applies the token map when present")
    fun a37CorrectedQuery() {
        val plan = planSearch("tu chaiye")
        assertNull(correctedQuery(plan))
        val corrected = plan.copy(corrections = listOf("chaiye" to "chahiye"))
        assertEquals("tu chahiye", correctedQuery(corrected))
        assertNull(correctedQuery(planSearch("tum hi ho")))
    }

    @Test
    @DisplayName("A37: fragment memory promotes a remembered pick to rank 1 with YOUR_PAST_CLICK +1.5")
    fun a37FragmentMemoryPromotion() = runBlocking {
        val clock = 25_000_000L
        NetworkRuntime.now = { clock }
        val deps = MapLearnDeps()
        rememberResolve(
            deps,
            "dil diyan gallan lyrics",
            Track(
                id = "saavn-r2",
                title = "Dil Diyan Gallan",
                artist = "Atif Aslam Cover",
                artwork = "",
                duration = 0.0,
                source = TrackSource.SAAVN,
                saavnId = "r2",
            ),
        )
        NetworkRuntime.fetchImpl = FetchFn { url, _, _ ->
            when {
                url.contains("lrclib.net") -> FetchResponse(200, "[]")
                url.contains("search.getResults") -> FetchResponse(
                    200,
                    saavnResultsBody(
                        saavnSongJson("r1", "Dil Diyan Gallan", "Atif Aslam", playCount = 900_000_000L, has320 = true),
                        saavnSongJson("r2", "Dil Diyan Gallan", "Atif Aslam Cover", playCount = 100L, has320 = false),
                    ),
                )
                url.contains("autocomplete") -> FetchResponse(200, """{"data":{}}""")
                url.contains("itunes.apple.com") -> FetchResponse(200, """{"results":[]}""")
                else -> FetchResponse(200, "{}")
            }
        }
        val res = searchMusicV2("dil diyan gallan lyrics", SearchV2Options(deps = deps))
        assertEquals("lyric_fragment", res.plan.kind)
        assertEquals(listOf("saavn-r2", "saavn-r1"), res.tracks.map { it.id })
        assertEquals("YOUR_PAST_CLICK", res.tracks.first().reasonCode)
        assertEquals("You chose this for this search before", res.tracks.first().reason)
    }

    @Test
    @DisplayName("A37: SIG rescue for artist_title — YouTube full-length paints rank 1 over organic junk")
    fun a37SigGateYoutubeRescue() = runBlocking {
        val clock = 30_000_000L
        NetworkRuntime.now = { clock }
        registerAtifLexicon()
        val searchQueries = Collections.synchronizedList(ArrayList<String>())
        NetworkRuntime.fetchImpl = sigOrganicFetch { url, init ->
            when {
                isYtSearch(url) -> {
                    searchQueries.add(jsonObj(init.body!!).str("query") ?: "")
                    FetchResponse(200, ytmCanonicalBody)
                }
                isYtPlayer(url) -> FetchResponse(200, playerOkBody)
                else -> null
            }
        }
        val res = searchMusicV2("tu chaiye of atif aslam")
        assertEquals("artist_title", res.plan.kind)
        assertEquals("rescued", res.sigState)
        assertTrue(res.tracks.isNotEmpty())
        val top = res.tracks.first()
        assertEquals(RescueRung.YOUTUBE, top.rescueRung)
        assertEquals(TrackSource.YOUTUBE, top.source)
        assertTrue(top.rescued)
        assertTrue(Regex("tu chahiye", RegexOption.IGNORE_CASE).containsMatchIn(top.title), top.title)
        assertTrue(Regex("atif", RegexOption.IGNORE_CASE).containsMatchIn(top.artist), top.artist)
        assertEquals("https://media.example/WTLLym2wzIM.m4a", top.streamUrl)
        assertTrue(searchQueries.contains("tu chaiye atif aslam"), "YT rescue query: $searchQueries")
        val wrongIndex = res.tracks.indexOfFirst { it.title.contains("Laila", ignoreCase = true) }
        if (wrongIndex != -1) assertTrue(wrongIndex > 0, "wrong-song rows stay below the rescued target")
    }

    @Test
    @DisplayName("A37: SIG rescue falls through to iTunes preview rung when YouTube search is empty")
    fun a37SigGateItunesFallback() = runBlocking {
        val clock = 31_000_000L
        NetworkRuntime.now = { clock }
        registerAtifLexicon()
        NetworkRuntime.fetchImpl = sigOrganicFetch(itunesBody = itunesHitBody) { url, _ ->
            if (isYtSearch(url)) FetchResponse(200, """{"contents":{}}""") else null
        }
        val res = searchMusicV2("tu chaiye of atif aslam")
        assertEquals("rescued", res.sigState)
        val top = res.tracks.first()
        assertEquals(RescueRung.ITUNES, top.rescueRung)
        assertEquals(TrackSource.ITUNES, top.source)
        assertTrue(top.previewOnly)
        assertTrue(Regex("tu chahiye", RegexOption.IGNORE_CASE).containsMatchIn(top.title), top.title)
    }

    @Test
    @DisplayName("A37: SIG partial with honest labelling (partialArtists chips) and cached sig metadata on repeat")
    fun a37SigPartialAndCachedMetadata() = runBlocking {
        val clock = 32_000_000L
        NetworkRuntime.now = { clock }
        registerAtifLexicon()
        // YouTube kill-switched (3 systemic failures) and iTunes empty.
        resetYtKillSwitch()
        noteYtFailure(clock)
        noteYtFailure(clock)
        noteYtFailure(clock)
        assertFalse(ytAvailable(clock))
        val ytCalls = AtomicInteger(0)
        NetworkRuntime.fetchImpl = sigOrganicFetch { url, _ ->
            ytCalls.incrementAndGet()
            FetchResponse(200, "{}")
        }
        val res = searchMusicV2("tu chaiye of atif aslam")
        assertEquals("partial", res.sigState)
        assertEquals(0, ytCalls.get(), "disabled YouTube must never fire a request")
        assertTrue(res.tracks.isNotEmpty())
        assertTrue(
            Regex("tu chah?iye", RegexOption.IGNORE_CASE).containsMatchIn(res.tracks.first().title),
            "top row must be a title match, got ${res.tracks.first().title}",
        )
        assertTrue(res.tracks.first().reasonCode != "MATCHES_SEARCH")
        val artists = res.partialArtists
        assertNotNull(artists)
        assertTrue(artists!!.isNotEmpty())
        assertTrue(artists.contains("A.R. Dixit"), "partial artists: $artists")

        // Cache hit preserves sigState/partialArtists with zero provider reads.
        val fetchCount = AtomicInteger(0)
        NetworkRuntime.fetchImpl = FetchFn { _, _, _ ->
            fetchCount.incrementAndGet()
            FetchResponse(200, "{}")
        }
        val cached = searchMusicV2("tu chaiye of atif aslam")
        assertEquals("partial", cached.sigState)
        assertEquals(artists, cached.partialArtists)
        assertTrue(cached.probes.isEmpty())
        assertEquals(0L, cached.latencyMs)
        assertEquals(0, fetchCount.get())
        assertEquals(res.tracks.map { it.id }, cached.tracks.map { it.id })
    }

    // ── A38 ───────────────────────────────────────────────────────────────

    @Test
    @DisplayName("A38: artist-only 'arijit' keeps rows via artist-axis hit; unrelated junk wipes to honest zero")
    fun a38ArtistAxisAndHonestZero() = runBlocking {
        val artistRows = saavnResultsBody(
            saavnSongJson("th1", "Tum Hi Ho", "Arijit Singh", playCount = 395_133_440L, has320 = true),
            saavnSongJson("ch1", "Channa Mereya", "Arijit Singh", playCount = 280_123_456L, has320 = true),
            saavnSongJson("kh1", "Kesariya", "Arijit Singh", playCount = 221_249_999L, has320 = true),
            saavnSongJson("ra1", "Raabta", "Arijit Singh", playCount = 52_490_000L, has320 = true),
            saavnSongJson("ag1", "Agar Tum Saath Ho", "Arijit Singh", playCount = 90_111_111L, has320 = true),
            saavnSongJson("ij1", "Ijazat", "Arijit Singh", playCount = 410_222L, has320 = true),
            saavnSongJson("hv1", "Hawayein", "Arijit Singh", playCount = 880_123L, has320 = true),
            saavnSongJson("gl1", "Gerua", "Arijit Singh", playCount = 340_555L, has320 = true),
        )
        val unrelatedBody = saavnResultsBody(
            saavnSongJson("zz1", "Totally Unrelated Song", "Somebody Else", playCount = 12L),
            saavnSongJson("zz2", "Another Unrelated Tune", "Someone Else", playCount = 34L),
        )
        var mode = "artist"
        NetworkRuntime.fetchImpl = FetchFn { url, _, _ ->
            when {
                url.contains("jiosaavn.com") -> when (queryParams(url)["__call"]) {
                    "search.getResults" -> {
                        val q = queryParams(url)["q"] ?: ""
                        if (mode == "artist") {
                            FetchResponse(200, artistRows)
                        } else if (q == "zzz qqq unheard thing") {
                            FetchResponse(200, unrelatedBody)
                        } else {
                            FetchResponse(200, """{"results":[]}""")
                        }
                    }
                    "autocomplete.get" -> FetchResponse(200, """{"data":{}}""")
                    "search.getAlbumResults" -> FetchResponse(200, """{"results":[]}""")
                    else -> FetchResponse(200, "{}")
                }
                url.contains("itunes.apple.com") -> FetchResponse(200, """{"results":[]}""")
                else -> FetchResponse(200, "{}")
            }
        }
        var earlyCount = -1
        val res = searchMusicV2("arijit", SearchV2Options(onEarly = { earlyCount = it.tracks.size }))
        assertTrue(earlyCount > 0, "early paint fired")
        assertTrue(res.tracks.isNotEmpty(), "artist-axis hit keeps rows past honest zero")
        assertEquals(8, res.tracks.size)
        assertTrue(res.tracks.all { it.artist.contains("Arijit Singh") })
        assertTrue(res.tracks.any { it.id == "saavn-th1" })

        mode = "zero"
        val unrelated = searchMusicV2("zzz qqq unheard thing")
        assertTrue(unrelated.tracks.isEmpty(), "genuinely unrelated rows are honest zero")
        assertNull(unrelated.relaxedFrom)
        assertNull(unrelated.relaxedQuery)
    }

    @Test
    @DisplayName("A38: degraded = non-empty && all iTunes; Saavn-sourced result is not degraded")
    fun a38DegradedAllItunes() = runBlocking {
        var mode = "itunes"
        NetworkRuntime.fetchImpl = FetchFn { url, _, _ ->
            when {
                url.contains("search.getResults") -> {
                    if (mode == "itunes") {
                        FetchResponse(200, """{"results":[]}""")
                    } else {
                        FetchResponse(
                            200,
                            saavnResultsBody(
                                saavnSongJson("is1", "Tum Hi Ho", "Arijit Singh", playCount = 1_000_000L, has320 = true),
                                saavnSongJson("is2", "Channa Mereya", "Arijit Singh", playCount = 900_000L, has320 = true),
                                saavnSongJson("is3", "Kesariya", "Arijit Singh", playCount = 800_000L, has320 = true),
                            ),
                        )
                    }
                }
                url.contains("autocomplete") -> FetchResponse(200, """{"data":{}}""")
                url.contains("itunes.apple.com") -> FetchResponse(
                    200,
                    """{"results":[
                        {"trackId":77,"trackName":"Tum Hi Ho","artistName":"Arijit Singh","previewUrl":"https://p/77.m4a"},
                        {"trackId":78,"trackName":"Channa Mereya","artistName":"Arijit Singh","previewUrl":"https://p/78.m4a"},
                        {"trackId":79,"trackName":"Kesariya","artistName":"Arijit Singh","previewUrl":"https://p/79.m4a"}
                    ]}""",
                )
                else -> FetchResponse(200, "{}")
            }
        }
        val itunesOnly = searchMusicV2("arijit singh")
        assertEquals("entity_artist", itunesOnly.plan.kind)
        assertEquals(3, itunesOnly.tracks.size)
        assertTrue(itunesOnly.tracks.all { it.source == TrackSource.ITUNES })
        assertTrue(itunesOnly.degraded)

        clearSearchCaches()
        mode = "saavn"
        val saavnResult = searchMusicV2("arijit singh")
        assertEquals(3, saavnResult.tracks.size)
        assertTrue(saavnResult.tracks.all { it.source == TrackSource.SAAVN })
        assertFalse(saavnResult.degraded)
    }

    @Test
    @DisplayName("A38: artist-axis hit requires normalized query length >= 3 (2-char wipes, 3-char keeps)")
    fun a38ShortQueryNotArtistAxis() = runBlocking {
        NetworkRuntime.fetchImpl = FetchFn { url, _, _ ->
            when {
                url.contains("search.getResults") -> FetchResponse(
                    200,
                    saavnResultsBody(
                        saavnSongJson("short1", "Unrelated Song", "Abcdef Singer", playCount = 1_000_000L, has320 = true),
                    ),
                )
                url.contains("autocomplete") -> FetchResponse(200, """{"data":{}}""")
                url.contains("itunes.apple.com") -> FetchResponse(200, """{"results":[]}""")
                else -> FetchResponse(200, "{}")
            }
        }
        val two = searchMusicV2("ab")
        assertTrue(two.tracks.isEmpty(), "2-char query must never pass via artist-axis")
        clearSearchCaches()
        val three = searchMusicV2("abc")
        assertEquals(1, three.tracks.size, "3-char prefix of an artist credit is an honest artist-axis hit")
        assertEquals("saavn-short1", three.tracks.first().id)
    }

    @Test
    @DisplayName("A37: rescued row dropped by cluster dedupe is re-injected at rank 1 (never fabricated sigState)")
    fun a37ClusterTrapReinjection() = runBlocking {
        val clock = 33_000_000L
        NetworkRuntime.now = { clock }
        registerAtifLexicon()
        val clusterTrapBody = saavnResultsBody(
            saavnSongJson("pr1", "Tu Chahiye", "Pritam", playCount = 5_000_000L, has320 = true),
            saavnSongJson("om1", "O'Meri Laila", "Atif Aslam", playCount = 39_513_344L, has320 = true),
            saavnSongJson("km1", "Kon Mayate", "Atif Aslam BD", playCount = 280L, has320 = true),
        )
        NetworkRuntime.fetchImpl = FetchFn { url, init, _ ->
            when {
                url.contains("search.getResults") -> FetchResponse(200, clusterTrapBody)
                url.contains("autocomplete") -> FetchResponse(200, """{"data":{}}""")
                url.contains("search.getAlbumResults") -> FetchResponse(200, """{"results":[]}""")
                url.contains("itunes.apple.com") -> FetchResponse(200, """{"results":[]}""")
                url.contains("/visitor_id") -> FetchResponse(200, visitorBody)
                isYtSearch(url) -> FetchResponse(200, ytmCanonicalBody)
                isYtPlayer(url) -> FetchResponse(200, playerOkBody)
                else -> FetchResponse(200, "{}")
            }
        }
        val res = searchMusicV2("tu chaiye of atif aslam")
        assertEquals("rescued", res.sigState)
        val top = res.tracks.first()
        assertEquals(TrackSource.YOUTUBE, top.source)
        assertEquals(RescueRung.YOUTUBE, top.rescueRung)
        assertTrue(top.rescued)
        assertTrue(res.tracks.any { it.source != TrackSource.YOUTUBE }, "organic rows remain in the list")
        assertTrue(
            res.tracks.drop(1).any { Regex("tu chahiye", RegexOption.IGNORE_CASE).containsMatchIn(it.title) },
            "the playable organic twin stays below rank 1",
        )
    }

    // ── A39 ───────────────────────────────────────────────────────────────

    @Test
    @DisplayName("A39: thin-after-rescue stays rescued — relaxation never runs or replaces the verified answer")
    fun a39RescueSuppressesRelaxation() = runBlocking {
        val clock = 40_000_000L
        NetworkRuntime.now = { clock }
        registerAtifLexicon()
        val saavnQueries = Collections.synchronizedList(ArrayList<String>())
        val chaiyeRe = Regex("ch+a+h*i+ye", RegexOption.IGNORE_CASE)
        NetworkRuntime.fetchImpl = FetchFn { url, _, _ ->
            when {
                url.contains("search.getResults") -> {
                    val q = queryParams(url)["q"] ?: ""
                    saavnQueries.add(q)
                    FetchResponse(200, if (chaiyeRe.containsMatchIn(q)) thinPoolBody else relaxedJunkBody)
                }
                url.contains("autocomplete") -> FetchResponse(200, """{"data":{}}""")
                url.contains("search.getAlbumResults") -> FetchResponse(200, """{"results":[]}""")
                url.contains("itunes.apple.com") -> FetchResponse(200, """{"results":[]}""")
                url.contains("/visitor_id") -> FetchResponse(200, visitorBody)
                isYtSearch(url) -> FetchResponse(200, ytmCanonicalBody)
                isYtPlayer(url) -> FetchResponse(200, playerOkBody)
                else -> FetchResponse(200, "{}")
            }
        }
        val res = searchMusicV2("tu chaiye of atif aslam")
        assertEquals("rescued", res.sigState)
        assertEquals(2, res.tracks.size, "thin-after-rescue stays thin (rescued + organic): no relaxed padding")
        assertTrue(res.tracks.size < THIN_THRESHOLD)
        val top = res.tracks.first()
        assertEquals(RescueRung.YOUTUBE, top.rescueRung)
        assertTrue(Regex("tu chahiye", RegexOption.IGNORE_CASE).containsMatchIn(top.title))
        assertNull(res.relaxedFrom)
        assertNull(res.relaxedQuery)
        assertFalse(res.tracks.any { Regex("tum hi ho|kesariya|apna bana le", RegexOption.IGNORE_CASE).containsMatchIn(it.title) })
        assertTrue(saavnQueries.isNotEmpty())
        assertTrue(saavnQueries.all { chaiyeRe.containsMatchIn(it) }, "only original probes fired: $saavnQueries")
    }

    @Test
    @DisplayName("A39: thin organic result relaxes one rung and labels relaxedFrom/relaxedQuery")
    fun a39ThinOrganicRelaxes() = runBlocking {
        val clock = 50_000_000L
        NetworkRuntime.now = { clock }
        val saavnQueries = Collections.synchronizedList(ArrayList<String>())
        val initialBody = saavnResultsBody(
            saavnSongJson("d1", "Dil Diyan Gallan", "Atif Aslam", playCount = 5_000_000L, has320 = true),
        )
        val relaxedBody = saavnResultsBody(
            saavnSongJson("g1", "Dil Gallan One", "Singer One", playCount = 1_000L, has320 = true),
            saavnSongJson("g2", "Dil Gallan Two", "Singer Two", playCount = 2_000L, has320 = true),
            saavnSongJson("g3", "Dil Gallan Three", "Singer Three", playCount = 3_000L, has320 = true),
            saavnSongJson("g4", "Dil Gallan Four", "Singer Four", playCount = 4_000L, has320 = true),
            saavnSongJson("g5", "Dil Gallan Five", "Singer Five", playCount = 5_000L, has320 = true),
        )
        NetworkRuntime.fetchImpl = FetchFn { url, _, _ ->
            when {
                url.contains("search.getResults") -> {
                    val q = queryParams(url)["q"] ?: ""
                    saavnQueries.add(q)
                    FetchResponse(200, if (q == "dil diyan gallan song") initialBody else relaxedBody)
                }
                url.contains("autocomplete") -> FetchResponse(200, """{"data":{}}""")
                url.contains("itunes.apple.com") -> FetchResponse(200, """{"results":[]}""")
                else -> FetchResponse(200, "{}")
            }
        }
        val res = searchMusicV2("dil diyan gallan song")
        assertEquals("entity_title", res.plan.kind)
        assertEquals("dil diyan gallan song", res.relaxedFrom)
        assertEquals("dil gallan song", res.relaxedQuery)
        assertEquals(listOf("saavn-g1", "saavn-g2", "saavn-g3", "saavn-g4", "saavn-g5"), res.tracks.map { it.id })
        assertEquals(listOf("dil diyan gallan song", "dil gallan song"), saavnQueries)
    }

    @Test
    @DisplayName("A39: 1500ms deadline stops the climb mid-ladder (no second rung after budget expires)")
    fun a39DeadlineStopsMidLadder() = runBlocking {
        var clock = 55_000_000L
        NetworkRuntime.now = { clock }
        val saavnQueries = Collections.synchronizedList(ArrayList<String>())
        val initialBody = saavnResultsBody(
            saavnSongJson("d1", "Dil Diyan Gallan", "Atif Aslam", playCount = 5_000_000L, has320 = true),
        )
        NetworkRuntime.fetchImpl = FetchFn { url, _, _ ->
            when {
                url.contains("search.getResults") -> {
                    val q = queryParams(url)["q"] ?: ""
                    saavnQueries.add(q)
                    when (q) {
                        "dil diyan gallan song" -> FetchResponse(200, initialBody)
                        "dil gallan song" -> {
                            clock += 2_000L
                            FetchResponse(200, """{"results":[]}""")
                        }
                        else -> FetchResponse(200, """{"results":[]}""")
                    }
                }
                url.contains("autocomplete") -> FetchResponse(200, """{"data":{}}""")
                url.contains("itunes.apple.com") -> FetchResponse(200, """{"results":[]}""")
                else -> FetchResponse(200, "{}")
            }
        }
        val res = searchMusicV2("dil diyan gallan song")
        assertEquals(1, res.tracks.size)
        assertEquals("saavn-d1", res.tracks.first().id)
        assertNull(res.relaxedFrom)
        assertNull(res.relaxedQuery)
        assertTrue(saavnQueries.contains("dil gallan song"), "first rung started: $saavnQueries")
        assertFalse(saavnQueries.contains("dil gallan"), "second rung must not start after deadline: $saavnQueries")
    }

    @Test
    @DisplayName("A39: relaxation ladder uses at most 2 rungs even when a third rung exists")
    fun a39CapTwoRungs() = runBlocking {
        val clock = 58_000_000L
        NetworkRuntime.now = { clock }
        val raw = "dil diyan gallan koi tujh sa nazar lyrics"
        val p0 = planSearch(raw)
        val r1 = requireNotNull(RELAXATION_RUNGS[0](p0))
        val r2 = requireNotNull(RELAXATION_RUNGS[1](r1))
        val r3 = requireNotNull(RELAXATION_RUNGS[2](r2)) { "fixture must expose a third rung" }
        assertTrue(r3.normalized != r2.normalized)
        val saavnCalls = AtomicInteger(0)
        NetworkRuntime.fetchImpl = FetchFn { url, _, _ ->
            when {
                url.contains("search.getResults") -> {
                    saavnCalls.incrementAndGet()
                    FetchResponse(200, """{"results":[]}""")
                }
                url.contains("autocomplete") -> FetchResponse(200, """{"data":{}}""")
                url.contains("itunes.apple.com") -> FetchResponse(200, """{"results":[]}""")
                url.contains("lrclib.net") -> FetchResponse(200, "[]")
                else -> FetchResponse(200, "{}")
            }
        }
        val res = searchMusicV2(raw)
        assertTrue(res.tracks.isEmpty())
        assertNull(res.relaxedFrom)
        val expected = probesFor(p0).size + probesFor(r1).size + probesFor(r2).size
        assertEquals(expected, saavnCalls.get(), "third rung must never be probed")
    }

    @Test
    @DisplayName("A39: aborted generation never poisons the 10-min results cache; unaborted call refetches and caches")
    fun a39AbortedNeverCaches() = runBlocking {
        val clock = 60_000_000L
        NetworkRuntime.now = { clock }
        val fetchCount = AtomicInteger(0)
        NetworkRuntime.fetchImpl = FetchFn { url, _, _ ->
            when {
                url.contains("search.getResults") -> {
                    fetchCount.incrementAndGet()
                    FetchResponse(
                        200,
                        saavnResultsBody(
                            saavnSongJson("t1", "Tum Hi Ho", "Arijit Singh", playCount = 5_000_000L, has320 = true),
                            saavnSongJson("t2", "Tum Hi Ho Reprise", "Arijit Singh", playCount = 1_000_000L, has320 = true),
                        ),
                    )
                }
                url.contains("autocomplete") -> FetchResponse(200, """{"data":{}}""")
                url.contains("itunes.apple.com") -> FetchResponse(200, """{"results":[]}""")
                else -> FetchResponse(200, "{}")
            }
        }
        val controller = AbortController()
        var earlyTracks = -1
        val aborted = searchMusicV2(
            "tum hi ho",
            SearchV2Options(
                signal = controller.signal,
                onEarly = {
                    earlyTracks = it.tracks.size
                    controller.abort()
                },
            ),
        )
        assertTrue(earlyTracks > 0, "providers answered before the click cancelled")
        assertTrue(aborted.tracks.isNotEmpty(), "already-painted rows are still returned")
        assertTrue(controller.signal.aborted)
        assertEquals(0, searchCacheSize(), "aborted generation must not write the cache")
        val afterAborted = fetchCount.get()
        assertTrue(afterAborted > 0)

        val fresh = searchMusicV2("tum hi ho")
        assertTrue(fetchCount.get() > afterAborted, "unaborted call must refetch")
        assertTrue(fresh.tracks.isNotEmpty())
        assertEquals(1, searchCacheSize())
        val afterFresh = fetchCount.get()
        val cached = searchMusicV2("tum hi ho")
        assertEquals(afterFresh, fetchCount.get(), "cached generation does zero provider reads")
        assertEquals(fresh.tracks.map { it.id }, cached.tracks.map { it.id })
        assertEquals(1, searchCacheSize())
    }
}
