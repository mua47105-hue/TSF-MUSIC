package com.tsf.music

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import androidx.lifecycle.Lifecycle
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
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
 *
 * Threading: MediaController accessors (isConnected/mediaItemCount/release)
 * and Service lifecycle callbacks enforce the MAIN thread — the JUnit test
 * method runs on the instrumentation thread — so every controller touch
 * and the service teardown go through `runOnMainSync` (the same thread
 * Media3's session service uses for its callbacks).
 */
@RunWith(AndroidJUnit4::class)
class TsfPlaybackServiceAndroidTest {

    private val context: Context
        get() = ApplicationProvider.getApplicationContext<Context>()

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    private fun awaitService(timeoutMillis: Long = 15_000): PlaybackService {
        var service: PlaybackService? = null
        val deadline = System.currentTimeMillis() + timeoutMillis
        while (service == null && System.currentTimeMillis() < deadline) {
            service = PlaybackEngineGraph.service
            if (service == null) Thread.sleep(200)
        }
        assertNotNull("PlaybackService must be running in the app process", service)
        return service!!
    }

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
            awaitService()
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
        // MainActivity uses): built off-thread via the future, then every
        // controller access happens on the MAIN thread (Media3 contract).
        // The controller's binding itself brings the MediaSessionService up
        // (bindService creates it) even when the plain startService from the
        // bare instrumentation context is refused (no foreground activity).
        val token = SessionToken(context, ComponentName(context, PlaybackService::class.java))
        val future = MediaController.Builder(context, token).buildAsync()
        val controller = future.get(20, TimeUnit.SECONDS)
        try {
            instrumentation.runOnMainSync {
                assertTrue("MediaController must be connected to the session", controller.isConnected)
            }
            instrumentation.runOnMainSync {
                assertEquals(0, controller.mediaItemCount)
            }
        } finally {
            instrumentation.runOnMainSync { controller.release() }
        }
    }

    @Test
    fun serviceTeardownKeepsEngineAndGraphAliveForTheApp() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.moveToState(Lifecycle.State.RESUMED)
            TsfContainer.init(context)
            val graph = TsfContainer.audioGraph()
            val service = awaitService()
            assertSame(graph.engine, PlaybackEngineGraph.engine)

            // Release the activity's controller binding first (a bound
            // service survives stopService), then stop the service through
            // the REAL system path: the system delivers onDestroy on the
            // MAIN thread (MediaSessionService's lifecycle dispatcher
            // enforces it — calling onDestroy directly from the
            // instrumentation thread is illegal).
            scenario.moveToState(Lifecycle.State.DESTROYED)
            context.stopService(Intent(context, PlaybackService::class.java))

            // The service unregisters itself from the shared graph…
            var gone: PlaybackService? = PlaybackEngineGraph.service
            val deadline = System.currentTimeMillis() + 15_000
            while (gone != null && System.currentTimeMillis() < deadline) {
                Thread.sleep(200)
                gone = PlaybackEngineGraph.service
            }
            assertEquals("service must unregister from the engine graph", null, gone)

            // …but the app graph keeps the shared engine after the service
            // dies — the app-side graph mirror stays the engine's owner.
            assertSame(graph.engine, PlaybackEngineGraph.engine)
        }
    }
}
