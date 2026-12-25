package com.tsf.music.core.network

import kotlinx.coroutines.CancellationException

import com.tsf.music.core.model.Collection
import com.tsf.music.core.model.SafetyFilter
import com.tsf.music.core.model.Track
import com.tsf.music.core.model.countTwins
import com.tsf.music.core.model.creditSetOf
import com.tsf.music.core.model.nestedCredits
import com.tsf.music.core.model.primaryArtistOf
import com.tsf.music.core.model.recordingKey
import com.tsf.music.core.model.sameCredits
import com.tsf.music.core.model.titleKeyOf

/**
 * Endless home feed pager — exact port of `src/api/feed.ts` (A35).
 */

class FeedFetchers(
    val searchSongs: suspend (q: String, page: Int, signal: AbortSignal?) -> List<Track>,
    val searchAlbums: suspend (q: String, page: Int, signal: AbortSignal?) -> List<Collection>,
)

sealed class FeedBatch {
    abstract val kind: String

    data class Songs(val title: String, val songs: List<Track>) : FeedBatch() {
        override val kind: String get() = "songs"
    }

    data class Albums(val title: String, val albums: List<Collection>) : FeedBatch() {
        override val kind: String get() = "albums"
    }

    object Retry : FeedBatch() {
        override val kind: String get() = "retry"
    }
}

val SONG_QUERIES: List<String> = listOf(
    "top songs",
    "arijit singh",
    "punjabi hits",
    "romantic songs",
    "bollywood 2024",
    "party songs",
    "atif aslam",
    "sad songs",
    "dance hits",
    "kishore kumar",
    "lofi songs",
    "workout music",
    "shreya ghoshal",
    "sufi songs",
    "english hits",
    "a r rahman",
)

val ALBUM_QUERIES: List<String> = listOf(
    "hits",
    "romantic",
    "love",
    "party",
    "sad",
    "punjabi",
    "devotional",
    "dance",
    "acoustic",
    "workout",
    "classic",
    "instrumental",
)

const val MAX_LADDER_PASSES = 3
const val SONGS_PER_BATCH = 14
const val ALBUMS_PER_BATCH = 12
const val MIN_SONG_BATCH = 6
const val MIN_ALBUM_BATCH = 4
const val FETCH_PAGE_SIZE = 30

private fun titleCase(q: String): String =
    Regex("\\b\\w").replace(q) { it.value.uppercase() }

data class FeedOptions(
    val songQueries: List<String>? = null,
    val albumQueries: List<String>? = null,
    val songQueryGenerator: (() -> List<String>)? = null,
)

private data class LadderCursor(
    var queryIdx: Int = 0,
    var page: Int = 1,
    var queriesUsed: Int = 0,
)

private data class SeenBucket(
    val credits: Set<String>,
    val primary: String,
    val plays: Long?,
)

private sealed class PullOutcome<out T> {
    data class Fresh<T>(val rows: List<T>, val title: String) : PullOutcome<T>()
    object Error : PullOutcome<Nothing>()
    object None : PullOutcome<Nothing>()
}

class EndlessFeedPager(
    private val fetchers: FeedFetchers,
    opts: FeedOptions = FeedOptions(),
) {
    private var songCursor = LadderCursor()
    private var albumCursor = LadderCursor()
    private val songLadder: List<String> = opts.songQueries ?: SONG_QUERIES
    private val albumLadder: List<String> = opts.albumQueries ?: ALBUM_QUERIES
    private val songQueryGenerator: (() -> List<String>)? = opts.songQueryGenerator
    private var dynSongLadder: Pair<Int, List<String>>? = null
    private val seenSongIds = HashSet<String>()
    private val seenSongKeys = HashSet<String>()
    private val seenSongBuckets = HashMap<String, MutableList<SeenBucket>>()
    private val seenAlbumIds = HashSet<String>()
    private var lastWasSongs = false
    private var failures = 0
    private var exhausted = false

    private fun activeSongLadder(): List<String> {
        val gen = songQueryGenerator
        if (gen != null) {
            val current = dynSongLadder
            if (current == null || current.first != songCursor.queryIdx) {
                val dyn = try {
                    gen()
                } catch (caught: Throwable) {
                    if (caught is CancellationException) throw caught
                    emptyList()
                }
                val ladder = if (dyn.isNotEmpty()) dyn else songLadder
                dynSongLadder = songCursor.queryIdx to ladder
                return ladder
            }
            return current.second
        }
        return songLadder
    }

    val isExhausted: Boolean
        get() = exhausted

    private fun songLadderDone(): Boolean =
        songCursor.queriesUsed >= activeSongLadder().size * MAX_LADDER_PASSES

    private fun albumLadderDone(): Boolean =
        albumCursor.queriesUsed >= albumLadder.size * MAX_LADDER_PASSES

    private fun seenRecording(t: Track): Boolean {
        if (seenSongKeys.contains(recordingKey(t))) return true
        val bucket = seenSongBuckets[titleKeyOf(t.title)] ?: return false
        val credits = creditSetOf(t.artist, t.artistsFull)
        val primary = primaryArtistOf(t.artist, t.artistsFull)
        return bucket.any { seen ->
            nestedCredits(seen.credits, credits) &&
                (sameCredits(seen.credits, credits, seen.primary, primary) ||
                    countTwins(seen.plays, t.playCount))
        }
    }

    private fun registerRecording(t: Track) {
        seenSongKeys.add(recordingKey(t))
        val title = titleKeyOf(t.title)
        if (title.isEmpty()) return
        val bucket = seenSongBuckets.getOrPut(title) { ArrayList() }
        bucket.add(
            SeenBucket(
                credits = creditSetOf(t.artist, t.artistsFull),
                primary = primaryArtistOf(t.artist, t.artistsFull),
                plays = t.playCount,
            ),
        )
    }

    private suspend fun pullSongs(
        signal: AbortSignal?,
        maxAttempts: Int,
        minRows: Int,
    ): PullOutcome<Track> {
        for (attempt in 0 until maxAttempts) {
            if (songLadderDone()) return PullOutcome.None
            val activeLadder = activeSongLadder()
            val q = activeLadder[songCursor.queryIdx % activeLadder.size]
            val page = try {
                fetchers.searchSongs(q, songCursor.page, signal)
            } catch (caught: Throwable) {
                if (caught is CancellationException) throw caught
                return PullOutcome.Error
            }
            val rows = SafetyFilter.filterClean(page)
            val freshRows = ArrayList<Track>()
            for (r in rows) {
                if (seenSongIds.contains(r.id)) continue
                if (seenRecording(r)) continue
                seenSongIds.add(r.id)
                registerRecording(r)
                freshRows.add(r)
            }
            if (freshRows.size >= minRows) {
                songCursor.page += 1
                // #123: a productive page is real paging work; retire it
                // against the bounded ladder budget so the feed is finite.
                songCursor.queriesUsed += 1
                return PullOutcome.Fresh(freshRows, titleCase(q))
            }
            songCursor.queryIdx += 1
            songCursor.page = 1
            songCursor.queriesUsed += 1
        }
        return PullOutcome.None
    }

    private suspend fun pullAlbums(
        signal: AbortSignal?,
        maxAttempts: Int,
        minRows: Int,
    ): PullOutcome<Collection> {
        for (attempt in 0 until maxAttempts) {
            if (albumLadderDone()) return PullOutcome.None
            val q = albumLadder[albumCursor.queryIdx % albumLadder.size]
            val page = try {
                fetchers.searchAlbums(q, albumCursor.page, signal)
            } catch (caught: Throwable) {
                if (caught is CancellationException) throw caught
                return PullOutcome.Error
            }
            val freshRows = ArrayList<Collection>()
            for (r in page) {
                if (seenAlbumIds.contains(r.id)) continue
                seenAlbumIds.add(r.id)
                freshRows.add(r)
            }
            if (freshRows.size >= minRows) {
                albumCursor.page += 1
                // #123: productive album pages consume the same ladder
                // budget as dry ones so a non-empty fixture always terminates.
                albumCursor.queriesUsed += 1
                return PullOutcome.Fresh(freshRows, titleCase(q))
            }
            albumCursor.queryIdx += 1
            albumCursor.page = 1
            albumCursor.queriesUsed += 1
        }
        return PullOutcome.None
    }

    suspend fun next(signal: AbortSignal? = null): FeedBatch? {
        if (exhausted) return null
        if (songLadderDone() && albumLadderDone()) {
            exhausted = true
            return null
        }
        if (failures >= 2) {
            failures = 0
            return FeedBatch.Retry
        }
        val firstSongs = !lastWasSongs
        var songs: FeedBatch.Songs? = null
        var albums: FeedBatch.Albums? = null
        var errored = false

        suspend fun pullSongsBatch(): FeedBatch.Songs? {
            return when (val pulled = pullSongs(signal, 2, MIN_SONG_BATCH)) {
                is PullOutcome.Fresh -> FeedBatch.Songs(pulled.title, pulled.rows.take(SONGS_PER_BATCH))
                is PullOutcome.Error -> {
                    errored = true
                    null
                }
                PullOutcome.None -> null
            }
        }

        suspend fun pullAlbumsBatch(): FeedBatch.Albums? {
            return when (val pulled = pullAlbums(signal, 2, MIN_ALBUM_BATCH)) {
                is PullOutcome.Fresh -> FeedBatch.Albums("More albums to explore", pulled.rows.take(ALBUMS_PER_BATCH))
                is PullOutcome.Error -> {
                    errored = true
                    null
                }
                PullOutcome.None -> null
            }
        }

        if (firstSongs) {
            songs = pullSongsBatch()
            if (songs == null) albums = pullAlbumsBatch()
        } else {
            albums = pullAlbumsBatch()
            if (albums == null) songs = pullSongsBatch()
        }

        val batch: FeedBatch? = songs ?: albums
        if (batch != null) {
            lastWasSongs = batch.kind == "songs"
            failures = 0
            return batch
        }
        failures += 1
        if (failures >= 2) {
            failures = 0
            return FeedBatch.Retry
        }
        if (!errored && songLadderDone() && albumLadderDone()) {
            exhausted = true
            return null
        }
        return FeedBatch.Retry
    }

    fun prime(songs: List<Track> = emptyList(), albums: List<Collection> = emptyList()) {
        for (t in songs) {
            seenSongIds.add(t.id)
            registerRecording(t)
        }
        for (c in albums) seenAlbumIds.add(c.id)
    }
}
