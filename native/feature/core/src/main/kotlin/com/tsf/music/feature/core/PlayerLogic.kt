package com.tsf.music.feature.core

import com.tsf.music.core.model.Track
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/** Instant-tap model — port of `src/player/miniModel.ts` (F25). */
data class MiniDisplay(
    val shown: Track?,
    val tuning: Boolean,
)

fun miniDisplay(active: Track?, optimistic: Track?): MiniDisplay = when {
    active != null -> MiniDisplay(active, false)
    optimistic != null -> MiniDisplay(optimistic, true)
    else -> MiniDisplay(null, false)
}

const val DOUBLE_TAP_MS = 320L

fun isDoubleTap(now: Long, lastAt: Long, windowMs: Long = DOUBLE_TAP_MS): Boolean {
    if (lastAt <= 0L) return false
    val gap = now - lastAt
    return gap in 0L..windowMs
}

/** Striped progress bar / bookmark gesture contract (F24). */
enum class PressVerdict { SCRUB, BOOKMARK }

sealed interface ProgressRelease {
    data class SaveBookmark(val positionSec: Double) : ProgressRelease
    data class DeleteBookmark(val positionSec: Double) : ProgressRelease
    data class JumpBookmark(val positionSec: Double) : ProgressRelease
    data class ScrubEnd(val positionSec: Double) : ProgressRelease
    data object Cancel : ProgressRelease
}

object ProgressSpec {
    const val STRIPE_COUNT = 90
    const val TRACK_HEIGHT_DP = 14
    const val TRACK_BORDER_DP = 2
    const val STRIPE_WIDTH_DP = 6
    const val STRIPE_GAP_DP = 2
    const val BOOKMARK_DOT_WIDTH_DP = 6
    const val BOOKMARK_DOT_INSET_DP = 1
    const val LONG_PRESS_MS = 550L
    const val MOVE_TOLERANCE_PX = 10.0
    const val SNAP_MS = 1000L
    const val DOT_HIT_PX = 14.0
    const val DOT_DELETE_PX = 4.0
    const val PER_TRACK_CAP = 50
    const val TOTAL_CAP = 500
    const val MAX_NOTE_CHARS = 120

    fun progressRatio(positionMs: Long, durationMs: Long): Float {
        if (durationMs <= 0L) return 0f
        return min(1.0, max(0.0, positionMs.toDouble() / durationMs.toDouble())).toFloat()
    }

    fun snapBookmarkPosition(positionMs: Long): Long {
        val snapped = jsRoundHalfUp(positionMs.toDouble() / SNAP_MS.toDouble()) * SNAP_MS
        return max(0L, snapped)
    }

    private fun jsRoundHalfUp(v: Double): Long = floor(v + 0.5).toLong()

    fun bookmarkIdOf(recordingKey: String, positionMs: Long): String =
        "$recordingKey:${max(0L, jsRoundHalfUp(positionMs.toDouble() / SNAP_MS.toDouble()))}"

    fun sanitizeBookmarkNote(raw: String): String {
        // Exact source regex: strips C0 controls except TAB/LF/CR, plus DEL.
        val cleaned = buildString {
            for (ch in raw) {
                val c = ch.code
                val stripped = c in 0x00..0x08 || c == 0x0B || c == 0x0C ||
                    c in 0x0E..0x1F || c == 0x7F
                if (!stripped) append(ch)
            }
        }
        return cleaned.trim().take(MAX_NOTE_CHARS)
    }

    fun bookmarkTimeLabel(positionMs: Long): String {
        val totalSec = max(0L, jsRoundHalfUp(positionMs.toDouble() / 1000.0))
        val m = totalSec / 60
        val s = totalSec % 60
        return "$m:${s.toString().padStart(2, '0')}"
    }

    fun classifyPress(heldMs: Long, travelPx: Double): PressVerdict =
        if (heldMs >= LONG_PRESS_MS && travelPx <= MOVE_TOLERANCE_PX) PressVerdict.BOOKMARK else PressVerdict.SCRUB

    fun nearestBookmark(
        xPx: Double,
        widthPx: Double,
        durationSec: Double,
        bookmarksSec: List<Double>,
        hitPx: Double,
    ): Double? {
        val w = if (widthPx > 0.0) widthPx else 1.0
        var bestDist = hitPx
        var best: Double? = null
        val safeDuration = max(1.0, durationSec)
        for (sec in bookmarksSec) {
            val dotX = min(1.0, sec / safeDuration) * w
            val d = abs(dotX - xPx)
            if (d <= bestDist) {
                bestDist = d
                best = sec
            }
        }
        return best
    }

    /**
     * Resolve a progress-bar pan release. A held-still press (≥550ms, ≤10px)
     * is a bookmark operation: on a dot (narrow 4px radius) deletes, elsewhere
     * saves and cancels the seek. A quick tap near a dot (14px generous radius)
     * jumps to it; every other release scrubs to the release position.
     */
    fun resolveRelease(
        heldMs: Long,
        travelPx: Double,
        xPx: Double,
        widthPx: Double,
        durationSec: Double,
        bookmarksSec: List<Double>,
        scrubValueSec: Double,
    ): ProgressRelease {
        val w = if (widthPx > 0.0) widthPx else 1.0
        val x = clampDouble(xPx, 0.0, w)
        val sec = (x / w) * durationSec
        if (classifyPress(heldMs, travelPx) == PressVerdict.BOOKMARK) {
            val hit = nearestBookmark(x, w, durationSec, bookmarksSec, DOT_DELETE_PX)
            return if (hit != null) ProgressRelease.DeleteBookmark(hit) else ProgressRelease.SaveBookmark(sec)
        }
        if (travelPx <= MOVE_TOLERANCE_PX) {
            val tapHit = nearestBookmark(x, w, durationSec, bookmarksSec, DOT_HIT_PX)
            if (tapHit != null) return ProgressRelease.JumpBookmark(tapHit)
        }
        return ProgressRelease.ScrubEnd(if (scrubValueSec.isFinite()) scrubValueSec else sec)
    }

    private fun clampDouble(v: Double, minValue: Double, maxValue: Double): Double =
        if (v < minValue) minValue else if (v > maxValue) maxValue else v
}

object SleepSpec {
    val CHOICES_MINUTES: List<Int> = listOf(15, 30, 45, 60)
    const val FADE_MS = 8000L

    fun endAtMs(minutes: Int, nowMs: Long): Long = nowMs + minutes * 60_000L

    fun fadeFactor(remainingMs: Long, fadeMs: Long = FADE_MS): Double {
        if (fadeMs <= 0L) return if (remainingMs <= 0L) 0.0 else 1.0
        return (remainingMs.toDouble() / fadeMs.toDouble()).coerceIn(0.0, 1.0)
    }

    fun statusLine(endAtMs: Long?, nowMs: Long): String {
        if (endAtMs == null) return "THE QUEUE WAVES GOODNIGHT — NO SUDDEN SILENCE"
        val remainingMin = max(1L, ceil((endAtMs - nowMs).toDouble() / 60_000.0).toLong())
        return "MUSIC STOPS IN $remainingMin MIN · FADES THE LAST 8S"
    }

    fun chipLabel(activeMinutes: Int?, endAtMs: Long?, nowMs: Long): String {
        if (activeMinutes == null || endAtMs == null) return "SLEEP"
        val remainingMin = max(1L, ceil((endAtMs - nowMs).toDouble() / 60_000.0).toLong())
        return "SLEEP · ${remainingMin}M"
    }
}

object PlayerSpec {
    const val WASH_ART_OPACITY = 0.14
    const val WASH_MID_ALPHA = 0.55
    const val WASH_MID_LOCATION = 0.45f
    const val STAMP_SIZE_DP = 58
    const val STAMP_ROTATION_DEG = 8f
    const val TITLE_SIZE_SP = 28f
    const val ART_CARD_SHADOW_DP = 8
    const val PLAY_BUTTON_DP = 66
    const val SMALL_BUTTON_DP = 42
    const val LIKE_BUTTON_DP = 40
    const val QUEUE_SHEET_FRACTION = 0.78f
    const val QUEUE_SHEET_BORDER_DP = 3
    const val QUEUE_PILL_SWITCH_DP = 8
    const val QUEUE_SHEET_PILL_HEIGHT_DP = 34
    const val HEART_BURST_MS = 640L
    val PLAYBACK_RATES: List<Double> = listOf(0.75, 1.0, 1.25, 1.5, 2.0)
    val CROSSFADE_CHOICES: List<Int> = listOf(0, 2, 4, 6, 8, 12)
    const val VIBE_MIN_TRACKS = 4
    const val FOCUS_FADE_MS = 8000L
    const val FOCUS_BREAK_MS = 5 * 60_000L
    const val MEMORY_PREVIEW_COUNT = 3
    const val MEMORY_MAX_NOTE_CHARS = 240
    val FOCUS_CHOICES_MINUTES: List<Int> = listOf(15, 25, 45)

    fun playerWashStops(palette: DynamicPalette, paper: String = "#F4F1EA"): List<Pair<Float, String>> = listOf(
        0f to paper,
        WASH_MID_LOCATION to PaletteEngine.withAlpha(palette.wash, WASH_MID_ALPHA),
        1f to paper,
    )

    fun focusEndAt(minutes: Int, nowMs: Long): Long {
        val safeMinutes = max(1, minutes)
        return nowMs + safeMinutes * 60_000L
    }

    fun focusFadeFactor(remainingMs: Long, fadeMs: Long = FOCUS_FADE_MS): Double {
        if (fadeMs <= 0L) return if (remainingMs <= 0L) 0.0 else 1.0
        return (remainingMs.toDouble() / fadeMs.toDouble()).coerceIn(0.0, 1.0)
    }

    fun focusClock(remainingMs: Long): String {
        val totalSec = max(0L, remainingMs / 1000L)
        val m = totalSec / 60
        val s = totalSec % 60
        return "${m.toString().padStart(2, '0')}:${s.toString().padStart(2, '0')}"
    }

    fun upNext(queue: List<Track>, activeId: String?): List<Track> {
        if (queue.isEmpty()) return emptyList()
        val index = if (activeId == null) -1 else queue.indexOfFirst { it.id == activeId }
        if (index < 0) return queue
        return queue.drop(index + 1)
    }

    fun queueMeta(upNextCount: Int, smartShuffle: Boolean): String =
        "${upNextCount + 1} TRACKS · SMART SHUFFLE ${if (smartShuffle) "ON" else "OFF"}"

    fun vibeSortNote(upNextCount: Int): String =
        if (upNextCount >= VIBE_MIN_TRACKS) {
            "SHUFFLE BY VIBE"
        } else {
            "QUEUE $upNextCount/$VIBE_MIN_TRACKS — SHUFFLE BY VIBE NEEDS $VIBE_MIN_TRACKS UPCOMING TRACKS"
        }

    fun focusArtSize(baseArtSize: Int): Int = floor(baseArtSize * 0.72).toInt()
}

object MiniSpec {
    const val PROGRESS_POLL_MS = 500
    const val ART_SIZE_DP = 38
    const val EQ_SIZE_DP = 12
    const val SHADOW_DP = 4
    const val PROGRESS_HEIGHT_DP = 4
    const val TITLE_SIZE_SP = 12.5f
    const val TUNING_LABEL = "TUNING IN…"
    const val FLOAT_BOTTOM_OFFSET_DP = 66 // tab bar 66 + insets + 6 spacing
    const val TOAST_BOTTOM_DP = 148
}
