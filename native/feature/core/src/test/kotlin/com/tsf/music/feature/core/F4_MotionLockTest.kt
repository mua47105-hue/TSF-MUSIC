package com.tsf.music.feature.core

import com.tsf.music.core.designsystem.BrutalSpec
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.io.File

/**
 * F4 full motion lock: micro-press translate(2,2)+shadow collapse 100ms
 * out / 120ms in, the PressableScale secondary feel, 400–500ms bezier
 * sheets, the 26s linear ticker, the 3-bar ~900ms staggered EQ, the
 * 5-stage × 540ms MINDBEAT pipeline highlight — and no blur anywhere.
 */
class F4_MotionLockTest {
    private fun source(relative: String): String {
        val dir = File(System.getProperty("tsf.feature.core.dir") ?: ".")
        return File(dir, relative).readText()
    }

    private fun repoRoot(): File = File(System.getProperty("tsf.feature.core.dir") ?: ".")
        .resolve("../..")
        .normalize()

    @DisplayName("F4: micro-press translate(2,2) + shadow collapse 100ms out / 120ms in, PressableScale literal")
    @Test
    fun microPressAndPressableScaleSpecsMatchTheDesignMotion() {
        // Micro-press: translate(2,2) + shadow collapse; out 100ms, in 120ms.
        assertEquals(2, BrutalSpec.PRESS_OFFSET_DP)
        assertEquals(100, BrutalSpec.PRESS_IN_MS)
        assertEquals(120, BrutalSpec.PRESS_OUT_MS)
        assertEquals(4, BrutalSpec.DEFAULT_SHADOW_DP)

        // PressableScale legacy secondary feel: scale 0.965, spring 22/6.
        assertEquals(0.965f, PressScaleSpec.SCALE_TO)
        assertEquals(110, PressScaleSpec.PRESS_IN_MS)
        assertEquals(22, PressScaleSpec.SPRING_SPEED)
        assertEquals(6, PressScaleSpec.SPRING_BOUNCINESS)

        // The shipped Brutal surface applies the offset+shadow-laws.
        val brutal = repoRoot()
            .resolve("core/designsystem/src/main/kotlin/com/tsf/music/core/designsystem/Brutal.kt")
            .readText()
        assertTrue(brutal.contains("BrutalSpec.PRESS_OFFSET_DP"))
        assertTrue(brutal.contains("BrutalSpec.PRESS_IN_MS"))
        assertTrue(brutal.contains("BrutalSpec.PRESS_OUT_MS"))
        // The PressableScale tween lives in the shipped component.
        val components = source("src/main/kotlin/com/tsf/music/feature/core/PulseComponents.kt")
        assertTrue(components.contains("PressScaleSpec.target(pressed, enabled, scaleTo)"))
        assertTrue(components.contains("tween(durationMillis = PressScaleSpec.PRESS_IN_MS)"))
    }

    @DisplayName("F4: sheets 400-500ms cubic-bezier(.3,.9,.3,1); ticker 26s linear loop")
    @Test
    fun sheetAndTickerSpecsMatchTheDesignMotion() {
        assertEquals(400, SheetMotionSpec.MIN_DURATION_MS)
        assertEquals(500, SheetMotionSpec.MAX_DURATION_MS)
        assertEquals(0.3f, SheetMotionSpec.CURVE_X1)
        assertEquals(0.9f, SheetMotionSpec.CURVE_Y1)
        assertEquals(0.3f, SheetMotionSpec.CURVE_X2)
        assertEquals(1f, SheetMotionSpec.CURVE_Y2)
        val mid = SheetMotionSpec.Curve.transform(0.5f)
        assertTrue(mid > 0.5f && mid < 1f)

        // 26s linear ticker, never paused mid-phrase.
        assertEquals(26_000, BrutalSpec.TICKER_DURATION_MS)
        val brutalSource = repoRoot()
            .resolve("core/designsystem/src/main/kotlin/com/tsf/music/core/designsystem/Brutal.kt")
            .readText()
        assertTrue(brutalSource.contains("LinearEasing"))
        assertTrue(brutalSource.contains("RepeatMode.Restart"))
    }

    @DisplayName("F4: EQ bars 3-bar ~900ms staggered; MINDBEAT pipeline 5 stages x 540ms acid highlight")
    @Test
    fun equalizerAndMindbeatPipelineSpecsMatchTheDesignMotion() {
        assertEquals(3, EqualizerSpec.BAR_COUNT)
        assertEquals(900, EqualizerSpec.LOOP_MS)
        assertEquals(200, EqualizerSpec.STAGGER_MS)

        // 5-stage MINDBEAT pipeline with the 540ms acid highlight beat:
        // the literals are pinned by :feature:ai's WireSpec; the shipped
        // screen must actually animate with them.
        val aiModels = repoRoot()
            .resolve("feature/ai/src/main/kotlin/com/tsf/music/feature/ai/AiModels.kt")
            .readText()
        assertTrue(aiModels.contains("STAGE_HIGHLIGHT_MS: Int = 540"))
        val wireSource = repoRoot()
            .resolve("feature/ai/src/main/kotlin/com/tsf/music/feature/ai/MindbeatWireScreen.kt")
            .readText()
        assertTrue(wireSource.contains("WireSpec.STAGE_HIGHLIGHT_MS"))
    }

    @DisplayName("F4: no blur views anywhere (opacity-only animation, static gradients)")
    @Test
    fun noBlurModifiersAnywhereInShippedSources() {
        val banned = listOf("Modifier.blur(", ".blur(", "BlurMaskFilter", "RenderEffect")
        val roots = listOf(
            repoRoot().resolve("feature"),
            repoRoot().resolve("core"),
            repoRoot().resolve("app/src/main"),
        )
        var scanned = 0
        for (root in roots) {
            root.walkTopDown()
                .filter { it.isFile && it.extension == "kt" && !it.path.contains("/test/") }
                .forEach { file ->
                    scanned += 1
                    val text = file.readText()
                    for (pattern in banned) {
                        assertFalse(text.contains(pattern), "${file.path} contains $pattern")
                    }
                }
        }
        assertTrue(scanned > 100, "expected the full shipped source tree, scanned $scanned files")
    }
}
