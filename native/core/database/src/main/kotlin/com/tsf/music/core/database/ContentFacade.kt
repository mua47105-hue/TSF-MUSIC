package com.tsf.music.core.database

/**
 * E12 — the ONLY content API the app is allowed to call. [AppContentDb]'s
 * connection, raw SQL helpers and table methods are `internal`, so an app
 * module cannot touch `song_stories`/`bookmarks`/`memory_tags`/
 * `session_snapshots`/`personal_notes_fts` directly. All mutations stay
 * serialized inside the owning services.
 */
interface ContentStore {
    fun setStory(recordingKey: String, text: String, now: Long): SongStory?
    fun getStory(key: String): SongStory?
    fun listStories(): List<SongStory>
    fun removeStory(key: String): Boolean

    fun attachTag(recordingKey: String, at: Long, note: String): MemoryTagRow?
    fun listTags(recordingKey: String? = null): List<MemoryTagRow>
    fun removeTag(id: String): Boolean

    fun addBookmark(recordingKey: String, positionMs: Long, note: String, now: Long): BookmarkRow?
    fun listBookmarks(recordingKey: String? = null): List<BookmarkRow>
    fun removeBookmark(id: String): Boolean

    fun saveSnapshot(vibeLabel: String, seedTrackIds: List<String>, startedAt: Long, endedAt: Long): SessionSnapshotRow
    fun allSnapshots(): List<SessionSnapshotRow>
    fun deleteSnapshot(id: String)

    fun noteSearch(query: String, limit: Int = 8): List<NoteHit>
}

/** Real facade over one [AppContentDb]; no mocks, no alternate table paths. */
class ContentStoreImpl(db: AppContentDb) : ContentStore {
    private val stories = StoriesService(db)
    private val tags = MemoryTagsService(db)
    private val bookmarks = BookmarksService(db)
    private val snapshots = SessionSnapshotsService(db)
    private val content = db

    override fun setStory(recordingKey: String, text: String, now: Long) =
        stories.setStory(recordingKey, text, now)
    override fun getStory(key: String) = stories.getStory(key)
    override fun listStories() = stories.listStories()
    override fun removeStory(key: String) = stories.removeStory(key)

    override fun attachTag(recordingKey: String, at: Long, note: String) =
        tags.attach(recordingKey, at, note)
    override fun listTags(recordingKey: String?) = tags.list(recordingKey)
    override fun removeTag(id: String) = tags.remove(id)

    override fun addBookmark(recordingKey: String, positionMs: Long, note: String, now: Long) =
        bookmarks.add(recordingKey, positionMs, note, now)
    override fun listBookmarks(recordingKey: String?) = bookmarks.list(recordingKey)
    override fun removeBookmark(id: String) = bookmarks.remove(id)

    override fun saveSnapshot(vibeLabel: String, seedTrackIds: List<String>, startedAt: Long, endedAt: Long) =
        snapshots.save(vibeLabel, seedTrackIds, startedAt, endedAt)
    override fun allSnapshots() = snapshots.all()
    override fun deleteSnapshot(id: String) = snapshots.delete(id)

    override fun noteSearch(query: String, limit: Int) = content.noteSearch(query, limit)
}
