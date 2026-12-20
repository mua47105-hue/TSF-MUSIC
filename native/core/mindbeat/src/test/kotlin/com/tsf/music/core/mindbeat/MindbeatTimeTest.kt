package com.tsf.music.core.mindbeat

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * Pure time / determinism parity locks — reference vectors generated from
 * the shipped TS `src/ai/core/time.ts` implementation.
 */
class MindbeatTimeTest {
    @Test
    @DisplayName("L2 time: hash32 FNV-1a matches TS vectors")
    fun hash32Vectors() {
        assertEquals(2166136261L, hash32Unsigned(""))
        assertEquals(2303708409L, hash32Unsigned("arijit singh"))
        assertEquals(4291337409L, hash32Unsigned("tum hi ho"))
        assertEquals(3660864252L, hash32Unsigned("TSF-MUSIC"))
    }

    @Test
    @DisplayName("L2 time: mulberry32 seeded PRNG matches TS vectors exactly")
    fun mulberry32Vectors() {
        fun check(seed: Long, expected: List<Double>) {
            val r = seededRandom(seed)
            for (e in expected) assertEquals(e, r(), 1e-9)
        }
        check(0, listOf(0.2664292087, 0.0003297457, 0.2232720274, 0.1462021479, 0.4673278229))
        check(1, listOf(0.6270739406, 0.0027357212, 0.5274470400, 0.9810509675, 0.9683778982))
        check(42, listOf(0.6011037519, 0.4482905590, 0.8524657935, 0.6697340414, 0.1748138987))
        check(1994, listOf(0.5073394643, 0.9237064468, 0.4847697162, 0.5378930513, 0.0855973454))
    }

    @Test
    @DisplayName("L2 time: dayKindOf weekend/weekday + daypart boundaries")
    fun dayKindAndBlocks() {
        // 2026-12-20 Sunday, 2026-12-21 Monday, 2026-12-19 Saturday
        assertEquals(DayKind.WEEKEND, dayKindOf(localTime(2026, 11, 20, 12)))
        assertEquals(DayKind.WEEKEND, dayKindOf(localTime(2026, 11, 19, 12)))
        assertEquals(DayKind.WEEKDAY, dayKindOf(localTime(2026, 11, 21, 12)))

        // Weekday boundaries 5-11-16-20-24-0-5
        assertEquals(BlockName.LATE_NIGHT, blockOf(localTime(2026, 11, 21, 4, 59)))
        assertEquals(BlockName.MORNING, blockOf(localTime(2026, 11, 21, 5, 0)))
        assertEquals(BlockName.MORNING, blockOf(localTime(2026, 11, 21, 10, 59)))
        assertEquals(BlockName.AFTERNOON, blockOf(localTime(2026, 11, 21, 11, 0)))
        assertEquals(BlockName.AFTERNOON, blockOf(localTime(2026, 11, 21, 15, 59)))
        assertEquals(BlockName.EVENING, blockOf(localTime(2026, 11, 21, 16, 0)))
        assertEquals(BlockName.EVENING, blockOf(localTime(2026, 11, 21, 19, 59)))
        assertEquals(BlockName.NIGHT, blockOf(localTime(2026, 11, 21, 20, 0)))
        assertEquals(BlockName.NIGHT, blockOf(localTime(2026, 11, 21, 23, 59)))
        assertEquals(BlockName.LATE_NIGHT, blockOf(localTime(2026, 11, 21, 0, 0)))

        // Weekend shifts +2h (morning starts 07:00, night wraps to 02:00)
        assertEquals(BlockName.NIGHT, blockOf(localTime(2026, 11, 20, 0, 30)))
        assertEquals(BlockName.NIGHT, blockOf(localTime(2026, 11, 20, 1, 59)))
        assertEquals(BlockName.LATE_NIGHT, blockOf(localTime(2026, 11, 20, 2, 0)))
        assertEquals(BlockName.LATE_NIGHT, blockOf(localTime(2026, 11, 20, 6, 59)))
        assertEquals(BlockName.MORNING, blockOf(localTime(2026, 11, 20, 7, 0)))
        assertEquals(BlockName.MORNING, blockOf(localTime(2026, 11, 20, 12, 59)))
        assertEquals(BlockName.AFTERNOON, blockOf(localTime(2026, 11, 20, 13, 0)))
        assertEquals(BlockName.AFTERNOON, blockOf(localTime(2026, 11, 20, 17, 59)))
        assertEquals(BlockName.EVENING, blockOf(localTime(2026, 11, 20, 18, 0)))
        assertEquals(BlockName.EVENING, blockOf(localTime(2026, 11, 20, 21, 59)))
        assertEquals(BlockName.NIGHT, blockOf(localTime(2026, 11, 20, 22, 0)))
        assertEquals(BlockName.NIGHT, blockOf(localTime(2026, 11, 20, 23, 30)))
    }

    @Test
    @DisplayName("L2 time: learned boundary offsets clamp ±90min and sliver fallback picks nearest start")
    fun calibrationOffsets() {
        assertEquals(90, BOUNDARY_CALIBRATION_MAX_MIN)
        assertEquals(14, BOUNDARY_CALIBRATION_MIN)
        // Evening offset +200 clamps to +90 → evening 17:30..21:30; 22:00 is NIGHT.
        val clampOffsets = BoundaryOffsets(weekday = mapOf(BlockName.EVENING to 200))
        assertEquals(BlockName.NIGHT, blockOf(localTime(2026, 11, 21, 22, 0), DayKind.WEEKDAY, clampOffsets))
        // Gap 09:30..12:30 opens between shifted morning and afternoon; 11:00 picks nearest start (afternoon 12:30).
        val gapOffsets = BoundaryOffsets(
            weekday = mapOf(BlockName.MORNING to -90, BlockName.AFTERNOON to 90),
        )
        assertEquals(BlockName.AFTERNOON, blockOf(localTime(2026, 11, 21, 11, 0), DayKind.WEEKDAY, gapOffsets))
        // Negative clamp: morning -200 → -90 → morning starts 03:30
        val morningOffsets = BoundaryOffsets(weekday = mapOf(BlockName.MORNING to -200))
        assertEquals(BlockName.MORNING, blockOf(localTime(2026, 11, 21, 3, 30), DayKind.WEEKDAY, morningOffsets))
    }

    @Test
    @DisplayName("L2 time: eraOf buckets and local day keys")
    fun eraAndDayKeys() {
        assertEquals("pre80s", eraOf(null))
        assertEquals("pre80s", eraOf(0))
        assertEquals("pre80s", eraOf(1979))
        assertEquals("80s", eraOf(1980))
        assertEquals("80s", eraOf(1989))
        assertEquals("90s", eraOf(1990))
        assertEquals("2000s", eraOf(2000))
        assertEquals("2010s", eraOf(2010))
        assertEquals("current", eraOf(2020))
        assertEquals("current", eraOf(2026))

        val ts = localTime(2026, 11, 20, 23, 59, 59, 999)
        assertEquals("2026-12-20", dayKeyOf(ts))
        assertEquals("12-20", monthDayOf(ts))
        assertEquals(localTime(2026, 11, 20, 0, 0, 0, 0), dayStartOf(ts))
        assertEquals(2026, localYearOf(ts))
        assertEquals(23, localHourOf(ts))
        assertEquals(20, localDayOfMonthOf(ts))
        assertTrue(clamp(5.0, 0.0, 1.0) == 1.0)
        assertEquals(0.0, clamp(-5.0, 0.0, 1.0))
    }

    @Test
    @DisplayName("L2 constants: tuning table literals verbatim")
    fun constantsLiterals() {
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

        assertEquals(1.0, ScoreWeights.PROFILE_AFFINITY)
        assertEquals(1.2, ScoreWeights.SESSION_FIT)
        assertEquals(0.8, ScoreWeights.DAYPART_FIT)
        assertEquals(0.6, ScoreWeights.FRESHNESS)
        assertEquals(0.4, ScoreWeights.SOURCE_TRUST)
        assertEquals(0.4, ScoreWeights.FLOW_NEXT)
        assertEquals(0.5, ScoreWeights.BANDIT)
        assertEquals(0.2, ENERGY_TOLERANCE)

        assertEquals(0.5, Exploration.COLD_START_EPSILON)
        assertEquals(0.15, Exploration.MATURE_EPSILON)
        assertEquals(0.1, Exploration.FLOOR_EPSILON)
        assertEquals(0.2, Exploration.CROSS_LANGUAGE_MAX)

        assertEquals(12, SessionConfig.WINDOW_TRACKS)
        assertEquals(listOf(3, 2, 1), SessionConfig.RECENCY_TIERS)
        assertEquals(3, SessionConfig.STORM_THRESHOLD)
        assertEquals(6, SessionConfig.STORM_WINDOW)
        assertEquals(30, SessionConfig.GAP_MINUTES)
        assertEquals(2, SessionConfig.MAX_SAME_ARTIST_PER6)
        assertEquals(45 * 60, SessionConfig.MAX_MINUTES)

        assertEquals(90, Retention.RAW_EVENT_DAYS)
        assertEquals(180, Retention.SESSION_DAYS)
        assertEquals(20000, Retention.MAX_RAW_EVENTS)
        assertEquals(2000, Retention.COMPACT_BATCH)
        assertEquals(7, Retention.REPLAY_WINDOW_DAYS)

        assertEquals(150, PerfBudgets.DECISION_QUERY_MS)
        assertEquals(50, PerfBudgets.PROFILE_READ_MS)
        assertEquals(20, PerfBudgets.COPLAY_LOOKUP_MS)
        assertEquals(10, PerfBudgets.LEDGER_WRITE_AMORTIZED_MS)
        assertEquals(3000, PerfBudgets.PROFILE_REBUILD_MS)
        assertEquals(80, PerfBudgets.COLD_START_DELTA_MS)
        assertEquals(10000, PerfBudgets.AI_PLAYLIST_END_TO_END_MS)

        assertEquals(5.0, SkipThresholds.INSTANT_SECONDS)
        assertEquals(30.0, SkipThresholds.EARLY_SECONDS)
        assertEquals(0.3, SkipThresholds.MID_RATIO)
        assertEquals(0.75, SkipThresholds.LATE_RATIO)
        assertEquals(0.95, SkipThresholds.COMPLETED_RATIO)
        assertEquals(10, HEARTBEAT_SECONDS)
        assertEquals(30, STREAM_COUNT_SECONDS)
        assertEquals(3.0, Onboarding.SEED_WEIGHT)
        assertEquals(2.2, Onboarding.GENRE_SEED_WEIGHT)
        assertEquals(5, Onboarding.FIRST_SESSIONS_EXPLORE)
        assertEquals(1.1, CAPTURED_GENRE_WEIGHT)
        assertEquals(2_621_440, Dataset.MAX_GZIP_BYTES)
        assertEquals(2000, Bandit.ARM_CAP)
        assertEquals(0.75, Bandit.VETO_REJECT_RATE)
        assertEquals(6.0, Bandit.VETO_MIN_EVIDENCE)
        assertEquals(0.25, LyricMoodConfig.MAX_DELTA)
        assertEquals(0.05, Calibration.GROUND_TRUTH_CAP)
        assertEquals(5, History.TOP_N)
        assertEquals(3 * 365 + 1, History.RETENTION_DAYS)
        assertEquals(366, History.DAYS_PER_LOOKBACK_YEAR)
        assertEquals(24, Visualizer.BAR_COUNT)
        assertEquals(listOf(0, 2, 4, 6, 8, 12), Crossfade.CHOICES_SECONDS)
        assertEquals(listOf(0.75, 1.0, 1.25, 1.5, 2.0), PlaybackRate.ALLOWED)
        assertEquals(listOf(15, 25, 45), Focus.CHOICES_MINUTES)
        assertEquals(listOf("sleep", "focus", "crossfade"), VOLUME_FADE_PRECEDENCE)
    }
}
