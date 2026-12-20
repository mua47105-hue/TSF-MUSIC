package com.tsf.music.core.audio

/**
 * Cinema transition — port of `src/player/cinema.ts` (F4 / D39).
 * Center-origin flight math, honest skip gates, single-use arm/consume
 * with TTL 600ms, double-tap suppression 320ms, and the decision table
 * whose WAIT state holds for onLoad instead of self-skipping.
 */

data class Rect(val x: Double, val y: Double, val width: Double, val height: Double)

data class CinemaFlight(
    val uri: String,
    val from: Rect,
    val armedAt: Long,
)

data class FlightPlan(
    val dx0: Double,
    val dy0: Double,
    val scale0: Double,
)

fun planCinemaFlight(from: Rect, to: Rect): FlightPlan {
    val scale0 = from.width / maxOf(1.0, to.width)
    return FlightPlan(
        dx0 = from.x + from.width / 2.0 - (to.x + to.width / 2.0),
        dy0 = from.y + from.height / 2.0 - (to.y + to.height / 2.0),
        scale0 = scale0,
    )
}

fun shouldFly(
    hasFlight: Boolean,
    expired: Boolean,
    reducedMotion: Boolean,
    artworkLoaded: Boolean,
): Boolean {
    if (!hasFlight) return false
    if (expired) return false
    if (reducedMotion) return false
    if (!artworkLoaded) return false
    return true
}

enum class FlightAction { START, WAIT, SKIP }

/**
 * The overlay's mount-effect decision table: unloaded + unfailed +
 * unexpired ⇒ WAIT (bounded by loadWaitMs in the UI), never self-skip.
 */
fun flightStartDecision(
    loaded: Boolean,
    failed: Boolean,
    reducedMotion: Boolean,
    expired: Boolean,
): FlightAction {
    if (failed) return FlightAction.SKIP
    if (expired) return FlightAction.SKIP
    if (reducedMotion) return FlightAction.SKIP
    if (!loaded) return FlightAction.WAIT
    return FlightAction.START
}

/** Runtime store: at most one armed flight, single consume, never replayed. */
class CinemaController(
    private val now: () -> Long = { System.currentTimeMillis() },
) {
    private var armed: CinemaFlight? = null
    private var lastArmAt: Long = 0L

    fun armFlight(uri: String, from: Rect, nowMs: Long = now()) {
        if (uri.isEmpty() || from.width <= 0.0 || from.height <= 0.0) return
        if (isDoubleTap(nowMs, lastArmAt)) return
        lastArmAt = nowMs
        armed = CinemaFlight(uri, from, nowMs)
    }

    fun consumeFlight(nowMs: Long = now()): CinemaFlight? {
        val f = armed
        armed = null
        if (f == null) return null
        if (nowMs - f.armedAt > CinemaTuning.ARM_TTL_MS) return null
        return f
    }

    fun resetForTests() {
        armed = null
        lastArmAt = 0L
    }
}
