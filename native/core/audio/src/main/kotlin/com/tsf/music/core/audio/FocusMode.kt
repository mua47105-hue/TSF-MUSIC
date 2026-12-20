package com.tsf.music.core.audio

import com.tsf.music.core.model.Track
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.max

/**
 * Focus Mode — port of `src/player/focus.ts` (THE TEN · F10 / D36).
 * Pomodoro study timer: arm → focus phase (final 8s linear fade through
 * the bus as owner 'focus', outranked by sleep and resumed after) →
 * break phase (5 min, pauses at phase end) → done. Skip-phase is
 * guarded against double-fire; cancel resumes playback only when the
 * caller says the player was playing.
 */

enum class FocusPhase { FOCUS, BREAK }

data class FocusState(
    val endAt: Long?,
    val minutes: Int?,
    val phase: FocusPhase?,
    val fading: Boolean,
)

/** Literal linear fade ramp over the final 8s. */
fun focusFadeFactor(remainingMs: Double): Double {
    if (!(FocusTuning.FADE_MS > 0.0)) return 1.0
    if (remainingMs >= FocusTuning.FADE_MS) return 1.0
    if (remainingMs <= 0.0) return 0.0
    return max(0.0, minOf(1.0, remainingMs / FocusTuning.FADE_MS))
}

/** Pure timer math: phase end from an arm decision (floor 1 minute). */
fun focusEndAt(minutes: Int, now: Long): Long =
    now + max(1, minutes).toLong() * 60_000L

fun defaultFocusMinutes(): Int = FocusTuning.DEFAULT_MINUTES

/** Focus playlist: baked energy at/below 0.45, 12 picks, order preserved. */
fun focusPlaylistPicks(candidates: List<Pair<Track, Double?>>): List<Track> =
    candidates.asSequence()
        .filter { (_, energy) ->
            energy != null && energy.isFinite() && energy <= FocusTuning.MAX_ENERGY
        }
        .map { it.first }
        .take(FocusTuning.PICKS_COUNT)
        .toList()

class FocusMode(
    private val bus: VolumeBus,
    private val pause: suspend () -> Unit = {},
    private val play: suspend () -> Unit = {},
    private val hapticPulse: suspend () -> Unit = {},
    private val now: () -> Long = { System.currentTimeMillis() },
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.Default),
    private val autoTick: Boolean = true,
) {
    private var endAt: Long? = null
    private var minutes: Int? = null
    private var phase: FocusPhase? = null
    private var fading: Boolean = false
    private var finishing: Boolean = false
    private var ticker: Job? = null
    private val listeners = LinkedHashSet<(FocusState) -> Unit>()

    private fun state() = FocusState(endAt, minutes, phase, fading)

    private fun notifyListeners() {
        val s = state()
        listeners.toList().forEach { it(s) }
    }

    private fun clearTimers() {
        ticker?.cancel()
        ticker = null
    }

    private fun armTicker() {
        clearTimers()
        if (!autoTick) return
        ticker = scope.launch {
            while (isActive) {
                delay(SleepTuning.TICK_MS)
                focusTick(now())
            }
        }
    }

    private suspend fun finishPhase() {
        if (finishing) return
        finishing = true
        try {
            clearTimers()
            fading = false
            try {
                hapticPulse()
            } catch (t: Throwable) {
                rethrowCancellation(t)
                // haptics are best-effort
                Unit
            }
            if (phase == FocusPhase.FOCUS) {
                try {
                    pause()
                } catch (t: Throwable) {
                    rethrowCancellation(t)
                    // the timer must never crash the app
                    Unit
                }
                bus.clearFadeFactor(FadeOwner.FOCUS)
                phase = FocusPhase.BREAK
                minutes = FocusTuning.BREAK_MINUTES
                endAt = focusEndAt(FocusTuning.BREAK_MINUTES, now())
                notifyListeners()
                armTicker()
            } else {
                bus.clearFadeFactor(FadeOwner.FOCUS)
                phase = null
                minutes = null
                endAt = null
                notifyListeners()
            }
        } finally {
            finishing = false
        }
    }

    /** One engine tick (tests drive time manually). */
    suspend fun focusTick(nowMs: Long) {
        val end = endAt ?: return
        val remaining = end - nowMs
        if (remaining <= 0) {
            finishPhase()
            return
        }
        if (phase == FocusPhase.FOCUS && remaining <= FocusTuning.FADE_MS) {
            fading = true
            bus.setFadeFactor(FadeOwner.FOCUS, focusFadeFactor(remaining.toDouble()))
            notifyListeners()
        }
    }

    fun armFocus(mins: Int, wasPlaying: Boolean = false) {
        clearTimers()
        bus.clearFadeFactor(FadeOwner.FOCUS)
        @Suppress("UNUSED_VARIABLE")
        val retainedForUiSymmetry = wasPlaying
        phase = FocusPhase.FOCUS
        minutes = max(1, mins)
        endAt = focusEndAt(minutes!!, now())
        fading = false
        notifyListeners()
        armTicker()
    }

    /** Cancel: volume/UI restore exactly; play resumes only when caller says playing. */
    suspend fun cancelFocus(resumePlayback: Boolean = false) {
        clearTimers()
        bus.clearFadeFactor(FadeOwner.FOCUS)
        phase = null
        minutes = null
        endAt = null
        fading = false
        notifyListeners()
        if (resumePlayback) {
            try {
                play()
            } catch (t: Throwable) {
                rethrowCancellation(t)
                // best-effort
                Unit
            }
        }
    }

    suspend fun skipFocusPhase() {
        if (phase == null) return
        finishPhase()
    }

    fun getFocusState(): FocusState = state()

    fun focusOwnsFade(): Boolean = phase != null && bus.ownsFade(FadeOwner.FOCUS)

    fun subscribeFocus(fn: (FocusState) -> Unit): () -> Unit {
        listeners.add(fn)
        return { listeners.remove(fn) }
    }

    fun resetForTests() {
        clearTimers()
        bus.clearFadeFactor(FadeOwner.FOCUS)
        phase = null
        minutes = null
        endAt = null
        fading = false
        finishing = false
        listeners.clear()
    }
}
