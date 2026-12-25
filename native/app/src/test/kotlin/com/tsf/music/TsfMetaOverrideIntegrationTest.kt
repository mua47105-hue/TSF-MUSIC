package com.tsf.music

import android.content.Context
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import com.tsf.music.core.database.MetaOverride
import com.tsf.music.core.database.MetaOverrides
import com.tsf.music.core.database.TsfStore
import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import com.tsf.music.core.model.recordingKey
import com.tsf.music.core.network.FetchFn
import com.tsf.music.core.network.FetchResponse
import com.tsf.music.core.network.NetworkRuntime
import com.tsf.music.core.network.clearLrclibCachesForTests
import com.tsf.music.feature.core.InMemoryPlayerController
import com.tsf.music.feature.core.OnboardingSpec
import com.tsf.music.feature.core.PlayerUiState
import com.tsf.music.feature.core.PulseTestTags
import com.tsf.music.feature.core.WhatsNewSpec
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * #118 E4/E10 app integration: persisted overrides load at boot, render in
 * Player header/artwork and TrackRow, and the editor saves/resets through the
 * real store while playback/queue state stays provider-native.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w400dp-h1600dp-mdpi")
class TsfMetaOverrideIntegrationTest {

    @get:Rule
    val compose = createComposeRule()

    @Before
    fun setUp() {
        NetworkRuntime.resetForTests()
        clearLrclibCachesForTests()
        TsfContainer.resetForTests()
        MetaOverrides.resetForTests()
        clearAppState()
        NetworkRuntime.fetchImpl = FetchFn { url, _, _ ->
            if (url.contains("lrclib.net")) FetchResponse(200, "[]") else FetchResponse(200, "{}")
        }
    }

    @After
    fun tearDown() {
        NetworkRuntime.fetchImpl = null
        NetworkRuntime.resetForTests()
        clearLrclibCachesForTests()
        TsfContainer.resetForTests()
        MetaOverrides.resetForTests()
        clearAppState()
    }

    private fun clearAppState() {
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("tsf.store.v1", Context.MODE_PRIVATE).edit().clear().commit()
        File(app.filesDir, "mindbeat.db").delete()
        File(app.filesDir, "mindbeat.db-wal").delete()
        File(app.filesDir, "mindbeat.db-shm").delete()
    }

    private fun markOverlaysDone(runtime: TsfContainer.Runtime) {
        runtime.store.putRaw(OnboardingSpec.DONE_KEY, "1")
        runtime.store.putRaw(WhatsNewSpec.SEEN_KEY, "1")
        runtime.store.putRaw(WhatsNewSpec.DISMISSED_KEY, "1")
        runtime.store.putRaw("${StoreTrustKV.PREFIX}onboardingDone", "true")
    }

    private fun awaitCondition(timeoutMs: Long = 15_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition() && System.currentTimeMillis() < deadline) {
            compose.mainClock.advanceTimeBy(100L)
            compose.waitForIdle()
            Thread.sleep(10L)
        }
        assertTrue("condition not met within ${timeoutMs}ms", condition())
        compose.waitForIdle()
    }

    private fun track() = Track(
        id = "meta-override-track",
        title = "Provider Title",
        artist = "Provider Artist",
        artwork = "https://provider.example/art.jpg",
        duration = 200.0,
        source = TrackSource.SAAVN,
        album = "Provider Album",
    )

    private fun controller(track: Track) = InMemoryPlayerController(
        PlayerUiState(
            queue = listOf(track),
            active = track,
            isPlaying = false,
            positionMs = 0L,
            durationMs = (track.duration * 1000.0).toLong(),
        ),
    )

    private fun mountPlayer(track: Track): InMemoryPlayerController {
        val controller = controller(track)
        compose.setContent { TsfApp(controllerOverride = controller) }
        awaitCondition {
            runCatching { compose.onNodeWithTag(PulseTestTags.MINI_PLAYER).assertExists() }.isSuccess
        }
        compose.onNodeWithTag(PulseTestTags.MINI_PLAYER).performClick()
        awaitCondition {
            runCatching { compose.onNodeWithTag("player-content").assertExists() }.isSuccess
        }
        return controller
    }

    @Test
    fun persistedOverridesLoadAtBootAndRenderInPlayerAndTrackRow() {
        val app = RuntimeEnvironment.getApplication()
        val track = track()
        val key = recordingKey(track)
        val seed = TsfStore(AndroidKeyValueStore(app))
        seed.saveMetaOverrides(
            mapOf(
                key to MetaOverride(
                    title = "Boot Corrected",
                    artist = "Boot Artist",
                    album = "Boot Album",
                    artwork = "https://local.example/boot.jpg",
                    updatedAt = 123_000L,
                ),
            ),
        )

        val runtime = TsfContainer.init(app)
        assertEquals("Boot Corrected", MetaOverrides.getSync()[key]?.title)
        markOverlaysDone(runtime)
        val playlist = runtime.store.createPlaylist("Override Crate", listOf(track))
        assertNotNull(playlist)
        val controller = mountPlayer(track)

        compose.onNodeWithText("BOOT CORRECTED").assertExists()
        compose.onNodeWithText("BOOT ARTIST · BOOT ALBUM").assertExists()
        // Playback state stays provider-native.
        assertEquals("Provider Title", controller.state.value.active?.title)
        assertEquals("Provider Artist", controller.state.value.active?.artist)

        compose.onNodeWithTag(PulseTestTags.PLAYER_DISMISS).performClick()
        awaitCondition {
            runCatching { compose.onNodeWithTag("tab-library").assertExists() }.isSuccess
        }
        compose.onNodeWithTag("tab-library").performClick()
        awaitCondition {
            runCatching { compose.onNodeWithTag("library-list").assertExists() }.isSuccess
        }
        compose.onNodeWithTag("library-list")
            .performScrollToNode(hasTestTag("library-item-${playlist.id}"))
        compose.onNodeWithTag("library-item-${playlist.id}").performClick()
        awaitCondition {
            runCatching { compose.onNodeWithTag(PulseTestTags.TRACK_ROW).assertExists() }.isSuccess
        }
        compose.onNodeWithText("BOOT CORRECTED").assertExists()
        compose.onNodeWithText("BOOT ARTIST").assertExists()
    }

    @Test
    fun editorSavesWhitelistedOverrideAndResetRestoresProviderMetadata() {
        val app = RuntimeEnvironment.getApplication()
        val track = track()
        val key = recordingKey(track)
        val runtime = TsfContainer.init(app)
        markOverlaysDone(runtime)
        val controller = mountPlayer(track)

        compose.onNodeWithTag("player-meta-edit").performClick()
        awaitCondition {
            runCatching { compose.onNodeWithTag("player-meta-editor").assertExists() }.isSuccess
        }
        compose.onNodeWithTag("player-meta-title").performTextClearance()
        compose.onNodeWithTag("player-meta-title").performTextInput("Edited Title")
        compose.onNodeWithTag("player-meta-save").performClick()

        awaitCondition {
            runtime.store.getMetaOverrides()[key]?.title == "Edited Title"
        }
        awaitCondition {
            runCatching { compose.onNodeWithText("EDITED TITLE").assertExists() }.isSuccess
        }
        val persisted = runtime.store.getMetaOverrides()[key]
        assertEquals("Provider Artist", persisted?.artist)
        assertEquals("Provider Album", persisted?.album)
        assertEquals("https://provider.example/art.jpg", persisted?.artwork)
        assertEquals("Provider Title", controller.state.value.active?.title)

        compose.onNodeWithTag("player-meta-edit").performClick()
        awaitCondition {
            runCatching { compose.onNodeWithTag("player-meta-editor").assertExists() }.isSuccess
        }
        compose.onNodeWithTag("player-meta-reset").performClick()
        awaitCondition {
            runtime.store.getMetaOverrides()[key] == null
        }
        awaitCondition {
            runCatching { compose.onNodeWithText("PROVIDER TITLE").assertExists() }.isSuccess
        }
        assertEquals("Provider Title", controller.state.value.active?.title)
    }
}
