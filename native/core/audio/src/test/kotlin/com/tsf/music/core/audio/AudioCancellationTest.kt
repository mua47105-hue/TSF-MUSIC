package com.tsf.music.core.audio

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/**
 * Cancellation-propagation locks for the :core:audio suspend playback paths.
 *
 * The module intentionally absorbs genuine engine/store failures into honest
 * fallbacks (see the D-slice lock tests), but it must NEVER absorb coroutine
 * cancellation: a cancelled scope must tear down cleanly through
 * playback controller, remote service and timers.
 */
class AudioCancellationTest {

    @Test
    @DisplayName("CANCEL: CancellationException propagates through controller.playQueue (engine.setQueue)")
    fun `controller playQueue propagates cancellation`() = runBlocking {
        val world = AudioWorld()
        val cancel = CancellationException("teardown")
        world.engine.setQueueThrow = cancel
        val track = testTrack("cancel_track", streamUrl = "https://cdn/cancel_track")

        val thrown = assertFailsWith<CancellationException> {
            world.controller.playQueue(listOf(track), 0)
        }
        assertEquals(cancel, thrown)
        assertEquals(1, world.engine.setQueueCalls) // the failing setQueue was attempted once
    }

    @Test
    @DisplayName("CANCEL: genuine engine failure still degrades to honest 0 (fallback not broken)")
    fun `controller playQueue still swallows non-cancellation failure`() = runBlocking {
        val world = AudioWorld()
        world.engine.setQueueThrow = RuntimeException("engine boom")
        val track = testTrack("fail_track", streamUrl = "https://cdn/fail_track")

        val inserted = world.controller.playQueue(listOf(track), 0)
        assertEquals(0, inserted)
    }

    @Test
    @DisplayName("CANCEL: CancellationException propagates through SleepTimer.fire (pause)")
    fun `sleep timer fire propagates cancellation`() = runBlocking {
        val cancel = CancellationException("scope cancel")
        val bus = VolumeBus {}
        val timer = SleepTimer(
            bus = bus,
            pause = { throw cancel },
            now = { 1_000L },
            autoTick = false,
        )
        timer.armSleepTimer(1.0)

        val thrown = assertFailsWith<CancellationException> { timer.fire() }
        assertEquals(cancel, thrown)
    }

    @Test
    @DisplayName("CANCEL: genuine pause failure is still absorbed and timer state cleared")
    fun `sleep timer fire still absorbs non-cancellation failure`() = runBlocking {
        val bus = VolumeBus {}
        val timer = SleepTimer(
            bus = bus,
            pause = { throw RuntimeException("pause failed") },
            now = { 1_000L },
            autoTick = false,
        )
        timer.armSleepTimer(1.0)

        timer.fire()
        assertNull(timer.getSleepTimerState().endAt)
    }
}
