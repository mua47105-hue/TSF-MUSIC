package com.tsf.music.core.designsystem

/**
 * PULSE token tables — verbatim literals from `src/theme.ts` (v4.0).
 *
 * F1 colors, F2 type scale + fonts, F3 spacing/geometry/shadows.
 * Everything here is pure data so the lock tests pin exact source values.
 */
object PulseTokens {
    /** Spacing (dp). */
    val SPACING: Map<String, Int> = linkedMapOf(
        "xs" to 4,
        "sm" to 8,
        "md" to 12,
        "lg" to 16,
        "xl" to 24,
        "xxl" to 32,
    )

    const val SPACING_XS = 4
    const val SPACING_SM = 8
    const val SPACING_MD = 12
    const val SPACING_LG = 16
    const val SPACING_XL = 24
    const val SPACING_XXL = 32

    /** PULSE geometry — the app chrome has NO radius; full 999 is avatars only. */
    val RADIUS: Map<String, Double> = linkedMapOf(
        "sm" to 0.0,
        "md" to 0.0,
        "lg" to 0.0,
        "xl" to 0.0,
        "xxl" to 0.0,
        "squircle" to 0.0,
        "full" to 999.0,
    )

    const val RADIUS_FULL = 999.0

    /** Border widths (dp). */
    val BORDER_WIDTH: Map<String, Double> = linkedMapOf(
        "hair" to 1.0,
        "soft" to 1.5,
        "hard" to 2.0,
    )

    const val BORDER_HAIR = 1.0
    const val BORDER_SOFT = 1.5
    const val BORDER_HARD = 2.0

    /** PULSE type scale (sp). */
    val TYPE_SCALE: Map<String, Double> = linkedMapOf(
        "hero" to 34.0,
        "title" to 17.0,
        "headline" to 18.0,
        "subhead" to 15.0,
        "body" to 13.5,
        "caption" to 12.0,
        "micro" to 10.0,
        "monoXs" to 8.5,
        "monoSm" to 9.5,
        "monoMd" to 10.5,
        "monoLg" to 11.5,
    )

    const val TYPE_HERO = 34.0
    const val TYPE_TITLE = 17.0
    const val TYPE_HEADLINE = 18.0
    const val TYPE_SUBHEAD = 15.0
    const val TYPE_BODY = 13.5
    const val TYPE_CAPTION = 12.0
    const val TYPE_MICRO = 10.0
    const val TYPE_MONO_XS = 8.5
    const val TYPE_MONO_SM = 9.5
    const val TYPE_MONO_MD = 10.5
    const val TYPE_MONO_LG = 11.5

    /** `kicker` helper in theme.ts: monoBold 9.5, ls 2, uppercase, orangeDeep. */
    const val KICKER_HELPER_FONT = PulseFonts.MONO_BOLD
    const val KICKER_HELPER_FONT_SIZE = 9.5
    const val KICKER_HELPER_LETTER_SPACING = 2.0
    const val KICKER_HELPER_COLOR = PulseColors.ORANGE_DEEP

    /** `monoMeta` helper in theme.ts: mono 9.5, ls 0.6, uppercase, ink40. */
    const val MONO_META_FONT = PulseFonts.MONO
    const val MONO_META_FONT_SIZE = 9.5
    const val MONO_META_LETTER_SPACING = 0.6
    const val MONO_META_COLOR = PulseColors.INK40

    /** `isDarkTheme` in theme.ts — the app is a light paper surface now. */
    const val IS_DARK_THEME = false

    /** Genre stacks — editorial two-color pairs (gradients/grids). */
    val GENRE_COLORS: List<Pair<String, String>> = listOf(
        "#161513" to "#D9FF3D", // Made For You
        "#C23A00" to "#161513", // Bollywood
        "#FF4D00" to "#F4F1EA", // Punjabi
        "#161513" to "#F4F1EA", // Hip-Hop
        "#D9FF3D" to "#161513", // Chill
        "#ECEADF" to "#161513", // Lo-Fi
        "#F4F1EA" to "#C23A00", // Devotional
        "#FF4D00" to "#161513", // Romance
        "#161513" to "#FF4D00", // Party
        "#C23A00" to "#D9FF3D", // Workout
        "#ECEADF" to "#FF4D00", // Acoustic
        "#F4F1EA" to "#161513", // Rock
    )

    fun genreGradient(i: Int): Pair<String, String> {
        val idx = ((i % GENRE_COLORS.size) + GENRE_COLORS.size) % GENRE_COLORS.size
        return GENRE_COLORS[idx]
    }

    /** Hard offset shadow: n-px offset on both axes, NO blur, ink78/orange. */
    fun hardShadow(n: Int = 4, color: String = PulseColors.INK78): HardShadowSpec =
        HardShadowSpec(dx = n, dy = n, blur = 0f, opacity = 1f, elevation = n, colorCss = color)

    /** Orange hard shadow — reserved for elements sitting on ink. */
    fun orangeShadow(n: Int = 4): HardShadowSpec = hardShadow(n, PulseColors.ORANGE)
}

/** Pure description of a PULSE hard shadow (zero blur by construction). */
data class HardShadowSpec(
    val dx: Int,
    val dy: Int,
    val blur: Float,
    val opacity: Float,
    val elevation: Int,
    val colorCss: String,
)
