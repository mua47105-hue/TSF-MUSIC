package com.tsf.music

import android.content.Context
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
import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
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

    private val app get() = RuntimeEnvironment.getApplication()

    // #172: seed persisted state and initialize the container BEFORE the
    // Activity is created; createAndroidComposeRule launches MainActivity
    // before any @Before method would run and previously raced container boot.
    private val bootRule = object : ExternalResource() {
        override fun before() {
            NetworkRuntime.resetForTests()
            NetworkRuntime.fetchImpl = FetchFn { _, _, _ -> FetchResponse(200, "{}") }
            TsfContainer.resetForTests()
            val prefs = app.getSharedPreferences("tsf.store.v1", Context.MODE_PRIVATE)
            prefs.edit().clear().commit()
            prefs.edit()
                .putString(OnboardingSpec.DONE_KEY, "1")
                .putString(WhatsNewSpec.SEEN_KEY, "1")
                .putString(WhatsNewSpec.DISMISSED_KEY, "1")
                .putString("${StoreTrustKV.PREFIX}onboardingDone", "true")
                .commit()
            listOf("appcontent.db", "mindbeat.db", "mindbeat.db-wal", "mindbeat.db-shm").forEach {
                File(app.filesDir, it).delete()
            }
            TsfContainer.init(app)
        }

        override fun after() {
            NetworkRuntime.fetchImpl = null
            NetworkRuntime.resetForTests()
            TsfContainer.resetForTests()
        }
    }

    private val compose = createAndroidComposeRule<MainActivity>()

    @get:Rule
    val chain: RuleChain = RuleChain.outerRule(bootRule).around(compose)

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
