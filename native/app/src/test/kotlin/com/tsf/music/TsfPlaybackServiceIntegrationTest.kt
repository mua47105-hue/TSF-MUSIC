package com.tsf.music

import android.content.ComponentName
import android.content.Intent
import android.os.Looper
import com.tsf.music.core.audio.PlaybackEngineGraph
import com.tsf.music.core.audio.PlaybackService
import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/**
 * #37 integration lock: the shipped app process starts the real
 * `PlaybackService` (MediaSessionService), which adopts the SAME shared
 * engine the in-app playback graph drives — so the service MediaSession,
 * foreground media notification and lock-screen controls observe real
 * playback, and app foreground/background transitions reach the service.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TsfPlaybackServiceIntegrationTest {

    private val app get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        TsfContainer.resetForTests()
        TsfContainer.init(app)
    }

    @After
    fun tearDown() {
        TsfContainer.resetForTests()
    }

    private fun localTrack(id: String) = Track(
        id = id,
        title = "Track $id",
        artist = "Artist $id",
        artwork = "",
        duration = 30.0,
        source = TrackSource.SAAVN,
        album = "Album $id",
        streamUrl = "https://example.test/audio/$id.m4a",
    )

    private fun privateField(target: Any, name: String): Any {
        val field = target.javaClass.getDeclaredField(name)
        field.isAccessible = true
        return field.get(target)!!
    }

    private fun awaitMain(timeoutMs: Long = 5_000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition() && System.currentTimeMillis() < deadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10L)
        }
        assertTrue("condition not met within ${timeoutMs}ms", condition())
    }

    @Test
    fun serviceStartsAndAdoptsTheSharedEngineWithMediaSessionAndEventHub() {
        // The shipped app graph creates the process-shared engine first.
        val graph = TsfContainer.audioGraph()
        val appEngine = graph.engine
        assertNotNull(PlaybackEngineGraph.engine)
        assertSame(appEngine, PlaybackEngineGraph.engine)
        // The graph registers its event handlers through the hub; the
        // engine's events slot stays the hub itself (never overwritten).
        assertSame(PlaybackEngineGraph.hub, appEngine.events)
        assertTrue((PlaybackEngineGraph.hub?.size() ?: 0) >= 1)

        // Building the graph ensures the real service is running (#81: a
        // plain startService, never a startForegroundService — an idle
        // player never discharges the FGS start timeout Media3 arms).
        val started = Shadows.shadowOf(app).nextStartedService
        assertNotNull(started)
        assertEquals(ComponentName(app, PlaybackService::class.java), started.component)
        assertIdleLaunchStartsTheServicePlainly()

        // Starting the real service adopts the SAME engine (no second
        // ExoPlayer stack) and installs the service-side logic handlers.
        val sharedStack = PlaybackEngineGraph.volumeStack
        assertNotNull("app graph must create the shared volume stack", sharedStack)
        val service = Robolectric.buildService(PlaybackService::class.java).create().get()
        assertSame("service must adopt the app graph's shared engine", appEngine, PlaybackEngineGraph.engine)
        assertSame("service must adopt the app graph's shared volume stack", sharedStack, PlaybackEngineGraph.volumeStack)
        assertSame(service, PlaybackEngineGraph.service)
        assertTrue(
            "service logic handlers must join the shared event hub",
            (PlaybackEngineGraph.hub?.size() ?: 0) >= 2,
        )
        service.onDestroy()
    }

    @Test
    fun serviceFirstCreationAlsoConvergesOnOneEngineForTheAppGraph() {
        // Service started before the app graph builds: the service creates
        // the shared engine and the app graph adopts the same instance.
        val service = Robolectric.buildService(PlaybackService::class.java).create().get()
        val serviceEngine = PlaybackEngineGraph.engine
        assertNotNull(serviceEngine)

        val graph = TsfContainer.audioGraph()
        assertSame(serviceEngine, graph.engine)
        service.onDestroy()
    }

    @Test
    fun appForegroundAndBackgroundReachTheLiveService() {
        val service = Robolectric.buildService(PlaybackService::class.java).create().get()
        val graph = TsfContainer.audioGraph()
        graph.onAppState("active")
        assertEquals("active", service.currentAppState)
        graph.onAppState("background")
        assertEquals("background", service.currentAppState)
        service.onDestroy()
    }

    @Test
    fun mainActivityInstallsNotificationRequesterAndStartsTheServicePlainly() {
        Robolectric.buildActivity(MainActivity::class.java).setup().get()
        // POST_NOTIFICATIONS requester consumed by the controller platform
        // seam on API 33+ (#37); invoking it on the shadowed activity must
        // not throw.
        val requester = TsfContainer.postNotificationsRequester
        assertNotNull(requester)
        requester?.invoke()

        // The activity (and the audio graph) ensure the service is running.
        var sawPlaybackService = false
        while (true) {
            val next = Shadows.shadowOf(app).nextStartedService ?: break
            if (ComponentName(app, PlaybackService::class.java) == next.component) {
                sawPlaybackService = true
            }
        }
        assertTrue("PlaybackService must be started by MainActivity", sawPlaybackService)
        assertIdleLaunchStartsTheServicePlainly()
    }

    /**
     * #81 — the idle-launch service start must be a PLAIN `startService`:
     * `startForegroundService` arms the foreground-service start timeout
     * that Media3 only discharges when a notification must show, and an
     * idle player never shows one (FGS timeout ANR/crash). Robolectric's
     * started-service shadow does not distinguish foreground starts, so
     * the mechanism is locked at the source level: zero
     * `startForegroundService(...)` calls and a real
     * `app.startService(intent)` in the shipped app sources.
     */
    private fun assertIdleLaunchStartsTheServicePlainly() {
        val appDir = File(System.getProperty("tsf.app.dir") ?: error("tsf.app.dir not set"))
        val sources = appDir.resolve("src/main").walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .joinToString("\n") { it.readText() }
        assertEquals(
            "shipped app sources must contain zero startForegroundService calls (#81)",
            0,
            Regex("startForegroundService\\s*\\(").findAll(sources).count(),
        )
        assertTrue(
            "the service start must be a plain app.startService (#81)",
            sources.contains("app.startService(intent)"),
        )
    }

    /**
     * #37 — music-player task-removed policy: the service must NOT die when
     * the app task is removed. Media3's default `onTaskRemoved` calls
     * `pauseAllPlayersAndStopSelf()` (stops the session mid-song, releases
     * the session, and leaves the released-session zombie a quick relaunch
     * binds to — the exact API-36 emulator failure). After `onTaskRemoved`
     * the service stays registered, its session stays live, and the shared
     * engine keeps serving the app graph.
     */
    @Test
    fun taskRemovalKeepsTheServiceSessionAndEngineAlive() {
        val graph = TsfContainer.audioGraph()
        val engine = graph.engine
        val service = Robolectric.buildService(PlaybackService::class.java).create().get()
        try {
            assertSame(service, PlaybackEngineGraph.service)

            // The user swipes the task away (any intent payload).
            service.onTaskRemoved(Intent("com.tsf.music.task_removed"))

            // No stopSelf, no pause: the service instance stays the live
            // engine-graph service, and the session is not released.
            val shadow = Shadows.shadowOf(service)
            assertFalse(
                "onTaskRemoved must not stop the service (music keeps playing)",
                shadow.isStoppedBySelf,
            )
            assertSame(
                "the service stays registered in the engine graph after task removal",
                service,
                PlaybackEngineGraph.service,
            )
            assertSame(
                "the shared engine stays owned by the service/app graph",
                engine,
                PlaybackEngineGraph.engine,
            )
            assertTrue(
                "the service's event-hub handlers stay installed",
                (PlaybackEngineGraph.hub?.size() ?: 0) >= 2,
            )
        } finally {
            service.onDestroy()
        }
    }

    @Test
    fun serviceSessionWrapsTheSharedEngineQueue() {
        val graph = TsfContainer.audioGraph()
        val service = Robolectric.buildService(PlaybackService::class.java).create().get()

        // The queue lives on the shared engine the app graph drives…
        val tracks = listOf(localTrack("a"), localTrack("b"), localTrack("c"))
        runBlocking {
            graph.engine.setQueue(tracks, 0)
            assertEquals("a", graph.engine.getActiveTrack()?.id)
        }

        // …and the service's MediaSession is live and bound to a player
        // facade over that same engine (lock-screen controls see this
        // transport). The session is only released when the service dies.
        val sessionField = PlaybackService::class.java.getDeclaredField("session")
        sessionField.isAccessible = true
        val session = sessionField.get(service) as androidx.media3.session.MediaSession
        assertNotNull(session)
        assertNotNull(session.player)
        assertEquals(3, session.player.mediaItemCount)

        service.onDestroy()
    }

    @Test
    fun serviceTeardownKeepsTheSharedEngineForTheAppGraph() {
        val graph = TsfContainer.audioGraph()
        val appEngine = graph.engine
        val service = Robolectric.buildService(PlaybackService::class.java).create().get()
        service.onDestroy()
        // The app graph still owns the engine after the service idles out.
        assertSame(appEngine, PlaybackEngineGraph.engine)
        assertNull("service instance cleared on destroy", PlaybackEngineGraph.service)
    }

    @Test
    fun appGraphAndServiceShareOneVolumeStackWithLiveCrossfadeAndSmartVolume() {
        // Service-first boot: the service creates the shared stack, then the
        // app graph must adopt exactly those instances instead of building a
        // second VolumeBus/SmartVolume/Crossfade stack over the same engine.
        val service = Robolectric.buildService(PlaybackService::class.java).create().get()
        val serviceEngine = PlaybackEngineGraph.engine!!
        val stack = requireNotNull(PlaybackEngineGraph.volumeStack)
        val logic = privateField(service, "logic")
        assertSame("service logic must use the shared volume bus", stack.bus, privateField(logic, "bus"))
        assertSame("service logic must use the shared smart volume", stack.smartVolume, privateField(logic, "smartVolume"))
        assertSame("service logic must use the shared crossfade", stack.crossfade, privateField(logic, "crossfade"))

        val graph = TsfContainer.audioGraph()
        assertSame(serviceEngine, graph.engine)
        assertSame("app graph must adopt the service's shared volume stack", stack, PlaybackEngineGraph.volumeStack)
        assertSame(stack.bus, graph.bus)

        // Live UI crossfade setting mutates the same CrossfadeEngine the
        // service tick reads (previously it mutated an unticked app copy).
        graph.player.setCrossfadeSeconds(7)
        awaitMain { stack.crossfade.seconds == 7 }
        assertEquals(7, stack.crossfade.seconds)

        // Live Smart Volume toggle reaches the shared controller both sides use.
        graph.player.setSmartVolume(false)
        awaitMain { !stack.smartVolume.isActive }
        assertFalse(stack.smartVolume.isActive)
        graph.player.setSmartVolume(true)
        awaitMain { stack.smartVolume.isActive }
        assertTrue(stack.smartVolume.isActive)

        // One bus: smart volume multiplier and crossfade fade compose into a
        // single written engine volume (D25).
        val multiplier = stack.smartVolume.applyForTrack(1.0)
        stack.crossfade.tick(68.0, 70.0)
        val fade = stack.crossfade.fadeFactor(68.0, 70.0)
        assertTrue("crossfade tick must produce a fading factor", fade < 1.0)
        assertEquals(multiplier * fade, stack.bus.lastWrittenVolume, 1e-9)
        service.onDestroy()
    }
}
