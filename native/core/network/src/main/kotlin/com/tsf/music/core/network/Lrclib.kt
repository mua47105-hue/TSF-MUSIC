package com.tsf.music.core.network

import com.tsf.music.core.model.BoundedLruMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import java.net.URLEncoder

/**
 * LRCLIB client — exact port of `src/api/lrclib.ts`.
 *
 * A18: LRU-100, hit TTL 30min, null tombstone 60s, 5s timeout, UA,
 * two-shot fetch, first row only, plain+synced from same row.
 * A19: aborted calls never write cache; in-flight slot always cleared.
 * A20: fragment search (<4 chars null), top-8, ≥0.7 token membership,
 * negative cached, origin cache LRU-30, never throws.
 */

private const val LRU_MAX = 100
private const val NULL_TTL_MS = 60 * 1000L
private const val HIT_TTL_MS = 30 * 60 * 1000L

/** A18 — literal 5 s catalog budget (src/api/lrclib.ts TIMEOUT_MS). */
const val LRCLIB_TIMEOUT_MS = 5000
private const val UA = "TSF-Music/3.3 (https://github.com/mua47105-hue/TSF-MUSIC)"
const val ORIGIN_CACHE_CAP = 30

data class LyricsEntry(
    val at: Long,
    val lyrics: String?,
    val synced: String?,
)

private val stateLock = Any()
private val cache = LinkedHashMap<String, LyricsEntry>()
private val inFlight = HashMap<String, Deferred<LyricsEntry>>()
private val netScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

/** Caller must hold [stateLock]. */
private fun lruGetLocked(key: String, now: Long): LyricsEntry? {
    val hit = cache[key] ?: return null
    val hasAny = hit.lyrics != null || hit.synced != null
    val ttl = if (hasAny) HIT_TTL_MS else NULL_TTL_MS
    if (now - hit.at >= ttl) {
        cache.remove(key)
        return null
    }
    cache.remove(key)
    cache[key] = hit
    return hit
}

/** Caller must hold [stateLock]. */
private fun lruSetLocked(key: String, entry: LyricsEntry) {
    cache.remove(key)
    cache[key] = entry
    if (cache.size > LRU_MAX) {
        val oldest = cache.keys.firstOrNull()
        if (oldest != null) cache.remove(oldest)
    }
}

private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

private fun parseRows(root: String): List<JsonObject>? {
    val parsed = try {
        kotlinx.serialization.json.Json.parseToJsonElement(root)
    } catch (caught: Exception) {
        if (caught is CancellationException) throw caught
        return null
    }
    val arr = parsed as? JsonArray ?: return null
    return arr.mapNotNull { it as? JsonObject }
}

private suspend fun fetchBoth(title: String, artist: String, external: AbortSignal?): LyricsEntry {
    val qsList = listOf(
        "track_name=${enc(title)}&artist_name=${enc(artist)}",
        "q=${enc("$title $artist")}",
    )
    val now = { NetworkRuntime.nowMs() }
    try {
        for (qs in qsList) {
            if (external?.aborted == true) return LyricsEntry(now(), null, null)
            val res = try {
                fetchWithTimeout(
                    "${NetworkRuntime.lrclibSearch}?$qs",
                    FetchInit(
                        method = "GET",
                        headers = mapOf("User-Agent" to UA, "Accept" to "application/json"),
                        signal = external,
                    ),
                    FetchWithTimeoutOptions(timeoutMs = LRCLIB_TIMEOUT_MS),
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                return LyricsEntry(now(), null, null)
            }
            if (!res.ok) continue
            val rows = parseRows(res.body)
            if (rows != null && rows.isNotEmpty()) {
                val first = rows[0]
                val plainLyrics = first.str("plainLyrics") ?: ""
                val syncedLyrics = first.str("syncedLyrics") ?: ""
                val plain = plainLyrics.ifEmpty { syncedLyrics }
                val synced = syncedLyrics
                if (plain.isNotEmpty() || synced.isNotEmpty()) {
                    return LyricsEntry(
                        at = now(),
                        lyrics = plain.ifEmpty { null },
                        synced = synced.ifEmpty { null },
                    )
                }
            }
        }
        return LyricsEntry(now(), null, null)
    } catch (ce: CancellationException) {
        throw ce
    } catch (_: Exception) {
        return LyricsEntry(now(), null, null)
    }
}

private suspend fun resolveBoth(
    title: String,
    artist: String,
    signal: AbortSignal?,
): LyricsEntry {
    if (signal?.aborted == true) return LyricsEntry(NetworkRuntime.nowMs(), null, null)
    val key = "${title.lowercase().trim()}|${artist.lowercase().trim()}"
    val now = NetworkRuntime.nowMs()
    val shared = synchronized(stateLock) {
        val cached = lruGetLocked(key, now)
        if (cached != null) return cached
        val existing = inFlight[key]
        if (existing != null) {
            existing
        } else {
            val created = netScope.async {
                val entry = fetchBoth(title, artist, signal)
                if (signal?.aborted != true) {
                    synchronized(stateLock) { lruSetLocked(key, entry) }
                }
                entry
            }
            inFlight[key] = created
            created.invokeOnCompletion {
                synchronized(stateLock) {
                    if (inFlight[key] === created) inFlight.remove(key)
                }
            }
            created
        }
    }
    return try {
        shared.await()
    } catch (ce: CancellationException) {
        throw ce
    } catch (_: Exception) {
        LyricsEntry(NetworkRuntime.nowMs(), null, null)
    }
}

suspend fun fetchPlainLyrics(
    title: String,
    artist: String,
    signal: AbortSignal? = null,
): String? = resolveBoth(title, artist, signal).lyrics

suspend fun fetchSyncedLyrics(
    title: String,
    artist: String,
    signal: AbortSignal? = null,
): String? = resolveBoth(title, artist, signal).synced

data class LyricOrigin(
    val title: String,
    val artist: String,
    val line: String,
)

private data class OriginCacheEntry(val at: Long, val origin: LyricOrigin?)

private val originCache = BoundedLruMap<String, OriginCacheEntry>(ORIGIN_CACHE_CAP)

fun clearLrclibCachesForTests() {
    synchronized(stateLock) {
        cache.clear()
        inFlight.clear()
    }
    originCache.clear()
}

suspend fun searchLyricByFragment(
    fragment: String,
    signal: AbortSignal? = null,
): LyricOrigin? {
    if (signal?.aborted == true || fragment.trim().length < 4) return null
    val key = fragment.lowercase().trim()
    val hit = originCache.get(key)
    val hitAt = hit?.at
    if (hit != null && hitAt != null) {
        val ttl = if (hit.origin != null) HIT_TTL_MS else NULL_TTL_MS
        if (NetworkRuntime.nowMs() - hitAt < ttl) return hit.origin
    }
    val fragTokens = key.split(Regex("\\W+")).filter { it.length >= 3 }
    try {
        val res = fetchWithTimeout(
            "${NetworkRuntime.lrclibSearch}?q=${enc(fragment)}",
            FetchInit(
                method = "GET",
                headers = mapOf("User-Agent" to UA, "Accept" to "application/json"),
                signal = signal,
            ),
            FetchWithTimeoutOptions(timeoutMs = LRCLIB_TIMEOUT_MS),
        )
        if (!res.ok) return null
        val rows = parseRows(res.body) ?: return null
        if (fragTokens.isEmpty()) return null
        for (row in rows.take(8)) {
            val lyrics = (row.str("plainLyrics") ?: "").ifEmpty { row.str("syncedLyrics") ?: "" }
            val trackName = row.str("trackName")
            val artistName = row.str("artistName")
            if (lyrics.isEmpty() || trackName.isNullOrEmpty() || artistName.isNullOrEmpty()) continue
            val wordSet = lyrics.lowercase().split(Regex("\\W+")).toHashSet()
            val hits = fragTokens.count { wordSet.contains(it) }
            if (hits.toDouble() / fragTokens.size >= 0.7) {
                val line = lyrics.split(Regex("\\r?\\n")).firstOrNull { it.trim().isNotEmpty() } ?: ""
                val origin = LyricOrigin(title = trackName, artist = artistName, line = line)
                originCache.set(key, OriginCacheEntry(NetworkRuntime.nowMs(), origin))
                return origin
            }
        }
        originCache.set(key, OriginCacheEntry(NetworkRuntime.nowMs(), null))
        return null
    } catch (ce: CancellationException) {
        throw ce
    } catch (_: Exception) {
        return null
    }
}
