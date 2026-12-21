package com.tsf.music

import com.tsf.music.core.database.TsfStore
import com.tsf.music.core.model.Track
import com.tsf.music.core.network.NetworkRuntime
import com.tsf.music.core.network.fetchSyncedLyrics
import com.tsf.music.feature.core.PulseOverlayStorage
import kotlinx.coroutines.CancellationException

/** #45 production ledger adapter: durable KV writes over the app-owned [TsfStore]. */
internal class StoreOverlayLedger(
    private val store: TsfStore,
) : PulseOverlayStorage {
    override fun get(key: String): String? = store.getRaw(key)
    override fun set(key: String, value: String) = store.putRaw(key, value)
    override fun remove(key: String) = store.removeRaw(key)
}

private const val SYNCED_LYRICS_KEY_PREFIX = "tsf.lyrics.synced.v1."

/**
 * #45 production SingAlong source: fetch synced LRC from LRCLIB once per track
 * and persist it in the app-owned KV store so later plays stay offline-first.
 * Missing/blank LRC returns null and keeps the screen's honest fallback.
 */
internal suspend fun loadSyncedLyricsForTrack(
    runtime: TsfContainer.Runtime,
    track: Track,
): String? {
    val key = SYNCED_LYRICS_KEY_PREFIX + track.id
    runtime.store.getRaw(key)?.takeIf { it.isNotBlank() }?.let { return it }
    val fetched = try {
        fetchSyncedLyrics(track.title, track.artist)
    } catch (c: CancellationException) {
        throw c
    } catch (t: Throwable) {
        NetworkRuntime.bestEffortFailure("app.lyrics.fetch", t)
        return null
    }
    if (fetched.isNullOrBlank()) return null
    runtime.store.putRaw(key, fetched)
    return fetched
}
