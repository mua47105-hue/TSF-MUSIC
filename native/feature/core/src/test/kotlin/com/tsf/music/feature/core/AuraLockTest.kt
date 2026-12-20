package com.tsf.music.feature.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class F16_LockTest {
    @Test
    fun F16_auraMotionMapsEnergyToPulseAndGlow() {
        val quiet = AuraSpec.auraMotion(null)
        assertEquals(5200, quiet.pulseMs)
        assertEquals(0.14, quiet.minGlow, 1e-9)
        assertEquals(0.22, quiet.maxGlow, 1e-9)

        val zero = AuraSpec.auraMotion(0.0)
        assertEquals(quiet, zero)
        assertEquals(quiet, AuraSpec.auraMotion(Double.NaN))
        assertEquals(quiet, AuraSpec.auraMotion(-3.0))

        val half = AuraSpec.auraMotion(0.5)
        assertEquals(3650, half.pulseMs)
        assertEquals(0.14, half.minGlow, 1e-9)
        assertEquals(0.28, half.maxGlow, 1e-9)

        val peak = AuraSpec.auraMotion(1.0)
        assertEquals(2100, peak.pulseMs)
        assertEquals(0.34, peak.maxGlow, 1e-9)
        assertEquals(peak, AuraSpec.auraMotion(9.0))

        assertEquals(5200, AuraSpec.SLOW_PULSE_MS)
        assertEquals(2100, AuraSpec.FAST_PULSE_MS)
        assertEquals(0.14, AuraSpec.MIN_GLOW, 1e-9)
        assertEquals(0.34, AuraSpec.MAX_GLOW, 1e-9)
        assertTrue(AuraSpec.DATA_SAVER_CALMS)
        assertEquals(3, AuraSpec.LAYER_COUNT)
        assertEquals(2, AuraSpec.CALM_SCALE)
        assertEquals(3.0, AuraSpec.PHASE_DIVISOR, 1e-9)
    }

    @Test
    fun F16_auraModeHonorsReduceMotionAndDataSaverCalm() {
        assertEquals(AuraMode.FROZEN, AuraSpec.auraMode(reduceMotion = true, dataSaver = true))
        assertEquals(AuraMode.FROZEN, AuraSpec.auraMode(reduceMotion = true, dataSaver = false))
        assertEquals(AuraMode.CALM, AuraSpec.auraMode(reduceMotion = false, dataSaver = true))
        assertEquals(AuraMode.FULL, AuraSpec.auraMode(reduceMotion = false, dataSaver = false))
        assertEquals("full", AuraMode.FULL.wire)
        assertEquals("calm", AuraMode.CALM.wire)
        assertEquals("frozen", AuraMode.FROZEN.wire)

        val motion = AuraSpec.auraMotion(0.0)
        assertEquals(5200, AuraSpec.effectivePulseMs(motion, AuraMode.FULL))
        assertEquals(10400, AuraSpec.effectivePulseMs(motion, AuraMode.CALM))
        assertEquals(5200, AuraSpec.effectivePulseMs(motion, AuraMode.FROZEN))
        assertEquals(2, AuraSpec.scaleFor(AuraMode.CALM))
        assertEquals(1, AuraSpec.scaleFor(AuraMode.FULL))
        assertEquals(1, AuraSpec.scaleFor(AuraMode.FROZEN))

        assertEquals(5200, AuraSpec.halfCycleMs(motion, AuraMode.CALM))
        assertEquals(2600, AuraSpec.halfCycleMs(motion, AuraMode.FULL))
        assertEquals(1733, AuraSpec.phaseOffsetMs(motion, AuraMode.FULL))
        assertEquals(3467, AuraSpec.phaseOffsetMs(motion, AuraMode.CALM))
        assertEquals(1733, AuraSpec.phaseOffsetMs(motion, AuraMode.FROZEN))
    }

    @Test
    fun F16_layerOpacityUsesEnergyBandPhaseOffsetsAndFrozenConstants() {
        val motion = AuraSpec.auraMotion(1.0) // band [0.14, 0.34]
        assertEquals(0.14, AuraSpec.layerOpacity(motion, AuraMode.FULL, 0, 0f), 1e-9)
        assertEquals(0.29, AuraSpec.layerOpacity(motion, AuraMode.FULL, 1, 0f), 1e-9)
        assertEquals(0.29, AuraSpec.layerOpacity(motion, AuraMode.FULL, 2, 0f), 1e-9)
        assertEquals(0.34, AuraSpec.layerOpacity(motion, AuraMode.FULL, 0, 0.5f), 1e-9)
        assertEquals(0.19, AuraSpec.layerOpacity(motion, AuraMode.FULL, 1, 0.5f), 1e-9)
        assertEquals(0.19, AuraSpec.layerOpacity(motion, AuraMode.FULL, 2, 0.5f), 1e-9)

        // Frozen layers keep the exact static opacity table independent of progress.
        assertEquals(listOf(0.5, 0.2, 0.8), AuraSpec.FROZEN_OPACITIES)
        for (progress in listOf(0f, 0.25f, 0.5f, 0.99f)) {
            assertEquals(0.5, AuraSpec.layerOpacity(motion, AuraMode.FROZEN, 0, progress), 1e-9)
            assertEquals(0.2, AuraSpec.layerOpacity(motion, AuraMode.FROZEN, 1, progress), 1e-9)
            assertEquals(0.8, AuraSpec.layerOpacity(motion, AuraMode.FROZEN, 2, progress), 1e-9)
            assertEquals(0.5, AuraSpec.layerOpacity(motion, AuraMode.FROZEN, 3, progress), 1e-9)
        }
    }

    @Test
    fun F16_threeLayerGradientPaletteUsesPaletteDerivedTransparentColors() {
        val palette = PaletteEngine.fallbackPalette("aura")
        val layers = AuraSpec.layerColors(palette)
        assertEquals(3, layers.size)
        assertEquals(
            listOf(
                0f to PaletteEngine.withAlpha(palette.deep, 0.9),
                0.5f to PaletteEngine.withAlpha(palette.dominant, 0.25),
                1f to "rgba(0,0,0,0)",
            ),
            layers[0],
        )
        assertEquals(
            listOf(
                0f to "rgba(0,0,0,0)",
                0.5f to PaletteEngine.withAlpha(palette.vibrant, 0.22),
                1f to "rgba(0,0,0,0)",
            ),
            layers[1],
        )
        assertEquals(
            listOf(
                0f to "rgba(0,0,0,0)",
                1f to PaletteEngine.withAlpha(palette.glow, 0.16),
            ),
            layers[2],
        )
    }

    @Test
    fun F16_auraVisualizerFreezesBeforeCreatingInfiniteTransitionAndAnimatesOpacityOnly() {
        val source = mainSourceText("Aura.kt")
        val frozenBranch = source.indexOf("if (mode == AuraMode.FROZEN)")
        val transitionCall = source.indexOf("val transition = rememberInfiniteTransition(label = \"aura\")")
        assertTrue(frozenBranch >= 0, "AuraVisualizer must branch on FROZEN mode")
        assertTrue(transitionCall > frozenBranch, "frozen branch must run before any infinite transition")
        assertTrue(source.contains("alpha = AuraSpec.FROZEN_OPACITIES[layer]"))
        assertTrue(source.contains("alpha = AuraSpec.layerOpacity(motion, mode, layer, progress)"))
        assertTrue(source.contains("graphicsLayer { this.alpha = alpha.toFloat() }"))
        assertEquals(
            1,
            Regex("rememberInfiniteTransition\\(label = \"aura\"\\)").findAll(source).count(),
            "only the non-frozen branch creates a transition",
        )
        assertFalse(source.contains("scaleX"))
        assertFalse(source.contains("scaleY"))
        assertEquals(PulseTestTags.AURA_VISUALIZER, "aura-visualizer")
        assertTrue(source.contains("PulseTestTags.AURA_VISUALIZER"))
    }
}
