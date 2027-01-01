package com.tsf.music.feature.core

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tsf.music.core.audio.HapticAction
import com.tsf.music.core.audio.HapticGenreMode
import com.tsf.music.core.audio.LrcLine
import com.tsf.music.core.designsystem.Brutal
import com.tsf.music.core.designsystem.CssColor
import com.tsf.music.core.designsystem.MonoText
import com.tsf.music.core.designsystem.PulseColors
import com.tsf.music.core.designsystem.PulseFonts
import com.tsf.music.core.designsystem.PulseTypeStyles
import com.tsf.music.core.designsystem.Windowing
import com.tsf.music.core.designsystem.hardShadow
import com.tsf.music.core.model.Track
import com.tsf.music.core.network.NetworkRuntime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Calendar
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/** One saved "memory" (moment + note) for the current song (F20). */
data class SongMemory(
    val id: String,
    val at: Long,
    val note: String,
)

/** #118 E10 local metadata editor outcomes (host-persisted). */
enum class PlayerMetaEditResult {
    SAVED,
    NOTHING_TO_CHANGE,
    RESTORED,
    FAILED,
}

private fun PlayerMetaEditResult.toastMessage(): String = when (this) {
    PlayerMetaEditResult.SAVED -> "INFO UPDATED · STORED ON THIS DEVICE ONLY"
    PlayerMetaEditResult.NOTHING_TO_CHANGE -> "NOTHING TO CHANGE"
    PlayerMetaEditResult.RESTORED -> "PROVIDER INFO RESTORED"
    PlayerMetaEditResult.FAILED -> "COULD NOT SAVE THAT CORRECTION"
}

/** Locale-free stable moment label: `2026.08.29 · 14:05`. */
fun memoryDateLabel(at: Long): String {
    val c = Calendar.getInstance().apply { timeInMillis = at }
    return String.format(
        Locale.US,
        "%04d.%02d.%02d · %02d:%02d",
        c.get(Calendar.YEAR),
        c.get(Calendar.MONTH) + 1,
        c.get(Calendar.DAY_OF_MONTH),
        c.get(Calendar.HOUR_OF_DAY),
        c.get(Calendar.MINUTE),
    )
}

private fun rateLabel(rate: Double): String =
    if (rate == rate.toLong().toDouble()) "${rate.toLong()}×" else "$rate×"

/**
 * Player — PULSE broadsheet now-playing (F24/F15/F20).
 *
 * Paper canvas washed by the artwork (14% art + [paper, wash@.55, paper] at
 * [0,.45,1]), living Aura backdrop, bordered art with the rotated acid
 * 320 kbps stamp, striped progress bar with real bookmark gestures, square
 * controls, vibe strip, lyrics/memories card, CAST/SHARE/SAVE/FOCUS foot and
 * the ink-ruled queue/sleep/focus sheets.
 */
@Composable
fun PlayerScreen(
    controller: PlayerController,
    state: PlayerUiState,
    modifier: Modifier = Modifier,
    palette: DynamicPalette? = null,
    energy: Double? = null,
    trackKey: String? = null,
    dataSaver: Boolean = false,
    reduceMotion: Boolean = false,
    intelOff: Boolean = false,
    /** #120: invoked when the queue sheet opens to refresh live kill-switch state. */
    onQueueSheetOpen: () -> Unit = {},
    lyricsExcerpt: String? = null,
    syncedLines: List<LrcLine> = emptyList(),
    lyricMiss: Boolean = false,
    /** #119: explicit in-flight fetch state so the card never fakes terminal copy. */
    lyricsLoading: Boolean = false,
    /** #119: tap on the honest-miss card re-fetches plain + synced shapes. */
    onRetryLyrics: () -> Unit = {},
    story: String? = null,
    vibeLabel: String = "WARMING UP",
    vibeEnergy: Double = 0.0,
    vibeListens: Int = 0,
    bookmarksSec: List<Double> = emptyList(),
    memories: List<SongMemory> = emptyList(),
    onBack: () -> Unit = {},
    onShare: (() -> Unit)? = null,
    /**
     * Wave 6a share hand-off seam: defaults to the real Android capture +
     * OS share chooser; tests/hosts may inject a fake.
     */
    shareHost: PlayerShareHost? = null,
    shareArtworkLoader: ShareArtworkLoader = HttpShareArtworkLoader,
    onCast: () -> Unit = {},
    onSave: () -> Unit = {},
    onArmFocus: (Int) -> Unit = { controller.armFocus(it) },
    onCancelFocus: () -> Unit = { controller.cancelFocus() },
    onSkipFocusPhase: () -> Unit = { controller.skipFocusPhase() },
    onTagMemory: (String) -> Unit = {},
    onDeleteMemory: (String) -> Unit = {},
    onShiftVibe: () -> Unit = {},
    onSortByVibe: () -> Unit = {},
    onSurpriseMe: () -> Unit = {},
    onConcertShare: () -> Unit = {},
    /** BAR 7 — SingAlong card mount/unmount visibility report (TS parity). */
    onSingAlongVisible: (Boolean) -> Unit = {},
    /** C15 — explicit negative feedback action (NOT_FOR_ME + mutedTracks). */
    onNotForMe: () -> Unit = {},
    /** #118 E10 — display lens + local metadata editor callbacks. */
    metaOverrideLens: (Track) -> Track = { it },
    onSaveMetaOverride: (Track, String, String, String, String) -> PlayerMetaEditResult = { _, _, _, _, _ ->
        PlayerMetaEditResult.NOTHING_TO_CHANGE
    },
    onResetMetaOverride: (Track) -> PlayerMetaEditResult = { PlayerMetaEditResult.NOTHING_TO_CHANGE },
    onBookmarkSave: (Double) -> Unit = {},
    onBookmarkDelete: (Double) -> Unit = {},
    haptics: PulseHapticsHost? = null,
    nowProvider: () -> Long = System::currentTimeMillis,
) {
    val fallbackHaptics = remember { InMemoryPulseHapticsHost() }
    val hapticsHost = haptics ?: fallbackHaptics
    val reducedHaptics by hapticsHost.reducedHaptics.collectAsState()
    val hapticGenreMode by hapticsHost.genreMode.collectAsState()
    val shown = state.active ?: state.optimistic
    val displayed = shown?.let(metaOverrideLens)
    var metaEditorOpen by remember(shown?.id) { mutableStateOf(false) }
    var metaTitle by remember(shown?.id) { mutableStateOf("") }
    var metaArtist by remember(shown?.id) { mutableStateOf("") }
    var metaAlbum by remember(shown?.id) { mutableStateOf("") }
    var metaArtwork by remember(shown?.id) { mutableStateOf("") }
    fun openMetaEditor() {
        val track = displayed ?: return
        metaTitle = track.title
        metaArtist = track.artist
        metaAlbum = track.album.orEmpty()
        metaArtwork = track.artwork.orEmpty()
        metaEditorOpen = true
    }
    // D42 — beat ticks fire only while this screen is composed and playing;
    // last-beat memory resets per active track (TS `lastBeatRef`).
    LaunchedEffect(shown?.id, hapticsHost) {
        hapticsHost.resetBeatMemory(shown?.id)
    }
    LaunchedEffect(shown?.id, state.isPlaying, state.positionMs, reducedHaptics, hapticGenreMode, hapticsHost) {
        val track = shown
        if (state.isPlaying && track != null) {
            hapticsHost.fire(HapticAction.BEAT_TICK, track, state.positionMs.toDouble())
        }
    }
    val activePalette = remember(palette, shown?.id, trackKey) {
        palette ?: PaletteEngine.fallbackPalette(trackKey ?: shown?.id ?: "now-playing")
    }
    val durationSec = if (state.durationMs > 0L) {
        state.durationMs / 1000.0
    } else {
        (shown?.duration ?: 0.0).coerceAtLeast(1.0)
    }
    val isFav = shown != null && state.favorites.contains(shown.id)
    val upNext = PlayerSpec.upNext(state.queue, state.active?.id ?: state.optimistic?.id)

    var toast by remember { mutableStateOf<String?>(null) }
    var showQueue by remember { mutableStateOf(false) }
    var showSleep by remember { mutableStateOf(false) }
    var showFocus by remember { mutableStateOf(false) }
    var nowMs by remember { mutableStateOf(nowProvider()) }
    val focusPhase = state.focusPhase
    val armedFocus = state.focusEndAtMs

    // ── Wave 6a share pipeline: off-screen card, 2s artwork settle poll,
    //     capture → OS chooser, honest text fallback, no stacked sheets.
    val shareScope = rememberCoroutineScope()
    val shareContext = LocalContext.current
    val defaultShareHost = remember(shareContext) { AndroidShareHost(shareContext) }
    val activeShareHost = shareHost ?: defaultShareHost
    val shareCardLayer = rememberGraphicsLayer()
    var shareBusy by remember { mutableStateOf(false) }
    var shareArtworkSettled by remember { mutableStateOf(false) }
    val shareLine = ShareSpec.activeLineText(syncedLines, state.positionMs)
    LaunchedEffect(shown?.id, shown?.artwork) {
        shareArtworkSettled = false
    }

    // Presentation-only second clock: phase transitions, fade and cancel are
    // owned by the :core:audio FocusMode engine behind the controller.
    LaunchedEffect(Unit) {
        while (true) {
            nowMs = nowProvider()
            delay(1000L)
        }
    }
    LaunchedEffect(toast) {
        if (toast != null) {
            delay(2600L)
            toast = null
        }
    }

    // The three player sheets are Modals in the RN source: system back closes
    // the topmost sheet (sleep can open over queue) without leaving the player.
    BackHandler(enabled = showSleep || showFocus || showQueue) {
        when {
            showSleep -> showSleep = false
            showFocus -> showFocus = false
            else -> showQueue = false
        }
    }

    fun notify(message: String) {
        toast = message
    }
    // #120: surface one-shot controller notices (Surprise Me null/error/success)
    // through the same local toast host used by other Player feedback.
    LaunchedEffect(state.surpriseNoticeSeq) {
        val notice = state.surpriseNotice
        if (state.surpriseNoticeSeq > 0L && !notice.isNullOrBlank()) notify(notice)
    }

    fun startShare() {
        val custom = onShare
        if (custom != null) {
            custom()
            return
        }
        val track = displayed ?: return
        if (shareBusy) return
        shareBusy = true
        shareScope.launch {
            try {
                shareNowPlaying(
                    active = track,
                    lyricLine = shareLine,
                    cardAvailable = true,
                    waitArtwork = {
                        if (track.artwork.isNullOrBlank()) {
                            false
                        } else {
                            var waited = 0L
                            while (!shareArtworkSettled && waited < ShareSpec.SETTLE_TIMEOUT_MS) {
                                delay(ShareSpec.SETTLE_POLL_MS)
                                waited += ShareSpec.SETTLE_POLL_MS
                            }
                            shareArtworkSettled
                        }
                    },
                    capture = { activeShareHost.captureCard(shareCardLayer) },
                    isSharingAvailable = { activeShareHost.isSharingAvailable() },
                    shareCard = { uri ->
                        activeShareHost.shareImage(uri, ShareSpec.MIME_PNG, ShareSpec.DIALOG_TITLE)
                    },
                    shareText = { message -> activeShareHost.shareText(message) },
                )
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                NetworkRuntime.bestEffortFailure("player.share", t)
            } finally {
                shareBusy = false
            }
        }
    }

    BoxWithConstraints(modifier = modifier.fillMaxSize().background(PulseColors.paper)) {
        // WAVE 6a — the share card lives off-screen; SHARE captures it into a
        // real 1080px PNG. Never visible, never hittable, real to the layer.
        ShareCard(
            active = displayed,
            lyricLine = shareLine,
            onArtworkSettled = { shareArtworkSettled = it },
            artworkLoader = shareArtworkLoader,
            modifier = Modifier
                .clearAndSetSemantics {}
                .offset { IntOffset(-10_000, 0) }
                .drawWithContent {
                    shareCardLayer.record { this@drawWithContent.drawContent() }
                    drawLayer(shareCardLayer)
                },
        )
        val windowSizeClass = pulseWindowSizeClass(maxWidth, maxHeight)
        val wideLayout = windowSizeClass.isWideLayout()
        val artEdgePx = Windowing.playerArtSize(maxWidth.value, maxHeight.value)
        val artEdge = artEdgePx.dp
        // 1) the artwork as a 14% grayscale-style wash
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(440.dp)
                .graphicsLayer { alpha = PlayerSpec.WASH_ART_OPACITY.toFloat() },
            contentAlignment = Alignment.TopCenter,
        ) {
            ArtworkTile(
                seed = shown?.id ?: "now-playing",
                size = 440.dp,
                palette = activePalette,
                bordered = false,
                label = displayed?.title,
            )
        }
        // 2) [paper, wash@0.55, paper] at [0, 0.45, 1]
        GradientBackdrop(
            stops = PlayerSpec.playerWashStops(activePalette),
            modifier = Modifier.fillMaxSize(),
        )
        // 3) THE TEN F9 — breathing Aura from the palette, frozen on reduce-motion
        AuraVisualizer(
            palette = activePalette,
            energy = energy,
            dataSaver = dataSaver,
            reduceMotion = reduceMotion,
            modifier = Modifier.fillMaxSize(),
        )

        if (armedFocus != null && focusPhase != null) {
            val remainingMs = (armedFocus - nowMs).coerceAtLeast(0L)
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 24.dp)
                    .padding(top = 48.dp, bottom = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                MonoText(
                    text = if (focusPhase == PlayerFocusPhase.BREAK) {
                        "BREAK — BREATHE"
                    } else {
                        "FOCUS — FIND YOUR RHYTHM"
                    },
                    size = 9.5.sp,
                    bold = true,
                    color = PulseColors.orange,
                    letterSpacing = 3.sp,
                    modifier = Modifier.testTag("focus-kicker"),
                )
                Text(
                    text = PlayerSpec.focusClock(remainingMs),
                    color = PulseColors.ink,
                    fontFamily = PulseFonts.display,
                    fontSize = 64.sp,
                    lineHeight = 72.sp,
                    modifier = Modifier.padding(top = 8.dp),
                )
                if (focusPhase == PlayerFocusPhase.BREAK) {
                    MonoText(
                        text = "PHASE COMPLETE — TAKE A FIVE MINUTE BREAK",
                        size = 8.5.sp,
                        bold = true,
                        color = PulseColors.ink60,
                        letterSpacing = 1.6.sp,
                        modifier = Modifier
                            .padding(top = 4.dp)
                            .testTag("focus-break"),
                    )
                }
                Box(
                    modifier = Modifier.padding(top = 16.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    ArtworkTile(
                        seed = shown?.id ?: "focus",
                        size = PlayerSpec.focusArtSize(artEdgePx).dp,
                        palette = activePalette,
                        label = displayed?.title,
                        shadow = PlayerSpec.ART_CARD_SHADOW_DP.dp,
                    )
                }
                MonoText(
                    text = if (displayed != null) {
                        "${displayed.title.uppercase(Locale.ROOT)} · ${displayed.artist.uppercase(Locale.ROOT)}"
                    } else {
                        "—"
                    },
                    size = 10.sp,
                    color = PulseColors.ink60,
                    letterSpacing = 1.2.sp,
                    maxLines = 1,
                    modifier = Modifier.padding(top = 16.dp),
                )
                Row(
                    modifier = Modifier.padding(top = 24.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Brutal(
                        onClick = { controller.togglePlay() },
                        onInk = true,
                        shadow = 4.dp,
                        modifier = Modifier
                            .size(PlayerSpec.PLAY_BUTTON_DP.dp)
                            .background(PulseColors.ink)
                            .testTag(PulseTestTags.FOCUS_TOGGLE),
                    ) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Text(
                                text = if (state.isPlaying) "❚❚" else "▶",
                                color = PulseColors.acid,
                                fontSize = 24.sp,
                            )
                        }
                    }
                    if (focusPhase == PlayerFocusPhase.BREAK) {
                        Brutal(
                            onClick = onSkipFocusPhase,
                            shadow = 0.dp,
                            pressOffset = 1.dp,
                            modifier = Modifier
                                .border(2.dp, PulseColors.ink)
                                .background(PulseColors.acid)
                                .padding(horizontal = 14.dp, vertical = 12.dp)
                                .testTag("focus-skip-break"),
                        ) {
                            MonoText(text = "SKIP BREAK", size = 10.sp, bold = true, color = PulseColors.ink)
                        }
                    }
                    Brutal(
                        onClick = {
                            onCancelFocus()
                            notify("FOCUS CANCELLED — VOLUME AND UI RESTORED")
                        },
                        shadow = 0.dp,
                        pressOffset = 1.dp,
                        modifier = Modifier
                            .border(2.dp, PulseColors.ink)
                            .background(PulseColors.paper)
                            .padding(horizontal = 18.dp, vertical = 12.dp)
                            .testTag("focus-cancel"),
                    ) {
                        MonoText(text = "CANCEL", size = 10.sp, bold = true, color = PulseColors.ink)
                    }
                }
                if (focusPhase == PlayerFocusPhase.FOCUS && state.focusFading) {
                    MonoText(
                        text = "WINDING THE VOLUME DOWN…",
                        size = 8.5.sp,
                        bold = true,
                        color = PulseColors.ink40,
                        letterSpacing = 2.sp,
                        modifier = Modifier
                            .padding(top = 12.dp)
                            .testTag("focus-fading"),
                    )
                }
            }
        } else {
            val columnModifier = if (wideLayout) {
                Modifier
                    .fillMaxHeight()
                    .widthIn(max = PulseAdaptiveSpec.WIDE_PLAYER_MAX_WIDTH_DP.dp)
                    .align(Alignment.TopCenter)
            } else {
                Modifier.fillMaxSize()
            }
            Column(
                modifier = columnModifier
                    .testTag("player-content")
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 24.dp),
            ) {
                // ── top bar ──────────────────────────────────────────────
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 34.dp, bottom = 10.dp)
                        .drawBehind {
                            drawRect(
                                color = Color(0xFF161513),
                                topLeft = Offset(0f, size.height - 2.dp.toPx()),
                                size = Size(size.width, 2.dp.toPx()),
                            )
                        },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Brutal(
                        onClick = onBack,
                        shadow = 0.dp,
                        pressOffset = 1.dp,
                        modifier = Modifier
                            .size(38.dp)
                            .border(2.dp, PulseColors.ink)
                            .background(PulseColors.paper)
                            .testTag(PulseTestTags.PLAYER_DISMISS),
                    ) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Text("⌄", color = PulseColors.ink, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                    Row(
                        modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        MonoText(
                            text = "NOW PLAYING · ",
                            size = 9.sp,
                            bold = true,
                            color = PulseColors.ink60,
                            letterSpacing = 2.2.sp,
                            maxLines = 1,
                        )
                        MonoText(
                            text = "TSF MUSIC",
                            size = 9.sp,
                            bold = true,
                            color = PulseColors.orange,
                            letterSpacing = 2.2.sp,
                            maxLines = 1,
                        )
                    }
                    Brutal(
                        onClick = {
                            onQueueSheetOpen()
                            showQueue = true
                        },
                        shadow = 0.dp,
                        pressOffset = 1.dp,
                        modifier = Modifier
                            .size(38.dp)
                            .border(2.dp, PulseColors.ink)
                            .background(PulseColors.paper)
                            .testTag(PulseTestTags.PLAYER_QUEUE_BTN),
                    ) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Text("☰", color = PulseColors.ink, fontSize = 17.sp)
                        }
                    }
                }

                // ── artwork + rotated sample stamp + double-tap like ────
                var lastTapAt by remember(shown?.id) { mutableStateOf(0L) }
                var burst by remember { mutableStateOf(false) }
                var burstLiked by remember { mutableStateOf(false) }
                LaunchedEffect(burst) {
                    if (burst) {
                        delay(PlayerSpec.HEART_BURST_MS)
                        burst = false
                    }
                }
                Box(
                    modifier = Modifier.fillMaxWidth().padding(top = 14.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        modifier = Modifier
                            .requiredSize(artEdge)
                            .testTag(PulseTestTags.PLAYER_ARTWORK)
                            .clickable {
                                val now = System.currentTimeMillis()
                                if (shown != null && isDoubleTap(now, lastTapAt)) {
                                    val nextFav = !isFav
                                    controller.toggleLike(shown)
                                    hapticsHost.fire(HapticAction.HEART_TAP, shown)
                                    burstLiked = nextFav
                                    burst = true
                                    lastTapAt = 0L
                                } else {
                                    lastTapAt = now
                                }
                            },
                    ) {
                        ArtworkTile(
                            seed = shown?.id ?: "now-playing",
                            size = artEdge,
                            palette = activePalette,
                            label = displayed?.title ?: "♪",
                            shadow = PlayerSpec.ART_CARD_SHADOW_DP.dp,
                        )
                        if (burst) {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                Text(
                                    text = if (burstLiked) "♥" else "♡",
                                    color = PulseColors.orange,
                                    fontSize = 74.sp,
                                )
                            }
                        }
                        Box(
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .padding(end = 8.dp, bottom = 8.dp)
                                .graphicsLayer { rotationZ = PlayerSpec.STAMP_ROTATION_DEG }
                                .size(PlayerSpec.STAMP_SIZE_DP.dp)
                                .border(2.dp, PulseColors.ink)
                                .background(PulseColors.acid)
                                .testTag("player-stamp"),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = if (dataSaver) "TSF\n96\nSAVER" else "TSF\n320\nKBPS",
                                color = PulseColors.ink,
                                fontFamily = PulseFonts.spaceMono,
                                fontWeight = FontWeight.Bold,
                                fontSize = 8.sp,
                                lineHeight = 11.sp,
                                textAlign = TextAlign.Center,
                            )
                        }
                    }
                }

                // ── title + like ─────────────────────────────────────────
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 18.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = (displayed?.title ?: "NOTHING PLAYING").uppercase(Locale.ROOT),
                            color = PulseColors.ink,
                            fontFamily = PulseFonts.display,
                            fontSize = PlayerSpec.TITLE_SIZE_SP.sp,
                            lineHeight = 29.sp,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        MonoText(
                            text = if (displayed != null) {
                                listOfNotNull(displayed.artist, displayed.album).joinToString(" · ").uppercase(Locale.ROOT)
                            } else {
                                "—"
                            },
                            size = 11.sp,
                            color = PulseColors.ink60,
                            letterSpacing = 0.8.sp,
                            maxLines = 1,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                        Box(
                            modifier = Modifier
                                .padding(top = 6.dp)
                                .testTag("player-meta-edit")
                                .clickable(enabled = shown != null) { openMetaEditor() }
                                .padding(vertical = 2.dp),
                        ) {
                            MonoText(
                                text = "EDIT INFO",
                                size = 8.sp,
                                bold = true,
                                color = if (shown != null) PulseColors.orange else PulseColors.ink16,
                                letterSpacing = 1.2.sp,
                            )
                        }
                    }
                    Brutal(
                        onClick = {
                            shown?.let {
                                controller.toggleLike(it)
                                hapticsHost.fire(HapticAction.HEART_TAP, it)
                            }
                        },
                        shadow = 0.dp,
                        pressOffset = 1.dp,
                        modifier = Modifier
                            .size(PlayerSpec.LIKE_BUTTON_DP.dp)
                            .border(1.5.dp, PulseColors.ink)
                            .background(if (isFav) PulseColors.orange else PulseColors.paper),
                    ) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Text(
                                text = if (isFav) "♥" else "♡",
                                color = PulseColors.ink,
                                fontSize = 18.sp,
                            )
                        }
                    }
                }

                if (metaEditorOpen && shown != null) {
                    MetaOverrideEditorPanel(
                        title = metaTitle,
                        artist = metaArtist,
                        album = metaAlbum,
                        artwork = metaArtwork,
                        onTitleChange = { metaTitle = it },
                        onArtistChange = { metaArtist = it },
                        onAlbumChange = { metaAlbum = it },
                        onArtworkChange = { metaArtwork = it },
                        onSave = {
                            val result = onSaveMetaOverride(
                                shown,
                                metaTitle,
                                metaArtist,
                                metaAlbum,
                                metaArtwork,
                            )
                            if (result != PlayerMetaEditResult.FAILED) metaEditorOpen = false
                            notify(result.toastMessage())
                        },
                        onReset = {
                            val result = onResetMetaOverride(shown)
                            if (result != PlayerMetaEditResult.FAILED) metaEditorOpen = false
                            notify(result.toastMessage())
                        },
                        onCancel = { metaEditorOpen = false },
                    )
                }

                // ── striped progress with real bookmark gestures ────────
                val ratio = ProgressSpec.progressRatio(
                    state.positionMs,
                    if (state.durationMs > 0L) state.durationMs else (durationSec * 1000).toLong(),
                )
                var trackWidthPx by remember { mutableStateOf(1) }
                BoxWithConstraints(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(34.dp)
                        .padding(top = 8.dp)
                        .onSizeChanged { if (it.width > 0) trackWidthPx = it.width }
                        .pointerInput(durationSec, bookmarksSec, trackWidthPx) {
                            awaitEachGesture {
                                val down = awaitFirstDown(requireUnconsumed = false)
                                val startX = down.position.x
                                var lastX = startX
                                var lastUpTime = down.uptimeMillis
                                while (true) {
                                    val event = awaitPointerEvent()
                                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                    lastX = change.position.x
                                    lastUpTime = change.uptimeMillis
                                    if (!change.pressed) {
                                        val heldMs = lastUpTime - down.uptimeMillis
                                        val travelPx = abs(lastX - startX).toDouble()
                                        val width = max(1, trackWidthPx).toDouble()
                                        val scrubSec = (lastX.toDouble() / width).coerceIn(0.0, 1.0) * durationSec
                                        val release = ProgressSpec.resolveRelease(
                                            heldMs = heldMs,
                                            travelPx = travelPx,
                                            xPx = lastX.toDouble(),
                                            widthPx = width,
                                            durationSec = durationSec,
                                            bookmarksSec = bookmarksSec,
                                            scrubValueSec = scrubSec,
                                        )
                                        when (release) {
                                            is ProgressRelease.JumpBookmark ->
                                                controller.seekTo((release.positionSec * 1000.0).toLong())
                                            is ProgressRelease.ScrubEnd ->
                                                controller.seekTo(
                                                    (release.positionSec.coerceIn(0.0, durationSec) * 1000.0).toLong(),
                                                )
                                            is ProgressRelease.SaveBookmark -> onBookmarkSave(release.positionSec)
                                            is ProgressRelease.DeleteBookmark -> onBookmarkDelete(release.positionSec)
                                            ProgressRelease.Cancel -> Unit
                                        }
                                        break
                                    }
                                    change.consume()
                                }
                            }
                        }
                        .testTag(PulseTestTags.PROGRESS_BAR),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    val barWidth = maxWidth
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(ProgressSpec.TRACK_HEIGHT_DP.dp)
                            .border(ProgressSpec.TRACK_BORDER_DP.dp, PulseColors.ink)
                            .background(PulseColors.paper2)
                            .clipToBounds(),
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxHeight()
                                .fillMaxWidth(ratio)
                                .background(PulseColors.acid)
                                .drawBehind {
                                    val step = (ProgressSpec.STRIPE_WIDTH_DP + ProgressSpec.STRIPE_GAP_DP).dp.toPx()
                                    val stripe = ProgressSpec.STRIPE_WIDTH_DP.dp.toPx()
                                    var x = 0f
                                    while (x < size.width) {
                                        drawRect(
                                            color = PulseColors.ink,
                                            topLeft = Offset(x, 0f),
                                            size = Size(stripe, size.height),
                                        )
                                        x += step
                                    }
                                },
                        )
                    }
                    bookmarksSec.forEach { sec ->
                        val dotRatio = if (durationSec > 0.0) (sec / durationSec).coerceIn(0.0, 1.0).toFloat() else 0f
                        Box(
                            modifier = Modifier
                                .offset(x = barWidth * dotRatio - ProgressSpec.BOOKMARK_DOT_WIDTH_DP.dp / 2)
                                .size(ProgressSpec.BOOKMARK_DOT_WIDTH_DP.dp)
                                .border(1.dp, PulseColors.ink)
                                .background(PulseColors.orange),
                        )
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    MonoText(
                        text = ProgressSpec.bookmarkTimeLabel(state.positionMs),
                        size = 10.sp,
                        color = PulseColors.ink60,
                    )
                    MonoText(
                        text = "-${ProgressSpec.bookmarkTimeLabel(
                            ((durationSec - state.positionMs / 1000.0).coerceAtLeast(0.0) * 1000.0).toLong(),
                        )}",
                        size = 10.sp,
                        color = PulseColors.ink60,
                    )
                }

                // ── controls ────────────────────────────────────────────
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    PlayerControlButton(
                        glyph = "⇄",
                        onClick = { controller.toggleShuffle() },
                        active = state.shuffle,
                    )
                    PlayerControlButton(
                        glyph = "◀◀",
                        onClick = { controller.prev() },
                        modifier = Modifier.testTag(PulseTestTags.PLAYER_PREV),
                    )
                    Brutal(
                        onClick = { controller.togglePlay() },
                        onInk = true,
                        shadow = 4.dp,
                        modifier = Modifier
                            .size(PlayerSpec.PLAY_BUTTON_DP.dp)
                            .background(PulseColors.ink)
                            .testTag(PulseTestTags.PLAYER_TOGGLE),
                    ) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            if (state.loading) {
                                MonoText(text = "•••", size = 18.sp, color = PulseColors.acid)
                            } else {
                                Text(
                                    text = if (state.isPlaying) "❚❚" else "▶",
                                    color = PulseColors.acid,
                                    fontSize = 25.sp,
                                )
                            }
                        }
                    }
                    PlayerControlButton(
                        glyph = "▶▶",
                        onClick = { controller.next() },
                        modifier = Modifier.testTag(PulseTestTags.PLAYER_NEXT),
                    )
                    Box {
                        PlayerControlButton(
                            glyph = "↻",
                            onClick = { controller.cycleRepeat() },
                            active = state.repeatMode.active,
                            modifier = Modifier.testTag(PulseTestTags.PLAYER_REPEAT),
                        )
                        if (state.repeatMode.isRepeatOne) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.BottomEnd)
                                    .offset(x = 2.dp, y = 2.dp)
                                    .size(7.dp)
                                    .background(PulseColors.orange)
                                    .testTag(PulseTestTags.PLAYER_REPEAT_DOT),
                            )
                        }
                    }
                }

                // ── vibe strip ──────────────────────────────────────────
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 16.dp)
                        .border(1.5.dp, PulseColors.ink)
                        .background(PulseColors.paper2)
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .background(if (vibeListens > 0) PulseColors.orange else PulseColors.ink16),
                    )
                    MonoText(
                        text = "VIBE · $vibeLabel · E ${(vibeEnergy.coerceIn(0.0, 1.0) * 100).roundToInt()}%",
                        size = 9.sp,
                        bold = true,
                        color = PulseColors.ink,
                        letterSpacing = 1.2.sp,
                        maxLines = 1,
                        modifier = Modifier.weight(1f),
                    )
                    Brutal(
                        onClick = onShiftVibe,
                        shadow = 0.dp,
                        pressOffset = 1.dp,
                        modifier = Modifier
                            .border(1.5.dp, PulseColors.ink)
                            .background(PulseColors.acid)
                            .padding(horizontal = 8.dp, vertical = 5.dp),
                    ) {
                        MonoText(text = "SHIFT ▸", size = 9.sp, bold = true, color = PulseColors.ink)
                    }
                }

                // ── lyrics + song story + memories card ─────────────────
                var memOpen by remember(shown?.id) { mutableStateOf(false) }
                var tagEditorOpen by remember(shown?.id) { mutableStateOf(false) }
                var tagNote by remember(shown?.id) { mutableStateOf("") }
                val canRetryLyrics = lyricMiss && lyricsExcerpt.isNullOrBlank() && syncedLines.isEmpty()
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 16.dp, bottom = 10.dp)
                        .testTag(PulseTestTags.PLAYER_LYRICS_CARD)
                        .pointerInput(canRetryLyrics) {
                            if (canRetryLyrics) detectTapGestures { onRetryLyrics() }
                        }
                        .semantics {
                            if (canRetryLyrics) {
                                onClick(label = "retry lyrics") {
                                    onRetryLyrics()
                                    true
                                }
                            }
                        }
                        .border(2.dp, PulseColors.ink)
                        .background(PulseColors.paper2)
                        .padding(13.dp),
                ) {
                    MonoText(
                        text = if (syncedLines.isNotEmpty()) "SING ALONG" else "LYRICS · VIA LRCLIB",
                        size = 8.5.sp,
                        bold = true,
                        color = PulseColors.orange,
                        letterSpacing = 2.sp,
                    )
                    if (syncedLines.isNotEmpty()) {
                        DisposableEffect(Unit) {
                            onSingAlongVisible(true)
                            onDispose { onSingAlongVisible(false) }
                        }
                        SingAlongCard(
                            lines = syncedLines,
                            positionMs = state.positionMs,
                            tint = activePalette.glow,
                            onSeek = { seconds ->
                                controller.seekTo((seconds * 1000.0).roundToInt().toLong())
                            },
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    } else if (!lyricsExcerpt.isNullOrBlank()) {
                        Text(
                            text = lyricsExcerpt.orEmpty(),
                            color = PulseColors.ink,
                            style = PulseTypeStyles.body.copy(fontSize = 13.5.sp),
                            modifier = Modifier.padding(top = 8.dp),
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                        )
                    } else {
                        Text(
                            text = when {
                                lyricMiss -> "The desk checked the catalog — nothing filed for this one (instrumental, obscure, or not yet indexed). Tap to retry."
                                displayed != null -> "${displayed.title} — ${displayed.artist}"
                                else -> "The words land here once the catalog resolves this track"
                            },
                            color = PulseColors.ink40,
                            style = PulseTypeStyles.body.copy(fontSize = 13.5.sp),
                            modifier = Modifier.padding(top = 8.dp),
                            maxLines = 2,
                        )
                    }
                    MonoText(
                        text = when {
                            syncedLines.isNotEmpty() -> "SYNCED · TAP ANY LINE TO JUMP THERE"
                            !lyricsExcerpt.isNullOrBlank() -> "PLAIN LYRICS · ON DEVICE LOOKUP"
                            lyricMiss -> "NO LYRICS FILED · INSTRUMENTAL OR OFF-DESK — TAP TO RETRY"
                            lyricsLoading -> "FETCHING FROM THE LYRICS DESK…"
                            else -> "LYRICS · ON DEVICE LOOKUP"
                        },
                        size = 9.5.sp,
                        color = PulseColors.ink40,
                        letterSpacing = 0.8.sp,
                        modifier = Modifier.padding(top = 5.dp),
                    )
                    if (!story.isNullOrBlank()) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 10.dp)
                                .testTag(PulseTestTags.SONG_STORY_LINE)
                                .drawBehind {
                                    drawRect(
                                        color = PulseColors.orange,
                                        topLeft = Offset.Zero,
                                        size = Size(3.dp.toPx(), size.height),
                                    )
                                }
                                .padding(start = 10.dp),
                        ) {
                            Text(
                                text = "“$story”",
                                color = PulseColors.ink,
                                style = PulseTypeStyles.body.copy(
                                    fontSize = 13.sp,
                                    fontStyle = FontStyle.Italic,
                                ),
                                maxLines = 4,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    if (memories.isNotEmpty()) {
                        Brutal(
                            onClick = { memOpen = !memOpen },
                            shadow = 0.dp,
                            pressOffset = 1.dp,
                            modifier = Modifier
                                .padding(top = 10.dp)
                                .testTag(PulseTestTags.MEMORY_CHIP)
                                .border(2.dp, PulseColors.ink)
                                .background(PulseColors.paper)
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                        ) {
                            MonoText(
                                text = "◷ MEMORIES · ${memories.size} ${if (memOpen) "▴" else "▾"}",
                                size = 8.5.sp,
                                bold = true,
                                color = PulseColors.ink,
                                letterSpacing = 1.2.sp,
                            )
                        }
                    }
                    if (memOpen && memories.isNotEmpty()) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 8.dp)
                                .testTag(PulseTestTags.MEMORY_LIST)
                                .drawBehind {
                                    drawRect(
                                        color = Color(0xFF161513),
                                        topLeft = Offset.Zero,
                                        size = Size(3.dp.toPx(), size.height),
                                    )
                                }
                                .padding(start = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            memories.take(PlayerSpec.MEMORY_PREVIEW_COUNT).forEach { memory ->
                                Row(
                                    verticalAlignment = Alignment.Top,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    MonoText(
                                        text = memoryDateLabel(memory.at),
                                        size = 8.sp,
                                        color = PulseColors.ink40,
                                        modifier = Modifier.width(98.dp),
                                    )
                                    Text(
                                        text = memory.note,
                                        color = PulseColors.ink,
                                        style = PulseTypeStyles.body.copy(fontSize = 12.sp),
                                        modifier = Modifier.weight(1f),
                                        maxLines = 3,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Box(
                                        modifier = Modifier
                                            .testTag(PulseTestTags.memoryDel(memory.id))
                                            .clickable { onDeleteMemory(memory.id) }
                                            .padding(4.dp),
                                    ) {
                                        Text("×", color = PulseColors.ink40, fontSize = 15.sp)
                                    }
                                }
                            }
                            val more = memories.size - PlayerSpec.MEMORY_PREVIEW_COUNT
                            if (more > 0) {
                                MonoText(
                                    text = "+$more MORE ON THIS DEVICE",
                                    size = 8.sp,
                                    color = PulseColors.ink40,
                                    letterSpacing = 0.8.sp,
                                )
                            }
                        }
                    }
                    if (tagEditorOpen) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 8.dp)
                                .testTag(PulseTestTags.MEMORY_TAG_EDITOR),
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .border(1.5.dp, PulseColors.ink)
                                    .background(PulseColors.paper)
                                    .padding(8.dp),
                            ) {
                                if (tagNote.isEmpty()) {
                                    Text(
                                        text = "This moment, in a few words…",
                                        color = PulseColors.ink40,
                                        style = PulseTypeStyles.body.copy(fontSize = 13.sp),
                                    )
                                }
                                BasicTextField(
                                    value = tagNote,
                                    onValueChange = { tagNote = it.take(PlayerSpec.MEMORY_MAX_NOTE_CHARS) },
                                    textStyle = TextStyle(
                                        fontFamily = PulseFonts.archivo,
                                        fontSize = 13.sp,
                                        color = PulseColors.ink,
                                    ),
                                    cursorBrush = SolidColor(PulseColors.ink),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag(PulseTestTags.MEMORY_TAG_INPUT),
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Box(
                                    modifier = Modifier
                                        .testTag(PulseTestTags.MEMORY_TAG_CANCEL)
                                        .clickable { tagEditorOpen = false }
                                        .padding(4.dp),
                                ) {
                                    MonoText(text = "CANCEL", size = 8.5.sp, bold = true, color = PulseColors.ink40, letterSpacing = 1.2.sp)
                                }
                                Box(
                                    modifier = Modifier
                                        .testTag(PulseTestTags.MEMORY_TAG_SAVE)
                                        .clickable(enabled = tagNote.trim().isNotEmpty()) {
                                            onTagMemory(tagNote.trim().take(PlayerSpec.MEMORY_MAX_NOTE_CHARS))
                                            tagNote = ""
                                            tagEditorOpen = false
                                        }
                                        .padding(4.dp),
                                ) {
                                    MonoText(
                                        text = "TAG IT",
                                        size = 8.5.sp,
                                        bold = true,
                                        color = if (tagNote.trim().isEmpty()) PulseColors.ink16 else PulseColors.orange,
                                        letterSpacing = 1.2.sp,
                                    )
                                }
                            }
                        }
                    } else {
                        Box(
                            modifier = Modifier
                                .padding(top = 8.dp)
                                .testTag(PulseTestTags.MEMORY_TAG_BTN)
                                .clickable { tagEditorOpen = true }
                                .padding(4.dp),
                        ) {
                            MonoText(
                                text = "⌑ TAG THIS MOMENT",
                                size = 8.sp,
                                color = PulseColors.ink40,
                                letterSpacing = 1.4.sp,
                            )
                        }
                    }
                }

                // ── CAST / SHARE / SAVE / FOCUS foot ────────────────────
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 24.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    FootButton(label = "CAST", glyph = "▭", onClick = {
                        onCast()
                        notify("NO CAST DEVICES NEARBY")
                    })
                    FootButton(label = "SHARE", glyph = "↗", onClick = { startShare() })
                    FootButton(label = "SAVE", glyph = "↓", onClick = onSave)
                    FootButton(
                        label = if (armedFocus != null) PlayerSpec.focusClock((armedFocus - nowMs).coerceAtLeast(0L)) else "FOCUS",
                        glyph = "◷",
                        onClick = { if (focusPhase == null) showFocus = true },
                    )
                    FootButton(
                        label = "NOT FOR ME",
                        glyph = "⊘",
                        onClick = onNotForMe,
                        modifier = Modifier.testTag("player-not-for-me"),
                    )
                }
            }
        }

        // ── queue sheet ────────────────────────────────────────────────
        PulseSheet(
            visible = showQueue,
            modifier = Modifier.fillMaxSize(),
            slideFromBottom = true,
        ) {
            QueueSheetOverlay(
                state = state,
                upNext = upNext,
                nowMs = nowMs,
                intelOff = intelOff,
                onClose = { showQueue = false },
                onSleepClick = { showSleep = true },
                onSortByVibe = onSortByVibe,
                onSurpriseMe = onSurpriseMe,
                onConcertShare = onConcertShare,
                controller = controller,
                reducedHaptics = reducedHaptics,
                hapticGenreMode = hapticGenreMode,
                onToggleReducedHaptics = { hapticsHost.setReducedHaptics(!reducedHaptics) },
                onCycleGenreHaptics = {
                    val next = hapticsHost.cycleGenreMode()
                    notify("GENRE HAPTICS · ${next.wire.uppercase(Locale.ROOT)}")
                },
            )
        }

        // ── sleep sheet ────────────────────────────────────────────────
        PulseSheet(
            visible = showSleep,
            modifier = Modifier.fillMaxSize(),
            slideFromBottom = false,
        ) {
            SleepSheetOverlay(
                state = state,
                nowMs = nowMs,
                onClose = { showSleep = false },
                controller = controller,
            )
        }

        // ── focus sheet ────────────────────────────────────────────────
        PulseSheet(
            visible = showFocus,
            modifier = Modifier.fillMaxSize(),
            slideFromBottom = false,
        ) {
            FocusSheetOverlay(
                nowMs = nowMs,
                onClose = { showFocus = false },
                onChoose = { minutes ->
                    showFocus = false
                    onArmFocus(minutes)
                },
            )
        }

        PulseToastHost(
            message = toast,
            modifier = Modifier.align(Alignment.BottomCenter).padding(horizontal = 16.dp, vertical = 92.dp),
        )
    }
}

@Composable
private fun PlayerControlButton(
    glyph: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    active: Boolean = false,
) {
    Brutal(
        onClick = onClick,
        shadow = 0.dp,
        pressOffset = 1.dp,
        modifier = modifier
            .semantics { selected = active }
            .size(PlayerSpec.SMALL_BUTTON_DP.dp)
            .border(1.5.dp, PulseColors.ink)
            .background(if (active) PulseColors.acid else PulseColors.paper),
    ) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(
                text = glyph,
                color = PulseColors.ink,
                fontSize = if (glyph.length > 1) 11.sp else 18.sp,
                fontWeight = FontWeight.Bold,
            )
        }
    }
}

@Composable
private fun FootButton(
    label: String,
    glyph: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .clickable(onClick = onClick)
            .padding(horizontal = 6.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(text = glyph, color = PulseColors.ink60, fontSize = 16.sp)
            MonoText(
                text = label,
                size = 8.5.sp,
                bold = true,
                color = PulseColors.ink60,
                letterSpacing = 1.4.sp,
                modifier = Modifier.padding(top = 3.dp),
            )
        }
    }
}

@Composable
private fun MetaOverrideEditorPanel(
    title: String,
    artist: String,
    album: String,
    artwork: String,
    onTitleChange: (String) -> Unit,
    onArtistChange: (String) -> Unit,
    onAlbumChange: (String) -> Unit,
    onArtworkChange: (String) -> Unit,
    onSave: () -> Unit,
    onReset: () -> Unit,
    onCancel: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 12.dp)
            .testTag("player-meta-editor")
            .border(2.dp, PulseColors.ink)
            .background(PulseColors.paper2)
            .padding(12.dp),
    ) {
        MonoText(
            text = "EDIT INFO · STORED ON THIS DEVICE ONLY",
            size = 8.5.sp,
            bold = true,
            color = PulseColors.orange,
            letterSpacing = 1.4.sp,
        )
        MonoText(
            text = "Playback, queue and listening history stay provider-native.",
            size = 8.sp,
            color = PulseColors.ink60,
            modifier = Modifier.padding(top = 4.dp),
        )
        MetaOverrideField("TITLE", title, "player-meta-title", onTitleChange)
        MetaOverrideField("ARTIST", artist, "player-meta-artist", onArtistChange)
        MetaOverrideField("ALBUM", album, "player-meta-album", onAlbumChange)
        MetaOverrideField("ARTWORK URL", artwork, "player-meta-artwork", onArtworkChange)
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .testTag("player-meta-reset")
                    .clickable(onClick = onReset)
                    .padding(vertical = 4.dp, horizontal = 2.dp),
            ) {
                MonoText(
                    text = "RESET TO PROVIDER",
                    size = 8.5.sp,
                    bold = true,
                    color = PulseColors.ink60,
                    letterSpacing = 1.2.sp,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Box(
                    modifier = Modifier
                        .testTag("player-meta-cancel")
                        .clickable(onClick = onCancel)
                        .padding(vertical = 4.dp, horizontal = 2.dp),
                ) {
                    MonoText(
                        text = "CANCEL",
                        size = 8.5.sp,
                        bold = true,
                        color = PulseColors.ink60,
                        letterSpacing = 1.2.sp,
                    )
                }
                Box(
                    modifier = Modifier
                        .testTag("player-meta-save")
                        .clickable(onClick = onSave)
                        .padding(vertical = 4.dp, horizontal = 2.dp),
                ) {
                    MonoText(
                        text = "SAVE INFO",
                        size = 8.5.sp,
                        bold = true,
                        color = PulseColors.orange,
                        letterSpacing = 1.2.sp,
                    )
                }
            }
        }
    }
}

@Composable
private fun MetaOverrideField(
    label: String,
    value: String,
    tag: String,
    onValueChange: (String) -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
        MonoText(
            text = label,
            size = 8.sp,
            bold = true,
            color = PulseColors.ink60,
            letterSpacing = 1.2.sp,
        )
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 3.dp)
                .border(1.5.dp, PulseColors.ink)
                .background(PulseColors.paper)
                .padding(horizontal = 8.dp, vertical = 7.dp),
        ) {
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                singleLine = true,
                textStyle = TextStyle(
                    fontFamily = PulseFonts.archivo,
                    fontSize = 13.sp,
                    color = PulseColors.ink,
                ),
                cursorBrush = SolidColor(PulseColors.ink),
                modifier = Modifier.fillMaxWidth().testTag(tag),
            )
        }
    }
}

@Composable
private fun QueuePill(
    label: String,
    active: Boolean,
    onClick: () -> Unit,
) {
    Brutal(
        onClick = onClick,
        shadow = 0.dp,
        pressOffset = 1.dp,
        modifier = Modifier
            .height(PlayerSpec.QUEUE_SHEET_PILL_HEIGHT_DP.dp)
            .border(1.5.dp, PulseColors.ink)
            .background(if (active) PulseColors.acid else PulseColors.paper)
            .padding(horizontal = 8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxHeight(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(PlayerSpec.QUEUE_PILL_SWITCH_DP.dp)
                    .border(1.5.dp, PulseColors.ink)
                    .background(if (active) PulseColors.orange else PulseColors.paper2),
            )
            MonoText(
                text = label,
                size = 9.5.sp,
                bold = true,
                color = PulseColors.ink,
                letterSpacing = 0.8.sp,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun SpeedChip(
    label: String,
    active: Boolean,
    onClick: () -> Unit,
) {
    Brutal(
        onClick = onClick,
        shadow = 0.dp,
        pressOffset = 1.dp,
        modifier = Modifier
            .border(1.5.dp, PulseColors.ink)
            .background(if (active) PulseColors.acid else PulseColors.paper)
            .padding(horizontal = 8.dp, vertical = 5.dp),
    ) {
        MonoText(text = label, size = 9.sp, bold = true, color = PulseColors.ink)
    }
}

@Composable
private fun SheetHeader(
    title: String,
    subtitle: String,
    onClose: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                color = PulseColors.ink,
                fontFamily = PulseFonts.display,
                fontSize = 22.sp,
            )
            MonoText(
                text = subtitle,
                size = 9.5.sp,
                color = PulseColors.ink60,
                letterSpacing = 0.8.sp,
                maxLines = 2,
                modifier = Modifier.padding(top = 3.dp),
            )
        }
        Brutal(
            onClick = onClose,
            shadow = 0.dp,
            pressOffset = 1.dp,
            modifier = Modifier
                .size(34.dp)
                .border(2.dp, PulseColors.ink)
                .background(PulseColors.paper)
                .testTag("sheet-close"),
        ) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("×", color = PulseColors.ink, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            }
        }
    }
}

@Composable
private fun QueueSheetOverlay(
    state: PlayerUiState,
    upNext: List<Track>,
    nowMs: Long,
    intelOff: Boolean,
    onClose: () -> Unit,
    onSleepClick: () -> Unit,
    onSortByVibe: () -> Unit,
    onSurpriseMe: () -> Unit,
    onConcertShare: () -> Unit,
    controller: PlayerController,
    reducedHaptics: Boolean,
    hapticGenreMode: HapticGenreMode,
    onToggleReducedHaptics: () -> Unit,
    onCycleGenreHaptics: () -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0x73161513))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClose,
            ),
    ) {
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .fillMaxHeight(PlayerSpec.QUEUE_SHEET_FRACTION)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {},
                )
                .background(PulseColors.paper)
                .border(PlayerSpec.QUEUE_SHEET_BORDER_DP.dp, PulseColors.ink)
                .testTag(PulseTestTags.QUEUE_SHEET)
                .padding(horizontal = 16.dp, vertical = 12.dp),
        ) {
            SheetHeader(
                title = "The Queue",
                subtitle = "${PlayerSpec.queueMeta(upNext.size, state.smartShuffle)}",
                onClose = onClose,
            )

            // square-switch pills
            val pillsRow1 = Modifier.padding(top = 10.dp)
            Row(
                modifier = Modifier.fillMaxWidth().then(pillsRow1),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                QueuePill(
                    label = "SMART SHUFFLE",
                    active = state.smartShuffle,
                    onClick = { controller.setSmartShuffle(!state.smartShuffle) },
                )
                QueuePill(
                    label = "AUTOPLAY",
                    active = state.autoplay,
                    onClick = { controller.setAutoplay(!state.autoplay) },
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                QueuePill(
                    label = SleepSpec.chipLabel(state.sleepMinutes, state.sleepEndAtMs, nowMs),
                    active = state.sleepMinutes != null,
                    onClick = onSleepClick,
                )
                QueuePill(
                    label = "SMART VOL",
                    active = state.smartVolume,
                    onClick = { controller.setSmartVolume(!state.smartVolume) },
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                // D42: ACTIVE = full haptics (default); OFF = wrist stays still.
                QueuePill(
                    label = "HAPTICS",
                    active = !reducedHaptics,
                    onClick = onToggleReducedHaptics,
                )
                QueuePill(
                    label = "GENRE ${hapticGenreMode.wire.uppercase()}",
                    active = hapticGenreMode != HapticGenreMode.OFF,
                    onClick = onCycleGenreHaptics,
                )
            }

            // vibe sort — gated on ≥4 upcoming tracks
            if (upNext.size >= PlayerSpec.VIBE_MIN_TRACKS) {
                Brutal(
                    onClick = onSortByVibe,
                    shadow = 2.dp,
                    modifier = Modifier
                        .padding(top = 10.dp)
                        .border(1.5.dp, PulseColors.ink)
                        .background(PulseColors.paper)
                        .testTag(PulseTestTags.VIBE_SORT_BTN)
                        .padding(horizontal = 10.dp, vertical = 7.dp),
                ) {
                    MonoText(text = "SHUFFLE BY VIBE", size = 9.sp, bold = true, color = PulseColors.ink, letterSpacing = 1.6.sp)
                }
            } else {
                MonoText(
                    text = PlayerSpec.vibeSortNote(upNext.size),
                    size = 8.sp,
                    color = PulseColors.ink40,
                    letterSpacing = 0.6.sp,
                    modifier = Modifier.padding(top = 10.dp),
                )
            }

            if (!intelOff) {
                Brutal(
                    onClick = onSurpriseMe,
                    enabled = !state.surpriseBusy,
                    shadow = 2.dp,
                    modifier = Modifier
                        .padding(top = 8.dp)
                        .border(1.5.dp, PulseColors.ink)
                        .background(PulseColors.paper)
                        .testTag(PulseTestTags.SURPRISE_ME_BTN)
                        .padding(horizontal = 10.dp, vertical = 7.dp),
                ) {
                    MonoText(
                        text = if (state.surpriseBusy) "PICKING…" else "✨ SURPRISE ME",
                        size = 9.sp,
                        bold = true,
                        color = PulseColors.ink,
                        letterSpacing = 1.6.sp,
                    )
                }
            }
            Brutal(
                onClick = onConcertShare,
                shadow = 2.dp,
                modifier = Modifier
                    .padding(top = 8.dp)
                    .border(1.5.dp, PulseColors.ink)
                    .background(PulseColors.paper)
                    .testTag(PulseTestTags.CONCERT_SHARE_BTN)
                    .padding(horizontal = 10.dp, vertical = 7.dp),
            ) {
                MonoText(text = "SHARE AS CONCERT", size = 9.sp, bold = true, color = PulseColors.ink, letterSpacing = 1.6.sp)
            }

            // playback speed
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                MonoText(text = "SPEED", size = 8.5.sp, bold = true, color = PulseColors.ink60, letterSpacing = 2.sp)
                PlayerSpec.PLAYBACK_RATES.forEach { rate ->
                    SpeedChip(
                        label = rateLabel(rate),
                        active = state.playbackRate == rate,
                        onClick = { controller.setPlaybackRate(rate) },
                    )
                }
            }
            MonoText(
                text = "PITCH STAYS NATURAL · ENGINE TIME-STRETCH",
                size = 7.5.sp,
                color = PulseColors.ink40,
                letterSpacing = 0.6.sp,
                modifier = Modifier.padding(top = 4.dp),
            )

            // transition fade
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                MonoText(text = "TRANSITION", size = 8.5.sp, bold = true, color = PulseColors.ink60, letterSpacing = 2.sp)
                PlayerSpec.CROSSFADE_CHOICES.forEach { seconds ->
                    SpeedChip(
                        label = if (seconds == 0) "OFF" else "${seconds}S",
                        active = state.crossfadeSeconds == seconds,
                        onClick = { controller.setCrossfadeSeconds(seconds) },
                    )
                }
            }
            MonoText(
                text = "VOLUME FADE AT TRACK END · NO AUDIO OVERLAP",
                size = 7.5.sp,
                color = PulseColors.ink40,
                letterSpacing = 0.6.sp,
                modifier = Modifier.padding(top = 4.dp),
            )

            // now playing row
            state.active?.let { active ->
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(Modifier.background(PulseColors.ink).padding(6.dp)) {
                        EqualizerBars(playing = state.isPlaying, sizeDp = 16)
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        MonoText(
                            text = active.title,
                            size = 10.sp,
                            bold = true,
                            color = PulseColors.ink,
                            letterSpacing = 0.8.sp,
                            maxLines = 1,
                        )
                        MonoText(
                            text = active.artist,
                            size = 9.5.sp,
                            color = PulseColors.ink60,
                            maxLines = 1,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                }
            }

            // next up rows
            SectionRuleLabel(text = "NEXT UP", modifier = Modifier.padding(top = 8.dp))
            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(bottom = 16.dp),
            ) {
                if (upNext.isEmpty()) {
                    MonoText(
                        text = "NOTHING QUEUED — SONGS YOU ADD WILL APPEAR HERE",
                        size = 10.sp,
                        color = PulseColors.ink60,
                        letterSpacing = 0.6.sp,
                        modifier = Modifier.fillMaxWidth().padding(vertical = 20.dp),
                    )
                } else {
                    upNext.forEachIndexed { index, track ->
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(9.dp),
                        ) {
                            MonoText(
                                text = (index + 1).toString().padStart(2, '0'),
                                size = 10.sp,
                                bold = true,
                                color = PulseColors.ink40,
                                modifier = Modifier.width(22.dp),
                            )
                            ArtworkTile(seed = track.id, size = 40.dp, label = track.title)
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = (if (track.isRecommended) "✦ " else "") + track.title.uppercase(Locale.ROOT),
                                    color = PulseColors.ink,
                                    style = PulseTypeStyles.title.copy(fontSize = 12.5.sp),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                MonoText(
                                    text = track.artist,
                                    size = 9.sp,
                                    color = PulseColors.ink60,
                                    maxLines = 1,
                                    modifier = Modifier.padding(top = 2.dp),
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .testTag("queue-remove-${track.id}")
                                    .clickable { controller.removeFromQueue(track.id) }
                                    .padding(6.dp),
                            ) {
                                Text("×", color = PulseColors.ink40, fontSize = 17.sp)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SleepSheetOverlay(
    state: PlayerUiState,
    nowMs: Long,
    onClose: () -> Unit,
    controller: PlayerController,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0x73161513))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClose,
            ),
    ) {
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {},
                )
                .background(PulseColors.paper)
                .border(2.dp, PulseColors.ink)
                .testTag(PulseTestTags.SLEEP_SHEET)
                .padding(16.dp),
        ) {
            SheetHeader(
                title = "Sleep Timer",
                subtitle = SleepSpec.statusLine(state.sleepEndAtMs, nowMs),
                onClose = onClose,
            )
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 14.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SleepSpec.CHOICES_MINUTES.forEach { minutes ->
                    val active = state.sleepMinutes == minutes
                    Brutal(
                        onClick = { controller.armSleepTimer(minutes) },
                        shadow = 0.dp,
                        pressOffset = 1.dp,
                        modifier = Modifier
                            .weight(1f)
                            .border(1.5.dp, PulseColors.ink)
                            .background(if (active) PulseColors.acid else PulseColors.paper)
                            .padding(vertical = 10.dp),
                    ) {
                        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                            MonoText(text = "$minutes MIN", size = 10.sp, bold = true, color = PulseColors.ink)
                        }
                    }
                }
            }
            Brutal(
                onClick = { controller.armSleepTimer(null) },
                shadow = 0.dp,
                pressOffset = 1.dp,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 8.dp)
                    .border(1.5.dp, PulseColors.ink)
                    .background(PulseColors.paper)
                    .padding(vertical = 10.dp),
            ) {
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    MonoText(text = "TURN OFF", size = 10.sp, bold = true, color = PulseColors.ink40)
                }
            }
        }
    }
}

@Composable
private fun FocusSheetOverlay(
    nowMs: Long,
    onClose: () -> Unit,
    onChoose: (Int) -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0x73161513))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClose,
            ),
    ) {
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {},
                )
                .background(PulseColors.paper)
                .border(2.dp, PulseColors.ink)
                .testTag("focus-sheet")
                .padding(16.dp),
        ) {
            SheetHeader(
                title = "Focus",
                subtitle = "QUEUES CALM MUSIC (WHEN THE CATALOG HAS SOME) AND STRIPS THE SCREEN — AT ZERO THE VOLUME FADES TO SILENCE",
                onClose = onClose,
            )
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 14.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                PlayerSpec.FOCUS_CHOICES_MINUTES.forEach { minutes ->
                    val defaultChoice = minutes == 25
                    Brutal(
                        onClick = { onChoose(minutes) },
                        shadow = 0.dp,
                        pressOffset = 1.dp,
                        modifier = Modifier
                            .weight(1f)
                            .border(1.5.dp, PulseColors.ink)
                            .background(if (defaultChoice) PulseColors.acid else PulseColors.paper)
                            .padding(vertical = 10.dp),
                    ) {
                        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                            MonoText(text = "$minutes MIN", size = 10.sp, bold = true, color = PulseColors.ink)
                        }
                    }
                }
            }
            MonoText(
                text = "ARMED AT ${ProgressSpec.bookmarkTimeLabel(nowMs % 86_400_000L)} LOCAL",
                size = 7.5.sp,
                color = PulseColors.ink40,
                modifier = Modifier.padding(top = 8.dp),
            )
        }
    }
}
