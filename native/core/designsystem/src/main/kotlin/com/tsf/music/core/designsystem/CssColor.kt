package com.tsf.music.core.designsystem

import androidx.compose.ui.graphics.Color

/**
 * CSS color-literal parser for the exact PULSE token strings (`theme.ts`).
 * Supports `#RRGGBB`, `#AARRGGBB`, and `rgba(r,g,b,a)` (alpha 0..1).
 */
object CssColor {
    private val RGBA = Regex("^rgba\\(\\s*(\\d+)\\s*,\\s*(\\d+)\\s*,\\s*(\\d+)\\s*,\\s*([0-9]*\\.?[0-9]+)\\s*\\)$")

    /** Returns a 32-bit ARGB int. */
    fun parseArgb(css: String): Int {
        val s = css.trim()
        if (s.startsWith("#")) {
            val hex = s.substring(1)
            val argb = when (hex.length) {
                6 -> 0xFF000000L or hex.toLong(16)
                8 -> hex.toLong(16)
                else -> error("Unsupported color literal: $css")
            }
            return argb.toInt()
        }
        val match = RGBA.matchEntire(s) ?: error("Unsupported color literal: $css")
        val r = match.groupValues[1].toInt()
        val g = match.groupValues[2].toInt()
        val b = match.groupValues[3].toInt()
        val alpha = match.groupValues[4].toDouble()
        val a = kotlin.math.round(alpha * 255.0).toInt().coerceIn(0, 255)
        return (a shl 24) or (r shl 16) or (g shl 8) or b
    }

    fun parse(css: String): Color = Color(parseArgb(css))
}
