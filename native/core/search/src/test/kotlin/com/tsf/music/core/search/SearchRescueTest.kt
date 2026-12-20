package com.tsf.music.core.search

import com.tsf.music.core.model.RescueRung
import com.tsf.music.core.model.SearchReasonCode
import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import com.tsf.music.core.model.YtKind
import com.tsf.music.core.network.AbortController
import com.tsf.music.core.network.FetchException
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
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/** B19–B21 rescue ladder / authority / SIG gates (`search_rescue`, `search_yt_locks`). */
class SearchRescueTest {
    private val ytmCanonicalRow = ytRowJson(
        "WTLLym2wzIM",
        "Tu Chahiye",
        "Song • Pritam, Atif Aslam & Amitabh Bhattacharya • 3:51",
    )
    private val ytmBody = ytShelfBody(listOf(ytmCanonicalRow))

    private val itunesHit = """{"results":[{"trackId":9001,"trackName":"Tu Chahiye (From \"Bajrangi Bhaijaan\")",
        "artistName":"Atif Aslam","collectionName":"Hits of Atif Aslam",
        "previewUrl":"https://audio-ssl.itunes.apple.com/preview/9001.m4a",
        "artworkUrl100":"https://is1-ssl.mzstatic.com/image/100x100bb.jpg","trackTimeMillis":231000}]}"""

    private fun track(
        id: String,
        title: String,
        artist: String = "Unknown",
        artistsFull: List<String>? = null,
        playCount: Long? = null,
        source: TrackSource = TrackSource.SAAVN,
        ytKind: YtKind? = null,
        youtubeId: String? = null,
        rescued: Boolean = false,
        rescueRung: RescueRung? = null,
    ) = Track(
        id = id,
        title = title,
        artist = artist,
        artwork = "",
        duration = 200.0,
        source = source,
        artistsFull = artistsFull,
        playCount = playCount,
        ytKind = ytKind,
        youtubeId = youtubeId,
        rescued = rescued,
        rescueRung = rescueRung,
    )

    @BeforeEach
    fun setUp() {
        NetworkRuntime.resetForTests()
        setYtFetch(null)
        resetYtKillSwitch()
        clearYtCaches()
        clearLrclibCachesForTests()
        clearSearchCaches()
        registerArtistLexicon(
            listOf("atif aslam", "arijit singh", "shreya ghoshal", "pritam", "madhuri dixit", "mad"),
        )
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

    private var deadlineClock: Long = 0L

    @Test
    @DisplayName("B19: ladder youtube→itunes→variant→album, first verified wins, labels rows, 3000ms deadline, never throws")
    fun b19LadderOrderAndDeadline() = runBlocking {
        val plan = planSearch("tu chaiye of atif aslam")
        assertEquals("artist_title", plan.kind)

        // Rung 0 youtube full-length with resolved stream
        val urls = Collections.synchronizedList(ArrayList<String>())
        NetworkRuntime.fetchImpl = FetchFn { url, _, _ ->
            urls.add(url)
            when {
                url.contains("youtubei/v1/search") -> FetchResponse(200, ytmBody)
                url.contains("youtubei/v1/player") -> FetchResponse(
                    200,
                    ytPlayerBody("OK", audioUrl = "https://rr1.example.googlevideo.com/videoplayback?eid=WTLLym2wzIM140"),
                )
                else -> FetchResponse(200, "{}")
            }
        }
        val yt = runRescueLadder(plan)
        assertEquals(RescueRung.YOUTUBE, yt.rung)
        assertEquals(listOf(RescueRung.YOUTUBE), yt.attempted)
        assertEquals(1, yt.tracks.size)
        val top = yt.tracks[0]
        assertTrue(top.rescued)
        assertEquals(RescueRung.YOUTUBE, top.rescueRung)
        assertEquals(TrackSource.YOUTUBE, top.source)
        assertEquals("WTLLym2wzIM", top.youtubeId)
        assertTrue(top.streamUrl!!.contains("googlevideo.com"))
        assertTrue(top.artist.contains("Atif Aslam"))
        assertTrue(urls.any { it.contains("youtubei/v1/search") })
        assertTrue(urls.any { it.contains("youtubei/v1/player") })
        assertFalse(urls.any { it.contains("itunes.apple.com") })

        // Rung 1 iTunes when YouTube has no catalog result
        clearYtCaches()
        val fallbackUrls = Collections.synchronizedList(ArrayList<String>())
        NetworkRuntime.fetchImpl = FetchFn { url, _, _ ->
            fallbackUrls.add(url)
            when {
                url.contains("youtubei/v1/search") -> FetchResponse(200, """{"contents":{}}""")
                url.contains("itunes.apple.com") -> FetchResponse(200, itunesHit)
                else -> FetchResponse(200, "{}")
            }
        }
        val it = runRescueLadder(plan)
        assertEquals(RescueRung.ITUNES, it.rung)
        assertEquals(listOf(RescueRung.YOUTUBE, RescueRung.ITUNES), it.attempted)
        val itTop = it.tracks[0]
        assertEquals(TrackSource.ITUNES, itTop.source)
        assertEquals(RescueRung.ITUNES, itTop.rescueRung)
        assertTrue(itTop.previewOnly)
        assertTrue(itTop.rescued)
        // order: yt search before itunes
        val ytAt = fallbackUrls.indexOfFirst { it.contains("youtubei/v1/search") }
        val itAt = fallbackUrls.indexOfFirst { it.contains("itunes.apple.com") }
        assertTrue(ytAt >= 0 && itAt > ytAt, "urls=$fallbackUrls")

        // Rung 2 variant spelling probe
        clearYtCaches()
        val variantCalls = Collections.synchronizedList(ArrayList<String>())
        NetworkRuntime.fetchImpl = FetchFn { url, _, _ ->
            val decoded = java.net.URLDecoder.decode(url, "UTF-8")
            if (url.contains("search.getResults")) {
                variantCalls.add(decoded)
                if (decoded.contains("chahiye") && decoded.contains("atif aslam")) {
                    FetchResponse(
                        200,
                        saavnResultsBody(
                            saavnSongJson("vr1", "Tu Chahiye", "Atif Aslam", playCount = 5_000_000L),
                        ),
                    )
                } else {
                    FetchResponse(200, """{"results":[]}""")
                }
            } else if (url.contains("youtubei/v1/search")) {
                FetchResponse(200, """{"contents":{}}""")
            } else if (url.contains("itunes.apple.com")) {
                FetchResponse(200, """{"results":[]}""")
            } else {
                FetchResponse(200, "{}")
            }
        }
        val varOut = runRescueLadder(plan)
        assertEquals(RescueRung.VARIANT, varOut.rung)
        assertEquals(
            listOf(RescueRung.YOUTUBE, RescueRung.ITUNES, RescueRung.VARIANT),
            varOut.attempted,
        )
        assertEquals("vr1", varOut.tracks[0].saavnId)
        assertEquals(RescueRung.VARIANT, varOut.tracks[0].rescueRung)
        assertTrue(varOut.tracks[0].rescued)
        assertTrue(variantCalls.any { it.contains("chahiye") && it.contains("atif aslam") })

        // Rung 3 album route
        clearYtCaches()
        NetworkRuntime.fetchImpl = FetchFn { url, _, _ ->
            when {
                url.contains("search.getResults") -> FetchResponse(200, """{"results":[]}""")
                url.contains("youtubei/v1/search") -> FetchResponse(200, """{"contents":{}}""")
                url.contains("itunes.apple.com") -> FetchResponse(200, """{"results":[]}""")
                url.contains("search.getAlbumResults") -> FetchResponse(
                    200,
                    """{"results":[{"id":"alb1","title":"Bajrangi Bhaijaan","music":"Pritam"}]}""",
                )
                url.contains("content.getAlbumDetails") -> FetchResponse(
                    200,
                    """{"list":[${saavnSongJson("ab1", "Tu Chahiye", "Atif Aslam", playCount = 5_000_000L)}]}""",
                )
                else -> FetchResponse(200, "{}")
            }
        }
        val alb = runRescueLadder(plan)
        assertEquals(RescueRung.ALBUM, alb.rung)
        assertEquals(
            listOf(RescueRung.YOUTUBE, RescueRung.ITUNES, RescueRung.VARIANT, RescueRung.ALBUM),
            alb.attempted,
        )
        assertEquals("ab1", alb.tracks[0].saavnId)
        assertEquals(RescueRung.ALBUM, alb.tracks[0].rescueRung)

        // Deadline (default 3000ms): a slow first rung burns the budget -> later rungs never fire
        clearYtCaches()
        deadlineClock = 1_000_000L
        NetworkRuntime.now = { deadlineClock }
        val itunesCalls = AtomicInteger(0)
        NetworkRuntime.fetchImpl = FetchFn { url, _, _ ->
            if (url.contains("youtubei/v1/search")) {
                if (deadlineClock == 1_000_000L) deadlineClock += 5000L
                FetchResponse(200, """{"contents":{}}""")
            } else if (url.contains("itunes.apple.com")) {
                itunesCalls.incrementAndGet()
                FetchResponse(200, """{"results":[]}""")
            } else {
                FetchResponse(200, "{}")
            }
        }
        val expired = runRescueLadder(plan)
        // First rung was attempted before the slow fetch burned the budget;
        // the budget check after it stops every later rung (no iTunes call).
        assertEquals(emptyList<Track>(), expired.tracks)
        assertNull(expired.rung)
        assertEquals(listOf(RescueRung.YOUTUBE), expired.attempted)
        assertEquals(0, itunesCalls.get())

        // Explicit past deadline: zero rungs attempted, zero fetches
        val calls = AtomicInteger(0)
        NetworkRuntime.fetchImpl = FetchFn { _, _, _ ->
            calls.incrementAndGet()
            FetchResponse(200, "{}")
        }
        val past = runRescueLadder(plan, RescueDeps(deadline = 1L))
        assertEmptyOutcome(past)
        assertEquals(0, calls.get())

        // Never throws: every provider fetch throws -> honest empty outcome
        NetworkRuntime.resetForTests()
        setYtFetch(null)
        NetworkRuntime.fetchImpl = FetchFn { _, _, _ -> throw FetchException("offline") }
        val failed = runRescueLadder(plan, RescueDeps(deadline = NetworkRuntime.nowMs() + 3000))
        assertTrue(failed.tracks.isEmpty())
        assertNull(failed.rung)

        // Aborted signal stops before firing
        val ctrl = AbortController()
        ctrl.abort()
        val aborted = runRescueLadder(plan, RescueDeps(signal = ctrl.signal))
        assertEmptyOutcome(aborted)
    }

    private fun assertEmptyOutcome(outcome: RescueOutcome) {
        assertTrue(outcome.tracks.isEmpty())
        assertNull(outcome.rung)
    }

    @Test
    @DisplayName("B19: YouTube title-only fallback survives transient no-audio, blocked by systemic bot-wall")
    fun b19YtFallbackSystemic() = runBlocking {
        val plan = planSearch("tu chaiye")
        assertEquals("entity_title", plan.kind)
        assertTrue(plan.artistTokens.isEmpty())

        fun fetchWithPlayer(playerBody: String) = FetchFn { url, _, _ ->
            when {
                url.contains("youtubei/v1/search") -> FetchResponse(200, ytmBody)
                url.contains("youtubei/v1/player") -> FetchResponse(200, playerBody)
                url.contains("itunes.apple.com") -> FetchResponse(200, """{"results":[]}""")
                url.contains("search.getResults") -> FetchResponse(200, """{"results":[]}""")
                url.contains("search.getAlbumResults") -> FetchResponse(200, """{"results":[]}""")
                else -> FetchResponse(200, "{}")
            }
        }

        // Transient no-audio (OK status, empty adaptive formats): title-only
        // plan keeps the verified row without a streamUrl.
        clearYtCaches()
        NetworkRuntime.fetchImpl = fetchWithPlayer(
            """{"playabilityStatus":{"status":"OK"},"streamingData":{"adaptiveFormats":[]}}""",
        )
        val transient = runRescueLadder(plan)
        assertEquals(RescueRung.YOUTUBE, transient.rung)
        assertEquals(RescueRung.YOUTUBE, transient.tracks[0].rescueRung)
        assertTrue(transient.tracks[0].rescued)
        assertNull(transient.tracks[0].streamUrl)

        // Systemic bot-wall (every client LOGIN_REQUIRED): fallback skipped,
        // ladder reaches iTunes (empty here -> no rescue at all).
        clearYtCaches()
        resetYtKillSwitch()
        NetworkRuntime.fetchImpl = fetchWithPlayer(
            """{"playabilityStatus":{"status":"LOGIN_REQUIRED","reason":"bot"}}""",
        )
        val botWalled = runRescueLadder(plan)
        assertTrue(botWalled.tracks.isEmpty())
        assertNull(botWalled.rung)
        assertTrue(botWalled.attempted.contains(RescueRung.ITUNES))
    }

    @Test
    @DisplayName("B20: AUTHORITY_FLOOR=250k per-source rules, titleAuthorityMissing, bestFirst edit/song demotions")
    fun b20AuthorityAndBestFirst() = runBlocking {
        assertEquals(250_000L, AUTHORITY_FLOOR)
        val artistPlan = planSearch("tu chaiye of atif aslam")
        val titlePlan = planSearch("kesariya") // entity_title, no artist tokens
        assertEquals("artist_title", artistPlan.kind)
        assertEquals("entity_title", titlePlan.kind)
        assertTrue(titlePlan.artistTokens.isEmpty())

        // artist plans: always authoritative
        assertTrue(rescueRowAuthoritative(artistPlan, track("a", "X", source = TrackSource.SAAVN, playCount = 1L)))
        assertTrue(rescueRowAuthoritative(artistPlan, track("b", "X", source = TrackSource.YOUTUBE, playCount = 1L)))
        // iTunes exempt on title-only plans
        assertTrue(rescueRowAuthoritative(titlePlan, track("c", "X", source = TrackSource.ITUNES, playCount = 0L)))
        assertTrue(rescueRowAuthoritative(titlePlan, track("d", "X", source = TrackSource.ITUNES)))
        // YouTube: unknown playCount allowed; known-small hard reject; floor allowed
        assertTrue(rescueRowAuthoritative(titlePlan, track("e", "X", source = TrackSource.YOUTUBE, playCount = null)))
        assertTrue(rescueRowAuthoritative(titlePlan, track("f", "X", source = TrackSource.YOUTUBE, playCount = AUTHORITY_FLOOR)))
        assertFalse(rescueRowAuthoritative(titlePlan, track("g", "X", source = TrackSource.YOUTUBE, playCount = AUTHORITY_FLOOR - 1)))
        // Saavn routes need the floor for real
        assertTrue(rescueRowAuthoritative(titlePlan, track("h", "X", source = TrackSource.SAAVN, playCount = AUTHORITY_FLOOR)))
        assertFalse(rescueRowAuthoritative(titlePlan, track("i", "X", source = TrackSource.SAAVN, playCount = AUTHORITY_FLOOR - 1)))
        assertFalse(rescueRowAuthoritative(titlePlan, track("j", "X", source = TrackSource.SAAVN, playCount = null)))

        // titleAuthorityMissing: first 6 title-matching rows all sub-floor
        fun ranked(id: String, qm: Double, plays: Long?): RankedRow = RankedRow(
            candidate = Candidate(track(id, "T", playCount = plays), 0, "p1"),
            score = 0.0,
            artistMatch = 0.0,
            queryMatch = qm,
            reasonCode = SearchReasonCode.PROVIDER_TOP,
        )
        val low = listOf(ranked("1", 1.0, 1000L), ranked("2", 0.5, 10L), ranked("3", 0.6, null))
        assertTrue(titleAuthorityMissing(low))
        assertFalse(titleAuthorityMissing(low + ranked("hi", 1.0, AUTHORITY_FLOOR)))
        assertFalse(titleAuthorityMissing(listOf(ranked("hi", 0.5, AUTHORITY_FLOOR)) + low))
        // ignores rows below qm 0.5; no title match => false (belongs to honest-zero path)
        assertFalse(titleAuthorityMissing(listOf(ranked("lowqm", 0.49, AUTHORITY_FLOOR))))
        assertTrue(titleAuthorityMissing(listOf(ranked("lowqm", 0.49, 999_999_999L), ranked("m", 0.5, 10L))))
        // only first 6 matching rows matter
        val sixLowPlusHigh = (1..6).map { ranked("l$it", 1.0, 100L) } + ranked("high7", 1.0, 9_000_000L)
        assertTrue(titleAuthorityMissing(sixLowPlusHigh))

        // bestFirst: edit-class demoted, song-kind before video, popularity desc, stable
        val cleanHi = track("clean-hi", "Tu Chahiye", source = TrackSource.YOUTUBE, ytKind = YtKind.SONG, playCount = 1000L)
        val cleanNull = track("clean-null", "Tu Chahiye", source = TrackSource.YOUTUBE, ytKind = YtKind.SONG)
        val video = track("video", "Tu Chahiye - Atif Aslam (Lyrics)", source = TrackSource.YOUTUBE, ytKind = YtKind.VIDEO, playCount = 6_200_000L)
        val slowed = track("slowed", "Tu Chahiye (Slowed + Reverb)", source = TrackSource.YOUTUBE, ytKind = YtKind.SONG, playCount = 900_000_000L)
        val cover = track("cover", "Tu Chahiye - Cover", source = TrackSource.YOUTUBE, ytKind = YtKind.SONG, playCount = 800_000_000L)
        val ordered = bestFirst(listOf(cover, slowed, video, cleanNull, cleanHi))
        assertEquals(listOf("clean-hi", "clean-null", "video", "slowed", "cover"), ordered.map { it.id })

        val demotionWords = listOf(
            "Slowed", "Reverb", "LoFi", "Lo-Fi", "Remix", "Nightcore", "8D", "Bass Boosted",
            "Sped Up", "Unplugged", "Cover", "Karaoke", "Instrumental", "Tribute", "Reaction", "LoFi Mix",
        )
        for (w in demotionWords) {
            val junk = track("junk-$w", "Tu Chahiye ($w)", source = TrackSource.YOUTUBE, ytKind = YtKind.SONG, playCount = 100_000_000L)
            assertEquals("clean", bestFirst(listOf(junk, cleanNull.copy(id = "clean"))) [0].id, "word=$w")
        }
        // word-boundary: "covered" alone isn't the "cover" demotion token
        val covered = track("covered", "Tu Chahiye Covered", source = TrackSource.YOUTUBE, ytKind = YtKind.SONG, playCount = 1L)
        assertEquals(listOf("covered", "clean"), bestFirst(listOf(cleanNull.copy(id = "clean", playCount = null), covered)).map { it.id }.let {
            // covered has playCount 1 > clean null 0 -> covered first among non-demoted
            it
        })

        // Variant rung respects the floor: known-small variant rejected, authoritative accepted
        val smallNetwork = FetchFn { url, _, _ ->
            val decoded = java.net.URLDecoder.decode(url, "UTF-8")
            when {
                url.contains("youtubei/v1/search") -> FetchResponse(200, """{"contents":{}}""")
                url.contains("itunes.apple.com") -> FetchResponse(200, """{"results":[]}""")
                url.contains("search.getResults") ->
                    if (decoded.contains("chahiye")) {
                        FetchResponse(
                            200,
                            saavnResultsBody(saavnSongJson("sm1", "Tu Chahiye", "Atif Aslam", playCount = 1000L)),
                        )
                    } else FetchResponse(200, """{"results":[]}""")
                url.contains("search.getAlbumResults") -> FetchResponse(200, """{"results":[]}""")
                else -> FetchResponse(200, "{}")
            }
        }
        val variantPlan = planSearch("tu chaiye") // title-only: floor applies
        assertEquals("entity_title", variantPlan.kind)
        NetworkRuntime.fetchImpl = smallNetwork
        val rejected = runRescueLadder(variantPlan)
        assertTrue(rejected.tracks.isEmpty())
        assertNull(rejected.rung)
        assertEquals(
            listOf(RescueRung.YOUTUBE, RescueRung.ITUNES, RescueRung.VARIANT, RescueRung.ALBUM),
            rejected.attempted,
        )
        clearYtCaches()
        NetworkRuntime.fetchImpl = FetchFn { url, _, _ ->
            val decoded = java.net.URLDecoder.decode(url, "UTF-8")
            when {
                url.contains("youtubei/v1/search") -> FetchResponse(200, """{"contents":{}}""")
                url.contains("itunes.apple.com") -> FetchResponse(200, """{"results":[]}""")
                url.contains("search.getResults") ->
                    if (decoded.contains("chahiye")) {
                        FetchResponse(
                            200,
                            saavnResultsBody(saavnSongJson("bg1", "Tu Chahiye", "Pritam", playCount = 80_000_000L)),
                        )
                    } else FetchResponse(200, """{"results":[]}""")
                url.contains("search.getAlbumResults") -> FetchResponse(200, """{"results":[]}""")
                else -> FetchResponse(200, "{}")
            }
        }
        // variant rung uses only requested spelling; make sure albums aren't reached
        val accepted = runRescueLadder(planSearch("tu chaiye"), RescueDeps(deadline = NetworkRuntime.nowMs() + 3000))
        assertNotNull(accepted.rung)
        assertEquals(RescueRung.VARIANT, accepted.rung)
        assertEquals("bg1", accepted.tracks[0].saavnId)
    }

    @Test
    @DisplayName("B21: sigUnmet both-axes gate; verifyRescueRow title ≥0.5 + artist containment; word-boundary rejects")
    fun b21SigAndVerifyRescue() {
        val plan = planSearch("tu chaiye of atif aslam")
        assertEquals("artist_title", plan.kind)
        assertEquals(listOf("tu", "chaiye"), plan.titleTokens)
        assertEquals(listOf("atif aslam"), plan.artistTokens)
        assertEquals(listOf("of"), plan.connectorTokens)

        val junk = listOf(
            track("j1", "O'Meri Laila", "Atif Aslam, Jyotica Tangri", listOf("Atif Aslam", "Jyotica Tangri"), 39_513_344L),
            track("j2", "Kon Mayate", "Atif Aslam BD", listOf("Atif Aslam BD"), 280L),
            track("j3", "Tu Chahiye", "A.R. Dixit", listOf("A.R. Dixit"), 22_124L),
            track("j4", "Mujhko Tu Chaiye", "Tarun Panchal, Mahi Panchal", listOf("Tarun Panchal", "Mahi Panchal"), 25_056L),
            track("j5", "Tu Chaiye", "SPECRO", listOf("SPECRO"), 56L),
            track("j6", "Na Tu Chaiye", "Rock Hussain", listOf("Rock Hussain"), 52_490L),
            track("j7", "Tu Chahiye Mujhe", "Priyaanshi Verma", listOf("Priyaanshi Verma"), 1_502L),
        )
        val verified = verifySet(plan, listOf(Pool("p1", junk)))
        val ranked = rankRows(plan, verified.rows)
        assertTrue(sigUnmet(plan, ranked))

        val withTarget = junk + track(
            "ok1", "Tu Chahiye (From \"Bajrangi Bhaijaan\")", "Atif Aslam",
            listOf("Atif Aslam"), 5_000_000L,
        )
        val verifiedOk = verifySet(plan, listOf(Pool("p1", withTarget)))
        assertFalse(sigUnmet(plan, rankRows(plan, verifiedOk.rows)))
        // empty rows => unmet for artist_title with artistTokens
        assertTrue(sigUnmet(plan, emptyList()))
        // non-artist_title / no artistTokens kinds never SIG-gate
        assertFalse(sigUnmet(planSearch("tum hi ho"), emptyList()))
        assertFalse(sigUnmet(planSearch("atif aslam"), emptyList()))

        // explicit axis fixtures
        fun rr(am: Double, qm: Double) = RankedRow(Candidate(track("r", "T")), 0.0, am, qm, SearchReasonCode.PROVIDER_TOP)
        assertTrue(sigUnmet(plan, listOf(rr(1.0, 0.4))))
        assertTrue(sigUnmet(plan, listOf(rr(0.0, 1.0))))
        assertFalse(sigUnmet(plan, listOf(rr(1.0, 0.5))))

        // verifyRescueRow accepts canonical, rejects junk and wrong artist
        val good = track(
            "yt-1", "Tu Chahiye", "Pritam, Atif Aslam & Amitabh Bhattacharya",
            listOf("Pritam", "Atif Aslam", "Amitabh Bhattacharya"),
            source = TrackSource.YOUTUBE,
        )
        assertTrue(verifyRescueRow(plan, good))
        assertFalse(verifyRescueRow(plan, junk[0])) // O'Meri Laila
        assertFalse(verifyRescueRow(plan, junk[2])) // A.R. Dixit version
        assertFalse(verifyRescueRow(plan, track("x", "Tu Chahiye", "A.R. Dixit", listOf("A.R. Dixit"))))
        // variants spellings accepted as title tokens; title below 0.5 rejected
        assertTrue(verifyRescueRow(plan, track("t2", "Tu Chahiye", "Atif Aslam", listOf("Atif Aslam"))))
        assertFalse(verifyRescueRow(plan, track("t3", "Something Else", "Atif Aslam", listOf("Atif Aslam"))))

        // title-only plan: artist not required
        val titleOnly = planSearch("tu chaiye")
        assertEquals("entity_title", titleOnly.kind)
        assertTrue(verifyRescueRow(titleOnly, track("t4", "Tu Chahiye", "Any Artist", listOf("Any Artist"))))
        assertFalse(verifyRescueRow(titleOnly, track("t5", "Something Else", "Any Artist", listOf("Any Artist"))))

        // word boundary: "mad" ≠ "madhuri dixit"
        val madPlan = planSearch("tu chahiye mad")
        assertEquals("artist_title", madPlan.kind)
        assertEquals(listOf("mad"), madPlan.artistTokens)
        assertFalse(verifyRescueRow(madPlan, track("m1", "Tu Chahiye", "Madhuri Dixit", listOf("Madhuri Dixit"))))
        assertTrue(verifyRescueRow(madPlan, track("m2", "Tu Chahiye", "Mad", listOf("Mad"))))
    }
}
