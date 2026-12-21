package com.tsf.music.feature.core

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/** Onboarding modal chrome parity with `src/components/Onboarding.tsx`. */
class OnboardingChromeLockTest {
    private fun source(relative: String): String {
        val dir = File(System.getProperty("tsf.feature.core.dir") ?: ".")
        return File(dir, relative).readText()
    }

    @Test
    fun onboardingSwallowsBackAndHonorsSafeAreaInsetsLikeShippedModal() {
        val ts = source("../../../src/components/Onboarding.tsx")
        assertTrue(ts.contains("onRequestClose={() => undefined}"))
        assertTrue(ts.contains("paddingTop: insets.top"))
        assertTrue(ts.contains("Math.max(24, insets.bottom + 8)"))

        val kt = source("src/main/kotlin/com/tsf/music/feature/core/OnboardingScreen.kt")
        assertTrue(kt.contains("BackHandler(enabled = true)"))
        assertTrue(kt.contains(".statusBarsPadding()"))
        assertTrue(kt.contains("WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()"))
        assertTrue(kt.contains("maxOf(24.dp, navBottom + 8.dp)"))
    }
}
