package com.tsf.music.core.audio

import kotlin.math.floor

/**
 * Haptic choreography — exact port of `src/player/haptics.ts` (F10 + B2).
 * Pure decision table: action + track + elapsedMs + settings + hydration
 * gate → HapticSpec | null. No timers, no wall clock, no randomness.
 * JS/UI-thread surface only: the headless playback service NEVER fires
 * haptics (battery law) — this file has no service imports.
 */

enum class HapticAction(val wire: String) {
    BEAT_TICK("beat-tick"),
    HEART_TAP("heart-tap"),
    CRATE_GENERATE("crate-generate"),
    BOOKMARK_SAVE("bookmark-save");

    companion object {
        fun fromWire(raw: String?): HapticAction? = entries.firstOrNull { it.wire == raw?.trim()?.lowercase() }
    }
}

enum class HapticGenreMode(val wire: String) {
    AUTO("auto"),
    UNIFORM("uniform"),
    OFF("off");

    companion object {
        /** Corrupted/unknown persisted values degrade honestly to 'auto'. */
        fun fromWire(raw: String?): HapticGenreMode = when (raw?.trim()?.lowercase()) {
            "uniform" -> UNIFORM
            "off" -> OFF
            else -> AUTO
        }
    }
}

data class HapticTrackInput(
    val tempoClass: TempoClass? = null,
    val genre: String? = null,
)

data class HapticsSettings(
    /** persisted reducedHaptics toggle (false = full haptics, default) */
    val reducedHaptics: Boolean = false,
    /** last beat index a tick fired for (caller-owned memory) */
    val lastBeatIndex: Int = -1,
    /** persisted genre mode; null = auto */
    val genreMode: HapticGenreMode? = null,
)

data class HapticSpec(
    val kind: String,
    val style: String,
)

data class HapticDecision(
    val spec: HapticSpec,
    val beatIndex: Int? = null,
)

data class HapticPatternSpec(
    val fireOn: List<Int>,
    val style: String,
    val disabled: Boolean,
)

private val GENRE_ALIASES: List<Pair<String, String>> = listOf(
    "lofi" to "lofi", "lo-fi" to "lofi", "chillhop" to "lofi", "chill-out" to "lofi", "downtempo" to "lofi",
    "ambient" to "ambient",
    "hip-hop" to "hiphop", "hip hop" to "hiphop", "hiphop" to "hiphop", "rap" to "hiphop", "trap" to "hiphop", "drill" to "hiphop",
    "edm" to "edm", "electronic" to "edm", "dance" to "edm", "house" to "edm", "techno" to "edm", "trance" to "edm", "dubstep" to "edm",
    "classical" to "classical", "orchestral" to "classical", "symphony" to "classical",
    "jazz" to "jazz",
    "bollywood" to "bollywood",
    "rock" to "rock", "punk" to "rock", "metal" to "rock", "grunge" to "rock",
    "pop" to "pop",
)

private fun genreFamily(genre: String?): String? {
    val g = genre?.trim()?.lowercase() ?: return null
    if (g.isEmpty()) return null
    for ((alias, family) in GENRE_ALIASES) {
        if (g == alias) return family
    }
    for ((alias, family) in GENRE_ALIASES) {
        if (g.contains(alias)) return family
    }
    return null
}

private fun beatStyleOf(cls: TempoClass): String = when (cls) {
    TempoClass.SLOW -> "soft"
    TempoClass.MID -> "light"
    TempoClass.FAST -> "light"
}

private fun beatIntervalOf(cls: TempoClass): Long = when (cls) {
    TempoClass.SLOW -> HapticsTuning.BEAT_SLOW_MS
    TempoClass.MID -> HapticsTuning.BEAT_MID_MS
    TempoClass.FAST -> HapticsTuning.BEAT_FAST_MS
}

/** Genre-aware beat pattern table (pure). Unknown genre ⇒ uniform fallback. */
fun hapticPattern(genre: String?, tempoClass: TempoClass): HapticPatternSpec {
    val uniform = HapticPatternSpec(
        fireOn = listOf(0, 1, 2, 3),
        style = beatStyleOf(tempoClass),
        disabled = false,
    )
    return when (genreFamily(genre)) {
        "edm", "hiphop" -> HapticPatternSpec(listOf(0), "heavy", false)
        "classical", "jazz" -> HapticPatternSpec(listOf(0, 1, 2, 3), "soft", false)
        "bollywood" -> HapticPatternSpec(listOf(0, 2), "medium", false)
        "lofi", "ambient" -> HapticPatternSpec(emptyList(), "soft", true)
        "rock", "pop" -> HapticPatternSpec(listOf(0, 1, 2, 3), "medium", false)
        else -> uniform
    }
}

/**
 * THE ONE DECISION TABLE (pure). `hydrated` is the FIX-C3 boot gate:
 * silence before persisted evidence lands (default closed).
 */
fun hapticEvent(
    action: HapticAction,
    track: HapticTrackInput,
    elapsedMs: Double,
    settings: HapticsSettings,
    hydrated: Boolean,
): HapticDecision? {
    if (!hydrated) return null
    if (settings.reducedHaptics) return null
    return when (action) {
        HapticAction.BEAT_TICK -> {
            val mode = settings.genreMode ?: HapticGenreMode.AUTO
            if (mode == HapticGenreMode.OFF) return null
            val cls = track.tempoClass ?: TempoClass.MID
            val interval = beatIntervalOf(cls)
            if (!(elapsedMs >= interval.toDouble())) return null
            val beatIndex = floor(elapsedMs / interval.toDouble()).toInt()
            if (beatIndex <= settings.lastBeatIndex) return null
            if (mode == HapticGenreMode.AUTO) {
                val pattern = hapticPattern(track.genre, cls)
                if (pattern.disabled || pattern.fireOn.isEmpty()) return null
                if (beatIndex % 4 !in pattern.fireOn) return null
                HapticDecision(HapticSpec("impact", pattern.style), beatIndex)
            } else {
                HapticDecision(HapticSpec("impact", beatStyleOf(cls)), beatIndex)
            }
        }
        HapticAction.HEART_TAP -> HapticDecision(HapticSpec("impact", "medium"))
        HapticAction.CRATE_GENERATE -> HapticDecision(HapticSpec("notification", "success"))
        HapticAction.BOOKMARK_SAVE -> HapticDecision(HapticSpec("notification", "success"))
    }
}

/**
 * Module-level runtime mirror of haptics.ts: the hydration flag flips
 * ONLY when the boot read settles (markHapticsHydrated), sticky until
 * an explicit test reset.
 */
object HapticsRuntime {
    @Volatile
    private var hydrated: Boolean = false

    fun markHapticsHydrated() {
        hydrated = true
    }

    fun isHapticsHydrated(): Boolean = hydrated

    fun resetHapticsHydrationForTests() {
        hydrated = false
    }

    fun hapticEvent(
        action: HapticAction,
        track: HapticTrackInput,
        elapsedMs: Double,
        settings: HapticsSettings,
    ): HapticDecision? = hapticEvent(action, track, elapsedMs, settings, hydrated)
}

/** Best-effort sink seam for UI callers (implemented with VibratorService in app layer). */
fun interface HapticSink {
    suspend fun fire(spec: HapticSpec)
}
