package com.tsf.music.feature.core

import com.tsf.music.core.model.Collection
import com.tsf.music.core.model.Track
import com.tsf.music.core.network.FeedBatch
import com.tsf.music.core.network.FeedFetchers
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

private class ScriptedHomeFeed(
    private val script: ArrayDeque<suspend () -> FeedBatch?>,
) : PulseHomeFeed {
    val primedSongs = mutableListOf<Track>()
    val primedAlbums = mutableListOf<Collection>()
    var primeCount = 0
    var resetCount = 0
    var nextCalls = 0

    override suspend fun next(): FeedBatch? {
        nextCalls += 1
        val step = script.removeFirstOrNull() ?: return null
        return step()
    }

    override fun prime(songs: List<Track>, albums: List<Collection>) {
        primeCount += 1
        primedSongs += songs
        primedAlbums += albums
    }

    override fun reset() {
        resetCount += 1
    }
}

private fun batchScript(vararg steps: suspend () -> FeedBatch?): ArrayDeque<suspend () -> FeedBatch?> =
    ArrayDeque(steps.toList())

class F17_HomeFeedLockTest {
    private val trackA = testTrack("feed-a", title = "Feed Alpha")
    private val trackB = testTrack("feed-b", title = "Feed Beta")
    private val albumC = Collection(id = "feed-album", title = "Feed Album", artwork = "", subtitle = "Album")

    @Test
    fun F17_homeFeedStateMachineAppendsBatchesAndHonorsRetryAndExhaustion() = runBlocking {
        val feed = ScriptedHomeFeed(
            batchScript(
                { FeedBatch.Songs("FIRST DESK", listOf(trackA, trackB)) },
                { FeedBatch.Albums("MORE ALBUMS", listOf(albumC)) },
                { FeedBatch.Retry },
                { null },
            ),
        )
        val snapshots = mutableListOf<HomeFeedUiState>()
        val machine = HomeFeedStateMachine(feed) { snapshots += it }

        machine.prime(listOf(trackA), listOf(albumC))
        machine.prime(listOf(trackB), emptyList())
        assertEquals(1, feed.primeCount)
        assertEquals(listOf(trackA), feed.primedSongs)
        assertEquals(listOf(albumC), feed.primedAlbums)

        machine.loadMore()
        assertEquals(HomeFeedState.IDLE, machine.uiState.state)
        assertEquals(1, machine.uiState.batches.size)
        assertTrue(machine.uiState.batches.single() is FeedBatch.Songs)
        assertEquals(listOf(trackA, trackB), machine.uiState.songs)

        machine.loadMore()
        assertEquals(HomeFeedState.IDLE, machine.uiState.state)
        assertEquals(2, machine.uiState.batches.size)
        assertTrue(machine.uiState.batches[1] is FeedBatch.Albums)
        assertEquals(listOf(trackA, trackB), machine.uiState.songs)

        machine.loadMore()
        assertEquals(HomeFeedState.RETRY, machine.uiState.state)
        val callsAtRetry = feed.nextCalls
        machine.loadMore()
        assertEquals(callsAtRetry, feed.nextCalls, "RETRY must wait for an explicit retry tap")
        machine.retry()
        assertEquals(HomeFeedState.EXHAUSTED, machine.uiState.state)
        assertEquals(2, machine.uiState.batches.size, "exhaustion must not append a fake batch")

        machine.loadMore()
        assertEquals(callsAtRetry + 1, feed.nextCalls, "EXHAUSTED is terminal until refresh")
        machine.retry()
        assertEquals(HomeFeedState.EXHAUSTED, machine.uiState.state)
        assertEquals(HomeFeedState.LOADING, snapshots.first().state)
        assertTrue(snapshots.any { it.state == HomeFeedState.RETRY })
    }

    @Test
    fun F17_homeFeedFailureBecomesRetryAndRetryCanRecover() = runBlocking {
        val feed = ScriptedHomeFeed(
            batchScript(
                { error("network down") },
                { FeedBatch.Songs("RECOVERED", listOf(trackA)) },
            ),
        )
        val machine = HomeFeedStateMachine(feed)
        machine.prime(emptyList(), emptyList())
        machine.loadMore()
        assertEquals(HomeFeedState.RETRY, machine.uiState.state)
        assertEquals(1, feed.nextCalls)

        machine.retry()
        assertEquals(HomeFeedState.IDLE, machine.uiState.state)
        assertEquals(listOf(trackA), machine.uiState.songs)
        assertEquals(2, feed.nextCalls)
    }

    private class GateHomeFeed(
        private val gates: List<CompletableDeferred<FeedBatch?>>,
    ) : PulseHomeFeed {
        private val started = Channel<Int>(Channel.UNLIMITED)
        var nextCalls = 0
        var resetCount = 0

        override fun reset() {
            resetCount += 1
        }

        override suspend fun next(): FeedBatch? {
            val index = nextCalls
            nextCalls += 1
            started.send(index)
            return gates.getOrNull(index)?.await()
        }

        suspend fun awaitNextStart(): Int = started.receive()
    }

    @Test
    fun F17_homeFeedEpochResetDropsStaleBatchAndNewEpochStillLoads() = runBlocking {
        val stale = CompletableDeferred<FeedBatch?>()
        val fresh = CompletableDeferred<FeedBatch?>()
        val feed = GateHomeFeed(listOf(stale, fresh))
        val machine = HomeFeedStateMachine(feed)
        machine.prime(emptyList(), emptyList())

        val oldJob = launch { machine.loadMore() }
        assertEquals(0, feed.awaitNextStart())
        assertEquals(HomeFeedState.LOADING, machine.uiState.state)

        machine.reset()
        assertEquals(1, feed.resetCount)
        assertEquals(HomeFeedState.IDLE, machine.uiState.state)
        assertTrue(machine.uiState.batches.isEmpty())

        stale.complete(FeedBatch.Songs("STALE DESK", listOf(trackA)))
        oldJob.join()
        assertEquals(HomeFeedState.IDLE, machine.uiState.state)
        assertTrue(machine.uiState.batches.isEmpty(), "old epoch batch must never append after reset")

        // reset() cleared primed; prime the fresh pager and confirm the new epoch loads.
        machine.prime(emptyList(), emptyList())
        val newJob = launch { machine.loadMore() }
        assertEquals(1, feed.awaitNextStart())
        fresh.complete(FeedBatch.Songs("FRESH DESK", listOf(trackB)))
        newJob.join()
        assertEquals(HomeFeedState.IDLE, machine.uiState.state)
        assertEquals(listOf(trackB), machine.uiState.songs)
    }

    @Test
    fun F17_homeFeedCancellationRestoresIdleAndPropagates() = runBlocking {
        val gate = CompletableDeferred<FeedBatch?>()
        var cancelled = false
        val feed = object : PulseHomeFeed {
            var calls = 0
            override suspend fun next(): FeedBatch? {
                calls += 1
                return gate.await()
            }
        }
        val machine = HomeFeedStateMachine(feed)
        machine.prime(emptyList(), emptyList())
        val job = launch {
            try {
                machine.loadMore()
            } catch (c: CancellationException) {
                cancelled = true
                throw c
            }
        }
        while (machine.uiState.state != HomeFeedState.LOADING) {
            kotlinx.coroutines.yield()
        }
        job.cancelAndJoin()
        assertTrue(cancelled, "CancellationException must propagate")
        assertEquals(HomeFeedState.IDLE, machine.uiState.state)

        gate.complete(FeedBatch.Songs("AFTER CANCEL", listOf(trackA)))
        val recovered = launch { machine.loadMore() }
        recovered.join()
        assertEquals(listOf(trackA), machine.uiState.songs, "busy latch must clear on cancellation")
    }

    @Test
    fun F17_pagerHomeFeedResetRestartsSharedPagerLadder() = runBlocking {
        var songCalls = 0
        var albumCalls = 0
        val fetchers = FeedFetchers(
            searchSongs = { _, _, _ ->
                songCalls += 1
                List(8) { testTrack("pager-song-$songCalls-$it") }
            },
            searchAlbums = { _, _, _ ->
                albumCalls += 1
                List(5) { Collection(id = "pager-album-$albumCalls-$it", title = "Album $it", artwork = "", subtitle = "Album") }
            },
        )
        val feed = PagerHomeFeed(fetchers)
        val first = feed.next() as FeedBatch.Songs
        assertEquals("Top Songs", first.title)
        assertEquals(8, first.songs.size)
        feed.reset()
        val restarted = feed.next() as FeedBatch.Songs
        assertEquals("Top Songs", restarted.title, "reset re-creates the shared pager from its first ladder rung")
        assertEquals(8, restarted.songs.size)
        assertFalse(feed.isExhausted)
    }

    @Test
    fun F17_homeFeedLockTestsMatchShippedSourceContract() {
        val ts = File(moduleDir(), "../../../src/screens/HomeScreen.tsx").readText()
        listOf(
            "COULDN'T LOAD MORE — TAP TO RETRY",
            "testID=\"endless-feed-end\"",
            "feedEpochRef",
            "batch.kind === 'songs'",
            "batch.kind === 'albums'",
            "onEndReachedThreshold={1}",
            "— END OF THE EDITION —",
        ).forEach { literal ->
            assertTrue(ts.contains(literal), "HomeScreen.tsx must still contain $literal")
        }
        assertEquals("COULDN'T LOAD MORE — TAP TO RETRY", HomeSpec.FEED_RETRY_LABEL)

        val screen = mainSourceText("HomeScreen.kt")
        listOf(
            "HomeFeedFooter",
            "PulseTestTags.ENDLESS_FEED_END",
            "onRetryFeed",
            "onLoadMore",
            "snapshotFlow",
            "FeedBatch.Songs",
            "FeedBatch.Albums",
            "feedState != null",
        ).forEach { needle ->
            assertTrue(screen.contains(needle), "HomeScreen.kt must wire $needle")
        }
        val app = mainSourceText("PulseApp.kt")
        listOf(
            "homeFeed: PulseHomeFeed? = null",
            "HomeFeedStateMachine",
            "homeFeedMachine",
            "feedBatches = if (homeFeed != null)",
            "onRetryFeed = if (homeFeed != null)",
        ).forEach { needle ->
            assertTrue(app.contains(needle), "PulseApp.kt must wire $needle")
        }
        val feedSource = mainSourceText("HomeFeed.kt")
        listOf(
            "class PagerHomeFeed",
            "EndlessFeedPager",
            "fun reset()",
            "epoch += 1",
            "CancellationException",
            "HomeFeedState.EXHAUSTED",
            "HomeFeedState.RETRY",
        ).forEach { needle ->
            assertTrue(feedSource.contains(needle), "HomeFeed.kt must contain $needle")
        }
    }
}
