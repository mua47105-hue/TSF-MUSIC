package com.tsf.music.core.search

import com.tsf.music.core.model.Track

/**
 * SEARCH SEATBELT (v5.2.1 FIX-B3) — the pure final-paint law.
 *
 * Exact Kotlin port of `src/search/seatbelt.ts` (invariant B24):
 * late paint empty + prev non-empty ⇒ keep prev; every other
 * combination ⇒ late wins.
 */
fun seatbeltPaint(late: List<Track>, prev: List<Track>): List<Track> {
    if (late.isEmpty() && prev.isNotEmpty()) return prev // a late zero can't unsee rows
    return late
}
