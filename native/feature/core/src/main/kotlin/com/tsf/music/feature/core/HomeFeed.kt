package com.tsf.music.feature.core

import com.tsf.music.core.model.Collection
import com.tsf.music.core.model.Track
import com.tsf.music.core.network.EndlessFeedPager
import com.tsf.music.core.network.FeedBatch
import com.tsf.music.core.network.FeedFetchers
import com.tsf.music.core.network.FeedOptions
import kotlinx.coroutines.CancellationException

/**
 * F17 endless home feed state.
 *
 * The shipped `HomeScreen.tsx` owns a single `EndlessFeedPager`, an
 * idle/loading/retry/exhausted footer machine, and a pull-to-refresh epoch
 * guard so a batch fetched by the old pager can never append into a freshly
 * reset feed. `:feature:core` carries the same machine against an injected
 * [PulseHomeFeed] seam; `:app` supplies a real pager over the network
 * providers and Mindbeat's dynamic song-query generator.
 */
enum class HomeFeedState { IDLE, LOADING, RETRY, EXHAUSTED }

data class HomeFeedUiState(
    val batches: List<FeedBatch> = emptyList(),
    val state: HomeFeedState = HomeFeedState.IDLE,
) {
    /** One long queue across every loaded song batch (source `feedSongsRef`). */
    val songs: List<Track>
        get() = batches.filterIsInstance<FeedBatch.Songs>().flatMap { it.songs }
}

/** Host seam for the F17 endless feed pager (`src/api/feed.ts` port). */
interface PulseHomeFeed {
    suspend fun next(): FeedBatch?

    fun prime(songs: List<Track> = emptyList(), albums: List<Collection> = emptyList()) {}

    /** Pull-to-refresh resets the ladder; the next call starts fresh. */
    fun reset() {}

    val isExhausted: Boolean get() = false
}

/** Production seam wrapper around the shared `:core:network` pager (A35). */
class PagerHomeFeed(
    private val fetchers: FeedFetchers,
    private val options: FeedOptions = FeedOptions(),
) : PulseHomeFeed {
    private var pager = EndlessFeedPager(fetchers, options)

    override suspend fun next(): FeedBatch? = pager.next()

    override fun prime(songs: List<Track>, albums: List<Collection>) {
        pager.prime(songs = songs, albums = albums)
    }

    override fun reset() {
        pager = EndlessFeedPager(fetchers, options)
    }

    override val isExhausted: Boolean
        get() = pager.isExhausted
}

/**
 * Deterministic feed lifecycle matching `HomeScreen.tsx`:
 *  - `next() == null` -> EXHAUSTED (honest end marker),
 *  - `FeedBatch.Retry` or a thrown failure -> RETRY (tap-to-retry row),
 *  - song/album batches append in arrival order and return to IDLE,
 *  - `reset()` bumps the epoch so an in-flight batch from the old pager is
 *    dropped, and only the active epoch may clear the busy latch.
 */
class HomeFeedStateMachine(
    private val feed: PulseHomeFeed,
    private val onState: (HomeFeedUiState) -> Unit = {},
) {
    var uiState: HomeFeedUiState = HomeFeedUiState()
        private set

    private var epoch = 0
    private var busyEpoch: Int? = null
    private var primed = false

    fun prime(songs: List<Track>, albums: List<Collection>) {
        if (primed) return
        primed = true
        feed.prime(songs = songs, albums = albums)
    }

    fun reset() {
        epoch += 1
        busyEpoch = null
        primed = false
        feed.reset()
        publish(HomeFeedUiState())
    }

    suspend fun loadMore() = load(force = false)

    suspend fun retry() {
        if (uiState.state != HomeFeedState.RETRY) return
        load(force = true)
    }

    private suspend fun load(force: Boolean) {
        if (!primed) return
        if (busyEpoch != null) return
        if (!force && (uiState.state == HomeFeedState.RETRY || uiState.state == HomeFeedState.EXHAUSTED)) {
            return
        }
        if (feed.isExhausted) {
            publish(uiState.copy(state = HomeFeedState.EXHAUSTED))
            return
        }
        val myEpoch = epoch
        busyEpoch = myEpoch
        publish(uiState.copy(state = HomeFeedState.LOADING))
        try {
            val batch = feed.next()
            if (myEpoch != epoch) return
            when (batch) {
                null -> publish(uiState.copy(state = HomeFeedState.EXHAUSTED))
                FeedBatch.Retry -> publish(uiState.copy(state = HomeFeedState.RETRY))
                is FeedBatch.Songs -> publish(
                    uiState.copy(batches = uiState.batches + batch, state = HomeFeedState.IDLE),
                )
                is FeedBatch.Albums -> publish(
                    uiState.copy(batches = uiState.batches + batch, state = HomeFeedState.IDLE),
                )
            }
        } catch (c: CancellationException) {
            if (myEpoch == epoch && uiState.state == HomeFeedState.LOADING) {
                publish(uiState.copy(state = HomeFeedState.IDLE))
            }
            throw c
        } catch (t: Throwable) {
            if (myEpoch == epoch) publish(uiState.copy(state = HomeFeedState.RETRY))
        } finally {
            if (busyEpoch == myEpoch) busyEpoch = null
        }
    }

    private fun publish(next: HomeFeedUiState) {
        uiState = next
        onState(next)
    }
}
