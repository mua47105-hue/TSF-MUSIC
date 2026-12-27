package com.tsf.music

import android.os.Looper
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import com.tsf.music.core.network.FetchFn
import com.tsf.music.core.network.FetchResponse
import com.tsf.music.core.network.NetworkRuntime
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/**
 * Wave 7 (#17) render integration lock: the shipped `:app` shell mounts the
 * real `:feature:core` `PulseApp`, the real `:core:audio` controller adapter
 * from `TsfContainer`, and routes to every real `:feature:ai` screen.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TsfAppIntegrationTest {

    @get:Rule
    val compose = createComposeRule()

    @Before
    fun setUp() {
        NetworkRuntime.resetForTests()
        NetworkRuntime.fetchImpl = FetchFn { _, _, _ -> FetchResponse(200, "{}") }
    }

    @After
    fun tearDown() {
        NetworkRuntime.resetForTests()
    }

    private fun awaitCondition(timeoutMs: Long = 15_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition() && System.currentTimeMillis() < deadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            compose.mainClock.advanceTimeBy(100L)
            compose.waitForIdle()
            Thread.sleep(10L)
        }
        assertTrue("condition not met within ${timeoutMs}ms", condition())
    }

    @Test
    fun wiredShellMountsRealPulseAppAudioControllerAndAiScreens() {
        val app = RuntimeEnvironment.getApplication()
        TsfContainer.init(app)
        val controller = TsfContainer.playerController()
        assertTrue("app player must be the real audio adapter", controller is TsfPlayerController)
        assertNotNull(TsfContainer.audioGraph().audio)
        assertNotNull("Media3 engine events must be bridged", TsfContainer.audioGraph().engine.events)

        compose.setContent { TsfApp(controllerOverride = controller) }

        // Real :feature:core PULSE shell + Home feed + hidden A33 PO-token host.
        compose.onNodeWithTag("pulse-tab-bar").assertExists()
        compose.onNodeWithTag("home-feed").assertExists()
        compose.onNodeWithTag("yt-po-token-webview").assertExists()

        // F8 Wire tab inside PulseApp mounts the real :feature:ai MindbeatWireScreen.
        compose.onNodeWithTag("tab-wire").performClick()
        compose.onNodeWithTag("wire-send").assertExists()
        compose.onNodeWithTag("tab-home").performClick()
        compose.onNodeWithTag("home-feed").assertExists()

        // #90 — the legacy nav dock must not overlay the PULSE shell; PULSE
        // is the only navigation chrome on the shipped core screen.
        compose.onNodeWithTag("app-nav").assertDoesNotExist()
    }

    @Test
    fun legacyIntegrationScreensRemainReachableOutsidePulseShellWithDock() {
        val app = RuntimeEnvironment.getApplication()
        TsfContainer.init(app)
        val controller = TsfContainer.playerController()
        compose.setContent { TsfApp(controllerOverride = controller, initialScreen = TsfScreen.WIRE) }

        // Real :feature:ai Wire surface.
        compose.onNodeWithTag("app-nav-wire").performClick()
        compose.onNodeWithTag("wire-send").assertExists()

        // Real :feature:ai Stats surface.
        compose.onNodeWithTag("app-nav-stats").performClick()
        awaitCondition {
            runCatching { compose.onNodeWithTag("stats-audit-box").assertExists() }.isSuccess
        }
        compose.onNodeWithTag("stats-audit-box").assertExists()

        // Real :feature:ai Taste DNA surface.
        compose.onNodeWithTag("app-nav-taste").performClick()
        compose.onNodeWithTag("taste-back").assertExists()

        // Real :feature:ai Genre Explorer surface.
        compose.onNodeWithTag("app-nav-genre").performClick()
        compose.onNodeWithTag("genre-map").assertExists()

        // Real :feature:ai Premium surface.
        compose.onNodeWithTag("app-nav-premium").performClick()
        compose.onNodeWithTag("premium-back").assertExists()

        // Back to the real core UI, where the legacy dock disappears again.
        compose.onNodeWithTag("app-nav-core").performClick()
        compose.onNodeWithTag("pulse-tab-bar").assertExists()
        compose.onNodeWithTag("app-nav").assertDoesNotExist()
    }

    @Test
    fun playerAdapterProjectsRealAudioGraphState() {
        val app = RuntimeEnvironment.getApplication()
        TsfContainer.init(app)
        val graph = TsfContainer.audioGraph()
        assertTrue(graph.player is TsfPlayerController)
        val state = graph.player.state.value
        assertEquals(true, state.autoplay)
        assertEquals(1.0, state.playbackRate, 0.0001)
        assertTrue(state.queue.isEmpty())
        assertNotNull("engine event bridge must be wired for queue/progress sync", graph.engine.events)
    }

    @Test
    fun playerAdapterPersistsAudioSettingsThroughRealStore() {
        val app = RuntimeEnvironment.getApplication()
        TsfContainer.init(app)
        val graph = TsfContainer.audioGraph()
        val controller = graph.player
        val store = TsfContainer.get().store
        try {
            controller.setSmartVolume(false)
            // #126: persistence is intentionally off Main, so the store lands
            // asynchronously while the live controller state updates at once.
            awaitCondition { !store.getSmartVolume() }
            assertEquals(false, store.getSmartVolume())
            controller.setCrossfadeSeconds(4)
            awaitCondition { store.getCrossfadeSeconds() == 4 }
            assertEquals(4, store.getCrossfadeSeconds())
            controller.setPlaybackRate(1.25)
            awaitCondition { kotlin.math.abs(store.getPlaybackRate() - 1.25) < 0.0001 }
            assertEquals(1.25, store.getPlaybackRate(), 0.0001)
        } finally {
            controller.setSmartVolume(true)
            controller.setCrossfadeSeconds(0)
            controller.setPlaybackRate(1.0)
            awaitCondition {
                store.getSmartVolume() &&
                    store.getCrossfadeSeconds() == 0 &&
                    kotlin.math.abs(store.getPlaybackRate() - 1.0) < 0.0001
            }
        }
    }
}
