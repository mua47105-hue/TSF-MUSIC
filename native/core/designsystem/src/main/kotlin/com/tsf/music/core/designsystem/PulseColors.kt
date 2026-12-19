package com.tsf.music.core.designsystem

import androidx.compose.ui.graphics.Color

/**
 * PULSE colors — verbatim port of `colors` in `src/theme.ts` (v4.0, F1).
 *
 * `TOKENS` is the exact key→literal table (including legacy re-points so
 * un-migrated surfaces land on-brand). The typed `Color` properties are
 * parsed from those same literals for Compose.
 */
object PulseColors {
    // ── PULSE core ──
    const val PAPER = "#F4F1EA"
    const val PAPER2 = "#ECEADF"
    const val PAPER_DEEP = "#DCD9D0"
    const val INK = "#161513"
    const val INK60 = "rgba(22,21,19,0.62)"
    const val INK40 = "rgba(22,21,19,0.60)"
    const val INK16 = "rgba(22,21,19,0.16)"
    const val INK78 = "rgba(22,21,19,0.78)"
    const val ACID = "#D9FF3D"
    const val ORANGE = "#FF4D00"
    const val ORANGE_DEEP = "#C23A00"
    const val ON_INK = "#F4F1EA"
    const val ON_INK60 = "rgba(244,241,234,0.62)"
    const val ON_INK40 = "rgba(244,241,234,0.40)"
    const val ON_INK16 = "rgba(244,241,234,0.16)"

    // ── legacy names, re-pointed to PULSE ──
    const val BG = "#F4F1EA"
    const val BG_DEEP = "#F4F1EA"
    const val SURFACE = "#ECEADF"
    const val CARD = "#ECEADF"
    const val CARD_DIM = "#E7E4D8"
    const val ELEVATED = "#161513"
    const val TILE = "#F4F1EA"
    const val BORDER = "#161513"
    const val GLASS = "#ECEADF"
    const val GLASS_STRONG = "#161513"
    const val GLASS_BORDER = "rgba(0,0,0,0)"
    const val GLASS_BORDER_STRONG = "rgba(0,0,0,0)"
    const val TEXT = "#161513"
    const val TEXT_DIM = "rgba(22,21,19,0.62)"
    const val TEXT_FAINT = "rgba(22,21,19,0.60)"
    const val TEXT_ON_GREEN = "#161513"
    const val ACCENT = "#FF4D00"
    const val ACCENT_BRIGHT = "#D9FF3D"
    const val ACCENT_DIM = "#C23A00"
    const val ACCENT_DEEP = "#161513"
    const val DANGER = "#C23A00"
    const val CHIP_ACTIVE_BG = "#D9FF3D"
    const val CHIP_ACTIVE_TEXT = "#161513"
    const val CHIP_INACTIVE_BG = "#F4F1EA"
    const val CHIP_GHOST_BORDER = "#161513"
    const val AI_START = "#FF4D00"
    const val AI_MID = "#C23A00"
    const val AI_END = "#FF4D00"
    const val WHITE = "#FFFFFF"
    const val BLACK = "#161513"
    const val OVERLAY = "rgba(22,21,19,0.55)"
    const val INACTIVE_TAB = "rgba(22,21,19,0.60)"
    const val LIKED_START = "#FF4D00"
    const val LIKED_END = "#161513"

    /** Exact key→literal table matching `colors` in `src/theme.ts` (49 keys). */
    val TOKENS: Map<String, String> = linkedMapOf(
        "paper" to PAPER,
        "paper2" to PAPER2,
        "paperDeep" to PAPER_DEEP,
        "ink" to INK,
        "ink60" to INK60,
        "ink40" to INK40,
        "ink16" to INK16,
        "ink78" to INK78,
        "acid" to ACID,
        "orange" to ORANGE,
        "orangeDeep" to ORANGE_DEEP,
        "onInk" to ON_INK,
        "onInk60" to ON_INK60,
        "onInk40" to ON_INK40,
        "onInk16" to ON_INK16,
        "bg" to BG,
        "bgDeep" to BG_DEEP,
        "surface" to SURFACE,
        "card" to CARD,
        "cardDim" to CARD_DIM,
        "elevated" to ELEVATED,
        "tile" to TILE,
        "border" to BORDER,
        "glass" to GLASS,
        "glassStrong" to GLASS_STRONG,
        "glassBorder" to GLASS_BORDER,
        "glassBorderStrong" to GLASS_BORDER_STRONG,
        "text" to TEXT,
        "textDim" to TEXT_DIM,
        "textFaint" to TEXT_FAINT,
        "textOnGreen" to TEXT_ON_GREEN,
        "accent" to ACCENT,
        "accentBright" to ACCENT_BRIGHT,
        "accentDim" to ACCENT_DIM,
        "accentDeep" to ACCENT_DEEP,
        "danger" to DANGER,
        "chipActiveBg" to CHIP_ACTIVE_BG,
        "chipActiveText" to CHIP_ACTIVE_TEXT,
        "chipInactiveBg" to CHIP_INACTIVE_BG,
        "chipGhostBorder" to CHIP_GHOST_BORDER,
        "aiStart" to AI_START,
        "aiMid" to AI_MID,
        "aiEnd" to AI_END,
        "white" to WHITE,
        "black" to BLACK,
        "overlay" to OVERLAY,
        "inactiveTab" to INACTIVE_TAB,
        "likedStart" to LIKED_START,
        "likedEnd" to LIKED_END,
    )

    val COLORS: Map<String, Color> = TOKENS.mapValues { (_, css) -> CssColor.parse(css) }

    fun color(name: String): Color = COLORS.getValue(name)

    // ── typed Compose colors ──
    val paper: Color get() = color("paper")
    val paper2: Color get() = color("paper2")
    val paperDeep: Color get() = color("paperDeep")
    val ink: Color get() = color("ink")
    val ink60: Color get() = color("ink60")
    val ink40: Color get() = color("ink40")
    val ink16: Color get() = color("ink16")
    val ink78: Color get() = color("ink78")
    val acid: Color get() = color("acid")
    val orange: Color get() = color("orange")
    val orangeDeep: Color get() = color("orangeDeep")
    val onInk: Color get() = color("onInk")
    val onInk60: Color get() = color("onInk60")
    val onInk40: Color get() = color("onInk40")
    val onInk16: Color get() = color("onInk16")
    val bg: Color get() = color("bg")
    val bgDeep: Color get() = color("bgDeep")
    val surface: Color get() = color("surface")
    val card: Color get() = color("card")
    val cardDim: Color get() = color("cardDim")
    val elevated: Color get() = color("elevated")
    val tile: Color get() = color("tile")
    val border: Color get() = color("border")
    val glass: Color get() = color("glass")
    val glassStrong: Color get() = color("glassStrong")
    val glassBorder: Color get() = color("glassBorder")
    val glassBorderStrong: Color get() = color("glassBorderStrong")
    val text: Color get() = color("text")
    val textDim: Color get() = color("textDim")
    val textFaint: Color get() = color("textFaint")
    val textOnGreen: Color get() = color("textOnGreen")
    val accent: Color get() = color("accent")
    val accentBright: Color get() = color("accentBright")
    val accentDim: Color get() = color("accentDim")
    val accentDeep: Color get() = color("accentDeep")
    val danger: Color get() = color("danger")
    val chipActiveBg: Color get() = color("chipActiveBg")
    val chipActiveText: Color get() = color("chipActiveText")
    val chipInactiveBg: Color get() = color("chipInactiveBg")
    val chipGhostBorder: Color get() = color("chipGhostBorder")
    val aiStart: Color get() = color("aiStart")
    val aiMid: Color get() = color("aiMid")
    val aiEnd: Color get() = color("aiEnd")
    val white: Color get() = color("white")
    val black: Color get() = color("black")
    val overlay: Color get() = color("overlay")
    val inactiveTab: Color get() = color("inactiveTab")
    val likedStart: Color get() = color("likedStart")
    val likedEnd: Color get() = color("likedEnd")
}
