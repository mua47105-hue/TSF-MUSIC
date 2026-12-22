package com.tsf.music

import android.content.Context
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import com.tsf.music.core.network.FetchFn
import com.tsf.music.core.network.FetchResponse
import com.tsf.music.core.network.NetworkRuntime
import com.tsf.music.feature.ai.ConcertSpec
import com.tsf.music.feature.ai.decodeConcert
import com.tsf.music.feature.core.InMemoryPlayerController
import com.tsf.music.feature.core.OnboardingSpec
import com.tsf.music.feature.core.PlayerUiState
import com.tsf.music.feature.core.PulseTestTags
import com.tsf.music.feature.core.WhatsNewSpec
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
 * P1 #65 shipped-wiring lock: clicking SHARE AS CONCERT in the real `TsfApp`
 * -> `PulseApp` -> `TsfConcertShareHost` path encodes the live queue with the
 * real `:feature:ai` codec and launches the OS share chooser with the TS text.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w400dp-h1600dp-mdpi")
class TsfConcertShareIntegrationTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val track = Track(
        id = "concert-live-1",
        title = "Concert Live Song",
        artist = "Concert Live Artist",
        artwork = "",
        duration = 180.0,
        source = TrackSource.SAAVN,
        saavnId = "saavn-live-1",
    )

    @Before
    fun setUp() {
        NetworkRuntime.resetForTests()
        NetworkRuntime.fetchImpl = FetchFn { _, _, _ -> FetchResponse(200, "{}") }
        TsfContainer.resetForTests()
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("tsf.store.v1", Context.MODE_PRIVATE).edit().clear().commit()
        File(app.filesDir, "mindbeat.db").delete()
        File(app.filesDir, "mindbeat.db-wal").delete()
        File(app.filesDir, "mindbeat.db-shm").delete()
        val runtime = TsfContainer.init(app)
        runtime.store.putRaw(OnboardingSpec.DONE_KEY, "1")
        runtime.store.putRaw(WhatsNewSpec.SEEN_KEY, "1")
        runtime.store.putRaw(WhatsNewSpec.DISMISSED_KEY, "1")
        runtime.store.putRaw("${StoreTrustKV.PREFIX}onboardingDone", "true")
    }

    @After
    fun tearDown() {
        NetworkRuntime.resetForTests()
        TsfContainer.resetForTests()
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("tsf.store.v1", Context.MODE_PRIVATE).edit().clear().commit()
        File(app.filesDir, "mindbeat.db").delete()
        File(app.filesDir, "mindbeat.db-wal").delete()
        File(app.filesDir, "mindbeat.db-shm").delete()
    }

    private fun mountShell(queue: List<Track>, active: Track?) {
        val controller = InMemoryPlayerController(
            PlayerUiState(
                queue = queue,
                active = active,
                isPlaying = true,
                durationMs = 180_000L,
            ),
        )
        compose.setContent { TsfApp(controllerOverride = controller) }
        compose.waitForIdle()
        compose.onNodeWithTag(PulseTestTags.MINI_PLAYER).performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(PulseTestTags.PLAYER_QUEUE_BTN).performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(PulseTestTags.QUEUE_SHEET).assertExists()
        compose.onNodeWithTag(PulseTestTags.CONCERT_SHARE_BTN).performClick()
        compose.waitForIdle()
    }

    @Test
    fun shippedTsfAppSharesRealConcertCodeThroughOsChooser() {
        val before = System.currentTimeMillis()
        mountShell(listOf(track), track)
        val after = System.currentTimeMillis()

        val chooser = Shadows.shadowOf(compose.activity).nextStartedActivity
        assertNotNull("concert share must open the OS chooser", chooser)
        assertEquals(Intent.ACTION_CHOOSER, chooser!!.action)
        @Suppress("DEPRECATION")
        val send = chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
        assertNotNull("chooser must wrap an ACTION_SEND intent", send)
        assertEquals(Intent.ACTION_SEND, send!!.action)
        assertEquals("text/plain", send.type)
        val message = send.getStringExtra(Intent.EXTRA_TEXT)
        assertNotNull("share intent must carry the concert message", message)
        val prefix = "CONCERT CODE — start this queue together (±${ConcertSpec.CLOCK_DRIFT_MS}ms clock drift is real):\n\n"
        assertTrue("unexpected concert share message: $message", message!!.startsWith(prefix))
        val payload = decodeConcert(message.removePrefix(prefix))
        assertNotNull("shared code must decode through the shipped codec", payload)
        assertEquals(1, payload!!.tracks.size)
        assertEquals(track.id, payload.tracks.single().id)
        assertEquals(track.title, payload.tracks.single().title)
        assertEquals(
            ConcertSpec.SHARE_LEAD_IN_MS,
            payload.startAt - payload.at,
        )
        assertTrue("share timestamp should be current: ${payload.at}", payload.at in before..after)
    }

    @Test
    fun shippedTsfAppShowsHonestRefusalForEmptyQueueWithoutOpeningChooser() {
        mountShell(emptyList(), track)

        compose.onNodeWithText("NOTHING TO SHARE YET — QUEUE SOME SONGS").assertExists()
        compose.onNodeWithText("CONCERT CODE READY — SHARE SHEET OPENS FROM THE OS").assertDoesNotExist()
        assertNull(
            "empty queue must not launch a share sheet",
            Shadows.shadowOf(compose.activity).nextStartedActivity,
        )
    }
}
