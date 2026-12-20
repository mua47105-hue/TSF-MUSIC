package com.tsf.music.core.search

import com.tsf.music.core.model.RescueRung
import com.tsf.music.core.model.SearchReasonCode
import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow

/** B14–B18 rank locks (`tests/ai/search_rank.test.ts`, `search_vibe_locks.test.ts`). */
class SearchRankTest {
    private val artists = listOf("arijit singh", "shreya ghoshal", "pritam", "badshah", "atif aslam")
    private val vibes = listOf("sad", "happy", "chill", "punjabi")

    private fun track(
        id: String,
        title: String,
        artist: String = "Unknown",
        artistsFull: List<String>? = null,
        featuredArtists: List<String>? = null,
        playCount: Long? = null,
        year: Int? = null,
        snippet: String? = null,
        source: TrackSource = TrackSource.SAAVN,
        has320: Boolean? = true,
        previewOnly: Boolean = false,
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
        featuredArtists = featuredArtists,
        playCount = playCount,
        year = year,
        lyricsSnippet = snippet,
        has320 = has320,
        previewOnly = previewOnly,
        rescued = rescued,
        rescueRung = rescueRung,
    )

    private val thhPool: List<Track> = listOf(
        track("saavn-1", "Tum Hi Ho", "Mithoon, Arijit Singh", listOf("Mithoon", "Arijit Singh"), playCount = 371_299_372L, year = 2013, snippet = "Tere Bina Kya Wajood Mera"),
        track("saavn-2", "Tum Hi Ho (From \"Aashiqui 2\")", "Mithoon, Arijit Singh", listOf("Mithoon", "Arijit Singh"), playCount = 371_300_737L, year = 2025),
        track("saavn-3", "Tum Hi Ho (From \"Aashiqui 2\")", "Mithoon, Arijit Singh", listOf("Mithoon", "Arijit Singh"), playCount = 371_300_737L, year = 2026),
        track("saavn-4", "Tum Hi Ho - Cover", "Shahid Mallya", listOf("Shahid Mallya"), playCount = 1_204_533L, year = 2019),
        track("saavn-5", "Tum Hi Ho Bandhu", "Pritam, Shreya Ghoshal", listOf("Pritam", "Shreya Ghoshal"), playCount = 58_201_994L, year = 2011),
    )

    private val junkPool: List<Track> = listOf(
        track("j1", "O'Meri Laila", "Atif Aslam, Jyotica Tangri", listOf("Atif Aslam", "Jyotica Tangri"), playCount = 39_513_344L),
        track("j2", "Kon Mayate", "Atif Aslam BD", listOf("Atif Aslam BD"), playCount = 280L),
        track("j3", "Tu Chahiye", "A.R. Dixit", listOf("A.R. Dixit"), playCount = 22_124L),
        track("j4", "Mujhko Tu Chaiye", "Tarun Panchal, Mahi Panchal", listOf("Tarun Panchal", "Mahi Panchal"), playCount = 25_056L),
        track("j5", "Tu Chaiye", "SPECRO", listOf("SPECRO"), playCount = 56L),
        track("j6", "Na Tu Chaiye", "Rock Hussain", listOf("Rock Hussain"), playCount = 52_490L),
        track("j7", "Tu Chahiye Mujhe", "Priyaanshi Verma", listOf("Priyaanshi Verma"), playCount = 1_502L),
    )

    @BeforeEach
    fun setUp() {
        registerArtistLexicon(artists)
        registerVibeVocab(vibes)
        registerLyricMarkers(listOf("lyrics", "bol", "lyric", "lines", "line", "song with"))
        buildLexicon(emptyList())
    }

    @AfterEach
    fun tearDown() {
        buildLexicon(emptyList())
    }

    @Test
    @DisplayName("B14: exact score formula — providerRank/queryMatch/precision/artist/personalization/engagement/quality/lyric/vibe")
    fun b14ExactFormula() {
        val plan = planSearch("tum hi ho")
        assertEquals("entity_title", plan.kind)
        val row = Candidate(
            track("x1", "Tum Hi Ho", "Arijit Singh", listOf("Arijit Singh"), playCount = 1000L),
            2,
            "p1",
        )
        val ctx = RankContext(
            engagement = mapOf("x1" to 0.9),
            artistAffinity = mapOf("arijit singh" to 1.5),
        )
        val ranked = rankRows(plan, listOf(row), ctx)
        assertEquals(1, ranked.size)
        val pr = 0.91.pow(2)
        val qm = 1.0
        val precision = 1.0
        val am = 0.0
        val pers = 1.5 / 2.5
        val eng = minOf(1.2, 0.9)
        val qual = minOf(1.0, log10(1000.0) / 9.0) + 0.15 + 0.15
        val expected = 3.0 * pr +
            2.5 * qm * (0.55 + 0.45 * precision) +
            2.0 * am +
            1.0 * pers +
            1.2 * eng +
            0.5 * qual
        assertEquals(expected, ranked[0].score, 1e-9)
        assertEquals(0.0, ranked[0].artistMatch)
        assertEquals(1.0, ranked[0].queryMatch)

        // provider rank decay floor 0.15 at rank 30
        val deep = Candidate(track("deep", "Tum Hi Ho", "Arijit Singh", listOf("Arijit Singh"), playCount = 1000L), 30, "p1")
        val deepRanked = rankRows(plan, listOf(deep), ctx.copy(engagement = emptyMap(), artistAffinity = emptyMap()))
        val deepExpected = 3.0 * 0.15 + 2.5 * 1.0 + 0.5 * (minOf(1.0, log10(1000.0) / 9.0) + 0.15 + 0.15)
        assertEquals(deepExpected, deepRanked[0].score, 1e-9)

        // quality: no playCount, no 320, previewOnly -> only no preview component? previewOnly=true => 0
        val stripped = Candidate(
            track("q0", "Tum Hi Ho", "Arijit Singh", listOf("Arijit Singh"), playCount = null, has320 = false, source = TrackSource.ITUNES, previewOnly = true),
            0,
            "p1",
        )
        val bareScore = rankRows(plan, listOf(stripped)).single().score
        assertEquals(3.0 * 1.0 + 2.5 * 1.0, bareScore, 1e-9)

        // lyric bonus = 1.0·V1 + 2.0·V2
        val lyricPlan = planSearch("hum tere bin ab reh nahi sakte")
        assertEquals("lyric_fragment", lyricPlan.kind)
        val lyricRow = Candidate(
            thhPool[0].copy(artistsFull = listOf("Mithoon", "Arijit Singh")),
            2,
            "p1",
        )
        val noVerdict = rankRows(lyricPlan, listOf(lyricRow)).single()
        val withVerdict = rankRows(
            lyricPlan,
            listOf(lyricRow),
            lyricVerdicts = mapOf("saavn-1" to LyricVerdict(true, "Hum tere bin ab reh nahi sakte")),
        ).single()
        assertEquals(2.0, withVerdict.score - noVerdict.score, 1e-9)
        assertEquals(SearchReasonCode.LYRIC_MATCH, withVerdict.reasonCode)
        // V1 snippet echo = 1 of 6 distinctive tokens ("tere")
        assertEquals(1.0 / 6.0, snippetEcho(lyricPlan, lyricRow), 1e-9)
        assertEquals(SearchReasonCode.PROVIDER_TOP, noVerdict.reasonCode)
    }

    @Test
    @DisplayName("B15: artistContains prefix-only word boundary; full credits/featured; precision; muted −0.5")
    fun b15ArtistBoundaryPrecisionMute() {
        assertTrue(artistContains("atif aslam", "atif aslam"))
        assertTrue(artistContains("muhammad atif aslam", "atif aslam"))
        assertFalse(artistContains("atif aslam bd", "atif aslam"))
        assertFalse(artistContains("jyotica tangri", "atif aslam"))
        assertFalse(artistContains("madhuri dixit", "mad"))
        assertTrue(artistContains("mad", "mad"))
        assertFalse(artistContains("", "atif aslam"))
        assertFalse(artistContains("atif aslam", ""))

        // FULL artist list matching: lyricist-only loses to Arijit credit
        val plan = planSearch("apna bana le arijit singh")
        assertEquals("artist_title", plan.kind)
        assertEquals(listOf("arijit singh"), plan.artistTokens)
        val x1 = Candidate(track("x1", "Apna Bana Le", "Amitabh Bhattacharya", listOf("Amitabh Bhattacharya")), 0, "p1")
        val x2 = Candidate(track("x2", "Apna Bana Le", "Arijit Singh, Sachin-Jigar", listOf("Arijit Singh", "Sachin-Jigar")), 0, "p1")
        val ranked = rankRows(plan, listOf(x1, x2))
        assertEquals("x2", ranked[0].id)
        assertEquals(1.0, ranked.first { it.id == "x2" }.artistMatch)
        assertEquals(0.0, ranked.first { it.id == "x1" }.artistMatch)

        // featured credits count for artistMatch
        val feat = Candidate(
            track("f1", "Apna Bana Le", "Sachin-Jigar", listOf("Sachin-Jigar"), featuredArtists = listOf("Arijit Singh")),
            0,
            "p1",
        )
        val featRanked = rankRows(plan, listOf(feat)).single()
        assertEquals(1.0, featRanked.artistMatch)
        assertEquals(1.0, featRanked.queryMatch)

        // titlePrecision punishes title stuffing ("Tum Hi Ho Bandhu" vs exact)
        val titlePlan = planSearch("tum hi ho")
        val exact = Candidate(track("exact", "Tum Hi Ho"), 0, "p1")
        val stuffed = Candidate(track("stuffed", "Tum Hi Ho Bandhu"), 0, "p1")
        val titleRanked = rankRows(titlePlan, listOf(exact, stuffed))
        assertEquals("exact", titleRanked[0].id)
        assertEquals(1.0, titleRanked[0].queryMatch)
        assertEquals(1.0, titleRanked[1].queryMatch)
        // precision exact 1.0 vs 3/4 = 0.75 -> score diff 2.5*0.45*0.25
        assertEquals(2.5 * 0.45 * 0.25, titleRanked[0].score - titleRanked[1].score, 1e-9)

        // muted artist personalization = -0.5 (vs 0 unmuted, vs 0.8 with affinity 2.0)
        val artistRow = Candidate(
            track("m1", "Tum Hi Ho", "Pritam, Shreya Ghoshal", listOf("Pritam", "Shreya Ghoshal")),
            0,
            "p1",
        )
        val plain = rankRows(titlePlan, listOf(artistRow)).single().score
        val muted = rankRows(titlePlan, listOf(artistRow), RankContext(mutedArtists = setOf("shreya ghoshal"))).single().score
        assertEquals(-0.5, muted - plain, 1e-9)
        val loved = rankRows(titlePlan, listOf(artistRow), RankContext(artistAffinity = mapOf("shreya ghoshal" to 2.0))).single().score
        assertEquals(2.0 / 2.5, loved - plain, 1e-9)
        val both = rankRows(
            titlePlan,
            listOf(artistRow),
            RankContext(artistAffinity = mapOf("shreya ghoshal" to 2.0), mutedArtists = setOf("shreya ghoshal")),
        ).single().score
        assertEquals(-0.5, both - plain, 1e-9)

        // affinity capped at 2.5
        val atCap = rankRows(titlePlan, listOf(artistRow), RankContext(artistAffinity = mapOf("pritam" to 2.5))).single().score
        val overCap = rankRows(titlePlan, listOf(artistRow), RankContext(artistAffinity = mapOf("pritam" to 99.0))).single().score
        assertEquals(atCap, overCap, 1e-9)
        assertEquals(1.0, atCap - plain, 1e-9)
    }

    @Test
    @DisplayName("B16: disambiguation caps both axes, title-zero sink, rescue +0.75, deterministic sort (score desc, id asc)")
    fun b16DisambiguationAndSort() {
        // TS fixture: "tum hi ho arijit singh" with THH_POOL reversed
        val plan = planSearch("tum hi ho arijit singh")
        assertEquals("artist_title", plan.kind)
        val verified = verifySet(plan, listOf(Pool("p1", thhPool.reversed())))
        val ranked = rankRows(plan, verified.rows)
        val arijitIdx = ranked.mapIndexedNotNull { i, r -> if (r.artistsFull?.any { it.contains("Arijit") } == true) i else null }
        val otherIdx = ranked.mapIndexedNotNull { i, r -> if (r.artistsFull?.any { it.contains("Arijit") } != true) i else null }
        assertTrue(arijitIdx.isNotEmpty() && otherIdx.isNotEmpty())
        assertTrue(arijitIdx.min() < otherIdx.max())
        // every Arijit (am≥1 & qm≥0.5 here) outranks every other row
        assertTrue(arijitIdx.max() < otherIdx.min())

        // exact cap chain: full > am=0 title match > am≥1 title-zero
        val explicitPlan = planSearch("tum hi ho arijit singh")
        val full = Candidate(track("full", "Tum Hi Ho", "Arijit Singh", listOf("Arijit Singh"), playCount = 10L), 29, "p1")
        val amZero = Candidate(track("amzero", "Tum Hi Ho", "Other", listOf("Other"), playCount = 1_000_000_000L), 0, "p1")
        val artistOnly = Candidate(track("artistonly", "Different Song", "Arijit Singh", listOf("Arijit Singh"), playCount = 1_000_000_000L), 0, "p1")
        val ctx = RankContext(
            engagement = mapOf("amzero" to 1.2, "artistonly" to 1.2),
            artistAffinity = mapOf("other" to 2.5, "arijit singh" to 2.5),
        )
        val capped = rankRows(explicitPlan, listOf(amZero, artistOnly, full), ctx)
        assertEquals(listOf("full", "amzero", "artistonly"), capped.map { it.id })
        val fullScore = capped.first { it.id == "full" }.score
        val amZeroScore = capped.first { it.id == "amzero" }.score
        val artistOnlyScore = capped.first { it.id == "artistonly" }.score
        assertEquals(fullScore - 0.001, amZeroScore, 1e-9)
        // titleOnlyCap is computed before the am=0 cap mutation (exact TS port),
        // so the title-zero artist row lands on the same cap.
        assertEquals(fullScore - 0.001, artistOnlyScore, 1e-9)

        // JUNK fixture "tu chaiye of atif aslam": title match beats O'Meri Laila / Kon Mayate
        val junkPlan = planSearch("tu chaiye of atif aslam")
        assertEquals("artist_title", junkPlan.kind)
        val junkVerified = verifySet(junkPlan, listOf(Pool("p1", junkPool)))
        val junkRanked = rankRows(junkPlan, junkVerified.rows)
        val idxTu = junkRanked.indexOfFirst { it.title == "Tu Chahiye" }
        val idxLaila = junkRanked.indexOfFirst { it.title == "O'Meri Laila" }
        val idxKon = junkRanked.indexOfFirst { it.title == "Kon Mayate" }
        assertTrue(idxTu >= 0 && idxLaila >= 0 && idxKon >= 0)
        assertTrue(idxTu < idxLaila)
        assertTrue(idxTu < idxKon)
        val laila = junkRanked[idxLaila]
        assertEquals(0.0, laila.queryMatch)
        assertEquals(1.0, laila.artistMatch)
        val tu = junkRanked[idxTu]
        assertEquals(0.0, tu.artistMatch)
        // ortho-aware coverage: "Tu Chahiye" hits both title tokens -> 1.0
        assertEquals(1.0, tu.queryMatch)
        for (r in junkRanked) {
            if (r.reasonCode == SearchReasonCode.MATCHES_SEARCH) {
                assertTrue(r.artistMatch >= 1 && r.queryMatch >= 0.5)
            }
        }

        // entity_artist: artist axis resolves; wrong-credit rows qm 0
        val artistPlan = planSearch("atif aslam")
        assertEquals("entity_artist", artistPlan.kind)
        val artistVerified = verifySet(artistPlan, listOf(Pool("p1", junkPool)))
        val artistRanked = rankRows(artistPlan, artistVerified.rows)
        assertTrue(artistRanked[0].artistMatch >= 1)
        assertEquals("O'Meri Laila", artistRanked[0].title)
        assertEquals(1.0, artistRanked[0].queryMatch)
        assertEquals(SearchReasonCode.MATCHES_SEARCH, artistRanked[0].reasonCode)
        assertTrue(artistRanked.filter { it.artistMatch == 0.0 }.all { it.queryMatch == 0.0 })

        // rescue promotion: +0.75 only when rescued && qm >= 0.5
        val plainPlan = planSearch("tum hi ho")
        val base = track("r-base", "Tum Hi Ho")
        val rescueTrack = track("r-rescue", "Tum Hi Ho", rescued = true, rescueRung = RescueRung.YOUTUBE)
        val baseScore = rankRows(plainPlan, listOf(Candidate(base, 1, "p1"))).single().score
        val rescueScore = rankRows(plainPlan, listOf(Candidate(rescueTrack, 1, "p1"))).single().score
        assertEquals(0.75, rescueScore - baseScore, 1e-9)
        val unrelated = track("u-rescue", "Different Title", rescued = true, rescueRung = RescueRung.YOUTUBE)
        val unrelatedBase = track("u-base", "Different Title")
        val u1 = rankRows(plainPlan, listOf(Candidate(unrelatedBase, 1, "p1"))).single().score
        val u2 = rankRows(plainPlan, listOf(Candidate(unrelated, 1, "p1"))).single().score
        assertEquals(0.0, u2 - u1, 1e-9)

        // deterministic tie-break: score equal -> id asc
        val a = Candidate(track("a", "Tum Hi Ho"), 0, "p1")
        val b = Candidate(track("b", "Tum Hi Ho"), 0, "p1")
        assertEquals(listOf("a", "b"), rankRows(plainPlan, listOf(b, a)).map { it.id })
        assertEquals(
            rankRows(plainPlan, listOf(b, a)).map { it.id to it.score },
            rankRows(plainPlan, listOf(a, b)).map { it.id to it.score },
        )
    }

    @Test
    @DisplayName("B17: closed reason vocab/lines + precedence LYRIC_MATCH > YOUR_PAST_CLICK > YOU_LISTEN > MATCHES_SEARCH > PROVIDER_TOP")
    fun b17Reasons() {
        assertEquals(5, SearchReasonCode.entries.size)
        assertEquals("Best match for your search", REASON_LINES[SearchReasonCode.MATCHES_SEARCH])
        assertEquals("Matches the lyric you typed", REASON_LINES[SearchReasonCode.LYRIC_MATCH])
        assertEquals("You listen to this artist a lot", REASON_LINES[SearchReasonCode.YOU_LISTEN])
        assertEquals("You chose this for this search before", REASON_LINES[SearchReasonCode.YOUR_PAST_CLICK])
        assertEquals("Top result from the catalog", REASON_LINES[SearchReasonCode.PROVIDER_TOP])

        val lyricPlan = planSearch("hum tere bin ab reh nahi sakte")
        val row = Candidate(thhPool[0], 3, "p1")
        val verdicts = mapOf("saavn-1" to LyricVerdict(true, "Hum tere bin ab reh nahi sakte"))
        // lyric beats everything
        val lyricFirst = rankRows(
            lyricPlan,
            listOf(row),
            RankContext(engagement = mapOf("saavn-1" to 1.2), artistAffinity = mapOf("mithoon" to 2.5)),
            verdicts,
        ).single()
        assertEquals(SearchReasonCode.LYRIC_MATCH, lyricFirst.reasonCode)
        // engagement beats personalization
        val clickFirst = rankRows(
            lyricPlan,
            listOf(row),
            RankContext(engagement = mapOf("saavn-1" to 0.5), artistAffinity = mapOf("mithoon" to 2.5)),
        ).single()
        assertEquals(SearchReasonCode.YOUR_PAST_CLICK, clickFirst.reasonCode)
        // personalization threshold 0.4 (affinity 1.0)
        val listen = rankRows(
            lyricPlan,
            listOf(row),
            RankContext(artistAffinity = mapOf("mithoon" to 1.0)),
        ).single()
        assertEquals(SearchReasonCode.YOU_LISTEN, listen.reasonCode)
        val notEnough = rankRows(
            lyricPlan,
            listOf(row),
            RankContext(artistAffinity = mapOf("mithoon" to 0.9)),
        ).single()
        assertEquals(SearchReasonCode.PROVIDER_TOP, notEnough.reasonCode)

        // lyric fragment without V2 but V1 >= 0.5 -> MATCHES_SEARCH (non-artist branch)
        val echoRow = Candidate(track("echo", "Hum Tere Bin", snippet = "Hum Tere Bin Reh Nahi Sakte"), 5, "p1")
        val echoRanked = rankRows(lyricPlan, listOf(echoRow)).single()
        assertTrue(snippetEcho(lyricPlan, echoRow) >= 0.5)
        assertEquals(SearchReasonCode.MATCHES_SEARCH, echoRanked.reasonCode)

        // entity_title: provider rank 0 (pr=1.0 >= 0.99) -> MATCHES_SEARCH; rank 1 -> PROVIDER_TOP
        val plainPlan = planSearch("tum hi ho")
        val top = rankRows(plainPlan, listOf(Candidate(track("top", "Tum Hi Ho"), 0, "p1"))).single()
        assertEquals(SearchReasonCode.MATCHES_SEARCH, top.reasonCode)
        val lower = rankRows(plainPlan, listOf(Candidate(track("lower", "Tum Hi Ho"), 1, "p1"))).single()
        assertEquals(SearchReasonCode.PROVIDER_TOP, lower.reasonCode)

        // artist plan: MATCHES_SEARCH requires both axes (am>=1 && qm>=0.5)
        val namedPlan = planSearch("apna bana le arijit singh")
        val good = Candidate(track("good", "Apna Bana Le", "Arijit Singh", listOf("Arijit Singh")), 0, "p1")
        val wrongTitle = Candidate(track("wrong", "Different Song", "Arijit Singh", listOf("Arijit Singh")), 0, "p1")
        val wrongArtist = Candidate(track("zero", "Apna Bana Le", "Other Singer", listOf("Other Singer")), 0, "p1")
        val namedRanked = rankRows(namedPlan, listOf(good, wrongTitle, wrongArtist))
        val byId = namedRanked.associateBy { it.id }
        assertEquals(SearchReasonCode.MATCHES_SEARCH, byId["good"]!!.reasonCode)
        assertFalse(byId["wrong"]!!.reasonCode == SearchReasonCode.MATCHES_SEARCH)
        assertFalse(byId["zero"]!!.reasonCode == SearchReasonCode.MATCHES_SEARCH)
        assertEquals(SearchReasonCode.PROVIDER_TOP, byId["wrong"]!!.reasonCode)
        assertEquals(SearchReasonCode.PROVIDER_TOP, byId["zero"]!!.reasonCode)

        // withReasonLines attaches fixed line + wire code
        val withLines = withReasonLines(namedRanked)
        val goodOut = withLines.first { it.id == "good" }
        assertEquals("Best match for your search", goodOut.reason)
        assertEquals("MATCHES_SEARCH", goodOut.reasonCode)
        assertNotNull(goodOut.reason)
        assertTrue(withLines.all { t -> REASON_LINES.values.contains(t.reason) })
    }

    private fun plan(
        kind: String = "browse",
        normalized: String = "x",
        tokens: List<String> = listOf("x"),
        titleTokens: List<String> = listOf("x"),
        artistTokens: List<String> = emptyList(),
        variants: List<String> = emptyList(),
        windows: List<String> = emptyList(),
        connectorTokens: List<String> = emptyList(),
        corrections: List<Correction> = emptyList(),
        raw: String = normalized,
    ) = SearchPlan(
        raw = raw,
        normalized = normalized,
        tokens = tokens,
        kind = kind,
        titleTokens = titleTokens,
        artistTokens = artistTokens,
        connectorTokens = connectorTokens,
        variants = variants,
        windows = windows,
        corrections = corrections,
        cacheKey = "q:$normalized|k:$kind",
        titleKey = "t:${titleTokens.joinToString(" ")}",
    )

    private fun row(id: String, poolRank: Int = 0, track: Track = track(id, "Song $id")): Candidate =
        Candidate(track, poolRank, "p1")

    @Test
    @DisplayName("B18: vibe bonus max 0.5·(1−|e−target|), targets 0.85/0.7/0.2, organic only, never lyrics")
    fun b18Vibe() {
        assertEquals(0.5, SEARCH_VIBE_MAX_BONUS)
        assertEquals(0.85, SEARCH_VIBE_TARGET_ENERGY["PEAK"])
        assertEquals(0.7, SEARCH_VIBE_TARGET_ENERGY["FLOW"])
        assertEquals(0.2, SEARCH_VIBE_TARGET_ENERGY["WIND_DOWN"])

        val peak = SessionVibe(0.85, 0.5)
        val rows = listOf(row("calm"), row("hype"))
        val energies = mapOf("calm" to 0.1, "hype" to 0.9)
        val energyOf: (Candidate) -> Double? = { energies[it.id] }

        val peakRanked = rankRows(plan(), rows, RankContext(sessionVibe = peak, energyOf = energyOf))
        assertEquals("hype", peakRanked[0].id)
        assertTrue(peakRanked[0].score - peakRanked[1].score > 0.3)
        // exact alignment formula
        val hypeBonus = 0.5 * (1.0 - abs(0.9 - 0.85))
        val calmBonus = 0.5 * (1.0 - abs(0.1 - 0.85))
        assertEquals(hypeBonus - calmBonus, peakRanked[0].score - peakRanked[1].score, 1e-9)

        val wind = SessionVibe(0.2, 0.5)
        val windRanked = rankRows(plan(), rows, RankContext(sessionVibe = wind, energyOf = energyOf))
        assertEquals("calm", windRanked[0].id)
        val calmWind = 0.5 * (1.0 - abs(0.1 - 0.2))
        val hypeWind = 0.5 * (1.0 - abs(0.9 - 0.2))
        assertEquals(calmWind - hypeWind, windRanked[0].score - windRanked[1].score, 1e-9)

        // bonus never exceeds maxBonus (perfect alignment => +0.5 exactly)
        val perfect = rankRows(
            plan(),
            listOf(row("a")),
            RankContext(sessionVibe = peak, energyOf = { peak.targetEnergy }),
        ).single().score
        val bare = rankRows(plan(), listOf(row("a"))).single().score
        assertEquals(0.5, perfect - bare, 1e-9)
        val aligned = rankRows(
            plan(),
            listOf(row("a")),
            RankContext(sessionVibe = peak, energyOf = { 0.3 }),
        ).single().score
        assertTrue(aligned - bare <= 0.5 + 1e-9)

        // lyric_fragment plans NEVER get the bonus
        val lyric = plan(kind = "lyric_fragment", normalized = "tu chaiye", tokens = listOf("tu", "chaiye"), titleTokens = listOf("tu", "chaiye"))
        val withVibe = rankRows(lyric, rows, RankContext(sessionVibe = peak, energyOf = energyOf)).map { it.id to it.score }
        val withoutVibe = rankRows(lyric, rows, RankContext(energyOf = energyOf)).map { it.id to it.score }
        assertEquals(withoutVibe, withVibe)

        // without sessionVibe ranking is byte-identical to legacy path
        val legacy = rankRows(plan(), rows, RankContext()).map { it.id to it.score }
        val wired = rankRows(plan(), rows, RankContext(energyOf = { 0.7 })).map { it.id to it.score }
        assertEquals(legacy, wired)

        // artist-zero rows can never ride the bonus past a title-matching row
        val named = plan(kind = "artist_title", artistTokens = listOf("real"), titleTokens = listOf("x"))
        val realMatch = Candidate(track("real-match", "Real x", "Real", listOf("Real")), 0, "p1")
        val junk = Candidate(track("junk", "Junk x", "Other Band", listOf("Other Band")), 0, "p1")
        val namedRanked = rankRows(
            named,
            listOf(realMatch, junk),
            RankContext(sessionVibe = peak, energyOf = { r -> if (r.id == "junk") 0.85 else 0.0 }),
        )
        assertEquals("real-match", namedRanked[0].id)
        // junk is not organic (artist=named, am=0) -> receives zero vibe bonus
        val junkBare = rankRows(named, listOf(junk)).single().score
        assertEquals(junkBare, namedRanked.first { it.id == "junk" }.score, 1e-9)
    }
}
