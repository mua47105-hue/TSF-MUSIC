package com.tsf.music.core.designsystem

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import androidx.compose.ui.unit.sp

class PulseTokensTest {
    @DisplayName("F1: PULSE colors are verbatim, including ink40 alpha 0.60 + legacy re-points")
    @Test
    fun colorsVerbatim() {
        val expected = linkedMapOf(
            "paper" to "#F4F1EA",
            "paper2" to "#ECEADF",
            "paperDeep" to "#DCD9D0",
            "ink" to "#161513",
            "ink60" to "rgba(22,21,19,0.62)",
            "ink40" to "rgba(22,21,19,0.60)",
            "ink16" to "rgba(22,21,19,0.16)",
            "ink78" to "rgba(22,21,19,0.78)",
            "acid" to "#D9FF3D",
            "orange" to "#FF4D00",
            "orangeDeep" to "#C23A00",
            "onInk" to "#F4F1EA",
            "onInk60" to "rgba(244,241,234,0.62)",
            "onInk40" to "rgba(244,241,234,0.40)",
            "onInk16" to "rgba(244,241,234,0.16)",
            "bg" to "#F4F1EA",
            "bgDeep" to "#F4F1EA",
            "surface" to "#ECEADF",
            "card" to "#ECEADF",
            "cardDim" to "#E7E4D8",
            "elevated" to "#161513",
            "tile" to "#F4F1EA",
            "border" to "#161513",
            "glass" to "#ECEADF",
            "glassStrong" to "#161513",
            "glassBorder" to "rgba(0,0,0,0)",
            "glassBorderStrong" to "rgba(0,0,0,0)",
            "text" to "#161513",
            "textDim" to "rgba(22,21,19,0.62)",
            "textFaint" to "rgba(22,21,19,0.60)",
            "textOnGreen" to "#161513",
            "accent" to "#FF4D00",
            "accentBright" to "#D9FF3D",
            "accentDim" to "#C23A00",
            "accentDeep" to "#161513",
            "danger" to "#C23A00",
            "chipActiveBg" to "#D9FF3D",
            "chipActiveText" to "#161513",
            "chipInactiveBg" to "#F4F1EA",
            "chipGhostBorder" to "#161513",
            "aiStart" to "#FF4D00",
            "aiMid" to "#C23A00",
            "aiEnd" to "#FF4D00",
            "white" to "#FFFFFF",
            "black" to "#161513",
            "overlay" to "rgba(22,21,19,0.55)",
            "inactiveTab" to "rgba(22,21,19,0.60)",
            "likedStart" to "#FF4D00",
            "likedEnd" to "#161513",
        )
        assertEquals(49, expected.size)
        assertEquals(expected, PulseColors.TOKENS)
        assertEquals(expected.keys.toList(), PulseColors.TOKENS.keys.toList())
        // Legacy re-points land on-brand.
        assertEquals(PulseColors.PAPER, PulseColors.BG)
        assertEquals(PulseColors.PAPER, PulseColors.BG_DEEP)
        assertEquals(PulseColors.ORANGE, PulseColors.ACCENT)
        assertEquals(PulseColors.ACID, PulseColors.ACCENT_BRIGHT)
        assertEquals(PulseColors.INK, PulseColors.ELEVATED)
        assertEquals("rgba(22,21,19,0.60)", PulseColors.INK40)
    }

    @DisplayName("F1: CSS color parser maps exact literals to ARGB")
    @Test
    fun cssColorParsing() {
        assertEquals(0xFFF4F1EA.toInt(), CssColor.parseArgb("#F4F1EA"))
        assertEquals(0xFF161513.toInt(), CssColor.parseArgb("#161513"))
        assertEquals(0x99161513.toInt(), CssColor.parseArgb("rgba(22,21,19,0.60)"))
        assertEquals(0x9E161513.toInt(), CssColor.parseArgb("rgba(22,21,19,0.62)"))
        assertEquals(0x29161513.toInt(), CssColor.parseArgb("rgba(22,21,19,0.16)"))
        assertEquals(0xC7161513.toInt(), CssColor.parseArgb("rgba(22,21,19,0.78)"))
        assertEquals(0x9EF4F1EA.toInt(), CssColor.parseArgb("rgba(244,241,234,0.62)"))
        assertEquals(0x66F4F1EA.toInt(), CssColor.parseArgb("rgba(244,241,234,0.40)"))
        assertEquals(0x29F4F1EA.toInt(), CssColor.parseArgb("rgba(244,241,234,0.16)"))
        assertEquals(0x8C161513.toInt(), CssColor.parseArgb("rgba(22,21,19,0.55)"))
        assertEquals(0x00000000, CssColor.parseArgb("rgba(0,0,0,0)"))
        assertEquals(PulseColors.ink, PulseColors.color("ink"))
        assertNotEquals(PulseColors.ink, PulseColors.paper)
    }

    @DisplayName("F2: type scale literals + font map/weights + Figtree never loaded")
    @Test
    fun typographyTokens() {
        val expectedType = linkedMapOf(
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
        assertEquals(expectedType, PulseTokens.TYPE_SCALE)
        val expectedFonts = linkedMapOf(
            "regular" to "Archivo-400",
            "medium" to "Archivo-500",
            "semibold" to "Archivo-600",
            "bold" to "Archivo-700",
            "display" to "ArchivoBlack-400",
            "mono" to "SpaceMono-400",
            "monoBold" to "SpaceMono-700",
            "extrabold" to "ArchivoBlack-400",
            "black" to "ArchivoBlack-400",
            "figtreeRegular" to "Figtree-400",
            "figtreeBold" to "Figtree-700",
            "figtreeBlack" to "Figtree-900",
        )
        assertEquals(expectedFonts, PulseFonts.TOKENS)
        assertEquals("Archivo-400", PulseFonts.forWeight(400))
        assertEquals("Archivo-500", PulseFonts.forWeight(500))
        assertEquals("Archivo-600", PulseFonts.forWeight(600))
        assertEquals("Archivo-700", PulseFonts.forWeight(700))
        assertEquals("ArchivoBlack-400", PulseFonts.forWeight(800))
        assertEquals("ArchivoBlack-400", PulseFonts.forWeight(900))
        assertEquals("Archivo-500", PulseFonts.forWeight(300))
        assertTrue(PulseFonts.LOADED_TTF_RESOURCES.none { it.contains("figtree", ignoreCase = true) })
        assertEquals(7, PulseFonts.LOADED_TTF_RESOURCES.size)
    }

    @DisplayName("F3: spacing, zero radius, borders, hard shadows (no blur), genre pairs")
    @Test
    fun geometryTokens() {
        assertEquals(
            linkedMapOf("xs" to 4, "sm" to 8, "md" to 12, "lg" to 16, "xl" to 24, "xxl" to 32),
            PulseTokens.SPACING,
        )
        assertEquals(
            linkedMapOf(
                "sm" to 0.0, "md" to 0.0, "lg" to 0.0, "xl" to 0.0,
                "xxl" to 0.0, "squircle" to 0.0, "full" to 999.0,
            ),
            PulseTokens.RADIUS,
        )
        assertEquals(linkedMapOf("hair" to 1.0, "soft" to 1.5, "hard" to 2.0), PulseTokens.BORDER_WIDTH)
        assertFalse(PulseTokens.IS_DARK_THEME)

        val shadow = PulseTokens.hardShadow()
        assertEquals(4, shadow.dx)
        assertEquals(4, shadow.dy)
        assertEquals(0f, shadow.blur)
        assertEquals(1f, shadow.opacity)
        assertEquals(4, shadow.elevation)
        assertEquals("rgba(22,21,19,0.78)", shadow.colorCss)
        val custom = PulseTokens.hardShadow(2, "#FF4D00")
        assertEquals(2, custom.dx)
        assertEquals(2, custom.dy)
        assertEquals(0f, custom.blur)
        assertEquals(1f, custom.opacity)
        assertEquals("#FF4D00", custom.colorCss)
        val orange = PulseTokens.orangeShadow()
        assertEquals(4, orange.dx)
        assertEquals(4, orange.dy)
        assertEquals(0f, orange.blur)
        assertEquals("#FF4D00", orange.colorCss)

        val expectedGenres = listOf(
            "#161513" to "#D9FF3D",
            "#C23A00" to "#161513",
            "#FF4D00" to "#F4F1EA",
            "#161513" to "#F4F1EA",
            "#D9FF3D" to "#161513",
            "#ECEADF" to "#161513",
            "#F4F1EA" to "#C23A00",
            "#FF4D00" to "#161513",
            "#161513" to "#FF4D00",
            "#C23A00" to "#D9FF3D",
            "#ECEADF" to "#FF4D00",
            "#F4F1EA" to "#161513",
        )
        assertEquals(expectedGenres, PulseTokens.GENRE_COLORS)
        assertEquals(expectedGenres[0], PulseTokens.genreGradient(0))
        assertEquals(expectedGenres[11], PulseTokens.genreGradient(11))
        assertEquals(expectedGenres[0], PulseTokens.genreGradient(12))
        assertEquals(expectedGenres[1], PulseTokens.genreGradient(13))
    }

    @DisplayName("F5: Kicker + MonoText literals (2.2 letter-spacing Kicker, 0.6 MonoText)")
    @Test
    fun kickerAndMonoTokens() {
        assertEquals("SpaceMono-700", PulseTokens.KICKER_HELPER_FONT)
        assertEquals(9.5, PulseTokens.KICKER_HELPER_FONT_SIZE)
        assertEquals(2.0, PulseTokens.KICKER_HELPER_LETTER_SPACING)
        assertEquals("#C23A00", PulseTokens.KICKER_HELPER_COLOR)
        assertEquals("SpaceMono-400", PulseTokens.MONO_META_FONT)
        assertEquals(9.5, PulseTokens.MONO_META_FONT_SIZE)
        assertEquals(0.6, PulseTokens.MONO_META_LETTER_SPACING)
        assertEquals("rgba(22,21,19,0.60)", PulseTokens.MONO_META_COLOR)

        assertEquals(9.5f, BrutalSpec.KICKER_FONT_SIZE)
        assertEquals(2.2f, BrutalSpec.KICKER_LETTER_SPACING)
        assertEquals(7, BrutalSpec.KICKER_DOT_SIZE)
        assertEquals(8, BrutalSpec.KICKER_ROW_GAP)
        assertEquals(9.5f, BrutalSpec.MONO_DEFAULT_SIZE)
        assertEquals(0.6f, BrutalSpec.MONO_LETTER_SPACING)
        assertEquals(9.5.sp, PulseTypeStyles.kicker.fontSize)
        assertEquals(2.2.sp, PulseTypeStyles.kicker.letterSpacing)
        assertEquals(9.5.sp, PulseTypeStyles.monoMeta.fontSize)
        assertEquals(0.6.sp, PulseTypeStyles.monoMeta.letterSpacing)
    }

    @DisplayName("F6: Brutal press-in, OutlineText 8 layers, PulseDot 600/600, Ticker 26s")
    @Test
    fun primitiveContracts() {
        assertEquals(2, BrutalSpec.PRESS_OFFSET_DP)
        assertEquals(100, BrutalSpec.PRESS_IN_MS)
        assertEquals(120, BrutalSpec.PRESS_OUT_MS)
        assertEquals(4, BrutalSpec.DEFAULT_SHADOW_DP)
        assertEquals(1.5f, BrutalSpec.OUTLINE_DEFAULT)
        assertEquals(0.71f, BrutalSpec.OUTLINE_DIAGONAL)
        assertEquals(8, BrutalSpec.OUTLINE_LAYERS)
        assertEquals(8, BrutalSpec.PULSE_DOT_SIZE)
        assertEquals(600, BrutalSpec.PULSE_DOT_HALF_PERIOD_MS)
        assertEquals(26_000, BrutalSpec.TICKER_DURATION_MS)
        assertEquals(2, BrutalSpec.TICKER_BORDER)
        assertEquals(6, BrutalSpec.TICKER_PADDING_V)
        assertEquals(14, BrutalSpec.TICKER_ITEM_PADDING_START)
        assertEquals(10.5f, BrutalSpec.TICKER_FONT_SIZE)
        assertEquals(1.2f, BrutalSpec.TICKER_LETTER_SPACING)
        assertEquals("  \u2726  ", BrutalSpec.TICKER_SEPARATOR)

        val offsets = BrutalSpec.outlineOffsets(1.5f)
        assertEquals(BrutalSpec.OUTLINE_LAYERS, offsets.size)
        val expectedOffsets = listOf(
            1.5f to 0f, -1.5f to 0f, 0f to 1.5f, 0f to -1.5f,
            1.065f to 1.065f, -1.065f to -1.065f, 1.065f to -1.065f, -1.065f to 1.065f,
        )
        for (i in expectedOffsets.indices) {
            assertEquals(expectedOffsets[i].first, offsets[i].first, 1e-5f, "dx[$i]")
            assertEquals(expectedOffsets[i].second, offsets[i].second, 1e-5f, "dy[$i]")
        }

        // Real compiled composables exist (no stubs, no TODO bodies).
        // Compose mangles JVM names when a value class (Dp/Color/TextUnit) is in the signature.
        fun hasFunction(className: String, fn: String): Boolean {
            val names = Class.forName(className).declaredMethods.map { it.name }
            return names.any { it == fn || it.startsWith("$fn-") }
        }
        for (fn in listOf("Brutal", "OutlineText", "Kicker", "MonoText", "PulseDot", "Ticker")) {
            assertTrue(
                hasFunction("com.tsf.music.core.designsystem.BrutalKt", fn),
                "missing compiled composable $fn",
            )
        }
        assertTrue(hasFunction("com.tsf.music.core.designsystem.PulseThemeKt", "PulseTheme"))
        assertTrue(hasFunction("com.tsf.music.core.designsystem.HardShadowModifierKt", "hardShadow"))
        assertTrue(hasFunction("com.tsf.music.core.designsystem.HardShadowModifierKt", "orangeShadow"))
    }
}
