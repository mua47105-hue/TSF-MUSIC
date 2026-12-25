package com.tsf.music.core.database

import com.tsf.music.core.model.BookmarkLimits
import com.tsf.music.core.model.MemoryTagLimits
import com.tsf.music.core.model.META_OVERRIDES_CAP
import com.tsf.music.core.model.Playlist
import com.tsf.music.core.model.StoryLimits
import com.tsf.music.core.model.Track
import com.tsf.music.core.model.recordingKey
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.util.concurrent.CopyOnWriteArraySet

/** E2/E6–E8/E12 — exact appcontent row shapes (no transient stream handle representable). */
data class SongStory(val recordingKey: String, val text: String, val createdAt: Long, val updatedAt: Long)
data class MemoryTagRow(
    val id: String,
    val recordingKey: String,
    val lat: Double?,
    val lng: Double?,
    val at: Long,
    val photoUri: String?,
    val note: String,
)
data class BookmarkRow(
    val id: String,
    val recordingKey: String,
    val positionMs: Long,
    val note: String,
    val createdAt: Long,
)
data class SessionSnapshotRow(
    val id: String,
    val vibeLabel: String,
    val seedTrackIds: List<String>,
    val startedAt: Long,
    val endedAt: Long,
)

private val CONTROL_CHARS = Regex("[\\u0000-\\u0008\\u000B\\u000C\\u000E-\\u001F\\u007F]")
private val MULTI_NEWLINE = Regex("\\n{3,}")

/** E6/E7/E8 sanitizers — deterministic, exact caps. */
object ContentSanitizer {
    fun storyText(raw: String): String =
        raw.replace(CONTROL_CHARS, "").replace(MULTI_NEWLINE, "\n\n").trim()
            .take(StoryLimits.maxChars)

    fun memoryNote(raw: String): String =
        raw.replace(CONTROL_CHARS, "").replace(MULTI_NEWLINE, "\n\n").trim()
            .take(MemoryTagLimits.maxNoteChars)

    fun bookmarkNote(raw: String): String =
        raw.replace(CONTROL_CHARS, "").trim().take(BookmarkLimits.maxNoteChars)
}

/** E7 deterministic per-second id — re-tag in the same second updates. */
fun memoryTagId(recordingKey: String, at: Long): String = "$recordingKey:${maxOf(0L, at / 1000L)}"

/** E8 deterministic per-second id + whole-second snap. */
fun bookmarkIdOf(recordingKey: String, positionMs: Long): String =
    "$recordingKey:${maxOf(0L, Math.round(positionMs / 1000.0))}"

fun snapBookmarkPosition(positionMs: Long): Long =
    maxOf(0L, Math.round(positionMs / 1000.0) * 1000L)

fun bookmarkTimeLabel(positionMs: Long): String {
    val total = maxOf(0L, Math.round(positionMs / 1000.0))
    return "${total / 60}:${(total % 60).toString().padStart(2, '0')}"
}

/** E8: hold ≥550ms AND travel ≤10px ⇒ bookmark; everything else is a scrub. */
fun classifyPress(heldMs: Long, travelPx: Float): String =
    if (heldMs >= BookmarkLimits.longPressMs && travelPx <= BookmarkLimits.moveTolerancePx) "bookmark" else "scrub"

/** E11: pinned first (newest pin top), unpinned keep caller order (stable). */
fun sortPlaylistsPinnedFirst(list: List<Playlist>): List<Playlist> {
    val indexed = list.mapIndexed { i, p -> i to p }
    val sorted = indexed.sortedWith(
        compareByDescending<Pair<Int, Playlist>> { it.second.pinnedAt ?: 0L }
            .thenBy { it.first },
    )
    return sorted.map { it.second }
}

/** E10 — pure display lens; exactly four whitelisted fields; identity passthrough. */
@Serializable
data class MetaOverride(
    val title: String? = null,
    val artist: String? = null,
    val album: String? = null,
    val artwork: String? = null,
    val updatedAt: Long = 0L,
)

object MetaOverrides {
    @Volatile private var cache: Map<String, MetaOverride> = emptyMap()
    @Volatile private var loaded = false
    @Volatile private var writeSeq = 0
    private val listeners = CopyOnWriteArraySet<(Map<String, MetaOverride>) -> Unit>()

    fun init(readAll: () -> Map<String, MetaOverride>) {
        val before = writeSeq
        val map = try {
            readAll()
        } catch (t: Throwable) {
            DatabaseRuntime.degraded("metaOverrides.readAll", t)
            emptyMap()
        }
        val accepted = synchronized(this) {
            if (writeSeq == before) {
                cache = map
                loaded = true
                true
            } else {
                false
            }
        }
        if (accepted) notifyListeners()
    }

    fun getSync(): Map<String, MetaOverride> = cache

    /** Subscribe to cache changes; returns the disposer. */
    fun subscribe(listener: (Map<String, MetaOverride>) -> Unit): () -> Unit {
        listeners.add(listener)
        return { listeners.remove(listener) }
    }

    private fun notifyListeners() {
        val snapshot = cache
        for (listener in listeners) {
            try {
                listener(snapshot)
            } catch (t: Throwable) {
                DatabaseRuntime.degraded("metaOverrides.listener", t)
            }
        }
    }

    /** Whitelist: strips everything except the four display fields. */
    fun sanitizeFields(
        title: String?, artist: String?, album: String?, artwork: String?,
    ): MetaOverride? {
        val t = title?.takeIf { it.trim().isNotEmpty() }?.trim()
        val a = artist?.takeIf { it.trim().isNotEmpty() }?.trim()
        val al = album?.takeIf { it.trim().isNotEmpty() }?.trim()
        val ar = artwork?.takeIf { it.trim().isNotEmpty() }?.trim()
        if (t == null && a == null && al == null && ar == null) return null
        return MetaOverride(t, a, al, ar)
    }

    /** Upsert with LRU cap by updatedAt; a write makes the cache authoritative. */
    @Synchronized
    fun save(key: String, fields: MetaOverride, now: Long, persist: (Map<String, MetaOverride>) -> Unit): Map<String, MetaOverride> {
        val clean = sanitizeFields(fields.title, fields.artist, fields.album, fields.artwork)
            ?: return cache
        val next = LinkedHashMap(cache)
        next[key] = clean.copy(updatedAt = now)
        if (next.size > META_OVERRIDES_CAP) {
            next.entries.sortedBy { it.value.updatedAt }
                .take(next.size - META_OVERRIDES_CAP)
                .forEach { next.remove(it.key) }
        }
        cache = next
        loaded = true
        writeSeq++
        persist(next)
        notifyListeners()
        return next
    }

    /** Remove one correction; absent keys are an honest no-op. */
    @Synchronized
    fun remove(key: String, persist: (Map<String, MetaOverride>) -> Unit): Map<String, MetaOverride> {
        if (!cache.containsKey(key)) return cache
        val next = LinkedHashMap(cache)
        next.remove(key)
        cache = next
        loaded = true
        writeSeq++
        persist(next)
        notifyListeners()
        return next
    }

    /** No override (or unloaded cache) ⇒ the SAME object (identity passthrough). */
    fun apply(track: Track, overrides: Map<String, MetaOverride>?): Track {
        if (overrides == null || !loaded) return track
        val key = recordingKey(track)
        val o = overrides[key] ?: return track
        return track.copy(
            title = o.title ?: track.title,
            artist = o.artist ?: track.artist,
            album = o.album ?: track.album,
            artwork = o.artwork ?: track.artwork,
        )
    }

    fun resetForTests() {
        synchronized(this) {
            cache = emptyMap()
            loaded = false
            writeSeq = 0
        }
        listeners.clear()
    }
}

/**
 * E1–E3 — `appcontent.db`. One file, its own connection, WAL + NORMAL.
 * FTS5 is optional: an unavailable build degrades to an honest LIKE scan.
 */
class AppContentDb(
    path: String,
    /** Test seam: simulate a build without FTS5 so the honest LIKE fallback
     *  can be exercised through the real [noteSearch] path. Production never
     *  sets this; the shipped default always attempts FTS5. */
    private val ftsDisabledForTests: Boolean = false,
) : AutoCloseable {
    // E12: raw table/connection access is module-internal. The app can only
    // reach content through ContentStore, never by writing tables directly.
    internal val connection: SqliteConnection = openSqlite(path)
    internal val ftsAvailable: Boolean

    init {
        connection.execAll(TABLE_STATEMENTS)
        var fts = false
        if (ftsDisabledForTests) {
            DatabaseRuntime.degraded(
                "appcontent.fts5",
                IllegalStateException("FTS5 disabled (test seam)"),
            )
        } else {
            try {
                connection.execRaw(FTS_SCHEMA)
                fts = true
            } catch (t: Throwable) {
                DatabaseRuntime.degraded("appcontent.fts5", t)
            }
        }
        ftsAvailable = fts
        if (fts) backfillIfEmpty()
    }

    override fun close() = connection.close()

    private fun backfillIfEmpty() {
        val c = noteCount()
        if (c != 0L) return
        connection.exec(
            """INSERT INTO personal_notes_fts (recording_key, note_text, source, entry_key)
               SELECT recordingKey, text, 'story', 'story:' || recordingKey FROM song_stories""",
        )
        connection.exec(
            """INSERT INTO personal_notes_fts (recording_key, note_text, source, entry_key)
               SELECT recordingKey, note, 'memory_tag', 'tag:' || id FROM memory_tags
               WHERE note IS NOT NULL AND note != ''""",
        )
    }

    // ── E3 notes index ────────────────────────────────────────────────
    internal fun noteUpsert(entry: NoteEntry) {
        if (!ftsAvailable) return
        connection.exec("DELETE FROM personal_notes_fts WHERE entry_key = ?", entry.entryKey)
        connection.exec(
            "INSERT INTO personal_notes_fts (recording_key, note_text, source, entry_key) VALUES (?,?,?,?)",
            entry.recordingKey, entry.text, entry.source.wire, entry.entryKey,
        )
    }

    internal fun noteRemove(entryKey: String) {
        if (!ftsAvailable) return
        connection.exec("DELETE FROM personal_notes_fts WHERE entry_key = ?", entryKey)
    }

    internal fun noteCount(): Long = if (ftsAvailable) {
        connection.queryOne("SELECT COUNT(*) AS c FROM personal_notes_fts") { it.getLong(1) } ?: 0L
    } else {
        (connection.queryOne("SELECT COUNT(*) AS c FROM song_stories") { it.getLong(1) } ?: 0L) +
            (connection.queryOne("SELECT COUNT(*) AS c FROM memory_tags WHERE note != ''") { it.getLong(1) } ?: 0L)
    }

    internal fun noteSearch(query: String, limit: Int = 8): List<NoteHit> {
        if (query.trim().length < MIN_NOTE_QUERY_CHARS) return emptyList()
        if (!ftsAvailable) return likeSearch(query, limit)
        val match = ftsQueryFor(query) ?: return emptyList()
        return connection.queryAll(
            """SELECT recording_key, note_text, source,
                      snippet(personal_notes_fts, 1, '', '', '…', 12) AS snip
               FROM personal_notes_fts WHERE personal_notes_fts MATCH ?
               ORDER BY rank LIMIT ?""",
            match, limit,
        ) { rs ->
            val text = rs.getString("note_text")
            val source = NoteSource.entries.first { it.wire == rs.getString("source") }
            val snip = rs.getString("snip")
            NoteHit(
                entryKey = noteEntryKey(source, rs.getString("recording_key")),
                recordingKey = rs.getString("recording_key"),
                text = text,
                source = source,
                snippet = if (snip.isNullOrEmpty()) snippetFor(text, query) else snip,
            )
        }
    }

    private fun likeSearch(query: String, limit: Int): List<NoteHit> {
        val like = "%${query.trim().lowercase()}%"
        return connection.queryAll(
            """SELECT recordingKey AS recording_key, text AS note_text, 'story' AS source FROM song_stories WHERE lower(text) LIKE ?
               UNION ALL
               SELECT recordingKey AS recording_key, note AS note_text, 'memory_tag' AS source FROM memory_tags WHERE lower(note) LIKE ?
               LIMIT ?""",
            like, like, limit,
        ) { rs ->
            val text = rs.getString("note_text")
            val source = NoteSource.entries.first { it.wire == rs.getString("source") }
            NoteHit(noteEntryKey(source, rs.getString("recording_key")), rs.getString("recording_key"), text, source, snippetFor(text, query))
        }
    }

    // ── E2 raw stores (also used by the indexed services) ────────────
    internal fun getStory(key: String): SongStory? = connection.queryOne(
        "SELECT * FROM song_stories WHERE recordingKey = ?", key,
    ) { SongStory(it.getString("recordingKey"), it.getString("text"), it.getLong("createdAt"), it.getLong("updatedAt")) }

    internal fun putStory(story: SongStory) = connection.exec(
        "INSERT OR REPLACE INTO song_stories (recordingKey, text, createdAt, updatedAt) VALUES (?,?,?,?)",
        story.recordingKey, story.text, story.createdAt, story.updatedAt,
    )

    internal fun deleteStory(key: String) = connection.exec("DELETE FROM song_stories WHERE recordingKey = ?", key)

    internal fun allStories(): List<SongStory> = connection.queryAll("SELECT * FROM song_stories") {
        SongStory(it.getString("recordingKey"), it.getString("text"), it.getLong("createdAt"), it.getLong("updatedAt"))
    }

    internal fun getTag(id: String): MemoryTagRow? = connection.queryOne("SELECT * FROM memory_tags WHERE id = ?", id) { rs ->
        MemoryTagRow(rs.getString("id"), rs.getString("recordingKey"), rs.getObject("lat") as? Double,
            rs.getObject("lng") as? Double, rs.getLong("at"), rs.getString("photoUri"), rs.getString("note"))
    }

    internal fun putTag(tag: MemoryTagRow) = connection.exec(
        "INSERT OR REPLACE INTO memory_tags (id, recordingKey, lat, lng, at, photoUri, note) VALUES (?,?,?,?,?,?,?)",
        tag.id, tag.recordingKey, tag.lat, tag.lng, tag.at, tag.photoUri, tag.note,
    )

    internal fun deleteTag(id: String) = connection.exec("DELETE FROM memory_tags WHERE id = ?", id)

    internal fun allTags(): List<MemoryTagRow> = connection.queryAll("SELECT * FROM memory_tags") { rs ->
        MemoryTagRow(rs.getString("id"), rs.getString("recordingKey"), rs.getObject("lat") as? Double,
            rs.getObject("lng") as? Double, rs.getLong("at"), rs.getString("photoUri"), rs.getString("note"))
    }

    internal fun putBookmark(b: BookmarkRow) = connection.exec(
        "INSERT OR REPLACE INTO bookmarks (id, recordingKey, positionMs, note, createdAt) VALUES (?,?,?,?,?)",
        b.id, b.recordingKey, b.positionMs, b.note, b.createdAt,
    )

    internal fun deleteBookmark(id: String) = connection.exec("DELETE FROM bookmarks WHERE id = ?", id)

    internal fun bookmarksFor(key: String): List<BookmarkRow> = connection.queryAll("SELECT * FROM bookmarks WHERE recordingKey = ?", key) {
        BookmarkRow(it.getString("id"), it.getString("recordingKey"), it.getLong("positionMs"), it.getString("note"), it.getLong("createdAt"))
    }

    internal fun allBookmarks(): List<BookmarkRow> = connection.queryAll("SELECT * FROM bookmarks") {
        BookmarkRow(it.getString("id"), it.getString("recordingKey"), it.getLong("positionMs"), it.getString("note"), it.getLong("createdAt"))
    }

    internal fun putSnapshot(s: SessionSnapshotRow) = connection.exec(
        "INSERT OR REPLACE INTO session_snapshots (id, vibeLabel, seedTrackIds, startedAt, endedAt) VALUES (?,?,?,?,?)",
        s.id, s.vibeLabel, Json.encodeToString(s.seedTrackIds), s.startedAt, s.endedAt,
    )

    internal fun allSnapshots(): List<SessionSnapshotRow> = connection.queryAll("SELECT * FROM session_snapshots") { rs ->
        val raw = rs.getString("seedTrackIds")
        val ids = try {
            Json.decodeFromString<List<String>>(raw)
        } catch (t: Throwable) {
            DatabaseRuntime.degraded("appcontent.snapshotJson", t)
            emptyList()
        }
        SessionSnapshotRow(rs.getString("id"), rs.getString("vibeLabel"), ids, rs.getLong("startedAt"), rs.getLong("endedAt"))
    }

    internal fun deleteSnapshot(id: String) = connection.exec("DELETE FROM session_snapshots WHERE id = ?", id)

    internal companion object {
        val TABLE_STATEMENTS: List<String> = listOf(
            """CREATE TABLE IF NOT EXISTS song_stories (
                recordingKey TEXT PRIMARY KEY,
                text TEXT NOT NULL,
                createdAt INTEGER NOT NULL,
                updatedAt INTEGER NOT NULL
            )""",
            """CREATE TABLE IF NOT EXISTS bookmarks (
                id TEXT PRIMARY KEY,
                recordingKey TEXT NOT NULL,
                positionMs INTEGER NOT NULL,
                note TEXT NOT NULL DEFAULT '',
                createdAt INTEGER NOT NULL
            )""",
            "CREATE INDEX IF NOT EXISTS idx_bookmarks_track ON bookmarks(recordingKey)",
            """CREATE TABLE IF NOT EXISTS memory_tags (
                id TEXT PRIMARY KEY,
                recordingKey TEXT NOT NULL,
                lat REAL,
                lng REAL,
                at INTEGER NOT NULL,
                photoUri TEXT,
                note TEXT NOT NULL DEFAULT ''
            )""",
            "CREATE INDEX IF NOT EXISTS idx_memory_tags_track ON memory_tags(recordingKey)",
            """CREATE TABLE IF NOT EXISTS session_snapshots (
                id TEXT PRIMARY KEY,
                vibeLabel TEXT NOT NULL,
                seedTrackIds TEXT NOT NULL,
                startedAt INTEGER NOT NULL,
                endedAt INTEGER NOT NULL
            )""",
        )
        // The TS sketch writes `UNINDEXED(entry_key)`, which real SQLite
        // rejects with a parse error. FTS5's valid spelling is
        // `entry_key UNINDEXED` — identical semantics (entry_key is stored
        // but not tokenized), and the only form that actually creates the
        // index. Verified against sqlite-jdbc 3.50.3 (SQLite 3.50.3).
        internal const val FTS_SCHEMA: String =
            "CREATE VIRTUAL TABLE IF NOT EXISTS personal_notes_fts USING fts5(recording_key, note_text, source, entry_key UNINDEXED)"
    }
}
