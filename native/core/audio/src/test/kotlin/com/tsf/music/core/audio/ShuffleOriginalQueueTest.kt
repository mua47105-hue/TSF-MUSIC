package com.tsf.music.core.audio

import kotlinx.coroutines.runBlocking
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test

/** #168: shuffle OFF must restore the live canonical queue, not a stale snapshot. */
class ShuffleOriginalQueueTest {
    @Test
    fun engineFirstBootQueueSurvivesShuffleCycle() = runBlocking {
        val world = AudioWorld()
        val a = testTrack("a", streamUrl = "https://cdn/a")
        val b = testTrack("b", streamUrl = "https://cdn/b")
        val c = testTrack("c", streamUrl = "https://cdn/c")
        world.engine.setQueue(listOf(a, b, c), 1)
        val controller = world.controller
        controller.boot()
        assertEquals("b", controller.state.value.active?.id)

        controller.setShuffle(true)
        assertEquals(setOf("a", "b", "c"), world.engine.queue.map { it.id }.toSet())
        controller.setShuffle(false)

        assertEquals(listOf("b", "a", "c"), world.engine.queue.map { it.id })
        assertEquals(listOf("b", "a", "c"), controller.state.value.queue.map { it.id })
    }

    @Test
    fun addPlayNextAndVibeShiftRowsSurviveShuffleOff() = runBlocking {
        val world = AudioWorld()
        val controller = world.controller
        val a = testTrack("a", streamUrl = "https://cdn/a")
        val b = testTrack("b", streamUrl = "https://cdn/b")
        val c = testTrack("c", streamUrl = "https://cdn/c")
        val p = testTrack("p", streamUrl = "https://cdn/p")
        val v1 = testTrack("v1", streamUrl = "https://cdn/v1")
        val v2 = testTrack("v2", streamUrl = "https://cdn/v2")
        assertEquals(2, controller.playQueue(listOf(a, b), 0))
        assertTrue(controller.addToQueue(c))
        assertTrue(controller.playNext(p))
        assertEquals(2, controller.queueVibeShift(listOf(v1, v2)))
        val canonical = listOf("a", "v1", "v2", "p", "b", "c")
        assertEquals(canonical, world.engine.queue.map { it.id })

        controller.setShuffle(true)
        assertEquals(canonical.toSet(), world.engine.queue.map { it.id }.toSet())
        controller.setShuffle(false)
        assertEquals(canonical, world.engine.queue.map { it.id })
    }

    @Test
    fun playNextDuringShuffleStaysPinnedAfterActiveOnShuffleOff() = runBlocking {
        val world = AudioWorld()
        val controller = world.controller
        val a = testTrack("a", streamUrl = "https://cdn/a")
        val b = testTrack("b", streamUrl = "https://cdn/b")
        val c = testTrack("c", streamUrl = "https://cdn/c")
        val x = testTrack("x", streamUrl = "https://cdn/x")
        assertEquals(3, controller.playQueue(listOf(a, b, c), 0))
        controller.setShuffle(true)
        assertTrue(controller.playNext(x))

        controller.setShuffle(false)
        assertEquals(listOf("a", "x", "b", "c"), world.engine.queue.map { it.id })
    }

    @Test
    fun manuallyRemovedRowIsNotResurrectedByShuffleOff() = runBlocking {
        val world = AudioWorld()
        val controller = world.controller
        val a = testTrack("a", streamUrl = "https://cdn/a")
        val b = testTrack("b", streamUrl = "https://cdn/b")
        val c = testTrack("c", streamUrl = "https://cdn/c")
        assertEquals(3, controller.playQueue(listOf(a, b, c), 0))
        controller.setShuffle(true)
        controller.removeFromQueue("b")

        controller.setShuffle(false)
        assertEquals(listOf("a", "c"), world.engine.queue.map { it.id })
    }

    @Test
    fun injectedRecommendationsDoNotEnterCanonicalShuffleOffOrder() = runBlocking {
        val world = AudioWorld()
        val controller = world.controller
        val a = testTrack("a", streamUrl = "https://cdn/a")
        val b = testTrack("b", streamUrl = "https://cdn/b")
        val c = testTrack("c", streamUrl = "https://cdn/c")
        val rec = testTrack("rec", streamUrl = "https://cdn/rec")
        assertEquals(3, controller.playQueue(listOf(a, b, c), 0))
        world.mindbeat.shuffleRecsImpl = { _, _ -> listOf(rec) }
        controller.setSmartShuffle(true)
        assertEquals(listOf("a", "rec", "b", "c"), world.engine.queue.map { it.id })

        controller.setShuffle(true)
        controller.setShuffle(false)
        assertEquals(listOf("a", "b", "c"), world.engine.queue.map { it.id })
    }
}
