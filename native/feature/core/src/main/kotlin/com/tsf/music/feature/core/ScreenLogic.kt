package com.tsf.music.feature.core

import com.tsf.music.core.designsystem.Windowing
import com.tsf.music.core.model.Collection
import com.tsf.music.core.model.DailyMix
import com.tsf.music.core.model.Playlist
import com.tsf.music.core.model.TopArtist
import com.tsf.music.core.model.Track
import com.tsf.music.core.model.WeeklyCrate
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/** Every testID owned by this module, verbatim from the source screens (F11 slice). */
object PulseTestTags {
    const val TRACK_ROW = "track-row"
    const val MINI_PLAYER = "mini-player"
    const val MINI_LIKE = "mini-like"
    const val MINI_TOGGLE = "mini-toggle"
    const val MINI_NEXT = "mini-next"
    const val MINI_TUNING = "mini-tuning"
    const val PLAYER_DISMISS = "player-dismiss"
    const val PLAYER_QUEUE_BTN = "player-queue-btn"
    const val PLAYER_ARTWORK = "player-artwork"
    const val PLAYER_PREV = "player-prev"
    const val PLAYER_TOGGLE = "player-toggle"
    const val PLAYER_NEXT = "player-next"
    const val PLAYER_REPEAT = "player-repeat"
    const val PLAYER_REPEAT_DOT = "player-repeat-dot"
    const val PROGRESS_BAR = "progress-bar"
    const val SONG_STORY_LINE = "song-story-line"
    const val PLAYER_LYRICS_CARD = "player-lyrics-card"
    const val MEMORY_CHIP = "memory-chip"
    const val MEMORY_LIST = "memory-list"
    const val MEMORY_TAG_BTN = "memory-tag-btn"
    const val MEMORY_TAG_EDITOR = "memory-tag-editor"
    const val MEMORY_TAG_INPUT = "memory-tag-input"
    const val MEMORY_TAG_CANCEL = "memory-tag-cancel"
    const val MEMORY_TAG_SAVE = "memory-tag-save"
    const val VIBE_SORT_BTN = "vibe-sort-btn"
    const val SURPRISE_ME_BTN = "surprise-me-btn"
    const val CONCERT_SHARE_BTN = "concert-share-btn"
    const val FOCUS_TOGGLE = "focus-toggle"
    const val QUEUE_SHEET = "queue-sheet"
    const val SLEEP_SHEET = "sleep-sheet"
    const val AURA_VISUALIZER = "aura-visualizer"
    const val LAZY_SCREEN_SKELETON = "lazy-screen-skeleton"
    const val SHELF_CARD = "shelf-card"
    const val HOME_AVATAR = "home-avatar"
    const val HOME_ARTIST = "home-artist"
    const val ENDLESS_FEED_SONGS = "endless-feed-songs"
    const val ENDLESS_FEED_SONG = "endless-feed-song"
    const val ENDLESS_FEED_END = "endless-feed-end"
    const val SEARCH_INPUT = "search-input"
    const val SEARCH_CLEAR = "search-clear"
    const val SEARCH_SUGGEST_RAIL = "search-suggest-rail"
    const val SEARCH_SUGGEST_ROW = "search-suggest-row"
    const val SEARCH_SUGGEST_TOPQUERY = "search-suggest-topquery"
    const val SEARCH_TOP_RESULT = "search-top-result"
    const val SEARCH_LOAD_MORE = "search-load-more"
    const val SEARCH_END_NOTE = "search-end-note"
    const val SEARCH_LOADING_MORE = "search-loading-more"
    const val SEARCH_ZERO_ACTIONS = "zero-actions"
    const val SEARCH_VIBE_CHIPS = "search-vibe-chips"
    const val SEARCH_VIBE_CHIP = "search-vibe-chip"
    const val STACK_CHIP = "stack-chip"
    const val CHART_CHIP = "chart-chip"
    const val NOTE_HIT_ROW = "note-hit-row"
    const val LIKED_HERO = "liked-hero"
    const val PREMIUM_BANNER = "premium-banner"
    const val GENRE_MAP_BTN = "genre-map-btn"
    const val COLLECTION_BACK = "collection-back"
    const val COLLECTION_LIKE_ALL = "collection-like-all"
    const val COLLECTION_DOWNLOAD_CRATE = "collection-download-crate"
    const val CRATE_PIN = "crate-pin"
    const val ARTIST_TIMELINE = "artist-timeline"
    const val PARALLAX_FRAME = "parallax-frame"
    const val PARALLAX_INNER = "parallax-inner"
    const val PARALLAX_PLAIN = "parallax-plain"
    const val WHATS_NEW_CONTINUE = "whatsnew-continue"
    const val ONB_NAME_INPUT = "onb-name-input"
    const val ONB_SEARCH = "onb-search"
    const val ONB_ARTIST = "onb-artist"
    const val ONB_MORE = "onb-more"
    const val ONB_GENRE = "onb-genre"
    const val ONB_CONTINUE = "onb-continue"

    fun sourceToggle(key: String): String = "source-toggle-$key"
    fun timeline(decade: Int): String = "timeline-$decade"
    fun genre(name: String): String = "genre-${name.lowercase()}"
    fun memoryDel(id: String): String = "memory-del-$id"
}

// ── Home (F17) ──────────────────────────────────────────────────────────

data class Daypart(val title: String, val subtitle: String)

/** One "Because You Listened" rail seed (`HomeScreen.tsx` because[] entry). */
data class HomeBecause(
    val artist: String,
    val seedTrack: Track? = null,
)

data class HomeData(
    val userName: String = "Reader",
    val dailyMixes: List<DailyMix> = emptyList(),
    val weeklyCrate: WeeklyCrate? = null,
    /** On The Rise tokens (rendered only when more than 2 entries). */
    val onTheRise: List<Track> = emptyList(),
    /** Artist-led "Because You Listened" rails. */
    val because: List<HomeBecause> = emptyList(),
    val trending: List<Track> = emptyList(),
    val recents: List<Track> = emptyList(),
    val favorites: List<Track> = emptyList(),
    val popularArtists: List<TopArtist> = emptyList(),
    val charts: List<Collection> = emptyList(),
    val endlessFeed: List<Track> = emptyList(),
    val heroTitle: String? = null,
    val heroSubtitle: String? = null,
    val loading: Boolean = false,
    val offline: Boolean = false,
)

object HomeSpec {
    const val SCROLL_THROTTLE_MS = 16
    const val VIEWABILITY_PERCENT_THRESHOLD = 15
    const val INITIAL_NUM_TO_RENDER = 12
    const val WINDOW_SIZE = 9
    const val ON_END_REACHED_THRESHOLD = 1.0
    const val QUICK_TILE_GAP_DP = 9
    const val QUICK_TILE_HORIZONTAL_MARGIN_DP = 36
    const val EDITION_VOLUME = "VOL. 34"
    const val END_LINE = "— END OF THE EDITION —"
    const val COLOPHON = "TSF MUSIC · PULSE EDITION · 320 KBPS ALWAYS"
    const val FEED_RETRY_LABEL = "COULDN'T LOAD MORE — TAP TO RETRY"

    /** V5.3.0 BAR 3 — the four AI shelf anchors in legacy v5.2.1 order. */
    val AI_SHELF_IDS: List<String> = listOf("crate", "mixes", "onTheRise", "because")

    /**
     * Resolve the four AI shelf slots. `shelfOrder == null` is the byte-exact
     * legacy layout (`crate`, `mixes`, `onTheRise`, `because`); a warm bandit
     * order fills the anchors top-down with the present ranked shelves and
     * drops unknown/duplicate ids, matching `HomeScreen.tsx` `aiSlot(i)`.
     */
    fun shelfSlots(present: Set<String>, shelfOrder: List<String>?): List<String?> {
        if (shelfOrder == null) {
            // Fixed v5.2.1 anchors: each present shelf stays at its own slot.
            return AI_SHELF_IDS.map { id -> if (id in present) id else null }
        }
        val ordered = shelfOrder.filter { it in present }.distinct()
        return List(AI_SHELF_IDS.size) { ordered.getOrNull(it) }
    }

    /** Stable LazyColumn/parallax key per AI shelf id. */
    fun shelfKey(shelfId: String): String = when (shelfId) {
        "crate" -> "weekly-crate"
        "mixes" -> "mixes"
        "onTheRise" -> "on-the-rise"
        "because" -> "because"
        else -> "ai-$shelfId"
    }

    fun daypartForHour(hour: Int): Daypart = when {
        hour >= 23 || hour < 5 -> Daypart(
            "Late Night Frequencies",
            "Quiet-hours dispatch — lo-fi, medleys, long drives.",
        )
        hour < 12 -> Daypart(
            "Morning Momentum",
            "Front-loaded openers — devotional calm into easy anthems.",
        )
        hour < 17 -> Daypart(
            "Afternoon Drift",
            "Mid-tempo flow to carry the day. No skips filed.",
        )
        else -> Daypart(
            "Evening Glow",
            "Golden-hour energy, rebuilt from the mixes you outgrew.",
        )
    }

    /** Exact source formula: floor((w − 36 − 9) / 2). */
    fun quickTileWidth(winWidth: Double): Int {
        if (!winWidth.isFinite() || winWidth <= 0.0) return 0
        return floor((winWidth - QUICK_TILE_HORIZONTAL_MARGIN_DP - QUICK_TILE_GAP_DP) / 2.0).toInt()
    }

    fun userInitial(userName: String): String {
        val name = userName.ifBlank { "Reader" }
        return name.take(1).uppercase()
    }

    fun quickTileCount(data: HomeData): Int {
        var n = 0
        if (data.weeklyCrate != null) n++
        if (data.dailyMixes.isNotEmpty()) n++
        if (data.trending.isNotEmpty()) n++
        if (data.recents.isNotEmpty()) n++
        if (data.favorites.isNotEmpty()) n++
        return min(8, n)
    }
}

// ── Search (F18) ────────────────────────────────────────────────────────

data class GenreCategory(val label: String, val query: String)

enum class SearchSource(val key: String, val label: String) {
    CATALOG("catalog", "CATALOG"),
    YOUTUBE("youtube", "YOUTUBE"),
}

data class SearchMeta(
    val degraded: Boolean = false,
    val verifiedCount: Int = 0,
    val correctedTo: String? = null,
    val partialArtists: List<String> = emptyList(),
    val zeroQuery: String = "",
    val loadingMore: Boolean = false,
    val lyricsLine: String? = null,
    /** SIG four-state outcome from `searchMusicV2` (hit/rescued/partial/zero). */
    val sigState: String? = null,
    /** Probe labels that produced this result (empty for cache hits/YouTube). */
    val probes: List<String> = emptyList(),
    val topReason: String? = null,
    val relaxedQuery: String? = null,
    val hasMore: Boolean = false,
    val endNote: String? = null,
    val ytUnavailable: Boolean = false,
)

object SearchSpec {
    const val DEBOUNCE_MS = 700L
    const val SUGGEST_DEBOUNCE_MS = 120L
    /** TS SearchScreen.tsx eager top-up: first pages under 15 rows compose page 2. */
    const val FIRST_PAGE_TOPUP_THRESHOLD = 15
    const val BOTTOM_PROBE_PX = 480
    const val BROWSE_TILE_ASPECT = 1.45f
    const val BROWSE_COLUMN_CAP = 3
    const val END_OF_RESULTS = "END OF RESULTS"
    const val VERIFIED_SUFFIX = "VERIFIED"
    const val TRY_YOUTUBE = "TRY YOUTUBE"
    const val FILE_THE_VIBE = "FILE THE VIBE"

    val GENRES: List<GenreCategory> = listOf(
        GenreCategory("Bollywood", "bollywood hits"),
        GenreCategory("Punjabi", "punjabi hits"),
        GenreCategory("Hip-Hop", "rap hip hop"),
        GenreCategory("Pop", "pop hits"),
        GenreCategory("Indie", "indie india songs"),
        GenreCategory("Romance", "romantic love songs"),
        GenreCategory("Rock", "rock hits"),
        GenreCategory("Lo-Fi", "lofi songs"),
        GenreCategory("Party", "party dance hits"),
        GenreCategory("Workout", "workout gym"),
        GenreCategory("Sufi", "sufi songs"),
        GenreCategory("Devotional", "devotional bhajan"),
        GenreCategory("Ghazal", "ghazal"),
        GenreCategory("90s Hits", "90s hindi songs"),
        GenreCategory("2000s Hits", "2000s hindi songs"),
        GenreCategory("Dance", "dance edm songs"),
        GenreCategory("Sad Songs", "sad songs hindi"),
        GenreCategory("Instrumental", "instrumental"),
    )

    /** Search caps the adaptive grid at 3 columns even on ≥720dp windows. */
    fun browseColumns(width: Double): Int = min(BROWSE_COLUMN_CAP, Windowing.browseColumnsFor(width))

    fun shouldShowBrowse(query: String): Boolean = query.trim().isEmpty()

    fun verifiedLabel(count: Int): String = "$count $VERIFIED_SUFFIX"

    fun suggestionRows(query: String, recents: List<String>): List<String> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return emptyList()
        return recents.map { it.trim() }.filter { it.isNotEmpty() && it.lowercase().contains(q) }.distinct().take(6)
    }

    /** Tiny deterministic did-you-mean over recent queries (edit distance ≤ 2). */
    fun didYouMean(rawQuery: String, recents: List<String> = emptyList()): List<String> {
        val q = rawQuery.trim().lowercase()
        if (q.length < 3) return emptyList()
        return recents
            .map { it.trim() }
            .filter { it.isNotEmpty() && it.lowercase() != q && editDistance(it.lowercase(), q) <= 2 }
            .distinct()
            .take(2)
    }

    private fun editDistance(a: String, b: String): Int {
        val dp = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            var prev = dp[0]
            dp[0] = i
            for (j in 1..b.length) {
                val tmp = dp[j]
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                dp[j] = minOf(dp[j] + 1, dp[j - 1] + 1, prev + cost)
                prev = tmp
            }
        }
        return dp[b.length]
    }
}

// ── Library (F19) ───────────────────────────────────────────────────────

enum class LibraryChip(val key: String, val label: String) {
    PLAYLISTS("playlists", "Playlists"),
    ARTISTS("artists", "Artists"),
    ALBUMS("albums", "Albums"),
    CRATES("crates", "Crates"),
    DOWNLOADED("downloaded", "Saved"),
}

data class LibraryCrate(val key: String, val title: String, val tracks: List<Track>)

data class LibraryItem(
    val key: String,
    val title: String,
    val subtitle: String,
    val artwork: String = "",
    val seed: String,
    val kind: String,
    val playlistId: String? = null,
    val tracks: List<Track> = emptyList(),
    val circle: Boolean = false,
)

data class LibraryData(
    val playlists: List<Playlist> = emptyList(),
    val favorites: List<Track> = emptyList(),
    val recents: List<Track> = emptyList(),
    val downloads: List<Track> = emptyList(),
    /** null = crates query unavailable (honest error row); empty = live empty. */
    val crates: List<LibraryCrate>? = null,
)

object LibrarySpec {
    const val GRID_HORIZONTAL_PADDING_DP = 18
    const val GRID_GAP_DP = 10
    const val PARALLAX_THRESHOLD = 15
    const val LIKED_PLAY_TITLE = "Liked Songs"
    const val EMPTY_PLAYLISTS_TITLE = "Open your first crate"
    const val EMPTY_PLAYLISTS_SUB = "It's easy — we'll help you"
    const val EMPTY_DOWNLOADED_TITLE = "No downloads"
    const val EMPTY_DOWNLOADED_SUB = "Save from the player for offline listening"
    const val PREMIUM_BANNER_COPY = "320 kbps stays free forever. Premium adds lossless AAC+ transport, waveform seek and offline artwork caching."
    const val VERSION_LINE_PREFIX = "PULSE EDITION · VERSION"

    val CHIPS: List<LibraryChip> = LibraryChip.entries.toList()

    /** Exact source cell width: floor((frameWidth − 18×2 − 10) / 2). */
    fun gridCellWidth(frameWidth: Double): Int {
        if (!frameWidth.isFinite() || frameWidth <= 0.0) return 0
        return floor((frameWidth - GRID_HORIZONTAL_PADDING_DP * 2.0 - GRID_GAP_DP) / 2.0).toInt()
    }

    /** Pinned first (newest pin first); unpinned keep caller order (stable). */
    fun sortPlaylistsPinnedFirst(playlists: List<Playlist>): List<Playlist> =
        playlists.sortedWith(
            Comparator { a, b ->
                val ap = a.pinnedAt
                val bp = b.pinnedAt
                when {
                    ap != null && bp != null -> bp.compareTo(ap)
                    ap != null -> -1
                    bp != null -> 1
                    else -> 0
                }
            },
        )

    fun emptyCopy(chip: LibraryChip): Pair<String, String> = when (chip) {
        LibraryChip.PLAYLISTS -> EMPTY_PLAYLISTS_TITLE to EMPTY_PLAYLISTS_SUB
        LibraryChip.ARTISTS -> "No artists yet" to "Songs you play will show artists here"
        LibraryChip.ALBUMS -> "No albums yet" to "Music you play will collect here"
        LibraryChip.CRATES -> "No crates yet" to "Your smart crates fill themselves as you listen"
        LibraryChip.DOWNLOADED -> EMPTY_DOWNLOADED_TITLE to EMPTY_DOWNLOADED_SUB
    }

    fun buildItems(chip: LibraryChip, data: LibraryData, sortRecent: Boolean): List<LibraryItem> {
        val items = mutableListOf<LibraryItem>()
        when (chip) {
            LibraryChip.CRATES -> {
                val crates = data.crates
                if (crates == null) {
                    items += LibraryItem(
                        key = "crates-unavailable",
                        title = "Crates unavailable right now",
                        subtitle = "The ledger did not open · select Crates again to retry",
                        seed = "crates",
                        kind = "crate",
                    )
                } else {
                    for (c in crates) {
                        items += LibraryItem(
                            key = c.key,
                            title = c.title,
                            subtitle = if (c.tracks.isEmpty()) "Smart crate · empty right now" else "Smart crate · ${c.tracks.size} songs",
                            artwork = c.tracks.firstOrNull()?.artwork.orEmpty(),
                            seed = c.key,
                            kind = "crate",
                            tracks = c.tracks,
                        )
                    }
                }
            }
            LibraryChip.PLAYLISTS -> {
                items += LibraryItem(
                    key = "liked",
                    title = "Liked Songs",
                    subtitle = "Playlist · ${data.favorites.size} songs",
                    seed = "liked",
                    kind = "liked",
                    tracks = data.favorites,
                )
                items += LibraryItem(
                    key = "stats",
                    title = "Your Sound",
                    subtitle = "Your listening stats",
                    seed = "stats",
                    kind = "stats",
                )
                val sorted = data.playlists.sortedWith { a, b ->
                    if (sortRecent) {
                        b.createdAt.compareTo(a.createdAt)
                    } else {
                        a.name.lowercase().compareTo(b.name.lowercase())
                    }
                }
                sortPlaylistsPinnedFirst(sorted).forEach { p ->
                    val prefix = if (p.pinnedAt != null) "PINNED · " else ""
                    val kindLabel = if (p.aiGenerated) "MINDBEAT · " else "Playlist · "
                    items += LibraryItem(
                        key = p.id,
                        title = p.name,
                        subtitle = "$prefix$kindLabel${p.tracks.size} songs",
                        artwork = p.tracks.firstOrNull()?.artwork.orEmpty(),
                        seed = p.id,
                        kind = if (p.aiGenerated) "ai" else "playlist",
                        playlistId = p.id,
                        tracks = p.tracks,
                    )
                }
            }
            LibraryChip.ARTISTS -> {
                val seen = LinkedHashSet<String>()
                (data.recents + data.favorites).forEach { t ->
                    if (seen.add(t.artist)) {
                        items += LibraryItem(
                            key = "artist-${t.artist}",
                            title = t.artist,
                            subtitle = "Artist",
                            artwork = t.artwork,
                            seed = t.artist,
                            kind = "artist",
                            circle = true,
                        )
                    }
                }
                items.sortBy { it.title.lowercase() }
            }
            LibraryChip.ALBUMS -> {
                val byAlbum = LinkedHashMap<String, MutableList<Track>>()
                (data.recents + data.favorites).forEach { t ->
                    val alb = t.album?.trim()
                    if (alb.isNullOrEmpty()) return@forEach
                    val existing = byAlbum.getOrPut(alb) { mutableListOf() }
                    if (existing.none { it.id == t.id }) existing += t
                }
                byAlbum.forEach { (alb, tracks) ->
                    items += LibraryItem(
                        key = "album-$alb",
                        title = alb,
                        subtitle = "Album · ${tracks.firstOrNull()?.artist ?: "Unknown"}",
                        artwork = tracks.firstOrNull()?.artwork.orEmpty(),
                        seed = alb,
                        kind = "album",
                        tracks = tracks,
                    )
                }
                items.sortBy { it.title.lowercase() }
            }
            LibraryChip.DOWNLOADED -> {
                data.downloads.forEach { t ->
                    items += LibraryItem(
                        key = t.id,
                        title = t.title,
                        subtitle = "Song · ${t.artist}",
                        artwork = t.artwork,
                        seed = t.id,
                        kind = "track",
                        tracks = listOf(t),
                    )
                }
            }
        }
        return items
    }
}

// ── Collection / Playlist (F20) ─────────────────────────────────────────

data class BatchLikeResult(val added: Int, val message: String)
data class DownloadCrateResult(val ok: Int, val total: Int, val message: String)
data class PinToggleResult(val nextPinned: Boolean, val message: String)

object CollectionSpec {
    const val ART_SIZE_DP = 180
    const val ART_SHADOW_DP = 6
    const val PLAY_FAB_DP = 56
    const val SHUFFLE_BUTTON_DP = 48
    const val ARTIST_TIMELINE_MAX_TRACKS = 60
    const val THIN_DECADE = 3
    const val LIKED_WASH_ALPHA = 0.22
    const val AI_WASH_ALPHA = 0.35
    const val WASH_ALPHA = 0.5
    const val WASH_END_LOCATION = 0.8f
    const val PLAYLIST_ART_SIZE_DP = 180
    const val PLAYLIST_PLAY_FAB_DP = 56

    fun metaLine(count: Int): String = "$count SONGS · 320 KBPS"

    fun pickUnfavorited(tracks: List<Track>, favoriteIds: Set<String>): List<Track> {
        val seen = HashSet<String>()
        val fresh = mutableListOf<Track>()
        for (t in tracks) {
            if (t.id.isEmpty()) continue
            if (favoriteIds.contains(t.id)) continue
            if (!seen.add(t.id)) continue
            fresh += t
        }
        return fresh
    }

    /** Writes every missing favorite first; the summary reflects real writes. */
    fun likeAll(
        tracks: List<Track>,
        favoriteIds: Set<String>,
        toggleLike: (Track) -> Unit,
    ): BatchLikeResult {
        val fresh = pickUnfavorited(tracks, favoriteIds)
        if (fresh.isEmpty()) return BatchLikeResult(0, "ALREADY IN YOUR CRATES")
        for (t in fresh) toggleLike(t)
        return BatchLikeResult(fresh.size, "ADDED ${fresh.size} TO YOUR CRATES")
    }

    /**
     * Downloads each track and reports actual successes. Already-downloaded
     * rows count as present; a false/failure result is an honest partial.
     */
    suspend fun downloadCrate(
        tracks: List<Track>,
        isDownloaded: (Track) -> Boolean,
        downloadTrack: suspend (Track) -> Boolean,
    ): DownloadCrateResult {
        if (tracks.isEmpty()) return DownloadCrateResult(0, 0, "THIS CRATE IS EMPTY")
        var ok = 0
        for (t in tracks) {
            val present = if (isDownloaded(t)) true else downloadTrack(t)
            if (present) ok += 1
        }
        val total = tracks.size
        val message = if (ok == total) {
            "CRATE DOWNLOADED · $ok SONGS"
        } else {
            "CRATE PARTIAL · $ok/$total SAVED"
        }
        return DownloadCrateResult(ok, total, message)
    }

    /** Decades newest first; invalid/missing/≤1900 years sit off the axis. */
    fun groupTracksByDecade(tracks: List<Track>, maxTracks: Int = ARTIST_TIMELINE_MAX_TRACKS): List<Pair<Int, List<Track>>> {
        val grouped = LinkedHashMap<Int, MutableList<Track>>()
        for (t in tracks.take(maxTracks)) {
            val year = t.year
            if (year == null || year <= 1900) continue
            val decade = (year / 10) * 10
            grouped.getOrPut(decade) { mutableListOf() } += t
        }
        return grouped.entries.sortedByDescending { it.key }.map { it.key to it.value.toList() }
    }

    fun undatedCount(tracks: List<Track>): Int = tracks.count {
        val year = it.year
        year == null || year <= 1900
    }

    fun timelineChipLabel(count: Int): String =
        if (count >= THIN_DECADE) "$count SONGS" else "$count — THIN ERA"

    fun undatedNote(count: Int): String = "$count TRACKS CARRY NO YEAR — THEY SIT OFF THE AXIS (HONESTLY)"

    fun genreList(tracks: List<Track>): List<String> =
        tracks.mapNotNull { it.genre?.trim() }.filter { it.isNotEmpty() }.distinct()

    fun playlistMeta(count: Int, prompt: String?): String {
        val base = "CRATE · $count SONGS"
        return if (prompt.isNullOrBlank()) base else "$base · FROM \"${prompt.uppercase()}\""
    }

    fun removeTrack(tracks: List<Track>, trackId: String): List<Track> = tracks.filterNot { it.id == trackId }

    /**
     * Pin persists BEFORE the confirmation toast is allowed to fire. If the
     * persist call throws, the toast is never reached (honesty law).
     */
    fun togglePlaylistPin(
        currentlyPinned: Boolean,
        persist: (Boolean) -> Unit,
        notify: (String) -> Unit,
    ): PinToggleResult {
        val next = !currentlyPinned
        persist(next)
        val message = if (next) "PINNED TO YOUR CRATES" else "REMOVED FROM YOUR CRATES"
        notify(message)
        return PinToggleResult(next, message)
    }
}

// ── Premium (F28) / Skeletons (F29) ────────────────────────────────────

object PremiumSpec {
    const val KICKER = "THE SUBSCRIPTION DESK"
    const val TITLE = "Premium"
    const val HEADLINE = "EVERYTHING UNLOCKED. NOTHING TO PAY — TSF MUSIC IS FREE."
    const val CTA = "GET PREMIUM ▸"
    const val AUDIT = "SEE YOUR SOUND — THE AUDIT"
    const val FINE_PRINT = "TERMS APPLY. TSF MUSIC STREAMS VIA PUBLIC CATALOGS AND PERSONALIZES ENTIRELY ON YOUR DEVICE."
    const val CTA_NOTICE = "PREMIUM — 1 MONTH FREE UNLOCKED"
    val FEATURES: List<String> = listOf(
        "Ad-free music, forever",
        "Unlimited skips and replays",
        "Offline downloads for any song",
        "AI playlists, radios and Daily Mixes",
        "Full 320 kbps audio on every track",
    )
}

object ScreenSkeletonSpec {
    const val TAG = "lazy-screen-skeleton"
    const val HEAD_HEIGHT_DP = 44
    const val HEAD_WIDTH_FRACTION = 0.72f
    const val ROW_COUNT = 4
    const val ROW_HEIGHT_DP = 18
    const val HORIZONTAL_PADDING_DP = 20
    const val TOP_PADDING_DP = 24
    const val GAP_DP = 14
    const val CORNER_RADIUS_DP = 2
    const val HALF_PERIOD_MS = 850
    const val MIN_ALPHA = 0.3f
    const val MAX_ALPHA = 0.75f
}

object ShelfSkeletonSpec {
    const val ROWS = 2
    const val COLUMNS = 3
    const val BLOCK_SIZE_DP = 150
    const val BORDER_DP = 1.5f
    const val HORIZONTAL_PADDING_DP = 18
    const val GAP_DP = 13
    const val HALF_PERIOD_MS = 700
    const val MIN_ALPHA = 0.35f
    const val MAX_ALPHA = 0.7f
}
