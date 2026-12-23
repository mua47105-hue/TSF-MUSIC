package com.tsf.music

import android.content.Context
import android.os.Looper
import android.provider.Settings
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollToNode
import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import com.tsf.music.core.network.FetchFn
import com.tsf.music.core.network.FetchResponse
import com.tsf.music.core.network.NetworkRuntime
import com.tsf.music.core.network.resetSaavnMemosForTests
import com.tsf.music.feature.core.InMemoryPlayerController
import com.tsf.music.feature.core.OnboardingSpec
import com.tsf.music.feature.core.PulseTestTags
import com.tsf.music.feature.core.WhatsNewSpec
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
 * #109 / F16: the shipped app reads Android's Reduce Motion platform state
 * (animation scales zeroed by accessibility "Remove animations"), observes
 * setting changes live, and propagates the value from TsfApp into PulseApp ->
 * HomeScreen's Parallax/Aura freeze gates.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w400dp-h2400dp-mdpi")
class TsfReduceMotionIntegrationTest {

    @get:Rule
    val compose = createComposeRule()

    private val app get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        NetworkRuntime.resetForTests()
        NetworkRuntime.fetchImpl = FetchFn { _, _, _ -> FetchResponse(200, "{}") }
        resetSaavnMemosForTests()
        TsfContainer.resetForTests()
        setAnimatorScale("1")
        clearAppState()
    }

    @After
    fun tearDown() {
        NetworkRuntime.resetForTests()
        resetSaavnMemosForTests()
        TsfContainer.resetForTests()
        setAnimatorScale("1")
        clearAppState()
    }

    private fun clearAppState() {
        app.getSharedPreferences("tsf.store.v1", Context.MODE_PRIVATE).edit().clear().commit()
        File(app.filesDir, "mindbeat.db").delete()
        File(app.filesDir, "mindbeat.db-wal").delete()
        File(app.filesDir, "mindbeat.db-shm").delete()
    }

    private fun setAnimatorScale(value: String) {
        Settings.Global.putString(app.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, value)
        app.contentResolver.notifyChange(Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE), null)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    private fun markOverlaysDone(runtime: TsfContainer.Runtime) {
        runtime.store.putRaw(OnboardingSpec.DONE_KEY, "1")
        runtime.store.putRaw(WhatsNewSpec.SEEN_KEY, "1")
        runtime.store.putRaw(WhatsNewSpec.DISMISSED_KEY, "1")
        runtime.store.putRaw("${StoreTrustKV.PREFIX}onboardingDone", "true")
    }

    private fun awaitCompose(timeoutMs: Long = 12_000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition() && System.currentTimeMillis() < deadline) {
            compose.mainClock.advanceTimeBy(100L)
            compose.waitForIdle()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10L)
        }
        assertTrue("condition not met within ${timeoutMs}ms", condition())
    }

    private fun plainNodes(): Int =
        compose.onAllNodesWithTag(PulseTestTags.PARALLAX_PLAIN, useUnmergedTree = true)
            .fetchSemanticsNodes().size

    private fun frameNodes(): Int =
        compose.onAllNodesWithTag(PulseTestTags.PARALLAX_FRAME, useUnmergedTree = true)
            .fetchSemanticsNodes().size

    @Test
    fun platformReduceMotionFollowsAnimatorScale() {
        assertFalse(systemReduceMotionEnabled(app))
        setAnimatorScale("0")
        assertTrue(systemReduceMotionEnabled(app))

        setAnimatorScale("0.5")
        assertFalse(systemReduceMotionEnabled(app))
    }

    @Test
    fun shippedTsfAppPropagatesLivePlatformReduceMotionIntoHome() {
        val runtime = TsfContainer.init(app)
        markOverlaysDone(runtime)
        runtime.store.pushRecent(
            Track(
                id = "rm-1",
                title = "Motion Song",
                artist = "Noor Ali",
                artwork = "https://cdn.test/rm-1.jpg",
                duration = 210.0,
                source = TrackSource.SAAVN,
                album = "Motion Album",
            ),
        )
        setAnimatorScale("0")

        compose.setContent { TsfApp(controllerOverride = InMemoryPlayerController()) }
        awaitCompose {
            runCatching { compose.onNodeWithTag("home-feed").assertExists() }.isSuccess
        }
        compose.onNodeWithTag("home-feed").performScrollToNode(hasText("MOTION SONG"))
        compose.waitForIdle()
        awaitCompose { plainNodes() > 0 }
        assertTrue("reduce motion must render the frozen plain artwork", plainNodes() > 0)
        assertEquals("parallax frame must be disabled under reduce motion", 0, frameNodes())

        setAnimatorScale("1")
        awaitCompose { frameNodes() > 0 }
        assertTrue("live setting change must enable parallax again", frameNodes() > 0)
    }
}
