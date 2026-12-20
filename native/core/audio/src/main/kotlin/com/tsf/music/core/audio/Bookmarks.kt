package com.tsf.music.core.audio

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.floor
import kotlin.math.max

/**
 * Audio bookmarks — exact port of `src/player/bookmarks.ts` (F7).
 * Keyed by recordingKey; deterministic id `key:seconds`; per-track cap
 * 50 + global cap 500, FIFO by createdAt with COUNTED deletions (FIX-B5
 * backwards-clock proof); serialized writes; gesture classifier pure.
 * Factual user data — independent of the recommendation kill switch.
 */

data class Bookmark(
    val id: String,
    val recordingKey: String,
    val positionMs: Long,
    val note: String,
    val createdAt: Long,
)

interface BookmarksStore {
    suspend fun forTrack(recordingKey: String): List<Bookmark>
    suspend fun all(): List<Bookmark>
    suspend fun put(b: Bookmark)
    suspend fun del(id: String)
}

enum class PressVerdict(val wire: String) {
    SCRUB("scrub"),
    BOOKMARK("bookmark"),
}

private fun jsRoundLong(v: Double): Long = floor(v + 0.5).toLong()

fun bookmarkIdOf(recordingKey: String, positionMs: Double): String {
    val sec = max(0L, jsRoundLong(positionMs / BookmarksTuning.SNAP_MS.toDouble()))
    return "$recordingKey:$sec"
}

fun snapBookmarkPosition(positionMs: Double): Long {
    val s = jsRoundLong(positionMs / BookmarksTuning.SNAP_MS.toDouble()) * BookmarksTuning.SNAP_MS
    return max(0L, s)
}

private val CONTROL_CHARS = Regex("[\\u0000-\\u0008\\u000B\\u000C\\u000E-\\u001F\\u007F]")

fun sanitizeBookmarkNote(raw: String?): String {
    if (raw == null) return ""
    return raw.replace(CONTROL_CHARS, "").trim().take(BookmarksTuning.MAX_NOTE_CHARS)
}

/** m:ss row label: 65432 → "1:05", 247000 → "4:07", negatives clamp. */
fun bookmarkTimeLabel(positionMs: Long): String {
    val totalSec = max(0L, jsRoundLong(positionMs / 1000.0))
    val m = totalSec / 60
    val s = totalSec % 60
    return "$m:${s.toString().padStart(2, '0')}"
}

/** Hold ≥550ms with ≤10px travel = save; everything else is scrub. */
fun classifyPress(heldMs: Long, travelPx: Double): PressVerdict {
    if (heldMs >= BookmarksTuning.LONG_PRESS_MS && travelPx <= BookmarksTuning.MOVE_TOLERANCE_PX) {
        return PressVerdict.BOOKMARK
    }
    return PressVerdict.SCRUB
}

interface BookmarksService {
    suspend fun add(recordingKey: String, positionMs: Double, note: String, now: Long): Bookmark?
    suspend fun list(recordingKey: String): List<Bookmark>
    suspend fun remove(id: String): Boolean
    suspend fun count(): Int
}

class DefaultBookmarksService(private val store: BookmarksStore) : BookmarksService {
    private val mutex = Mutex()

    override suspend fun add(
        recordingKey: String,
        positionMs: Double,
        note: String,
        now: Long,
    ): Bookmark? {
        if (recordingKey.isEmpty() || !(positionMs >= 0.0) || !positionMs.isFinite()) return null
        return mutex.withLock {
            val id = bookmarkIdOf(recordingKey, positionMs)
            val existingAll = store.all()
            val existing = existingAll.firstOrNull { it.id == id }
            val bm = Bookmark(
                id = id,
                recordingKey = recordingKey,
                positionMs = snapBookmarkPosition(positionMs),
                note = sanitizeBookmarkNote(note),
                createdAt = existing?.createdAt ?: now,
            )
            store.put(bm)

            // Per-track cap: oldest-created first; skips never count as deletions.
            val mine = store.forTrack(recordingKey).sortedBy { it.createdAt }
            if (mine.size > BookmarksTuning.PER_TRACK_CAP) {
                var excess = mine.size - BookmarksTuning.PER_TRACK_CAP
                var i = 0
                while (excess > 0 && i < mine.size) {
                    if (mine[i].id != id) {
                        store.del(mine[i].id)
                        excess -= 1
                    }
                    i += 1
                }
            }
            // Global cap across all recordings.
            val all = store.all().sortedBy { it.createdAt }
            if (all.size > BookmarksTuning.TOTAL_CAP) {
                var excess = all.size - BookmarksTuning.TOTAL_CAP
                var i = 0
                while (excess > 0 && i < all.size) {
                    if (all[i].id != id) {
                        store.del(all[i].id)
                        excess -= 1
                    }
                    i += 1
                }
            }
            bm
        }
    }

    override suspend fun list(recordingKey: String): List<Bookmark> {
        return try {
            store.forTrack(recordingKey).sortedBy { it.positionMs }
        } catch (t: Throwable) {
            rethrowCancellation(t)
            emptyList()
        }
    }

    override suspend fun remove(id: String): Boolean {
        if (id.isEmpty()) return false
        return mutex.withLock {
            val had = store.all().any { it.id == id }
            store.del(id)
            had
        }
    }

    override suspend fun count(): Int {
        return try {
            store.all().size
        } catch (t: Throwable) {
            rethrowCancellation(t)
            0
        }
    }
}

fun createBookmarks(store: BookmarksStore): BookmarksService = DefaultBookmarksService(store)

/** In-memory store for wiring + tests. */
class MemoryBookmarksStore : BookmarksStore {
    private val rows = LinkedHashMap<String, Bookmark>()

    override suspend fun forTrack(recordingKey: String): List<Bookmark> =
        rows.values.filter { it.recordingKey == recordingKey }

    override suspend fun all(): List<Bookmark> = rows.values.toList()

    override suspend fun put(b: Bookmark) {
        rows[b.id] = b
    }

    override suspend fun del(id: String) {
        rows.remove(id)
    }
}
