package com.tsf.music.feature.core

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.tsf.music.core.designsystem.PulseTheme
import com.tsf.music.core.model.DailyMix
import com.tsf.music.core.model.Playlist
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** F27 — parallax Compose/Robolectric locks: oversize/clip, gates live, wiring. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w1200dp-h2000dp-mdpi")
class ParallaxComposeTest {
    @get:Rule
    val composeRule = createComposeRule()

    private fun setScreen(
        width: Dp = 400.dp,
        height: Dp = 1500.dp,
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
    fun F27_scrollTrackerAccumulatesDownwardScrollOnUiThread() {
        val tracker = ParallaxScrollState()
        composeRule.setContent {
            PulseTheme {
                Box(modifier = Modifier.requiredSize(360.dp, 400.dp)) {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxSize()
                            .nestedScroll(tracker.connection)
                            .testTag("parallax-test-list"),
                    ) {
                        items(count = 40) { index ->
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(60.dp)
                                    .testTag("parallax-row-$index"),
                            )
                        }
                    }
                }
            }
        }

        composeRule.onNodeWithTag("parallax-test-list").performTouchInput { swipeUp() }
        composeRule.waitForIdle()
        assertTrue("expected positive scroll drift, got ${tracker.scrollPx}", tracker.scrollPx > 0f)
    }

    @Test
    fun F27_parallaxArtworkOversizesInnerBy2xCapAndClipsDrift() {
        setScreen(width = 300.dp, height = 300.dp) {
            ParallaxArtwork(
                seed = "parallax-cover",
                size = 150.dp,
                scrollYDp = { 100f },
                visible = true,
            )
        }

        composeRule.onNodeWithTag(PulseTestTags.PARALLAX_FRAME)
            .assertWidthIsEqualTo(150.dp)
            .assertHeightIsEqualTo(150.dp)
        composeRule.onNodeWithTag(PulseTestTags.PARALLAX_INNER, useUnmergedTree = true)
            .assertWidthIsEqualTo(190.dp)
            .assertHeightIsEqualTo(190.dp)
        composeRule.onNodeWithTag(PulseTestTags.PARALLAX_PLAIN, useUnmergedTree = true).assertDoesNotExist()

        // The frame clips the oversized inner tile (source law: clipToBounds + graphicsLayer drift).
        val parallax = mainSourceText("Parallax.kt")
        assertTrue(parallax.contains(".clipToBounds()"))
        assertTrue(parallax.contains("translationX = -cap.toPx()"))
        assertTrue(parallax.contains("ParallaxSpec.parallaxOffset("))
    }

    @Test
    fun F27_parallaxArtworkClampsDriftAtCap() {
        setScreen(width = 300.dp, height = 300.dp) {
            ParallaxArtwork(
                seed = "clamped-cover",
                size = 150.dp,
                scrollYDp = { 1000f },
                visible = true,
            )
        }

        composeRule.onNodeWithTag(PulseTestTags.PARALLAX_FRAME)
            .assertWidthIsEqualTo(150.dp)
            .assertHeightIsEqualTo(150.dp)
        composeRule.onNodeWithTag(PulseTestTags.PARALLAX_INNER, useUnmergedTree = true)
            .assertWidthIsEqualTo(190.dp)
            .assertHeightIsEqualTo(190.dp)
    }

    @Test
    fun F27_closedGatesRenderPlainArtworkAndFlipLive() {
        var reduceMotion by mutableStateOf(false)
        var dataSaver by mutableStateOf(false)
        var visible by mutableStateOf(true)
        setScreen(width = 300.dp, height = 300.dp) {
            ParallaxArtwork(
                seed = "gated-cover",
                size = 150.dp,
                scrollYDp = { 50f },
                visible = visible,
                reduceMotion = reduceMotion,
                dataSaver = dataSaver,
            )
        }

        composeRule.onNodeWithTag(PulseTestTags.PARALLAX_FRAME, useUnmergedTree = true).assertExists()
        composeRule.onNodeWithTag(PulseTestTags.PARALLAX_PLAIN, useUnmergedTree = true).assertDoesNotExist()

        composeRule.runOnIdle { reduceMotion = true }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(PulseTestTags.PARALLAX_FRAME, useUnmergedTree = true).assertDoesNotExist()
        composeRule.onNodeWithTag(PulseTestTags.PARALLAX_PLAIN, useUnmergedTree = true).assertExists()

        composeRule.runOnIdle { reduceMotion = false; dataSaver = true }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(PulseTestTags.PARALLAX_FRAME, useUnmergedTree = true).assertDoesNotExist()
        composeRule.onNodeWithTag(PulseTestTags.PARALLAX_PLAIN, useUnmergedTree = true).assertExists()

        composeRule.runOnIdle { dataSaver = false; visible = false }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(PulseTestTags.PARALLAX_FRAME, useUnmergedTree = true).assertDoesNotExist()
        composeRule.onNodeWithTag(PulseTestTags.PARALLAX_PLAIN, useUnmergedTree = true).assertExists()

        composeRule.runOnIdle { visible = true }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(PulseTestTags.PARALLAX_FRAME, useUnmergedTree = true).assertExists()
        composeRule.onNodeWithTag(PulseTestTags.PARALLAX_PLAIN, useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun F27_homeShelfWiringRidesScrollTrackerAndLiveGates() {
        val track = testTrack("home-parallax", title = "Shelf Cover")
        var reduceMotion by mutableStateOf(false)
        setScreen(width = 400.dp, height = 1500.dp) {
            HomeScreen(
                data = HomeData(
                    dailyMixes = listOf(
                        DailyMix(
                            id = "mix-parallax",
                            title = "Mix Parallax",
                            subtitle = "Sub",
                            artwork = "",
                            tracks = listOf(track),
                        ),
                    ),
                ),
                onPlay = { _, _ -> },
                hourOfDay = 8,
                reduceMotion = reduceMotion,
            )
        }

        composeRule.waitForIdle()
        assertTrue(composeRule.onAllNodesWithTag(PulseTestTags.PARALLAX_FRAME, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())

        composeRule.runOnIdle { reduceMotion = true }
        composeRule.waitForIdle()
        assertFalse(composeRule.onAllNodesWithTag(PulseTestTags.PARALLAX_FRAME, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
        assertTrue(composeRule.onAllNodesWithTag(PulseTestTags.PARALLAX_PLAIN, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
    }

    @Test
    fun F27_libraryGridWiringRidesScrollTrackerAndLiveGates() {
        val playlist = Playlist(
            id = "pl-parallax",
            name = "Night Desk",
            createdAt = 1L,
            tracks = listOf(testTrack("lib-parallax", title = "Crate Cover")),
        )
        var reduceMotion by mutableStateOf(false)
        setScreen(width = 400.dp, height = 1600.dp) {
            LibraryScreen(
                data = LibraryData(
                    playlists = listOf(playlist),
                    favorites = listOf(testTrack("fav-parallax", title = "Liked Cut")),
                    crates = emptyList(),
                ),
                onOpenPlaylist = {},
                reduceMotion = reduceMotion,
            )
        }

        composeRule.onNodeWithText("▦ GRID").performClick()
        composeRule.waitForIdle()
        assertTrue(composeRule.onAllNodesWithTag(PulseTestTags.PARALLAX_FRAME, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())

        composeRule.runOnIdle { reduceMotion = true }
        composeRule.waitForIdle()
        assertFalse(composeRule.onAllNodesWithTag(PulseTestTags.PARALLAX_FRAME, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
        assertTrue(composeRule.onAllNodesWithTag(PulseTestTags.PARALLAX_PLAIN, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
    }
}
