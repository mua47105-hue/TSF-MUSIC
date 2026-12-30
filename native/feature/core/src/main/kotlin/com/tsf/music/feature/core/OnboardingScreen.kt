package com.tsf.music.feature.core

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tsf.music.core.designsystem.Brutal
import com.tsf.music.core.designsystem.CssColor
import com.tsf.music.core.designsystem.MonoText
import com.tsf.music.core.designsystem.PulseColors
import com.tsf.music.core.designsystem.PulseFonts
import com.tsf.music.core.designsystem.PulseTypeStyles
import com.tsf.music.core.designsystem.hardShadow
import com.tsf.music.core.designsystem.orangeShadow
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * First-run Onboarding (port of `src/components/Onboarding.tsx`, F10):
 * name → artists (min 3, max 12, local seed search + chunked More) → genres
 * (12 tiles), with progress checkpointing and durable dual writes on finish.
 */
@Composable
fun OnboardingScreen(
    prefs: PulseOverlayStorage,
    ledger: PulseOverlayStorage,
    startup: OnboardingStartup,
    modifier: Modifier = Modifier,
    catalog: List<OnboardingArtist> = OnboardingSpec.ARTIST_SEEDS,
    onDone: (OnboardingModel.FinishResult) -> Unit = {},
) {
    if (!startup.show) return
    var state by remember(prefs, ledger, startup, catalog) {
        mutableStateOf(OnboardingModel.initial(startup.resumed).copy(catalog = catalog))
    }
    if (!state.visible) return

    val scope = rememberCoroutineScope()
    val writeMutex = remember(prefs, ledger) { Mutex() }
    var finishing by remember(prefs, ledger, startup) { mutableStateOf(false) }

    // RN Modal onRequestClose={() => undefined}: system back is swallowed
    // while onboarding is mounted instead of finishing the activity.
    BackHandler(enabled = true) { }

    fun goStep(target: OnboardingStep) {
        if (finishing) return
        val next = state.copy(step = target)
        state = next
        // Serialized so rapid step taps cannot land out of order with finish.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            writeMutex.withLock {
                withContext(Dispatchers.IO) { OnboardingModel.checkpoint(prefs, next) }
            }
        }
    }

    fun finish() {
        if (finishing) return
        finishing = true
        val current = state
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val result = writeMutex.withLock {
                withContext(Dispatchers.IO) {
                    OnboardingModel.finish(prefs, ledger, current)
                }
            }
            state = current.copy(visible = false)
            onDone(result)
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(PulseColors.paper)
            .statusBarsPadding()
            // #89 — IME insets: the whole onboarding modal rises above the
            // soft keyboard (Compose parity with the shipped RN modal's
            // `KeyboardAvoidingView`), so the pinned CONTINUE footer stays
            // visible and tappable while the name/search field is focused
            // (edge-to-edge activity, API 30-36 animated IME insets).
            .imePadding()
            .testTag("onboarding-screen"),
    ) {
        when (state.step) {
            OnboardingStep.NAME -> NameStep(
                state = state,
                onNameChange = { state = OnboardingModel.setName(state, it) },
                onContinue = { goStep(OnboardingStep.ARTISTS) },
            )

            OnboardingStep.ARTISTS -> ArtistsStep(
                state = state,
                onBack = { goStep(OnboardingStep.NAME) },
                onSearch = { state = OnboardingModel.setSearchQuery(state, it) },
                onToggleArtist = { state = OnboardingModel.toggleArtist(state, it) },
                onMore = { state = OnboardingModel.loadMore(state) },
                onContinue = { goStep(OnboardingStep.GENRES) },
                onSkip = { goStep(OnboardingStep.GENRES) },
            )

            OnboardingStep.GENRES -> GenresStep(
                state = state,
                onBack = { goStep(OnboardingStep.ARTISTS) },
                onToggleGenre = { state = OnboardingModel.toggleGenre(state, it) },
                onContinue = { finish() },
                onSkip = { finish() },
            )
        }
    }
}

@Composable
private fun NameStep(
    state: OnboardingUiState,
    onNameChange: (String) -> Unit,
    onContinue: () -> Unit,
) {
    Column(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Column(
                modifier = Modifier
                    .orangeShadow(4.dp)
                    .background(PulseColors.ink)
                    .padding(horizontal = 20.dp, vertical = 16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    text = "TSF·MUSIC",
                    color = PulseColors.paper,
                    fontFamily = PulseFonts.display,
                    fontSize = 22.sp,
                    letterSpacing = 0.5.sp,
                )
                MonoText(
                    text = "PULSE EDITION",
                    size = 8.sp,
                    bold = true,
                    color = PulseColors.onInk60,
                    letterSpacing = 2.4.sp,
                    modifier = Modifier.padding(top = 5.dp),
                )
            }
            Spacer(Modifier.height(18.dp))
            Text(
                text = "WHAT'S YOUR NAME?",
                color = PulseColors.ink,
                style = PulseTypeStyles.heroDisplay.copy(fontSize = 26.sp, lineHeight = 27.sp),
                textAlign = TextAlign.Center,
            )
            MonoText(
                text = "YOUR NAME SHAPES YOUR MIXES, STATS AND WIRE DISPATCHES.",
                size = 10.sp,
                color = PulseColors.ink60,
                letterSpacing = 0.6.sp,
                modifier = Modifier.padding(top = 12.dp),
            )
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 22.dp)
                    .hardShadow(4.dp)
                    .background(PulseColors.paper)
                    .border(2.dp, PulseColors.ink),
            ) {
                BasicTextField(
                    value = state.name,
                    onValueChange = onNameChange,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 14.dp)
                        .testTag(PulseTestTags.ONB_NAME_INPUT),
                    singleLine = true,
                    textStyle = PulseTypeStyles.monoMeta.copy(
                        color = PulseColors.ink,
                        fontSize = 13.sp,
                        letterSpacing = 1.sp,
                    ),
                    cursorBrush = SolidColor(PulseColors.orange),
                    decorationBox = { inner ->
                        Box {
                            if (state.name.isEmpty()) {
                                MonoText(
                                    text = "YOUR NAME",
                                    size = 13.sp,
                                    color = PulseColors.ink40,
                                    letterSpacing = 1.sp,
                                )
                            }
                            inner()
                        }
                    },
                )
            }
        }
        OnboardingFooter(
            label = OnboardingModel.ctaLabel(state),
            disabled = OnboardingModel.ctaDisabled(state),
            onContinue = onContinue,
        )
    }
}

@Composable
private fun ArtistsStep(
    state: OnboardingUiState,
    onBack: () -> Unit,
    onSearch: (String) -> Unit,
    onToggleArtist: (String) -> Unit,
    onMore: () -> Unit,
    onContinue: () -> Unit,
    onSkip: () -> Unit,
) {
    Column(modifier = Modifier.fillMaxSize()) {
        OnboardingTopBar(
            counter = "PICKED ${state.picked.size} · MIN ${OnboardingSpec.MIN_ARTISTS}",
            onBack = onBack,
        )
        Text(
            text = "CHOOSE 3 OR MORE ARTISTS YOU LIKE.",
            color = PulseColors.ink,
            style = PulseTypeStyles.heroDisplay.copy(fontSize = 20.sp, lineHeight = 23.sp),
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .border(2.dp, PulseColors.ink)
                .background(PulseColors.paper)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            MonoText(text = "⌕", size = 12.sp, color = PulseColors.ink60)
            BasicTextField(
                value = state.searchQuery,
                onValueChange = onSearch,
                modifier = Modifier.weight(1f).testTag(PulseTestTags.ONB_SEARCH),
                singleLine = true,
                textStyle = PulseTypeStyles.monoMeta.copy(
                    color = PulseColors.ink,
                    fontSize = 11.sp,
                    letterSpacing = 1.sp,
                ),
                cursorBrush = SolidColor(PulseColors.orange),
                decorationBox = { inner ->
                    Box {
                        if (state.searchQuery.isEmpty()) {
                            MonoText(
                                text = "SEARCH ARTISTS",
                                size = 10.sp,
                                color = PulseColors.ink40,
                                letterSpacing = 1.sp,
                            )
                        }
                        inner()
                    }
                },
            )
            if (state.searchQuery.isNotEmpty()) {
                PulsePressableScale(
                    onClick = { onSearch("") },
                    haptic = true,
                    modifier = Modifier.testTag("onb-search-clear"),
                ) {
                    Box(
                        modifier = Modifier.padding(4.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        MonoText(text = "×", size = 15.sp, bold = true, color = PulseColors.ink60)
                    }
                }
            }
        }

        val shown = OnboardingModel.visibleArtists(state)
        if (state.searchHits != null && shown.isEmpty()) {
            Box(
                modifier = Modifier.weight(1f).fillMaxWidth().padding(24.dp),
                contentAlignment = Alignment.TopCenter,
            ) {
                MonoText(
                    text = "NO ARTISTS FOUND FOR \"${state.searchQuery.uppercase(Locale.ROOT)}\"",
                    size = 10.sp,
                    color = PulseColors.ink60,
                    letterSpacing = 1.sp,
                )
            }
        } else {
            LazyVerticalGrid(
                columns = GridCells.Fixed(3),
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(16.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                items(shown, key = { it.name }) { artist ->
                    val on = artist.name in state.picked
                    val dim = state.picked.isNotEmpty() && !on
                    PulsePressableScale(
                        onClick = { onToggleArtist(artist.name) },
                        haptic = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .graphicsLayer { alpha = if (dim) 0.4f else 1f }
                            .testTag(PulseTestTags.ONB_ARTIST)
                            .semantics { selected = on },
                    ) {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            BoxWithConstraints(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .aspectRatio(1f)
                                    .border(if (on) 2.dp else 1.dp, if (on) PulseColors.orange else PulseColors.ink),
                            ) {
                                ArtworkTile(
                                    seed = artist.name,
                                    size = maxWidth,
                                    palette = PaletteEngine.fallbackPalette(artist.name),
                                )
                                if (on) {
                                    Box(
                                        modifier = Modifier
                                            .align(Alignment.TopEnd)
                                            .size(22.dp)
                                            .background(PulseColors.acid)
                                            .border(2.dp, PulseColors.ink),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text("✓", color = PulseColors.ink, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                    }
                                }
                            }
                            Text(
                                text = artist.name.uppercase(Locale.ROOT),
                                color = PulseColors.ink,
                                style = PulseTypeStyles.caption.copy(fontSize = 10.sp, lineHeight = 12.sp),
                                textAlign = TextAlign.Center,
                                maxLines = 2,
                                modifier = Modifier.padding(top = 6.dp),
                            )
                        }
                    }
                }
                if (OnboardingModel.hasMoreArtists(state)) {
                    item(key = "more") {
                        PulsePressableScale(
                            onClick = onMore,
                            haptic = true,
                            modifier = Modifier
                                .fillMaxWidth()
                                .aspectRatio(1f)
                                .testTag(PulseTestTags.ONB_MORE),
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .background(PulseColors.paper2)
                                    .border(2.dp, PulseColors.ink),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = "MORE\nARTISTS",
                                    color = PulseColors.ink,
                                    fontFamily = PulseFonts.display,
                                    fontSize = 13.sp,
                                    lineHeight = 15.sp,
                                    textAlign = TextAlign.Center,
                                )
                            }
                        }
                    }
                }
            }
        }

        OnboardingFooter(
            label = OnboardingModel.ctaLabel(state),
            disabled = OnboardingModel.ctaDisabled(state),
            onContinue = onContinue,
            onSkip = onSkip,
        )
    }
}

@Composable
private fun GenresStep(
    state: OnboardingUiState,
    onBack: () -> Unit,
    onToggleGenre: (String) -> Unit,
    onContinue: () -> Unit,
    onSkip: () -> Unit,
) {
    Column(modifier = Modifier.fillMaxSize()) {
        OnboardingTopBar(
            counter = "PICKED ${state.genres.size}",
            onBack = onBack,
        )
        Text(
            text = "WHAT KIND OF MUSIC DO YOU LIKE?",
            color = PulseColors.ink,
            style = PulseTypeStyles.heroDisplay.copy(fontSize = 20.sp, lineHeight = 23.sp),
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
        )
        LazyVerticalGrid(
            columns = GridCells.Fixed(2),
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(18.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            items(OnboardingSpec.GENRES, key = { it.key }) { genre ->
                val on = genre.key in state.genres
                PulsePressableScale(
                    onClick = { onToggleGenre(genre.key) },
                    haptic = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(1.3f)
                        .testTag(PulseTestTags.ONB_GENRE)
                        .semantics { selected = on },
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(
                                Brush.linearGradient(
                                    listOf(CssColor.parse(genre.from), CssColor.parse(genre.to)),
                                ),
                            )
                            .border(if (on) 3.dp else 2.dp, if (on) PulseColors.orange else PulseColors.ink)
                            .padding(12.dp),
                    ) {
                        Text(
                            text = genre.label.uppercase(Locale.ROOT),
                            color = PulseColors.ink,
                            fontFamily = PulseFonts.display,
                            fontSize = 15.sp,
                            lineHeight = 17.sp,
                            modifier = Modifier.align(Alignment.TopStart),
                        )
                        MonoText(
                            text = if (on) "SELECTED" else "TAP TO PICK",
                            size = 8.5.sp,
                            bold = true,
                            color = PulseColors.ink,
                            letterSpacing = 1.sp,
                            modifier = Modifier.align(Alignment.BottomStart),
                        )
                        if (on) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .size(22.dp)
                                    .background(PulseColors.paper)
                                    .border(2.dp, PulseColors.ink),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text("✓", color = PulseColors.ink, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }
            }
        }
        OnboardingFooter(
            label = OnboardingModel.ctaLabel(state),
            disabled = OnboardingModel.ctaDisabled(state),
            onContinue = onContinue,
            onSkip = onSkip,
        )
    }
}

@Composable
private fun OnboardingTopBar(
    counter: String,
    onBack: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(56.dp)
            .border(2.dp, PulseColors.ink)
            .padding(horizontal = 18.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Brutal(
            onClick = onBack,
            shadow = 0.dp,
            pressOffset = 1.dp,
            modifier = Modifier.size(38.dp),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(PulseColors.paper)
                    .border(2.dp, PulseColors.ink),
                contentAlignment = Alignment.Center,
            ) {
                Text("‹", color = PulseColors.ink, fontSize = 22.sp, lineHeight = 22.sp)
            }
        }
        MonoText(
            text = counter,
            size = 9.5.sp,
            bold = true,
            color = PulseColors.ink60,
            letterSpacing = 2.sp,
            modifier = Modifier.weight(1f).padding(start = 12.dp),
        )
        Spacer(Modifier.width(38.dp))
    }
}

@Composable
private fun OnboardingFooter(
    label: String,
    disabled: Boolean,
    onContinue: () -> Unit,
    onSkip: (() -> Unit)? = null,
) {
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                start = 24.dp,
                end = 24.dp,
                top = 24.dp,
                bottom = maxOf(24.dp, navBottom + 8.dp),
            ),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Brutal(
            onClick = onContinue,
            enabled = !disabled,
            onInk = true,
            shadow = 4.dp,
            modifier = Modifier.fillMaxWidth().testTag(PulseTestTags.ONB_CONTINUE),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(if (disabled) PulseColors.ink40 else PulseColors.ink)
                    .padding(vertical = 14.dp),
                contentAlignment = Alignment.Center,
            ) {
                MonoText(
                    text = label,
                    size = 11.5.sp,
                    bold = true,
                    color = PulseColors.acid,
                    letterSpacing = 2.sp,
                )
            }
        }
        if (onSkip != null) {
            PulsePressableScale(
                onClick = onSkip,
                haptic = true,
                modifier = Modifier.testTag("onb-skip"),
            ) {
                Box(modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp)) {
                    MonoText(
                        text = "SKIP",
                        size = 10.sp,
                        bold = true,
                        color = PulseColors.ink60,
                        letterSpacing = 1.6.sp,
                    )
                }
            }
        }
    }
}

/**
 * Opt-in overlay mount for [PulseApp]: shows the one-time What's-new bulletin
 * and, once dismissed, gates Onboarding through [OverlayGate]. Storage is
 * injected so `:app` can pass its real SharedPreferences + mindbeat ledger.
 */
@Composable
fun PulseOverlayHost(
    storage: PulseOverlayStorage,
    modifier: Modifier = Modifier,
    ledger: PulseOverlayStorage = storage,
    ready: (suspend () -> Unit)? = null,
    sleep: suspend (Long) -> Unit = { delay(it) },
    catalog: List<OnboardingArtist> = OnboardingSpec.ARTIST_SEEDS,
    nowMs: () -> Long = System::currentTimeMillis,
    onOnboardingDone: (OnboardingModel.FinishResult) -> Unit = {},
) {
    var startup by remember(storage, ledger) { mutableStateOf<OnboardingStartup?>(null) }
    LaunchedEffect(storage, ledger) {
        startup = OverlayGate.decideOnboarding(
            prefs = storage,
            ledger = ledger,
            ready = ready ?: {},
            sleep = sleep,
        )
    }
    if (startup?.show == true) {
        OnboardingScreen(
            prefs = storage,
            ledger = ledger,
            startup = startup!!,
            modifier = modifier,
            catalog = catalog,
            onDone = onOnboardingDone,
        )
    }
    // Always mounted: it resolves `shouldShow`/`markSeen` off Main and renders
    // nothing once seen (the same top-most stacking as before).
    WhatsNewDialog(
        storage = storage,
        modifier = modifier,
        nowMs = nowMs,
    )
}
