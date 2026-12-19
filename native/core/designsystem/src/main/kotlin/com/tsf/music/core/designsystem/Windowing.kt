package com.tsf.music.core.designsystem

/**
 * Pure adaptive-layout math — exact port of `src/ui/windowing.ts` (F12).
 *
 * Pure functions (no platform dimensions) so the lock tests pin exact
 * boundary/fallback semantics.
 */
object Windowing {
    /** Search "Browse all" genre grid columns: 2 on phones, 4 at ≥720dp. */
    fun browseColumnsFor(width: Double): Int {
        if (!width.isFinite() || width <= 0.0) return 2
        return if (width >= 720.0) 4 else 2
    }

    fun browseColumnsFor(width: Float): Int = browseColumnsFor(width.toDouble())
    fun browseColumnsFor(width: Int): Int = browseColumnsFor(width.toDouble())

    /**
     * Player artwork edge: round(max(200, min(w - 32, h * 0.62))).
     * Invalid/non-positive dimensions substitute 400×800 (G8 fallback).
     */
    fun playerArtSize(width: Double, height: Double): Int {
        val w = if (width.isFinite() && width > 0.0) width else 400.0
        val h = if (height.isFinite() && height > 0.0) height else 800.0
        val edge = maxOf(200.0, minOf(w - 32.0, h * 0.62))
        return kotlin.math.floor(edge + 0.5).toInt()
    }

    fun playerArtSize(width: Float, height: Float): Int =
        playerArtSize(width.toDouble(), height.toDouble())

    fun playerArtSize(width: Int, height: Int): Int =
        playerArtSize(width.toDouble(), height.toDouble())
}
