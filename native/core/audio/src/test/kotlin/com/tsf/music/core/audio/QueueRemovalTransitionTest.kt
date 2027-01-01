package com.tsf.music.core.audio

import kotlinx.coroutines.runBlocking
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test

/** #152: removing the active queue row must instrument the active-track switch. */
class QueueRemovalTransitionTest {
    @Test
    fun activeRowRemovalInstrumentsTheSwitchToTheNextTrack() = runBlocking {
        val world = AudioWorld()
        val controller = world.controller
        val a = testTrack("a", streamUrl = "https://cdn/a")
        val b = testTrack("b", streamUrl = "https://cdn/b")
        val c = testTrack("c", streamUrl = "https://cdn/c")
        assertEquals(3, controller.playQueue(listOf(a, b, c), 0))
        world.mindbeat.finishedTracks.clear()
        world.mindbeat.startedTracks.clear()

        controller.removeFromQueue("a")

        assertEquals("b", world.engine.getActiveTrack()?.id)
        assertEquals("b", controller.state.value.active?.id)
        assertEquals(listOf("b", "c"), world.engine.queue.map { it.id })
        assertEquals(listOf(false to "jump"), world.mindbeat.finishedTracks)
        assertEquals(listOf("b"), world.mindbeat.startedTracks.map { it.first.id })
        assertEquals("b", world.library.recents().first().id)
        assertTrue(world.library.playCounts().containsKey("b"), "play count must include the newly active track")
        assertEquals("a" to false, world.mindbeat.queueRemovedTracks.last())
    }

    @Test
    fun lastRowRemovalFinalizesListenStopsPlaybackAndAllowsReplay() = runBlocking {
        val world = AudioWorld()
        val controller = world.controller
        val a = testTrack("a", streamUrl = "https://cdn/a")
        assertEquals(1, controller.playQueue(listOf(a), 0))
        world.mindbeat.finishedTracks.clear()
        world.mindbeat.startedTracks.clear()

        controller.removeFromQueue("a")

        assertNull(controller.state.value.active)
        assertFalse(controller.state.value.isPlaying)
        assertTrue(world.engine.queue.isEmpty())
        assertEquals(listOf(false to "jump"), world.mindbeat.finishedTracks)
        assertTrue(world.mindbeat.startedTracks.isEmpty())

        // The finalized listen must not poison a later replay of the same id.
        assertEquals(1, controller.playQueue(listOf(a), 0))
        assertEquals("a", controller.state.value.active?.id)
        assertEquals(listOf("a"), world.mindbeat.startedTracks.map { it.first.id })
        assertEquals(2, world.library.playCounts()["a"]?.count)
    }
}
