package com.tsf.music

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tsf.music.core.designsystem.MonoText
import com.tsf.music.core.designsystem.PulseColors
import com.tsf.music.core.network.NetworkRuntime
import com.tsf.music.core.search.searchMusicV2
import com.tsf.music.feature.ai.DnaBlendStatus
import com.tsf.music.feature.ai.GenreExplorerScreen
import com.tsf.music.feature.ai.MindbeatWireScreen
import com.tsf.music.feature.ai.PremiumScreen
import com.tsf.music.feature.ai.RewindUiState
import com.tsf.music.feature.ai.StatsScreen
import com.tsf.music.feature.ai.StatsUiState
import com.tsf.music.feature.ai.TasteDnaActions
import com.tsf.music.feature.ai.TasteScreen
import com.tsf.music.feature.ai.TasteUiState
import com.tsf.music.feature.ai.WireUiState
import com.tsf.music.feature.ai.GeneratedMixUi
import com.tsf.music.feature.ai.concertRowToTracks
import com.tsf.music.feature.ai.decodeConcert
import com.tsf.music.feature.core.OnboardingSpec
import com.tsf.music.feature.core.PlayerController
import com.tsf.music.feature.core.PulseApp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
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
private enum class TsfScreen(val label: String, val tag: String) {
    CORE("MUSIC", "app-nav-core"),
    WIRE("WIRE", "app-nav-wire"),
    STATS("STATS", "app-nav-stats"),
    TASTE("TASTE", "app-nav-taste"),
    GENRE("GENRE", "app-nav-genre"),
    PREMIUM("PRO", "app-nav-premium"),
}

/**
 * Real integrated app shell (#17): mounts `:feature:core`'s `PulseApp` over
 * the real `:core:audio` controller from [TsfContainer], and routes to the
 * real `:feature:ai` Compose screens (Wire, Stats, Taste DNA, Genre Explorer,
 * Premium). Wire prompt generation runs through the real `:core:search`
 * pipeline, concert codes play through the real queue, and Stats/Save read
 * and write the real `:core:database` store.
 */
@Composable
fun TsfApp(controllerOverride: PlayerController? = null) {
    val controller = controllerOverride ?: remember { TsfContainer.playerController() }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val runtime = TsfContainer.get()
    val store = runtime.store
    val searchBackend = remember(runtime) { TsfSearchBackend(runtime) }
    val initialDataSaver = remember { store.getDataSaver() }

    var screen by remember { mutableStateOf(TsfScreen.CORE) }
    var wireState by remember { mutableStateOf(WireUiState()) }
    var dataSaver by remember { mutableStateOf(initialDataSaver) }
    var tasteState by remember { mutableStateOf(TasteUiState(profile = null, dataSaver = initialDataSaver)) }
    var statsState by remember {
        mutableStateOf(
            StatsUiState(
                stats = store.getStats(),
                rewind = RewindUiState.Unavailable,
                radar = null,
            ),
        )
    }
    var toast by remember { mutableStateOf<String?>(null) }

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

    fun openStats() {
        statsState = StatsUiState(
            stats = store.getStats(),
            rewind = RewindUiState.Unavailable,
            radar = null,
        )
        screen = TsfScreen.STATS
    }

    LaunchedEffect(Unit) {
        refreshTaste()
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
            val tracks = try {
                searchMusicV2(q).tracks
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                NetworkRuntime.bestEffortFailure("app.wire.run", t)
                emptyList()
            }
            wireState = if (tracks.isEmpty()) {
                wireState.copy(
                    busy = false,
                    stage = 5,
                    journeyBusy = null,
                    result = wireState.result,
                )
            } else {
                wireState.copy(
                    busy = false,
                    stage = 5,
                    journeyBusy = null,
                    result = GeneratedMixUi(
                        name = (journeyLabel ?: q).uppercase(Locale.ROOT).take(40),
                        description = "GENERATED ON DEVICE",
                        tracks = tracks.take(25),
                    ),
                )
            }
            if (tracks.isEmpty()) toast = "NO MATCHES — TRY A DIFFERENT VIBE"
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
                    store.createPlaylist(result.name, result.tracks)
                    toast = "SAVED TO CRATES — ${result.tracks.size} TRACKS"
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
            onJoinConcert = { code ->
                val payload = decodeConcert(code)
                if (payload == null) {
                    toast = "CONCERT CODE NOT FOUND"
                } else {
                    val tracks = concertRowToTracks(payload)
                    if (tracks.isEmpty()) {
                        toast = "CONCERT CODE HAS NO TRACKS"
                    } else {
                        controller.playQueue(tracks, 0)
                    }
                }
            },
            onMoodJourney = { journey -> runWirePrompt("${journey.label} songs", journey.label) },
            onOpenStats = { openStats() },
            onToast = { toast = it },
        )
    }

    Box(modifier = Modifier.fillMaxSize().background(PulseColors.paper)) {
        YtPoTokenHost(modifier = Modifier.align(Alignment.TopStart))
        when (screen) {
            TsfScreen.CORE -> PulseApp(
                controller = controller,
                dataSaver = dataSaver,
                wireContent = wireScreen,
                searchBackend = searchBackend,
            )

            TsfScreen.WIRE -> wireScreen()

            TsfScreen.STATS -> StatsScreen(
                state = statsState,
                onBack = { screen = TsfScreen.WIRE },
                onOpenTaste = { screen = TsfScreen.TASTE },
                onShareRewind = { text -> shareText(context, text) },
                onShareRadar = { text -> shareText(context, text) },
                onResumeSession = { toast = "SESSION RESUME NEEDS THE SESSION BRAIN — NOT WIRED YET" },
                onDecadeRadio = { year -> toast = "DECADE RADIO $year NEEDS THE CATALOG — NOT WIRED YET" },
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
                onBack = { screen = TsfScreen.WIRE },
                onShareCode = { code -> shareText(context, code) },
                onBlendCreated = { blend ->
                    scope.launch {
                        try {
                            val outcome = saveTasteBlendPlaylist(blend, store)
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
                        } catch (c: CancellationException) {
                            throw c
                        } catch (t: Throwable) {
                            NetworkRuntime.bestEffortFailure("app.taste.blend", t)
                            toast = TasteDnaActions.blendToastMessage(DnaBlendStatus.CAUGHT)
                        }
                    }
                },
                onBoostArtist = { artist ->
                    scope.launch {
                        try {
                            runtime.mindbeat.mindbeat.boostArtist(artist)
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
                            if (wasMuted) {
                                runtime.mindbeat.mindbeat.unmuteArtist(artist)
                            } else {
                                runtime.mindbeat.mindbeat.muteArtist(artist)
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
                            runtime.mindbeat.mindbeat.setDisabled(disabled)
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
                    store.setDataSaver(enabled)
                    NetworkRuntime.dataSaverActive = enabled
                },
                onExportJson = { json ->
                    File(context.filesDir, "tsf-taste-profile.json").writeText(json)
                    shareText(context, json)
                },
                onReset = {
                    scope.launch {
                        try {
                            runtime.mindbeat.mindbeat.resetProfile()
                            store.putRaw("${StoreTrustKV.PREFIX}onboardingDone", "false")
                            store.removeRaw(OnboardingSpec.DONE_KEY)
                            store.removeRaw(OnboardingSpec.PROGRESS_KEY)
                            refreshTasteNow()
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
                onBack = { screen = TsfScreen.WIRE },
                onPlayGenre = { genre ->
                    scope.launch {
                        val tracks = try {
                            searchMusicV2("$genre songs").tracks
                        } catch (c: CancellationException) {
                            throw c
                        } catch (t: Throwable) {
                            NetworkRuntime.bestEffortFailure("app.genre.play", t)
                            emptyList()
                        }
                        if (tracks.isEmpty()) {
                            toast = "NO SONGS FOUND FOR ${genre.uppercase(Locale.ROOT)}"
                        } else {
                            controller.playQueue(tracks, 0)
                        }
                    }
                },
            )

            TsfScreen.PREMIUM -> PremiumScreen(
                onBack = { screen = TsfScreen.CORE },
                onOpenStats = { openStats() },
                onToast = { toast = it },
            )
        }

        TsfNavDock(
            current = screen,
            onSelect = { target ->
                when (target) {
                    TsfScreen.STATS -> openStats()
                    TsfScreen.TASTE -> {
                        screen = target
                        refreshTaste()
                    }
                    else -> screen = target
                }
            },
            modifier = Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(top = 4.dp),
        )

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
