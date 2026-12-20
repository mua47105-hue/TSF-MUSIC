package com.tsf.music.core.mindbeat

import com.tsf.music.core.model.EventType
import com.tsf.music.core.model.ListenGrade
import com.tsf.music.core.model.SourceSurface
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.math.abs

/**
 * Wave 4 L2 lock tests — C10–C14, C16, C17 (+ partial correction anchors)
 * ported from `tests/ai/profile.test.ts`, `genre_capture_locks.test.ts`
 * and `flow_locks.test.ts`.
 */
class MindbeatProfileTest {
    private val day = 86_400_000L
    private val now = localTime(2025, 5, 15, 12, 0) // June 15 2025, Sunday

    // ── fixture helpers (tests/ai/corpus.ts) ────────────────────────────

    private fun listenOf(
        trackId: String,
        artist: String,
        startedTs: Long,
        sessionId: String,
        ratio: Double,
        energy: Double = 0.5,
        valence: Double = 0.5,
        genre: String? = null,
        language: String? = null,
        year: Int? = null,
        grade: ListenGrade? = null,
        skipBucket: Int? = null,
        explorationSlot: Boolean = false,
        wasRecommended: Boolean = false,
        completionRatio: Double = ratio,
    ): ListenRecord {
        val durationMs = 210_000.0
        val computedGrade = grade ?: when {
            ratio >= 0.95 -> ListenGrade.COMPLETED
            ratio >= 0.75 -> ListenGrade.LATE_SKIP
            ratio >= 0.3 -> ListenGrade.MID_SKIP
            ratio < 5.0 / 210.0 -> ListenGrade.INSTANT_REJECT
            else -> ListenGrade.EARLY_SKIP
        }
        return ListenRecord(
            trackId = trackId,
            artist = artist,
            title = "Song $trackId",
            language = language,
            genre = genre,
            year = year,
            energy = energy,
            valence = valence,
            sessionId = sessionId,
            surface = SourceSurface.USER_QUEUE,
            startedTs = startedTs,
            listenedMs = Math.round(durationMs * ratio).toDouble(),
            durationMs = durationMs,
            completionRatio = completionRatio,
            grade = computedGrade,
            skipBucket = skipBucket ?: maxOf(1, minOf(10, kotlin.math.ceil(ratio * 10.0).toInt())),
            wasRecommended = wasRecommended,
            explorationSlot = explorationSlot,
        )
    }

    private fun sessionsFor(listens: List<ListenRecord>): List<SessionRecord> {
        val byId = LinkedHashMap<String, SessionRecord>()
        for (l in listens) {
            val cur = byId[l.sessionId]
            if (cur == null) {
                byId[l.sessionId] = SessionRecord(
                    id = l.sessionId,
                    startTs = l.startedTs,
                    daypart = BlockName.EVENING,
                    dayKind = DayKind.WEEKDAY,
                    trackCount = 1,
                    totalListenMs = l.listenedMs,
                )
            } else {
                byId[l.sessionId] = cur.copy(
                    trackCount = cur.trackCount + 1,
                    totalListenMs = cur.totalListenMs + l.listenedMs,
                )
            }
        }
        return byId.values.toList()
    }

    private fun fourCommunityLedger(
        sessionsPerCommunity: Int,
        nowTs: Long,
    ): Pair<List<ListenRecord>, List<SessionRecord>> {
        val communities = listOf(
            listOf("arijit singh", "shreya ghoshal", "pritam", "jubin nautiyal"),
            listOf("diljit dosanjh", "ap dhillon", "guru randhawa", "karan aujla"),
            listOf("eminem", "linkin park", "imagine dragons", "drake"),
            listOf("nusrat fateh ali khan", "kailash kher", "rekha bhardwaj"),
        )
        val rand = seededRandom(42)
        val listens = mutableListOf<ListenRecord>()
        val sessions = mutableListOf<SessionRecord>()
        val start = nowTs - 30 * day
        var sessionIdx = 0
        for (c in 0 until 4) {
            for (s in 0 until sessionsPerCommunity) {
                val sessionId = "s-${sessionIdx++}"
                val startTs = start + (c * 5000 + s * 150) * 60_000L
                sessions.add(
                    SessionRecord(
                        id = sessionId,
                        startTs = startTs,
                        daypart = BlockName.EVENING,
                        dayKind = DayKind.WEEKDAY,
                        trackCount = 8,
                        totalListenMs = 8 * 200_000.0,
                    ),
                )
                var prevArtist = -1
                for (i in 0 until 8) {
                    var artistIdx = kotlin.math.floor(rand() * communities[c].size).toInt()
                    if (artistIdx == prevArtist) artistIdx = (artistIdx + 1) % communities[c].size
                    prevArtist = artistIdx
                    val artist = communities[c][artistIdx]
                    val outsider = rand() < 0.04
                    val finalArtist = if (outsider) communities[(c + 1) % 4][0] else artist
                    val trackNum = kotlin.math.floor(rand() * 6).toInt()
                    val ratio = if (rand() < 0.8) 1.0 else 0.4
                    val energy = 0.3 + c * 0.15 + rand() * 0.1
                    val valence = 0.3 + rand() * 0.3
                    listens.add(
                        listenOf(
                            "t-${finalArtist.replace(Regex("\\s+"), "-")}-$trackNum",
                            finalArtist,
                            startTs + i * 220_000L,
                            sessionId,
                            ratio,
                            energy = energy,
                            valence = valence,
                        ),
                    )
                }
            }
        }
        listens.sortBy { it.startedTs }
        return listens to sessions
    }

    // ── C10 ─────────────────────────────────────────────────────────────

    @Test
    @DisplayName("C10: half-lives exact and decay = w·0.5^(age/hl) lazy at read")
    fun c10HalfLivesAndDecay() {
        assertEquals(180.0, HalfLife.HEART)
        assertEquals(45.0, HalfLife.ARTIST)
        assertEquals(60.0, HalfLife.GENRE)
        assertEquals(90.0, HalfLife.LANGUAGE)
        assertEquals(120.0, HalfLife.ERA)
        assertEquals(30.0, HalfLife.DAYPART_CELL)
        assertEquals(180.0, HalfLife.SKIP_PROFILE)
        assertEquals(60.0, HalfLife.COPLAY_EDGE)
        assertEquals(21.0, HalfLife.SOURCE_TRUST)
        assertEquals(30.0, HalfLife.BANDIT_ARM)

        assertEquals(1.0, decay(1.0, 0.0, 45.0))
        assertEquals(0.5, decay(1.0, 45.0, 45.0), 1e-12)
        assertEquals(0.25, decay(1.0, 90.0, 45.0), 1e-12)
        assertEquals(1.0, decay(1.0, -10.0, 45.0)) // negative age clamped to 0
        assertEquals(0.75, decay(0.75, 500.0, 0.0)) // non-positive half-life no-op
        assertEquals(2.0 * Math.pow(0.5, 30.0 / 180.0), decay(2.0, 30.0, 180.0), 1e-12)

        // Lazy at read: stored raw weights never decay in place; topArtists
        // applies heart-tier (180d) for heart/onboarding vs artist-tier (45d).
        val oldTs = now - 180 * day
        val listens = listOf(
            listenOf("t1", "heart artist", now - 10 * day, "s1", 1.0),
            listenOf("t2", "organic artist", now - 10 * day, "s1", 1.0),
        )
        val heartEvent = LedgerEvent(
            id = "e1", ts = oldTs, type = EventType.TRACK_LIKE, sessionId = "s1",
            trackId = "t1", payload = mapOf("artist" to "heart artist"),
        )
        val p = buildProfile(listens, listOf(heartEvent), sessionsFor(listens), BuildOptions(now = now))
        assertEquals(5.2, p.artists["heart artist"]!!.w, 1e-12) // 4.0 heart + 2.0*.6 complete
        val top = topArtists(p, now, 10).associate { it.artist to it.w }
        val heartEff = 5.2 * Math.pow(0.5, 10.0 / 180.0)
        val organicEff = 1.2 * Math.pow(0.5, 10.0 / 45.0)
        assertEquals(Math.sqrt(heartEff), top["heart artist"]!!, 1e-12)
        assertEquals(Math.sqrt(organicEff), top["organic artist"]!!, 1e-12)
        // Stored raw weight is untouched by read-time decay.
        assertEquals(5.2, p.artists["heart artist"]!!.w, 1e-12)
        // Muted artists filter out of topArtists.
        p.corrections.mutedArtists.add("heart artist")
        assertNull(topArtists(p, now, 10).find { it.artist == "heart artist" })
    }

    // ── C11 ─────────────────────────────────────────────────────────────

    @Test
    @DisplayName("C11: daypart blocks/weekend shift; calibration after day 14 with ≥60 listens median ±90 clamp")
    fun c11BlocksAndCalibration() {
        // Weekday 5-11-16-20-24-0-5
        val mon = localTime(2025, 5, 16, 0, 0) // June 16 2025 Monday
        assertEquals(BlockName.LATE_NIGHT, blockOf(localTime(2025, 5, 16, 0, 0)))
        assertEquals(BlockName.MORNING, blockOf(localTime(2025, 5, 16, 5, 0)))
        assertEquals(BlockName.AFTERNOON, blockOf(localTime(2025, 5, 16, 11, 0)))
        assertEquals(BlockName.EVENING, blockOf(localTime(2025, 5, 16, 16, 0)))
        assertEquals(BlockName.NIGHT, blockOf(localTime(2025, 5, 16, 20, 0)))
        assertTrue(mon > 0)
        // Weekend +2h
        assertEquals(BlockName.NIGHT, blockOf(localTime(2025, 5, 14, 1, 0))) // Saturday 01:00
        assertEquals(BlockName.LATE_NIGHT, blockOf(localTime(2025, 5, 14, 2, 0)))
        assertEquals(BlockName.MORNING, blockOf(localTime(2025, 5, 14, 7, 0)))
        assertEquals(BlockName.EVENING, blockOf(localTime(2025, 5, 14, 18, 0)))

        // 60 weekday listens spread 30d: 30 at 05:00, 30 at 06:30 (median idx 30
        // lands on 06:30 → +90min, clamped edge). Weekend listens at 08:00
        // within ±90min of weekend morning edge 7 → +60min.
        val listens = mutableListOf<ListenRecord>()
        for (i in 0 until 30) {
            val tsA = mon - (25 - i % 20) * day + 5 * 3_600_000L
            val tsB = mon - (24 - i % 20) * day + 6 * 3_600_000L + 30 * 60_000L
            listens.add(listenOf("ta$i", "artist a", tsA, "s-w$i", 1.0))
            listens.add(listenOf("tb$i", "artist b", tsB, "s-w$i", 1.0))
        }
        // Make sure all timestamps are weekdays (shift weekends to the next Monday window).
        val weekdayListens = listens.map { l ->
            if (dayKindOf(l.startedTs) == DayKind.WEEKEND) l.copy(startedTs = l.startedTs - 2 * day) else l
        }
        // Weekend listens: 10 at Saturday 08:00 (median 8.0 vs weekend morning 7 → +60).
        val saturday = localTime(2025, 5, 14, 8, 0)
        val weekendListens = (0 until 10).map {
            listenOf("wk$it", "weekend artist", saturday - (it % 3) * 7 * day, "s-we$it", 1.0)
        }
        val all = weekdayListens + weekendListens
        val sessions = sessionsFor(all)
        val p = buildProfile(all, emptyList(), sessions, BuildOptions(now = now))
        assertEquals(90, p.boundaries.weekday[BlockName.MORNING])
        assertEquals(60, p.boundaries.weekend[BlockName.MORNING])
        assertNull(p.boundaries.weekday[BlockName.EVENING])

        // Not before day 14: all listens within 13 days → empty boundaries.
        val young = (0 until 70).map { i ->
            listenOf("y$i", "a", now - (i % 13) * day + 6 * 3_600_000L + 30 * 60_000L, "sy$i", 1.0)
        }
        assertTrue(buildProfile(young, emptyList(), sessionsFor(young), BuildOptions(now = now)).boundaries.weekday.isEmpty())

        // <60 listens: 59 over 20 days → empty boundaries.
        val few = (0 until 59).map { i ->
            listenOf("f$i", "a", now - (i % 20) * day + 6 * 3_600_000L + 30 * 60_000L, "sf$i", 1.0)
        }
        assertTrue(buildProfile(few, emptyList(), sessionsFor(few), BuildOptions(now = now)).boundaries.weekday.isEmpty())

        // Offset <15min is not applied (05:07 → +7min).
        val tiny = (0 until 61).map { i ->
            // Use weekdays only so `morning` median is unambiguous.
            val base = mon - (i % 20) * day
            listenOf("t$i", "a", base + 5 * 3_600_000L + 7 * 60_000L, "st$i", 1.0)
        }
        val tinyFiltered = tiny.map { l ->
            if (dayKindOf(l.startedTs) == DayKind.WEEKEND) l.copy(startedTs = l.startedTs - 2 * day) else l
        }
        val tinyP = buildProfile(tinyFiltered, emptyList(), sessionsFor(tinyFiltered), BuildOptions(now = now))
        assertNull(tinyP.boundaries.weekday[BlockName.MORNING])
    }

    // ── C12 ─────────────────────────────────────────────────────────────

    @Test
    @DisplayName("C12: genre/language/era/mood evidence weights; captured weight positive-only; proxy w>0.5")
    fun c12EvidenceWeights() {
        assertEquals(1.1, CAPTURED_GENRE_WEIGHT)
        assertEquals(Onboarding.GENRE_SEED_WEIGHT * 0.5, CAPTURED_GENRE_WEIGHT)

        // Captured weight = blame-split genre bump + 1.1 for COMPLETED.
        val completed = listenOf("t-g", "artist a", now - day, "s1", 1.0, genre = "bollywood")
        val p = buildProfile(listOf(completed), emptyList(), emptyList(), BuildOptions(now = now))
        assertEquals(2.0 * 0.3 + CAPTURED_GENRE_WEIGHT, p.genres["bollywood"]!!.w, 1e-12)

        // INSTANT_REJECT never earns the captured bump (only the blame-split bump).
        val skip = listenOf("t-s", "artist a", now - day, "s1", 0.02, genre = "bollywood")
        assertEquals(ListenGrade.INSTANT_REJECT, skip.grade)
        val ps = buildProfile(listOf(skip), emptyList(), emptyList(), BuildOptions(now = now))
        assertEquals(-3.0 * 0.3, ps.genres["bollywood"]!!.w, 1e-12)

        // Removing genre changes ONLY the genres map.
        val withGenre = listenOf("t-1", "arijit singh", now - day, "s1", 1.0, genre = "pop")
        val withoutGenre = withGenre.copy(genre = null)
        val sessions = listOf(
            SessionRecord("s1", now - day, daypart = BlockName.EVENING, dayKind = DayKind.WEEKDAY, trackCount = 1, totalListenMs = 210000.0),
        )
        val pWith = buildProfile(listOf(withGenre), emptyList(), sessions, BuildOptions(now = now))
        val pWithout = buildProfile(listOf(withoutGenre), emptyList(), sessions, BuildOptions(now = now))
        assertNotNull(pWith.genres["pop"])
        assertNull(pWithout.genres["pop"])
        assertEquals(pWith.artists.toString(), pWithout.artists.toString())
        assertEquals(pWith.proxy, pWithout.proxy)
        val cellKey = "${blockOf(withGenre.startedTs).wire}|${dayKindOf(withGenre.startedTs).wire}"
        assertNotNull(pWith.daypart[cellKey])
        assertEquals(pWith.daypart[cellKey]!!.energyMean, pWithout.daypart[cellKey]!!.energyMean)
        assertEquals(pWith.sessionCount, pWithout.sessionCount)

        // Language w*0.4+0.2; era w*0.3; missing language adds nothing.
        val langListen = listenOf("t-l", "artist a", now - day, "s1", 1.0, language = "Hindi", year = 1995)
        val pl = buildProfile(listOf(langListen), emptyList(), emptyList(), BuildOptions(now = now))
        assertEquals(2.0 * 0.4 + 0.2, pl.languages["hindi"]!!.w, 1e-12)
        assertEquals(2.0 * 0.3, pl.eras["90s"]!!.w, 1e-12)
        assertFalse(pl.languages.containsKey("unknown"))
        val noLang = listenOf("t-n", "artist a", now - day, "s1", 1.0)
        val pn = buildProfile(listOf(noLang), emptyList(), emptyList(), BuildOptions(now = now))
        assertEquals(0, pn.languages.size)
        assertEquals(2.0 * 0.3, pn.eras["pre80s"]!!.w, 1e-12)
        val midSkipLang = listenOf("t-m", "artist a", now - day, "s1", 0.43, language = "English")
        val pm = buildProfile(listOf(midSkipLang), emptyList(), emptyList(), BuildOptions(now = now))
        assertEquals(-0.5 * 0.4 + 0.2, pm.languages["english"]!!.w, 1e-12)

        // Mood pseudo-genres: moodW = w * split.mood * 0.5; valence variants ×0.6.
        val high = listenOf("t-h", "artist a", now - day, "s1", 1.0, energy = 0.7, valence = 0.7)
        val ph = buildProfile(listOf(high), emptyList(), emptyList(), BuildOptions(now = now))
        val moodW = 2.0 * 0.1 * 0.5
        assertEquals(moodW, ph.genres["__high_energy"]!!.w, 1e-12)
        assertEquals(moodW * 0.6, ph.genres["__positive"]!!.w, 1e-12)
        assertNull(ph.genres["__low_energy"])
        assertNull(ph.genres["__melancholy"])

        val low = listenOf("t-low", "artist a", now - day, "s1", 1.0, energy = 0.3, valence = 0.3)
        val plow = buildProfile(listOf(low), emptyList(), emptyList(), BuildOptions(now = now))
        assertEquals(moodW, plow.genres["__low_energy"]!!.w, 1e-12)
        assertEquals(moodW * 0.6, plow.genres["__melancholy"]!!.w, 1e-12)
        val mid = listenOf("t-mid", "artist a", now - day, "s1", 1.0, energy = 0.5, valence = 0.5)
        val pmid = buildProfile(listOf(mid), emptyList(), emptyList(), BuildOptions(now = now))
        assertNull(pmid.genres["__high_energy"])
        assertNull(pmid.genres["__low_energy"])
        assertNull(pmid.genres["__positive"])
        assertNull(pmid.genres["__melancholy"])

        // Proxy stats only from w > 0.5 listens: COMPLETED 2.0 counts; LATE_SKIP
        // exactly 0.5 does NOT; MID_SKIP (negative) does not.
        val proxyListens = listOf(
            listenOf("p1", "artist a", now - day, "s1", 1.0, energy = 0.2, valence = 0.4),
            listenOf("p2", "artist a", now - day, "s1", 1.0, energy = 0.8, valence = 0.8),
            listenOf("p3", "artist a", now - day, "s1", 0.8, energy = 0.1, valence = 0.1),
            listenOf("p4", "artist a", now - day, "s1", 0.4, energy = 0.95, valence = 0.95),
        )
        val pp = buildProfile(proxyListens, emptyList(), emptyList(), BuildOptions(now = now))
        assertEquals(0.5, pp.proxy.energyPref.mean, 1e-12)
        assertEquals(0.3, pp.proxy.energyPref.std, 1e-12) // sqrt(((0.3)^2*2)/2) = 0.3
        assertEquals(0.6, pp.proxy.valencePref.mean, 1e-12)
        assertEquals(0.2, pp.proxy.valencePref.std, 1e-12)
        assertEquals(0.5, pp.proxy.tempoDist.slow, 1e-12)
        assertEquals(0.0, pp.proxy.tempoDist.mid, 1e-12)
        assertEquals(0.5, pp.proxy.tempoDist.fast, 1e-12)

        // Default cold proxy when no qualifying listens.
        val cold = buildProfile(emptyList(), emptyList(), emptyList(), BuildOptions(now = now))
        assertEquals(0.5, cold.proxy.energyPref.mean)
        assertEquals(0.2, cold.proxy.energyPref.std)
        assertEquals(0.34, cold.proxy.tempoDist.slow)
        assertEquals(0.33, cold.proxy.tempoDist.mid)
        assertEquals(0.33, cold.proxy.tempoDist.fast)
    }

    // ── C13 ─────────────────────────────────────────────────────────────

    private fun flowProfile(
        chain: List<String>,
        repeats: Int = 1,
        baseNow: Long = now,
        profileNow: Long = baseNow,
    ): TasteProfile {
        val listens = mutableListOf<ListenRecord>()
        for (r in 0 until repeats) {
            chain.forEachIndexed { i, id ->
                listens.add(
                    listenOf(
                        id,
                        "artist-$id",
                        baseNow - 3 * day + i * 200_000L + r * 1_000_000L,
                        "sflow",
                        1.0,
                    ),
                )
            }
        }
        val sessions = listOf(
            SessionRecord(
                id = "sflow",
                startTs = baseNow - 3 * day,
                daypart = BlockName.EVENING,
                dayKind = DayKind.WEEKDAY,
                trackCount = chain.size,
                totalListenMs = chain.size * 210_000.0,
            ),
        )
        return buildProfile(listens, emptyList(), sessions, BuildOptions(now = profileNow))
    }

    @Test
    @DisplayName("C13: co-play undirected damped; FLOW directed, self-transitions excluded, daypart ×1.25 bonus, caps/floor")
    fun c13CoplayAndFlow() {
        assertEquals(0.02, Flow.EDGE_WEIGHT_FLOOR)
        assertEquals(3000, Flow.GLOBAL_EDGE_CAP)
        assertEquals(8, Flow.OUT_EDGE_CAP)
        assertEquals(2, Flow.DAYPART_BONUS_MIN_COUNT)
        assertEquals(1.25, Flow.DAYPART_BONUS_MULTIPLIER)

        // A→B exists; B→A does not; undirected coplay has both directions.
        val p = flowProfile(listOf("t-a", "t-b"))
        assertTrue((p.flowTracks["t-a"]?.get("t-b") ?: 0.0) > 0.0)
        assertNull(p.flowTracks["t-b"]?.get("t-a"))
        assertNotNull(p.coplayTracks["t-a"]?.get("t-b"))
        assertNotNull(p.coplayTracks["t-b"]?.get("t-a"))

        // Exact weight formula: decay(1, ageDays, 60) / (1 + log2(playsA+playsB)).
        val bTs = now - 3 * day + 200_000L
        val ageDays = (now - bTs).toDouble() / day
        val expectedOnce = decay(1.0, ageDays, 60.0) / (1.0 + kotlin.math.log2(2.0))
        assertEquals(expectedOnce, p.flowTracks["t-a"]!!["t-b"]!!, 1e-12)
        assertEquals(expectedOnce, p.coplayTracks["t-a"]!!["t-b"]!!, 1e-12)

        // Self-transitions (replays) never create flow edges.
        val self = flowProfile(listOf("t-a", "t-a", "t-a"))
        assertNull(self.flowTracks["t-a"]?.get("t-a"))
        assertTrue(self.flowTracks.isEmpty())

        // Daypart bonus bakes into edges repeated ≥2× in one cell.
        val once = flowProfile(listOf("t-a", "t-b"), 1)
        val twice = flowProfile(listOf("t-a", "t-b"), 2)
        val wOnce = once.flowTracks["t-a"]!!["t-b"]!!
        val wTwice = twice.flowTracks["t-a"]!!["t-b"]!!
        assertTrue(wTwice > wOnce, "wTwice=$wTwice wOnce=$wOnce")
        assertTrue(wTwice > wOnce * 1.2, "wTwice=$wTwice wOnce=$wOnce")
        // Damping doubles plays → damp 1+log2(4)=3; two observations + 1.25 bonus.
        val b2Ts1 = now - 3 * day + 200_000L
        val b2Ts2 = now - 3 * day + 1_200_000L
        val expectedTwice = (
            decay(1.0, (now - b2Ts1) / day.toDouble(), 60.0) +
                decay(1.0, (now - b2Ts2) / day.toDouble(), 60.0)
            ) / (1.0 + kotlin.math.log2(4.0)) * 1.25
        assertEquals(expectedTwice, wTwice, 1e-12)

        // Floor: edges older than decay < 0.02 are pruned entirely.
        // Pair observed 3d before `now`; profile evaluated 400d later → 403d
        // old → 0.5^(403/60) ≈ 0.0095 < 0.02 → pruned from both graphs.
        val old = flowProfile(listOf("t-a", "t-b"), 1, baseNow = now, profileNow = now + 400 * day)
        assertTrue(old.flowTracks.isEmpty())
        assertTrue(old.coplayTracks.isEmpty())

        // Per-node top-8 cap: 12 fan-out successors from one seed across
        // distinct sessions, strongest-by-weight then stable key order.
        val fanListens = mutableListOf<ListenRecord>()
        val fanSessions = mutableListOf<SessionRecord>()
        for (i in 0 until 12) {
            val sid = "sf-$i"
            val base = now - 3 * day + i * 60_000L
            fanSessions.add(
                SessionRecord(sid, base, daypart = BlockName.EVENING, dayKind = DayKind.WEEKDAY, trackCount = 2, totalListenMs = 2 * 210_000.0),
            )
            fanListens.add(listenOf("t-seed", "artist-seed", base, sid, 1.0))
            fanListens.add(listenOf("t-out-$i", "artist-out-$i", base + 200_000L, sid, 1.0))
        }
        val capped = buildProfile(fanListens, emptyList(), fanSessions, BuildOptions(now = now))
        val outs = capped.flowTracks["t-seed"]?.keys?.toList() ?: emptyList()
        assertEquals(Flow.OUT_EDGE_CAP, outs.size)
        // Later timestamps decay less → strongest are out-11 down to out-4.
        assertEquals((11 downTo 4).map { "t-out-$it" }, outs)
        assertNull(capped.flowTracks["t-out-0"]?.get("t-seed"))
    }

    // ── C14 ─────────────────────────────────────────────────────────────

    @Test
    @DisplayName("C14: clusters — 3-iteration label propagation groups ≥2 deterministic; mood k-means k=4/6, 8 iters, 7 labels")
    fun c14ClustersAndMood() {
        // Label propagation requires ≥3 nodes.
        assertTrue(labelPropagation(mapOf("a" to mapOf("b" to 1.0), "b" to mapOf("a" to 1.0)), emptyMap()).isEmpty())

        // 4 planted communities recovered (14 sessions each).
        val (listens, sessions) = fourCommunityLedger(14, now)
        val p = buildProfile(listens, emptyList(), sessions, BuildOptions(now = now))
        val clusters = p.clusters.artistClusters
        assertTrue(clusters.size >= 3, "clusters=${clusters.size}")
        val communities = listOf(
            listOf("arijit singh", "shreya ghoshal", "pritam", "jubin nautiyal"),
            listOf("diljit dosanjh", "ap dhillon", "guru randhawa", "karan aujla"),
            listOf("eminem", "linkin park", "imagine dragons", "drake"),
            listOf("nusrat fateh ali khan", "kailash kher", "rekha bhardwaj"),
        )
        var recovered = 0
        for (community in communities) {
            val clusterIds = community.map { a -> clusters.find { it.artistIds.contains(a) }?.id }
            val counts = mutableMapOf<String, Int>()
            for (id in clusterIds) if (id != null) counts[id] = (counts[id] ?: 0) + 1
            val best = counts.values.maxOrNull() ?: 0
            if (best >= 3) recovered += 1
        }
        assertEquals(4, recovered)

        // Deterministic: same inputs → same clusters.
        val p2 = buildProfile(listens, emptyList(), sessions, BuildOptions(now = now))
        assertEquals(clusters.map { it.artistIds }, p2.clusters.artistClusters.map { it.artistIds })
        // Labels are title-cased, ids prefixed ac-, groups all ≥2.
        assertTrue(clusters.all { it.id.startsWith("ac-") && it.artistIds.size >= 2 })
        val arijitCluster = clusters.first { it.artistIds.contains("arijit singh") }
        assertEquals("Shreya Ghoshal", arijitCluster.label)
        assertTrue(arijitCluster.label.split(" ").all { it.first().isUpperCase() })

        // Mood k-means: <12 qualifying points → empty.
        val eleven = (0 until 11).map { i ->
            listenOf("t$i", "artist", now - day + i * 1000, "s1", 1.0)
        }
        assertTrue(moodKMeans(eleven).isEmpty())

        // 4 corners × 8 (32 pts → k=4): ≥3 cells, ≥3 labels, euphoric corner.
        val listensCorner = mutableListOf<ListenRecord>()
        val corners = listOf(0.15 to 0.2, 0.85 to 0.8, 0.2 to 0.85, 0.8 to 0.2)
        var idx = 0
        for ((e, v) in corners) {
            for (n in 0 until 8) {
                val i = idx++
                listensCorner.add(
                    listenOf(
                        "t-m$i", "artist $i", now - day + n * 240_000L, "s-m${i / 8}", 1.0,
                        energy = e + (n % 3) * 0.02, valence = v + (n % 3) * 0.02,
                    ),
                )
            }
        }
        val cells = moodKMeans(listensCorner)
        assertTrue(cells.size >= 3, "cells=${cells.size}")
        assertTrue(cells.map { it.label }.toSet().size >= 3)
        val euphoric = cells.find { it.energyCenter > 0.7 && it.valenceCenter > 0.6 }
        assertNotNull(euphoric)
        assertTrue(cells.all { it.trackIds.size >= 3 })
        assertEquals(cells, moodKMeans(listensCorner)) // deterministic

        // 6 clusters × 8 = 48 pts → k=6 (≥40 pts), all 6 cells kept.
        val sixClusters = listOf(0.1 to 0.1, 0.1 to 0.9, 0.5 to 0.1, 0.5 to 0.9, 0.9 to 0.1, 0.9 to 0.9)
        val listens6 = mutableListOf<ListenRecord>()
        var i6 = 0
        for ((e, v) in sixClusters) {
            for (n in 0 until 8) {
                val k = i6++
                listens6.add(
                    listenOf(
                        "t-k$k", "artist $k", now - day + n * 240_000L, "s-k$k", 1.0,
                        energy = e, valence = v,
                    ),
                )
            }
        }
        val cells6 = moodKMeans(listens6)
        assertEquals(6, cells6.size)
        assertEquals(48, cells6.sumOf { it.trackIds.size })
        assertEquals(cells6, moodKMeans(listens6))

        // 7 mood labels with exact energy/valence bounds.
        assertEquals("euphoric", moodLabel(0.65, 0.6))
        assertEquals("intense", moodLabel(0.65, 0.44))
        assertEquals("upbeat", moodLabel(0.45, 0.55))
        assertEquals("brooding", moodLabel(0.45, 0.44))
        assertEquals("serene", moodLabel(0.44, 0.55))
        assertEquals("melancholy", moodLabel(0.44, 0.44))
        assertEquals("balanced", moodLabel(0.65, 0.45))
        assertEquals("balanced", moodLabel(0.5, 0.5))
        assertEquals("balanced", moodLabel(0.64, 0.5))
    }

    // ── L2 corrections anchors (C15's owning decision/shuffle/focus gates land with L4/L5) ──

    @Test
    @DisplayName("L2 corrections: boost ×2 in artistAffinity, NOT_FOR_ME mutes track + -1.0 artist, HEART_CONTRADICT collapse")
    fun l2Corrections() {
        val listens = mutableListOf<ListenRecord>()
        for (i in 0 until 10) {
            listens.add(listenOf("t-x$i", "arijit singh", now - day + i * 240_000L, "s1", 1.0))
            listens.add(listenOf("t-y$i", "diljit dosanjh", now - day + i * 240_000L, "s1", 1.0))
        }
        val clean = buildProfile(listens, emptyList(), sessionsFor(listens), BuildOptions(now = now))
        val base = artistAffinity(clean, "arijit singh", now)
        assertTrue(base > 0.0)
        val boosted = buildProfile(
            listens, emptyList(), sessionsFor(listens),
            BuildOptions(
                now = now,
                corrections = Corrections(
                    mutedArtists = mutableListOf("arijit singh"),
                    mutedTracks = mutableListOf(),
                    boosts = mutableMapOf("diljit dosanjh" to 2.0),
                ),
            ),
        )
        assertEquals(listOf("arijit singh"), boosted.corrections.mutedArtists)
        assertEquals(artistAffinity(clean, "diljit dosanjh", now) * 2.0, artistAffinity(boosted, "diljit dosanjh", now), 1e-12)
        assertTrue(clean.corrections.boosts.isEmpty())

        // NOT_FOR_ME: track muted immediately + artist −1.0 correction bump.
        val nfmEvent = LedgerEvent(
            id = "e-nfm", ts = now - day, type = EventType.NOT_FOR_ME, sessionId = "s1",
            trackId = "t-hate", payload = mapOf("artist" to "arijit singh"),
        )
        val withNfm = buildProfile(listens, listOf(nfmEvent), sessionsFor(listens), BuildOptions(now = now))
        assertTrue(withNfm.corrections.mutedTracks.contains("t-hate"))
        assertEquals(clean.artists["arijit singh"]!!.w - 1.0, withNfm.artists["arijit singh"]!!.w, 1e-12)
        assertEquals(clean.artists["arijit singh"]!!.lastEventTs + 2 * day - 2 * day, withNfm.artists["arijit singh"]!!.lastEventTs)

        // Download (+2.5) and SINGALONG_DWELL (+1.0) are weak positive artist signals.
        val dl = LedgerEvent("e-dl", now - day, EventType.TRACK_DOWNLOAD, "s1", "t-d", payload = mapOf("artist" to "arijit singh"))
        val sing = LedgerEvent("e-sing", now - day, EventType.SINGALONG_DWELL, "s1", "t-d", payload = mapOf("artist" to "arijit singh", "openRatio" to 0.8))
        val withSignals = buildProfile(listens, listOf(dl, sing), sessionsFor(listens), BuildOptions(now = now))
        assertEquals(clean.artists["arijit singh"]!!.w + 2.5 + 1.0, withSignals.artists["arijit singh"]!!.w, 1e-12)

        // HEART_CONTRADICT: hearted track instant-skipped ×2 collapses heart to +1.0.
        val heartEvent = LedgerEvent(
            id = "e-h1", ts = now - 20 * day, type = EventType.TRACK_LIKE, sessionId = "s1",
            trackId = "t-loved", payload = mapOf("artist" to "arijit singh"),
        )
        val contradictListens = mutableListOf<ListenRecord>()
        contradictListens.add(listenOf("t-loved", "arijit singh", now - 10 * day, "s2", 0.005, grade = ListenGrade.INSTANT_REJECT))
        contradictListens.add(listenOf("t-loved", "arijit singh", now - 9 * day, "s3", 0.005, grade = ListenGrade.INSTANT_REJECT))
        for (i in 0 until 4) {
            contradictListens.add(listenOf("t-ok$i", "arijit singh", now - day + i * 240_000L, "s4", 1.0))
        }
        val withContradiction = buildProfile(contradictListens, listOf(heartEvent), sessionsFor(contradictListens), BuildOptions(now = now))
        val withoutHeart = buildProfile(contradictListens, emptyList(), sessionsFor(contradictListens), BuildOptions(now = now))
        assertEquals(1.0, withContradiction.artists["arijit singh"]!!.w - withoutHeart.artists["arijit singh"]!!.w, 1e-9)
    }

    // ── C16 ─────────────────────────────────────────────────────────────

    @Test
    @DisplayName("C16: seeds — artist 3.0 heart-tier 180d anchored first-seen, genre 2.2, firstSessionsExplore 5")
    fun c16Seeds() {
        assertEquals(3.0, Onboarding.SEED_WEIGHT)
        assertEquals(2.2, Onboarding.GENRE_SEED_WEIGHT)
        assertEquals(5, Onboarding.FIRST_SESSIONS_EXPLORE)

        val seedTs = now - 180 * day
        val opts = BuildOptions(
            now = now,
            onboardingSeeds = listOf("  Arijit   Singh  "),
            onboardingGenres = listOf("Punjabi"),
            onboardingSeedTs = seedTs,
        )
        val p = buildProfile(emptyList(), emptyList(), emptyList(), opts)
        val artist = p.artists["arijit singh"]!!
        assertEquals(3.0, artist.w)
        assertEquals(seedTs, artist.lastEventTs)
        assertEquals(1, artist.evidenceCount)
        assertEquals(AffinitySource.ONBOARDING, artist.source)
        val genre = p.genres["punjabi"]!!
        assertEquals(2.2, genre.w)
        assertEquals(seedTs, genre.lastEventTs)
        assertEquals(1, genre.evidenceCount)
        assertEquals(AffinitySource.ONBOARDING, genre.source)

        // Heart-tier decay (180d) applies at read: at exactly 180d old the
        // effective affinity is sqrt(3.0 * 0.5).
        assertEquals(Math.sqrt(1.5), artistAffinity(p, "arijit singh", now), 1e-12)
        assertEquals(Math.sqrt(3.0 * 0.5), topArtists(p, now, 10).first { it.artist == "arijit singh" }.w, 1e-12)

        // Re-seeding at a later `now` never immortalizes (raw weight stays 3.0,
        // lastEventTs stays at the FIRST-seen anchor).
        val later = buildProfile(emptyList(), emptyList(), emptyList(), opts.copy(now = now + 90 * day))
        assertEquals(3.0, later.artists["arijit singh"]!!.w)
        assertEquals(seedTs, later.artists["arijit singh"]!!.lastEventTs)
        assertEquals(Math.sqrt(3.0 * Math.pow(0.5, 270.0 / 180.0)), artistAffinity(later, "arijit singh", now + 90 * day), 1e-12)

        // firstSessionsExplore 5 gates epsilon: <5 → cold 0.5; ≥5 → mature 0.15.
        val fourSessions = (0 until 4).map { SessionRecord("s$it", now - it * day, daypart = BlockName.EVENING, dayKind = DayKind.WEEKDAY, trackCount = 1, totalListenMs = 1000.0) }
        assertEquals(0.5, buildProfile(emptyList(), emptyList(), fourSessions, BuildOptions(now = now)).exploration.epsilon)
        val fiveSessions = fourSessions + SessionRecord("s4", now - 4 * day, daypart = BlockName.EVENING, dayKind = DayKind.WEEKDAY, trackCount = 1, totalListenMs = 1000.0)
        assertEquals(0.15, buildProfile(emptyList(), emptyList(), fiveSessions, BuildOptions(now = now)).exploration.epsilon)
    }

    // ── C17 ─────────────────────────────────────────────────────────────

    @Test
    @DisplayName("C17: binge-then-abstain ratio (0.3,0.5); fresh artist leads >1.2×; daypart cells Jaccard <0.5; 4 communities recovered")
    fun c17BehaviouralProperties() {
        // Binge then abstain.
        val bingeTs = now - 60 * day
        val listens = mutableListOf<ListenRecord>()
        for (i in 0 until 20) listens.add(listenOf("t-a$i", "arijit singh", bingeTs + i * 240_000L, "s-binge", 1.0))
        for (i in 0 until 20) listens.add(listenOf("t-b$i", "shreya ghoshal", now - day + i * 240_000L, "s-recent", 1.0))
        val profile = buildProfile(listens, emptyList(), sessionsFor(listens), BuildOptions(now = now))
        val arijitAgeDays = (now - profile.artists["arijit singh"]!!.lastEventTs).toDouble() / day
        val shreyaAgeDays = (now - profile.artists["shreya ghoshal"]!!.lastEventTs).toDouble() / day
        val arijitEffective = decay(profile.artists["arijit singh"]!!.w, arijitAgeDays, 45.0)
        val shreyaEffective = decay(profile.artists["shreya ghoshal"]!!.w, shreyaAgeDays, 45.0)
        val ratio = arijitEffective / shreyaEffective
        assertTrue(ratio > 0.3 && ratio < 0.5, "ratio=$ratio")
        val arijit = topArtists(profile, now, 10).first { it.artist == "arijit singh" }
        val shreya = topArtists(profile, now, 10).first { it.artist == "shreya ghoshal" }
        assertTrue(arijit.w > 0.0)
        assertTrue(shreya.w / arijit.w > 1.2, "fresh lead ${shreya.w / arijit.w}")

        // Daypart matrix distinct sets per block (Jaccard < 0.5).
        val dpListens = mutableListOf<ListenRecord>()
        val dpSessions = mutableListOf<SessionRecord>()
        fun mkBlock(block: BlockName, hour: Int, artists: List<String>) {
            for (d in 0 until 7) {
                val baseDay = dayStartOf(now - (20 - d) * day)
                val ts = baseDay + hour * 3_600_000L
                val sid = "s-${block.wire}-$d"
                dpSessions.add(
                    SessionRecord(sid, ts, daypart = block, dayKind = DayKind.WEEKDAY, trackCount = 6, totalListenMs = 6 * 200_000.0),
                )
                artists.forEachIndexed { i, artist ->
                    dpListens.add(
                        listenOf("t-${block.wire}-${artist.replace(" ", "")}-$d-$i", artist, ts + i * 220_000L, sid, 1.0),
                    )
                }
            }
        }
        val morningArtists = listOf("diljit dosanjh", "ap dhillon", "guru randhawa")
        val nightArtists = listOf("arijit singh", "shreya ghoshal", "pritam")
        mkBlock(BlockName.MORNING, 8, morningArtists)
        mkBlock(BlockName.NIGHT, 22, nightArtists)
        val dpProfile = buildProfile(dpListens, emptyList(), dpSessions, BuildOptions(now = now))
        val morningCell = dpProfile.daypart["morning|weekday"]
        val nightCell = dpProfile.daypart["night|weekday"]
        assertNotNull(morningCell)
        assertNotNull(nightCell)
        assertTrue(morningCell!!.sessionCount >= 5)
        assertTrue(nightCell!!.sessionCount >= 5)
        val mArtists = morningCell.artistWeights.keys
        val nArtists = nightCell.artistWeights.keys
        val inter = mArtists.count { nArtists.contains(it) }.toDouble()
        val union = (mArtists + nArtists).toSet().size.toDouble()
        assertTrue(inter / union < 0.5, "jaccard=${inter / union}")
        val mTop = morningCell.artistWeights.entries.maxByOrNull { it.value }!!.key
        val nTop = nightCell.artistWeights.entries.maxByOrNull { it.value }!!.key
        assertTrue(mTop in morningArtists)
        assertTrue(nTop in nightArtists)

        // 4 planted communities recovered.
        val (clusterListens, clusterSessions) = fourCommunityLedger(14, now)
        val cp = buildProfile(clusterListens, emptyList(), clusterSessions, BuildOptions(now = now))
        val communities = listOf(
            listOf("arijit singh", "shreya ghoshal", "pritam", "jubin nautiyal"),
            listOf("diljit dosanjh", "ap dhillon", "guru randhawa", "karan aujla"),
            listOf("eminem", "linkin park", "imagine dragons", "drake"),
            listOf("nusrat fateh ali khan", "kailash kher", "rekha bhardwaj"),
        )
        val recovered = communities.count { community ->
            val counts = mutableMapOf<String, Int>()
            for (a in community) {
                val id = cp.clusters.artistClusters.find { it.artistIds.contains(a) }?.id ?: continue
                counts[id] = (counts[id] ?: 0) + 1
            }
            (counts.values.maxOrNull() ?: 0) >= 3
        }
        assertEquals(4, recovered)
        assertTrue(abs(1.0 - 1.0) < 1e-9)
    }
}
