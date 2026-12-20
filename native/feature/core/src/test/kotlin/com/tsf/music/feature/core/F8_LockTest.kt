package com.tsf.music.feature.core

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.tsf.music.core.designsystem.PulseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * F8 lock — PULSE broadsheet tab bar: Front/Index/Crates/Wire labels, testIDs
 * `tab-home|tab-search|tab-library|tab-wire`, paper chrome with 2dp ink top
 * rule, 66dp + nav-inset height, Space Mono 9.5 / 1.2 labels (ink active,
 * ink40 inactive), 5×5 orange active navdot, and the mini player floating
 * 6dp above the bar.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w1200dp-h2000dp-mdpi")
class F8_LockTest {
    @get:Rule
    val composeRule = createComposeRule()

    private fun setApp(
        width: Dp = 360.dp,
        height: Dp = 600.dp,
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
    fun F8_tabBarRendersFourTabsLabelsTagsNavdotAndInjectedWire() {
        setApp {
            PulseApp(
                modifier = Modifier.fillMaxSize(),
                wireContent = {
                    Box(modifier = Modifier.fillMaxSize().testTag("wire-injected-content"))
                },
            )
        }

        composeRule.onNodeWithTag("pulse-tab-bar").assertExists()
        val expected = listOf(
            "home" to "FRONT",
            "search" to "INDEX",
            "library" to "CRATES",
            "wire" to "WIRE",
        )
        expected.forEach { (route, label) ->
            composeRule.onNodeWithTag("tab-$route").assertExists()
            composeRule.onNode(
                hasText(label) and hasAnyAncestor(hasTestTag("tab-$route")),
                useUnmergedTree = true,
            ).assertExists()
        }

        composeRule.onNodeWithTag("tab-home").assertIsSelected()
        composeRule.onNodeWithTag("tab-wire").assertIsNotSelected()
        composeRule.onNodeWithTag("tab-navdot-home", useUnmergedTree = true)
            .assertExists()
            .assertWidthIsEqualTo(5.dp)
            .assertHeightIsEqualTo(5.dp)
        composeRule.onNodeWithTag("tab-navdot-wire", useUnmergedTree = true).assertDoesNotExist()

        composeRule.onNodeWithTag("tab-wire").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("tab-wire").assertIsSelected()
        composeRule.onNodeWithTag("wire-injected-content").assertExists()
        composeRule.onNodeWithTag("tab-navdot-wire", useUnmergedTree = true).assertExists()
        composeRule.onNodeWithTag("tab-navdot-home", useUnmergedTree = true).assertDoesNotExist()

        composeRule.onNodeWithTag("tab-search").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(PulseTestTags.SEARCH_INPUT).assertExists()
        composeRule.onNodeWithTag("tab-library").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("library-chip-playlists").assertExists()
        composeRule.onNodeWithTag("tab-home").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("home-feed").assertExists()
    }

    @Test
    fun F8_tabBarGeometryMiniPlayerFloatsSixDpAboveBar() {
        val track = testTrack("f8-active", title = "Tab Bar Cut")
        val controller = InMemoryPlayerController(
            PlayerUiState(
                queue = listOf(track),
                active = track,
                isPlaying = true,
                durationMs = 180_000L,
            ),
        )
        setApp(height = 600.dp) {
            PulseApp(
                modifier = Modifier.fillMaxSize(),
                controller = controller,
                wireContent = { Box(modifier = Modifier.fillMaxSize()) },
            )
        }

        composeRule.onNodeWithTag("pulse-tab-bar")
            .assertHeightIsEqualTo(PulseTabBarSpec.HEIGHT_DP.dp)
            .assertWidthIsEqualTo(360.dp)
        composeRule.onNodeWithTag("tab-navdot-home", useUnmergedTree = true)
            .assertWidthIsEqualTo(5.dp)
            .assertHeightIsEqualTo(5.dp)
        composeRule.onNodeWithTag(PulseTestTags.MINI_PLAYER).assertExists()

        val barBounds = composeRule.onNodeWithTag("pulse-tab-bar").fetchSemanticsNode().boundsInRoot
        val miniBounds = composeRule.onNodeWithTag(PulseTestTags.MINI_PLAYER).fetchSemanticsNode().boundsInRoot
        // Robolectric qualifier is mdpi, so 1px == 1dp and nav insets are 0.
        assertEquals(6f, barBounds.top - miniBounds.bottom, 1f)
    }

    @Test
    fun F8_wideRailKeepsFourTabsAndRoutesWire() {
        setApp(width = 840.dp, height = 600.dp) {
            PulseApp(
                modifier = Modifier.fillMaxSize(),
                wireContent = {
                    Box(modifier = Modifier.fillMaxSize().testTag("wire-injected-content"))
                },
            )
        }

        composeRule.onNodeWithTag("pulse-nav-rail").assertExists()
        listOf("tab-home", "tab-search", "tab-library", "tab-wire").forEach {
            composeRule.onNodeWithTag(it).assertExists()
        }
        composeRule.onNodeWithTag("tab-wire").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("wire-injected-content").assertExists()
        composeRule.onNodeWithTag("tab-navdot-wire", useUnmergedTree = true).assertExists()
    }

    @Test
    fun F8_sourceLocksTokensChromeInsetMathAndMiniOffset() {
        assertEquals(
            listOf(
                Triple("home", "Front", "tab-home"),
                Triple("search", "Index", "tab-search"),
                Triple("library", "Crates", "tab-library"),
                Triple("wire", "Wire", "tab-wire"),
            ),
            PulseTab.entries.map { Triple(it.route, it.label, "tab-${it.route}") },
        )
        assertEquals(66, PulseTabBarSpec.HEIGHT_DP)
        assertEquals(2, PulseTabBarSpec.BORDER_TOP_DP)
        assertEquals(6, PulseTabBarSpec.PADDING_TOP_DP)
        assertEquals(8, PulseTabBarSpec.PADDING_BOTTOM_DP)
        assertEquals(9.5f, PulseTabBarSpec.LABEL_SIZE_SP)
        assertEquals(1.2f, PulseTabBarSpec.LABEL_LETTER_SPACING_SP)
        assertEquals(5, PulseTabBarSpec.NAVDOT_SIZE_DP)
        assertEquals(2, PulseTabBarSpec.NAVDOT_MARGIN_TOP_DP)
        assertEquals(6, PulseTabBarSpec.MINI_PLAYER_GAP_DP)

        val source = mainSourceText("PulseApp.kt")
        assertTrue(source.contains("val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()"))
        assertTrue(source.contains(".height(PulseTabBarSpec.HEIGHT_DP.dp + navBottom)"))
        assertTrue(source.contains(".background(PulseColors.paper)"))
        assertTrue(source.contains("color = PulseColors.ink,"))
        assertTrue(source.contains("size = Size(size.width, PulseTabBarSpec.BORDER_TOP_DP.dp.toPx())"))
        assertTrue(source.contains("top = PulseTabBarSpec.PADDING_TOP_DP.dp,"))
        assertTrue(source.contains("bottom = PulseTabBarSpec.PADDING_BOTTOM_DP.dp + navBottom,"))
        assertTrue(source.contains("val tint = if (active) PulseColors.ink else PulseColors.ink40"))
        assertTrue(source.contains("size = PulseTabBarSpec.LABEL_SIZE_SP.sp,"))
        assertTrue(source.contains("letterSpacing = PulseTabBarSpec.LABEL_LETTER_SPACING_SP.sp,"))
        assertTrue(source.contains(".background(PulseColors.orange)"))
        assertTrue(source.contains(".testTag(\"tab-\${tab.route}\")"))
        assertTrue(source.contains(".testTag(\"tab-navdot-\${tab.route}\")"))
        assertTrue(source.contains("onOpenWire = { tab = PulseTab.WIRE }"))
        val miniOffset = Regex(
            """MiniSpec\.FLOAT_BOTTOM_OFFSET_DP\.dp\s*\+\s*WindowInsets\.navigationBars\.asPaddingValues\(\)\.calculateBottomPadding\(\)\s*\+\s*PulseTabBarSpec\.MINI_PLAYER_GAP_DP\.dp""",
        )
        assertTrue(miniOffset.containsMatchIn(source))
    }
}
