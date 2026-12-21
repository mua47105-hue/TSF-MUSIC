package com.tsf.music.feature.core

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.dp
import com.tsf.music.core.designsystem.PulseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Hardware-back parity with the RN navigation stack: overlays pop one at a
 * time, player sheets pop before the player, and non-home tabs return home.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w400dp-h900dp-mdpi")
class BackNavigationTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private fun pressBack() {
        composeRule.runOnUiThread {
            composeRule.activity.onBackPressedDispatcher.onBackPressed()
        }
        composeRule.waitForIdle()
    }

    private fun mountPlayer(
        controller: InMemoryPlayerController,
        onCancelFocus: () -> Unit = {},
    ) {
        composeRule.setContent {
            PulseTheme {
                Box(modifier = Modifier.requiredSize(400.dp, 1300.dp)) {
                    val state by controller.state.collectAsState()
                    PlayerScreen(
                        controller = controller,
                        state = state,
                        reduceMotion = true,
                        onCancelFocus = onCancelFocus,
                    )
                }
            }
        }
    }

    private fun seededController(): InMemoryPlayerController {
        val tracks = (1..5).map { testTrack("p$it", title = "Song $it") }
        return InMemoryPlayerController(
            PlayerUiState(
                queue = tracks,
                active = tracks.first(),
                isPlaying = true,
                durationMs = 180_000L,
                favorites = setOf("p1"),
            ),
        )
    }

    @Test
    fun playerSheetsCloseTopmostFirstWithoutLeavingPlayer() {
        mountPlayer(seededController())

        composeRule.onNodeWithTag(PulseTestTags.PLAYER_QUEUE_BTN).performClick()
        composeRule.onNodeWithTag(PulseTestTags.QUEUE_SHEET).assertIsDisplayed()
        composeRule.onNodeWithText("SLEEP").performClick()
        composeRule.onNodeWithTag(PulseTestTags.SLEEP_SHEET).assertIsDisplayed()

        pressBack()
        composeRule.onNodeWithTag(PulseTestTags.SLEEP_SHEET).assertDoesNotExist()
        composeRule.onNodeWithTag(PulseTestTags.QUEUE_SHEET).assertIsDisplayed()
        composeRule.onNodeWithTag("player-content").assertExists()

        pressBack()
        composeRule.onNodeWithTag(PulseTestTags.QUEUE_SHEET).assertDoesNotExist()
        composeRule.onNodeWithTag("player-content").assertIsDisplayed()

        composeRule.onNodeWithTag("player-content").performScrollToNode(hasText("FOCUS"))
        composeRule.onNodeWithText("FOCUS").performClick()
        composeRule.onNodeWithTag("focus-sheet").assertIsDisplayed()

        pressBack()
        composeRule.onNodeWithTag("focus-sheet").assertDoesNotExist()
        composeRule.onNodeWithTag("player-content").assertIsDisplayed()
    }

    @Test
    fun focusSheetTimerExpiresAndCancelsModeExactlyOnce() {
        var fakeNow = 1_700_000_000_000L
        var cancelled = 0
        val controller = seededController()
        composeRule.setContent {
            PulseTheme {
                Box(modifier = Modifier.requiredSize(400.dp, 1300.dp)) {
                    val state by controller.state.collectAsState()
                    PlayerScreen(
                        controller = controller,
                        state = state,
                        reduceMotion = true,
                        onCancelFocus = { cancelled += 1 },
                        nowProvider = { fakeNow },
                    )
                }
            }
        }

        composeRule.onNodeWithTag("player-content").performScrollToNode(hasText("FOCUS"))
        composeRule.onNodeWithText("FOCUS").performClick()
        composeRule.onNodeWithTag("focus-sheet").assertIsDisplayed()
        composeRule.onNodeWithText("15 MIN").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("focus-kicker").assertExists()
        assertEquals(0, cancelled)

        fakeNow += 15 * 60_000L
        composeRule.waitUntil(timeoutMillis = 5_000) { cancelled == 1 }
        composeRule.waitForIdle()
        assertEquals(1, cancelled)
        composeRule.onNodeWithTag("focus-kicker").assertDoesNotExist()
        composeRule.onNodeWithTag("player-content").assertExists()
    }

    @Test
    fun pulseAppBackClosesPlayerOverlayThenReturnsToHomeTab() {
        val controller = seededController()
        composeRule.setContent {
            PulseTheme {
                Box(modifier = Modifier.requiredSize(400.dp, 900.dp)) {
                    PulseApp(controller = controller)
                }
            }
        }

        composeRule.onNodeWithTag(PulseTestTags.MINI_PLAYER).performClick()
        composeRule.onNodeWithTag("player-content").assertIsDisplayed()

        pressBack()
        composeRule.onNodeWithTag("player-content").assertDoesNotExist()
        composeRule.onNodeWithTag("home-feed").assertIsDisplayed()

        composeRule.onNodeWithTag("tab-search").performClick()
        composeRule.onNodeWithTag(PulseTestTags.SEARCH_INPUT).assertIsDisplayed()

        pressBack()
        composeRule.onNodeWithTag(PulseTestTags.SEARCH_INPUT).assertDoesNotExist()
        composeRule.onNodeWithTag("home-feed").assertIsDisplayed()
    }

    @Test
    fun onboardingSwallowsSystemBackAndKeepsModalMounted() {
        val storage = MemoryOverlayStorage(
            mapOf(
                WhatsNewSpec.SEEN_KEY to "1",
                WhatsNewSpec.DISMISSED_KEY to "1700",
            ),
        )
        composeRule.setContent {
            PulseTheme {
                Box(modifier = Modifier.requiredSize(400.dp, 900.dp)) {
                    PulseApp(
                        overlayStorage = storage,
                        mindbeatReady = {},
                    )
                }
            }
        }
        composeRule.onNodeWithTag("onboarding-screen").assertIsDisplayed()

        pressBack()
        composeRule.onNodeWithTag("onboarding-screen").assertIsDisplayed()
        assertFalse("Modal must swallow back instead of finishing activity", composeRule.activity.isFinishing)
    }
}
