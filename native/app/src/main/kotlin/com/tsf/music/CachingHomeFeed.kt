package com.tsf.music

import com.tsf.music.core.database.HomeFeed
import com.tsf.music.core.database.TsfStore
import com.tsf.music.core.network.FeedBatch
import com.tsf.music.feature.core.PulseHomeFeed

/**
 * #95 — persists live F17 feed album batches through
 * [TsfStore.setHomeFeedCache] so the next boot/repository snapshot can
 * hydrate Home's chart/album rails from real rows.
 */
internal class CachingHomeFeed(
    private val delegate: PulseHomeFeed,
    private val store: TsfStore,
) : PulseHomeFeed {
    override suspend fun next(): FeedBatch? {
        val batch = delegate.next()
        if (batch is FeedBatch.Albums && batch.albums.isNotEmpty()) {
            val existing = store.getHomeFeedCache(allowStale = true)
            val merged = (existing?.newAlbums.orEmpty() + batch.albums).distinctBy { it.id }
            store.setHomeFeedCache(
                HomeFeed(
                    newAlbums = merged,
                    featured = existing?.featured.orEmpty(),
                ),
            )
        }
        return batch
    }

    override fun prime(songs: List<com.tsf.music.core.model.Track>, albums: List<com.tsf.music.core.model.Collection>) {
        delegate.prime(songs = songs, albums = albums)
    }

    override fun reset() {
        delegate.reset()
    }

    override val isExhausted: Boolean
        get() = delegate.isExhausted
}
