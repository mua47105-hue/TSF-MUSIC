package com.tsf.music.feature.core

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.tsf.music.core.designsystem.PulseTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** #120/F24: Surprise Me honors the intelligence kill switch and busy latch. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w400dp-h1600dp-mdpi")
class PlayerIntelOffComposeTest {
    @get:Rule
    val composeRule = createComposeRule()

    private fun track() = testTrack("p1", title = "Song 1")

    private fun mountPlayer(
        intelOff: Boolean,
        state: PlayerUiState = PlayerUiState(
            queue = listOf(track()),
            active = track(),
            isPlaying = true,
            durationMs = 180_000L,
        ),
        onSurpriseMe: () -> Unit = {},
    ) {
        val controller = InMemoryPlayerController(state)
        composeRule.setContent {
            PulseTheme {
                Box(modifier = Modifier.requiredSize(400.dp, 1600.dp)) {
                    val current by controller.state.collectAsState()
                    PlayerScreen(
                        controller = controller,
                        state = current,
                        reduceMotion = true,
                        intelOff = intelOff,
                        onSurpriseMe = onSurpriseMe,
                    )
                }
            }
        }
        composeRule.onNodeWithTag(PulseTestTags.PLAYER_QUEUE_BTN).performClick()
        composeRule.onNodeWithTag(PulseTestTags.QUEUE_SHEET).assertExists()
    }

    @Test
    fun surpriseMeButtonIsAbsentWhileIntelligenceKillSwitchIsOn() {
        mountPlayer(intelOff = true)
        composeRule.onNodeWithTag(PulseTestTags.SURPRISE_ME_BTN).assertDoesNotExist()
        composeRule.onNodeWithText("✨ SURPRISE ME").assertDoesNotExist()
    }

    @Test
    fun surpriseMeButtonIsPresentWhenKillSwitchIsOff() {
        mountPlayer(intelOff = false)
        composeRule.onNodeWithTag(PulseTestTags.SURPRISE_ME_BTN).assertExists()
        composeRule.onNodeWithText("✨ SURPRISE ME").assertExists()
    }

    @Test
    fun surpriseMeBusyLatchShowsPickingAndBlocksDoubleTap() {
        var clicks = 0
        mountPlayer(
            intelOff = false,
            state = PlayerUiState(
                queue = listOf(track()),
                active = track(),
                isPlaying = true,
                durationMs = 180_000L,
                surpriseBusy = true,
            ),
            onSurpriseMe = { clicks += 1 },
        )
        composeRule.onNodeWithTag(PulseTestTags.SURPRISE_ME_BTN).assertIsNotEnabled()
        composeRule.onNodeWithText("PICKING…").assertExists()
        composeRule.onNodeWithTag(PulseTestTags.SURPRISE_ME_BTN).performClick()
        assertEquals(0, clicks)
    }
}
