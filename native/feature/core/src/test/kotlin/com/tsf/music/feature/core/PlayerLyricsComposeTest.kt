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
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** #119: honest lyrics miss/retry lifecycle and plain-only 3-line excerpt. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w400dp-h1800dp-mdpi")
class PlayerLyricsComposeTest {
    @get:Rule
    val composeRule = createComposeRule()

    private fun mount(
        track: Track,
        loader: suspend (Track) -> PlayerTrackLyrics,
    ) {
        val controller = InMemoryPlayerController(
            PlayerUiState(
                queue = listOf(track),
                active = track,
                isPlaying = true,
                positionMs = 1200L,
                durationMs = 180_000L,
            ),
        )
        composeRule.setContent {
            PulseTheme {
                Box(modifier = Modifier.requiredSize(400.dp, 1800.dp)) {
                    PulseApp(
                        controller = controller,
                        lyricsLoader = loader,
                        reduceMotion = true,
                    )
                }
            }
        }
        composeRule.onNodeWithTag(PulseTestTags.MINI_PLAYER).assertIsDisplayed().performClick()
        composeRule.waitForIdle()
    }

    @Test
    fun missingLyricsShowsHonestMissAndTapRetriesBothShapes() {
        val track = testTrack("lyrics-miss", title = "No Words Here")
        var calls = 0
        val loader: suspend (Track) -> PlayerTrackLyrics = {
            calls += 1
            if (calls == 1) {
                PlayerTrackLyrics()
            } else {
                PlayerTrackLyrics(
                    plainLyrics = "[00:01.00]First recovered line\n[00:02.00]Second recovered line\n[00:03.00]Third recovered line\n[00:04.00]Fourth hidden line",
                    syncedLrc = null,
                )
            }
        }
        mount(track, loader)
        composeRule.waitUntil(timeoutMillis = 5_000) { calls == 1 }
        composeRule.waitForIdle()

        composeRule.onNodeWithText(
            "The desk checked the catalog — nothing filed for this one (instrumental, obscure, or not yet indexed). Tap to retry.",
        ).assertIsDisplayed()
        composeRule.onNodeWithText(
            "NO LYRICS FILED · INSTRUMENTAL OR OFF-DESK — TAP TO RETRY",
        ).assertIsDisplayed()

        composeRule.onNodeWithTag(PulseTestTags.PLAYER_LYRICS_CARD).performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) { calls == 2 }
        composeRule.waitForIdle()

        assertEquals(2, calls)
        composeRule.onNodeWithText(
            "First recovered line\nSecond recovered line\nThird recovered line",
        ).assertIsDisplayed()
        composeRule.onNodeWithText("PLAIN LYRICS · ON DEVICE LOOKUP").assertIsDisplayed()
        composeRule.onNodeWithText(
            "NO LYRICS FILED · INSTRUMENTAL OR OFF-DESK — TAP TO RETRY",
        ).assertDoesNotExist()
        composeRule.onNodeWithText("Fourth hidden line", substring = true).assertDoesNotExist()
    }

    @Test
    fun plainOnlyLyricsShowLrcStrippedThreeLineExcerpt() {
        val track = testTrack("lyrics-plain", title = "Words On Paper")
        val loader: suspend (Track) -> PlayerTrackLyrics = {
            PlayerTrackLyrics(
                plainLyrics = "[00:01.00]Alpha line\n[ar:Ignored]\n\n[00:02.00]Beta line\n[00:03.00]Gamma line\n[00:04.00]Delta line",
                syncedLrc = null,
            )
        }
        mount(track, loader)
        composeRule.waitUntil(timeoutMillis = 5_000) {
            runCatching {
                composeRule.onNodeWithText("Alpha line\nBeta line\nGamma line").assertExists()
            }.isSuccess
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Alpha line\nBeta line\nGamma line").assertIsDisplayed()
        composeRule.onNodeWithText("PLAIN LYRICS · ON DEVICE LOOKUP").assertIsDisplayed()
        composeRule.onNodeWithText("Delta line", substring = true).assertDoesNotExist()
        composeRule.onNodeWithText("SING ALONG").assertDoesNotExist()
    }

    @Test
    fun excerptDerivationStripsStampsDropsStampOnlyAndCapsThreeLines() {
        assertEquals(
            "one\ntwo\nthree",
            lyricsExcerptFromPlain("[00:01.00]one\n[00:02.00] two \n[ar:meta]\n\n[00:03.00]three\n[00:04.00]four"),
        )
        assertNull(lyricsExcerptFromPlain("[00:01.00]\n[ar:only-meta]"))
        assertNull(lyricsExcerptFromPlain("   "))
        assertNull(lyricsExcerptFromPlain(null))
    }
}
