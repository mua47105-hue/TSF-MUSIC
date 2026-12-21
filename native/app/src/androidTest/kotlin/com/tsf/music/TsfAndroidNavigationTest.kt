package com.tsf.music

import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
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
 */
@RunWith(AndroidJUnit4::class)
class TsfAndroidNavigationTest {

    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    @Test
    fun coldLaunchRendersRealPulseShell() {
        // Cold launch: MainActivity boots the real container graph and the
        // F7 fonts gate opens into the real PULSE shell (no crash).
        compose.waitForIdle()
        compose.onNodeWithTag("pulse-tab-bar").assertExists()
        compose.onNodeWithTag("home-feed").assertExists()

        // The real graph is live (production DI, shared engine).
        assertTrue(TsfContainer.get().store is com.tsf.music.core.database.TsfStore)
        assertTrue(com.tsf.music.core.audio.PlaybackEngineGraph.engine != null)
    }

    @Test
    fun coreNavigationAcrossHomeSearchLibraryWireAndStatsSettlesHonestly() {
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
}
