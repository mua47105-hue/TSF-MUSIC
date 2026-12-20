package com.tsf.music.core.mindbeat

import com.tsf.music.core.model.ListenGrade
import kotlin.math.pow

/**
 * MINDBEAT — the single tuning table (plan Appendix C), ported verbatim
 * from `src/ai/core/constants.ts`.
 *
 * Every number is a starting value with a stated tuning protocol, never a
 * magic constant. Nothing in the intelligence stack may hard-code a weight,
 * threshold or half-life: it must live here so tuning is a one-file edit.
 */

// ── Daypart blocks (§6.3, Heggli-verified structure) ────────────────────

enum class BlockName(val wire: String) {
    MORNING("morning"),
    AFTERNOON("afternoon"),
    EVENING("evening"),
    NIGHT("night"),
    LATE_NIGHT("lateNight"),
    ;

    companion object {
        fun fromWire(wire: String): BlockName? = entries.firstOrNull { it.wire == wire }
    }
}

enum class DayKind(val wire: String) {
    WEEKDAY("weekday"),
    WEEKEND("weekend"),
}

data class BlockWindow(val block: BlockName, val from: Int, val to: Int)

// ── Listen grades / blame splits (§5.2) ─────────────────────────────────

/** Blame splits: where a grade's evidence lands (artist/track/mood/session). */
data class BlameSplit(
    val artist: Double,
    val track: Double,
    val mood: Double,
    val session: Double,
) {
    val total: Double get() = artist + track + mood + session
}

object BlameSplits {
    val INSTANT_REJECT = BlameSplit(artist = 0.4, track = 0.2, mood = 0.2, session = 0.2)
    val EARLY_SKIP = BlameSplit(artist = 0.5, track = 0.25, mood = 0.25, session = 0.0)
    val MID_SKIP = BlameSplit(artist = 0.6, track = 0.3, mood = 0.1, session = 0.0)
    val LATE_SKIP = BlameSplit(artist = 0.6, track = 0.3, mood = 0.1, session = 0.0)
    val COMPLETED = BlameSplit(artist = 0.6, track = 0.3, mood = 0.1, session = 0.0)
    val HEART = BlameSplit(artist = 0.7, track = 0.3, mood = 0.0, session = 0.0)
    val DOWNLOAD = BlameSplit(artist = 0.7, track = 0.3, mood = 0.0, session = 0.0)

    /** `blameKey()` in profile.ts: HEART/DOWNLOAD/NOT_FOR_ME are discrete signals. */
    fun forGrade(grade: ListenGrade): BlameSplit? = when (grade) {
        ListenGrade.INSTANT_REJECT -> INSTANT_REJECT
        ListenGrade.EARLY_SKIP -> EARLY_SKIP
        ListenGrade.MID_SKIP -> MID_SKIP
        ListenGrade.LATE_SKIP -> LATE_SKIP
        ListenGrade.COMPLETED, ListenGrade.REPLAY -> COMPLETED
        else -> null
    }
}

// ── Half-lives, days (§6.2) ─────────────────────────────────────────────

object HalfLife {
    const val HEART: Double = 180.0
    const val ARTIST: Double = 45.0
    const val GENRE: Double = 60.0
    const val LANGUAGE: Double = 90.0
    const val ERA: Double = 120.0
    const val DAYPART_CELL: Double = 30.0
    const val SKIP_PROFILE: Double = 180.0
    const val COPLAY_EDGE: Double = 60.0
    const val SOURCE_TRUST: Double = 21.0
    const val BANDIT_ARM: Double = 30.0
}

// ── Decision-engine score weights (§8.3) ────────────────────────────────

object ScoreWeights {
    const val PROFILE_AFFINITY: Double = 1.0
    const val SESSION_FIT: Double = 1.2
    const val DAYPART_FIT: Double = 0.8
    const val FRESHNESS: Double = 0.6
    const val SOURCE_TRUST: Double = 0.4
    const val BANDIT: Double = 0.5
    const val FLOW_NEXT: Double = 0.4
}

/** Energy tolerance before the quadratic penalty kicks in. */
const val ENERGY_TOLERANCE: Double = 0.2

// ── Exploration budget (§8.4) ───────────────────────────────────────────

object Exploration {
    const val COLD_START_EPSILON: Double = 0.5
    const val MATURE_EPSILON: Double = 0.15
    const val FLOOR_EPSILON: Double = 0.1
    const val CROSS_LANGUAGE_MAX: Double = 0.2
    const val CONVERSION_TARGET: Double = 0.1
    const val AUTO_DROP_PER_WEEK: Double = 0.02
}

// ── Session (§7.1) ──────────────────────────────────────────────────────

object SessionConfig {
    const val WINDOW_TRACKS: Int = 12
    val RECENCY_TIERS: List<Int> = listOf(3, 2, 1)
    const val STORM_THRESHOLD: Int = 3
    const val STORM_WINDOW: Int = 6
    const val GAP_MINUTES: Int = 30
    const val MAX_SAME_ARTIST_PER6: Int = 2

    /** 45 min. NOTE: the constant exists but is NOT enforced (parity with TS). */
    const val MAX_MINUTES: Int = 45 * 60
}

// ── Cadence (Appendix C) ────────────────────────────────────────────────

object Cadence {
    const val SMART_SHUFFLE_RATIO: Int = 3
    const val SMART_SHUFFLE_MIN_TRACKS: Int = 15
    const val HEAL_BACKOFF: Int = 4
    const val SAVE_TIGHTEN: Int = 2
    const val RADIO_DRIFT_EVERY: Int = 5
    const val RADIO_DEDUP_SIZE: Int = 100
    const val RADIO_DEDUP_TTL_DAYS: Int = 7
    const val RADIO_PREFETCH: Int = 2
    const val MIXES_MIN: Int = 3
    const val MIXES_MAX: Int = 6
    val MIX_CORE_BRIDGE_FRESH: List<Double> = listOf(0.6, 0.25, 0.15)
    const val MIX_MAX_REPEAT_FROM_YESTERDAY: Double = 0.3
    const val REFRESH_AFTER_SESSIONS: Int = 3
    const val WEEKLY_SIZE: Int = 30
    val WEEKLY_CORE_BRIDGE_FRESH: List<Double> = listOf(0.35, 0.4, 0.25)
    const val WEEKLY_MAX_PREV_REPEAT: Double = 0.3
    const val WEEKLY_MIN_TRACKS: Int = 8
    const val AI_POOL_MIN: Int = 60
    const val AI_POOL_MAX: Int = 120
    const val AI_OUTPUT: Int = 25
    const val AI_OUTPUT_MIN: Int = 18
    const val AI_ARTIST_CAP: Int = 5
    const val AI_MAX_ENERGY_STEP: Double = 0.25
}

object Blocks {
    /** Weekday boundaries (local hours). Weekend shifts +2h via WEEKEND_SHIFT_HOURS. */
    val WEEKDAY: List<BlockWindow> = listOf(
        BlockWindow(BlockName.MORNING, 5, 11),
        BlockWindow(BlockName.AFTERNOON, 11, 16),
        BlockWindow(BlockName.EVENING, 16, 20),
        BlockWindow(BlockName.NIGHT, 20, 24),
        BlockWindow(BlockName.LATE_NIGHT, 0, 5),
    )
}

const val WEEKEND_SHIFT_HOURS: Int = 2

/** Personal calibration may move learned boundaries ±90 min after day 14. */
const val BOUNDARY_CALIBRATION_MIN: Int = 14
const val BOUNDARY_CALIBRATION_MAX_MIN: Int = 90

// ── Ledger retention (§5.4) ─────────────────────────────────────────────

object Retention {
    const val RAW_EVENT_DAYS: Int = 90
    const val SESSION_DAYS: Int = 180
    const val MAX_RAW_EVENTS: Int = 20000
    const val COMPACT_BATCH: Int = 2000
    const val REPLAY_WINDOW_DAYS: Int = 7
}

// ── Performance budgets (§10.3) ─────────────────────────────────────────

object PerfBudgets {
    const val DECISION_QUERY_MS: Int = 150
    const val PROFILE_READ_MS: Int = 50
    const val COPLAY_LOOKUP_MS: Int = 20
    const val LEDGER_WRITE_AMORTIZED_MS: Int = 10
    const val PROFILE_REBUILD_MS: Int = 3000
    const val COLD_START_DELTA_MS: Int = 80
    const val AI_PLAYLIST_END_TO_END_MS: Int = 10000
}

// ── Skip-grade boundaries (§5.2) ────────────────────────────────────────

object SkipThresholds {
    const val INSTANT_SECONDS: Double = 5.0
    const val EARLY_SECONDS: Double = 30.0
    const val MID_RATIO: Double = 0.3
    const val LATE_RATIO: Double = 0.75
    const val COMPLETED_RATIO: Double = 0.95
    const val REPLAY_WINDOW_DAYS: Int = 7
    const val HEART_CONTRADICT_INSTANT_SKIPS: Int = 2
}

/** Heartbeat cadence. */
const val HEARTBEAT_SECONDS: Int = 10

/** 30-second rule (industry stream definition, §9.7). */
const val STREAM_COUNT_SECONDS: Int = 30

// ── Onboarding (§6.7 / §9.9) ────────────────────────────────────────────

object Onboarding {
    const val PICK_COUNT: Int = 5
    const val SEED_WEIGHT: Double = 3.0
    const val GENRE_SEED_WEIGHT: Double = 2.2
    const val FIRST_SESSIONS_EXPLORE: Int = 5
}

// ── Profile normalization (§6.2) ────────────────────────────────────────

object Normalization {
    const val TOP_ARTIST_READ: Int = 10
    const val MIN_EVIDENCE_FOR_EXPLAIN: Int = 3
}

// ── THE LIGHTWEIGHT GENIUS LIFT ─────────────────────────────────────────

object Dataset {
    const val CONFIDENCE: Double = 0.8
    const val LOAD_BUDGET_MS: Int = 2000
    const val MAX_GZIP_BYTES: Int = 2_621_440
    const val MAX_ROWS: Int = 200_000
}

object Bandit {
    const val ARM_CAP: Int = 2000
    const val PRIOR_STRENGTH: Double = 1.0
    const val SEED_ALPHA: Double = 3.0
    const val SEED_BETA: Double = 1.0
    const val VETO_REJECT_RATE: Double = 0.75
    const val VETO_MIN_EVIDENCE: Double = 6.0
    const val PENDING_CAP: Int = 100
    const val SEED_QUEUE_CAP: Int = 50
    const val FLUSH_DEBOUNCE_MS: Int = 4000
}

object Flow {
    const val OUT_EDGE_CAP: Int = 8
    const val EDGE_WEIGHT_FLOOR: Double = 0.02
    const val GLOBAL_EDGE_CAP: Int = 3000
    const val DAYPART_BONUS_MIN_COUNT: Int = 2
    const val DAYPART_BONUS_MULTIPLIER: Double = 1.25
}

object LyricMoodConfig {
    const val CONFIDENCE: Double = 0.6
    const val MAX_DELTA: Double = 0.25
    const val CACHE_CAP: Int = 1000
    const val MIN_HITS: Int = 3
}

object SimilarityConfig {
    const val MIN_SHARED_TAGS: Int = 2
    const val ARTIST_TAG_WEIGHT: Double = 0.3
    const val PER_ARTIST_CAP: Int = 2
    const val POOL_MIN: Int = 60
    const val POOL_MAX: Int = 120
    const val CACHE_DAYS: Int = 7
}

/** BAR 2.2 — behavioral calibration against ground-truth-ish sources. */
object Calibration {
    const val GROUND_TRUTH_CAP: Double = 0.05
}

/** BAR 3.8 — session-aware search ranking (tie-breaker, never SIG). */
object SearchVibe {
    const val MAX_BONUS: Double = 0.5
    val TARGET_ENERGY: Map<String, Double> = mapOf(
        "PEAK" to 0.85,
        "FLOW" to 0.7,
        "WIND_DOWN" to 0.2,
    )
}

/** Phase 1 — captured (free) genre evidence weight = explicit seed × 0.5 = 1.1. */
const val CAPTURED_GENRE_WEIGHT: Double = Onboarding.GENRE_SEED_WEIGHT * 0.5

// ── Player/audio tuning constants referenced by shared surfaces ─────────

object SmartVolume {
    const val HIGH_ENERGY: Double = 0.85
    const val LOW_ENERGY: Double = 0.3
    const val HIGH_FLOOR: Double = 0.82
    const val LOW_LIFT: Double = 1.05
    const val MIN: Double = 0.8
    const val MAX: Double = 1.05
    const val DEFAULT_ON: Boolean = true
}

object ReplayGain {
    const val TARGET_LUFS: Double = -14.0
    const val MAX_BOOST_DB: Double = 6.0
    const val MAX_CUT_DB: Double = 6.0
    val MIN_FACTOR: Double = 10.0.pow(-6.0 / 20.0)
    val MAX_FACTOR: Double = 10.0.pow(6.0 / 20.0)
}

object Crossfade {
    const val MAX_SECONDS: Int = 12
    val CHOICES_SECONDS: List<Int> = listOf(0, 2, 4, 6, 8, 12)
    const val DEFAULT_SECONDS: Int = 0
    const val BACK_JUMP_TOLERANCE_SEC: Double = 0.25
    const val CURVE: String = "cosine"
}

object PlaybackRate {
    val ALLOWED: List<Double> = listOf(0.75, 1.0, 1.25, 1.5, 2.0)
    const val DEFAULT_RATE: Double = 1.0
}

val VOLUME_FADE_PRECEDENCE: List<String> = listOf("sleep", "focus", "crossfade")

object SmartFolders {
    const val HEAVY_WINDOW_DAYS: Int = 14
    const val HEAVY_MIN_PLAYS: Int = 10
    const val FORGOTTEN_DAYS: Int = 90
    const val GRAVEYARD_WINDOW_DAYS: Int = 90
    const val GRAVEYARD_MIN_PLAYS: Int = 3
    const val GRAVEYARD_SKIP_RATIO: Double = 0.6
}

object MetaOverrides {
    const val CAP: Int = 500
}

object Wrapped {
    const val MIN_STREAMS: Int = 10
    const val MIDNIGHT_FROM_HOUR: Int = 0
    const val MIDNIGHT_TO_HOUR: Int = 4
    const val AURA_SPLIT: Double = 0.5
    const val TOP_ARTIST_COUNT: Int = 5
    const val TOP_TRACK_COUNT: Int = 5
}

object TasteDna {
    const val VERSION: Int = 1
    const val ARTIST_COUNT: Int = 20
    const val GENRE_COUNT: Int = 8
    const val BRIDGE_PER_SIDE: Int = 5
    const val BLEND_TRACKS: Int = 25
    const val MIN_ARTISTS_FOR_SHARE: Int = 3
    const val RESOLVE_BUDGET_MS: Int = 8000
}

object Kinetic {
    const val ACTIVE_FONT_SIZE: Int = 24
    const val INACTIVE_FONT_SIZE: Int = 14
    const val LINE_HEIGHT: Int = 40
    const val INACTIVE_OPACITY: Double = 0.38
}

object Haptics {
    val BEAT_INTERVAL_MS: Map<String, Int> = mapOf("slow" to 857, "mid" to 667, "fast" to 500)
    val BEAT_STYLE: Map<String, String> = mapOf("slow" to "soft", "mid" to "light", "fast" to "light")
    const val FLOOR_INTERVAL_MS: Int = 500
}

object Visualizer {
    const val BAR_COUNT: Int = 24
    const val MIN_AMPLITUDE: Int = 14
    const val MAX_AMPLITUDE: Int = 46
    const val MIN_SPEED: Double = 0.8
    const val MAX_SPEED: Double = 1.6
    const val TEMPO_FAST_BONUS: Double = 0.15
    const val WASH_AMPLITUDE: Int = 6
    const val WASH_SPEED: Double = 0.6
    const val MIN_BAR_SCALE: Double = 0.35
    const val WAVE_PERIOD_MS: Int = 4000
    const val BREATH_DEPTH: Double = 0.2
    const val LOOP_BASE_MS: Int = 1100
    const val SPEED_FLOOR: Double = 0.1
    const val UP_STROKE_SHARE: Double = 0.42
}

object Karaoke {
    const val ACTIVE_WORD_FONT_SIZE: Int = 28
    const val SUNG_DIM: Double = 0.75
    const val UPCOMING_LIFT: Double = 0.12
    const val TAIL_MS: Int = 6000
}

object QueueVibe {
    const val MISSING_ENERGY: Double = 0.5
    const val MIN_TRACKS: Int = 4
}

data class MoodPoint(val energy: Double, val valence: Double)
data class CannedJourney(val label: String, val from: MoodPoint, val to: MoodPoint)

object MoodJourney {
    const val MAX_STEP: Double = 0.15
    const val MAX_CANDIDATE_DISTANCE: Double = 0.3
    const val DEFAULT_COUNT: Int = 12
    val CANNED: List<CannedJourney> = listOf(
        CannedJourney("ANXIOUS → CALM", MoodPoint(0.85, 0.25), MoodPoint(0.2, 0.75)),
        CannedJourney("FLAT → LIFTED", MoodPoint(0.4, 0.35), MoodPoint(0.85, 0.85)),
    )
    const val ARTIST_POOL: Int = 4
    const val CANDIDATE_CAP: Int = 40
    const val ROWS_PER_ARTIST: Int = 12
}

object SessionMemory {
    const val MAX_SNAPSHOTS: Int = 3
    const val MIN_TRACKS: Int = 3
    const val MAX_SEED_TRACKS: Int = 25
    const val FRESH_SHARE: Double = 0.3
    const val RESUME_COUNT: Int = 12
    const val ROWS_PER_ARTIST: Int = 12
}

object DecadeRadio {
    const val MIN_YEAR: Int = 1950
    const val MAX_YEAR: Int = 2077
    const val DEFAULT_COUNT: Int = 12
    const val THIN_COUNT: Int = 5
    const val ROWS_PER_RUNG: Int = 20
}

object ArtistTimeline {
    const val THIN_DECADE: Int = 3
    const val MAX_TRACKS: Int = 60
}

object Concert {
    const val VERSION: Int = 1
    const val MAX_TRACKS: Int = 50
    const val CLOCK_DRIFT_MS: Int = 500
    const val SHARE_LEAD_IN_MS: Int = 30_000
    const val JOIN_SCHEDULE_THRESHOLD_MS: Int = 1_500
    const val MAX_CODE_CHARS: Int = 65_536
    const val MAX_TITLE_CHARS: Int = 500
    const val MAX_ARTIST_CHARS: Int = 300
    const val MAX_ID_CHARS: Int = 200
    const val MAX_ARTWORK_CHARS: Int = 1_000
}

object GenreExplorer {
    const val SPACE: Int = 1000
    const val VIEWPORT: Int = 340
    const val MAP_SEED: Int = 1994
    const val MIN_ZOOM: Double = 0.6
    const val MAX_ZOOM: Double = 3.0
    const val PAN_DAMPING: Double = 0.15
    const val PAN_CLAMP_PX: Int = 260
    const val TAP_SLOP_PX: Int = 6
    const val TAP_MAX_MS: Int = 500
    const val MIN_RADIUS: Double = 48.0
    const val MAX_RADIUS: Double = 100.0
    const val RELAX_PASSES: Int = 40
    const val RELAX_GAP: Double = 12.0
    const val ROWS_PER_GENRE: Int = 16
    const val BUBBLE_OPACITY_BASE: Double = 0.55
    const val BUBBLE_OPACITY_SPAN: Double = 0.4
    const val ART_MIN_SIZE: Int = 44
    const val ART_PROBE_SEED: Int = 7919
    const val ART_PROBE_ROWS_MIN: Int = 3
    const val ART_PROBE_ROWS_JITTER: Int = 2
}

object MemoryTags {
    const val CAP: Int = 500
    const val MAX_NOTE_CHARS: Int = 240
    const val PREVIEW_COUNT: Int = 3
}

object Aura {
    const val SLOW_PULSE_MS: Int = 5200
    const val FAST_PULSE_MS: Int = 2100
    const val MIN_GLOW: Double = 0.14
    const val MAX_GLOW: Double = 0.34
    const val DATA_SAVER_CALMS: Boolean = true
}

object Focus {
    val CHOICES_MINUTES: List<Int> = listOf(15, 25, 45)
    const val DEFAULT_MINUTES: Int = 25
    const val FADE_MS: Int = 8000
    const val BREAK_MINUTES: Int = 5
    const val MAX_ENERGY: Double = 0.45
    const val PICKS_COUNT: Int = 12
}

object Prewarm {
    const val AHEAD: Int = 2
    const val CAP: Int = 5
    const val TTL_MS: Int = 30_000
    const val MIN_SAVED_MS: Int = 500
    const val RANGE_BYTES: Int = 65_536
    const val RANGE_TTL_MS: Int = 30_000
    const val RANGE_CAP: Int = 8
}

object SearchPrefetch {
    const val MIN_LENGTH: Int = 3
    const val HIT_BUDGET_MS: Int = 50
}

object ImagePrewarm {
    const val AHEAD: Int = 5
    const val CAP: Int = 60
    const val TTL_MS: Int = 10 * 60_000
    const val NET_REFRESH_MS: Int = 30_000
}

object Cinema {
    const val DURATION_MS: Int = 340
    const val ARM_TTL_MS: Int = 600
    const val CONSUME_RETRY_MS: Int = 150
    const val LOAD_WAIT_MS: Int = 800
    const val DOUBLE_TAP_WINDOW_MS: Int = 320
}

object Stories {
    const val CAP: Int = 1000
    const val MAX_CHARS: Int = 500
}

object Bookmarks {
    const val PER_TRACK_CAP: Int = 50
    const val TOTAL_CAP: Int = 500
    const val MAX_NOTE_CHARS: Int = 120
    const val LONG_PRESS_MS: Int = 550
    const val MOVE_TOLERANCE_PX: Int = 10
    const val SNAP_MS: Int = 1000
    const val DOT_HIT_PX: Int = 14
    const val DOT_DELETE_PX: Int = 4
}

object Radar {
    const val ARTIST_SATURATION: Double = 25.0
    const val LOYALTY_SATURATION: Double = 0.5
    const val ERA_SATURATION: Double = 6.0
    const val MIN_STREAM_MS: Int = 30000
    const val WINDOW_DAYS: Int = 180
    const val CHART_SIZE: Int = 240
}

object History {
    const val TOP_N: Int = 5
    const val RETENTION_DAYS: Int = 3 * 365 + 1
    const val LOOKBACK_YEARS: Int = 3
    const val DAYS_PER_LOOKBACK_YEAR: Int = 366
}

object HermesConfig {
    val EXTRA_FLAGS: List<String> = listOf("-fstrip-function-names")
    const val INLINE_REQUIRES: Boolean = true
}

object YtCipher {
    const val TTL_MS: Long = 6L * 60L * 60L * 1000L
}

object QueuePersist {
    const val MAX_TRACKS: Int = 50
    const val TTL_MS: Long = 24L * 60L * 60L * 1000L
    const val DEBOUNCE_MS: Int = 500
    const val ACTIVE_BACKFILL: Int = 10
}

const val SURPRISE_ENERGY_BAND: Double = 0.1
const val SURPRISE_AFFINITY_FLOOR: Double = 0.1
const val SURPRISE_TOP_GENRE_COUNT: Int = 5

object Parallax {
    const val FACTOR: Double = 0.15
    const val CAP_PX: Int = 20
    const val ITEM_VISIBLE_PERCENT_THRESHOLD: Int = 15
}

object ShuffleRetreat {
    const val STRIKE_THRESHOLD: Int = 2
    const val TOLERANCE_FACTOR: Double = 0.5
    const val CADENCE_DIVISOR: Int = 2
}

object ShelfRank {
    const val IPS_CAP: Int = 200
    const val SEED_GRANULARITY_MS: Int = 30 * 60 * 1000
}

object ShelfReward {
    const val POSITIVE: Double = 1.0
    const val NEGATIVE: Double = 1.0
}

object SingalongDwell {
    const val MIN_OPEN_RATIO: Double = 0.5
    const val WEIGHT: Double = 1.0
}

/** v5.2.1 FIX-A4 — bounded provider fetch timeout. */
const val PROVIDER_FETCH_TIMEOUT_MS: Int = 10_000
