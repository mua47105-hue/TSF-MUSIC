package com.tsf.music

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.tsf.music.core.network.FetchFn
import com.tsf.music.core.network.FetchResponse
import com.tsf.music.core.network.NetworkRuntime
import com.tsf.music.feature.core.OnboardingSpec
import com.tsf.music.feature.core.PulseTestTags
import com.tsf.music.feature.core.WhatsNewSpec
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * System-back routing parity: the hardware/gesture BACK key on the routed
 * screens (Stats / Genre / …) must return to the PULSE shell exactly like
 * the on-screen back controls. Before the TsfApp-level BackHandler the
 * default back handling FINISHED the activity — the system back key exited
 * the app from a secondary screen (E2E 06-tour `pressKey: Back` failure).
 *
 * The test drives the REAL dispatch path modern Android uses for the back
 * key: `MainActivity`'s [androidx.activity.OnBackPressedDispatcher] (the
 * exact channel Compose BackHandler and predictive-back register on).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w400dp-h1400dp-mdpi")
class TsfSystemBackRoutingTest {

    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    private val app get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        TsfContainer.resetForTests()
        NetworkRuntime.fetchImpl = FetchFn { _, _, _ -> FetchResponse(200, "{}") }
        val runtime = TsfContainer.init(app)
        runtime.store.putRaw(OnboardingSpec.DONE_KEY, "1")
        runtime.store.putRaw(WhatsNewSpec.SEEN_KEY, "1")
        runtime.store.putRaw(WhatsNewSpec.DISMISSED_KEY, "1")
        runtime.store.putRaw("${StoreTrustKV.PREFIX}onboardingDone", "true")
    }

    @After
    fun tearDown() {
        TsfContainer.resetForTests()
    }

    private fun pressSystemBack() {
        compose.runOnUiThread {
            compose.activity.onBackPressedDispatcher.onBackPressed()
        }
        compose.waitForIdle()
    }

    private fun awaitCondition(timeoutMs: Long = 15_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition() && System.currentTimeMillis() < deadline) {
            compose.mainClock.advanceTimeBy(100L)
            compose.waitForIdle()
            Thread.sleep(10L)
        }
        assertTrue("condition not met within ${timeoutMs}ms", condition())
    }

    @Test
    fun systemBackFromStatsReturnsToThePulseShellNotExit() {
        awaitCondition {
            runCatching { compose.onNodeWithTag("pulse-tab-bar").assertExists() }.isSuccess
        }
        // Route to Stats via the real Home avatar shortcut.
        compose.onNodeWithTag(PulseTestTags.HOME_AVATAR).performClick()
        compose.waitForIdle()
        awaitCondition {
            runCatching { compose.onNodeWithTag("stats-audit-box").assertExists() }.isSuccess
        }
        compose.onNodeWithTag("stats-audit-box").assertExists()

        // System BACK: routed back to the shell — the activity must survive.
        pressSystemBack()
        compose.onNodeWithTag("pulse-tab-bar").assertIsDisplayed()
        compose.onNodeWithTag("app-nav").assertDoesNotExist()
        assertTrue("activity must not finish on system back from Stats", !compose.activity.isFinishing)
    }

    @Test
    fun systemBackFromGenreExplorerReturnsToThePulseShellNotExit() {
        awaitCondition {
            runCatching { compose.onNodeWithTag("pulse-tab-bar").assertExists() }.isSuccess
        }
        compose.onNodeWithTag("tab-library").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(PulseTestTags.GENRE_MAP_BTN).performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("genre-map").assertExists()

        pressSystemBack()
        compose.onNodeWithTag("pulse-tab-bar").assertIsDisplayed()
        assertTrue(
            "activity must not finish on system back from Genre Explorer",
            !compose.activity.isFinishing,
        )
    }
}
