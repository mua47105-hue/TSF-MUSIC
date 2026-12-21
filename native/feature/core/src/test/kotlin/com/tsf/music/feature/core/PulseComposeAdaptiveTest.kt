package com.tsf.music.feature.core

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.tsf.music.core.designsystem.PulseTheme
import com.tsf.music.core.designsystem.Windowing
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w1200dp-h2000dp-mdpi")
class PulseComposeAdaptiveTest {
    @get:Rule
    val composeRule = createComposeRule()

    private fun setAdaptiveContent(
        width: Dp,
        height: Dp,
        content: @Composable () -> Unit,
    ) {
        composeRule.setContent {
            PulseTheme {
                Box(modifier = Modifier.requiredSize(width, height)) {
                    content()
                }
            }
        }
    }

    @Test
    fun pulseAppCompactUsesBottomTabBarAndSwitchesTabs() {
        setAdaptiveContent(width = 360.dp, height = 500.dp) {
            PulseApp(Modifier.fillMaxSize())
        }

        composeRule.onNodeWithTag("pulse-tab-bar").assertExists()
        composeRule.onNodeWithTag("pulse-nav-rail").assertDoesNotExist()
        composeRule.onNodeWithTag("home-feed").assertExists()

        composeRule.onNodeWithTag("tab-search").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(PulseTestTags.SEARCH_INPUT).assertExists()

        composeRule.onNodeWithTag("tab-library").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("library-chip-playlists").assertExists()
    }

    @Test
    fun pulseAppWideUsesNavigationRailAndOpensCollectionOverlay() {
        setAdaptiveContent(width = 840.dp, height = 600.dp) {
            PulseApp(Modifier.fillMaxSize())
        }

        composeRule.onNodeWithTag("pulse-nav-rail").assertExists()
        composeRule.onNodeWithTag("pulse-tab-bar").assertDoesNotExist()
        composeRule.onNodeWithTag("home-feed").assertExists()

        composeRule.onNodeWithTag("tab-library").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("library-chip-playlists").assertExists()

        composeRule.onNodeWithTag(PulseTestTags.LIKED_HERO).performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(PulseTestTags.COLLECTION_BACK).assertExists()

        composeRule.onNodeWithTag(PulseTestTags.COLLECTION_BACK).performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("pulse-nav-rail").assertExists()
        composeRule.onNodeWithTag(PulseTestTags.COLLECTION_BACK).assertDoesNotExist()
    }

    @Test
    fun pulseAppWideNavigationRailSelectsEachTab() {
        setAdaptiveContent(width = 1000.dp, height = 700.dp) {
            PulseApp(Modifier.fillMaxSize())
        }

        composeRule.onNodeWithTag("pulse-nav-rail").assertIsDisplayed()
        composeRule.onNodeWithTag("tab-search").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(PulseTestTags.SEARCH_INPUT).assertIsDisplayed()

        composeRule.onNodeWithTag("tab-library").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("library-chip-playlists").assertIsDisplayed()

        composeRule.onNodeWithTag("tab-home").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("home-feed").assertExists()
    }

    @Test
    fun pulseAppRemeasuresFromCompactToWideWhenWindowResizes() {
        var width by mutableStateOf(360.dp)
        composeRule.setContent {
            PulseTheme {
                Box(modifier = Modifier.requiredSize(width = width, height = 600.dp)) {
                    PulseApp(Modifier.fillMaxSize())
                }
            }
        }

        composeRule.onNodeWithTag("pulse-tab-bar").assertExists()
        composeRule.onNodeWithTag("pulse-nav-rail").assertDoesNotExist()

        composeRule.runOnIdle { width = 840.dp }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("pulse-nav-rail").assertExists()
        composeRule.onNodeWithTag("pulse-tab-bar").assertDoesNotExist()
        composeRule.onNodeWithTag("home-feed").assertExists()
    }

    @Test
    fun playerScreenWideCapsContentWidthAndScalesArtwork() {
        val tracks = listOf(testTrack("w1", title = "Wide Cut"))
        val controller = InMemoryPlayerController(
            PlayerUiState(
                queue = tracks,
                active = tracks.first(),
                isPlaying = false,
                durationMs = 180_000L,
            ),
        )
        setAdaptiveContent(width = 840.dp, height = 600.dp) {
            val state by controller.state.collectAsState()
            PlayerScreen(controller = controller, state = state, reduceMotion = true, shareArtworkLoader = testArtworkLoader)
        }

        val expectedEdge = Windowing.playerArtSize(840.0, 600.0).dp
        composeRule.onNodeWithTag("player-content")
            .assertWidthIsEqualTo(PulseAdaptiveSpec.WIDE_PLAYER_MAX_WIDTH_DP.dp)
        composeRule.onNodeWithTag(PulseTestTags.PLAYER_ARTWORK)
            .assertWidthIsEqualTo(expectedEdge)
            .assertHeightIsEqualTo(expectedEdge)
    }

    @Test
    fun playerScreenCompactKeepsFullWidthContentAndWindowArtwork() {
        val tracks = listOf(testTrack("c1", title = "Compact Cut"))
        val controller = InMemoryPlayerController(
            PlayerUiState(
                queue = tracks,
                active = tracks.first(),
                isPlaying = false,
                durationMs = 180_000L,
            ),
        )
        setAdaptiveContent(width = 360.dp, height = 640.dp) {
            val state by controller.state.collectAsState()
            PlayerScreen(controller = controller, state = state, reduceMotion = true, shareArtworkLoader = testArtworkLoader)
        }

        val expectedEdge = Windowing.playerArtSize(360.0, 640.0).dp
        composeRule.onNodeWithTag("player-content").assertWidthIsEqualTo(360.dp)
        composeRule.onNodeWithTag(PulseTestTags.PLAYER_ARTWORK)
            .assertWidthIsEqualTo(expectedEdge)
            .assertHeightIsEqualTo(expectedEdge)
    }
}
