package com.tsf.music

import android.content.ComponentName
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.tsf.music.core.audio.PlaybackEngineGraph
import com.tsf.music.core.audio.PlaybackService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import android.content.Context
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import java.util.concurrent.TimeUnit

/**
 * #37 on-device lock: the shipped app process starts the real
 * `PlaybackService` (MediaSessionService) and a real Media3
 * `MediaController` binds to its session. The service adopts the SAME
 * shared engine the app graph drives, so the media notification and
 * lock-screen transport reflect live playback.
 */
@RunWith(AndroidJUnit4::class)
class TsfPlaybackServiceAndroidTest {

    private val context: Context
        get() = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun playbackServiceRunsAndSharesTheAppEngine() {
        // Boot the production graph exactly like the app does.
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
        TsfContainer.init(context)
        val graph = TsfContainer.audioGraph()
        val service = PlaybackEngineGraph.service ?: return
        service.onDestroy()
        // The app graph keeps the shared engine after the service dies.
        assertSame(graph.engine, PlaybackEngineGraph.engine)
    }
}
