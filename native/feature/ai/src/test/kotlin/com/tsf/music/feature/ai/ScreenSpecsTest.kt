package com.tsf.music.feature.ai

import com.tsf.music.core.model.ListeningStats
import com.tsf.music.core.model.PlayCountEntry
import com.tsf.music.core.model.ReasonCode
import com.tsf.music.core.model.TopArtist
import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

/**
 * F21 / F23 / F28 / F9 / F12 locks — behavior ports of the shipped
 * TypeScript screen specs and the invariant literals. Every test names
 * the invariant ID it locks.
 */
class ScreenSpecsTest {

    // ── F23 Wire ────────────────────────────────────────────────────────

    @Test
    @DisplayName("F23: the 5 pipeline stages and phase map are literal")
    fun wirePipelineStages() {
        assertEquals(
            listOf(
                "Understanding your vibe",
                "Hunting the catalog",
                "Scoring against your taste",
                "Polishing the sequence",
                "Naming the mix",
            ),
            WireSpec.STAGES,
        )
        assertEquals(0, WireSpec.stageForPhase("understanding"))
        assertEquals(1, WireSpec.stageForPhase("hunting"))
        assertEquals(1, WireSpec.stageForPhase("searching"))
        assertEquals(2, WireSpec.stageForPhase("curating"))
        assertEquals(2, WireSpec.stageForPhase("scoring"))
        assertEquals(3, WireSpec.stageForPhase("polishing"))
        assertEquals(4, WireSpec.stageForPhase("narrating"))
        assertEquals(5, WireSpec.stageForPhase("done"))
        assertTrue(WireSpec.stageDone(2, 1))
        assertFalse(WireSpec.stageDone(2, 2))
        assertTrue(WireSpec.stageActive(2, 2))
    }

    @Test
    @DisplayName("F23: hero, ON DEVICE kicker, idea chips and dispatch strings are exact")
    fun wireCopy() {
        assertEquals("MINDBEAT WIRE SERVICE · ON DEVICE · NEVER UPLOADED", WireSpec.KICKER)
        assertEquals("File a vibe.", WireSpec.HERO_LINE_1)
        assertEquals("Get the mix.", WireSpec.HERO_OUTLINE)
        assertEquals(
            listOf(
                "Arijit Singh heartbreak hits",
                "Punjabi gym bangers",
                "Lo-fi beats for late night study",
                "90s Bollywood romantic classics",
                "Eminem angry motivation",
            ),
            WireSpec.PROMPT_IDEAS.take(5),
        )
        assertEquals("MINDBEAT DISPATCH · GENERATED ON DEVICE", WireSpec.DISPATCH_KICKER)
        assertEquals("18 of 25 tracks", WireSpec.dispatchTracksLabel(18))
        assertEquals("SHUFFLE ▸", WireSpec.SHUFFLE_LABEL)
        assertEquals("SAVE TO CRATES", WireSpec.SAVE_LABEL)
    }

    @Test
    @DisplayName("F23: mood journeys and concert drift disclose the exact literals")
    fun wireMoodJourneysAndConcert() {
        assertEquals(
            listOf("ANXIOUS → CALM", "FLAT → LIFTED"),
            WireSpec.MOOD_JOURNEYS.map { it.label },
        )
        val first = WireSpec.MOOD_JOURNEYS.first()
        assertEquals(0.85, first.fromEnergy, 0.0)
        assertEquals(0.25, first.fromValence, 0.0)
        assertEquals(0.2, first.toEnergy, 0.0)
        assertEquals(0.75, first.toValence, 0.0)
        assertEquals("journey-anxious", WireSpec.journeyTestTag("ANXIOUS → CALM"))
        assertEquals("journey-flat", WireSpec.journeyTestTag("FLAT → LIFTED"))
        assertEquals("JOURNEY · 12 SONGS · ALL SLOTS FILLED", WireSpec.journeySuccessMessage(12, 0))
        assertEquals(
            "JOURNEY · 9 SONGS · 3 SLOTS SKIPPED HONESTLY",
            WireSpec.journeySuccessMessage(9, 3),
        )
        assertEquals("NO SONGS MATCHED — TRY DIFFERENT WORDS", WireSpec.NO_SONGS_MATCHED)
        assertEquals("NETWORK HICCUP — TRY AGAIN", WireSpec.NETWORK_HICCUP)
        assertEquals("COULD NOT SAVE", WireSpec.SAVE_FAILED)
        assertEquals("DISPATCH FILED — LATE NIGHT DRIVE", WireSpec.dispatchFiledMessage("Late Night Drive"))
        assertEquals("SAVED — LATE NIGHT DRIVE", WireSpec.savedMessage("Late Night Drive"))
        assertEquals("THE BRAIN IS SWITCHED OFF — JOURNEYS NEED IT ON", WireSpec.MOOD_JOURNEY_BRAIN_OFF)
        assertEquals("THE CATALOG CANNOT FILL THIS JOURNEY YET", WireSpec.MOOD_JOURNEY_EMPTY)
        assertEquals(
            "COULD NOT START PLAYBACK — THE JOURNEY DID NOT RESOLVE",
            WireSpec.MOOD_JOURNEY_FAILED,
        )
        assertEquals("THE JOURNEY FELL THROUGH — TRY AGAIN", WireSpec.MOOD_JOURNEY_FELL_THROUGH)
        assertEquals(500, WireSpec.CONCERT_DRIFT_MS)
        assertEquals("JOIN THE ROOM", WireSpec.CONCERT_JOIN_LABEL)
        assertEquals("READING THE ROOM…", WireSpec.CONCERT_BUSY)
        assertEquals(
            "NO SERVER — THE CODE IS THE ROOM · EACH PHONE STARTS ON ITS OWN CLOCK (±500MS IS REAL)",
            WireSpec.CONCERT_FOOT,
        )
        assertEquals("1H 15M", WireSpec.fmtMinutes(75))
        assertEquals("2H", WireSpec.fmtMinutes(120))
        assertEquals("45", WireSpec.fmtMinutes(45))
    }

    // ── F28 Premium ─────────────────────────────────────────────────────

    @Test
    @DisplayName("F28: Premium honest copy, 5 acid-check rows and CTA literals")
    fun premiumCopy() {
        assertEquals(
            "EVERYTHING UNLOCKED. NOTHING TO PAY — TSF MUSIC IS FREE.",
            PremiumSpec.HONEST_COPY,
        )
        assertEquals(5, PremiumSpec.FEATURES.size)
        assertEquals(
            listOf(
                "Ad-free music, forever",
                "Unlimited skips and replays",
                "Offline downloads for any song",
                "AI playlists, radios and Daily Mixes",
                "Full 320 kbps audio on every track",
            ),
            PremiumSpec.FEATURES,
        )
        assertEquals("GET PREMIUM ▸", PremiumSpec.CTA_LABEL)
        assertEquals("PREMIUM — 1 MONTH FREE UNLOCKED", PremiumSpec.CTA_TOAST)
        assertEquals("SEE YOUR SOUND — THE AUDIT", PremiumSpec.SOUND_LABEL)
        assertTrue(PremiumSpec.FINE_PRINT.startsWith("TERMS APPLY."))
    }

    // ── F21 Stats ───────────────────────────────────────────────────────

    private fun statsFixture(): ListeningStats = ListeningStats(
        totalPlays = 42,
        distinctTracks = 17,
        topArtists = listOf(
            TopArtist("arijit singh", 12),
            TopArtist("pritam", 5),
        ),
        topTracks = listOf(
            PlayCountEntry(
                track = Track(
                    id = "t1",
                    title = "Kesariya",
                    artist = "Arijit Singh",
                    artwork = "",
                    duration = 240.0,
                    source = TrackSource.SAAVN,
                ),
                count = 8,
                lastAt = 1_000L,
            ),
        ),
        minutesEstimate = 125.0,
    )

    @Test
    @DisplayName("F21: audit formatting, streak line and 30-day/30-second literals")
    fun statsAuditFormatting() {
        assertEquals("59 min", StatsSpec.fmtMinutes(59))
        assertEquals("1h", StatsSpec.fmtMinutes(60))
        assertEquals("1h 5m", StatsSpec.fmtMinutes(65))
        assertEquals("2h 5m", StatsSpec.fmtMinutes(125.0))
        assertEquals("THE 30-DAY AUDIT", StatsSpec.WINDOW_LABEL)
        assertEquals("30-DAY WINDOW", StatsSpec.AUDIT_WINDOW)
        assertEquals("30-SECOND RULE", StatsSpec.AUDIT_RULE)
        assertEquals("3-DAY STREAK · 12% SKIP RATE · 4 SESSIONS", StatsSpec.streakLine(3, 0.123, 4))
        assertEquals("3-DAY STREAK · 0% SKIP RATE", StatsSpec.streakLine(3, null, null))
        assertEquals(10, StatsSpec.REWIND_MIN_STREAMS)
        assertEquals(42, StatsSpec.totalStreams(statsFixture()))
    }

    @Test
    @DisplayName("F21: Rewind tri-state is distinct — unavailable is never conflated with empty")
    fun rewindTriState() {
        assertEquals("NOT ENOUGH LISTENING YET", StatsSpec.REWIND_EMPTY_TITLE)
        assertEquals("CAN'T READ THE LEDGER", StatsSpec.REWIND_UNAVAILABLE_TITLE)
        assertTrue(StatsSpec.REWIND_EMPTY_SUB.contains("10+ SONGS"))
        assertTrue(StatsSpec.REWIND_UNAVAILABLE_SUB.contains("SAFE ON THIS DEVICE"))
        val states: List<RewindUiState> = listOf(
            RewindUiState.Loading,
            RewindUiState.Empty,
            RewindUiState.Unavailable,
            RewindUiState.Summary(summaryFixture()),
        )
        assertEquals(4, states.distinct().size)
    }

    private fun summaryFixture(): RewindSummaryUi {
        val cal = Calendar.getInstance().apply {
            set(2026, Calendar.MARCH, 8, 12, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }
        return RewindSummaryUi(
            streams = 1234,
            minutes = 5678,
            topArtist = RewindPersonUi("Arijit Singh", 120),
            topTrack = RewindTrackUi("Kesariya", "Arijit Singh", 90),
            midnight = RewindTrackUi("Tum Hi Ho", "Arijit Singh", 12),
            aura = RewindAuraUi("GOLDEN_HOUR", 0.8, 0.7),
            streakDays = 3,
            streakEndTs = cal.timeInMillis,
        )
    }

    @Test
    @DisplayName("F21: wrapped card lines and share text are exact and honest")
    fun rewindCardsAndShareText() {
        val cards = StatsSpec.rewindCards(summaryFixture())
        assertEquals(5, cards.size)
        assertEquals("THE HEADLINER", cards[0].kicker)
        assertEquals("Arijit Singh", cards[0].title)
        assertEquals("120 streams this month", cards[0].sub)
        assertEquals("ON REPEAT", cards[1].kicker)
        assertEquals("Kesariya", cards[1].title)
        assertEquals("Arijit Singh · 90 streams", cards[1].sub)
        assertEquals("MIDNIGHT OBSESSION", cards[2].kicker)
        assertEquals("Tum Hi Ho", cards[2].title)
        assertEquals("Arijit Singh · played after midnight", cards[2].sub)
        assertEquals("YOUR AURA", cards[3].kicker)
        assertEquals("GOLDEN HOUR", cards[3].title)
        assertEquals("energy 80% · warmth 70%", cards[3].sub)
        assertEquals("THE LEDGER", cards[4].kicker)
        assertEquals("1,234 STREAMS", cards[4].title)
        assertTrue(cards[4].sub.startsWith("5,678 minutes · 3-day streak thru Mar 8"))

        val empty = summaryFixture().copy(
            topArtist = null,
            topTrack = null,
            midnight = null,
            aura = null,
            streakDays = 0,
            streakEndTs = null,
        )
        val emptyCards = StatsSpec.rewindCards(empty)
        assertEquals("—", emptyCards[0].title)
        assertEquals("nothing filed yet", emptyCards[0].sub)
        assertEquals("SLEEP IS SACRED", emptyCards[2].title)
        assertEquals("no 12–4am listening on file", emptyCards[2].sub)
        assertTrue(emptyCards[4].sub.endsWith("no active-day streak"))

        val share = StatsSpec.rewindShareText(summaryFixture())
        assertTrue(share.startsWith("MY MONTH IN MUSIC · TSF REWIND"))
        assertTrue(share.contains("Top artist: Arijit Singh (120 streams)"))
        assertTrue(share.contains("On repeat: Kesariya"))
        assertTrue(share.contains("Aura: GOLDEN HOUR"))
        assertTrue(share.contains("1234 streams · 5678 min · 3-day streak thru Mar 8"))
    }

    @Test
    @DisplayName("F21: taste radar key, empty detection and deterministic share text")
    fun radarAxes() {
        val zero = RadarAxesUi(0.0, 0.0, 0.0, 0.0, 0.0, 0.0)
        assertEquals("0|0|0|0|0|0", zero.key())
        assertTrue(zero.isEmpty())
        val axes = RadarAxesUi(0.9, 0.8, 0.7, 0.6, 0.5, 0.4)
        assertFalse(axes.isEmpty())
        assertEquals(
            "MY TASTE RADAR — TSF MUSIC\n" +
                "Energy 90% · Vibe 80% · Range 70%\n" +
                "Finds 60% · Loyalty 50% · Eras 40%",
            axes.shareText(),
        )
        assertEquals(
            "THE LEDGER IS UNAVAILABLE — THE RADAR SITS THIS ONE OUT",
            StatsSpec.RADAR_EMPTY_UNAVAILABLE,
        )
        assertEquals(
            "PLAY SOME MUSIC (30 SECONDS +) AND THE RADAR TAKES SHAPE",
            StatsSpec.RADAR_EMPTY_COLD,
        )
    }

    @Test
    @DisplayName("F21: radar compute applies the 30-second gate inclusive, clamps and deterministic formulas")
    fun radarCompute() {
        val listens = listOf(
            RadarListenUi("t1", "Arijit Singh", 0.8, 0.7, 30_000L, 1995),
            RadarListenUi("t1", "Arijit Singh", 0.8, 0.7, 60_000L, 1995),
            RadarListenUi("t2", "Pritam", 0.5, 0.4, 45_000L, 2004),
            RadarListenUi("t3", "Pritam", 1.5, -0.4, 29_999L, 2020),
        )
        val axes = RadarSpec.compute(listens, now = 0L)
        assertEquals(0.7, axes.energy, 1e-9)
        assertEquals(0.6, axes.valence, 1e-9)
        assertEquals(2.0 / 25.0, axes.diversity, 1e-9)
        assertEquals(1.0 / 2.0, axes.discovery, 1e-9)
        assertEquals(1.0, axes.loyalty, 1e-9)
        assertEquals(2.0 / 6.0, axes.eraSpread, 1e-9)
        val cold = RadarSpec.compute(listOf(RadarListenUi("t", "a", 0.9, 0.9, 29_999L, 1990)), now = 0L)
        assertTrue(cold.isEmpty())
        val clamped = RadarSpec.compute(
            listOf(
                RadarListenUi("a", "A", 4.0, 4.0, 30_000L, 1990),
                RadarListenUi("b", "B", 4.0, 4.0, 30_000L, 1991),
            ),
            now = 0L,
        )
        assertEquals(1.0, clamped.energy, 1e-9)
        assertEquals(1.0, clamped.valence, 1e-9)
    }

    @Test
    @DisplayName("F21: taste radar geometry matches shipped radar.ts vertices, edges, pinprick and label pins")
    fun radarGeometry() {
        assertEquals(
            listOf("ENERGY", "VIBE", "RANGE", "FINDS", "LOYALTY", "ERAS"),
            RadarSpec.AXIS_LABELS,
        )
        val geo = RadarSpec.geometry(RadarAxesUi(0.9, 0.8, 0.7, 0.6, 0.5, 0.4))
        assertEquals(6, geo.frame.size)
        assertEquals(6, geo.data.size)
        assertEquals(6, geo.frameEdges.size)
        assertEquals(6, geo.dataEdges.size)
        assertEquals(6, geo.spokes.size)
        assertEquals(120.0, geo.center.x, 1e-9)
        assertEquals(120.0, geo.center.y, 1e-9)
        // Top vertex first, clockwise, radius 240/2 - 2 = 118.
        assertEquals(120.0, geo.frame[0].x, 1e-6)
        assertEquals(2.0, geo.frame[0].y, 1e-6)
        assertEquals(222.19099764656377, geo.frame[1].x, 1e-6)
        assertEquals(61.0, geo.frame[1].y, 1e-6)
        assertEquals(120.0, geo.frame[3].x, 1e-6)
        assertEquals(238.0, geo.frame[3].y, 1e-6)
        // Data polygon scales per axis (0.9 .. 0.4).
        assertEquals(120.0, geo.data[0].x, 1e-6)
        assertEquals(13.8, geo.data[0].y, 1e-6)
        assertEquals(201.75279811725102, geo.data[1].x, 1e-6)
        assertEquals(72.8, geo.data[1].y, 1e-6)
        assertEquals(120.0, geo.data[3].x, 1e-6)
        assertEquals(190.8, geo.data[3].y, 1e-6)
        // Edge specs: centered on segment midpoint, height 2 => top = midY - 1.
        val frameEdge = geo.frameEdges[0]
        assertEquals(112.0954988232819, frameEdge.left, 1e-6)
        assertEquals(30.5, frameEdge.top, 1e-6)
        assertEquals(118.0, frameEdge.width, 1e-6)
        assertEquals(30.0, frameEdge.rotate, 1e-6)
        val dataEdge = geo.dataEdges[0]
        assertEquals(110.46677696125207, dataEdge.left, 1e-6)
        assertEquals(42.3, dataEdge.top, 1e-6)
        assertEquals(100.81924419474689, dataEdge.width, 1e-6)
        assertEquals(35.817525644443585, dataEdge.rotate, 1e-6)
        // Spokes radiate center -> outer frame.
        assertEquals(61.0, geo.spokes[0].left, 1e-6)
        assertEquals(60.0, geo.spokes[0].top, 1e-6)
        assertEquals(118.0, geo.spokes[0].width, 1e-6)
        assertEquals(-90.0, geo.spokes[0].rotate, 1e-6)
        geo.spokeLengths.forEach { assertEquals(118.0, it, 1e-6) }
        // All-zero axes keep a 0.04 pinprick rather than collapsing.
        val zero = RadarSpec.geometry(RadarAxesUi(0.0, 0.0, 0.0, 0.0, 0.0, 0.0))
        assertEquals(120.0, zero.data[0].x, 1e-6)
        assertEquals(115.28, zero.data[0].y, 1e-6)
        val size100 = RadarSpec.geometry(RadarAxesUi(0.0, 0.0, 0.0, 0.0, 0.0, 0.0), size = 100.0)
        assertEquals(50.0, size100.frame[0].x, 1e-6)
        assertEquals(2.0, size100.frame[0].y, 1e-6)
        // RadarChart.tsx label pins: side-aware offsets from each frame vertex.
        assertEquals(106.0 to -14.0, RadarSpec.labelPosition(RadarPointUi(120.0, 2.0)))
        val upperRight = RadarSpec.labelPosition(RadarPointUi(222.19099764656377, 61.0))
        assertEquals(232.19099764656377, upperRight.first, 1e-6)
        assertEquals(45.0, upperRight.second, 1e-6)
        val lowerRight = RadarSpec.labelPosition(RadarPointUi(120.0, 238.0))
        assertEquals(106.0, lowerRight.first, 1e-6)
        assertEquals(242.0, lowerRight.second, 1e-6)
        val lowerLeft = RadarSpec.labelPosition(RadarPointUi(17.809002353436227, 179.0))
        assertEquals(-16.190997646563773, lowerLeft.first, 1e-6)
        assertEquals(183.0, lowerLeft.second, 1e-6)
    }

    @Test
    @DisplayName("F21: legacy maturity merge never empties stats when the ledger is resolved but young")
    fun legacyMaturityMerge() {
        val legacy = statsFixture()
        val emptyLedger = LedgerStatsUi(minutes = 0, streams = 0)
        val mergedYoung = StatsMerge.merge(emptyLedger, legacy)
        assertEquals(125.0, mergedYoung.minutes, 0.0)
        assertEquals(42, mergedYoung.streams)
        assertEquals(17, mergedYoung.songs)
        assertEquals(legacy.topArtists, mergedYoung.topArtists)
        assertEquals(legacy.topTracks, mergedYoung.topTracks)
        assertEquals(null, mergedYoung.byHour)
        assertEquals(null, mergedYoung.streakDays)
        assertEquals(null, mergedYoung.skipRate)
        assertEquals(null, mergedYoung.sessions)

        val missingLedger = StatsMerge.merge(null, legacy)
        assertEquals(125.0, missingLedger.minutes, 0.0)
        assertEquals(42, missingLedger.streams)

        val usableLedger = LedgerStatsUi(
            minutes = 88,
            streams = 9,
            topArtists = listOf(TopArtist("pritam", 5)),
            topTracks = emptyList(),
            byHour = List(24) { it },
            streakDays = 2,
            skipRate = 0.25,
            sessions = 3,
        )
        val merged = StatsMerge.merge(usableLedger, legacy)
        assertEquals(88.0, merged.minutes, 0.0)
        assertEquals(9, merged.streams)
        assertEquals(0, merged.songs)
        assertEquals(usableLedger.topArtists, merged.topArtists)
        assertEquals(legacy.topTracks, merged.topTracks)
        assertEquals(usableLedger.byHour, merged.byHour)
        assertEquals(2, merged.streakDays)
        assertEquals(0.25, merged.skipRate!!, 0.0)
        assertEquals(3, merged.sessions)
    }

    @Test
    @DisplayName("F23: mood journey checks kill switch fresh, preserves skipped slots, and propagates cancellation")
    fun wireMoodJourneyLifecycle() {
        val journey = WireSpec.MOOD_JOURNEYS.first()
        val tracks = listOf(statsTrack("j1", null), statsTrack("j2", null))
        var disabled = false
        var mix = MoodJourneyMix(tracks, skippedSlots = 2)
        var queued = 2
        var fail = false
        val calls = mutableListOf<String>()
        val host = object : WireJourneyHost {
            override suspend fun isBrainDisabled(): Boolean {
                calls.add("disabled")
                return disabled
            }

            override suspend fun moodJourney(journey: MoodJourneySpec): MoodJourneyMix {
                calls.add("journey:${journey.label}")
                if (fail) throw IllegalStateException("offline")
                return mix
            }

            override suspend fun playQueue(tracks: List<Track>, startIndex: Int): Int {
                calls.add("queue:${tracks.size}:$startIndex")
                return queued
            }
        }
        assertEquals(
            MoodJourneyOutcome.Queued(queued = 2, skippedSlots = 2),
            runBlocking { resolveMoodJourneyOutcome(journey, host) },
        )
        assertEquals(listOf("disabled", "journey:ANXIOUS → CALM", "queue:2:0"), calls)
        assertEquals(
            "JOURNEY · 2 SONGS · 2 SLOTS SKIPPED HONESTLY",
            moodJourneyToast(MoodJourneyOutcome.Queued(2, 2)),
        )
        calls.clear()
        disabled = true
        assertEquals(
            MoodJourneyOutcome.BrainOff,
            runBlocking { resolveMoodJourneyOutcome(journey, host) },
        )
        assertEquals(listOf("disabled"), calls)
        calls.clear()
        disabled = false
        mix = MoodJourneyMix(emptyList())
        assertEquals(
            MoodJourneyOutcome.Empty,
            runBlocking { resolveMoodJourneyOutcome(journey, host) },
        )
        assertEquals(listOf("disabled", "journey:ANXIOUS → CALM"), calls)
        mix = MoodJourneyMix(tracks, skippedSlots = 1)
        queued = 0
        assertEquals(
            MoodJourneyOutcome.PlaybackFailed,
            runBlocking { resolveMoodJourneyOutcome(journey, host) },
        )
        queued = 2
        fail = true
        assertEquals(
            MoodJourneyOutcome.Caught,
            runBlocking { resolveMoodJourneyOutcome(journey, host) },
        )
        val cancelledHost = object : WireJourneyHost {
            override suspend fun isBrainDisabled(): Boolean =
                throw CancellationException("leaving")

            override suspend fun moodJourney(journey: MoodJourneySpec): MoodJourneyMix =
                error("not used")

            override suspend fun playQueue(tracks: List<Track>, startIndex: Int): Int = 0
        }
        var cancelled = false
        try {
            runBlocking { resolveMoodJourneyOutcome(journey, cancelledHost) }
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled, "CancellationException must propagate from mood journey")
    }

    @Test
    @DisplayName("F21: session resume and decade radio toasts pin every honest outcome")
    fun statsResumeAndDecadeToasts() {
        assertEquals(
            "THAT SESSION LOST ITS SPINE — CANNOT RESUME HONESTLY",
            StatsSpec.sessionResumeToast(SessionResumeOutcome.LostSpine),
        )
        assertEquals(
            "COULD NOT START PLAYBACK — THE SESSION DID NOT RESOLVE",
            StatsSpec.sessionResumeToast(SessionResumeOutcome.PlaybackFailed),
        )
        assertEquals(
            "RESUMED · 11 SONGS · MOSTLY YOUR SESSION",
            StatsSpec.sessionResumeToast(SessionResumeOutcome.Resumed(11)),
        )
        assertEquals(
            "COULD NOT RESUME — TRY AGAIN",
            StatsSpec.sessionResumeToast(SessionResumeOutcome.Caught),
        )
        assertEquals(
            "THE BRAIN IS SWITCHED OFF — DECADE RADIO NEEDS IT ON",
            StatsSpec.decadeRadioToast(DecadeRadioOutcome.BrainOff),
        )
        assertEquals(
            "NO RADIO SURVIVED FROM 1990S — TOO THIN",
            StatsSpec.decadeRadioToast(DecadeRadioOutcome.Thin("1990s")),
        )
        assertEquals(
            "COULD NOT START PLAYBACK — THE DECADE DID NOT RESOLVE",
            StatsSpec.decadeRadioToast(DecadeRadioOutcome.PlaybackFailed),
        )
        assertEquals(
            "THE SOUND OF 1990s · 10 SONGS",
            StatsSpec.decadeRadioToast(DecadeRadioOutcome.Queued(1990, 10, thin = false)),
        )
        assertEquals(
            "THE SOUND OF 1990s · THIN CATALOG · 7 SONGS · 2 UNDATED",
            StatsSpec.decadeRadioToast(
                DecadeRadioOutcome.Queued(1990, 7, thin = true, undated = 2),
            ),
        )
        assertEquals(
            "THE TIME MACHINE SPUTTERED — TRY AGAIN",
            StatsSpec.decadeRadioToast(DecadeRadioOutcome.Caught),
        )
        assertEquals(3, StatsSpec.SESSION_MAX_SNAPSHOTS)
    }

    private fun statsTrack(id: String, year: Int?): Track = Track(
        id = id,
        title = "Track $id",
        artist = "Artist",
        artwork = "",
        duration = 180.0,
        source = TrackSource.SAAVN,
        year = year,
    )

    @Test
    @DisplayName("F21: session resume lifecycle resolves queue count and propagates cancellation")
    fun statsSessionResumeLifecycle() {
        val rows = listOf(statsTrack("a", 2000), statsTrack("b", 0))
        var resumeResult: List<Track>? = rows
        var queued = 2
        var fail = false
        val calls = mutableListOf<String>()
        val host = object : StatsPlaybackHost {
            override suspend fun resumeSession(sessionId: String): List<Track>? {
                calls.add("resume:$sessionId")
                if (fail) throw IllegalStateException("offline")
                return resumeResult
            }

            override suspend fun playQueue(tracks: List<Track>, startIndex: Int): Int {
                calls.add("queue:${tracks.size}:$startIndex")
                return queued
            }

            override suspend fun isBrainDisabled(): Boolean = false
            override suspend fun decadeRadio(year: Int): DecadeRadioMix = error("not used")
        }
        assertEquals(
            SessionResumeOutcome.Resumed(2),
            runBlocking { resolveSessionResumeOutcome("s1", host) },
        )
        assertEquals(listOf("resume:s1", "queue:2:0"), calls)
        resumeResult = null
        assertEquals(
            SessionResumeOutcome.LostSpine,
            runBlocking { resolveSessionResumeOutcome("s1", host) },
        )
        resumeResult = rows
        queued = 0
        assertEquals(
            SessionResumeOutcome.PlaybackFailed,
            runBlocking { resolveSessionResumeOutcome("s1", host) },
        )
        fail = true
        assertEquals(
            SessionResumeOutcome.Caught,
            runBlocking { resolveSessionResumeOutcome("s1", host) },
        )
        val cancelledHost = object : StatsPlaybackHost {
            override suspend fun resumeSession(sessionId: String): List<Track>? =
                throw CancellationException("leaving")
            override suspend fun playQueue(tracks: List<Track>, startIndex: Int): Int = 0
            override suspend fun isBrainDisabled(): Boolean = false
            override suspend fun decadeRadio(year: Int): DecadeRadioMix = error("not used")
        }
        var cancelled = false
        try {
            runBlocking { resolveSessionResumeOutcome("s1", cancelledHost) }
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled, "CancellationException must propagate from session resume")
    }

    @Test
    @DisplayName("F21: decade radio checks kill switch fresh, counts undated rows, and propagates cancellation")
    fun statsDecadeRadioLifecycle() {
        val rows = listOf(statsTrack("a", null), statsTrack("b", 1999), statsTrack("c", 0))
        var disabled = false
        var mix = DecadeRadioMix(1990, "1990s", thin = true, tracks = rows)
        var queued = 3
        var fail = false
        val calls = mutableListOf<String>()
        val host = object : StatsPlaybackHost {
            override suspend fun resumeSession(sessionId: String): List<Track>? = error("not used")
            override suspend fun playQueue(tracks: List<Track>, startIndex: Int): Int {
                calls.add("queue:${tracks.size}:$startIndex")
                return queued
            }
            override suspend fun isBrainDisabled(): Boolean {
                calls.add("disabled")
                return disabled
            }
            override suspend fun decadeRadio(year: Int): DecadeRadioMix {
                calls.add("radio:$year")
                if (fail) throw IllegalStateException("offline")
                return mix
            }
        }
        assertEquals(
            DecadeRadioOutcome.Queued(1990, 3, thin = true, undated = 2),
            runBlocking { resolveDecadeRadioOutcome(2021, host) },
        )
        assertEquals(listOf("disabled", "radio:2021", "queue:3:0"), calls)
        calls.clear()
        disabled = true
        assertEquals(
            DecadeRadioOutcome.BrainOff,
            runBlocking { resolveDecadeRadioOutcome(2021, host) },
        )
        assertEquals(listOf("disabled"), calls)
        calls.clear()
        disabled = false
        mix = DecadeRadioMix(1990, "1990s", thin = true, tracks = emptyList())
        assertEquals(
            DecadeRadioOutcome.Thin("1990s"),
            runBlocking { resolveDecadeRadioOutcome(2021, host) },
        )
        assertEquals(listOf("disabled", "radio:2021"), calls)
        mix = DecadeRadioMix(1990, "1990s", thin = false, tracks = rows)
        queued = 0
        assertEquals(
            DecadeRadioOutcome.PlaybackFailed,
            runBlocking { resolveDecadeRadioOutcome(2021, host) },
        )
        queued = 3
        fail = true
        assertEquals(
            DecadeRadioOutcome.Caught,
            runBlocking { resolveDecadeRadioOutcome(2021, host) },
        )
        val cancelledHost = object : StatsPlaybackHost {
            override suspend fun resumeSession(sessionId: String): List<Track>? = error("not used")
            override suspend fun playQueue(tracks: List<Track>, startIndex: Int): Int = 0
            override suspend fun isBrainDisabled(): Boolean =
                throw CancellationException("leaving")
            override suspend fun decadeRadio(year: Int): DecadeRadioMix = error("not used")
        }
        var cancelled = false
        try {
            runBlocking { resolveDecadeRadioOutcome(2021, cancelledHost) }
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled, "CancellationException must propagate from decade radio")
    }

    @Test
    @DisplayName("F21: listening clock is 24 bars, late-night orange, labels every 6h")
    fun listeningClock() {
        val byHour = MutableList(24) { 0 }
        byHour[0] = 5
        byHour[12] = 10
        byHour[23] = 2
        val bars = StatsSpec.clockBars(byHour)
        assertEquals(24, bars.size)
        assertEquals(64f, bars[12].heightDp, 0.0f)
        assertEquals(32f, bars[0].heightDp, 0.0f)
        assertEquals(3f, bars[1].heightDp, 0.0f)
        assertTrue(bars[0].lateNight)
        assertTrue(bars[4].lateNight)
        assertFalse(bars[5].lateNight)
        assertFalse(bars[21].lateNight)
        assertTrue(bars[22].lateNight)
        assertTrue(bars[23].lateNight)
        assertEquals(listOf(0, 6, 12, 18), bars.filter { it.showLabel }.map { it.hour })
    }

    // ── F22 Taste surface literals ──────────────────────────────────────

    @Test
    @DisplayName("F22: PressableScale press compression is 0.965 over 110ms and never scales when disabled")
    fun tastePressableScaleSpec() {
        assertEquals(0.965f, PressScaleSpec.SCALE_TO)
        assertEquals(110, PressScaleSpec.PRESS_IN_MS)
        assertEquals(0.965f, PressScaleSpec.target(pressed = true))
        assertEquals(1f, PressScaleSpec.target(pressed = false))
        assertEquals(1f, PressScaleSpec.target(pressed = true, enabled = false))
    }

    @Test
    @DisplayName("F22: Taste DNA surface carries the 7-code reason vocabulary and blend copy")
    fun tasteSurfaceLiterals() {
        assertEquals(7, TasteSpec.REASON_CODES.size)
        assertEquals(
            listOf(
                ReasonCode.BECAUSE_PLAYED,
                ReasonCode.BECAUSE_HEARTED,
                ReasonCode.NEIGHBOR,
                ReasonCode.FITS_BLOCK,
                ReasonCode.SESSION_CONTINUITY,
                ReasonCode.FRESH_FIND,
                ReasonCode.BACK_FOR_MORE,
            ),
            TasteSpec.REASON_CODES,
        )
        assertEquals("Arijit Singh", TasteSpec.titleCase("arijit singh"))
        assertEquals(
            listOf("morning", "afternoon", "evening", "night", "lateNight"),
            TasteSpec.BLOCK_LABELS.map { it.first },
        )
        assertEquals("night|weekday", TasteSpec.daypartKey("night"))
        assertEquals("Exploration 25% — how often the engine risks a fresh find for you", TasteSpec.explorationLabel(0.25))
        assertTrue(TasteSpec.BLEND_SUB.contains("never on a server"))
        assertTrue(TasteSpec.RESET_SUB.contains("Playlists, likes and downloads stay"))
        assertEquals("Reset taste model?", TasteSpec.RESET_ALERT_TITLE)
        assertEquals(
            "TSF AI forgets every artist, mood and daypart it learned. Your downloads, playlists and liked songs stay. Onboarding runs again on next launch.",
            TasteSpec.RESET_ALERT_BODY,
        )
        assertEquals(TasteDnaActions.BAD_CODE, "COULDN'T READ THAT CODE — ASK FOR A FRESH ONE")
        assertEquals(
            "COULD NOT READ YOUR DNA — TRY AGAIN",
            TasteDnaActions.SHARE_FAILED,
        )
        assertEquals(
            listOf("rap", "bollywood", "rock", "edm", "pop"),
            TasteSpec.visibleGenres(
                listOf(
                    WeightPillUi("__mood_calm", 9.0),
                    WeightPillUi("pop", 2.0),
                    WeightPillUi("bollywood", 3.0),
                    WeightPillUi("lofi", 1.0),
                    WeightPillUi("rap", 4.0),
                    WeightPillUi("rock", 2.5),
                    WeightPillUi("edm", 2.1),
                ),
            ).map { it.label },
        )
        assertEquals(
            listOf("hindi", "english", "punjabi", "tamil"),
            TasteSpec.visibleLanguages(
                listOf(
                    WeightPillUi("punjabi", 1.0),
                    WeightPillUi("hindi", 3.0),
                    WeightPillUi("english", 2.0),
                    WeightPillUi("tamil", 0.5),
                    WeightPillUi("telugu", 0.4),
                ),
            ).map { it.label },
        )
        assertEquals("Arijit Singh boosted", TasteSpec.boostMessage("arijit singh"))
        assertEquals("Arijit Singh muted", TasteSpec.muteMessage("arijit singh", false))
        assertEquals("Arijit Singh un-muted", TasteSpec.muteMessage("arijit singh", true))
        assertEquals(
            "Exported to tsf-taste-profile.json (in app storage)",
            TasteSpec.EXPORT_DONE_MSG,
        )
        assertEquals("Export failed", TasteSpec.EXPORT_FAIL_MSG)
        assertEquals("Taste model reset — starting fresh", TasteSpec.RESET_DONE_MSG)
        val artists = TasteSpec.visibleArtists(
            (1..10).map { ArtistWeightUi("artist-$it", it.toDouble()) },
        )
        assertEquals(8, artists.size)
        assertEquals(
            listOf(10, 9, 8, 7, 6, 5, 4, 3),
            artists.map { it.artist.removePrefix("artist-").toInt() },
        )
        assertEquals("artist-10", artists.first().artist)
    }

    @Test
    @DisplayName("F22: blend save lifecycle maps Saved/NothingResolved/Failed/Caught and rethrows cancellation")
    fun tasteBlendSaveLifecycle() {
        val blend = TasteBlend(
            shared = listOf(DnaWeight("arijit singh", 2.0)),
            bridge = listOf(BlendBridge("pritam", 1.0, "mine")),
            energy = 0.5,
            valence = 0.5,
        )
        var outcome: TasteBlendOutcome = TasteBlendOutcome.Saved(added = 7, shared = 2, partial = true)
        val host = TasteBlendHost { outcome }
        assertEquals(
            TasteBlendOutcome.Saved(added = 7, shared = 2, partial = true),
            runBlocking { resolveTasteBlendOutcome(blend, host) },
        )
        assertEquals(
            "BLEND CREATED · 7 SONGS · 2 SHARED · PARTIAL (TIME)",
            tasteBlendToast(TasteBlendOutcome.Saved(7, 2, partial = true)),
        )
        outcome = TasteBlendOutcome.NothingResolved
        assertEquals(
            TasteBlendOutcome.NothingResolved,
            runBlocking { resolveTasteBlendOutcome(blend, host) },
        )
        assertEquals(TasteDnaActions.NOTHING_RESOLVED, tasteBlendToast(outcome))
        outcome = TasteBlendOutcome.Failed
        assertEquals(
            TasteBlendOutcome.Failed,
            runBlocking { resolveTasteBlendOutcome(blend, host) },
        )
        assertEquals(TasteDnaActions.SAVE_FAILED, tasteBlendToast(outcome))
        val failing = TasteBlendHost { throw IllegalStateException("offline") }
        assertEquals(
            TasteBlendOutcome.Caught,
            runBlocking { resolveTasteBlendOutcome(blend, failing) },
        )
        assertEquals(TasteDnaActions.BLEND_FAILED, tasteBlendToast(TasteBlendOutcome.Caught))
        var cancelled = false
        try {
            runBlocking { resolveTasteBlendOutcome(blend) { throw CancellationException("leaving") } }
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled, "CancellationException must propagate from blend save")
    }

    @Test
    @DisplayName("F22: legacy blend callback maps result, catches failures with exact copy and rethrows cancellation")
    fun tasteBlendSaveLegacyLifecycle() {
        val blend = TasteBlend(
            shared = listOf(DnaWeight("arijit singh", 2.0)),
            bridge = emptyList(),
            energy = 0.5,
            valence = 0.5,
        )
        assertEquals(
            TasteBlendSaveResult.Completed(true),
            runBlocking { resolveTasteBlendSave(blend) { true } },
        )
        assertEquals(
            TasteBlendSaveResult.Completed(false),
            runBlocking { resolveTasteBlendSave(blend) { false } },
        )
        assertEquals(
            TasteBlendSaveResult.Caught,
            runBlocking {
                resolveTasteBlendSave(blend) { throw IllegalStateException("offline") }
            },
        )
        assertEquals("BLEND FAILED — TRY AGAIN", TasteDnaActions.BLEND_FAILED)
        var cancelled = false
        try {
            runBlocking {
                resolveTasteBlendSave(blend) { throw CancellationException("leaving") }
            }
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled, "CancellationException must propagate from legacy blend save")
    }

    // ── F9 AI deep link ─────────────────────────────────────────────────

    @Test
    @DisplayName("F9: AI screen is a thin deep-link to the single Wire surface")
    fun aiDeepLinkDelegatesToWire() {
        assertTrue(AiSpec.DELEGATES_TO_WIRE)
        assertEquals(WireSpec.KICKER, AiSpec.WIRE_TITLE)
        assertEquals("Back", AiSpec.BACK_LABEL)
    }

    // ── F12 + WindowSizeClass adaptive math ─────────────────────────────

    @Test
    @DisplayName("F12: browseColumnsFor 720dp boundary and invalid fallback")
    fun f12BrowseColumns() {
        assertEquals(2, browseColumnsFor(Double.NaN))
        assertEquals(2, browseColumnsFor(0.0))
        assertEquals(2, browseColumnsFor(-10.0))
        assertEquals(2, browseColumnsFor(719.999))
        assertEquals(4, browseColumnsFor(720.0))
        assertEquals(4, browseColumnsFor(1200.0))
    }

    @Test
    @DisplayName("F12: WindowSizeClass breakpoints drive adaptive grid columns")
    fun adaptiveWindowClasses() {
        assertEquals(WindowWidthClass.COMPACT, windowWidthClass(360f))
        assertEquals(WindowWidthClass.COMPACT, windowWidthClass(599.9f))
        assertEquals(WindowWidthClass.MEDIUM, windowWidthClass(600f))
        assertEquals(WindowWidthClass.MEDIUM, windowWidthClass(839.9f))
        assertEquals(WindowWidthClass.EXPANDED, windowWidthClass(840f))
        assertEquals(WindowWidthClass.COMPACT, windowWidthClass(Float.NaN))
        assertEquals(1, adaptiveColumns(360f))
        assertEquals(2, adaptiveColumns(700f))
        assertEquals(3, adaptiveColumns(1000f))
        assertEquals(1, adaptiveFeatureColumns(360f))
        assertEquals(2, adaptiveFeatureColumns(700f))
        assertEquals(2, adaptiveFeatureColumns(1000f))
        assertEquals(
            listOf(listOf(1, 2), listOf(3, 4), listOf(5)),
            chunkRows(listOf(1, 2, 3, 4, 5), 2),
        )
        assertEquals(listOf(listOf(1), listOf(2), listOf(3)), chunkRows(listOf(1, 2, 3), 0))
    }
}
