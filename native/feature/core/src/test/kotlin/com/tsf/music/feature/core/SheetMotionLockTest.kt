package com.tsf.music.feature.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * In-lane PULSE motion parity locks: 400–500ms bezier sheet transitions and
 * the 3-bar 900ms / 200ms-staggered EQ heartbeat. Deliberately not an `F4_`
 * credit lock because F4 still spans the MINDBEAT 5×540ms pipeline in
 * `:feature:ai`.
 */
class SheetMotionLockTest {
    private fun source(relative: String): String =
        File(moduleDir(), relative).readText()

    @Test
    fun sheetMotionAndEqualizerSpecsMatchPulseDesignRules() {
        val doc = source("../../../docs/PULSE-REDESIGN.md")
        assertTrue(doc.contains("400–500ms"))
        assertTrue(doc.contains("cubic-bezier(.3,.9,.3,1)"))
        assertTrue(doc.contains("3-bar loop 900ms, staggered 200ms"))

        assertEquals(400, SheetMotionSpec.MIN_DURATION_MS)
        assertEquals(500, SheetMotionSpec.MAX_DURATION_MS)
        assertEquals(450, SheetMotionSpec.DURATION_MS)
        assertTrue(
            SheetMotionSpec.DURATION_MS in
                SheetMotionSpec.MIN_DURATION_MS..SheetMotionSpec.MAX_DURATION_MS,
        )
        assertEquals(0.3f, SheetMotionSpec.CURVE_X1)
        assertEquals(0.9f, SheetMotionSpec.CURVE_Y1)
        assertEquals(0.3f, SheetMotionSpec.CURVE_X2)
        assertEquals(1f, SheetMotionSpec.CURVE_Y2)
        assertEquals(0f, SheetMotionSpec.Curve.transform(0f), 0.001f)
        assertEquals(1f, SheetMotionSpec.Curve.transform(1f), 0.001f)
        val mid = SheetMotionSpec.Curve.transform(0.5f)
        assertTrue(mid > 0.5f && mid < 1f, "expected eased mid-curve, got $mid")

        assertEquals(3, EqualizerSpec.BAR_COUNT)
        assertEquals(900, EqualizerSpec.LOOP_MS)
        assertEquals(450, EqualizerSpec.HALF_CYCLE_MS)
        assertEquals(200, EqualizerSpec.STAGGER_MS)
    }

    @Test
    fun playerSheetsAndEqualizerWirePulseMotionWithoutBlur() {
        val components = mainSourceText("PulseComponents.kt")
        assertTrue(components.contains("CubicBezierEasing(CURVE_X1, CURVE_Y1, CURVE_X2, CURVE_Y2)"))
        assertTrue(components.contains("durationMillis = SheetMotionSpec.DURATION_MS"))
        assertTrue(components.contains("easing = SheetMotionSpec.Curve"))
        assertTrue(
            components.contains("translationY = if (slideFromBottom) (1f - eased) * size.height else 0f"),
        )
        assertTrue(components.contains("alpha = if (slideFromBottom) 1f else eased"))
        assertTrue(components.contains("durationMillis = EqualizerSpec.HALF_CYCLE_MS"))
        assertTrue(components.contains("initialStartOffset = StartOffset(i * EqualizerSpec.STAGGER_MS)"))
        assertTrue(components.contains("heights.take(EqualizerSpec.BAR_COUNT)"))

        val player = mainSourceText("PlayerScreen.kt")
        assertEquals(3, Regex("""PulseSheet\(""").findAll(player).count())
        assertEquals(1, Regex("""slideFromBottom = true,""").findAll(player).count())
        assertEquals(2, Regex("""slideFromBottom = false,""").findAll(player).count())
        assertFalse(player.contains("if (showQueue) {"))
        assertFalse(player.contains("if (showSleep) {"))
        assertFalse(player.contains("if (showFocus) {"))

        val main = allMainSourceText()
        assertFalse(Regex("""Modifier\.blur\s*\(""").containsMatchIn(main))
        assertFalse(Regex("""\bBlurEffect\b""").containsMatchIn(main))
    }
}
