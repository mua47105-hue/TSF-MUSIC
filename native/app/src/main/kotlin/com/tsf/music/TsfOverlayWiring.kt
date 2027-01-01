package com.tsf.music

import com.tsf.music.core.database.TsfStore
import com.tsf.music.core.model.Track
import com.tsf.music.core.network.NetworkRuntime
import com.tsf.music.core.network.fetchPlainLyrics
import com.tsf.music.core.network.fetchSyncedLyrics
import com.tsf.music.feature.core.PlayerTrackLyrics
import com.tsf.music.feature.core.PulseOverlayStorage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

/** #45 production ledger adapter: durable KV writes over the app-owned [TsfStore]. */
internal class StoreOverlayLedger(
    private val store: TsfStore,
) : PulseOverlayStorage {
    override fun get(key: String): String? = store.getRaw(key)
    override fun set(key: String, value: String) = store.putRaw(key, value)
    override fun remove(key: String) = store.removeRaw(key)
}

/**
 * #45 production SingAlong source: fetch synced LRC through the core
 * `fetchSyncedLyrics` LRCLIB client, whose A18 contract already bounds
 * lookups to an in-memory LRU-100 with a 30-min hit TTL / 60-s null
 * tombstone. Nothing is persisted per track in app storage (#113), and
 * missing/blank LRC returns null so the screen keeps its honest fallback.
 */
internal suspend fun loadSyncedLyricsForTrack(track: Track): String? {
    val fetched = try {
        fetchSyncedLyrics(track.title, track.artist)
    } catch (c: CancellationException) {
        throw c
    } catch (t: Throwable) {
        NetworkRuntime.bestEffortFailure("app.lyrics.fetch", t)
        return null
    }
    return fetched?.takeIf { it.isNotBlank() }
}

/**
 * #119 — one LRCLIB resolution for the Player lyrics card. Both shapes are
 * requested through the shared `:core:network` cache (in-flight dedupe keeps
 * this to one HTTP call per row); neither shape ever throws.
 */
internal suspend fun loadTrackLyricsForTrack(track: Track): PlayerTrackLyrics = coroutineScope {
    val plain = async {
        try {
            fetchPlainLyrics(track.title, track.artist)?.takeIf { it.isNotBlank() }
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            NetworkRuntime.bestEffortFailure("app.lyrics.plain", t)
            null
        }
    }
    val synced = async {
        try {
            fetchSyncedLyrics(track.title, track.artist)?.takeIf { it.isNotBlank() }
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            NetworkRuntime.bestEffortFailure("app.lyrics.synced", t)
            null
        }
    }
    PlayerTrackLyrics(plainLyrics = plain.await(), syncedLrc = synced.await())
}
