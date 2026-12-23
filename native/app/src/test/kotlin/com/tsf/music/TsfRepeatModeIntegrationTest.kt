package com.tsf.music

import com.tsf.music.core.audio.ControllerPlatform
import com.tsf.music.core.audio.CrossfadeEngine
import com.tsf.music.core.audio.EngineState
import com.tsf.music.core.audio.ImagePrewarmManager
import com.tsf.music.core.audio.KvPlaybackLibraryStore
import com.tsf.music.core.audio.MemoryDownloadIndex
import com.tsf.music.core.audio.MemoryRawKeyValueStore
import com.tsf.music.core.audio.NetworkPlaybackResolver
import com.tsf.music.core.audio.NullPlaybackMindbeat
import com.tsf.music.core.audio.PlayableBuilder
import com.tsf.music.core.audio.PlaybackController
import com.tsf.music.core.audio.PlaybackEngine
import com.tsf.music.core.audio.PlaybackRateController
import com.tsf.music.core.audio.PrewarmManager
import com.tsf.music.core.audio.QueuePersistenceDeps
import com.tsf.music.core.audio.QueueSaver
import com.tsf.music.core.audio.RepeatMode
import com.tsf.music.core.audio.SleepTimer
import com.tsf.music.core.audio.SmartVolumeController
import com.tsf.music.core.audio.VolumeBus
import com.tsf.music.core.model.Track
import com.tsf.music.feature.core.PlayerRepeatMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * #121 / F24: the shipped player controller forwards exactly one repeat step
 * per tap through the `:core:audio` engine (`OFF → QUEUE → TRACK → OFF`) and
 * publishes the full three-state mode instead of collapsing QUEUE into TRACK.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TsfRepeatModeIntegrationTest {

    @Test
    fun repeatCycleAdvancesOneEngineStepPerTapAndPublishesAllThreeModes() {
        val engine = RepeatRecordingEngine()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val kv = MemoryRawKeyValueStore()
        val library = KvPlaybackLibraryStore(kv)
        val resolver = NetworkPlaybackResolver(
            fetchSongById = { null },
            resolveSyncUrl = { null },
        )
        val prewarm = PrewarmManager()
        val imagePrewarm = ImagePrewarmManager()
        val builder = PlayableBuilder(resolver, prewarm, MemoryDownloadIndex())
        val deps = object : QueuePersistenceDeps {
            override suspend fun getRaw(key: String): String? = kv.getRaw(key)
            override suspend fun setRaw(key: String, value: String) = kv.setRaw(key, value)
            override fun now(): Long = 1_000_000L
        }
        val bus = VolumeBus()
        val smartVolume = SmartVolumeController(bus = bus)
        val crossfade = CrossfadeEngine(bus = bus)
        val rate = PlaybackRateController(store = kv)
        val audio = PlaybackController(
            engine = engine,
            builder = builder,
            prewarm = prewarm,
            imagePrewarm = imagePrewarm,
            library = library,
            mindbeat = NullPlaybackMindbeat,
            queueSaver = QueueSaver(deps, scope),
            queueDeps = deps,
            bus = bus,
            smartVolume = smartVolume,
            crossfade = crossfade,
            rate = rate,
            platform = ControllerPlatform(apiLevel = 34),
            scope = scope,
        )
        val focus = createShippedFocusMode(
            bus = bus,
            pause = {},
            play = {},
            hapticPulse = {},
            scope = scope,
        )
        val controller = TsfPlayerController(
            audio = audio,
            sleep = SleepTimer(bus = bus, pause = {}, scope = scope),
            focus = focus,
            smartVolume = smartVolume,
            crossfade = crossfade,
            rate = rate,
            library = library,
            scope = scope,
        )

        assertEquals(PlayerRepeatMode.OFF, controller.state.value.repeatMode)
        assertFalse(controller.state.value.repeatMode.active)
        assertFalse(controller.state.value.repeatOne)

        controller.cycleRepeat()
        assertEquals(PlayerRepeatMode.QUEUE, controller.state.value.repeatMode)
        assertTrue(controller.state.value.repeatMode.active)
        assertFalse("repeat-all must not show the repeat-one dot", controller.state.value.repeatOne)
        assertEquals(RepeatMode.QUEUE, engine.state.value.repeatMode)
        assertEquals(listOf(RepeatMode.QUEUE), engine.appliedRepeatModes)

        controller.cycleRepeat()
        assertEquals(PlayerRepeatMode.TRACK, controller.state.value.repeatMode)
        assertTrue(controller.state.value.repeatMode.active)
        assertTrue(controller.state.value.repeatOne)
        assertEquals(RepeatMode.TRACK, engine.state.value.repeatMode)
        assertEquals(listOf(RepeatMode.QUEUE, RepeatMode.TRACK), engine.appliedRepeatModes)

        controller.cycleRepeat()
        assertEquals(PlayerRepeatMode.OFF, controller.state.value.repeatMode)
        assertFalse(controller.state.value.repeatMode.active)
        assertFalse(controller.state.value.repeatOne)
        assertEquals(RepeatMode.OFF, engine.state.value.repeatMode)
        assertEquals(listOf(RepeatMode.QUEUE, RepeatMode.TRACK, RepeatMode.OFF), engine.appliedRepeatModes)
    }

    private class RepeatRecordingEngine : PlaybackEngine {
        private val _state = MutableStateFlow(EngineState())
        override val state: StateFlow<EngineState> = _state
        private val queue = mutableListOf<Track>()
        private var activeIndex = -1
        private var isPlaying = false
        private var repeatMode = RepeatMode.OFF
        val appliedRepeatModes = mutableListOf<RepeatMode>()

        private fun sync() {
            _state.value = EngineState(
                queue = queue.toList(),
                activeIndex = activeIndex,
                activeId = queue.getOrNull(activeIndex)?.id,
                isPlaying = isPlaying,
                repeatMode = repeatMode,
            )
        }

        override suspend fun setup(): Result<Unit> = Result.success(Unit)

        override suspend fun setQueue(queue: List<Track>, startIndex: Int, startPositionMs: Long): Int {
            this.queue.clear()
            this.queue.addAll(queue)
            activeIndex = if (queue.isEmpty()) -1 else startIndex.coerceIn(0, queue.lastIndex)
            isPlaying = false
            sync()
            return queue.size
        }

        override suspend fun addToQueue(track: Track, index: Int): Boolean {
            queue.add(if (index < 0 || index >= queue.size) queue.size else index, track)
            if (activeIndex < 0) activeIndex = 0
            sync()
            return true
        }

        override suspend fun removeAt(index: Int): Boolean {
            if (index !in queue.indices) return false
            queue.removeAt(index)
            if (queue.isEmpty()) activeIndex = -1 else if (index < activeIndex) activeIndex -= 1
            sync()
            return true
        }

        override suspend fun getQueue(): List<Track> = queue.toList()

        override suspend fun getActiveIndex(): Int? = activeIndex.takeIf { it in queue.indices }

        override suspend fun getActiveTrack(): Track? = queue.getOrNull(activeIndex)

        override suspend fun getPositionMs(): Long = 0L

        override suspend fun getDurationMs(): Long = 0L

        override suspend fun play() {
            isPlaying = true
            sync()
        }

        override suspend fun pause() {
            isPlaying = false
            sync()
        }

        override suspend fun skipToNext() = sync()

        override suspend fun skipToPrevious() = sync()

        override suspend fun seekTo(positionMs: Long) = sync()

        override suspend fun setRate(rate: Double) = sync()

        override suspend fun setVolume(volume: Double) = sync()

        override suspend fun setRepeatMode(mode: RepeatMode) {
            repeatMode = mode
            appliedRepeatModes += mode
            sync()
        }

        override suspend fun replaceCurrentAndPlay(track: Track, url: String): Boolean {
            if (activeIndex in queue.indices) {
                queue[activeIndex] = track.copy(streamUrl = url)
            } else {
                queue.add(track.copy(streamUrl = url))
                activeIndex = queue.lastIndex
            }
            isPlaying = true
            sync()
            return true
        }
    }
}
