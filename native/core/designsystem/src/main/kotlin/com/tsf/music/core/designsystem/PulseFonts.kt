package com.tsf.music.core.designsystem

import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight

/**
 * PULSE font vocabulary — verbatim port of `fonts`, weightMap and `font()`
 * from `src/theme.ts` (F2).
 *
 * Loaded TTF resources: Archivo 400–700, ArchivoBlack 400, SpaceMono 400/700.
 * Figtree family NAMES stay reserved here (compat with legacy call sites),
 * but zero Figtree resources are bundled or loaded (FIX-D2).
 */
object PulseFonts {
    const val REGULAR = "Archivo-400"
    const val MEDIUM = "Archivo-500"
    const val SEMIBOLD = "Archivo-600"
    const val BOLD = "Archivo-700"
    const val DISPLAY = "ArchivoBlack-400"
    const val MONO = "SpaceMono-400"
    const val MONO_BOLD = "SpaceMono-700"
    const val EXTRABOLD = "ArchivoBlack-400"
    const val BLACK = "ArchivoBlack-400"
    const val FIGTREE_REGULAR = "Figtree-400"
    const val FIGTREE_BOLD = "Figtree-700"
    const val FIGTREE_BLACK = "Figtree-900"

    /** Exact key→family map matching `fonts` in `src/theme.ts`. */
    val TOKENS: Map<String, String> = linkedMapOf(
        "regular" to REGULAR,
        "medium" to MEDIUM,
        "semibold" to SEMIBOLD,
        "bold" to BOLD,
        "display" to DISPLAY,
        "mono" to MONO,
        "monoBold" to MONO_BOLD,
        "extrabold" to EXTRABOLD,
        "black" to BLACK,
        "figtreeRegular" to FIGTREE_REGULAR,
        "figtreeBold" to FIGTREE_BOLD,
        "figtreeBlack" to FIGTREE_BLACK,
    )

    /** Loaded resource file names (lowercase, res/font). No Figtree entries. */
    val LOADED_TTF_RESOURCES: List<String> = listOf(
        "archivo_400.ttf",
        "archivo_500.ttf",
        "archivo_600.ttf",
        "archivo_700.ttf",
        "archivo_black_400.ttf",
        "space_mono_400.ttf",
        "space_mono_700.ttf",
    )

    /** `font(weight)` in theme.ts: 800/900 → display, unknown → medium. */
    fun forWeight(weight: Int): String = when (weight) {
        400 -> REGULAR
        500 -> MEDIUM
        600 -> SEMIBOLD
        700 -> BOLD
        800 -> DISPLAY
        900 -> DISPLAY
        else -> MEDIUM
    }

    val archivo: FontFamily = FontFamily(
        Font(R.font.archivo_400, FontWeight.W400),
        Font(R.font.archivo_500, FontWeight.W500),
        Font(R.font.archivo_600, FontWeight.W600),
        Font(R.font.archivo_700, FontWeight.W700),
    )

    val display: FontFamily = FontFamily(
        Font(R.font.archivo_black_400, FontWeight.W400),
    )

    val spaceMono: FontFamily = FontFamily(
        Font(R.font.space_mono_400, FontWeight.W400),
        Font(R.font.space_mono_700, FontWeight.W700),
    )
}
