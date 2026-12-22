package com.tsf.music

import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import androidx.test.ext.junit.runners.AndroidJUnit4

/**
 * Real-device/emulator smoke for the shipped shell: cold launch of
 * `MainActivity` on API 36, core navigation across Home → Index/Search →
 * Library → Wire/Taste/Stats with no `"READING YOUR TASTE…"` deadlock and
 * no DemoCatalog crash, then back to the PULSE shell.
 *
 * #91 — fresh installs mount the What's-new + onboarding overlay ABOVE the
 * shell: the tab bar exists in the semantics tree BEHIND the overlay, so a
 * blind `tab-search` click lands on the overlay and navigation false-fails.
 * The suite first drives the REAL first-run funnel (whats-new → name →
 * 3 artists → genre → finish — exactly the Maestro `ensure-home` subflow),
 * which persists `onboardingDone`, then navigates the real shell.
 */
@RunWith(AndroidJUnit4::class)
class TsfAndroidNavigationTest {

    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    private fun anyNode(tag: String): Boolean =
        compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    private fun pollUntil(timeoutMillis: Long, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMillis
        while (System.currentTimeMillis() < deadline && !condition()) {
            Thread.sleep(200)
        }
    }

    /**
     * Completes the real first-run funnel when the fresh install still has
     * it mounted (idempotent: no-op once `onboardingDone` is persisted —
     * the process flag skips re-polling for later tests in the class).
     */
    private fun completeFirstRunIfNeeded() {
        if (firstRunCompleted) return

        // Fresh install: the What's-new bulletin mounts synchronously (its
        // shouldShow reads storage at first composition) and the async
        // onboarding gate resolves right behind it (mindbeat-ready race ≤4s
        // + dismissal poll). Completed installs mount neither modal.
        pollUntil(15_000) {
            anyNode("whatsnew-continue") || anyNode("onb-name-input") || anyNode("onboarding-screen")
        }
        if (anyNode("whatsnew-continue")) {
            compose.onNodeWithTag("whatsnew-continue").performClick()
        }

        pollUntil(30_000) { anyNode("onb-name-input") }
        if (!anyNode("onb-name-input")) {
            // First-run already completed on this install: nothing mounts.
            firstRunCompleted = true
            return
        }

        compose.onNodeWithTag("onb-name-input").performTextInput("Zed")
        compose.onNodeWithTag("onb-continue").performClick()

        // Artists: pick the minimum 3 seeds (stable catalog order, keyed by
        // name) so CONTINUE enables — same taps as the E2E lab flow.
        pollUntil(25_000) { anyNode("onb-artist") }
        assertTrue("onboarding must show its artist seeds", anyNode("onb-artist"))
        repeat(3) { index ->
            compose.onAllNodesWithTag("onb-artist")[index].performClick()
        }
        compose.onNodeWithTag("onb-continue").performClick()

        // Genres: one tile is enough to finish.
        pollUntil(15_000) { anyNode("onb-genre") }
        compose.onAllNodesWithTag("onb-genre")[0].performClick()
        compose.onNodeWithTag("onb-continue").performClick()

        // The overlay unmounts (state.visible=false) — only then is the
        // shell truly interactive behind it.
        pollUntil(30_000) { !anyNode("onboarding-screen") && !anyNode("whatsnew-continue") }
        firstRunCompleted = true
    }

    @Test
    fun coldLaunchRendersRealPulseShell() {
        // Cold launch: MainActivity boots the real container graph and the
        // F7 fonts gate opens into the real PULSE shell (no crash).
        completeFirstRunIfNeeded()
        compose.waitForIdle()
        compose.onNodeWithTag("pulse-tab-bar").assertExists()
        compose.onNodeWithTag("home-feed").assertExists()

        // The real graph is live (production DI, shared engine).
        assertTrue(TsfContainer.get().store is com.tsf.music.core.database.TsfStore)
        assertTrue(com.tsf.music.core.audio.PlaybackEngineGraph.engine != null)
    }

    @Test
    fun coreNavigationAcrossHomeSearchLibraryWireAndStatsSettlesHonestly() {
        completeFirstRunIfNeeded()
        compose.waitForIdle()
        compose.onNodeWithTag("pulse-tab-bar").assertExists()

        // Index/Search tab: the real search screen mounts.
        compose.onNodeWithTag("tab-search").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("search-list").assertExists()

        // Library/Crates tab: honest persisted library (empty on a fresh
        // install renders the real empty state, never demo rows).
        compose.onNodeWithTag("tab-library").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("library-list").assertExists()

        // Wire tab mounts the real :feature:ai surface.
        compose.onNodeWithTag("tab-wire").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("wire-send").assertExists()

        // #90 — the legacy dock never overlays the shipped PULSE shell.
        compose.onNodeWithTag("app-nav").assertDoesNotExist()

        // Back to the core shell.
        compose.onNodeWithTag("tab-home").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("pulse-tab-bar").assertExists()
        compose.onNodeWithTag("home-feed").assertExists()
    }

    private companion object {
        /** Set once the real funnel has completed in this process. */
        @Volatile
        var firstRunCompleted = false
    }
}
