package com.tsf.music.core.audio

/**
 * Audio tuning table — verbatim port of the player/audio sections of
 * `src/ai/core/constants.ts` (v5.3.0). House law ④: tuning literals live
 * here, not beside algorithms.
 */

enum class TempoClass(val wire: String) {
    SLOW("slow"),
    MID("mid"),
    FAST("fast");

    companion object {
        fun fromWire(raw: String?): TempoClass = when (raw?.trim()?.lowercase()) {
            "slow" -> SLOW
            "fast" -> FAST
            else -> MID
        }
    }
}

enum class FadeOwner(val wire: String, val priority: Int) {
    SLEEP("sleep", 0),
    FOCUS("focus", 1),
    CROSSFADE("crossfade", 2),
}

/** Wave-1 volume arbitration precedence: sleep > focus > crossfade. */
val VOLUME_FADE_PRECEDENCE: List<FadeOwner> = listOf(
    FadeOwner.SLEEP,
    FadeOwner.FOCUS,
    FadeOwner.CROSSFADE,
)

object SmartVolumeTuning {
    const val HIGH_ENERGY: Double = 0.85
    const val LOW_ENERGY: Double = 0.3
    const val HIGH_FLOOR: Double = 0.82
    const val LOW_LIFT: Double = 1.05
    const val MIN: Double = 0.8
    const val MAX: Double = 1.05
    const val DEFAULT_ON: Boolean = true
}

object ReplayGainTuning {
    const val TARGET_LUFS: Double = -14.0
    const val MAX_BOOST_DB: Double = 6.0
    const val MAX_CUT_DB: Double = 6.0
    val MIN_FACTOR: Double = Math.pow(10.0, -6.0 / 20.0)
    val MAX_FACTOR: Double = Math.pow(10.0, 6.0 / 20.0)
}

object CrossfadeTuning {
    const val MAX_SECONDS: Int = 12
    val CHOICES_SECONDS: List<Int> = listOf(0, 2, 4, 6, 8, 12)
    const val DEFAULT_SECONDS: Int = 0
    const val BACK_JUMP_TOLERANCE_SEC: Double = 0.25
    const val CURVE: String = "cosine"
}

object PlaybackRateTuning {
    val ALLOWED: List<Double> = listOf(0.75, 1.0, 1.25, 1.5, 2.0)
    const val DEFAULT_RATE: Double = 1.0
    const val KEY: String = "tsf.playbackRate.v1"
}

object VisualizerTuning {
    const val BAR_COUNT: Int = 24
    const val MIN_AMPLITUDE: Double = 14.0
    const val MAX_AMPLITUDE: Double = 46.0
    const val MIN_SPEED: Double = 0.8
    const val MAX_SPEED: Double = 1.6
    const val TEMPO_FAST_BONUS: Double = 0.15
    const val WASH_AMPLITUDE: Double = 6.0
    const val WASH_SPEED: Double = 0.6
    const val MIN_BAR_SCALE: Double = 0.35
    const val WAVE_PERIOD_MS: Double = 4000.0
    const val BREATH_DEPTH: Double = 0.2
    const val LOOP_BASE_MS: Double = 1100.0
    const val SPEED_FLOOR: Double = 0.1
    const val UP_STROKE_SHARE: Double = 0.42
    const val FFT_WINDOW: Int = 2048
    const val BAND_TARGET_FPS: Int = 30
}

object QueuePersistTuning {
    const val KEY: String = "tsf.queue.v1"
    const val MAX_TRACKS: Int = 50
    const val TTL_MS: Long = 24L * 60L * 60L * 1000L
    const val DEBOUNCE_MS: Long = 500L
    const val ACTIVE_BACKFILL: Int = 10
}

object PrewarmTuning {
    const val AHEAD: Int = 2
    const val CAP: Int = 5
    const val TTL_MS: Long = 30_000L
    const val MIN_SAVED_MS: Long = 500L
    const val RANGE_BYTES: Int = 65_536
    const val RANGE_TTL_MS: Long = 30_000L
    const val RANGE_CAP: Int = 8
}

object ImagePrewarmTuning {
    const val AHEAD: Int = 5
    const val CAP: Int = 60
    const val TTL_MS: Long = 10L * 60L * 1000L
    const val NET_REFRESH_MS: Long = 30_000L
}

object FocusTuning {
    val CHOICES_MINUTES: List<Int> = listOf(15, 25, 45)
    const val DEFAULT_MINUTES: Int = 25
    const val FADE_MS: Double = 8000.0
    const val BREAK_MINUTES: Int = 5
    const val MAX_ENERGY: Double = 0.45
    const val PICKS_COUNT: Int = 12
}

object SleepTuning {
    const val FADE_MS: Double = 8000.0
    const val TICK_MS: Long = 500L
}

object KineticTuning {
    const val ACTIVE_FONT_SIZE: Int = 24
    const val INACTIVE_FONT_SIZE: Int = 14
    const val LINE_HEIGHT: Int = 40
    const val INACTIVE_OPACITY: Double = 0.38
}

object KaraokeTuning {
    const val ACTIVE_WORD_FONT_SIZE: Int = 28
    const val SUNG_DIM: Double = 0.75
    const val UPCOMING_LIFT: Double = 0.12
    const val TAIL_MS: Long = 6000L
}

object HapticsTuning {
    const val BEAT_SLOW_MS: Long = 857L
    const val BEAT_MID_MS: Long = 667L
    const val BEAT_FAST_MS: Long = 500L
    const val FLOOR_INTERVAL_MS: Long = 500L
    const val KEY_REDUCED: String = "tsf.reducedHaptics.v1"
    const val KEY_GENRE_MODE: String = "tsf.hapticGenreMode.v1"
}

object CinemaTuning {
    const val DURATION_MS: Long = 340L
    const val ARM_TTL_MS: Long = 600L
    const val CONSUME_RETRY_MS: Long = 150L
    const val LOAD_WAIT_MS: Long = 800L
    const val DOUBLE_TAP_WINDOW_MS: Long = 320L
}

object BookmarksTuning {
    const val PER_TRACK_CAP: Int = 50
    const val TOTAL_CAP: Int = 500
    const val MAX_NOTE_CHARS: Int = 120
    const val LONG_PRESS_MS: Long = 550L
    const val MOVE_TOLERANCE_PX: Double = 10.0
    const val SNAP_MS: Long = 1000L
    const val DOT_HIT_PX: Double = 14.0
    const val DOT_DELETE_PX: Double = 4.0
}

object QueueVibeTuning {
    const val MISSING_ENERGY: Double = 0.5
    const val MIN_TRACKS: Int = 4
}

object CadenceTuning {
    const val AI_MAX_ENERGY_STEP: Double = 0.25
}

object SpreadShuffleTuning {
    const val SEED_BUCKET_MS: Long = 1024L
    const val DOMINANT_DEMAND_IDEAL: Double = 5.0
}

internal fun jsRound(v: Double): Long = Math.floor(v + 0.5).toLong()
