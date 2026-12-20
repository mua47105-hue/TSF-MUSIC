package com.tsf.music.feature.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * PressableScale parity locks for the legacy secondary controls used by the
 * Onboarding modal (`src/components/Onboarding.tsx` imports PressableScale;
 * CTA/back stay Brutal). Pure spec + source locks keep this separate from the
 * full F4 motion credit, which also spans other lanes (MINDBEAT pipeline).
 */
class PressScaleLockTest {
    private fun source(relative: String): String {
        val dir = File(System.getProperty("tsf.feature.core.dir") ?: ".")
        return File(dir, relative).readText()
    }

    @Test
    fun pressScaleSpecMatchesShippedPressableScaleLiterals() {
        val ts = source("../../../src/components/PressableScale.tsx")
        assertTrue(ts.contains("scaleTo = 0.965"))
        assertTrue(ts.contains("duration: 110"))
        assertTrue(ts.contains("speed: 22"))
        assertTrue(ts.contains("bounciness: 6"))

        assertEquals(0.965f, PressScaleSpec.SCALE_TO)
        assertEquals(110, PressScaleSpec.PRESS_IN_MS)
        assertEquals(22, PressScaleSpec.SPRING_SPEED)
        assertEquals(6, PressScaleSpec.SPRING_BOUNCINESS)
        assertEquals(0.965f, PressScaleSpec.target(pressed = true))
        assertEquals(1f, PressScaleSpec.target(pressed = false))
        assertEquals(1f, PressScaleSpec.target(pressed = true, enabled = false))
        assertEquals(0.94f, PressScaleSpec.target(pressed = true, scaleTo = 0.94f))

        val components = source("src/main/kotlin/com/tsf/music/feature/core/PulseComponents.kt")
        assertTrue(components.contains("PressScaleSpec.target(pressed, enabled, scaleTo)"))
        assertTrue(components.contains("tween(durationMillis = PressScaleSpec.PRESS_IN_MS)"))
        assertTrue(components.contains("dampingRatio = Spring.DampingRatioMediumBouncy"))
        assertTrue(components.contains("stiffness = Spring.StiffnessMediumLow"))
        assertTrue(components.contains("scaleX = scale"))
        assertTrue(components.contains("scaleY = scale"))
        assertTrue(components.contains("HapticFeedbackConstants.KEYBOARD_TAP"))
    }

    @Test
    fun onboardingLegacySecondaryControlsUsePressableScaleAndKeepBrutalForCta() {
        val onboarding = source("src/main/kotlin/com/tsf/music/feature/core/OnboardingScreen.kt")
        val pressableCalls = Regex("""PulsePressableScale\(""").findAll(onboarding).count()
        assertTrue(pressableCalls >= 5, "expected search-clear, artist, more, genre, skip PressableScale surfaces")
        assertFalse(onboarding.contains(".clickable"), "legacy secondary controls must not fall back to plain clickable")
        assertTrue(onboarding.contains("testTag(\"onb-search-clear\")"))
        assertTrue(onboarding.contains("testTag(PulseTestTags.ONB_MORE)"))
        assertTrue(Regex("""Brutal\(""").findAll(onboarding).count() >= 2, "CTA and back stay Brutal press-in")
    }
}
