package com.tsf.music.core.audio

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Sleep timer — port of `src/player/sleepTimer.ts` (Task 28 / D35).
 * Session-scoped (never persisted); 500ms ticks; the final 8s is a
 * linear fade reported to the volume bus as owner 'sleep' (outranking
 * focus and crossfade); fire pauses + clears the fade; cancel keeps
 * playback untouched; re-arm resets a mid-fade ramp.
 */

data class SleepTimerState(
    val endAt: Long?,
    val minutes: Double?,
)

/** Linear fade factor over the final 8s window. */
fun sleepFadeFactor(remainingMs: Double): Double {
    if (remainingMs >= SleepTuning.FADE_MS) return 1.0
    if (remainingMs <= 0.0) return 0.0
    return remainingMs / SleepTuning.FADE_MS
}

class SleepTimer(
    private val bus: VolumeBus,
    private val pause: suspend () -> Unit,
    private val now: () -> Long = { System.currentTimeMillis() },
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.Default),
    private val autoTick: Boolean = true,
) {
    private var endAt: Long? = null
    private var minutes: Double? = null
    private var ticker: Job? = null
    private val listeners = LinkedHashSet<(SleepTimerState) -> Unit>()

    private fun state() = SleepTimerState(endAt, minutes)

    private fun notifyListeners() {
        val s = state()
        listeners.toList().forEach { it(s) }
    }

    private fun clearTimers() {
        ticker?.cancel()
        ticker = null
    }

    suspend fun fire() {
        clearTimers()
        try {
            pause()
        } catch (t: Throwable) {
            rethrowCancellation(t)
            // the timer must never crash the app
            Unit
        }
        bus.clearFadeFactor(FadeOwner.SLEEP)
        endAt = null
        minutes = null
        notifyListeners()
    }

    /** Arm (or re-arm) the timer for `mins` minutes. */
    fun armSleepTimer(mins: Double) {
        clearTimers()
        bus.clearFadeFactor(FadeOwner.SLEEP)
        minutes = mins
        endAt = now() + jsRound(mins * 60_000.0)
        notifyListeners()
        if (autoTick) {
            ticker = scope.launch {
                while (isActive) {
                    delay(SleepTuning.TICK_MS)
                    tick(now())
                }
            }
        }
    }

    /** One engine tick — tests drive time manually, no sleeps required. */
    suspend fun tick(nowMs: Long) {
        val end = endAt
        if (end == null) {
            clearTimers()
            return
        }
        val remaining = end - nowMs
        if (remaining <= 0) {
            fire()
            return
        }
        if (remaining <= SleepTuning.FADE_MS) {
            bus.setFadeFactor(FadeOwner.SLEEP, sleepFadeFactor(remaining.toDouble()))
        }
    }

    /** Disarm — volume restored, playback untouched. */
    fun cancelSleepTimer() {
        clearTimers()
        bus.clearFadeFactor(FadeOwner.SLEEP)
        endAt = null
        minutes = null
        notifyListeners()
    }

    fun getSleepTimerState(): SleepTimerState = state()

    fun subscribeSleepTimer(fn: (SleepTimerState) -> Unit): () -> Unit {
        listeners.add(fn)
        return { listeners.remove(fn) }
    }

    fun resetForTests() {
        clearTimers()
        bus.clearFadeFactor(FadeOwner.SLEEP)
        endAt = null
        minutes = null
        listeners.clear()
    }
}
