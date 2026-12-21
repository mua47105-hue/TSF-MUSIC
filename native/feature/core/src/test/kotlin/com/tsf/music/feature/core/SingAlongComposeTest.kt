package com.tsf.music.feature.core

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.tsf.music.core.audio.LrcLine
import com.tsf.music.core.audio.parseLrc
import com.tsf.music.core.designsystem.PulseTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w1200dp-h2000dp-mdpi")
class SingAlongComposeTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val raw = "[00:01.00]first line\n[00:02.00]second line\n[00:04.00]third line"
    private val expectedLines: List<LrcLine> = listOf(
        LrcLine(1000L, "first line"),
        LrcLine(2000L, "second line"),
        LrcLine(4000L, "third line"),
    )

    private fun setScreen(
        width: Dp = 400.dp,
        height: Dp = 2000.dp,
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
    fun singAlongCardPaintsActiveLineViewportAndSeeksOnTap() {
        val seeks = mutableListOf<Double>()
        assertEquals(expectedLines, parseLrc(raw))
        setScreen {
            SingAlongCard(
                lines = expectedLines,
                positionMs = 2500L,
                tint = "#D9FF3D",
                onSeek = { seeks += it },
            )
        }

        composeRule.onNodeWithTag(SingAlongViewSpec.SCROLL_TAG)
            .assertIsDisplayed()
            .assertHeightIsEqualTo(190.dp)
        composeRule.onNodeWithTag(SingAlongViewSpec.ACTIVE_ROW_TAG).assertIsDisplayed()
        composeRule.onNodeWithText("second line").assertIsDisplayed()
        assertEquals(1, composeRule.onAllNodesWithTag(SingAlongViewSpec.ACTIVE_ROW_TAG).fetchSemanticsNodes().size)

        composeRule.onNodeWithTag(SingAlongViewSpec.lineTag(2)).performClick()
        composeRule.waitForIdle()
        assertEquals(listOf(4.0), seeks)
    }

    @Test
    fun singAlongAutoScrollsWhenActiveLineChanges() {
        val many = (1..10).map { LrcLine(it * 1000L, "line $it") }
        val position = mutableStateOf(1500L)
        setScreen {
            SingAlongCard(
                lines = many,
                positionMs = position.value,
                tint = null,
                onSeek = {},
            )
        }

        composeRule.onNodeWithTag(SingAlongViewSpec.ACTIVE_ROW_TAG).assertIsDisplayed()
        composeRule.onNodeWithText("line 1").assertIsDisplayed()

        composeRule.runOnIdle { position.value = 8500L }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag(SingAlongViewSpec.ACTIVE_ROW_TAG).assertIsDisplayed()
        composeRule.onNodeWithText("line 8").assertIsDisplayed()
    }

    @Test
    fun playerScreenWiresSyncedTimelineToControllerSeek() {
        val track = testTrack("s1", title = "Midnight Local", duration = 200.0)
        val controller = InMemoryPlayerController(
            PlayerUiState(
                queue = listOf(track),
                active = track,
                isPlaying = true,
                positionMs = 2500L,
                durationMs = 200_000L,
            ),
        )
        setScreen(width = 420.dp, height = 2000.dp) {
            val state by controller.state.collectAsState()
            PlayerScreen(
                controller = controller,
                state = state,
                syncedLines = parseLrc(raw),
                reduceMotion = true,
                shareArtworkLoader = testArtworkLoader,
            )
        }

        composeRule.onNodeWithText("SING ALONG").assertIsDisplayed()
        composeRule.onNodeWithTag(SingAlongViewSpec.ACTIVE_ROW_TAG).assertIsDisplayed()
        composeRule.onNodeWithText("second line").assertIsDisplayed()

        composeRule.onNodeWithTag(SingAlongViewSpec.lineTag(2)).performScrollTo().performClick()
        composeRule.waitForIdle()
        assertEquals(4000L, controller.state.value.positionMs)
    }

    @Test
    fun pulseAppSeamParsesSyncedLyricsByTrackIntoPlayerCard() {
        val track = DemoCatalog.tracks.first()
        val lrc = "[00:01.00]first line\n[00:02.00]second line\n[00:04.00]third line"
        val controller = InMemoryPlayerController(
            PlayerUiState(
                queue = listOf(track),
                active = track,
                positionMs = 2500L,
                durationMs = (track.duration * 1000.0).toLong(),
            ),
        )
        setScreen(width = 400.dp, height = 2000.dp) {
            PulseApp(
                controller = controller,
                syncedLyricsByTrack = mapOf(track.id to lrc),
                reduceMotion = true,
            )
        }

        composeRule.onNodeWithTag(PulseTestTags.MINI_PLAYER).assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(SingAlongViewSpec.SCROLL_TAG).assertExists()
        composeRule.onNodeWithTag(SingAlongViewSpec.ACTIVE_ROW_TAG).assertExists()
        composeRule.onNodeWithText("second line").assertExists()
    }

}
