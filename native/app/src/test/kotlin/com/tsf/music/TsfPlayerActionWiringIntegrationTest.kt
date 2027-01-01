package com.tsf.music

import android.content.Context
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import com.tsf.music.core.model.EventType
import com.tsf.music.core.model.SourceSurface
import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import com.tsf.music.core.network.FetchFn
import com.tsf.music.core.network.FetchResponse
import com.tsf.music.core.network.NetworkRuntime
import com.tsf.music.core.network.clearLrclibCachesForTests
import com.tsf.music.feature.core.OnboardingSpec
import com.tsf.music.feature.core.PlayerController
import com.tsf.music.feature.core.PlayerUiState
import com.tsf.music.feature.core.PulseTestTags
import com.tsf.music.feature.core.WhatsNewSpec
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * #57 shipped-wiring lock: the real `TsfApp` -> `PulseApp` -> `PlayerScreen`
 * path reports SingAlong card visibility to MINDBEAT and exposes the
 * "Not for me" track action over the real facade/ledger.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w400dp-h1600dp-mdpi")
class TsfPlayerActionWiringIntegrationTest {

    @get:Rule
    val compose = createComposeRule()

    private val fetchedLyrics = AtomicInteger(0)

    @Before
    fun setUp() {
        NetworkRuntime.resetForTests()
        clearLrclibCachesForTests()
        TsfContainer.resetForTests()
        fetchedLyrics.set(0)
        clearAppState()
    }

    @After
    fun tearDown() {
        NetworkRuntime.fetchImpl = null
        NetworkRuntime.resetForTests()
        clearLrclibCachesForTests()
        TsfContainer.resetForTests()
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

    private fun installLyricsStub() {
        NetworkRuntime.fetchImpl = FetchFn { url, _, _ ->
            if (url.contains("lrclib.net")) {
                fetchedLyrics.incrementAndGet()
                FetchResponse(
                    200,
                    """[{"trackName":"Kesariya","artistName":"Arijit Singh","plainLyrics":"plain","syncedLyrics":"[00:01.00]first line\n[00:02.00]second line"}]""",
                )
            } else {
                FetchResponse(200, "{}")
            }
        }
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

    private class RecordingController(initial: PlayerUiState) : PlayerController {
        private val mutable = MutableStateFlow(initial)
        override val state: StateFlow<PlayerUiState> = mutable
        override fun playQueue(tracks: List<Track>, startIndex: Int) = Unit
        override fun togglePlay() = Unit
        override fun next() = Unit
        override fun prev() = Unit
        override fun seekTo(positionMs: Long) = Unit
        override fun toggleLike(track: Track) = Unit
        override fun toggleShuffle() = Unit
        override fun cycleRepeat() = Unit
        override fun removeFromQueue(trackId: String) = Unit
        override fun setSmartShuffle(enabled: Boolean) = Unit
        override fun setAutoplay(enabled: Boolean) = Unit
        override fun setSmartVolume(enabled: Boolean) = Unit
        override fun armSleepTimer(minutes: Int?) = Unit
        override fun armFocus(minutes: Int) = Unit
        override fun cancelFocus() = Unit
        override fun skipFocusPhase() = Unit
        override fun setPlaybackRate(rate: Double) = Unit
        override fun setCrossfadeSeconds(seconds: Int) = Unit
    }

    private fun track(duration: Double = 210.0) = Track(
        id = "player-action-track",
        title = "Kesariya",
        artist = "Arijit Singh",
        artwork = "",
        duration = duration,
        source = TrackSource.SAAVN,
    )

    private fun mountPlayer(track: Track): TsfContainer.Runtime {
        val app = RuntimeEnvironment.getApplication()
        val runtime = TsfContainer.init(app)
        markOverlaysDone(runtime)
        installLyricsStub()
        val fake = RecordingController(
            PlayerUiState(
                queue = listOf(track),
                active = track,
                isPlaying = true,
                positionMs = 1200L,
                durationMs = (track.duration * 1000.0).toLong(),
            ),
        )
        compose.setContent { TsfApp(controllerOverride = fake) }
        awaitCondition {
            runCatching { compose.onNodeWithTag("mini-player").assertExists() }.isSuccess &&
                fetchedLyrics.get() >= 1
        }
        compose.onNodeWithTag("mini-player").performClick()
        awaitCondition {
            runCatching { compose.onNodeWithTag("player-content").assertExists() }.isSuccess
        }
        return runtime
    }

    @Test
    fun shippedPlayerHidesSurpriseMeWhileKillSwitchIsOn() {
        val app = RuntimeEnvironment.getApplication()
        val runtime = TsfContainer.init(app)
        markOverlaysDone(runtime)
        installLyricsStub()
        runBlocking { runtime.mindbeat.mindbeat.setDisabled(true) }
        val track = track()
        val fake = RecordingController(
            PlayerUiState(
                queue = listOf(track),
                active = track,
                isPlaying = true,
                positionMs = 1200L,
                durationMs = (track.duration * 1000.0).toLong(),
            ),
        )
        compose.setContent { TsfApp(controllerOverride = fake) }
        awaitCondition {
            runCatching { compose.onNodeWithTag("mini-player").assertExists() }.isSuccess
        }
        compose.onNodeWithTag("mini-player").performClick()
        awaitCondition {
            runCatching { compose.onNodeWithTag("player-content").assertExists() }.isSuccess
        }
        compose.onNodeWithTag(PulseTestTags.PLAYER_QUEUE_BTN).performClick()
        awaitCondition {
            runCatching { compose.onNodeWithTag("queue-sheet").assertExists() }.isSuccess
        }
        compose.onNodeWithTag(PulseTestTags.SURPRISE_ME_BTN).assertDoesNotExist()
    }

    @Test
    fun shippedPlayerNotForMeActionRecordsEventMutesTrackAndRebuildsProfile() {
        val track = track()
        val runtime = mountPlayer(track)

        compose.onNodeWithTag("player-content")
            .performScrollToNode(hasTestTag("player-not-for-me"))
        compose.onNodeWithTag("player-not-for-me").performClick()

        awaitCondition {
            val events = runBlocking { runtime.mindbeat.ledgerStore.getEvents() }
            events.any { it.type == EventType.NOT_FOR_ME && it.trackId == track.id } &&
                runtime.mindbeat.mindbeat.profile.corrections.mutedTracks.contains(track.id)
        }
        val events = runBlocking { runtime.mindbeat.ledgerStore.getEvents() }
        assertEquals(
            1,
            events.count { it.type == EventType.NOT_FOR_ME && it.trackId == track.id },
        )
        assertTrue(runtime.mindbeat.mindbeat.profile.corrections.mutedTracks.contains(track.id))
    }

    @Test
    fun shippedPlayerSingAlongCardMountFoldDwellAndUnmountClosesWindow() {
        val track = track(duration = 1.0)
        val runtime = mountPlayer(track)
        val mindbeat = runtime.mindbeat.mindbeat
        runBlocking { mindbeat.trackStarted(track, SourceSurface.USER_QUEUE) }

        awaitCondition {
            runCatching { compose.onNodeWithTag("singalong-scroll").assertExists() }.isSuccess
        }
        // Keep the card mounted past the 50% dwell floor of the 1 s track.
        Thread.sleep(800L)
        runBlocking {
            mindbeat.heartbeat(1000.0)
            mindbeat.trackFinished(userInitiated = false, cause = "end")
        }
        compose.waitForIdle()
        val dwell = runBlocking { runtime.mindbeat.ledgerStore.getEvents() }
            .filter { it.type == EventType.SINGALONG_DWELL && it.trackId == track.id }
        assertEquals("mounted SingAlong card must fold exactly one dwell event", 1, dwell.size)

        compose.onNodeWithTag(PulseTestTags.PLAYER_DISMISS).performClick()
        awaitCondition {
            runCatching { compose.onNodeWithTag("player-content").assertDoesNotExist() }.isSuccess
        }
    }
}
