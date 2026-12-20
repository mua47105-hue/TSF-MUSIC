package com.tsf.music.core.audio

import com.tsf.music.core.model.Track

/**
 * Track ownership (v5.2.1 FIX-B1 / D40) — exactly one owner instruments
 * each track transition: the provider only in the foreground ('active'),
 * the service only otherwise.
 */
fun providerOwnsTransition(
    appState: String?,
    activeId: String?,
    prevTrackId: String?,
): Boolean {
    if (activeId.isNullOrEmpty()) return false
    if (activeId == prevTrackId) return false
    return appState == "active"
}

fun serviceOwnsTransition(appState: String?): Boolean = appState != "active"

/** miniDisplay + double-tap model (Task 29 / D41). */
data class MiniDisplay(val shown: Track?, val tuning: Boolean)

fun miniDisplay(active: Track?, optimistic: Track?): MiniDisplay {
    if (active != null) return MiniDisplay(active, false)
    if (optimistic != null) return MiniDisplay(optimistic, true)
    return MiniDisplay(null, false)
}

const val DOUBLE_TAP_MS: Long = 320L

fun isDoubleTap(now: Long, lastAt: Long, windowMs: Long = DOUBLE_TAP_MS): Boolean {
    if (lastAt <= 0L) return false
    val gap = now - lastAt
    return gap >= 0L && gap <= windowMs
}
