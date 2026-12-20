package com.tsf.music.core.audio

import kotlin.math.abs

/**
 * Playback speed controller — port of `src/player/playbackRate.ts`.
 * Allowed set [0.75, 1.0, 1.25, 1.5, 2.0], nearest snap, persists
 * `tsf.playbackRate.v1`, idempotent one-shot boot restore, re-apply at
 * play time after a queue reset. Pitch preservation is the native
 * engine's (Media3 Sonic) behaviour, not promised by this pure module.
 */

/** Snap any incoming value to the nearest allowed rate. */
fun nearestAllowedRate(value: Any?): Double {
    val n = when (value) {
        is Number -> value.toDouble().takeIf { it.isFinite() }
        else -> null
    } ?: return PlaybackRateTuning.DEFAULT_RATE
    var best = PlaybackRateTuning.ALLOWED.first()
    var bestDist = Double.POSITIVE_INFINITY
    for (r in PlaybackRateTuning.ALLOWED) {
        val d = abs(r - n)
        if (d < bestDist) {
            bestDist = d
            best = r
        }
    }
    return best
}

class PlaybackRateController(
    private val store: RawKeyValueStore,
    private val applyRate: suspend (Double) -> Unit = {},
) {
    var currentRate: Double = PlaybackRateTuning.DEFAULT_RATE
        private set
    private var booted: Boolean = false
    private val listeners = LinkedHashSet<(Double) -> Unit>()

    fun subscribe(listener: (Double) -> Unit): () -> Unit {
        listeners.add(listener)
        return { listeners.remove(listener) }
    }

    private suspend fun applyToPlayer() {
        try {
            applyRate(currentRate)
        } catch (t: Throwable) {
            rethrowCancellation(t)
            // player not ready / web mock — next apply wins
            Unit
        }
    }

    /** Set + persist + apply. Snaps to the allowed set first. */
    suspend fun setPlaybackRate(v: Double?) {
        currentRate = nearestAllowedRate(v)
        try {
            store.setRaw(PlaybackRateTuning.KEY, currentRate.toString())
        } catch (t: Throwable) {
            rethrowCancellation(t)
            // storage failure never blocks the live apply
            Unit
        }
        applyToPlayer()
        listeners.toList().forEach { it(currentRate) }
    }

    /** One-shot boot read — restores the last choice and pushes it to the engine. */
    suspend fun initPlaybackRate() {
        if (booted) return
        booted = true
        val raw = try {
            store.getRaw(PlaybackRateTuning.KEY)
        } catch (t: Throwable) {
            rethrowCancellation(t)
            null
        } ?: return
        val parsed = raw.trim().toDoubleOrNull()
        if (parsed != null && parsed.isFinite()) {
            currentRate = nearestAllowedRate(parsed)
            applyToPlayer()
        }
    }

    /** Re-apply the current choice at PLAY TIME (after a queue reset). */
    suspend fun reapplyPlaybackRate() {
        applyToPlayer()
    }

    fun resetForTests() {
        currentRate = PlaybackRateTuning.DEFAULT_RATE
        booted = false
        listeners.clear()
    }
}
