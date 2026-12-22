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

    /**
     * #89 — keyboard avoidance parity: the shipped RN modal wraps onboarding
     * in `KeyboardAvoidingView` so the pinned CONTINUE footer stays above the
     * soft keyboard. The Compose port must apply IME insets to the onboarding
     * root (`imePadding`) — the E2E lab taps `onb-continue` with the keyboard
     * open (flow 01, no hideKeyboard) as the on-device behavioral proof.
     */
    @Test
    fun onboardingAvoidsTheSoftKeyboardLikeShippedKeyboardAvoidingView() {
        val ts = source("../../../src/components/Onboarding.tsx")
        assertTrue(ts.contains("KeyboardAvoidingView"))

        val kt = source("src/main/kotlin/com/tsf/music/feature/core/OnboardingScreen.kt")
        // The modal root applies IME insets AFTER safe-area padding, BEFORE
        // the screen test tag — the whole modal (input + pinned footer)
        // rises above the animating IME on edge-to-edge API 30-36.
        val root = Regex(
            "statusBarsPadding\\(\\)(.*?)imePadding\\(\\)(.*?)testTag\\(\"onboarding-screen\"\\)",
            RegexOption.DOT_MATCHES_ALL,
        ).find(kt)
        assertTrue(
            root != null,
            "onboarding root must chain statusBarsPadding -> imePadding -> testTag",
        )
        assertTrue(kt.contains("import androidx.compose.foundation.layout.imePadding"))
    }
}
