package com.tsf.music

import com.tsf.music.core.database.ChartShelf
import com.tsf.music.core.database.ContentStore
import com.tsf.music.core.database.DownloadManager
import com.tsf.music.core.database.HomeFeed
import com.tsf.music.core.database.TsfStore
import com.tsf.music.core.database.WeeklyCrateCache
import com.tsf.music.core.mindbeat.SmartFoldersResult
import com.tsf.music.core.model.Collection
import com.tsf.music.core.model.CollectionKind
import com.tsf.music.core.model.DailyMix
import com.tsf.music.core.model.Playlist
import com.tsf.music.core.model.SafetyFilter
import com.tsf.music.core.model.Track
import com.tsf.music.core.model.WeeklyCrate
import com.tsf.music.core.model.recordingKey
import com.tsf.music.core.network.NetworkRuntime
import com.tsf.music.core.network.collectionIsClean
import com.tsf.music.core.network.getAlbumTracks
import com.tsf.music.core.network.getArtistCatalog
import com.tsf.music.core.network.getArtistTracks
import com.tsf.music.core.network.getCharts
import com.tsf.music.core.network.getCollectionTracks
import com.tsf.music.core.network.getHomepageFeed
import com.tsf.music.core.network.primaryArtistName
import com.tsf.music.core.network.searchSaavn
import com.tsf.music.feature.core.DynamicPalette
import com.tsf.music.feature.core.HomeBecause
import com.tsf.music.feature.core.HomeData
import com.tsf.music.feature.core.HttpArtworkPixelSource
import com.tsf.music.feature.core.LibraryCrate
import com.tsf.music.feature.core.PaletteEngine
import com.tsf.music.feature.core.PaletteExtractor
import com.tsf.music.feature.core.PulseAppRepository
import com.tsf.music.feature.core.PulseShellSnapshot
import com.tsf.music.feature.core.SongMemory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.min

/**
 * #95 — MINDBEAT home shelf producers handed to the repository by the app
 * container. Production wires the real `Mindbeat` facade; tests can inject
 * deterministic shelves.
 */
class MindbeatShelves(
    val dailyMixes: suspend () -> List<DailyMix> = { emptyList() },
    val weeklyCrate: suspend (force: Boolean) -> WeeklyCrate? = { null },
    val onTheRise: suspend () -> List<Track> = { emptyList() },
    /** F19 — live smart-folder query for Library crates (null = unavailable). */
    val smartFolders: suspend () -> SmartFoldersResult? = { null },
)

/**
 * #34 — app-side [PulseAppRepository] over the real `:core:database`
 * primitives. Every playlist mutation, favorite, recent, download, memory,
 * bookmark and palette extraction is persisted through [TsfStore],
 * [ContentStore], [DownloadManager] and [PaletteExtractor]; nothing is kept
 * in transient UI maps.
 *
 * Home/library rails hydrate exclusively from the persisted store rows
 * (favorites, recents, playlists, downloads, charts cache, home-feed cache,
 * play-count stats). An empty store renders an honest empty shell — this
 * repository never falls back to demo catalog rows.
 */
class TsfPulseRepository(
    private val store: TsfStore,
    private val content: ContentStore,
    private val downloads: DownloadManager,
    private val userName: () -> String? = { null },
    private val now: () -> Long = System::currentTimeMillis,
    private val paletteExtractor: PaletteExtractor = PaletteExtractor(HttpArtworkPixelSource()),
    private val shelves: MindbeatShelves = MindbeatShelves(),
    /** D42: fires when a FORCE home refresh actually rebuilt the weekly crate. */
    private val onCrateGenerated: () -> Unit = {},
) : PulseAppRepository {

    private val lock = Any()
    private val knownTracks = LinkedHashMap<String, Track>()
    private val chartTracks = LinkedHashMap<String, List<Track>>()
    private val loadedCollections = LinkedHashMap<String, List<Track>>()
    private val loadedArtistAlbums = LinkedHashMap<String, List<Collection>>()
    private var cachedCrates: List<LibraryCrate>? = null
    private var hydratedRise: List<Track> = emptyList()

    private fun record(track: Track) {
        synchronized(lock) { knownTracks.putIfAbsent(track.id, track) }
    }

    private fun refreshCatalogIndex() {
        // #154: read the persisted store outside the lock, then publish the
        // rebuilt index under the single shared monitor. Preserve entries
        // added by concurrent `record()`/collection mutations while the
        // store snapshot was being read so a refresh never drops them.
        val existingBeforeRead = synchronized(lock) { knownTracks.toMap() }
        val favs = store.getFavorites()
        val recents = store.getRecents()
        val playlists = store.getPlaylists()
        val downloaded = store.getDownloadIndex()
        val shelves = store.getChartsCache(allowStale = true)?.shelves ?: emptyList()
        val feed = store.getHomeFeedCache(allowStale = true)
        val allTracks = ArrayList<Track>()
        allTracks.addAll(favs)
        allTracks.addAll(recents)
        allTracks.addAll(downloaded)
        for (playlist in playlists) allTracks.addAll(playlist.tracks)
        for (shelf in shelves) allTracks.addAll(shelf.tracks)
        val newKnown = LinkedHashMap<String, Track>()
        for (track in allTracks) {
            if (!newKnown.containsKey(track.id)) newKnown[track.id] = track
        }
        val newCharts = LinkedHashMap<String, List<Track>>()
        for (shelf in shelves) newCharts[shelf.collection.id] = shelf.tracks
        val feedNewAlbums: List<Collection> = feed?.newAlbums ?: emptyList()
        val feedFeatured: List<Collection> = feed?.featured ?: emptyList()
        for (album in feedNewAlbums + feedFeatured) {
            // #78: only record chart entries that actually carry rows — an
            // empty entry would shadow the kind-based fallback forever.
            val current: List<Track> = newCharts[album.id] ?: emptyList()
            if (current.isNotEmpty()) newCharts[album.id] = current
        }
        synchronized(lock) {
            for ((id, track) in knownTracks) {
                if (!existingBeforeRead.containsKey(id)) newKnown.putIfAbsent(id, track)
            }
            knownTracks.clear()
            knownTracks.putAll(newKnown)
            chartTracks.clear()
            chartTracks.putAll(newCharts)
        }
    }

    private fun trackById(trackId: String): Track? {
        synchronized(lock) { knownTracks[trackId] }?.let { return it }
        refreshCatalogIndex()
        return synchronized(lock) { knownTracks[trackId] }
    }

    private fun catalogTracks(): List<Track> {
        refreshCatalogIndex()
        return synchronized(lock) { knownTracks.values.toList() }
    }

    override fun snapshot(): PulseShellSnapshot {
        val favorites = store.getFavorites()
        val recents = store.getRecents()
        val playlists = store.getPlaylists()
        val downloaded = store.getDownloadIndex()
        val chartsCache = store.getChartsCache(allowStale = true)
        val feedCache = store.getHomeFeedCache(allowStale = true)
        val realCollections = (
            chartsCache?.shelves?.map { it.collection }.orEmpty() +
                feedCache?.newAlbums.orEmpty() +
                feedCache?.featured.orEmpty()
            ).distinctBy { it.id }
        val realTracks = catalogTracks()
        // #34 — persisted rows only. Empty caches render honest empty rails;
        // popular artists hydrate from real play counts, never a demo list.
        // #95 — daily mixes / weekly crate come from the persisted caches
        // (written by hydrateHome), onTheRise from the hydrated MINDBEAT
        // shelf, and because from the real recents/favorites/play-count mix.
        val home = HomeData(
            userName = userName()?.takeIf { it.isNotBlank() } ?: "Reader",
            dailyMixes = store.getDailyMixCache().orEmpty(),
            weeklyCrate = store.getWeeklyCrateCache()?.crate,
            onTheRise = synchronized(lock) { hydratedRise },
            because = becauseEntries(),
            trending = chartsCache?.shelves?.flatMap { it.tracks }
                ?.distinctBy { it.id }
                ?.takeIf { it.isNotEmpty() }
                ?: emptyList(),
            recents = recents,
            favorites = favorites,
            popularArtists = store.getStats().topArtists,
            charts = realCollections,
        )
        return PulseShellSnapshot(
            home = home,
            catalogTracks = realTracks,
            playlists = playlists,
            favorites = favorites,
            recents = recents,
            downloads = downloaded,
            crates = synchronized(lock) { cachedCrates },
            likedCollection = LIKED_COLLECTION,
            // F20 — artist albums are resolved per artist catalog at load time,
            // never synthesized from the global local catalog.
            artistAlbums = emptyList(),
        )
    }

    /**
     * F19 — live smart crates over the real MINDBEAT ledger. The four folders
     * map to TS-identical keys/copy; a failed ledger read returns null so the
     * shell shows the honest `crates-unavailable` row with retry.
     */
    override suspend fun refreshCrates(): List<LibraryCrate>? {
        val result = try {
            withContext(Dispatchers.IO) { shelves.smartFolders() }
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            NetworkRuntime.bestEffortFailure("pulse.repository.crates", t)
            null
        }
        if (result == null) {
            synchronized(lock) { cachedCrates = null }
            return null
        }
        return smartFoldersToCrates(result).also { crates ->
            synchronized(lock) {
                cachedCrates = crates
                for (track in crates.flatMap { it.tracks }) knownTracks.putIfAbsent(track.id, track)
            }
        }
    }

    /**
     * #95 — async Home hydration: fetch the live JioSaavn charts + homepage
     * feed and persist them through [TsfStore.setChartsCache] /
     * [TsfStore.setHomeFeedCache], then hydrate the MINDBEAT daily mixes,
     * weekly crate, on-the-rise and "Because You Listened" rails.
     */
    override suspend fun hydrateHome(force: Boolean): HomeData? = withContext(Dispatchers.IO) {
        refreshHomeFeedCache()
        refreshChartsCache()
        val mixes = hydrateDailyMixes()
        val crate = hydrateWeeklyCrate(force)
        val rise = hydrateOnTheRise()
        snapshot().home.copy(
            dailyMixes = mixes,
            weeklyCrate = crate,
            onTheRise = rise,
            because = becauseEntries(),
        )
    }

    private suspend fun refreshHomeFeedCache() {
        val remote = try {
            getHomepageFeed()
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            NetworkRuntime.bestEffortFailure("pulse.repository.home.feed", t)
            return
        }
        val newAlbums = remote.newAlbums.filter { collectionIsClean(it) }.take(12)
        val featured = remote.featured.filter { collectionIsClean(it) }.take(12)
        // TS parity: only replace the persisted feed when at least one rail
        // came back non-empty; an offline/failed fetch keeps the old cache.
        if (newAlbums.isNotEmpty() || featured.isNotEmpty()) {
            store.setHomeFeedCache(HomeFeed(newAlbums = newAlbums, featured = featured))
        }
    }

    private suspend fun refreshChartsCache() {
        val charts = try {
            getCharts().filter { collectionIsClean(it) }.take(6)
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            NetworkRuntime.bestEffortFailure("pulse.repository.home.charts", t)
            return
        }
        if (charts.isEmpty()) return
        val shelves = charts.map { chart ->
            val tracks = try {
                SafetyFilter.filterClean(getCollectionTracks(chart.id)).distinctBy { it.id }
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                NetworkRuntime.bestEffortFailure("pulse.repository.home.chartTracks", t)
                emptyList()
            }
            ChartShelf(chart, tracks)
        }
        store.setChartsCache(shelves)
    }

    private suspend fun hydrateDailyMixes(): List<DailyMix> {
        val fromMindbeat = try {
            shelves.dailyMixes()
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            NetworkRuntime.bestEffortFailure("pulse.repository.home.mixes", t)
            emptyList()
        }
        if (fromMindbeat.isNotEmpty()) {
            store.setDailyMixCache(fromMindbeat)
            return fromMindbeat
        }
        store.getDailyMixCache()?.takeIf { it.isNotEmpty() }?.let { return it }
        val artists = topArtistNames(3).filter { it.length > 1 }
        if (artists.isEmpty()) return emptyList()
        val pools = artists.map { artist ->
            try {
                getArtistTracks(artist, 12).distinctBy { it.id }
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                NetworkRuntime.bestEffortFailure("pulse.repository.home.mixes.search", t)
                emptyList()
            }
        }
        val mixes = artists.mapIndexed { i, artist ->
            val own = pools[i].take(7)
            val others = pools
                .filterIndexed { j, _ -> j != i }
                .flatten()
                .filter { it.artist != artist }
                .distinctBy { it.id }
                .take(3)
            val tracks = (own + others).distinctBy { it.id }
            DailyMix(
                id = "mix-$i-${artist.lowercase().replace(Regex("\\s+"), "-")}",
                title = "Daily Mix ${i + 1}",
                subtitle = (listOf(artist) + tracks.drop(7).map { it.artist }.distinct())
                    .take(2)
                    .joinToString(", "),
                artwork = tracks.firstOrNull()?.artwork.orEmpty(),
                tracks = tracks,
            )
        }.filter { it.tracks.size >= 3 }
        if (mixes.isNotEmpty()) store.setDailyMixCache(mixes)
        return mixes
    }

    private suspend fun hydrateWeeklyCrate(force: Boolean): WeeklyCrate? {
        val crate = try {
            shelves.weeklyCrate(force)
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            NetworkRuntime.bestEffortFailure("pulse.repository.home.crate", t)
            null
        }
        if (crate != null) {
            store.setWeeklyCrateCache(
                WeeklyCrateCache(
                    weekKey = crate.weekKey,
                    crate = crate,
                    prevIds = crate.tracks.map { it.id },
                ),
            )
            // D42: only a fresh force refresh that rebuilt a crate fires;
            // silent hydrated cache loads never do.
            if (force) onCrateGenerated()
            return crate
        }
        return store.getWeeklyCrateCache()?.crate
    }

    private suspend fun hydrateOnTheRise(): List<Track> {
        val rise = try {
            shelves.onTheRise()
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            NetworkRuntime.bestEffortFailure("pulse.repository.home.rise", t)
            emptyList()
        }
        synchronized(lock) { hydratedRise = rise }
        return rise
    }

    /** TS `getTopArtists`: recents + favorites + play counts weighted. */
    private fun topArtistNames(limit: Int): List<String> {
        val weight = LinkedHashMap<String, Int>()
        fun bump(artist: String?, by: Int) {
            val clean = artist?.trim().orEmpty()
            if (clean.isEmpty() || clean == "Unknown artist") return
            weight[clean] = (weight[clean] ?: 0) + by
        }
        store.getRecents().forEachIndexed { i, track -> bump(track.artist, 8 - min(i, 6)) }
        store.getFavorites().forEach { bump(it.artist, 5) }
        store.getPlayCounts().values.forEach { bump(it.track.artist, it.count * 2) }
        return weight.entries
            .sortedByDescending { it.value }
            .take(limit)
            .map { it.key }
    }

    private fun becauseEntries(): List<HomeBecause> {
        val recents = store.getRecents()
        return topArtistNames(2)
            .filter { it.isNotEmpty() }
            .map { artist ->
                HomeBecause(
                    artist = artist,
                    seedTrack = recents.firstOrNull { it.artist == artist },
                )
            }
    }

    private fun smartFoldersToCrates(result: SmartFoldersResult): List<LibraryCrate> = listOf(
        LibraryCrate("heavy", "Heavy Rotation", result.heavyRotation),
        LibraryCrate("forgotten", "Forgotten Gems", result.forgottenGems),
        LibraryCrate("graveyard", "The Graveyard", result.graveyard),
        LibraryCrate("rescued", "Recently Rescued", result.recentlyRescued),
    )

    private fun artistCreditMatches(rowArtist: String, target: String): Boolean {
        val a = rowArtist.lowercase().trim()
        val t = target.lowercase().trim()
        if (a.isEmpty() || t.isEmpty()) return false
        if (a == t || a.contains(t)) return true
        val primary = t.split(",").firstOrNull()
            ?.split(" feat")?.firstOrNull()
            ?.split(" ft.")?.firstOrNull()
            ?.trim()
            .orEmpty()
        return primary.isNotEmpty() &&
            (a.contains(primary) || primary.contains(a.split(" feat")[0].split(",")[0].trim()))
    }

    private companion object {
        /** Real liked-songs pseudo-collection (UI metadata, no demo rows). */
        private val LIKED_COLLECTION = Collection(
            id = "liked",
            title = "Liked Songs",
            artwork = "",
            subtitle = "Your favourites",
            kind = null,
        )
    }

    override fun tracksForCollection(collection: Collection): List<Track> {
        synchronized(lock) { loadedCollections[collection.id] }?.let { return it }
        store.getPlaylists().firstOrNull { it.id == collection.id }?.let { return it.tracks }
        val charts = store.getChartsCache(allowStale = true)?.shelves.orEmpty()
        charts.firstOrNull { it.collection.id == collection.id }?.let { return it.tracks }
        val feed = store.getHomeFeedCache(allowStale = true)
        // #78: feed-cache albums (newAlbums/featured) resolve through the
        // persisted shelf rows when present, then the kind-based catalog.
        if (feed != null && (feed.newAlbums + feed.featured).any { it.id == collection.id }) {
            val shelfRows = synchronized(lock) { chartTracks[collection.id] }
            if (!shelfRows.isNullOrEmpty()) return shelfRows
        }
        val catalog = catalogTracks()
        return when (collection.kind) {
            CollectionKind.ARTIST ->
                catalog.filter { artistCreditMatches(it.artist, collection.title) }
            CollectionKind.ALBUM ->
                catalog.filter { it.album.equals(collection.title, ignoreCase = true) }
            else -> catalog
        }
    }

    override suspend fun loadCollectionTracks(collection: Collection): List<Track>? =
        withContext(Dispatchers.IO) {
            try {
                when (collection.kind) {
                    CollectionKind.ALBUM -> getAlbumTracks(collection.id, collection.title)
                    CollectionKind.CHART -> getCollectionTracks(collection.id)
                    CollectionKind.ARTIST -> loadArtistCollection(collection)
                    else -> null
                }
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                NetworkRuntime.bestEffortFailure("pulse.repository.collection", t)
                null
            }
        }

    /**
     * F20 — real artist catalog first (`getArtistCatalog` credit-aware topSongs
     * + provider topAlbums, then one-shot `expand()` deepening), falling back
     * to the TS primary-name search ladder only when the catalog is empty.
     */
    private suspend fun loadArtistCollection(collection: Collection): List<Track> {
        val name = collection.title.ifBlank { collection.query.orEmpty() }.trim()
        val q = collection.query?.takeIf { it.isNotBlank() } ?: name
        val catalog = try {
            getArtistCatalog(name, 60)
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            NetworkRuntime.bestEffortFailure("pulse.repository.artistCatalog", t)
            null
        }
        if (catalog != null) {
            synchronized(lock) {
                loadedArtistAlbums[collection.id] = catalog.albums
                for (track in catalog.tracks) knownTracks.putIfAbsent(track.id, track)
            }
        }
        if (catalog != null && catalog.tracks.isNotEmpty()) {
            val deep = try {
                catalog.expand()
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                NetworkRuntime.bestEffortFailure("pulse.repository.artistExpand", t)
                emptyList()
            }
            val finalTracks = if (deep.isNotEmpty()) deep else catalog.tracks
            synchronized(lock) {
                for (track in finalTracks) knownTracks.putIfAbsent(track.id, track)
            }
            return finalTracks
        }
        // TS fallback ladder: clean search over the raw query/name, then the
        // primary-name retry when the provider returns fewer than 3 rows.
        var list = SafetyFilter.filterClean(searchSaavn(q, limit = 40)).distinctBy { it.id }
        if (list.size < 3) {
            val primary = primaryArtistName(name.ifBlank { q })
            if (primary.isNotEmpty() && !primary.equals(q, ignoreCase = true)) {
                val alt = SafetyFilter.filterClean(searchSaavn(primary, limit = 40)).distinctBy { it.id }
                if (alt.size > list.size) list = alt
            }
        }
        return list
    }

    override fun artistAlbumsFor(collection: Collection): List<Collection> =
        if (collection.kind == CollectionKind.ARTIST) {
            synchronized(lock) { loadedArtistAlbums[collection.id] }.orEmpty()
        } else {
            emptyList()
        }

    override fun cacheCollectionTracks(collection: Collection, tracks: List<Track>) {
        if (tracks.isEmpty()) return
        synchronized(lock) {
            loadedCollections[collection.id] = tracks
            for (track in tracks) knownTracks.putIfAbsent(track.id, track)
        }
    }

    override fun favoriteTracks(favoriteIds: Set<String>): List<Track> {
        if (favoriteIds.isEmpty()) return emptyList()
        val saved = store.getFavorites()
        saved.forEach { record(it) }
        val resolved = ArrayList<Track>(favoriteIds.size)
        val seen = HashSet<String>()
        saved.forEach { track ->
            if (track.id in favoriteIds && seen.add(track.id)) resolved.add(track)
        }
        catalogTracks().forEach { track ->
            if (track.id in favoriteIds && seen.add(track.id)) resolved.add(track)
        }
        return resolved
    }

    override fun createPlaylist(name: String): Playlist? {
        val clean = name.trim()
        if (clean.isEmpty()) return null
        val created = store.createPlaylist(clean)
        refreshCatalogIndex()
        return created
    }

    override fun createPlaylist(name: String, tracks: List<Track>): Playlist? {
        val clean = name.trim()
        if (clean.isEmpty()) return null
        val created = store.createPlaylist(clean, tracks)
        synchronized(lock) {
            for (track in tracks) knownTracks.putIfAbsent(track.id, track)
            loadedCollections[created.id] = created.tracks
        }
        refreshCatalogIndex()
        return created
    }

    override fun renamePlaylist(playlistId: String, name: String): Boolean {
        val clean = name.trim()
        if (clean.isEmpty() || store.getPlaylists().none { it.id == playlistId }) return false
        store.renamePlaylist(playlistId, clean)
        return true
    }

    override fun deletePlaylist(playlistId: String): Boolean {
        if (store.getPlaylists().none { it.id == playlistId }) return false
        store.deletePlaylist(playlistId)
        refreshCatalogIndex()
        return true
    }

    override fun removeTrackFromPlaylist(playlistId: String, trackId: String): Boolean {
        val playlist = store.getPlaylists().firstOrNull { it.id == playlistId } ?: return false
        if (playlist.tracks.none { it.id == trackId }) return false
        store.removeTrackFromPlaylist(playlistId, trackId)
        refreshCatalogIndex()
        return true
    }

    override fun setPlaylistPinned(playlistId: String, pinned: Boolean): Boolean {
        if (store.getPlaylists().none { it.id == playlistId }) return false
        store.setPlaylistPinned(playlistId, pinned)
        return true
    }

    private fun keyFor(trackId: String): String? = trackById(trackId)?.let { recordingKey(it) }

    /**
     * #78: resolve the recording key for the track at hand — the persisted
     * index first, then the track's own identity (search rows, network
     * playlists and live-queue tracks resolve even before any playback
     * side-effect persists them).
     */
    private fun keyFor(track: Track): String {
        trackById(track.id)?.let { known ->
            val knownKey = recordingKey(known)
            if (knownKey.isNotBlank()) return knownKey
        }
        record(track)
        return recordingKey(track)
    }

    private fun memoriesForKey(key: String): List<SongMemory> =
        content.listTags(key).sortedBy { it.at }.map { SongMemory(it.id, it.at, it.note) }

    override fun memories(trackId: String): List<SongMemory> {
        val key = keyFor(trackId) ?: return emptyList()
        return memoriesForKey(key)
    }

    override fun memories(track: Track): List<SongMemory> = memoriesForKey(keyFor(track))

    override fun addMemory(trackId: String, note: String): List<SongMemory>? {
        val key = keyFor(trackId) ?: return null
        val clean = note.trim()
        if (clean.isEmpty()) return null
        return try {
            content.attachTag(key, now(), clean) ?: return null
            memoriesForKey(key)
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            NetworkRuntime.bestEffortFailure("pulse.repository.memory.add", t)
            null
        }
    }

    override fun addMemory(track: Track, note: String): List<SongMemory>? {
        val key = keyFor(track)
        val clean = note.trim()
        if (clean.isEmpty()) return null
        return try {
            content.attachTag(key, now(), clean) ?: return null
            memoriesForKey(key)
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            NetworkRuntime.bestEffortFailure("pulse.repository.memory.add", t)
            null
        }
    }

    override fun deleteMemory(trackId: String, memoryId: String): List<SongMemory>? {
        val key = keyFor(trackId) ?: return null
        if (content.listTags(key).none { it.id == memoryId }) return null
        return try {
            if (!content.removeTag(memoryId)) return null
            memoriesForKey(key)
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            NetworkRuntime.bestEffortFailure("pulse.repository.memory.delete", t)
            null
        }
    }

    override fun deleteMemory(track: Track, memoryId: String): List<SongMemory>? {
        val key = keyFor(track)
        if (content.listTags(key).none { it.id == memoryId }) return null
        return try {
            if (!content.removeTag(memoryId)) return null
            memoriesForKey(key)
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            NetworkRuntime.bestEffortFailure("pulse.repository.memory.delete", t)
            null
        }
    }

    private fun bookmarksForKey(key: String): List<Double> =
        content.listBookmarks(key).map { it.positionMs / 1000.0 }.distinct().sorted()

    override fun bookmarks(trackId: String): List<Double> {
        val key = keyFor(trackId) ?: return emptyList()
        return bookmarksForKey(key)
    }

    override fun bookmarks(track: Track): List<Double> = bookmarksForKey(keyFor(track))

    override fun saveBookmark(trackId: String, seconds: Double): List<Double>? {
        val key = keyFor(trackId) ?: return null
        if (!seconds.isFinite() || seconds < 0.0) return null
        val positionMs = Math.round(seconds * 1000.0)
        return try {
            content.addBookmark(key, positionMs, "", now()) ?: return null
            bookmarksForKey(key)
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            NetworkRuntime.bestEffortFailure("pulse.repository.bookmark.save", t)
            null
        }
    }

    override fun saveBookmark(track: Track, seconds: Double): List<Double>? {
        val key = keyFor(track)
        if (!seconds.isFinite() || seconds < 0.0) return null
        val positionMs = Math.round(seconds * 1000.0)
        return try {
            content.addBookmark(key, positionMs, "", now()) ?: return null
            bookmarksForKey(key)
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            NetworkRuntime.bestEffortFailure("pulse.repository.bookmark.save", t)
            null
        }
    }

    override fun deleteBookmark(trackId: String, seconds: Double): List<Double>? {
        val key = keyFor(trackId) ?: return null
        if (!seconds.isFinite()) return null
        val row = content.listBookmarks(key).firstOrNull {
            abs(it.positionMs / 1000.0 - seconds) <= 0.5
        } ?: return null
        return try {
            if (!content.removeBookmark(row.id)) return null
            bookmarksForKey(key)
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            NetworkRuntime.bestEffortFailure("pulse.repository.bookmark.delete", t)
            null
        }
    }

    override fun deleteBookmark(track: Track, seconds: Double): List<Double>? {
        val key = keyFor(track)
        if (!seconds.isFinite()) return null
        val row = content.listBookmarks(key).firstOrNull {
            abs(it.positionMs / 1000.0 - seconds) <= 0.5
        } ?: return null
        return try {
            if (!content.removeBookmark(row.id)) return null
            bookmarksForKey(key)
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            NetworkRuntime.bestEffortFailure("pulse.repository.bookmark.delete", t)
            null
        }
    }

    override fun downloadTrack(track: Track): Boolean {
        val ok = downloads.downloadTrack(track)
        if (ok) refreshCatalogIndex()
        return ok
    }

    override suspend fun paletteFor(seed: String, artworkUrl: String?): DynamicPalette =
        withContext(Dispatchers.IO) {
            if (artworkUrl.isNullOrBlank()) {
                PaletteEngine.fallbackPalette(seed)
            } else {
                try {
                    paletteExtractor.extract(artworkUrl, seed)
                } catch (c: CancellationException) {
                    throw c
                } catch (t: Throwable) {
                    NetworkRuntime.bestEffortFailure("pulse.repository.palette", t)
                    PaletteEngine.fallbackPalette(seed)
                }
            }
        }
}
