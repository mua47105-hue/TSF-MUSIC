package com.tsf.music.feature.core

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import com.tsf.music.core.designsystem.PulseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w400dp-h900dp-mdpi")
class OverlayComposeTest {
    @get:Rule
    val composeRule = createComposeRule()

    private fun awaitCondition(timeoutMs: Long = 15_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition() && System.currentTimeMillis() < deadline) {
            composeRule.mainClock.advanceTimeBy(100L)
            composeRule.waitForIdle()
            Thread.sleep(10L)
        }
        assertTrue("condition not met within ${timeoutMs}ms", condition())
    }

    @Test
    fun pulseAppMountsWhatsNewOnceViaStorageSeamAndCloseWritesDismissed() {
        val storage = MemoryOverlayStorage()
        composeRule.setContent {
            PulseTheme {
                Box(modifier = Modifier.requiredSize(400.dp, 900.dp)) {
                    PulseApp(
                        modifier = Modifier.fillMaxSize(),
                        overlayStorage = storage,
                        mindbeatReady = {},
                    )
                }
            }
        }
        awaitCondition {
            runCatching {
                composeRule.onNodeWithTag(PulseTestTags.WHATS_NEW_CONTINUE).assertExists()
            }.isSuccess
        }
        composeRule.onNodeWithTag(PulseTestTags.WHATS_NEW_CONTINUE).assertIsDisplayed()
        assertEquals("1", storage.get(WhatsNewSpec.SEEN_KEY))
        assertNull(storage.get(WhatsNewSpec.DISMISSED_KEY))

        composeRule.onNodeWithTag(PulseTestTags.WHATS_NEW_CONTINUE).performClick()
        awaitCondition { storage.get(WhatsNewSpec.DISMISSED_KEY) != null }
        awaitCondition {
            runCatching {
                composeRule.onNodeWithTag(PulseTestTags.WHATS_NEW_CONTINUE).assertDoesNotExist()
            }.isSuccess
        }
        assertNotNull(storage.get(WhatsNewSpec.DISMISSED_KEY))
        assertFalse(WhatsNewModel.shouldShow(storage))
    }

    @Test
    fun freshInstallDismissesWhatsNewThenCompletesOnboardingNameArtistsGenres() {
        val storage = MemoryOverlayStorage()
        val ledger = MemoryOverlayStorage()
        var doneResult: OnboardingModel.FinishResult? = null
        composeRule.setContent {
            PulseTheme {
                Box(modifier = Modifier.requiredSize(400.dp, 900.dp)) {
                    PulseOverlayHost(
                        storage = storage,
                        ledger = ledger,
                        ready = {},
                        sleep = {},
                        onOnboardingDone = { doneResult = it },
                    )
                }
            }
        }
        awaitCondition {
            runCatching {
                composeRule.onNodeWithTag(PulseTestTags.WHATS_NEW_CONTINUE).assertExists()
            }.isSuccess
        }
        composeRule.onNodeWithTag(PulseTestTags.WHATS_NEW_CONTINUE).assertIsDisplayed()

        composeRule.onNodeWithTag(PulseTestTags.WHATS_NEW_CONTINUE).performClick()
        awaitCondition { storage.get(WhatsNewSpec.DISMISSED_KEY) != null }
        awaitCondition {
            runCatching {
                composeRule.onNodeWithTag("onboarding-screen").assertExists()
            }.isSuccess
        }
        composeRule.onNodeWithTag(PulseTestTags.WHATS_NEW_CONTINUE).assertDoesNotExist()
        composeRule.onNodeWithTag("onboarding-screen").assertIsDisplayed()
        composeRule.onNodeWithTag(PulseTestTags.ONB_NAME_INPUT).assertIsDisplayed()
        composeRule.onNodeWithTag(PulseTestTags.ONB_CONTINUE).assertIsNotEnabled()

        composeRule.onNodeWithTag(PulseTestTags.ONB_NAME_INPUT).performTextInput("Meera")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(PulseTestTags.ONB_CONTINUE).assertIsEnabled()
        composeRule.onNodeWithTag(PulseTestTags.ONB_CONTINUE).performClick()
        composeRule.waitForIdle()

        assertTrue(composeRule.onAllNodesWithTag(PulseTestTags.ONB_ARTIST).fetchSemanticsNodes().size >= 12)
        composeRule.onNodeWithTag(PulseTestTags.ONB_CONTINUE).assertIsNotEnabled()
        composeRule.onNodeWithTag(PulseTestTags.ONB_SEARCH).performTextInput("arijit")
        composeRule.waitForIdle()
        assertEquals(1, composeRule.onAllNodesWithTag(PulseTestTags.ONB_ARTIST).fetchSemanticsNodes().size)
        composeRule.onNodeWithTag(PulseTestTags.ONB_SEARCH).performTextClearance()
        composeRule.waitForIdle()
        assertTrue(composeRule.onAllNodesWithTag(PulseTestTags.ONB_ARTIST).fetchSemanticsNodes().size >= 12)

        repeat(3) { index ->
            composeRule.onAllNodesWithTag(PulseTestTags.ONB_ARTIST)[index].performClick()
            composeRule.waitForIdle()
        }
        composeRule.onNodeWithTag(PulseTestTags.ONB_CONTINUE).assertIsEnabled()
        composeRule.onNodeWithTag(PulseTestTags.ONB_CONTINUE).performClick()
        composeRule.waitForIdle()

        assertTrue(composeRule.onAllNodesWithTag(PulseTestTags.ONB_GENRE).fetchSemanticsNodes().size >= 6)
        composeRule.onNodeWithTag(PulseTestTags.ONB_CONTINUE).assertIsNotEnabled()
        composeRule.onAllNodesWithTag(PulseTestTags.ONB_GENRE)[0].performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(PulseTestTags.ONB_CONTINUE).assertIsEnabled()
        composeRule.onNodeWithTag(PulseTestTags.ONB_CONTINUE).performClick()
        awaitCondition {
            runCatching {
                composeRule.onNodeWithTag("onboarding-screen").assertDoesNotExist()
            }.isSuccess
        }
        composeRule.waitForIdle()

        val result = doneResult
        assertNotNull(result)
        assertEquals("Meera", result!!.name)
        assertEquals(3, result.picked.size)
        assertEquals(listOf("bollywood"), result.genres)
        assertEquals("1", storage.get(OnboardingSpec.DONE_KEY))
        assertNull(storage.get(OnboardingSpec.PROGRESS_KEY))
        assertEquals("true", ledger.get(OnboardingSpec.DONE_KEY))
        assertTrue(storage.get(WhatsNewSpec.DISMISSED_KEY) != null)
    }

    @Test
    fun completedOnboardingSkipsOverlaysAndLeavesPulseShellInteractive() {
        val storage = MemoryOverlayStorage(
            mapOf(
                WhatsNewSpec.SEEN_KEY to "1",
                WhatsNewSpec.DISMISSED_KEY to "1700",
                OnboardingSpec.DONE_KEY to "1",
            ),
        )
        composeRule.setContent {
            PulseTheme {
                Box(modifier = Modifier.requiredSize(400.dp, 900.dp)) {
                    PulseApp(
                        modifier = Modifier.fillMaxSize(),
                        overlayStorage = storage,
                        mindbeatReady = {},
                    )
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(PulseTestTags.WHATS_NEW_CONTINUE).assertDoesNotExist()
        composeRule.onNodeWithTag("onboarding-screen").assertDoesNotExist()
        composeRule.onNodeWithTag("home-feed").assertExists()
        composeRule.onNodeWithTag("tab-search").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(PulseTestTags.SEARCH_INPUT).assertExists()
    }
}
