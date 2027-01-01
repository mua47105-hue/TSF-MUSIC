package com.tsf.music

import android.os.Looper
import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import com.tsf.music.core.network.FetchFn
import com.tsf.music.core.network.FetchResponse
import com.tsf.music.core.network.NetworkRuntime
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/**
 * #34 behavioral lock: the shipped player controller routes the Player's
 * vibe-shift / vibe-sort / surprise-me / energy meter through the real
 * queue engine. The MINDBEAT facade calls are isolated behind
 * [TsfVibeActions]; the fake here records the seeds and returns
 * deterministic picks so the queue mutations are asserted end-to-end.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TsfVibeActionsTest {

    private val app get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        TsfContainer.resetForTests()
        TsfContainer.init(app)
    }

    @After
    fun tearDown() {
        NetworkRuntime.fetchImpl = null
        TsfContainer.resetForTests()
    }

    /**
     * #126: audio boot hydrates the ledger off Main then resumes controller
     * boot on Main; pump the paused Robolectric main looper until it finishes.
     */
    private fun awaitBoot(graph: TsfAudioGraph, timeoutMs: Long = 15_000) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (graph.bootJob.isActive && System.currentTimeMillis() < deadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10L)
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertTrue("audio boot did not complete within ${timeoutMs}ms", graph.bootJob.isCompleted)
    }

    /**
     * #126: controller actions dispatch on Main and real ledger writes suspend
     * to IO before resuming on Main; pump the paused main looper until the
     * requested state is observed.
     */
    private fun awaitMain(timeoutMs: Long = 15_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition() && System.currentTimeMillis() < deadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5L)
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertTrue("condition not met within ${timeoutMs}ms", condition())
    }

    private fun queueTrack(id: String) = Track(
        id = id,
        title = "Queue $id",
        artist = "Artist $id",
        artwork = "",
        duration = 30.0,
        source = TrackSource.SAAVN,
        album = "Album $id",
        streamUrl = "https://example.test/audio/$id.m4a",
    )

    private class FakeVibe(
        private val shiftPicks: List<Track>,
        private val surprise: Track?,
        private val surpriseError: Throwable? = null,
        private val surpriseGate: CompletableDeferred<Unit>? = null,
    ) : TsfVibeActions {
        val shiftSeeds = ArrayList<Track?>()
        val shiftExcludes = ArrayList<Set<String>>()
        val surpriseExcludes = ArrayList<List<String>>()
        var surpriseCalls = 0
        var energyCalls = 0

        override suspend fun vibeShift(seed: Track?, excludeIds: Set<String>): List<Track> {
            shiftSeeds.add(seed)
            shiftExcludes.add(excludeIds)
            return shiftPicks
        }

        override suspend fun surprisePick(excludeIds: List<String>): Track? {
            surpriseCalls += 1
            surpriseExcludes.add(excludeIds)
            surpriseGate?.await()
            surpriseError?.let { throw it }
            return surprise
        }

        override fun energyFor(track: Track): Double? {
            energyCalls += 1
            return 0.42
        }
    }

    @Test
    fun vibeShiftRoutesThroughTheFacadeAndInsertsPicksAfterTheActiveRow() {
        val picks = listOf(queueTrack("p1"), queueTrack("p2"))
        val fake = FakeVibe(picks, surprise = null)
        val graph = TsfAudioGraph.build(
            app = app,
            store = TsfContainer.get().store,
            haptics = TsfContainer.get().haptics,
            vibeActions = fake,
        )
        awaitBoot(graph)
        val controller = graph.player
        runBlocking {
            graph.engine.setQueue(listOf(queueTrack("a"), queueTrack("b")), 0)
            // Sync the in-process controller mirror with the engine queue.
            graph.audio.refreshQueue()
        }

        controller.vibeShiftQueue()
        awaitMain {
            graph.audio.state.value.queue.map { it.id } == listOf("a", "p1", "p2", "b")
        }

        assertEquals(1, fake.shiftSeeds.size)
        assertEquals("a", fake.shiftSeeds.single()?.id)
        assertEquals(setOf("a", "b"), fake.shiftExcludes.single())
        // queueVibeShift inserted both picks after the active row.
        val queue = graph.audio.state.value.queue.map { it.id }
        assertEquals(listOf("a", "p1", "p2", "b"), queue)
    }

    @Test
    fun surpriseMeQueuesThePickNextAndJumpsToIt() {
        val surprise = queueTrack("s1")
        val fake = FakeVibe(emptyList(), surprise = surprise)
        val graph = TsfAudioGraph.build(
            app = app,
            store = TsfContainer.get().store,
            haptics = TsfContainer.get().haptics,
            vibeActions = fake,
        )
        awaitBoot(graph)
        val controller = graph.player
        runBlocking {
            graph.engine.setQueue(listOf(queueTrack("a"), queueTrack("b"), queueTrack("c")), 0)
            graph.audio.refreshQueue()
        }

        controller.surpriseMe()
        awaitMain { graph.audio.state.value.active?.id == "s1" }

        assertEquals(listOf("a", "b", "c"), fake.surpriseExcludes.single())
        assertEquals("s1", graph.audio.state.value.active?.id)
    }

    @Test
    fun surpriseMeWithSmartShuffleOnStillLandsOnThePinnedPick() {
        // #176: even when the active row is a recommended Smart Shuffle row,
        // Surprise Me must skip onto its pinned playNext pick, not a rewoven rec.
        NetworkRuntime.fetchImpl = FetchFn { _, _, _ -> FetchResponse(200, """{"results":[]}""") }
        val surprise = queueTrack("s1")
        val fake = FakeVibe(emptyList(), surprise = surprise)
        val graph = TsfAudioGraph.build(
            app = app,
            store = TsfContainer.get().store,
            haptics = TsfContainer.get().haptics,
            vibeActions = fake,
        )
        awaitBoot(graph)
        val controller = graph.player
        runBlocking {
            graph.audio.setSmartShuffle(true)
            graph.engine.setQueue(
                listOf(
                    queueTrack("b0"),
                    queueTrack("recA").copy(isRecommended = true),
                    queueTrack("b1"),
                ),
                1,
            )
            graph.audio.refreshQueue()
        }
        assertTrue(graph.audio.state.value.smartShuffle)
        assertEquals("recA", graph.audio.state.value.active?.id)

        controller.surpriseMe()
        awaitMain { graph.audio.state.value.active?.id == "s1" }

        assertEquals("s1", graph.audio.state.value.active?.id)
        assertEquals(
            listOf("b0", "recA", "s1", "b1"),
            graph.audio.state.value.queue.map { it.id },
        )
    }

    @Test
    fun surpriseMeNullPickShowsHonestNoSurpriseToastAndClearsBusy() {
        val fake = FakeVibe(emptyList(), surprise = null)
        val graph = TsfAudioGraph.build(
            app = app,
            store = TsfContainer.get().store,
            haptics = TsfContainer.get().haptics,
            vibeActions = fake,
        )
        awaitBoot(graph)
        runBlocking {
            graph.engine.setQueue(listOf(queueTrack("a"), queueTrack("b")), 0)
            graph.audio.refreshQueue()
        }

        graph.player.surpriseMe()
        awaitMain { graph.player.state.value.surpriseNoticeSeq == 1L }

        assertFalse(graph.player.state.value.surpriseBusy)
        assertEquals(
            "NO SURPRISE FOUND — PLAY MORE MUSIC FIRST",
            graph.player.state.value.surpriseNotice,
        )
        assertEquals(0, graph.audio.state.value.queue.count { it.id !in setOf("a", "b") })
    }

    @Test
    fun surpriseMeFailureShowsTryAgainToast() {
        val fake = FakeVibe(emptyList(), surprise = null, surpriseError = RuntimeException("boom"))
        val graph = TsfAudioGraph.build(
            app = app,
            store = TsfContainer.get().store,
            haptics = TsfContainer.get().haptics,
            vibeActions = fake,
        )
        awaitBoot(graph)
        graph.player.surpriseMe()
        awaitMain { graph.player.state.value.surpriseNoticeSeq == 1L }

        assertFalse(graph.player.state.value.surpriseBusy)
        assertEquals(
            "THE SURPRISE GOT AWAY — TRY AGAIN",
            graph.player.state.value.surpriseNotice,
        )
    }

    @Test
    fun surpriseMeLatchBlocksSecondTapAndReportsSuccess() {
        val gate = CompletableDeferred<Unit>()
        val surprise = queueTrack("s1")
        val fake = FakeVibe(emptyList(), surprise = surprise, surpriseGate = gate)
        val graph = TsfAudioGraph.build(
            app = app,
            store = TsfContainer.get().store,
            haptics = TsfContainer.get().haptics,
            vibeActions = fake,
        )
        awaitBoot(graph)
        runBlocking {
            graph.engine.setQueue(listOf(queueTrack("a"), queueTrack("b"), queueTrack("c")), 0)
            graph.audio.refreshQueue()
        }

        graph.player.surpriseMe()
        assertTrue(graph.player.state.value.surpriseBusy)
        graph.player.surpriseMe()
        gate.complete(Unit)
        awaitMain { !graph.player.state.value.surpriseBusy && graph.audio.state.value.active?.id == "s1" }

        assertEquals(1, fake.surpriseCalls)
        assertEquals("s1", graph.audio.state.value.active?.id)
        assertEquals(
            "Playing a surprise pick — see if it sticks",
            graph.player.state.value.surpriseNotice,
        )
    }

    @Test
    fun optimizeQueueByVibeRunsTheRealQueueEngineAndKeepsEveryRow() {
        val fake = FakeVibe(emptyList(), surprise = null)
        val graph = TsfAudioGraph.build(
            app = app,
            store = TsfContainer.get().store,
            haptics = TsfContainer.get().haptics,
            vibeActions = fake,
        )
        awaitBoot(graph)
        val controller = graph.player
        val tracks = (0 until 5).map { queueTrack("q$it") }
        runBlocking {
            graph.engine.setQueue(tracks, 0)
            graph.audio.refreshQueue()
        }

        controller.optimizeQueueByVibe()
        awaitMain {
            graph.audio.state.value.queue.map { it.id }.toSet() == tracks.map { it.id }.toSet()
        }

        val queueIds = graph.audio.state.value.queue.map { it.id }.toSet()
        // The optimizer removes and re-adds every upcoming row; no row may
        // be dropped by the round-trip through the real queue engine.
        assertEquals(tracks.map { it.id }.toSet(), queueIds)
    }

    @Test
    fun energyForResolvesThroughTheVibeSeamPerTrack() {
        val fake = FakeVibe(emptyList(), surprise = null)
        val graph = TsfAudioGraph.build(
            app = app,
            store = TsfContainer.get().store,
            haptics = TsfContainer.get().haptics,
            vibeActions = fake,
        )
        awaitBoot(graph)
        val controller = graph.player
        val track = queueTrack("a")

        assertEquals(0.42, controller.energyFor(track)!!, 1e-9)
        assertEquals(1, fake.energyCalls)
        // Demo/preview controllers without a vibe seam stay honestly null.
        assertNull(InMemoryEnergyProbe.energyFor(track))
    }

    /** Sanity object proving the interface default is an honest null. */
    private object InMemoryEnergyProbe : com.tsf.music.feature.core.PlayerController {
        override val state = kotlinx.coroutines.flow.MutableStateFlow(
            com.tsf.music.feature.core.PlayerUiState(),
        )

        override fun playQueue(tracks: List<Track>, startIndex: Int) = Unit
        override fun togglePlay() = Unit
        override fun next() = Unit
        override fun prev() = Unit
        override fun seekTo(positionMs: Long) = Unit
        override fun toggleLike(track: Track) = Unit
        override fun toggleShuffle() = Unit
        override fun cycleRepeat() = Unit
        override fun removeFromQueue(trackId: String) = Unit
        override fun setSmartShuffle(enabled: Boolean) = Unit
        override fun setAutoplay(enabled: Boolean) = Unit
        override fun setSmartVolume(enabled: Boolean) = Unit
        override fun armSleepTimer(minutes: Int?) = Unit
        override fun armFocus(minutes: Int) = Unit
        override fun cancelFocus() = Unit
        override fun skipFocusPhase() = Unit
        override fun setPlaybackRate(rate: Double) = Unit
        override fun setCrossfadeSeconds(seconds: Int) = Unit
    }
}
