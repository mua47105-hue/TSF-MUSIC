package com.tsf.music.core.database

import com.tsf.music.core.model.BookmarkLimits
import com.tsf.music.core.model.MemoryTagLimits
import com.tsf.music.core.model.SessionMemoryLimits
import com.tsf.music.core.model.StoryLimits

/**
 * E5–E8/E12 — pure services over [AppContentDb]. Every mutation is
 * serialized (a JVM monitor, the Kotlin twin of the TS promise chain), so
 * rapid taps never interleave. Every write keeps the notes index in sync,
 * including counted LRU evictions (never the row just saved).
 */
class StoriesService(private val db: AppContentDb) {
    @Synchronized
    fun setStory(recordingKey: String, text: String, now: Long): SongStory? {
        val clean = ContentSanitizer.storyText(text)
        if (recordingKey.isEmpty() || clean.isEmpty()) return null
        val existing = db.getStory(recordingKey)
        val story = SongStory(recordingKey, clean, existing?.createdAt ?: now, now)
        db.putStory(story)
        db.noteUpsert(NoteEntry(noteEntryKey(NoteSource.STORY, recordingKey), recordingKey, clean, NoteSource.STORY))
        val all = db.allStories()
        if (all.size > StoryLimits.cap) {
            var excess = all.size - StoryLimits.cap
            for (victim in all.sortedBy { it.updatedAt }) {
                if (excess <= 0) break
                if (victim.recordingKey == recordingKey) continue
                db.deleteStory(victim.recordingKey)
                db.noteRemove(noteEntryKey(NoteSource.STORY, victim.recordingKey))
                excess--
            }
        }
        return story
    }

    @Synchronized
    fun getStory(key: String): SongStory? = try {
        db.getStory(key)
    } catch (t: Throwable) {
        DatabaseRuntime.degraded("stories.get", t)
        null
    }

    @Synchronized
    fun removeStory(key: String): Boolean {
        if (key.isEmpty()) return false
        val had = db.getStory(key) != null
        db.deleteStory(key)
        db.noteRemove(noteEntryKey(NoteSource.STORY, key))
        return had
    }

    fun listStories(): List<SongStory> = try {
        db.allStories().sortedByDescending { it.updatedAt }
    } catch (t: Throwable) {
        DatabaseRuntime.degraded("stories.list", t)
        emptyList()
    }

    fun count(): Int = db.allStories().size
}

class MemoryTagsService(private val db: AppContentDb) {
    @Synchronized
    fun attach(recordingKey: String, at: Long, note: String): MemoryTagRow? {
        val clean = ContentSanitizer.memoryNote(note)
        if (recordingKey.isEmpty() || clean.isEmpty()) return null
        val id = memoryTagId(recordingKey, at)
        val existing = db.getTag(id)
        val tag = MemoryTagRow(id, recordingKey, null, null, existing?.at ?: maxOf(0L, at), null, clean)
        db.putTag(tag)
        db.noteUpsert(NoteEntry(noteEntryKey(NoteSource.MEMORY_TAG, id), recordingKey, clean, NoteSource.MEMORY_TAG))
        val all = db.allTags()
        if (all.size > MemoryTagLimits.cap) {
            var excess = all.size - MemoryTagLimits.cap
            for (victim in all.sortedBy { it.at }) {
                if (excess <= 0) break
                if (victim.id == id) continue
                db.deleteTag(victim.id)
                db.noteRemove(noteEntryKey(NoteSource.MEMORY_TAG, victim.id))
                excess--
            }
        }
        return db.getTag(id) ?: tag
    }

    fun list(recordingKey: String? = null): List<MemoryTagRow> = try {
        val all = db.allTags()
        (if (recordingKey == null) all else all.filter { it.recordingKey == recordingKey })
            .sortedByDescending { it.at }
    } catch (t: Throwable) {
        DatabaseRuntime.degraded("tags.list", t)
        emptyList()
    }

    @Synchronized
    fun remove(id: String): Boolean {
        if (id.isEmpty()) return false
        val had = db.getTag(id) != null
        db.deleteTag(id)
        db.noteRemove(noteEntryKey(NoteSource.MEMORY_TAG, id))
        return had
    }

    fun count(): Int = db.allTags().size
}

class BookmarksService(private val db: AppContentDb) {
    @Synchronized
    fun add(recordingKey: String, positionMs: Long, note: String, now: Long): BookmarkRow? {
        if (recordingKey.isEmpty() || positionMs < 0) return null
        val id = bookmarkIdOf(recordingKey, positionMs)
        val existing = db.allBookmarks().firstOrNull { it.id == id }
        val row = BookmarkRow(id, recordingKey, snapBookmarkPosition(positionMs), ContentSanitizer.bookmarkNote(note), existing?.createdAt ?: now)
        db.putBookmark(row)
        val mine = db.bookmarksFor(recordingKey).sortedBy { it.createdAt }
        if (mine.size > BookmarkLimits.perTrackCap) {
            var excess = mine.size - BookmarkLimits.perTrackCap
            for (victim in mine) {
                if (excess <= 0) break
                if (victim.id == id) continue
                db.deleteBookmark(victim.id)
                excess--
            }
        }
        val all = db.allBookmarks().sortedBy { it.createdAt }
        if (all.size > BookmarkLimits.totalCap) {
            var excess = all.size - BookmarkLimits.totalCap
            for (victim in all) {
                if (excess <= 0) break
                if (victim.id == id) continue
                db.deleteBookmark(victim.id)
                excess--
            }
        }
        return row
    }

    fun list(recordingKey: String? = null): List<BookmarkRow> = try {
        (if (recordingKey == null) db.allBookmarks() else db.bookmarksFor(recordingKey))
            .sortedBy { it.positionMs }
    } catch (t: Throwable) {
        DatabaseRuntime.degraded("bookmarks.list", t)
        emptyList()
    }

    @Synchronized
    fun remove(id: String): Boolean {
        if (id.isEmpty()) return false
        val had = db.allBookmarks().any { it.id == id }
        db.deleteBookmark(id)
        return had
    }

    fun count(): Int = db.allBookmarks().size
}

class SessionSnapshotsService(private val db: AppContentDb) {
    @Synchronized
    fun save(vibeLabel: String, seedTrackIds: List<String>, startedAt: Long, endedAt: Long): SessionSnapshotRow {
        val row = SessionSnapshotRow(
            id = endedAt.toString(),
            vibeLabel = vibeLabel,
            seedTrackIds = seedTrackIds.take(SessionMemoryLimits.maxSeedTracks),
            startedAt = startedAt,
            endedAt = endedAt,
        )
        db.putSnapshot(row)
        val all = db.allSnapshots().sortedBy { it.endedAt }
        if (all.size > SessionMemoryLimits.maxSnapshots) {
            all.take(all.size - SessionMemoryLimits.maxSnapshots).forEach { db.deleteSnapshot(it.id) }
        }
        return row
    }

    fun all(): List<SessionSnapshotRow> = db.allSnapshots()

    fun delete(id: String) = db.deleteSnapshot(id)
}
