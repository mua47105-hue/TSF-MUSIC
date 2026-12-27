package com.tsf.music

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.hasTestTag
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
 * #96 — shipped PULSE navigation entry points route to the real Stats /
 * Genre / Premium-audit surfaces and back returns to the PULSE shell.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w400dp-h1400dp-mdpi")
class PulseNavigationIntegrationTest {

    @get:Rule
    val compose = createComposeRule()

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

    private fun render() {
        compose.setContent { TsfApp(controllerOverride = TsfContainer.playerController()) }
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
    fun homeAvatarAndLibraryStatsOpenRealStatsAndBackReturnsToPulse() {
        render()
        compose.onNodeWithTag(PulseTestTags.HOME_AVATAR).performClick()
        compose.waitForIdle()
        awaitCondition {
            runCatching { compose.onNodeWithTag("stats-audit-box").assertExists() }.isSuccess
        }
        compose.onNodeWithTag("stats-audit-box").assertExists()
        compose.onNodeWithTag("app-nav").assertExists()
        compose.onNodeWithTag("stats-back").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("pulse-tab-bar").assertIsDisplayed()
        compose.onNodeWithTag("app-nav").assertDoesNotExist()

        // Library stats tile uses the same host Stats route.
        compose.onNodeWithTag("tab-library").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("library-list").performScrollToNode(hasTestTag("library-item-stats"))
        compose.onNodeWithTag("library-item-stats").performClick()
        compose.waitForIdle()
        awaitCondition {
            runCatching { compose.onNodeWithTag("stats-audit-box").assertExists() }.isSuccess
        }
        compose.onNodeWithTag("stats-audit-box").assertExists()
    }

    @Test
    fun libraryGenreMapOpensRealGenreExplorer() {
        render()
        compose.onNodeWithTag("tab-library").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(PulseTestTags.GENRE_MAP_BTN).performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("genre-map").assertExists()
        compose.onNodeWithTag("genre-back").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("pulse-tab-bar").assertIsDisplayed()
    }

    @Test
    fun premiumAuditCtaOpensRealStatsNotPlayer() {
        render()
        compose.onNodeWithTag("tab-library").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("library-list").performScrollToNode(hasTestTag(PulseTestTags.PREMIUM_BANNER))
        compose.onNodeWithTag(PulseTestTags.PREMIUM_BANNER).performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("premium-audit").performClick()
        compose.waitForIdle()
        awaitCondition {
            runCatching { compose.onNodeWithTag("stats-audit-box").assertExists() }.isSuccess
        }
        compose.onNodeWithTag("stats-audit-box").assertExists()
        assertTrue(
            "premium audit must not open the player overlay",
            runCatching { compose.onNodeWithTag("player-screen").assertExists() }.isFailure,
        )
    }
}
