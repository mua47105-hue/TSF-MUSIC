package com.tsf.music

import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import com.tsf.music.core.audio.Media3EngineEvents
import com.tsf.music.core.audio.Media3PlaybackEngine
import com.tsf.music.core.audio.PlaybackEngineGraph
import com.tsf.music.core.audio.RepeatMode
import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * #155/#163: behavior of the real dual-deck Media3PlaybackEngine around
 * crossfade handoff, repeat-one, and pausing mid-fade.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TsfCrossfadeEngineBehaviorTest {
    private val app get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        PlaybackEngineGraph.resetForTests()
    }

    @After
    fun tearDown() {
        PlaybackEngineGraph.resetForTests()
    }

    private fun track(id: String) = Track(
        id = id,
        title = "Track $id",
        artist = "Artist $id",
        artwork = "",
        duration = 30.0,
        source = TrackSource.SAAVN,
        album = "Album $id",
        streamUrl = "https://example.test/audio/$id.m4a",
    )

    private fun engineField(engine: Media3PlaybackEngine, name: String): Any {
        val field = Media3PlaybackEngine::class.java.getDeclaredField(name)
        field.isAccessible = true
        return field.get(engine)!!
    }

    private fun fadeActive(engine: Media3PlaybackEngine): Boolean =
        engineField(engine, "fadeActive") as Boolean

    private fun recordingEvents(onActive: (String?) -> Unit) = object : Media3EngineEvents {
        override fun onPlaybackError(error: PlaybackException) = Unit
        override fun onQueueEnded() = Unit
        override fun onActiveTrackChanged(track: Track?) = onActive(track?.id)
        override fun onProgress(positionMs: Long, durationMs: Long) = Unit
    }

    @Test
    fun repeatOneCrossfadeNeverLoadsOrActivatesTheNextQueueRow() {
        val engine = PlaybackEngineGraph.acquireEngine(app)
        val changed = ArrayList<String?>()
        PlaybackEngineGraph.addHandler(recordingEvents { changed.add(it) })
        runBlocking {
            engine.setQueue(listOf(track("a"), track("b")), 0)
            engine.setRepeatMode(RepeatMode.TRACK)
        }

        engine.advanceCrossfade(29_000L, 30_000L, 4)

        assertEquals("a", engine.state.value.activeId)
        assertEquals(0, engine.state.value.activeIndex)
        assertFalse("repeat-one must not arm a crossfade fade", fadeActive(engine))
        assertTrue("repeat-one must not emit an active-track change for b", changed.none { it == "b" })
    }

    @Test
    fun switchingToRepeatOneMidFadeDisarmsTheArmedNextRowHandoff() {
        val engine = PlaybackEngineGraph.acquireEngine(app)
        val changed = ArrayList<String?>()
        PlaybackEngineGraph.addHandler(recordingEvents { changed.add(it) })
        runBlocking {
            engine.setQueue(listOf(track("a"), track("b")), 0)
            engine.setRepeatMode(RepeatMode.OFF)
        }
        engine.advanceCrossfade(28_000L, 30_000L, 4)
        assertTrue("fade must be armed before repeat-one is selected", fadeActive(engine))

        runBlocking { engine.setRepeatMode(RepeatMode.TRACK) }
        assertFalse("switching to repeat-one must disarm the fade", fadeActive(engine))

        engine.advanceCrossfade(29_500L, 30_000L, 4)
        assertEquals("a", engine.state.value.activeId)
        assertEquals(0, engine.state.value.activeIndex)
        assertTrue("a disarmed fade must not emit an active-track change for b", changed.none { it == "b" })
    }

    @Test
    fun pauseDuringInFlightCrossfadeSilencesSecondaryAndResumesActiveCleanly() {
        val engine = PlaybackEngineGraph.acquireEngine(app)
        runBlocking { engine.setQueue(listOf(track("a"), track("b")), 0) }
        val secondary = engineField(engine, "playerB") as Player
        engine.advanceCrossfade(28_000L, 30_000L, 4)
        assertTrue("fade must be in flight before pause", fadeActive(engine))

        runBlocking { engine.pause() }

        assertFalse("pause must reset the fade", fadeActive(engine))
        assertFalse("secondary deck must not remain playWhenReady while paused", secondary.playWhenReady)
        assertEquals("secondary deck volume must be zero while paused", 0f, secondary.volume, 0f)
        assertEquals("a", engine.state.value.activeId)
        assertFalse(engine.state.value.isPlaying)

        runBlocking { engine.play() }
        assertEquals("play must resume the active track, not a phantom handoff", "a", engine.state.value.activeId)
        assertEquals(0, engine.state.value.activeIndex)
    }
}
