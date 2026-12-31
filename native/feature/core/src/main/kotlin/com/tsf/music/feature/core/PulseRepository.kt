package com.tsf.music.feature.core

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.tsf.music.core.model.Collection
import com.tsf.music.core.model.CollectionKind
import com.tsf.music.core.model.Playlist
import com.tsf.music.core.model.Track
import com.tsf.music.core.network.NetworkRuntime
import kotlinx.coroutines.CancellationException
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Host seam for the PULSE shell's persisted library/content state (#34).
 *
 * `:feature:core` owns composition and transient UI state. `:app` supplies an
 * adapter over the real `TsfStore`, `ContentStore`, `DownloadManager` and
 * palette extractor. With no repository injected, [DemoPulseAppRepository]
 * preserves the preview/demo defaults (including the honest in-memory
 * behavior) without pretending to be the shipped persistence layer.
 */
data class PulseShellSnapshot(
    val home: HomeData = DemoCatalog.homeData,
    val catalogTracks: List<Track> = DemoCatalog.tracks,
    val playlists: List<Playlist> = DemoCatalog.initialPlaylists,
    val favorites: List<Track> = emptyList(),
    val recents: List<Track> = DemoCatalog.tracks.take(4),
    val downloads: List<Track> = emptyList(),
    val crates: List<LibraryCrate>? = DemoCatalog.crates,
    val likedCollection: Collection = DemoCatalog.likedCollection,
    val artistAlbums: List<Collection> = DemoCatalog.artistAlbums,
)

interface PulseAppRepository {
    /** Initial synchronous hydration for the shell's first frame. */
    fun snapshot(): PulseShellSnapshot

    /**
     * F17/F23 async home hydration: persist/load feed + charts caches and
     * hydrate MINDBEAT shelves. Null means the host has no async hydrator.
     */
    suspend fun hydrateHome(force: Boolean = false): HomeData? = null

    /** Resolve a collection/album/artist route over the host catalog. */
    fun tracksForCollection(collection: Collection): List<Track>

    /**
     * F19 live smart crates: re-resolve the listener's ledger-backed crates
     * on demand. Null means the query could not open the ledger (honest
     * `crates-unavailable` row + retry); an empty list is a real empty result.
     */
    suspend fun refreshCrates(): List<LibraryCrate>? = snapshot().crates

    /**
     * F20 lazy collection loading: host-side fetch by kind (album ladder,
     * chart/playlist, artist catalog). Null means the host has no network
     * seam; an empty list is a real empty/failed result.
     */
    suspend fun loadCollectionTracks(collection: Collection): List<Track>? = null

    /** Persist resolved collection rows so reopening is instant (no-op by default). */
    fun cacheCollectionTracks(collection: Collection, tracks: List<Track>) {}

    /** F20 per-collection artist albums resolved with the catalog. */
    fun artistAlbumsFor(collection: Collection): List<Collection> = emptyList()

    /** Resolve liked tracks by the live favorite ids owned by the player. */
    fun favoriteTracks(favoriteIds: Set<String>): List<Track>

    /** Persist playlist mutations; return the created playlist or failure. */
    fun createPlaylist(name: String): Playlist?

    /** Persist a playlist with its initial rows (Wire save, #100). */
    fun createPlaylist(name: String, tracks: List<Track>): Playlist? = createPlaylist(name)
    fun renamePlaylist(playlistId: String, name: String): Boolean
    fun deletePlaylist(playlistId: String): Boolean
    fun removeTrackFromPlaylist(playlistId: String, trackId: String): Boolean
    fun setPlaylistPinned(playlistId: String, pinned: Boolean): Boolean

    /** Player memories (ContentStore memory tags mapped to UI rows). */
    fun memories(trackId: String): List<SongMemory>
    fun addMemory(trackId: String, note: String): List<SongMemory>?
    fun deleteMemory(trackId: String, memoryId: String): List<SongMemory>?

    /**
     * Track-aware memory/bookmark reads (#78): the full [Track] resolves a
     * stable recording key even when the track id is absent from the
     * persisted store index (search rows, network playlists, live queue).
     * Defaults fall back to the id-keyed path above.
     */
    fun memories(track: Track): List<SongMemory> = memories(track.id)
    fun addMemory(track: Track, note: String): List<SongMemory>? = addMemory(track.id, note)
    fun deleteMemory(track: Track, memoryId: String): List<SongMemory>? = deleteMemory(track.id, memoryId)

    /** Player bookmarks in seconds (ContentStore stores whole-second rows). */
    fun bookmarks(trackId: String): List<Double>
    fun saveBookmark(trackId: String, seconds: Double): List<Double>?
    fun deleteBookmark(trackId: String, seconds: Double): List<Double>?

    /** Track-aware bookmark paths (#78) — same key-resolution contract. */
    fun bookmarks(track: Track): List<Double> = bookmarks(track.id)
    fun saveBookmark(track: Track, seconds: Double): List<Double>? = saveBookmark(track.id, seconds)
    fun deleteBookmark(track: Track, seconds: Double): List<Double>? = deleteBookmark(track.id, seconds)

    /**
     * Offline download lifecycle; true only after a real persisted success.
     * #124: suspend + main-safe — hosts must not block the calling thread
     * while resolving/downloading/writing the file.
     */
    suspend fun downloadTrack(track: Track): Boolean

    /** Fallback-first palette extraction keyed by the wall's stable seed. */
    suspend fun paletteFor(seed: String, artworkUrl: String?): DynamicPalette
}

/**
 * Deterministic in-memory repository used by previews and default tests.
 * It models persistence for the duration of the instance so a test can
 * recreate [PulseApp] over the same repository without touching disk.
 */
class DemoPulseAppRepository(
    initial: PulseShellSnapshot = PulseShellSnapshot(),
    private val now: () -> Long = System::currentTimeMillis,
    private val downloadHandler: (Track) -> Boolean = { false },
    private val paletteLoader: suspend (seed: String, artworkUrl: String?) -> DynamicPalette = { seed, _ ->
        PaletteEngine.fallbackPalette(seed)
    },
) : PulseAppRepository {
    private val lock = Any()
    private val base = initial
    private var playlists = initial.playlists
    private var downloads = initial.downloads
    private var nextPlaylistNumber = 1
    private var nextMemoryNumber = 1
    private val memoriesByTrack = mutableMapOf<String, List<SongMemory>>()
    private val bookmarksByTrack = mutableMapOf<String, List<Double>>()

    override fun snapshot(): PulseShellSnapshot = synchronized(lock) {
        base.copy(playlists = playlists, downloads = downloads)
    }

    override suspend fun refreshCrates(): List<LibraryCrate>? = synchronized(lock) { base.crates }

    override fun artistAlbumsFor(collection: Collection): List<Collection> =
        if (collection.kind == CollectionKind.ARTIST) synchronized(lock) { base.artistAlbums } else emptyList()

    override fun tracksForCollection(collection: Collection): List<Track> {
        val tracks = base.catalogTracks
        return when {
            collection.id == "liked" -> tracks.take(4)
            collection.kind == CollectionKind.ARTIST ->
                tracks.filter { it.artist.equals(collection.title, ignoreCase = true) }
            collection.kind == CollectionKind.ALBUM ->
                tracks.filter { it.album.equals(collection.title, ignoreCase = true) }
            collection.id.contains("monsoon") ->
                tracks.filter { it.genre == "Bollywood" || it.genre == "Sufi" }
            collection.id.contains("lofi") ->
                tracks.filter { it.genre == "Lo-Fi" || it.genre == "Pop" }
            else -> tracks
        }
    }

    override fun favoriteTracks(favoriteIds: Set<String>): List<Track> {
        if (favoriteIds.isEmpty()) return emptyList()
        val ordered = LinkedHashMap<String, Track>()
        listOf(
            base.favorites,
            base.catalogTracks,
            base.playlists.flatMap { it.tracks },
            base.downloads,
        ).forEach { source ->
            source.forEach { track ->
                if (track.id in favoriteIds) ordered.putIfAbsent(track.id, track)
            }
        }
        return ordered.values.toList()
    }

    override fun createPlaylist(name: String): Playlist? {
        val clean = name.trim()
        if (clean.isEmpty()) return null
        return synchronized(lock) {
            while (playlists.any { it.id == "user-$nextPlaylistNumber" }) {
                nextPlaylistNumber += 1
            }
            val created = Playlist(
                id = "user-$nextPlaylistNumber",
                name = clean,
                createdAt = now(),
                tracks = emptyList(),
            )
            nextPlaylistNumber += 1
            playlists = playlists + created
            created
        }
    }

    override fun createPlaylist(name: String, tracks: List<Track>): Playlist? {
        val clean = name.trim()
        if (clean.isEmpty()) return null
        return synchronized(lock) {
            while (playlists.any { it.id == "user-$nextPlaylistNumber" }) {
                nextPlaylistNumber += 1
            }
            val created = Playlist(
                id = "user-$nextPlaylistNumber",
                name = clean,
                createdAt = now(),
                tracks = tracks,
            )
            nextPlaylistNumber += 1
            playlists = playlists + created
            created
        }
    }

    override fun renamePlaylist(playlistId: String, name: String): Boolean {
        val clean = name.trim()
        if (clean.isEmpty()) return false
        return synchronized(lock) {
            if (playlists.none { it.id == playlistId }) return@synchronized false
            playlists = playlists.map { playlist ->
                if (playlist.id == playlistId) playlist.copy(name = clean) else playlist
            }
            true
        }
    }

    override fun deletePlaylist(playlistId: String): Boolean = synchronized(lock) {
        if (playlists.none { it.id == playlistId }) return@synchronized false
        playlists = playlists.filterNot { it.id == playlistId }
        true
    }

    override fun removeTrackFromPlaylist(playlistId: String, trackId: String): Boolean =
        synchronized(lock) {
            if (playlists.none { it.id == playlistId }) return@synchronized false
            playlists = playlists.map { playlist ->
                if (playlist.id == playlistId) {
                    playlist.copy(tracks = CollectionSpec.removeTrack(playlist.tracks, trackId))
                } else {
                    playlist
                }
            }
            true
        }

    override fun setPlaylistPinned(playlistId: String, pinned: Boolean): Boolean =
        synchronized(lock) {
            if (playlists.none { it.id == playlistId }) return@synchronized false
            val stamp = if (pinned) now() else null
            playlists = playlists.map { playlist ->
                if (playlist.id == playlistId) playlist.copy(pinnedAt = stamp) else playlist
            }
            true
        }

    override fun memories(trackId: String): List<SongMemory> = synchronized(lock) {
        memoriesByTrack[trackId].orEmpty()
    }

    override fun addMemory(trackId: String, note: String): List<SongMemory>? {
        val clean = note.trim().take(PlayerSpec.MEMORY_MAX_NOTE_CHARS)
        if (trackId.isBlank() || clean.isEmpty()) return null
        return synchronized(lock) {
            val at = now()
            val entry = SongMemory(
                id = "mem-$at-${nextMemoryNumber++}",
                at = at,
                note = clean,
            )
            val next = memoriesByTrack[trackId].orEmpty() + entry
            memoriesByTrack[trackId] = next
            next
        }
    }

    override fun deleteMemory(trackId: String, memoryId: String): List<SongMemory>? =
        synchronized(lock) {
            val next = memoriesByTrack[trackId].orEmpty().filterNot { it.id == memoryId }
            memoriesByTrack[trackId] = next
            next
        }

    override fun bookmarks(trackId: String): List<Double> = synchronized(lock) {
        bookmarksByTrack[trackId].orEmpty().sorted()
    }

    override fun saveBookmark(trackId: String, seconds: Double): List<Double>? {
        if (trackId.isBlank() || !seconds.isFinite() || seconds < 0.0) return null
        val snappedMs = ProgressSpec.snapBookmarkPosition((seconds * 1000.0).roundToInt().toLong())
        val snapped = snappedMs / 1000.0
        return synchronized(lock) {
            val next = (bookmarksByTrack[trackId].orEmpty() + snapped).distinct().sorted()
            bookmarksByTrack[trackId] = next
            next
        }
    }

    override fun deleteBookmark(trackId: String, seconds: Double): List<Double>? {
        if (trackId.isBlank() || !seconds.isFinite()) return null
        return synchronized(lock) {
            val next = bookmarksByTrack[trackId].orEmpty().filterNot { abs(it - seconds) <= 0.5 }
            bookmarksByTrack[trackId] = next
            next
        }
    }

    override suspend fun downloadTrack(track: Track): Boolean {
        if (!downloadHandler(track)) return false
        synchronized(lock) {
            downloads = listOf(track) + downloads.filterNot { it.id == track.id }
        }
        return true
    }

    override suspend fun paletteFor(seed: String, artworkUrl: String?): DynamicPalette =
        paletteLoader(seed, artworkUrl)
}

/**
 * Fallback-first palette composition: paints the deterministic seeded palette
 * immediately, then applies the repository's extracted palette through
 * [PaletteLoadState]'s generation guard; failures keep the fallback.
 */
@Composable
internal fun rememberPulsePalette(
    seed: String,
    artworkUrl: String?,
    repository: PulseAppRepository,
): DynamicPalette {
    val loadState = remember(seed, artworkUrl, repository) { PaletteLoadState(seed) }
    var palette by remember(loadState) { mutableStateOf(loadState.palette) }
    LaunchedEffect(loadState, seed, artworkUrl, repository) {
        val token = loadState.begin(seed)
        palette = loadState.palette
        val loaded = try {
            repository.paletteFor(seed, artworkUrl?.takeIf { it.isNotBlank() })
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            NetworkRuntime.bestEffortFailure("pulse.palette", t)
            PaletteEngine.fallbackPalette(seed)
        }
        if (loadState.apply(token, loaded)) palette = loadState.palette
    }
    return palette
}
