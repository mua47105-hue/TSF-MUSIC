package com.tsf.music

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tsf.music.core.designsystem.MonoText
import com.tsf.music.core.designsystem.PulseColors
import com.tsf.music.core.database.MetaOverride
import com.tsf.music.core.database.MetaOverrides
import com.tsf.music.core.database.TsfStore
import com.tsf.music.core.mindbeat.CatalogApi
import com.tsf.music.core.mindbeat.GenerateOptions
import com.tsf.music.core.mindbeat.MoodPoint
import com.tsf.music.core.mindbeat.generatePlaylistV2
import com.tsf.music.core.model.ListeningStats
import com.tsf.music.core.model.SourceSurface
import com.tsf.music.core.model.Track
import com.tsf.music.core.model.recordingKey
import com.tsf.music.core.network.FeedFetchers
import com.tsf.music.core.network.FeedOptions
import com.tsf.music.core.network.NetworkRuntime
import com.tsf.music.core.network.searchAlbumCollections
import com.tsf.music.core.network.searchSaavn
import com.tsf.music.core.search.searchMusicV2
import com.tsf.music.feature.ai.DecadeRadioMix
import com.tsf.music.feature.ai.DnaBlendStatus
import com.tsf.music.feature.ai.GenreExplorerScreen
import com.tsf.music.feature.ai.GenrePlaybackHost
import com.tsf.music.feature.ai.MindbeatWireScreen
import com.tsf.music.feature.ai.MoodJourneyMix
import com.tsf.music.feature.ai.MoodJourneySpec
import com.tsf.music.feature.ai.PremiumScreen
import com.tsf.music.feature.ai.RewindUiState
import com.tsf.music.feature.ai.StatsPlaybackHost
import com.tsf.music.feature.ai.StatsScreen
import com.tsf.music.feature.ai.StatsUiState
import com.tsf.music.feature.ai.TasteDnaActions
import com.tsf.music.feature.ai.TasteScreen
import com.tsf.music.feature.ai.TasteSpec
import com.tsf.music.feature.ai.TasteUiState
import com.tsf.music.feature.ai.WireJourneyHost
import com.tsf.music.feature.ai.WireSpec
import com.tsf.music.feature.ai.WireUiState
import com.tsf.music.feature.ai.GeneratedMixUi
import com.tsf.music.feature.ai.concertRowToTracks
import com.tsf.music.feature.ai.decodeConcert
import com.tsf.music.feature.core.AndroidShareHost
import com.tsf.music.feature.core.OnboardingSpec
import com.tsf.music.feature.core.PagerHomeFeed
import com.tsf.music.feature.core.PlayerController
import com.tsf.music.feature.core.PlayerMetaEditResult
import com.tsf.music.feature.core.PlayerTrackLyrics
import com.tsf.music.feature.core.PulseApp
import com.tsf.music.feature.core.SharedPreferencesOverlayStorage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

/**
 * Wave 0-4 legacy tab contract (locked by `TsfShellTest`). The shipped
 * Wave 7 shell replaces the static placeholder with the real `:feature:core`
 * PULSE app and `:feature:ai` screens; the tab vocabulary remains exported so
 * the historical contract test keeps passing.
 */
enum class TsfTab(val route: String, val label: String, val testTag: String) {
    HOME("home", "Front", "tab-home"),
    SEARCH("search", "Index", "tab-search"),
    LIBRARY("library", "Crates", "tab-library"),
    WIRE("wire", "Wire", "tab-wire"),
}

/** Wave 7 (#17) integration destinations wired to the real feature modules. */
/**
 * #59 Wire catalog adapter: `generatePlaylistV2` hunts through the real
 * `:core:search` pipeline (`searchMusicV2`) rather than raw provider calls.
 */
private class SearchV2CatalogApi : CatalogApi {
    override suspend fun search(query: String, limit: Int): List<Track> =
        searchMusicV2(query).tracks.take(limit.coerceAtLeast(0))

    override suspend fun artistTracks(artist: String, limit: Int): List<Track> =
        searchMusicV2("$artist songs").tracks.take(limit.coerceAtLeast(0))

    override suspend fun trending(limit: Int): List<Track> = NetworkCatalogApi().trending(limit)
}

enum class TsfScreen(val label: String, val tag: String) {
    CORE("MUSIC", "app-nav-core"),
    WIRE("WIRE", "app-nav-wire"),
    STATS("STATS", "app-nav-stats"),
    TASTE("TASTE", "app-nav-taste"),
    GENRE("GENRE", "app-nav-genre"),
    PREMIUM("PRO", "app-nav-premium"),
}

/**
 * F23 — honest concert join result copy: queued count from the engine, late
 * join copy when the room started beyond the ±500ms drift window, and the
 * exact resolve-failure toast when no rows reached the engine.
 */
internal fun concertJoinResultToast(queued: Int, late: Boolean): String =
    if (queued <= 0) WireSpec.CONCERT_RESOLVE_FAILED else WireSpec.concertJoinedMessage(queued, late)

/**
 * Real integrated app shell (#17): mounts `:feature:core`'s `PulseApp` over
 * the real `:core:audio` controller from [TsfContainer], and routes to the
 * real `:feature:ai` Compose screens (Wire, Stats, Taste DNA, Genre Explorer,
 * Premium). Wire prompt generation runs through the real `:core:search`
 * pipeline, concert codes play through the real queue, and Stats/Save read
 * and write the real `:core:database` store.
 */
/** G7/A18: UI-held LRC map is bounded alongside the core LRU-100. */
internal const val SYNCED_LYRICS_UI_CAP = 100

internal fun putSyncedLyricsBounded(
    current: Map<String, String>,
    trackId: String,
    lrc: String,
): Map<String, String> {
    val next = LinkedHashMap<String, String>(current)
    next.remove(trackId)
    next[trackId] = lrc
    while (next.size > SYNCED_LYRICS_UI_CAP) {
        next.remove(next.keys.first())
    }
    return next
}

@Composable
fun TsfApp(
    controllerOverride: PlayerController? = null,
    initialScreen: TsfScreen = TsfScreen.CORE,
) {
    val controller = controllerOverride ?: remember { TsfContainer.playerController() }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val runtime = TsfContainer.get()
    val store = runtime.store
    // #126: metadata-override persistence writes SharedPreferences; a
    // single-flight FIFO scope keeps edits/removals ordered off Main.
    val metaPersistScope = remember(runtime) {
        CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    }
    DisposableEffect(metaPersistScope) {
        onDispose { metaPersistScope.cancel() }
    }
    var metaOverrides by remember(runtime) { mutableStateOf(MetaOverrides.getSync()) }
    DisposableEffect(runtime) {
        val unsubscribe = MetaOverrides.subscribe { updated -> metaOverrides = updated }
        onDispose { unsubscribe() }
    }
    val metaOverrideLens: (Track) -> Track = remember(metaOverrides) {
        { track -> MetaOverrides.apply(track, metaOverrides) }
    }
    val onSaveMetaOverride: (Track, String, String, String, String) -> PlayerMetaEditResult =
        remember(runtime, store, metaPersistScope) {
            { track, title, artist, album, artwork ->
                val key = recordingKey(track)
                try {
                    val clean = MetaOverrides.sanitizeFields(title, artist, album, artwork)
                    if (clean == null) {
                        if (MetaOverrides.getSync().containsKey(key)) {
                            MetaOverrides.remove(key) { overrides ->
                                persistMetaOverrides(
                                    metaPersistScope,
                                    store,
                                    overrides,
                                    "app.player.metaOverride.save",
                                )
                            }
                            PlayerMetaEditResult.RESTORED
                        } else {
                            PlayerMetaEditResult.NOTHING_TO_CHANGE
                        }
                    } else {
                        MetaOverrides.save(key, clean, System.currentTimeMillis()) { overrides ->
                            persistMetaOverrides(
                                metaPersistScope,
                                store,
                                overrides,
                                "app.player.metaOverride.save",
                            )
                        }
                        PlayerMetaEditResult.SAVED
                    }
                } catch (t: Throwable) {
                    NetworkRuntime.bestEffortFailure("app.player.metaOverride.save", t)
                    PlayerMetaEditResult.FAILED
                }
            }
        }
    val onResetMetaOverride: (Track) -> PlayerMetaEditResult = remember(store, metaPersistScope) {
        { track ->
            val key = recordingKey(track)
            if (!MetaOverrides.getSync().containsKey(key)) {
                PlayerMetaEditResult.NOTHING_TO_CHANGE
            } else {
                try {
                    MetaOverrides.remove(key) { overrides ->
                        persistMetaOverrides(
                            metaPersistScope,
                            store,
                            overrides,
                            "app.player.metaOverride.reset",
                        )
                    }
                    PlayerMetaEditResult.RESTORED
                } catch (t: Throwable) {
                    NetworkRuntime.bestEffortFailure("app.player.metaOverride.reset", t)
                    PlayerMetaEditResult.FAILED
                }
            }
        }
    }
    val reduceMotion = rememberSystemReduceMotion()
    val searchBackend = remember(runtime) { TsfSearchBackend(runtime) }
    DisposableEffect(searchBackend) {
        onDispose { searchBackend.close() }
    }
    // #126: the container owns the single warmed repository instance so the
    // boot gate can hydrate its off-Main cache before composition reads it.
    val pulseRepository = remember(runtime) { TsfContainer.pulseRepository() }
    val overlayStorage = remember(context.applicationContext) {
        SharedPreferencesOverlayStorage(context.applicationContext, "tsf.store.v1")
    }
    val concertShareHost = remember(context) {
        TsfConcertShareHost { message -> AndroidShareHost(context).shareText(message) }
    }
    val overlayLedger = remember(runtime) { StoreOverlayLedger(store) }
    val overlayArtists = remember { OnboardingSpec.ARTIST_SEEDS }
    val mindbeatReady: suspend () -> Unit = remember(runtime) {
        { withContext(Dispatchers.IO) { runtime.mindbeat.mindbeat.ready() } }
    }
    val playerUiState by controller.state.collectAsState()
    var syncedLyricsByTrack by remember { mutableStateOf<Map<String, String>>(emptyMap()) }

    // ── F17 host seams (#77): the endless home feed pager, the warm shelf
    // bandit order and its engagement reward all route through the real
    // MINDBEAT facade (kill-switch gated inside it).
    val homeFeed = remember(runtime) {
        PagerHomeFeed(
            FeedFetchers(
                searchSongs = { q, page, signal -> searchSaavn(q, 30, signal, page) },
                searchAlbums = { q, page, signal -> searchAlbumCollections(q, page, 20, signal) },
            ),
            options = FeedOptions(
                songQueryGenerator = { runtime.mindbeat.mindbeat.feedSongQueries() },
            ),
        )
    }
    var homeShelfOrder by remember { mutableStateOf<List<String>?>(null) }
    LaunchedEffect(runtime) {
        val facade = runtime.mindbeat.mindbeat
        val present = listOf("crate", "mixes", "onTheRise", "because")
        val ranked = withContext(Dispatchers.IO) {
            facade.init()
            facade.rankHomeShelves(present)
        }
        // TS HomeScreen parity: only a REAL bandit reordering changes the
        // layout (cold arms return input order ⇒ keep null = legacy layout).
        if (ranked != present) homeShelfOrder = ranked
    }
    val onShelfEngagement: (String) -> Unit = remember(runtime) {
        { shelfId ->
            scope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        runtime.mindbeat.mindbeat.noteShelfEngagement(shelfId)
                    }
                } catch (c: CancellationException) {
                    throw c
                } catch (t: Throwable) {
                    NetworkRuntime.bestEffortFailure("app.home.shelfEngagement", t)
                }
            }
        }
    }

    var screen by remember { mutableStateOf(initialScreen) }
    var returnScreen by remember { mutableStateOf(TsfScreen.WIRE) }
    var tasteReturnScreen by remember { mutableStateOf(TsfScreen.WIRE) }
    var wireState by remember { mutableStateOf(WireUiState()) }
    var pulseRefreshTick by remember { mutableIntStateOf(0) }
    var dataSaver by remember { mutableStateOf(false) }
    var tasteState by remember { mutableStateOf(TasteUiState(profile = null, dataSaver = false)) }
    var statsState by remember {
        mutableStateOf(
            StatsUiState(
                stats = ListeningStats(
                    totalPlays = 0,
                    distinctTracks = 0,
                    topArtists = emptyList(),
                    topTracks = emptyList(),
                    minutesEstimate = 0.0,
                ),
                rewind = RewindUiState.Unavailable,
                radar = null,
                loading = true,
            ),
        )
    }
    var toast by remember { mutableStateOf<String?>(null) }

    // F7 — the app renders nothing until the bundled fonts are preloaded
    // (the fonts-ready mark): first paint never flashes a fallback typeface.
    // The first attempt runs synchronously during composition (a fast
    // resource-cache pass); the async path retries only when that failed.
    var fontsReady by remember(context.applicationContext) {
        mutableStateOf(TsfFontGate.preloadBundledFonts(context.applicationContext))
    }
    LaunchedEffect(context.applicationContext, fontsReady) {
        if (!fontsReady) {
            fontsReady = withContext(Dispatchers.Default) {
                TsfFontGate.preloadBundledFonts(context.applicationContext)
            }
        }
    }

    val playResolved: suspend (List<Track>, Int) -> Int = remember(controller) {
        { tracks, startIndex ->
            if (tracks.isEmpty()) {
                0
            } else {
                val real = controller as? TsfPlayerController
                if (real != null) {
                    real.playQueueResolved(tracks, startIndex)
                } else {
                    controller.playQueue(tracks, startIndex)
                    tracks.size
                }
            }
        }
    }
    val wireJourneyHost = remember(runtime, playResolved) {
        object : WireJourneyHost {
            override suspend fun isBrainDisabled(): Boolean =
                withContext(Dispatchers.IO) { runtime.mindbeat.mindbeat.isDisabled() }

            override suspend fun moodJourney(journey: MoodJourneySpec): MoodJourneyMix {
                val result = withContext(Dispatchers.IO) {
                    runtime.mindbeat.mindbeat.moodJourney(
                        from = MoodPoint(journey.fromEnergy, journey.fromValence),
                        to = MoodPoint(journey.toEnergy, journey.toValence),
                    )
                }
                return MoodJourneyMix(
                    tracks = result.tracks,
                    skippedSlots = result.skippedSlots.size,
                )
            }

            override suspend fun playQueue(tracks: List<Track>, startIndex: Int): Int =
                playResolved(tracks, startIndex)
        }
    }
    val statsPlaybackHost = remember(runtime, playResolved) {
        object : StatsPlaybackHost {
            override suspend fun resumeSession(sessionId: String): List<Track>? =
                withContext(Dispatchers.IO) {
                    runtime.mindbeat.mindbeat.resumeSession(sessionId)
                }

            override suspend fun playQueue(tracks: List<Track>, startIndex: Int): Int =
                playResolved(tracks, startIndex)

            override suspend fun isBrainDisabled(): Boolean =
                withContext(Dispatchers.IO) { runtime.mindbeat.mindbeat.isDisabled() }

            override suspend fun decadeRadio(year: Int): DecadeRadioMix {
                val result = withContext(Dispatchers.IO) {
                    runtime.mindbeat.mindbeat.decadeRadio(year)
                }
                return DecadeRadioMix(
                    decadeStart = result.ladder.decadeStart,
                    exact = result.ladder.exact,
                    thin = result.thin,
                    tracks = result.tracks,
                )
            }
        }
    }
    val genrePlaybackHost = remember(playResolved) {
        object : GenrePlaybackHost {
            override suspend fun searchRows(query: String, limit: Int): List<Track> =
                searchMusicV2(query).tracks.take(limit.coerceAtLeast(0))

            override suspend fun playQueue(tracks: List<Track>, startIndex: Int): Int =
                playResolved(tracks, startIndex)
        }
    }

    suspend fun refreshTasteNow() {
        val loaded = loadTasteUiState(runtime, dataSaver)
        tasteState = loaded
        wireState = wireState.copy(disabled = loaded.recsOff, recsOff = loaded.recsOff)
    }

    fun refreshTaste(onFailure: () -> Unit = {}) {
        scope.launch {
            try {
                refreshTasteNow()
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                NetworkRuntime.bestEffortFailure("app.taste.hydrate", t)
                onFailure()
            }
        }
    }

    suspend fun refreshWireSoundNow() {
        val sound = try {
            loadWireSound(runtime)
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            NetworkRuntime.bestEffortFailure("app.wire.sound.hydrate", t)
            null
        }
        wireState = wireState.copy(sound = sound)
    }

    fun refreshWireSound() {
        scope.launch {
            try {
                refreshWireSoundNow()
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                NetworkRuntime.bestEffortFailure("app.wire.sound.hydrate", t)
            }
        }
    }

    fun openStats(returnTo: TsfScreen = screen) {
        returnScreen = returnTo
        screen = TsfScreen.STATS
        scope.launch {
            try {
                statsState = loadStatsUiState(runtime)
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                NetworkRuntime.bestEffortFailure("app.stats.hydrate", t)
                statsState = statsState.copy(loading = false)
            }
        }
    }

    LaunchedEffect(Unit) {
        // #126: hydrate persisted settings off Main before the first loads so
        // composition never performs SharedPreferences disk reads.
        val savedDataSaver = try {
            withContext(Dispatchers.IO) { store.getDataSaver() }
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            NetworkRuntime.bestEffortFailure("app.dataSaver.load", t)
            null
        }
        if (savedDataSaver != null && savedDataSaver != dataSaver) {
            dataSaver = savedDataSaver
            tasteState = tasteState.copy(dataSaver = savedDataSaver)
        }
        refreshTaste()
        refreshWireSound()
        if (initialScreen == TsfScreen.STATS) openStats(returnTo = TsfScreen.CORE)
    }

    val activeTrack = playerUiState.active ?: playerUiState.optimistic
    // #119: one LRCLIB resolution for both plain excerpt + synced LRC,
    // keyed inside PulseApp on (active track, retry attempt). Retains the
    // bounded UI map cap and C33 lyric-mood scoring off Main.
    val trackLyricsLoader: suspend (Track) -> PlayerTrackLyrics = remember(runtime) {
        { track ->
            val loaded = loadTrackLyricsForTrack(track)
            val lrc = loaded.syncedLrc
            if (!lrc.isNullOrBlank()) {
                syncedLyricsByTrack = putSyncedLyricsBounded(syncedLyricsByTrack, track.id, lrc)
            }
            val plain = loaded.plainLyrics
            if (!plain.isNullOrBlank() || !lrc.isNullOrBlank()) {
                try {
                    withContext(Dispatchers.IO) {
                        val mindbeat = runtime.mindbeat.mindbeat
                        if (!plain.isNullOrBlank()) {
                            mindbeat.noteLyricsFetched(track.title, track.artist, plain)
                        }
                        if (!lrc.isNullOrBlank()) {
                            mindbeat.noteLyricsFetched(track.title, track.artist, lrc)
                        }
                    }
                } catch (c: CancellationException) {
                    throw c
                } catch (t: Throwable) {
                    NetworkRuntime.bestEffortFailure("app.lyrics.mood", t)
                }
            }
            loaded
        }
    }

    LaunchedEffect(toast) {
        if (toast != null) {
            delay(2600L)
            toast = null
        }
    }

    fun runWirePrompt(prompt: String, journeyLabel: String? = null) {
        val q = prompt.trim()
        if (q.isEmpty()) {
            toast = "TYPE A VIBE FIRST"
            return
        }
        wireState = if (journeyLabel != null) {
            wireState.copy(journeyBusy = journeyLabel)
        } else {
            wireState.copy(busy = true, stage = 0, result = null)
        }
        scope.launch {
            try {
                val generated = generatePlaylistV2(
                    catalog = SearchV2CatalogApi(),
                    prompt = q,
                    onStage = { stage ->
                        if (journeyLabel == null) {
                            wireState = wireState.copy(stage = WireSpec.stageForPhase(stage.phase))
                        }
                    },
                    opts = GenerateOptions(soundAlikeSeed = activeTrack),
                )
                if (generated.tracks.isEmpty()) {
                    wireState = wireState.copy(
                        busy = false,
                        stage = 5,
                        journeyBusy = null,
                    )
                    toast = WireSpec.NO_SONGS_MATCHED
                } else {
                    wireState = wireState.copy(
                        busy = false,
                        stage = 5,
                        journeyBusy = null,
                        result = GeneratedMixUi(
                            name = generated.name.uppercase(Locale.ROOT).take(40),
                            description = generated.description,
                            tracks = generated.tracks.take(25),
                        ),
                    )
                }
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                NetworkRuntime.bestEffortFailure("app.wire.run", t)
                wireState = wireState.copy(
                    busy = false,
                    stage = 5,
                    journeyBusy = null,
                )
                toast = WireSpec.NETWORK_HICCUP
            }
            refreshWireSound()
        }
    }

    val wireScreen: @Composable () -> Unit = {
        MindbeatWireScreen(
            state = wireState,
            onRun = { prompt -> runWirePrompt(prompt) },
            onSave = {
                val result = wireState.result
                if (result == null || result.tracks.isEmpty()) {
                    toast = "NOTHING TO SAVE YET — RUN A PROMPT FIRST"
                } else {
                    scope.launch {
                        val saved = try {
                            withContext(Dispatchers.IO) {
                                pulseRepository.createPlaylist(result.name, result.tracks)
                            }
                        } catch (c: CancellationException) {
                            throw c
                        } catch (t: Throwable) {
                            NetworkRuntime.bestEffortFailure("app.wire.save", t)
                            null
                        }
                        if (saved == null) {
                            toast = WireSpec.SAVE_FAILED
                        } else {
                            pulseRefreshTick += 1
                            toast = "SAVED TO CRATES — ${result.tracks.size} TRACKS"
                        }
                    }
                }
            },
            onPlayAll = { shuffle ->
                val tracks = wireState.result?.tracks.orEmpty()
                if (tracks.isEmpty()) {
                    toast = "NOTHING TO PLAY YET"
                } else {
                    controller.setSmartShuffle(shuffle)
                    controller.playQueue(tracks, 0)
                }
            },
            onPlayTrack = { index ->
                val tracks = wireState.result?.tracks.orEmpty()
                if (tracks.isNotEmpty()) controller.playQueue(tracks, index.coerceIn(0, tracks.lastIndex))
            },
            onJoinConcert = { code, late ->
                val payload = decodeConcert(code)
                if (payload == null) {
                    toast = "CONCERT CODE NOT FOUND"
                } else {
                    val tracks = concertRowToTracks(payload)
                    if (tracks.isEmpty()) {
                        toast = "CONCERT CODE HAS NO TRACKS"
                    } else {
                        scope.launch {
                            val queued = try {
                                playResolved(tracks, 0)
                            } catch (c: CancellationException) {
                                throw c
                            } catch (t: Throwable) {
                                NetworkRuntime.bestEffortFailure("app.concert.join", t)
                                0
                            }
                            toast = concertJoinResultToast(queued, late)
                        }
                    }
                }
            },
            onOpenStats = { openStats() },
            onToast = { toast = it },
            journeyHost = wireJourneyHost,
        )
    }

    // F7 — nothing renders until the fonts-ready mark flips; the pending
    // state is an honest empty paper shell (no fallback-typeface flash).
    if (!fontsReady) {
        Box(modifier = Modifier.fillMaxSize().background(PulseColors.paper))
        return
    }

    // F32/#84 — the E2E lab's Maestro flows drive the app by testID
    // (`id: search-input`, `id: player-toggle`, …). Compose only exposes
    // `testTag` values to the accessibility tree (and therefore to
    // uiautomator/Maestro) when the root semantics maps them to
    // resource-ids — the exact equivalent of RN's testID prop.
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(PulseColors.paper)
            .semantics { testTagsAsResourceId = true },
    ) {
        YtPoTokenHost(modifier = Modifier.align(Alignment.TopStart))
        // System-back routing parity: the system/gesture BACK key on a
        // routed screen (Stats / Taste / Genre / Premium / legacy Wire)
        // returns exactly like that screen's on-screen back control — the
        // default (no handler) finished the activity and EXITED the app
        // from a secondary screen (E2E 06-tour pressKey: Back failure).
        // On CORE the shell's own handlers (onboarding swallow, player
        // sheets, tab history) stay authoritative — this handler is off.
        BackHandler(enabled = screen != TsfScreen.CORE) {
            screen = when (screen) {
                TsfScreen.TASTE -> tasteReturnScreen
                TsfScreen.PREMIUM -> TsfScreen.CORE
                else -> returnScreen
            }
        }
        when (screen) {
            TsfScreen.CORE -> PulseApp(
                controller = controller,
                reduceMotion = reduceMotion,
                dataSaver = dataSaver,
                wireContent = wireScreen,
                searchBackend = searchBackend,
                homeFeed = homeFeed,
                homeShelfOrder = homeShelfOrder,
                onShelfEngagement = onShelfEngagement,
                overlayStorage = overlayStorage,
                overlayLedger = overlayLedger,
                mindbeatReady = mindbeatReady,
                overlayArtists = overlayArtists,
                onOnboardingDone = { result ->
                    // The overlay commits its storage writes off Main before
                    // this callback; mirror it before PulseApp immediately
                    // calls `repository.snapshot()` for the masthead.
                    if (result.name.isNotEmpty()) {
                        pulseRepository.updateCachedUserName(result.name)
                    }
                    scope.launch {
                        try {
                            withContext(Dispatchers.IO) {
                                val mindbeat = runtime.mindbeat.mindbeat
                                mindbeat.setOnboardingSeeds(result.picked, result.genres)
                                if (result.name.isNotBlank()) {
                                    runtime.mindbeat.trustKV.put("userName", result.name)
                                }
                            }
                            refreshTasteNow()
                            refreshWireSoundNow()
                        } catch (c: CancellationException) {
                            throw c
                        } catch (t: Throwable) {
                            NetworkRuntime.bestEffortFailure("app.onboarding.seeds", t)
                        }
                    }
                },
                syncedLyricsByTrack = syncedLyricsByTrack,
                lyricsLoader = trackLyricsLoader,
                onSingAlongVisible = { visible ->
                    runtime.mindbeat.mindbeat.noteSingAlongVisible(visible)
                },
                onNotForMe = { track ->
                    scope.launch {
                        try {
                            withContext(Dispatchers.IO) {
                                runtime.mindbeat.mindbeat.notForMe(track, SourceSurface.USER_QUEUE)
                            }
                            toast = "NOTED — FEWER LIKE ${track.title.uppercase()}"
                            refreshTasteNow()
                        } catch (c: CancellationException) {
                            throw c
                        } catch (t: Throwable) {
                            NetworkRuntime.bestEffortFailure("app.player.notForMe", t)
                            toast = "COULD NOT SAVE THAT FEEDBACK"
                        }
                    }
                },
                metaOverrideLens = metaOverrideLens,
                onSaveMetaOverride = onSaveMetaOverride,
                onResetMetaOverride = onResetMetaOverride,
                repository = pulseRepository,
                refreshSignal = pulseRefreshTick,
                haptics = runtime.haptics,
                concertShareHost = concertShareHost,
                onOpenStats = { openStats(returnTo = TsfScreen.CORE) },
                onOpenGenreMap = {
                    returnScreen = TsfScreen.CORE
                    screen = TsfScreen.GENRE
                },
                // #120/F24: live kill-switch state hides Surprise Me and
                // refreshes from the persisted MINDBEAT toggle on queue open.
                intelOff = tasteState.recsOff,
                intelOffProvider = { runtime.mindbeat.mindbeat.recsDisabled() },
            )

            TsfScreen.WIRE -> wireScreen()

            TsfScreen.STATS -> StatsScreen(
                state = statsState,
                onBack = { screen = returnScreen },
                onOpenTaste = {
                    tasteReturnScreen = TsfScreen.STATS
                    screen = TsfScreen.TASTE
                },
                onShareRewind = { text -> shareText(context, text) },
                onShareRadar = { text -> shareText(context, text) },
                playbackHost = statsPlaybackHost,
                onPlayTrack = { index ->
                    val entries = statsState.stats.topTracks
                    val entry = entries.getOrNull(index)
                    if (entry == null) {
                        toast = "NO TRACK DATA"
                    } else {
                        controller.playQueue(entries.map { it.track }, index)
                        toast = "PLAYING ${entry.track.title.uppercase(Locale.ROOT)}"
                    }
                },
                onToast = { toast = it },
            )

            TsfScreen.TASTE -> TasteScreen(
                state = tasteState,
                onBack = { screen = tasteReturnScreen },
                onShareCode = { code -> shareText(context, code) },
                onBlendCreated = { blend ->
                    tasteState = tasteState.copy(blending = true)
                    try {
                        val outcome = saveTasteBlendPlaylist(
                            blend = blend,
                            store = store,
                            onPlaylistPersisted = { created ->
                                // #158: publication runs inside the non-cancellable
                                // persistence unit, so cancellation can never leave
                                // the warmed cache missing a committed blend.
                                pulseRepository.notePersistedPlaylist(created)
                            },
                        )
                        if (outcome is TasteBlendSaveOutcome.Saved) {
                            // Reconcile any other direct store writes once the
                            // blend is durably cached; keep it non-cancellable
                            // so Saved always implies a coherent snapshot.
                            withContext(NonCancellable) {
                                pulseRepository.refreshCacheIfWarm()
                            }
                        }
                        toast = when (outcome) {
                            is TasteBlendSaveOutcome.Saved -> TasteDnaActions.blendCreatedMessage(
                                added = outcome.added,
                                shared = outcome.shared,
                                partial = outcome.partial,
                            )
                            TasteBlendSaveOutcome.NothingResolved ->
                                TasteDnaActions.blendToastMessage(DnaBlendStatus.NOTHING_RESOLVED)
                            TasteBlendSaveOutcome.Failed ->
                                TasteDnaActions.blendToastMessage(DnaBlendStatus.FAILED)
                        }
                        outcome is TasteBlendSaveOutcome.Saved
                    } catch (c: CancellationException) {
                        throw c
                    } catch (t: Throwable) {
                        NetworkRuntime.bestEffortFailure("app.taste.blend", t)
                        toast = TasteDnaActions.blendToastMessage(DnaBlendStatus.CAUGHT)
                        false
                    } finally {
                        tasteState = tasteState.copy(blending = false)
                    }
                },
                onBoostArtist = { artist ->
                    scope.launch {
                        try {
                            withContext(Dispatchers.IO) {
                                runtime.mindbeat.mindbeat.boostArtist(artist)
                            }
                            refreshTasteNow()
                        } catch (c: CancellationException) {
                            throw c
                        } catch (t: Throwable) {
                            NetworkRuntime.bestEffortFailure("app.taste.boost", t)
                            toast = "COULD NOT SAVE BOOST — TRY AGAIN"
                        }
                    }
                },
                onToggleMute = { artist, wasMuted ->
                    scope.launch {
                        try {
                            withContext(Dispatchers.IO) {
                                if (wasMuted) {
                                    runtime.mindbeat.mindbeat.unmuteArtist(artist)
                                } else {
                                    runtime.mindbeat.mindbeat.muteArtist(artist)
                                }
                            }
                            refreshTasteNow()
                        } catch (c: CancellationException) {
                            throw c
                        } catch (t: Throwable) {
                            NetworkRuntime.bestEffortFailure("app.taste.mute", t)
                            toast = "COULD NOT SAVE MUTE — TRY AGAIN"
                        }
                    }
                },
                onToggleKill = { disabled ->
                    tasteState = tasteState.copy(recsOff = disabled)
                    wireState = wireState.copy(disabled = disabled, recsOff = disabled)
                    scope.launch {
                        try {
                            withContext(Dispatchers.IO) {
                                runtime.mindbeat.mindbeat.setDisabled(disabled)
                            }
                        } catch (c: CancellationException) {
                            throw c
                        } catch (t: Throwable) {
                            NetworkRuntime.bestEffortFailure("app.taste.killSwitch", t)
                            toast = "COULD NOT SAVE KILL SWITCH — TRY AGAIN"
                            refreshTaste()
                        }
                    }
                },
                onToggleDataSaver = { enabled ->
                    dataSaver = enabled
                    tasteState = tasteState.copy(dataSaver = enabled)
                    scope.launch {
                        try {
                            withContext(Dispatchers.IO) { store.setDataSaver(enabled) }
                            NetworkRuntime.dataSaverActive = enabled
                        } catch (c: CancellationException) {
                            throw c
                        } catch (t: Throwable) {
                            NetworkRuntime.bestEffortFailure("app.taste.dataSaver", t)
                        }
                    }
                },
                onExportJson = { json ->
                    scope.launch {
                        val written = try {
                            withContext(Dispatchers.IO) {
                                // #126: write off Main; temp+rename keeps the
                                // exported file atomic (never a partial read).
                                val target = File(context.filesDir, "tsf-taste-profile.json")
                                val tmp = File(context.filesDir, "tsf-taste-profile.json.tmp")
                                tmp.writeText(json)
                                if (!tmp.renameTo(target)) {
                                    tmp.delete()
                                    false
                                } else {
                                    true
                                }
                            }
                        } catch (c: CancellationException) {
                            throw c
                        } catch (t: Throwable) {
                            NetworkRuntime.bestEffortFailure("app.taste.export", t)
                            false
                        }
                        if (written) {
                            shareText(context, json)
                        } else {
                            toast = TasteSpec.EXPORT_FAIL_MSG
                        }
                    }
                },
                onReset = {
                    scope.launch {
                        try {
                            // #122: resetProfile() runs blocking SQLite deletes
                            // and KV writes; keep them off the main dispatcher.
                            withContext(Dispatchers.IO) {
                                runtime.mindbeat.mindbeat.resetProfile()
                                store.removeRaw(OnboardingSpec.DONE_KEY)
                                store.removeRaw(OnboardingSpec.PROGRESS_KEY)
                                store.removeRaw(OnboardingSpec.KV_SEEDS_KEY)
                                store.removeRaw(OnboardingSpec.KV_GENRES_KEY)
                                store.removeRaw(OnboardingSpec.KV_USER_NAME_KEY)
                                store.removeRaw(OnboardingSpec.USER_NAME_KEY)
                                store.removeRaw("${StoreTrustKV.PREFIX}onboardingDone")
                                store.removeRaw("${StoreTrustKV.PREFIX}userName")
                                pulseRepository.updateCachedUserName(null)
                                pulseRepository.refreshCacheIfWarm()
                            }
                            refreshTasteNow()
                            refreshWireSoundNow()
                        } catch (c: CancellationException) {
                            throw c
                        } catch (t: Throwable) {
                            NetworkRuntime.bestEffortFailure("app.taste.reset", t)
                            toast = "COULD NOT RESET TASTE MODEL — TRY AGAIN"
                        }
                    }
                },
                onToast = { toast = it },
            )

            TsfScreen.GENRE -> GenreExplorerScreen(
                onBack = { screen = returnScreen },
                playbackHost = genrePlaybackHost,
                onToast = { toast = it },
            )

            TsfScreen.PREMIUM -> PremiumScreen(
                onBack = { screen = TsfScreen.CORE },
                onOpenStats = { openStats() },
                onToast = { toast = it },
            )
        }

        // #90 — PULSE is the only navigation chrome on the shipped shell.
        // The legacy dock must never sit above `PulseApp` (or its onboarding
        // / What's-new overlays): it stays available only on the legacy
        // integration screens, where it is the back/route control.
        if (screen != TsfScreen.CORE) {
            TsfNavDock(
                current = screen,
                onSelect = { target ->
                    when (target) {
                        TsfScreen.STATS -> openStats()
                        TsfScreen.TASTE -> {
                            tasteReturnScreen = screen
                            screen = target
                            refreshTaste()
                        }
                        else -> {
                            returnScreen = screen
                            screen = target
                        }
                    }
                },
                modifier = Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(top = 4.dp),
            )
        }

        toast?.let { message ->
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 96.dp)
                    .background(PulseColors.ink)
                    .padding(horizontal = 12.dp, vertical = 6.dp)
                    .testTag("app-toast"),
            ) {
                MonoText(text = message, size = 9.sp, bold = true, color = PulseColors.paper)
            }
        }
    }
}

@Composable
private fun TsfNavDock(
    current: TsfScreen,
    onSelect: (TsfScreen) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .background(PulseColors.paper)
            .border(1.dp, PulseColors.ink)
            .padding(horizontal = 2.dp, vertical = 2.dp)
            .testTag("app-nav"),
    ) {
        TsfScreen.entries.forEach { item ->
            val selected = item == current
            Box(
                modifier = Modifier
                    .testTag(item.tag)
                    .clickable { onSelect(item) }
                    .padding(horizontal = 6.dp, vertical = 3.dp),
            ) {
                MonoText(
                    text = item.label,
                    size = 8.sp,
                    bold = true,
                    color = if (selected) PulseColors.orangeDeep else PulseColors.ink,
                )
            }
        }
    }
}

/**
 * #126: enqueue a metadata-override snapshot onto the single-flight
 * background writer. `TsfStore.saveMetaOverrides` touches SharedPreferences,
 * so it must never run on the main thread; failures stay observable.
 */
private fun persistMetaOverrides(
    scope: CoroutineScope,
    store: TsfStore,
    overrides: Map<String, MetaOverride>,
    stage: String,
) {
    scope.launch {
        try {
            store.saveMetaOverrides(overrides)
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            NetworkRuntime.bestEffortFailure(stage, t)
        }
    }
}

private fun shareText(context: Context, text: String) {
    val send = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_TEXT, text)
    }
    val chooser = Intent.createChooser(send, null).apply {
        if (context !is android.app.Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    try {
        context.startActivity(chooser)
    } catch (t: ActivityNotFoundException) {
        NetworkRuntime.bestEffortFailure("app.share", t)
    } catch (t: RuntimeException) {
        NetworkRuntime.bestEffortFailure("app.share", t)
    }
}
