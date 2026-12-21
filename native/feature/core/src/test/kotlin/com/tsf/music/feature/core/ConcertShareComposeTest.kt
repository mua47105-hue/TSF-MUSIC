package com.tsf.music.feature.core

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.tsf.music.core.designsystem.PulseTheme
import com.tsf.music.core.model.Track
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * P1 #65: the Player queue-sheet concert-share button routes the live queue to
 * the host seam (real encoder/share sheet in `:app`) and displays honest
 * refusals instead of a fabricated "CONCERT CODE READY" toast.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w400dp-h1200dp-mdpi")
class ConcertShareComposeTest {
    @get:Rule
    val composeRule = createComposeRule()

    private fun mount(controller: PlayerController, host: ConcertShareHost?) {
        composeRule.setContent {
            PulseTheme {
                Box(modifier = Modifier.requiredSize(400.dp, 1200.dp)) {
                    PulseApp(
                        modifier = Modifier.requiredSize(400.dp, 1200.dp),
                        controller = controller,
                        concertShareHost = host,
                    )
                }
            }
        }
        composeRule.waitForIdle()
    }

    private fun openQueueShare() {
        composeRule.onNodeWithTag(PulseTestTags.MINI_PLAYER).performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(PulseTestTags.PLAYER_QUEUE_BTN).performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(PulseTestTags.CONCERT_SHARE_BTN).performClick()
        composeRule.waitForIdle()
    }

    private fun awaitCondition(timeoutMs: Long = 3000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition() && System.currentTimeMillis() < deadline) {
            composeRule.mainClock.advanceTimeBy(50L)
            composeRule.waitForIdle()
            Thread.sleep(10L)
        }
        assertTrue("condition not met within ${timeoutMs}ms", condition())
    }

    @Test
    fun concertShareButtonCallsHostWithLiveQueueAndShowsHonestRefusal() {
        val tracks = listOf(testTrack("c1"), testTrack("c2"))
        val controller = InMemoryPlayerController(
            PlayerUiState(
                queue = tracks,
                active = tracks.first(),
                isPlaying = true,
                durationMs = 180_000L,
            ),
        )
        val calls = mutableListOf<List<Track>>()
        var reply: String? = null
        val host = ConcertShareHost { queue ->
            calls += queue
            reply
        }
        mount(controller, host)

        openQueueShare()
        awaitCondition { calls.size == 1 }
        assertEquals(listOf("c1", "c2"), calls.single().map { it.id })
        composeRule.onNodeWithText("CONCERT CODE READY — SHARE SHEET OPENS FROM THE OS")
            .assertDoesNotExist()

        reply = "THE ROOM IS FULL — CONCERT CODES CARRY 50 SONGS"
        composeRule.onNodeWithTag(PulseTestTags.CONCERT_SHARE_BTN).performClick()
        awaitCondition { calls.size == 2 }
        composeRule.onNodeWithText("THE ROOM IS FULL — CONCERT CODES CARRY 50 SONGS")
            .assertIsDisplayed()
    }

    @Test
    fun emptyQueueConcertShareShowsRefusalWithoutCallingHost() {
        val active = testTrack("c1")
        val controller = InMemoryPlayerController(
            PlayerUiState(
                queue = emptyList(),
                active = active,
                isPlaying = true,
                durationMs = 180_000L,
            ),
        )
        var hostCalls = 0
        val host = ConcertShareHost {
            hostCalls += 1
            null
        }
        mount(controller, host)

        openQueueShare()
        assertEquals(0, hostCalls)
        composeRule.onNodeWithText("NOTHING TO SHARE YET — QUEUE SOME SONGS")
            .assertIsDisplayed()
        composeRule.onNodeWithText("CONCERT CODE READY — SHARE SHEET OPENS FROM THE OS")
            .assertDoesNotExist()
    }
}
