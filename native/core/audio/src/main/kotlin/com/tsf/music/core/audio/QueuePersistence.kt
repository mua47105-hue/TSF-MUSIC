package com.tsf.music.core.audio

import com.tsf.music.core.model.Track
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Queue persistence — port of `src/player/queuePersistence.ts` (wave A A4).
 * Key `tsf.queue.v1`, payload {savedAt, activeId, tracks}; house rule 14
 * strips streamUrl/url/localUri/encryptedUrl on write AND on load; cap 50
 * windowed around the active row; 24h TTL; empty queue never persisted;
 * 500ms debounced saver with explicit flush.
 */

const val QUEUE_KEY: String = QueuePersistTuning.KEY
private val STREAM_FIELDS = setOf("streamUrl", "url", "localUri", "encryptedUrl")
private val persistJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = false
    explicitNulls = false
}

interface QueuePersistenceDeps {
    suspend fun getRaw(key: String): String?
    suspend fun setRaw(key: String, value: String)
    fun now(): Long
}

data class PersistedQueue(
    val savedAt: Long,
    val activeId: String?,
    val tracks: List<Track>,
)

data class LoadedQueue(
    val tracks: List<Track>,
    val activeId: String?,
    val savedAt: Long,
)

/** Strip every transient stream field from one row (house rule 14). */
fun stripForPersistence(t: Track): Track = t.copy(
    streamUrl = null,
    localUri = null,
    encryptedUrl = null,
)

private fun trackToSafeJson(t: Track): JsonObject {
    val obj = persistJson.encodeToJsonElement(Track.serializer(), t).jsonObject
    return JsonObject(obj.filterKeys { it !in STREAM_FIELDS })
}

private fun trackFromSafeJson(el: JsonElement): Track? {
    if (el !is JsonObject) return null
    val filtered = JsonObject(el.filterKeys { it !in STREAM_FIELDS })
    val id = filtered["id"]?.let { runCatching { it.jsonPrimitive.content }.getOrNull() }
    val title = filtered["title"]?.let { runCatching { it.jsonPrimitive.content }.getOrNull() }
    val artist = filtered["artist"]?.let { runCatching { it.jsonPrimitive.content }.getOrNull() }
    if (id == null || title == null || artist == null) return null
    return try {
        stripForPersistence(persistJson.decodeFromJsonElement(Track.serializer(), filtered))
    } catch (t: Throwable) {
        rethrowCancellation(t)
        null
    }
}

/**
 * The cap law: at most 50 rows stored as a window around the active row
 * (10 rows rewind context + active + upcoming). If the active row cannot
 * be found, the window starts at 0. Tail windows are honestly shorter.
 */
fun sanitizeQueue(queue: List<Track>, activeId: String?): List<Track> {
    val cap = QueuePersistTuning.MAX_TRACKS
    if (queue.size <= cap) return queue.map(::stripForPersistence)
    val activeIdx = if (activeId != null) queue.indexOfFirst { it.id == activeId } else -1
    val start = if (activeIdx >= 0) maxOf(0, activeIdx - QueuePersistTuning.ACTIVE_BACKFILL) else 0
    val end = minOf(queue.size, start + cap)
    return queue.subList(start, end).map(::stripForPersistence)
}

/** Save (sanitize + persist). An empty queue is an honest no-op. */
suspend fun saveQueue(
    deps: QueuePersistenceDeps,
    queue: List<Track>,
    activeId: String?,
) {
    if (queue.isEmpty()) return
    val tracks = sanitizeQueue(queue, activeId).map(::trackToSafeJson)
    val payload = JsonObject(
        mapOf(
            "savedAt" to JsonPrimitive(deps.now()),
            "activeId" to if (activeId == null) JsonNull else JsonPrimitive(activeId),
            "tracks" to JsonArray(tracks),
        ),
    )
    deps.setRaw(QUEUE_KEY, payload.toString())
}

/** Load the persisted queue — null on miss, malformed, stale (>24h), or storage failure. */
suspend fun loadQueue(deps: QueuePersistenceDeps): LoadedQueue? {
    val raw = try {
        deps.getRaw(QUEUE_KEY)
    } catch (t: Throwable) {
        rethrowCancellation(t)
        return null
    }
    if (raw.isNullOrEmpty()) return null
    val root = try {
        persistJson.parseToJsonElement(raw)
    } catch (t: Throwable) {
        rethrowCancellation(t)
        return null
    }
    if (root !is JsonObject) return null
    val tracksEl = root["tracks"]
    if (tracksEl !is JsonArray) return null
    val savedAtEl = root["savedAt"] as? JsonPrimitive ?: return null
    if (savedAtEl.isString) return null
    val savedAt = savedAtEl.content.toLongOrNull() ?: return null
    if (deps.now() - savedAt > QueuePersistTuning.TTL_MS) return null
    val tracks = tracksEl.mapNotNull(::trackFromSafeJson)
    if (tracks.isEmpty()) return null
    val rawActive = (root["activeId"] as? JsonPrimitive)?.takeIf { !it.isString || it.content.isNotEmpty() }
    val activeId = rawActive?.content?.takeIf { a -> tracks.any { it.id == a } }
    return LoadedQueue(tracks, activeId, savedAt)
}

class QueueSaver(
    private val deps: QueuePersistenceDeps,
    private val scope: CoroutineScope,
    private val debounceMs: Long = QueuePersistTuning.DEBOUNCE_MS,
    private val setTimer: (() -> Unit, Long) -> Any = { fn, ms ->
        scope.launch {
            delay(ms)
            fn()
        }
    },
    private val clearTimer: (Any) -> Unit = { handle ->
        (handle as? Job)?.cancel()
    },
) {
    private var handle: Any? = null
    private var pending: Pair<List<Track>, String?>? = null

    fun save(queue: List<Track>, activeId: String?) {
        pending = queue to activeId
        if (handle != null) return
        handle = setTimer({
            handle = null
            val p = pending
            pending = null
            if (p != null) {
                scope.launch {
                    try {
                        saveQueue(deps, p.first, p.second)
                    } catch (t: Throwable) {
                        rethrowCancellation(t)
                        // persistence is best-effort; playback never blocks on storage
                        Unit
                    }
                }
            }
        }, debounceMs)
    }

    suspend fun flush() {
        val h = handle
        if (h != null) {
            clearTimer(h)
            handle = null
        }
        val p = pending
        pending = null
        if (p != null) {
            try {
                saveQueue(deps, p.first, p.second)
            } catch (t: Throwable) {
                rethrowCancellation(t)
                // best-effort shutdown latch
                Unit
            }
        }
    }

    fun cancel() {
        val h = handle
        if (h != null) {
            clearTimer(h)
            handle = null
        }
        pending = null
    }
}
