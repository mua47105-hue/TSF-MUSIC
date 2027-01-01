package com.tsf.music.feature.core

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tsf.music.core.audio.HapticAction
import com.tsf.music.core.audio.parseLrc
import com.tsf.music.core.designsystem.MonoText
import com.tsf.music.core.designsystem.PulseColors
import com.tsf.music.core.model.Collection
import com.tsf.music.core.model.CollectionKind
import com.tsf.music.core.model.DailyMix
import com.tsf.music.core.model.Playlist
import com.tsf.music.core.model.TopArtist
import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import com.tsf.music.core.model.WeeklyCrate
import com.tsf.music.core.network.NetworkRuntime
import com.tsf.music.core.network.mergeUniqueTracks
import com.tsf.music.core.network.searchHasMore
import com.tsf.music.core.search.seatbeltPaint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.roundToInt

/** Honest in-memory player controller used by the root shell and previews. */
class InMemoryPlayerController(
    initial: PlayerUiState = PlayerUiState(),
    initialVibe: PlayerVibe = PlayerVibeSpec.COLD,
) : PlayerController {
    private val mutable = MutableStateFlow(initial)
    override val state: StateFlow<PlayerUiState> = mutable
    var vibeReadout: PlayerVibe = initialVibe

    override fun playQueue(tracks: List<Track>, startIndex: Int) {
        if (tracks.isEmpty()) return
        val index = startIndex.coerceIn(0, tracks.lastIndex)
        val track = tracks[index]
        mutable.update {
            it.copy(
                queue = tracks,
                active = track,
                optimistic = null,
                isPlaying = true,
                loading = false,
                positionMs = 0L,
                durationMs = (track.duration * 1000.0).toLong().coerceAtLeast(1L),
            )
        }
    }

    override fun togglePlay() {
        mutable.update { s ->
            if (s.active == null && s.optimistic == null) s else s.copy(isPlaying = !s.isPlaying)
        }
    }

    override fun next() = jump(1)

    override fun prev() = jump(-1)

    private fun jump(delta: Int) {
        mutable.update { s ->
            val queue = s.queue
            val current = s.active
            if (queue.isEmpty()) return@update s
            val currentIndex = queue.indexOfFirst { it.id == current?.id }
            val nextIndex = when {
                currentIndex < 0 -> 0
                delta > 0 -> (currentIndex + 1) % queue.size
                else -> if (currentIndex - 1 < 0) queue.lastIndex else currentIndex - 1
            }
            val track = queue[nextIndex]
            s.copy(
                active = track,
                optimistic = null,
                isPlaying = true,
                positionMs = 0L,
                durationMs = (track.duration * 1000.0).toLong().coerceAtLeast(1L),
            )
        }
    }

    override fun seekTo(positionMs: Long) {
        mutable.update { s ->
            val max = if (s.durationMs > 0L) s.durationMs else Long.MAX_VALUE
            s.copy(positionMs = positionMs.coerceIn(0L, max))
        }
    }

    override fun toggleLike(track: Track) {
        mutable.update { s ->
            val next = if (s.favorites.contains(track.id)) s.favorites - track.id else s.favorites + track.id
            s.copy(favorites = next)
        }
    }

    override fun toggleShuffle() = mutable.update { it.copy(shuffle = !it.shuffle) }

    override fun cycleRepeat() = mutable.update { it.copy(repeatMode = it.repeatMode.next()) }

    override fun removeFromQueue(trackId: String) {
        mutable.update { s ->
            val remaining = s.queue.filterNot { it.id == trackId }
            if (s.active?.id == trackId) {
                val nextActive = remaining.firstOrNull()
                s.copy(
                    queue = remaining,
                    active = nextActive,
                    optimistic = if (nextActive == null) s.optimistic else null,
                    isPlaying = nextActive != null && s.isPlaying,
                    positionMs = 0L,
                    durationMs = nextActive?.let { (it.duration * 1000.0).toLong().coerceAtLeast(1L) } ?: 0L,
                )
            } else {
                s.copy(queue = remaining)
            }
        }
    }

    override fun setSmartShuffle(enabled: Boolean) = mutable.update { it.copy(smartShuffle = enabled) }

    override fun setAutoplay(enabled: Boolean) = mutable.update { it.copy(autoplay = enabled) }

    override fun setSmartVolume(enabled: Boolean) = mutable.update { it.copy(smartVolume = enabled) }

    override fun armSleepTimer(minutes: Int?) {
        mutable.update { s ->
            if (minutes == null || minutes <= 0) {
                s.copy(sleepMinutes = null, sleepEndAtMs = null)
            } else {
                s.copy(
                    sleepMinutes = minutes,
                    sleepEndAtMs = System.currentTimeMillis() + minutes * 60_000L,
                )
            }
        }
    }

    override fun armFocus(minutes: Int) {
        val now = System.currentTimeMillis()
        mutable.update { s ->
            s.copy(
                focusPhase = PlayerFocusPhase.FOCUS,
                focusMinutes = maxOf(1, minutes),
                focusEndAtMs = PlayerSpec.focusEndAt(minutes, now),
                focusFading = false,
            )
        }
    }

    override fun cancelFocus() {
        mutable.update { s ->
            s.copy(
                focusPhase = null,
                focusMinutes = null,
                focusEndAtMs = null,
                focusFading = false,
            )
        }
    }

    override fun skipFocusPhase() {
        val now = System.currentTimeMillis()
        mutable.update { s ->
            when (s.focusPhase) {
                PlayerFocusPhase.FOCUS -> s.copy(
                    focusPhase = PlayerFocusPhase.BREAK,
                    focusMinutes = 5,
                    focusEndAtMs = now + 5 * 60_000L,
                    focusFading = false,
                    isPlaying = false,
                )
                PlayerFocusPhase.BREAK -> s.copy(
                    focusPhase = null,
                    focusMinutes = null,
                    focusEndAtMs = null,
                    focusFading = false,
                )
                null -> s
            }
        }
    }

    override fun setPlaybackRate(rate: Double) {
        if (rate in PlayerSpec.PLAYBACK_RATES) {
            mutable.update { it.copy(playbackRate = rate) }
        }
    }

    override fun setCrossfadeSeconds(seconds: Int) {
        if (seconds in PlayerSpec.CROSSFADE_CHOICES) {
            mutable.update { it.copy(crossfadeSeconds = seconds) }
        }
    }

    override fun sessionReadout(): PlayerVibe = vibeReadout
}

/** Deterministic demo catalog drawn from :core:model types only. */
object DemoCatalog {
    val tracks: List<Track> = listOf(
        Track(
            id = "t1",
            title = "Midnight Local",
            artist = "Aarav & The Loops",
            artwork = "https://cdn.example/art/t1-500x500.jpg",
            duration = 214.0,
            source = TrackSource.SAAVN,
            album = "Night Desk",
            genre = "Lo-Fi",
            year = 2024,
            lyricsSnippet = "the city hums a quiet chord — the desk lamp keeps the time",
            hasLyrics = true,
        ),
        Track(
            id = "t2",
            title = "Signal Fire",
            artist = "Meera Rao",
            artwork = "https://cdn.example/art/t2-500x500.jpg",
            duration = 198.0,
            source = TrackSource.SAAVN,
            album = "Open Frequency",
            genre = "Indie",
            year = 2021,
            lyricsSnippet = "light the signal, count to three",
            hasLyrics = true,
        ),
        Track(
            id = "t3",
            title = "Bombay Monsoon",
            artist = "Kabir Sen",
            artwork = "https://cdn.example/art/t3-500x500.jpg",
            duration = 241.0,
            source = TrackSource.SAAVN,
            album = "Monsoon Tapes",
            genre = "Bollywood",
            year = 1994,
            explicit = false,
        ),
        Track(
            id = "t4",
            title = "Paper Lanterns",
            artist = "Noor Ali",
            artwork = "https://cdn.example/art/t4-500x500.jpg",
            duration = 187.0,
            source = TrackSource.SAAVN,
            album = "Lantern Hour",
            genre = "Ghazal",
            year = 2002,
        ),
        Track(
            id = "t5",
            title = "Wired Sunrise",
            artist = "The Static Club",
            artwork = "https://cdn.example/art/t5-500x500.jpg",
            duration = 226.0,
            source = TrackSource.ITUNES,
            album = "Circuit Bloom",
            genre = "Rock",
            year = 2016,
            explicit = true,
        ),
        Track(
            id = "t6",
            title = "Undated Home",
            artist = "Kabir Sen",
            artwork = "https://cdn.example/art/t6-500x500.jpg",
            duration = 205.0,
            source = TrackSource.SAAVN,
            album = "Field Notes",
            genre = "Sufi",
            year = null,
        ),
        Track(
            id = "t7",
            title = "Neon Pause",
            artist = "Meera Rao",
            artwork = "https://cdn.example/art/t7-500x500.jpg",
            duration = 176.0,
            source = TrackSource.SAAVN,
            album = "Open Frequency",
            genre = "Pop",
            year = 2019,
            previewOnly = true,
        ),
        Track(
            id = "t8",
            title = "Late Bus Radio",
            artist = "Aarav & The Loops",
            artwork = "https://cdn.example/art/t8-500x500.jpg",
            duration = 232.0,
            source = TrackSource.SAAVN,
            album = "Night Desk",
            genre = "Lo-Fi",
            year = 2023,
        ),
    )

    val likedCollection: Collection = Collection(
        id = "liked",
        title = "Liked Songs",
        artwork = "",
        subtitle = "Your favourites",
        kind = null,
    )

    val charts: List<Collection> = listOf(
        Collection(
            id = "chart-top",
            title = "Pulse Top 50",
            artwork = "",
            subtitle = "Chart · updated hourly",
            kind = CollectionKind.CHART,
        ),
        Collection(
            id = "chart-lofi",
            title = "Lo-Fi Desk",
            artwork = "",
            subtitle = "Chart · late study hours",
            kind = CollectionKind.CHART,
        ),
        Collection(
            id = "chart-monsoon",
            title = "Monsoon 90s",
            artwork = "",
            subtitle = "Chart · vintage rain",
            kind = CollectionKind.CHART,
        ),
    )

    val artistAlbums: List<Collection> = listOf(
        Collection(id = "album-night", title = "Night Desk", artwork = "", subtitle = "2024 · 2 songs", kind = CollectionKind.ALBUM),
        Collection(id = "album-field", title = "Field Notes", artwork = "", subtitle = "Undated · 1 song", kind = CollectionKind.ALBUM),
    )

    fun artistCollection(artist: String): Collection = Collection(
        id = "artist-${artist.lowercase().replace(' ', '-')}",
        title = artist,
        artwork = "",
        subtitle = "Artist",
        kind = CollectionKind.ARTIST,
    )

    fun tracksForCollection(collection: Collection): List<Track> = when {
        collection.id == "liked" -> tracks.take(4)
        collection.kind == CollectionKind.ARTIST -> tracks.filter { it.artist.equals(collection.title, ignoreCase = true) }
        collection.kind == CollectionKind.ALBUM -> tracks.filter { it.album.equals(collection.title, ignoreCase = true) }
        collection.id.contains("monsoon") -> tracks.filter { it.genre == "Bollywood" || it.genre == "Sufi" }
        collection.id.contains("lofi") -> tracks.filter { it.genre == "Lo-Fi" || it.genre == "Pop" }
        else -> tracks
    }

    val initialPlaylists: List<Playlist> = listOf(
        Playlist(
            id = "ai-late",
            name = "Late Night Frequencies",
            createdAt = 1_760_000_000_000L,
            tracks = tracks.take(4),
            aiGenerated = true,
            prompt = "quiet late night lo-fi and ghazals",
            pinnedAt = 1_760_000_500_000L,
        ),
        Playlist(
            id = "crate-road",
            name = "Road Windows",
            createdAt = 1_760_100_000_000L,
            tracks = listOf(tracks[4], tracks[1], tracks[6]),
        ),
    )

    val homeData: HomeData = HomeData(
        userName = "Reader",
        dailyMixes = listOf(
            DailyMix(
                id = "mix-1",
                title = "Daily Mix 1",
                subtitle = "Aarav & The Loops, Meera Rao and more",
                artwork = "",
                tracks = listOf(tracks[0], tracks[1], tracks[7], tracks[6]),
            ),
            DailyMix(
                id = "mix-2",
                title = "Daily Mix 2",
                subtitle = "Kabir Sen, Noor Ali and more",
                artwork = "",
                tracks = listOf(tracks[2], tracks[3], tracks[5]),
            ),
        ),
        weeklyCrate = WeeklyCrate(
            id = "weekly-2026-w51",
            title = "The Weekly Crate",
            subtitle = "5 songs picked for your week",
            artwork = "",
            tracks = tracks.take(5),
            weekKey = "2026-W51",
        ),
        trending = listOf(tracks[3], tracks[0], tracks[4], tracks[6], tracks[1], tracks[2]),
        recents = listOf(tracks[7], tracks[5], tracks[0], tracks[2]),
        favorites = listOf(tracks[0], tracks[3], tracks[4]),
        popularArtists = listOf(
            TopArtist("Aarav & The Loops", 42),
            TopArtist("Meera Rao", 31),
            TopArtist("Kabir Sen", 27),
            TopArtist("Noor Ali", 18),
        ),
        charts = charts,
        endlessFeed = tracks + listOf(tracks[1], tracks[3], tracks[5], tracks[7], tracks[0], tracks[4]),
    )

    val crates: List<LibraryCrate> = listOf(
        LibraryCrate("weekly", "The Weekly Crate", tracks.take(5)),
        LibraryCrate("focus", "Deep Focus", listOf(tracks[0], tracks[7], tracks[3])),
        LibraryCrate("on-the-rise", "On The Rise", listOf(tracks[1], tracks[5])),
    )
}

enum class PulseTab(val route: String, val label: String, val glyph: String) {
    HOME("home", "Front", "⌂"),
    SEARCH("search", "Index", "⌕"),
    LIBRARY("library", "Crates", "▤"),
    WIRE("wire", "Wire", "✦"),
}

/** F8 broadsheet tab bar tokens (port of `App.tsx` `TabsScreen`). */
object PulseTabBarSpec {
    const val HEIGHT_DP = 66
    const val BORDER_TOP_DP = 2
    const val PADDING_TOP_DP = 6
    const val PADDING_BOTTOM_DP = 8
    const val LABEL_SIZE_SP = 9.5f
    const val LABEL_LETTER_SPACING_SP = 1.2f
    const val NAVDOT_SIZE_DP = 5
    const val NAVDOT_MARGIN_TOP_DP = 2
    const val ICON_SIZE_DP = 20
    const val ICON_GLYPH_SIZE_SP = 16f
    const val MINI_PLAYER_GAP_DP = 6
}

sealed interface PulseOverlay {
    data object Player : PulseOverlay
    data class CollectionRoute(
        val collection: Collection,
        val tracks: List<Track>,
        val loading: Boolean = false,
        val failed: Boolean = false,
        val artistAlbums: List<Collection> = emptyList(),
    ) : PulseOverlay
    data class PlaylistRoute(val playlistId: String) : PulseOverlay
    data object Premium : PulseOverlay
}

/**
 * PULSE shell — F8 Front/Index/Crates/Wire tabs with the floating MiniPlayer,
 * full-screen Player/Collection/Playlist/Premium overlays and a global toast
 * host. `wireContent` injects the real AI Wire surface from `:app` without a
 * module cycle; without it the Wire tab renders an honest unavailable panel.
 * Index search state is owned here and delegates to [searchBackend] (wired by
 * `:app` to the real `:core:search` pipeline); without a backend the Index
 * renders an honest "engine not connected" end note instead of local data.
 * Library, playlist, memory/bookmark, download and palette state delegate to
 * [repository] (wired by `:app` to the real stores); without one the shell
 * keeps the preview/demo defaults.
 */
@Composable
fun PulseApp(
    modifier: Modifier = Modifier,
    reduceMotion: Boolean = false,
    dataSaver: Boolean = false,
    controller: PlayerController? = null,
    wireContent: (@Composable () -> Unit)? = null,
    searchBackend: PulseSearchBackend? = null,
    /**
     * F17 host seam: endless home feed pager. Null keeps the deterministic
     * static preview/demo feed; non-null drives batch loading, retry and
     * honest exhaustion through [HomeFeedStateMachine].
     */
    homeFeed: PulseHomeFeed? = null,
    /**
     * F17 BAR 3 host seam: warm Mindbeat shelf ranking (crate/mixes/onTheRise/
     * because). Null renders the byte-exact legacy anchor layout.
     */
    homeShelfOrder: List<String>? = null,
    onShelfEngagement: (String) -> Unit = {},
    overlayStorage: PulseOverlayStorage? = null,
    overlayLedger: PulseOverlayStorage? = overlayStorage,
    mindbeatReady: (suspend () -> Unit)? = null,
    overlayArtists: List<OnboardingArtist> = OnboardingSpec.ARTIST_SEEDS,
    /** Fired after the onboarding finish writes commit; host seeds MINDBEAT. */
    onOnboardingDone: (OnboardingModel.FinishResult) -> Unit = {},
    /**
     * F24 SingAlong seam: raw LRC payloads keyed by track id. Parsed through
     * the shared `:core:audio` timeline once per map change; absent/blank
     * payloads keep the plain excerpt / honest miss card.
     */
    syncedLyricsByTrack: Map<String, String> = emptyMap(),
    /** #57 BAR 7 — SingAlong card mount/unmount visibility report. */
    onSingAlongVisible: (Boolean) -> Unit = {},
    /** #57 C15 — explicit negative feedback action on the active track. */
    onNotForMe: (Track) -> Unit = {},
    /** #118 E10 — display lens at TrackRow/Player/share + local editor callbacks. */
    metaOverrideLens: (Track) -> Track = { it },
    onSaveMetaOverride: (Track, String, String, String, String) -> PlayerMetaEditResult = { _, _, _, _, _ ->
        PlayerMetaEditResult.NOTHING_TO_CHANGE
    },
    onResetMetaOverride: (Track) -> PlayerMetaEditResult = { PlayerMetaEditResult.NOTHING_TO_CHANGE },
    /**
     * #34 host seam: persisted library/content/download/palette adapter.
     * Null keeps the deterministic demo repository for previews/tests.
     */
    repository: PulseAppRepository? = null,
    /**
     * Wave 6a share hand-off override; null uses the real Android capture +
     * OS share chooser from `:feature:core`.
     */
    shareHost: PlayerShareHost? = null,
    /**
     * #65 F18 concert-share seam: host encodes the live queue with the real
     * `:feature:ai` `encodeConcert` codec and opens the OS share sheet.
     * Returns null after hand-off or an honest toast message. Null in
     * previews keeps the demo honest instead of fabricating success.
     */
    concertShareHost: ConcertShareHost? = null,
    /** #96 host routes; null keeps standalone preview defaults inside PulseApp. */
    onOpenStats: (() -> Unit)? = null,
    onOpenGenreMap: (() -> Unit)? = null,
    onOpenPremium: (() -> Unit)? = null,
    /** #100 host mutation tick: a positive change re-hydrates snapshot playlists/downloads. */
    refreshSignal: Int = 0,
    /**
     * D42 host seam: persisted haptics settings + sink dispatch. Null keeps
     * the honest in-memory defaults (pills still toggle/persist for the shell
     * lifetime, no hardware vibration) for previews and standalone tests.
     */
    haptics: PulseHapticsHost? = null,
    /**
     * #120/F24: live MINDBEAT kill-switch state. True hides the Surprise Me
     * intelligence control from the player queue sheet.
     */
    intelOff: Boolean = false,
    /**
     * #120: optional host seam re-read when the queue sheet opens so the
     * control reflects the persisted kill switch even if the host value is
     * momentarily stale.
     */
    intelOffProvider: (() -> Boolean)? = null,
    /**
     * #119 host seam: real LRCLIB plain+synced lookup keyed by active track
     * and retry attempt. Null keeps the deterministic preview/demo fallback
     * (snippet + [syncedLyricsByTrack] map) for standalone shells/tests.
     */
    lyricsLoader: (suspend (Track) -> PlayerTrackLyrics)? = null,
) {
    val fallbackController = remember { InMemoryPlayerController() }
    val playerController = controller ?: fallbackController
    val fallbackHaptics = remember { InMemoryPulseHapticsHost() }
    val hapticsHost = haptics ?: fallbackHaptics
    val uiState by playerController.state.collectAsState()
    var liveIntelOff by remember { mutableStateOf(intelOff) }
    LaunchedEffect(intelOff) { liveIntelOff = intelOff }
    val appRepository = remember(repository) { repository ?: DemoPulseAppRepository() }
    var shellSnapshot by remember(appRepository) { mutableStateOf(appRepository.snapshot()) }
    var tab by remember { mutableStateOf(PulseTab.HOME) }
    var overlays by remember { mutableStateOf<List<PulseOverlay>>(emptyList()) }
    var toast by remember { mutableStateOf<String?>(null) }
    var playlists by remember(appRepository) { mutableStateOf(shellSnapshot.playlists) }
    var downloads by remember(appRepository) { mutableStateOf(shellSnapshot.downloads) }
    var crates by remember(appRepository) { mutableStateOf(shellSnapshot.crates) }
    var cratesJob by remember(appRepository) { mutableStateOf<Job?>(null) }
    val cratesScope = rememberCoroutineScope()
    val downloadScope = rememberCoroutineScope()
    var pendingDownloads by remember { mutableStateOf<Set<String>>(emptySet()) }
    var memoriesVersion by remember { mutableIntStateOf(0) }
    var bookmarksVersion by remember { mutableIntStateOf(0) }
    var searchQuery by remember { mutableStateOf("") }
    var searchSource by remember { mutableStateOf(SearchSource.CATALOG) }
    var searchVibeMode by remember { mutableStateOf(false) }
    var searchVibeChips by remember { mutableStateOf<List<String>>(emptyList()) }
    var searchResults by remember { mutableStateOf<List<Track>>(emptyList()) }
    var searchMeta by remember { mutableStateOf(SearchMeta()) }
    var searchRecents by remember { mutableStateOf<List<String>>(emptyList()) }
    var searchNoteHits by remember { mutableStateOf<List<NoteHit>>(emptyList()) }
    var searchLoading by remember { mutableStateOf(false) }
    var searchPage by remember { mutableStateOf(1) }
    var searchJob by remember { mutableStateOf<Job?>(null) }
    var loadMoreJob by remember { mutableStateOf<Job?>(null) }
    var noteHitsJob by remember { mutableStateOf<Job?>(null) }
    var verifyJob by remember { mutableStateOf<Job?>(null) }
    val searchGeneration = remember { intArrayOf(0) }
    val searchScope = rememberCoroutineScope()
    val concertShareScope = rememberCoroutineScope()
    var homeFeedUi by remember(homeFeed) { mutableStateOf(HomeFeedUiState()) }
    val homeFeedScope = rememberCoroutineScope()
    val homeFeedMachine = remember(homeFeed) {
        homeFeed?.let { source ->
            HomeFeedStateMachine(source) { homeFeedUi = it }
        }
    }
    LaunchedEffect(homeFeedMachine, shellSnapshot.home.trending, shellSnapshot.home.charts) {
        val songs = shellSnapshot.home.trending
        val albums = shellSnapshot.home.charts
        homeFeedMachine?.prime(songs = songs, albums = albums)
        // Late async hydration seeds the pager's seen sets without awaiting
        // the machine's first prime (the pager's prime is additive/idempotent).
        if (songs.isNotEmpty() || albums.isNotEmpty()) {
            homeFeed?.prime(songs = songs, albums = albums)
        }
    }
    var homeFeedJob by remember(homeFeed) { mutableStateOf<Job?>(null) }

    DisposableEffect(homeFeedMachine) {
        onDispose {
            homeFeedJob?.cancel()
            homeFeedJob = null
        }
    }

    LaunchedEffect(appRepository, repository) {
        val host = repository ?: return@LaunchedEffect
        val hydrated = try {
            host.hydrateHome()
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            NetworkRuntime.bestEffortFailure("home.ui.hydrate", t)
            null
        }
        if (hydrated != null) {
            shellSnapshot = shellSnapshot.copy(home = hydrated)
        }
    }

    LaunchedEffect(searchBackend) {
        val backend = searchBackend ?: return@LaunchedEffect
        searchRecents = try {
            backend.recentSearches()
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            NetworkRuntime.bestEffortFailure("search.ui.recents", t)
            searchRecents
        }
    }

    DisposableEffect(searchBackend) {
        onDispose {
            searchGeneration[0] += 1
            searchJob?.cancel()
            loadMoreJob?.cancel()
            noteHitsJob?.cancel()
            verifyJob?.cancel()
            searchBackend?.cancelActive()
            searchBackend?.cancelPrefetch()
        }
    }

    LaunchedEffect(tab) {
        if (tab != PulseTab.SEARCH) {
            searchBackend?.cancelPrefetch()
            // B23/#110: leaving the Index drops the click correlation so a
            // later search tap can never join against a stale query.
            searchBackend?.clearClickContext()
        }
    }

    LaunchedEffect(toast) {
        if (toast != null) {
            delay(2600L)
            toast = null
        }
    }

    fun open(overlay: PulseOverlay) {
        overlays = overlays + overlay
    }

    fun close() {
        overlays = overlays.dropLast(1)
    }

    fun refreshCrates() {
        cratesJob?.cancel()
        cratesJob = cratesScope.launch {
            val fresh = try {
                appRepository.refreshCrates()
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                NetworkRuntime.bestEffortFailure("library.crates", t)
                null
            }
            crates = fresh
        }
    }

    var homeRefreshing by remember { mutableStateOf(false) }
    val homeRefreshScope = rememberCoroutineScope()
    fun refreshHome() {
        if (homeRefreshing) return
        homeRefreshing = true
        // F17 refresh reset: cancel the in-flight batch and bump the machine
        // epoch BEFORE hydrating, so retained batches clear immediately and a
        // late batch from the old pager/epoch can never append. After the
        // hydrate lands, re-prime the fresh pager and restart the ladder.
        homeFeedJob?.cancel()
        homeFeedJob = null
        val machine = homeFeedMachine
        machine?.reset()
        homeRefreshScope.launch {
            try {
                val hydrated = appRepository.hydrateHome(force = true)
                if (hydrated != null) {
                    shellSnapshot = shellSnapshot.copy(home = hydrated)
                }
                if (machine != null) {
                    val home = hydrated ?: shellSnapshot.home
                    machine.prime(songs = home.trending, albums = home.charts)
                    machine.loadMore()
                }
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                NetworkRuntime.bestEffortFailure("home.ui.refresh", t)
            } finally {
                homeRefreshing = false
            }
        }
    }

    LaunchedEffect(appRepository) {
        refreshCrates()
    }

    LaunchedEffect(refreshSignal, appRepository) {
        if (refreshSignal > 0) {
            val refreshed = appRepository.snapshot()
            shellSnapshot = refreshed
            playlists = refreshed.playlists
            downloads = refreshed.downloads
        }
    }

    // React Navigation's default back contract: close the top overlay first,
    // then return to the first tab; only then let the system handle back.
    BackHandler(enabled = overlays.isNotEmpty() || tab != PulseTab.HOME) {
        if (overlays.isNotEmpty()) {
            close()
        } else {
            tab = PulseTab.HOME
        }
    }

    fun play(tracks: List<Track>, index: Int) {
        if (tracks.isEmpty()) return
        playerController.playQueue(tracks, index)
        open(PulseOverlay.Player)
    }

    // B23/#110: SEARCH_CLICK belongs ONLY to real Search result taps, with
    // the 0-based queue index (TS `rankInResults: index`). Home/Collection/
    // Playlist/later-queue plays never call this path.
    fun playSearchResult(tracks: List<Track>, index: Int) {
        if (tracks.isEmpty()) return
        val clicked = tracks.getOrNull(index)
        if (clicked != null) {
            searchBackend?.noteResultClick(clicked, index)
        }
        play(tracks, index)
    }

    fun loadHomeFeedMore(retry: Boolean = false) {
        val machine = homeFeedMachine ?: return
        if (homeFeedJob?.isActive == true) return
        homeFeedJob = homeFeedScope.launch {
            try {
                if (retry) machine.retry() else machine.loadMore()
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                NetworkRuntime.bestEffortFailure("home.ui.feed", t)
            }
        }
    }

    fun pageToMeta(
        page: PulseSearchPage,
        shownCount: Int,
        zeroQuery: String = "",
    ): SearchMeta = SearchMeta(
        degraded = page.degraded,
        verifiedCount = shownCount,
        correctedTo = page.correctedTo,
        partialArtists = page.partialArtists,
        zeroQuery = zeroQuery,
        lyricsLine = page.tracks.firstOrNull { it.lyricMatch }?.matchedLine,
        sigState = page.sigState,
        probes = page.probes,
        topReason = page.topReason,
        relaxedQuery = page.relaxedQuery,
        hasMore = page.hasMore && shownCount > 0,
        endNote = page.endNote,
        ytUnavailable = page.ytUnavailable,
    )

    fun loadMoreSearch() {
        if (searchVibeMode) return
        val backend = searchBackend ?: return
        val q = searchQuery
        if (q.isBlank() || searchLoading || searchMeta.loadingMore || !searchMeta.hasMore || searchResults.isEmpty()) return
        val gen = searchGeneration[0]
        val source = searchSource
        val nextPage = searchPage + 1
        searchMeta = searchMeta.copy(loadingMore = true, endNote = null)
        loadMoreJob?.cancel()
        loadMoreJob = searchScope.launch {
            try {
                val response = backend.search(q, source, nextPage)
                if (gen != searchGeneration[0]) return@launch
                val pageData = response.page
                val prev = searchResults
                val merged = mergeUniqueTracks(prev, pageData.tracks)
                val fresh = merged.size - prev.size
                searchResults = merged
                searchPage = nextPage
                val more = if (source == SearchSource.YOUTUBE) {
                    pageData.hasMore && merged.isNotEmpty()
                } else {
                    searchHasMore(pageData.receivedCount, fresh) && merged.isNotEmpty()
                }
                searchMeta = searchMeta.copy(
                    verifiedCount = merged.size,
                    loadingMore = false,
                    hasMore = more,
                    endNote = when {
                        source == SearchSource.YOUTUBE -> pageData.endNote
                        !more -> SearchSpec.END_OF_RESULTS
                        else -> pageData.endNote
                    },
                    degraded = searchMeta.degraded || pageData.degraded,
                    ytUnavailable = searchMeta.ytUnavailable || pageData.ytUnavailable,
                )
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                if (gen == searchGeneration[0]) {
                    NetworkRuntime.bestEffortFailure("search.ui.loadMore", t)
                    searchMeta = searchMeta.copy(
                        loadingMore = false,
                        hasMore = false,
                        endNote = "COULDN'T LOAD MORE — CHECK YOUR CONNECTION",
                    )
                }
            }
        }
    }

    fun submitSearch(query: String, source: SearchSource, page: Int, vibe: Boolean) {
        val q = query.trim()
        val backend = searchBackend
        searchJob?.cancel()
        loadMoreJob?.cancel()
        noteHitsJob?.cancel()
        verifyJob?.cancel()
        searchGeneration[0] += 1
        val gen = searchGeneration[0]
        searchQuery = q
        searchSource = source
        searchVibeMode = vibe
        if (q.isEmpty()) {
            searchResults = emptyList()
            searchMeta = SearchMeta()
            searchNoteHits = emptyList()
            searchVibeChips = emptyList()
            searchLoading = false
            searchPage = 1
            backend?.cancelActive()
            backend?.cancelPrefetch()
            return
        }
        if (backend == null) {
            searchResults = emptyList()
            searchNoteHits = emptyList()
            searchVibeChips = emptyList()
            searchMeta = SearchMeta(endNote = "SEARCH ENGINE NOT CONNECTED IN THIS PREVIEW")
            searchLoading = false
            searchPage = 1
            return
        }
        val targetPage = page.coerceAtLeast(1)
        if (targetPage <= 1) {
            searchResults = emptyList()
            searchNoteHits = emptyList()
            searchMeta = SearchMeta()
            searchVibeChips = emptyList()
            searchPage = 1
        }
        searchLoading = true
        suspend fun recordRecentAndRefresh() {
            try {
                backend.recordRecent(q)
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                NetworkRuntime.bestEffortFailure("search.ui.recordRecent", t)
            }
            searchRecents = try {
                backend.recentSearches()
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                NetworkRuntime.bestEffortFailure("search.ui.recents", t)
                searchRecents
            }
        }
        if (targetPage <= 1 && q.length >= 3) {
            noteHitsJob = searchScope.launch {
                val hits = try {
                    backend.noteHits(q)
                } catch (c: CancellationException) {
                    throw c
                } catch (t: Throwable) {
                    NetworkRuntime.bestEffortFailure("search.ui.notes", t)
                    emptyList()
                }
                if (gen == searchGeneration[0]) searchNoteHits = hits
            }
        }
        searchJob = searchScope.launch {
            try {
                // #116 — VIBE routes through the shipped vibeSearch engine
                // (catalog adapter); YouTube keeps priority as in TS.
                if (vibe && source == SearchSource.CATALOG) {
                    val vibePage = backend.vibeSearch(q, limit = 25)
                    if (gen != searchGeneration[0]) return@launch
                    searchResults = vibePage.tracks
                    searchPage = targetPage
                    searchVibeChips = vibePage.chips
                    searchMeta = SearchMeta(
                        degraded = false,
                        verifiedCount = vibePage.tracks.size,
                        hasMore = false,
                        endNote = null,
                    )
                    searchLoading = false
                    if (targetPage <= 1) recordRecentAndRefresh()
                    return@launch
                }
                val response = backend.search(
                    query = q,
                    source = source,
                    page = targetPage,
                    onEarly = { early ->
                        if (gen == searchGeneration[0]) {
                            searchResults = early.tracks
                            searchMeta = pageToMeta(early, early.tracks.size)
                            searchPage = targetPage
                        }
                    },
                )
                if (gen != searchGeneration[0]) return@launch
                val pageData = response.page
                val prev = searchResults
                val nextTracks = if (targetPage > 1) {
                    mergeUniqueTracks(prev, pageData.tracks)
                } else {
                    seatbeltPaint(pageData.tracks, prev)
                }
                searchResults = nextTracks
                searchPage = targetPage
                val zeroQuery = if (nextTracks.isEmpty()) q else ""
                searchMeta = pageToMeta(pageData, nextTracks.size, zeroQuery)
                searchLoading = false
                // TS SearchScreen.tsx: thin first page (<15 rows) eagerly
                // composes page 2 from the same generation instead of making
                // the user tap load-more.
                if (
                    targetPage <= 1 &&
                    nextTracks.size < SearchSpec.FIRST_PAGE_TOPUP_THRESHOLD &&
                    searchMeta.hasMore
                ) {
                    loadMoreSearch()
                }
                val verifier = response.verifyLyrics
                if (verifier != null && targetPage <= 1 && nextTracks.isNotEmpty()) {
                    verifyJob?.cancel()
                    verifyJob = searchScope.launch {
                        val verdicts = try {
                            verifier.verify(nextTracks)
                        } catch (c: CancellationException) {
                            throw c
                        } catch (t: Throwable) {
                            NetworkRuntime.bestEffortFailure("search.ui.verifyLyrics", t)
                            emptyMap()
                        }
                        if (gen != searchGeneration[0] || verdicts.isEmpty()) return@launch
                        val updated = searchResults.map { track ->
                            val line = verdicts[track.id]
                            if (line != null && !track.lyricMatch) {
                                track.copy(lyricMatch = true, matchedLine = line)
                            } else {
                                track
                            }
                        }
                        val verified = updated.filter { it.lyricMatch }
                        val ordered = if (verified.isEmpty()) updated else verified + updated.filterNot { it.lyricMatch }
                        searchResults = ordered
                        if (verified.isNotEmpty()) {
                            searchMeta = searchMeta.copy(
                                lyricsLine = verified.firstOrNull()?.matchedLine,
                                verifiedCount = ordered.size,
                            )
                        }
                    }
                }
                if (targetPage <= 1) recordRecentAndRefresh()
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                if (gen == searchGeneration[0]) {
                    NetworkRuntime.bestEffortFailure("search.ui.search", t)
                    searchLoading = false
                    searchMeta = searchMeta.copy(
                        degraded = true,
                        loadingMore = false,
                        endNote = "SEARCH FAILED — CHECK YOUR CONNECTION",
                    )
                }
            } finally {
                if (gen == searchGeneration[0]) searchLoading = false
            }
        }
    }

    fun handleQueryChange(text: String, source: SearchSource, vibe: Boolean) {
        val q = text.trim()
        searchVibeMode = vibe
        if (q.isEmpty()) {
            searchJob?.cancel()
            loadMoreJob?.cancel()
            noteHitsJob?.cancel()
            verifyJob?.cancel()
            searchGeneration[0] += 1
            searchQuery = ""
            searchSource = source
            searchResults = emptyList()
            searchMeta = SearchMeta()
            searchNoteHits = emptyList()
            searchVibeChips = emptyList()
            searchLoading = false
            searchPage = 1
            searchBackend?.cancelActive()
            searchBackend?.cancelPrefetch()
            return
        }
        val backend = searchBackend ?: return
        // TS SearchScreen.tsx:618 — VIBE reads its own pipeline, never the
        // keyword catalog prefetch.
        if (source == SearchSource.CATALOG && !vibe && q.length >= 3) {
            backend.prefetch(q)
        } else {
            backend.cancelPrefetch()
        }
    }

    val likedTracks = remember(appRepository, uiState.favorites) {
        appRepository.favoriteTracks(uiState.favorites)
    }
    val collectionScope = rememberCoroutineScope()
    val collectionLoads = remember { mutableSetOf<String>() }

    fun updateCollectionRoute(collectionId: String, transform: (PulseOverlay.CollectionRoute) -> PulseOverlay.CollectionRoute) {
        overlays = overlays.map { overlay ->
            if (overlay is PulseOverlay.CollectionRoute && overlay.collection.id == collectionId) {
                transform(overlay)
            } else {
                overlay
            }
        }
    }

    fun loadCollectionTracks(collection: Collection) {
        val host = repository ?: return
        if (!collectionLoads.add(collection.id)) return
        updateCollectionRoute(collection.id) { it.copy(loading = true, failed = false) }
        collectionScope.launch {
            try {
                val loaded = try {
                    host.loadCollectionTracks(collection)
                } catch (c: CancellationException) {
                    throw c
                } catch (t: Throwable) {
                    NetworkRuntime.bestEffortFailure("collection.load.${collection.kind?.wire ?: "unknown"}", t)
                    null
                }
                if (loaded.isNullOrEmpty()) {
                    updateCollectionRoute(collection.id) { it.copy(loading = false, failed = true) }
                } else {
                    host.cacheCollectionTracks(collection, loaded)
                    val albums = if (collection.kind == CollectionKind.ARTIST) {
                        host.artistAlbumsFor(collection)
                    } else {
                        emptyList()
                    }
                    updateCollectionRoute(collection.id) {
                        it.copy(tracks = loaded, loading = false, failed = false, artistAlbums = albums)
                    }
                }
            } finally {
                collectionLoads.remove(collection.id)
            }
        }
    }

    fun openCollection(collection: Collection, tracks: List<Track>? = null) {
        val resolved = tracks ?: when {
            collection.id == "liked" ||
                collection.id == shellSnapshot.likedCollection.id ||
                collection.title == "Liked Songs" -> likedTracks
            else -> appRepository.tracksForCollection(collection)
        }
        val lazyKind = collection.kind == CollectionKind.ALBUM ||
            collection.kind == CollectionKind.CHART ||
            collection.kind == CollectionKind.ARTIST
        val needsLoad = tracks == null && lazyKind && repository != null &&
            (resolved.isEmpty() || collection.kind == CollectionKind.ARTIST)
        val albums = if (collection.kind == CollectionKind.ARTIST) {
            appRepository.artistAlbumsFor(collection)
        } else {
            emptyList()
        }
        open(PulseOverlay.CollectionRoute(collection, resolved, loading = needsLoad, artistAlbums = albums))
        if (needsLoad) loadCollectionTracks(collection)
    }

    fun artistCollection(artist: String, artwork: String = ""): Collection = Collection(
        id = "artist-${artist.lowercase().replace(' ', '-')}",
        title = artist,
        artwork = artwork,
        subtitle = "Artist",
        kind = CollectionKind.ARTIST,
    )

    fun openArtist(artist: String, artwork: String = "") {
        val collection = artistCollection(artist, artwork)
        openCollection(collection)
    }

    fun handleLibraryItem(item: LibraryItem) {
        when {
            item.kind == "stats" -> {
                val host = onOpenStats
                if (host != null) host() else open(PulseOverlay.Premium)
            }
            item.kind == "liked" -> openCollection(shellSnapshot.likedCollection, likedTracks)
            item.playlistId != null -> open(PulseOverlay.PlaylistRoute(item.playlistId))
            item.kind == "crate" -> openCollection(
                Collection(
                    id = "crate-${item.key}",
                    title = item.title,
                    artwork = item.artwork,
                    subtitle = "Smart crate",
                ),
                item.tracks,
            )
            item.kind == "album" -> openCollection(
                Collection(id = item.key, title = item.title, artwork = item.artwork, subtitle = "Album", kind = CollectionKind.ALBUM),
                item.tracks,
            )
            item.kind == "artist" -> openArtist(item.title, item.artwork)
            item.tracks.isNotEmpty() -> openCollection(
                Collection(id = "item-${item.key}", title = item.title, artwork = item.artwork, subtitle = item.subtitle, kind = CollectionKind.ALBUM),
                item.tracks,
            )
            else -> toast = "${item.title.uppercase()} — NOTHING FILED HERE YET"
        }
    }

    val libraryData = LibraryData(
        playlists = playlists,
        favorites = likedTracks,
        recents = shellSnapshot.recents,
        downloads = downloads,
        crates = crates,
    )

    suspend fun saveTrackOffline(track: Track): Boolean {
        // #124: never block the UI thread on HTTP/file I/O even if a host
        // implementation fails to switch dispatchers inside its suspend call.
        val ok = withContext(Dispatchers.IO) { appRepository.downloadTrack(track) }
        if (ok) {
            downloads = listOf(track) + downloads.filterNot { it.id == track.id }
        }
        return ok
    }

    val homeData = remember(shellSnapshot.home, likedTracks) {
        // Home and Library share one live favorites source (#66); an empty
        // live set must never fall back to demo/snapshot favorites.
        shellSnapshot.home.copy(favorites = likedTracks)
    }
    val activeShown = uiState.active ?: uiState.optimistic
    // #107 — live session readout for the player vibe strip; cold stays
    // WARMUP / E 0% — refreshed on track change and every 20 s (TS parity).
    var playerVibe by remember(playerController) { mutableStateOf(playerController.sessionReadout()) }
    LaunchedEffect(playerController, activeShown?.id) {
        playerVibe = playerController.sessionReadout()
    }
    LaunchedEffect(playerController) {
        while (true) {
            delay(20_000L)
            playerVibe = playerController.sessionReadout()
        }
    }
    // #119: explicit fetch lifecycle keyed on (active track, retry attempt).
    // The loader owns fetch + miss; retries clear the previous miss and
    // re-run both plain and synced shapes through the host seam.
    var lyricAttempt by remember { mutableIntStateOf(0) }
    var loadedLyrics by remember { mutableStateOf<Pair<String, PlayerTrackLyrics>?>(null) }
    var lyricMiss by remember { mutableStateOf(false) }
    var lyricLoading by remember { mutableStateOf(false) }
    val hasLyricsLoader = lyricsLoader != null
    LaunchedEffect(activeShown?.id, lyricAttempt, hasLyricsLoader) {
        val track = activeShown
        val loader = lyricsLoader
        loadedLyrics = null
        lyricMiss = false
        lyricLoading = false
        if (track == null || loader == null) return@LaunchedEffect
        lyricLoading = true
        val fetched = try {
            loader(track)
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            NetworkRuntime.bestEffortFailure("player.lyrics.load", t)
            PlayerTrackLyrics()
        }
        if (activeShown?.id != track.id) return@LaunchedEffect
        loadedLyrics = track.id to fetched
        val hasExcerpt = lyricsExcerptFromPlain(fetched.plainLyrics) != null
        val hasSynced = parseLrc(fetched.syncedLrc).isNotEmpty()
        lyricMiss = !hasExcerpt && !hasSynced
        lyricLoading = false
    }
    val legacySyncedLines = remember(syncedLyricsByTrack, activeShown?.id) {
        parseLrc(syncedLyricsByTrack[activeShown?.id])
    }
    val activeSyncedLines = if (hasLyricsLoader) {
        parseLrc(loadedLyrics?.takeIf { it.first == activeShown?.id }?.second?.syncedLrc)
    } else {
        legacySyncedLines
    }
    val shownLyricsExcerpt = if (hasLyricsLoader) {
        lyricsExcerptFromPlain(loadedLyrics?.takeIf { it.first == activeShown?.id }?.second?.plainLyrics)
    } else {
        activeShown?.lyricsSnippet
    }
    val shownLyricMiss = if (hasLyricsLoader) {
        lyricMiss && loadedLyrics?.first == activeShown?.id
    } else {
        activeShown?.hasLyrics == false
    }
    val activeMemories = remember(appRepository, activeShown?.id, memoriesVersion) {
        activeShown?.let { appRepository.memories(it) }.orEmpty()
    }
    val activeBookmarks = remember(appRepository, activeShown?.id, bookmarksVersion) {
        activeShown?.let { appRepository.bookmarks(it) }.orEmpty()
    }
    val top = overlays.lastOrNull()

    CompositionLocalProvider(LocalTrackDisplayLens provides metaOverrideLens) {
    BoxWithConstraints(modifier = modifier.fillMaxSize().background(PulseColors.paper)) {
        val windowSizeClass = pulseWindowSizeClass(maxWidth, maxHeight)
        val wideLayout = windowSizeClass.isWideLayout()
        if (top == null) {
            PulseShellLayout(
                wide = wideLayout,
                current = tab,
                onSelect = { tab = it },
            ) {
                    when (tab) {
                        PulseTab.HOME -> HomeScreen(
                            data = homeData,
                            onPlay = ::play,
                            onOpenArtist = { artist -> openArtist(artist) },
                            onOpenCollection = { col -> openCollection(col) },
                            onOpenAI = {
                                val ai = playlists.firstOrNull { it.aiGenerated }
                                if (ai != null) open(PulseOverlay.PlaylistRoute(ai.id)) else tab = PulseTab.LIBRARY
                            },
                            onOpenStats = { onOpenStats?.invoke() ?: open(PulseOverlay.Premium) },
                            onOpenSearch = { tab = PulseTab.SEARCH },
                            reduceMotion = reduceMotion,
                            dataSaver = dataSaver,
                            feedBatches = if (homeFeed != null) homeFeedUi.batches else emptyList(),
                            feedState = if (homeFeed != null) homeFeedUi.state else null,
                            onLoadMore = if (homeFeed != null) ({ loadHomeFeedMore() }) else null,
                            onRetryFeed = if (homeFeed != null) ({ loadHomeFeedMore(retry = true) }) else null,
                            shelfOrder = homeShelfOrder,
                            onEngageShelf = onShelfEngagement,
                            onRefresh = ::refreshHome,
                            refreshing = homeRefreshing,
                        )

                        PulseTab.SEARCH -> SearchScreen(
                            initialQuery = searchQuery,
                            results = searchResults,
                            meta = searchMeta,
                            recents = emptyList(),
                            recentSearches = searchRecents,
                            noteHits = searchNoteHits,
                            charts = shellSnapshot.home.charts,
                            initialSource = searchSource,
                            initialVibe = searchVibeMode,
                            vibeChips = searchVibeChips,
                            loading = searchLoading,
                            onQuerySubmit = ::submitSearch,
                            onQueryChange = ::handleQueryChange,
                            onVibeModeChange = { searchVibeMode = it },
                            onLoadMore = ::loadMoreSearch,
                            onPlay = ::playSearchResult,
                            onOpenCollection = { col -> openCollection(col) },
                            onClearRecents = {
                                searchRecents = emptyList()
                                searchScope.launch {
                                    val backend = searchBackend ?: return@launch
                                    try {
                                        backend.clearRecents()
                                    } catch (c: CancellationException) {
                                        throw c
                                    } catch (t: Throwable) {
                                        NetworkRuntime.bestEffortFailure("search.ui.clearRecents", t)
                                        searchRecents = try {
                                            backend.recentSearches()
                                        } catch (c: CancellationException) {
                                            throw c
                                        } catch (inner: Throwable) {
                                            NetworkRuntime.bestEffortFailure("search.ui.recents", inner)
                                            searchRecents
                                        }
                                    }
                                }
                            },
                            onOpenWire = { tab = PulseTab.WIRE },
                        )

                        PulseTab.LIBRARY -> LibraryScreen(
                            data = libraryData,
                            onOpenPlaylist = { p -> open(PulseOverlay.PlaylistRoute(p.id)) },
                            onOpenItem = ::handleLibraryItem,
                            onOpenLiked = { tracks -> openCollection(shellSnapshot.likedCollection, tracks) },
                            onOpenPremium = { onOpenPremium?.invoke() ?: open(PulseOverlay.Premium) },
                            onOpenGenreMap = { onOpenGenreMap?.invoke() ?: run { tab = PulseTab.SEARCH } },
                            onOpenStats = { onOpenStats?.invoke() ?: open(PulseOverlay.Premium) },
                            onCreatePlaylist = { rawName ->
                                val name = rawName.trim()
                                if (name.isEmpty()) {
                                    null
                                } else {
                                    appRepository.createPlaylist(name)?.also { created ->
                                        playlists = playlists + created
                                    }
                                }
                            },
                            onRenamePlaylist = { target, rawName ->
                                val name = rawName.trim()
                                if (name.isEmpty()) {
                                    false
                                } else {
                                    val persisted = appRepository.renamePlaylist(target.id, name)
                                    if (persisted) {
                                        playlists = playlists.map {
                                            if (it.id == target.id) it.copy(name = name) else it
                                        }
                                    }
                                    persisted
                                }
                            },
                            onDeletePlaylist = { target ->
                                val persisted = appRepository.deletePlaylist(target.id)
                                if (persisted) {
                                    playlists = playlists.filterNot { it.id == target.id }
                                }
                                persisted
                            },
                            onRefreshCrates = ::refreshCrates,
                            reduceMotion = reduceMotion,
                            dataSaver = dataSaver,
                        )

                        PulseTab.WIRE -> if (wireContent != null) {
                            wireContent()
                        } else {
                            PulseWireUnavailable()
                        }
                    }
                }

            if (activeShown != null) {
                MiniPlayer(
                    active = uiState.active,
                    optimistic = uiState.optimistic,
                    isPlaying = uiState.isPlaying,
                    loading = uiState.loading,
                    favoriteIds = uiState.favorites,
                    positionMs = uiState.positionMs,
                    durationMs = if (uiState.durationMs > 0L) uiState.durationMs else (activeShown.duration * 1000.0).toLong(),
                    onOpen = { open(PulseOverlay.Player) },
                    onToggleLike = { playerController.toggleLike(it) },
                    onTogglePlay = { playerController.togglePlay() },
                    onNext = { playerController.next() },
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(start = if (wideLayout) PulseAdaptiveSpec.NAV_RAIL_WIDTH_DP.dp else 0.dp)
                        .padding(
                            bottom = if (wideLayout) {
                                PulseAdaptiveSpec.WIDE_BOTTOM_OFFSET_DP.dp
                            } else {
                                MiniSpec.FLOAT_BOTTOM_OFFSET_DP.dp +
                                    WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() +
                                    PulseTabBarSpec.MINI_PLAYER_GAP_DP.dp
                            },
                        ),
                )
            }
        } else {
            key(top) {
                when (top) {
                    PulseOverlay.Player -> {
                        val activeDisplay = activeShown?.let(metaOverrideLens)
                        val playerPalette = if (activeDisplay != null) {
                            rememberPulsePalette(activeDisplay.id, activeDisplay.artwork, appRepository)
                        } else {
                            null
                        }
                        PlayerScreen(
                            controller = playerController,
                            state = uiState,
                            palette = playerPalette,
                            energy = activeShown?.let { playerController.energyFor(it) },
                            trackKey = activeShown?.id,
                            metaOverrideLens = metaOverrideLens,
                            onSaveMetaOverride = onSaveMetaOverride,
                            onResetMetaOverride = onResetMetaOverride,
                            lyricsExcerpt = shownLyricsExcerpt,
                            lyricMiss = shownLyricMiss,
                            lyricsLoading = hasLyricsLoader && (lyricLoading || (activeShown != null && loadedLyrics?.first != activeShown?.id && !shownLyricMiss)),
                            syncedLines = activeSyncedLines,
                            onRetryLyrics = {
                                if (hasLyricsLoader && activeShown != null) {
                                    loadedLyrics = null
                                    lyricMiss = false
                                    lyricLoading = true
                                    lyricAttempt += 1
                                }
                            },
                            intelOff = liveIntelOff,
                            onQueueSheetOpen = {
                                liveIntelOff = intelOffProvider?.invoke() ?: intelOff
                            },
                            memories = activeMemories,
                            bookmarksSec = activeBookmarks,
                            vibeLabel = PlayerVibeSpec.label(playerVibe.vibe),
                            vibeEnergy = playerVibe.energy,
                            vibeListens = playerVibe.listens,
                            haptics = hapticsHost,
                            onBack = ::close,
                            shareHost = shareHost,
                            onCast = {},
                            onSave = {
                                val track = activeShown
                                when {
                                    track == null -> toast = "NOTHING PLAYING TO SAVE"
                                    downloads.any { it.id == track.id } -> toast = "ALREADY SAVED OFFLINE"
                                    track.id in pendingDownloads ->
                                        toast = "SAVING OFFLINE — ${track.title.uppercase()}"
                                    else -> {
                                        pendingDownloads = pendingDownloads + track.id
                                        toast = "SAVING OFFLINE — ${track.title.uppercase()}"
                                        downloadScope.launch {
                                            val ok = try {
                                                saveTrackOffline(track)
                                            } finally {
                                                pendingDownloads = pendingDownloads - track.id
                                            }
                                            toast = if (ok) {
                                                "SAVED OFFLINE — ${track.title.uppercase()}"
                                            } else {
                                                "OFFLINE SAVE FAILED — DOWNLOAD DID NOT COMPLETE"
                                            }
                                        }
                                    }
                                }
                            },
                            onArmFocus = { minutes -> playerController.armFocus(minutes) },
                            onCancelFocus = { playerController.cancelFocus() },
                            onSkipFocusPhase = { playerController.skipFocusPhase() },
                            onTagMemory = { note ->
                                val track = activeShown
                                if (track != null) {
                                    if (appRepository.addMemory(track, note) != null) {
                                        memoriesVersion += 1
                                    } else {
                                        toast = "COULD NOT SAVE THE MEMORY"
                                    }
                                }
                            },
                            onDeleteMemory = { id ->
                                val track = activeShown
                                if (track != null) {
                                    if (appRepository.deleteMemory(track, id) != null) {
                                        memoriesVersion += 1
                                    } else {
                                        toast = "COULD NOT REMOVE THE MEMORY"
                                    }
                                }
                            },
                            // #34 — real queue intelligence: the shipped
                            // controller routes these into the MINDBEAT facade
                            // and the :core:audio queue engine.
                            onShiftVibe = { playerController.vibeShiftQueue() },
                            onSortByVibe = { playerController.optimizeQueueByVibe() },
                            onSurpriseMe = { playerController.surpriseMe() },
                            onSingAlongVisible = onSingAlongVisible,
                            onNotForMe = { activeShown?.let(onNotForMe) },
                            onConcertShare = {
                                val queue = uiState.queue
                                when {
                                    queue.isEmpty() -> {
                                        toast = "NOTHING TO SHARE YET — QUEUE SOME SONGS"
                                    }
                                    concertShareHost == null -> {
                                        toast = "COULD NOT BUILD THE CONCERT CODE"
                                    }
                                    else -> {
                                        val host = concertShareHost
                                        concertShareScope.launch {
                                            val refusal = try {
                                                host.shareConcert(queue)
                                            } catch (c: CancellationException) {
                                                throw c
                                            } catch (t: Throwable) {
                                                NetworkRuntime.bestEffortFailure("concert.share", t)
                                                "COULD NOT BUILD THE CONCERT CODE"
                                            }
                                            if (refusal != null) toast = refusal
                                        }
                                    }
                                }
                            },
                            onBookmarkSave = { sec ->
                                val track = activeShown
                                if (track != null) {
                                    val snappedMs = ProgressSpec.snapBookmarkPosition((sec * 1000.0).roundToInt().toLong())
                                    if (appRepository.saveBookmark(track, snappedMs / 1000.0) != null) {
                                        bookmarksVersion += 1
                                        hapticsHost.fire(HapticAction.BOOKMARK_SAVE, track)
                                    } else {
                                        toast = "COULD NOT SAVE THE BOOKMARK"
                                    }
                                }
                            },
                            onBookmarkDelete = { sec ->
                                val track = activeShown
                                if (track != null) {
                                    if (appRepository.deleteBookmark(track, sec) != null) {
                                        bookmarksVersion += 1
                                    } else {
                                        toast = "COULD NOT REMOVE THE BOOKMARK"
                                    }
                                }
                            },
                        )
                    }

                    is PulseOverlay.CollectionRoute -> {
                        val artwork = top.collection.artwork.ifBlank {
                            top.tracks.firstOrNull()?.artwork.orEmpty()
                        }
                        val collectionPalette = rememberPulsePalette(top.collection.id, artwork, appRepository)
                        CollectionScreen(
                            collection = top.collection,
                            tracks = top.tracks,
                            favorites = uiState.favorites,
                            loading = top.loading,
                            failed = top.failed,
                            onRetry = if (top.collection.kind == CollectionKind.ALBUM ||
                                top.collection.kind == CollectionKind.CHART ||
                                top.collection.kind == CollectionKind.ARTIST
                            ) {
                                { loadCollectionTracks(top.collection) }
                            } else {
                                null
                            },
                            artistAlbums = if (top.collection.kind == CollectionKind.ARTIST) {
                                top.artistAlbums
                            } else {
                                emptyList()
                            },
                            palette = collectionPalette,
                            onBack = ::close,
                            onPlay = ::play,
                            onToggleLike = { playerController.toggleLike(it) },
                            isDownloaded = { track -> downloads.any { it.id == track.id } },
                            onDownloadTrack = { track -> saveTrackOffline(track) },
                            onOpenCollection = { col -> openCollection(col) },
                        )
                    }

                    is PulseOverlay.PlaylistRoute -> {
                        val playlist = playlists.firstOrNull { it.id == top.playlistId }
                        if (playlist != null) {
                            val playlistPalette = rememberPulsePalette(
                                playlist.id,
                                playlist.tracks.firstOrNull()?.artwork,
                                appRepository,
                            )
                            PlaylistScreen(
                                playlist = playlist,
                                palette = playlistPalette,
                                onBack = ::close,
                                onPlay = ::play,
                                onRemoveTrack = { trackId ->
                                    if (appRepository.removeTrackFromPlaylist(playlist.id, trackId)) {
                                        playlists = playlists.map { p ->
                                            if (p.id == playlist.id) {
                                                p.copy(tracks = CollectionSpec.removeTrack(p.tracks, trackId))
                                            } else {
                                                p
                                            }
                                        }
                                    }
                                },
                                onPersistPin = { pinned ->
                                    if (appRepository.setPlaylistPinned(playlist.id, pinned)) {
                                        val refreshed = appRepository.snapshot().playlists
                                            .firstOrNull { it.id == playlist.id }
                                        if (refreshed != null) {
                                            playlists = playlists.map { p ->
                                                if (p.id == playlist.id) refreshed else p
                                            }
                                        }
                                    }
                                },
                            )
                        } else {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                MonoText(text = "CRATE NOT FOUND", size = 11.sp, bold = true, color = PulseColors.ink60)
                            }
                        }
                    }

                    PulseOverlay.Premium -> PremiumScreen(
                        onBack = ::close,
                        onAudit = {
                            close()
                            val host = onOpenStats
                            if (host != null) host() else open(PulseOverlay.Player)
                        },
                    )
                }
            }
        }

        PulseToastHost(
            message = toast,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = if (top == null) MiniSpec.TOAST_BOTTOM_DP.dp else 28.dp),
        )

        if (overlayStorage != null) {
            PulseOverlayHost(
                storage = overlayStorage,
                ledger = overlayLedger ?: overlayStorage,
                ready = mindbeatReady,
                catalog = overlayArtists,
                modifier = Modifier.fillMaxSize(),
                onOnboardingDone = { result ->
                    onOnboardingDone(result)
                    // #93 — the name / onboarding writes landed on IO before
                    // this callback; refresh the shell so the Home masthead
                    // shows the entered name immediately.
                    val refreshed = appRepository.snapshot()
                    shellSnapshot = refreshed
                    playlists = refreshed.playlists
                    downloads = refreshed.downloads
                    crates = refreshed.crates
                },
            )
        }
    }
    }
}

@Composable
private fun PulseShellLayout(
    wide: Boolean,
    current: PulseTab,
    onSelect: (PulseTab) -> Unit,
    content: @Composable () -> Unit,
) {
    if (wide) {
        Row(modifier = Modifier.fillMaxSize()) {
            PulseNavRail(current = current, onSelect = onSelect)
            Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
                content()
            }
        }
    } else {
        Column(modifier = Modifier.fillMaxSize()) {
            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                content()
            }
            PulseTabBar(
                current = current,
                onSelect = onSelect,
            )
        }
    }
}

@Composable
private fun PulseNavRail(
    current: PulseTab,
    onSelect: (PulseTab) -> Unit,
) {
    Column(
        modifier = Modifier
            .width(PulseAdaptiveSpec.NAV_RAIL_WIDTH_DP.dp)
            .fillMaxHeight()
            .background(PulseColors.paper)
            .border(2.dp, PulseColors.ink)
            .testTag("pulse-nav-rail")
            .padding(vertical = 18.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        PulseTab.entries.forEach { tab ->
            val active = tab == current
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(64.dp)
                    .testTag("tab-${tab.route}")
                    .clickable { onSelect(tab) },
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = tab.glyph,
                        color = if (active) PulseColors.ink else PulseColors.ink40,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.Center,
                    )
                    MonoText(
                        text = tab.label,
                        size = PulseTabBarSpec.LABEL_SIZE_SP.sp,
                        bold = true,
                        color = if (active) PulseColors.ink else PulseColors.ink40,
                        letterSpacing = PulseTabBarSpec.LABEL_LETTER_SPACING_SP.sp,
                        modifier = Modifier.padding(top = 3.dp),
                    )
                }
                if (active) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.CenterStart)
                            .width(PulseTabBarSpec.NAVDOT_SIZE_DP.dp)
                            .height(PulseTabBarSpec.NAVDOT_SIZE_DP.dp)
                            .background(PulseColors.orange)
                            .testTag("tab-navdot-${tab.route}"),
                    )
                }
            }
        }
    }
}

@Composable
private fun PulseTabBar(
    current: PulseTab,
    onSelect: (PulseTab) -> Unit,
) {
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(PulseTabBarSpec.HEIGHT_DP.dp + navBottom)
            .background(PulseColors.paper)
            .drawBehind {
                drawRect(
                    color = PulseColors.ink,
                    topLeft = Offset.Zero,
                    size = Size(size.width, PulseTabBarSpec.BORDER_TOP_DP.dp.toPx()),
                )
            }
            .testTag("pulse-tab-bar")
            .padding(
                top = PulseTabBarSpec.PADDING_TOP_DP.dp,
                bottom = PulseTabBarSpec.PADDING_BOTTOM_DP.dp + navBottom,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PulseTab.entries.forEach { tab ->
            val active = tab == current
            val tint = if (active) PulseColors.ink else PulseColors.ink40
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .testTag("tab-${tab.route}")
                    .semantics { selected = active }
                    .clickable { onSelect(tab) },
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Box(
                    modifier = Modifier.size(PulseTabBarSpec.ICON_SIZE_DP.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = tab.glyph,
                        color = tint,
                        fontSize = PulseTabBarSpec.ICON_GLYPH_SIZE_SP.sp,
                        lineHeight = PulseTabBarSpec.ICON_GLYPH_SIZE_SP.sp,
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                    )
                }
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(
                        modifier = Modifier
                            .padding(top = 1.dp)
                            .height(16.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        MonoText(
                            text = tab.label,
                            size = PulseTabBarSpec.LABEL_SIZE_SP.sp,
                            bold = true,
                            color = tint,
                            letterSpacing = PulseTabBarSpec.LABEL_LETTER_SPACING_SP.sp,
                            maxLines = 1,
                        )
                    }
                    if (active) {
                        Box(
                            modifier = Modifier
                                .padding(top = PulseTabBarSpec.NAVDOT_MARGIN_TOP_DP.dp)
                                .size(PulseTabBarSpec.NAVDOT_SIZE_DP.dp)
                                .background(PulseColors.orange)
                                .testTag("tab-navdot-${tab.route}"),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PulseWireUnavailable() {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(PulseColors.paper)
            .testTag("wire-unavailable"),
        contentAlignment = Alignment.Center,
    ) {
        MonoText(
            text = "WIRE SCREEN NOT MOUNTED",
            size = 10.sp,
            bold = true,
            color = PulseColors.ink40,
            letterSpacing = 1.2.sp,
        )
    }
}
