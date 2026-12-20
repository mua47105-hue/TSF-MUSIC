package com.tsf.music.core.audio

import com.tsf.music.core.model.Track
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * Local playback library state — port of the `src/storage/store.ts`
 * playback subset: favorites (cap 500), recents (cap 50 dedupe-unshift),
 * play counts (cap 300 by oldest lastAt), autoplay (default ON),
 * smartShuffle (default off). Every track is sanitized of stream fields
 * before persistence and every mutation is serialized through a Mutex
 * (E5/rapid-tap safety).
 */

data class PlayCountEntry(
    val track: Track,
    val count: Int,
    val lastAt: Long,
)

object LibraryKeys {
    const val FAVORITES = "tsf.favorites.v1"
    const val RECENTS = "tsf.recents.v1"
    const val PLAY_COUNTS = "tsf.playCounts.v1"
    const val AUTOPLAY = "tsf.autoplay.v1"
    const val SMART_SHUFFLE = "tsf.smartShuffle.v1"
}

interface PlaybackLibraryStore {
    suspend fun favorites(): List<Track>
    suspend fun isFavorite(id: String): Boolean
    suspend fun toggleFavorite(track: Track): Boolean
    suspend fun recents(): List<Track>
    suspend fun pushRecent(track: Track)
    suspend fun playCounts(): Map<String, PlayCountEntry>
    suspend fun incrementPlayCount(track: Track)
    suspend fun getSmartShuffle(): Boolean
    suspend fun setSmartShuffle(on: Boolean)
    suspend fun getAutoplay(): Boolean
    suspend fun setAutoplay(on: Boolean)
}

class KvPlaybackLibraryStore(
    private val kv: RawKeyValueStore,
    private val now: () -> Long = { System.currentTimeMillis() },
) : PlaybackLibraryStore {
    private val mutex = Mutex()
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
        explicitNulls = false
    }

    private fun sanitize(t: Track): Track = stripForPersistence(t)

    private fun encodeTracks(list: List<Track>): String =
        JsonArray(list.map { json.encodeToJsonElement(Track.serializer(), it) }).toString()

    private fun decodeTracks(raw: String?): List<Track> {
        if (raw.isNullOrEmpty()) return emptyList()
        val el = try {
            json.parseToJsonElement(raw)
        } catch (t: Throwable) {
            rethrowCancellation(t)
            return emptyList()
        }
        val arr = el as? JsonArray ?: return emptyList()
        return arr.mapNotNull { item ->
            try {
                sanitize(json.decodeFromJsonElement(Track.serializer(), item))
            } catch (t: Throwable) {
                rethrowCancellation(t)
                null
            }
        }
    }

    private fun decodeBool(raw: String?, fallback: Boolean): Boolean {
        if (raw.isNullOrEmpty()) return fallback
        val content = raw.trim().trim('"')
        return when (content.lowercase()) {
            "true" -> true
            "false" -> false
            else -> fallback
        }
    }

    override suspend fun favorites(): List<Track> = mutex.withLock {
        decodeTracks(kv.getRaw(LibraryKeys.FAVORITES))
    }

    override suspend fun isFavorite(id: String): Boolean = mutex.withLock {
        decodeTracks(kv.getRaw(LibraryKeys.FAVORITES)).any { it.id == id }
    }

    override suspend fun toggleFavorite(track: Track): Boolean = mutex.withLock {
        val list = decodeTracks(kv.getRaw(LibraryKeys.FAVORITES)).toMutableList()
        val idx = list.indexOfFirst { it.id == track.id }
        val nowFavorite: Boolean
        if (idx >= 0) {
            list.removeAt(idx)
            nowFavorite = false
        } else {
            list.add(0, sanitize(track))
            nowFavorite = true
        }
        kv.setRaw(LibraryKeys.FAVORITES, encodeTracks(list.take(500)))
        nowFavorite
    }

    override suspend fun recents(): List<Track> = mutex.withLock {
        decodeTracks(kv.getRaw(LibraryKeys.RECENTS))
    }

    override suspend fun pushRecent(track: Track) = mutex.withLock {
        val list = decodeTracks(kv.getRaw(LibraryKeys.RECENTS))
            .filter { it.id != track.id }
            .toMutableList()
        list.add(0, sanitize(track))
        kv.setRaw(LibraryKeys.RECENTS, encodeTracks(list.take(50)))
    }

    override suspend fun playCounts(): Map<String, PlayCountEntry> = mutex.withLock {
        readPlayCounts()
    }

    private suspend fun readPlayCounts(): Map<String, PlayCountEntry> {
        val raw = kv.getRaw(LibraryKeys.PLAY_COUNTS) ?: return emptyMap()
        val root = try {
            json.parseToJsonElement(raw) as? JsonObject
        } catch (t: Throwable) {
            rethrowCancellation(t)
            null
        } ?: return emptyMap()
        val out = LinkedHashMap<String, PlayCountEntry>()
        for ((id, el) in root) {
            val obj = el as? JsonObject ?: continue
            val trackEl = obj["track"] ?: continue
            val track = try {
                sanitize(json.decodeFromJsonElement(Track.serializer(), trackEl))
            } catch (t: Throwable) {
                rethrowCancellation(t)
                null
            } ?: continue
            val count = obj["count"]?.jsonPrimitive?.intOrNull ?: 1
            val lastAt = obj["lastAt"]?.jsonPrimitive?.longOrNull ?: 0L
            out[id] = PlayCountEntry(track, count, lastAt)
        }
        return out
    }

    override suspend fun incrementPlayCount(track: Track) = mutex.withLock {
        val all = readPlayCounts().toMutableMap()
        val existing = all[track.id]
        all[track.id] = if (existing != null) {
            existing.copy(count = existing.count + 1, lastAt = now())
        } else {
            PlayCountEntry(sanitize(track), 1, now())
        }
        while (all.size > 300) {
            val oldest = all.entries.minByOrNull { it.value.lastAt }?.key ?: break
            all.remove(oldest)
        }
        val root = JsonObject(
            all.mapValues { (_, e) ->
                JsonObject(
                    mapOf(
                        "track" to json.encodeToJsonElement(Track.serializer(), e.track),
                        "count" to JsonPrimitive(e.count),
                        "lastAt" to JsonPrimitive(e.lastAt),
                    ),
                )
            },
        )
        kv.setRaw(LibraryKeys.PLAY_COUNTS, root.toString())
    }

    override suspend fun getSmartShuffle(): Boolean = mutex.withLock {
        decodeBool(kv.getRaw(LibraryKeys.SMART_SHUFFLE), false)
    }

    override suspend fun setSmartShuffle(on: Boolean) = mutex.withLock {
        kv.setRaw(LibraryKeys.SMART_SHUFFLE, on.toString())
    }

    override suspend fun getAutoplay(): Boolean = mutex.withLock {
        decodeBool(kv.getRaw(LibraryKeys.AUTOPLAY), true)
    }

    override suspend fun setAutoplay(on: Boolean) = mutex.withLock {
        kv.setRaw(LibraryKeys.AUTOPLAY, on.toString())
    }
}

/** Small helper for tests + isolated stores; same laws as the KV store. */
class MemoryPlaybackLibraryStore(
    private val now: () -> Long = { System.currentTimeMillis() },
) : PlaybackLibraryStore {
    private val kv = MemoryRawKeyValueStore()
    private val inner = KvPlaybackLibraryStore(kv, now)
    fun raw(): Map<String, String> = kv.rawMap()
    override suspend fun favorites(): List<Track> = inner.favorites()
    override suspend fun isFavorite(id: String): Boolean = inner.isFavorite(id)
    override suspend fun toggleFavorite(track: Track): Boolean = inner.toggleFavorite(track)
    override suspend fun recents(): List<Track> = inner.recents()
    override suspend fun pushRecent(track: Track) = inner.pushRecent(track)
    override suspend fun playCounts(): Map<String, PlayCountEntry> = inner.playCounts()
    override suspend fun incrementPlayCount(track: Track) = inner.incrementPlayCount(track)
    override suspend fun getSmartShuffle(): Boolean = inner.getSmartShuffle()
    override suspend fun setSmartShuffle(on: Boolean) = inner.setSmartShuffle(on)
    override suspend fun getAutoplay(): Boolean = inner.getAutoplay()
    override suspend fun setAutoplay(on: Boolean) = inner.setAutoplay(on)
}
