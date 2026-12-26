package com.tsf.music.core.database

import com.tsf.music.core.model.Collection
import com.tsf.music.core.model.DailyMix
import com.tsf.music.core.model.ListeningStats
import com.tsf.music.core.model.META_OVERRIDES_CAP
import com.tsf.music.core.model.PlayCountEntry
import com.tsf.music.core.model.Playlist
import com.tsf.music.core.model.TopArtist
import com.tsf.music.core.model.Track
import com.tsf.music.core.model.WeeklyCrate
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Portable key/value seam. The shipped Android app backs this with
 * SharedPreferences/DataStore; JVM tests inject an in-memory implementation.
 * It deliberately contains no `java.sql` or Android types so this whole file
 * compiles unchanged in the Android library after the P0 migration.
 */
interface KeyValueStore {
    fun get(key: String): String?
    fun set(key: String, value: String)
    fun remove(key: String)
}

private val storeJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

/**
 * E4 — the complete `src/storage/store.ts` contract over [KeyValueStore].
 *
 * Every mutation is `@Synchronized` (the JVM twin of the TS `serialized()`
 * promise chain): rapid taps can never interleave and clobber each other.
 * Reads are synchronized too, so a read never observes a half-written list.
 */
class TsfStore(
    private val kv: KeyValueStore,
    private val now: () -> Long = { System.currentTimeMillis() },
) {
    private var playlistSeq = 0L

    // ── Raw JSON KV seam for app-owned MINDBEAT trust/session stores (#32) ──

    @Synchronized
    fun getRaw(key: String): String? = kv.get(key)

    @Synchronized
    fun putRaw(key: String, value: String) {
        kv.set(key, value)
    }

    @Synchronized
    fun removeRaw(key: String) {
        kv.remove(key)
    }

    private inline fun <reified T> read(key: String, fallback: T): T {
        val raw = kv.get(key)
        if (raw.isNullOrEmpty()) return fallback
        return try {
            storeJson.decodeFromString<T>(raw)
        } catch (t: Throwable) {
            // Corrupt payload is an honest no-op (G8), never a boot crash.
            DatabaseRuntime.degraded("store.read.$key", t)
            fallback
        }
    }

    private inline fun <reified T> write(key: String, value: T) {
        try {
            kv.set(key, storeJson.encodeToString(value))
        } catch (t: Throwable) {
            // Storage full is non-fatal in TS too (writeJSON's empty catch),
            // but here it is observable rather than silent.
            DatabaseRuntime.degraded("store.write.$key", t)
        }
    }

    // ── Metadata overrides (E4/E10) ────────────────────────────────────

    @Synchronized
    fun getMetaOverrides(): Map<String, MetaOverride> =
        normalizeMetaOverrides(read(StoreKeys.META_OVERRIDES, emptyMap()))

    @Synchronized
    fun saveMetaOverrides(overrides: Map<String, MetaOverride>) {
        write(StoreKeys.META_OVERRIDES, normalizeMetaOverrides(overrides))
    }

    // ── Favorites (cap 500, strip stale streamUrl, lazy genre backfill) ──

    @Synchronized
    fun getFavorites(): List<Track> = read(StoreKeys.FAVORITES, emptyList())

    @Synchronized
    fun isFavorite(track: Track): Boolean = getFavorites().any { it.id == track.id }

    @Synchronized
    fun toggleFavorite(track: Track): Boolean {
        val list = ArrayList(getFavorites())
        val idx = list.indexOfFirst { it.id == track.id }
        val nowFavorite: Boolean
        if (idx >= 0) {
            list.removeAt(idx)
            nowFavorite = false
        } else {
            // TS P2-4: a rescued YouTube row carries an IP-bound streamUrl
            // that expires in ~6h — stripping it forces tap-time re-resolution.
            list.add(0, track.copy(streamUrl = null))
            nowFavorite = true
        }
        write(StoreKeys.FAVORITES, list.take(StoreKeys.FAVORITES_CAP))
        return nowFavorite
    }

    @Synchronized
    fun backfillFavoriteGenre(trackId: String, genre: String): Boolean {
        if (trackId.isEmpty() || genre.isEmpty()) return false
        val list = ArrayList(getFavorites())
        val idx = list.indexOfFirst { it.id == trackId }
        if (idx < 0 || !list[idx].genre.isNullOrEmpty()) return false // never overwrite
        list[idx] = list[idx].copy(genre = genre)
        write(StoreKeys.FAVORITES, list.take(StoreKeys.FAVORITES_CAP))
        return true
    }

    // ── Recents (cap 50, dedupe by id, newest first) ────────────────────

    @Synchronized
    fun getRecents(): List<Track> = read(StoreKeys.RECENTS, emptyList())

    @Synchronized
    fun pushRecent(track: Track) {
        val kept = getRecents().filterNot { it.id == track.id }
        write(StoreKeys.RECENTS, (listOf(track) + kept).take(StoreKeys.RECENTS_CAP))
    }

    // ── Play counts (cap 300 by oldest lastAt) + honest stats ──────────

    @Synchronized
    fun getPlayCounts(): Map<String, PlayCountEntry> = read(StoreKeys.PLAY_COUNTS, emptyMap())

    @Synchronized
    fun incrementPlayCount(track: Track) {
        val all = LinkedHashMap(getPlayCounts())
        val stamp = now()
        val prior = all[track.id]
        all[track.id] = if (prior != null) {
            PlayCountEntry(prior.track, prior.count + 1, stamp)
        } else {
            PlayCountEntry(track, 1, stamp)
        }
        if (all.size > StoreKeys.PLAY_COUNTS_CAP) {
            all.entries.sortedBy { it.value.lastAt }
                .take(all.size - StoreKeys.PLAY_COUNTS_CAP)
                .forEach { all.remove(it.key) }
        }
        write(StoreKeys.PLAY_COUNTS, all)
    }

    @Synchronized
    fun getStats(): ListeningStats {
        val entries = getPlayCounts().values.toList()
        val byArtist = LinkedHashMap<String, Pair<Int, String?>>()
        for (e in entries) {
            val cur = byArtist[e.track.artist] ?: (0 to null)
            byArtist[e.track.artist] = Pair(
                cur.first + e.count,
                cur.second ?: e.track.artwork.takeIf { it.isNotEmpty() },
            )
        }
        val topArtists = byArtist.entries.map { TopArtist(it.key, it.value.first, it.value.second) }
            .sortedByDescending { it.plays }.take(8)
        val topTracks = entries.sortedByDescending { it.count }.take(10)
        val total = entries.sumOf { it.count }
        val seconds = entries.sumOf { it.count * (it.track.duration.takeIf { d -> d > 0 } ?: 210.0).toLong() }
        return ListeningStats(total, entries.size, topArtists, topTracks, Math.round(seconds / 60.0).toDouble())
    }

    // ── Recent searches (cap 12, trim, case-insensitive dedupe) ────────

    @Synchronized
    fun getRecentSearches(): List<String> = read(StoreKeys.RECENT_SEARCHES, emptyList())

    @Synchronized
    fun pushRecentSearch(query: String) {
        val q = query.trim()
        if (q.isEmpty()) return
        val kept = getRecentSearches().filterNot { it.equals(q, ignoreCase = true) }
        write(StoreKeys.RECENT_SEARCHES, (listOf(q) + kept).take(StoreKeys.RECENT_SEARCHES_CAP))
    }

    @Synchronized
    fun clearRecentSearches() = write(StoreKeys.RECENT_SEARCHES, emptyList<String>())

    // ── Playlists (+ pinnedAt) ─────────────────────────────────────────

    @Synchronized
    fun getPlaylists(): List<Playlist> = read(StoreKeys.PLAYLISTS, emptyList())

    @Synchronized
    fun savePlaylists(list: List<Playlist>) = write(StoreKeys.PLAYLISTS, list)

    @Synchronized
    fun createPlaylist(name: String, tracks: List<Track> = emptyList()): Playlist {
        // TS uses Math.random() for the suffix; determinism law G2 forbids
        // kotlin.random.Random, so a monotonic counter keeps ids unique and replayable.
        val playlist = Playlist(
            id = "pl-${now()}-${playlistSeq++}",
            name = name.takeIf { it.isNotBlank() }?.trim() ?: "New Playlist",
            createdAt = now(),
            tracks = tracks,
        )
        write(StoreKeys.PLAYLISTS, listOf(playlist) + getPlaylists())
        return playlist
    }

    @Synchronized
    fun renamePlaylist(id: String, name: String) {
        val list = getPlaylists().map { p ->
            if (p.id == id) p.copy(name = name.takeIf { it.isNotBlank() }?.trim() ?: p.name) else p
        }
        savePlaylists(list)
    }

    @Synchronized
    fun deletePlaylist(id: String) = savePlaylists(getPlaylists().filterNot { it.id == id })

    @Synchronized
    fun setPlaylistPinned(id: String, pinned: Boolean) = savePlaylists(
        getPlaylists().map { p ->
            if (p.id != id) p else p.copy(pinnedAt = if (pinned) now() else null)
        },
    )

    @Synchronized
    fun addTrackToPlaylist(playlistId: String, track: Track): Boolean {
        val list = ArrayList(getPlaylists())
        val idx = list.indexOfFirst { it.id == playlistId }
        if (idx < 0) return false
        val pl = list[idx]
        if (pl.tracks.any { it.id == track.id }) return true
        list[idx] = pl.copy(tracks = pl.tracks + track)
        savePlaylists(list)
        return true
    }

    @Synchronized
    fun removeTrackFromPlaylist(playlistId: String, trackId: String) = savePlaylists(
        getPlaylists().map { p ->
            if (p.id != playlistId) p else p.copy(tracks = p.tracks.filterNot { it.id == trackId })
        },
    )

    // ── Download index (files managed by DownloadManager) ──────────────

    @Synchronized
    fun getDownloadIndex(): List<Track> = read(StoreKeys.DOWNLOADS, emptyList())

    @Synchronized
    fun setDownloadIndex(tracks: List<Track>) = write(StoreKeys.DOWNLOADS, tracks)

    @Synchronized
    fun removeFromDownloadIndex(trackId: String): List<Track> {
        val next = getDownloadIndex().filterNot { it.id == trackId }
        setDownloadIndex(next)
        return next
    }

    // ── Home/chart caches (6h TTL), daily mixes, weekly crate ─────────

    @Synchronized
    fun getChartsCache(allowStale: Boolean = false): ChartsCache? {
        val cache = read<ChartsCache?>(StoreKeys.CHARTS_CACHE, null) ?: return null
        if (!allowStale && now() - cache.at > StoreKeys.CACHE_TTL_MS) return null
        return cache
    }

    @Synchronized
    fun setChartsCache(shelves: List<ChartShelf>) =
        write(StoreKeys.CHARTS_CACHE, ChartsCache(now(), shelves))

    @Synchronized
    fun getHomeFeedCache(allowStale: Boolean = false): HomeFeed? {
        val cache = read<HomeFeedCache?>(StoreKeys.HOME_FEED_CACHE, null) ?: return null
        if (!allowStale && now() - cache.at > StoreKeys.CACHE_TTL_MS) return null
        return cache.feed
    }

    @Synchronized
    fun setHomeFeedCache(feed: HomeFeed) =
        write(StoreKeys.HOME_FEED_CACHE, HomeFeedCache(now(), feed))

    @Synchronized
    fun getDailyMixCache(): List<DailyMix>? {
        val cache = read<DailyMixCache?>(StoreKeys.DAILY_MIXES, null) ?: return null
        return if (cache.date == todayKey() && cache.mixes.isNotEmpty()) cache.mixes else null
    }

    @Synchronized
    fun setDailyMixCache(mixes: List<DailyMix>) =
        write(StoreKeys.DAILY_MIXES, DailyMixCache(todayKey(), mixes))

    @Synchronized
    fun getWeeklyCrateCache(): WeeklyCrateCache? =
        read<WeeklyCrateCache?>(StoreKeys.WEEKLY_CRATE, null)
            ?.takeIf { it.crate.tracks.isNotEmpty() }

    @Synchronized
    fun setWeeklyCrateCache(cache: WeeklyCrateCache) = write(StoreKeys.WEEKLY_CRATE, cache)

    /**
     * Local calendar day key matching the TS `new Date().toDateString()`
     * string (e.g. "Thu Dec 25 2026") — `java.time` would need desugaring
     * on API 24/25, and a UTC key rolls over at the wrong local midnight.
     */
    private fun todayKey(): String {
        val format = java.text.SimpleDateFormat("EEE MMM dd yyyy", java.util.Locale.US)
        format.timeZone = java.util.TimeZone.getDefault()
        return format.format(java.util.Date(now()))
    }

    // ── Settings (raw nullable accessors; defaults owned by feature modules) ──

    @Synchronized
    fun getAutoplay(): Boolean = StoreDefaults.autoplay(read<Boolean?>(StoreKeys.AUTOPLAY, null))
    @Synchronized
    fun setAutoplay(on: Boolean) = write(StoreKeys.AUTOPLAY, on)

    @Synchronized
    fun getSmartShuffle(): Boolean = StoreDefaults.smartShuffle(read<Boolean?>(StoreKeys.SMART_SHUFFLE, null))
    @Synchronized
    fun setSmartShuffle(on: Boolean) = write(StoreKeys.SMART_SHUFFLE, on)

    @Synchronized
    fun getDataSaver(): Boolean = StoreDefaults.dataSaver(read<Boolean?>(StoreKeys.DATA_SAVER, null))
    @Synchronized
    fun setDataSaver(on: Boolean) = write(StoreKeys.DATA_SAVER, on)

    @Synchronized
    fun getReducedHaptics(): Boolean = StoreDefaults.reducedHaptics(read<Boolean?>(StoreKeys.REDUCED_HAPTICS, null))
    @Synchronized
    fun setReducedHaptics(on: Boolean) = write(StoreKeys.REDUCED_HAPTICS, on)

    /** Round-trip of the TS `HapticGenreMode` accessor (#4). */
    @Synchronized
    fun getHapticGenreMode(): String = StoreDefaults.hapticGenreMode(read<String?>(StoreKeys.HAPTIC_GENRE_MODE, null))
    @Synchronized
    fun setHapticGenreMode(mode: String) = write(StoreKeys.HAPTIC_GENRE_MODE, mode)

    @Synchronized
    fun getSmartVolume(): Boolean = StoreDefaults.smartVolume(read<Boolean?>(StoreKeys.SMART_VOLUME, null))
    @Synchronized
    fun setSmartVolume(on: Boolean) = write(StoreKeys.SMART_VOLUME, on)

    @Synchronized
    fun getCrossfadeSeconds(): Int = StoreDefaults.crossfade(read<Int?>(StoreKeys.CROSSFADE, null))
    @Synchronized
    fun setCrossfadeSeconds(seconds: Int) = write(StoreKeys.CROSSFADE, seconds)

    @Synchronized
    fun getPlaybackRate(): Double = StoreDefaults.playbackRate(read<Double?>(StoreKeys.PLAYBACK_RATE, null))
    @Synchronized
    fun setPlaybackRate(rate: Double) = write(StoreKeys.PLAYBACK_RATE, rate)

    // ── What's New (E12 / F10) ────────────────────────────────────────

    @Synchronized
    fun hasSeenWhatsNew(): Boolean = kv.get(StoreKeys.WHATS_NEW_SEEN) == "1"

    @Synchronized
    fun markWhatsNewSeen() = kv.set(StoreKeys.WHATS_NEW_SEEN, "1")

    @Synchronized
    fun hasDismissedWhatsNew(): Boolean = kv.get(StoreKeys.WHATS_NEW_DISMISSED) == "1"

    @Synchronized
    fun markWhatsNewDismissed() = kv.set(StoreKeys.WHATS_NEW_DISMISSED, "1")
}

private fun normalizeMetaOverrides(raw: Map<String, MetaOverride>): Map<String, MetaOverride> {
    if (raw.isEmpty()) return emptyMap()
    val clean = LinkedHashMap<String, MetaOverride>()
    for ((key, value) in raw) {
        val fields = MetaOverrides.sanitizeFields(
            value.title,
            value.artist,
            value.album,
            value.artwork,
        ) ?: continue
        clean[key] = fields.copy(updatedAt = value.updatedAt)
    }
    if (clean.size <= META_OVERRIDES_CAP) return clean
    val kept = LinkedHashMap<String, MetaOverride>()
    clean.entries.sortedBy { it.value.updatedAt }
        .drop(clean.size - META_OVERRIDES_CAP)
        .forEach { kept[it.key] = it.value }
    return kept
}

// Verbatim cache shapes from src/storage/store.ts (v5.3.0).
@Serializable
data class ChartsCache(
    val at: Long,
    val shelves: List<ChartShelf>,
)

@Serializable
data class ChartShelf(
    val collection: Collection,
    val tracks: List<Track>,
)

@Serializable
data class HomeFeedCache(
    val at: Long,
    val feed: HomeFeed,
)

@Serializable
data class HomeFeed(
    val newAlbums: List<Collection>,
    val featured: List<Collection>,
)

@Serializable
data class DailyMixCache(
    val date: String,
    val mixes: List<DailyMix>,
)

@Serializable
data class WeeklyCrateCache(
    val weekKey: String,
    val crate: WeeklyCrate,
    val prevIds: List<String>,
)
