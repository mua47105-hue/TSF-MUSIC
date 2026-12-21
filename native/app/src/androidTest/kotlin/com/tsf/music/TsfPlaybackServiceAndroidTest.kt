package com.tsf.music

import android.content.ComponentName
import android.content.Context
import androidx.lifecycle.Lifecycle
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.tsf.music.core.audio.PlaybackEngineGraph
import com.tsf.music.core.audio.PlaybackService
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * #37 on-device lock: the shipped app process starts the real
 * `PlaybackService` (MediaSessionService) and a real Media3
 * `MediaController` binds to its session. The service adopts the SAME
 * shared engine the app graph drives, so the media notification and
 * lock-screen transport reflect live playback.
 *
 * The service start is driven through the REAL foreground path
 * (MainActivity cold start, exactly like a user launch): a plain
 * `Service.startService` is only permitted while the app is in the
 * foreground, and an instrumentation process without a resumed activity
 * is background — the service would never start from the bare test
 * context.
 */
@RunWith(AndroidJUnit4::class)
class TsfPlaybackServiceAndroidTest {

    private val context: Context
        get() = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun playbackServiceRunsAndSharesTheAppEngine() {
        // Real user path: MainActivity cold start boots the container, the
        // audio graph, and the service (kept RESUMED so the foreground
        // startService is permitted).
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.moveToState(Lifecycle.State.RESUMED)
            // The activity's onCreate installed the POST_NOTIFICATIONS
            // requester seam synchronously (#37).
            assertNotNull(
                "MainActivity must install the POST_NOTIFICATIONS requester",
                TsfContainer.postNotificationsRequester,
            )

            TsfContainer.init(context)
            val graph = TsfContainer.audioGraph()

            // The service is started by the graph/MainActivity and registers
            // itself with the shared engine graph.
            var service: PlaybackService? = null
            val deadline = System.currentTimeMillis() + 15_000
            while (service == null && System.currentTimeMillis() < deadline) {
                service = PlaybackEngineGraph.service
                if (service == null) Thread.sleep(200)
            }
            assertNotNull("PlaybackService must be running in the app process", service)
            assertSame(
                "the service must adopt the app graph's shared engine",
                graph.engine,
                PlaybackEngineGraph.engine,
            )
        }
    }

    @Test
    fun mediaControllerBindsToTheServiceSession() {
        TsfContainer.init(context)
        TsfContainer.audioGraph()

        // Real Media3 session controller binding (the same path
        // MainActivity uses).
        val token = SessionToken(context, ComponentName(context, PlaybackService::class.java))
        val future = MediaController.Builder(context, token).buildAsync()
        val controller = future.get(20, TimeUnit.SECONDS)
        try {
            assertTrue("MediaController must be connected to the session", controller.isConnected)
            assertEquals(0, controller.mediaItemCount)
        } finally {
            controller.release()
        }
    }

    @Test
    fun serviceTeardownKeepsEngineAndGraphAliveForTheApp() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.moveToState(Lifecycle.State.RESUMED)
            TsfContainer.init(context)
            val graph = TsfContainer.audioGraph()
            var service: PlaybackService? = null
            val deadline = System.currentTimeMillis() + 15_000
            while (service == null && System.currentTimeMillis() < deadline) {
                service = PlaybackEngineGraph.service
                if (service == null) Thread.sleep(200)
            }
            assertNotNull("service must be running before teardown", service)
            service!!.onDestroy()
            // The app graph keeps the shared engine after the service dies.
            assertSame(graph.engine, PlaybackEngineGraph.engine)
        }
    }
}
