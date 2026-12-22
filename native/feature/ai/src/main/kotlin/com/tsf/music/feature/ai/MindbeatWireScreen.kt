package com.tsf.music.feature.ai

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tsf.music.core.designsystem.Brutal
import com.tsf.music.core.designsystem.MonoText
import com.tsf.music.core.designsystem.OutlineText
import com.tsf.music.core.designsystem.PulseColors
import com.tsf.music.core.designsystem.PulseDot
import com.tsf.music.core.designsystem.PulseFonts
import com.tsf.music.core.designsystem.PulseTypeStyles
import com.tsf.music.core.model.Track
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * MINDBEAT Wire (F23) — PULSE dispatch desk.
 *
 * Real screen ported from `src/screens/MindbeatWireScreen.tsx`: hero +
 * live pulse dot + ON DEVICE · NEVER UPLOADED, vibe input + idea chips,
 * exact 5-stage pipeline, dispatch card (76dp artwork, GENERATED ON
 * DEVICE, SHUFFLE/SAVE), concert import, canned mood journeys with the
 * kill switch checked fresh at press, and the Your Sound audit box.
 *
 * `AIScreen` (F9) delegates to this exact composable with `onBack` set,
 * so the legacy deep-link and the Wire tab share one implementation.
 */
@Composable
fun MindbeatWireScreen(
    state: WireUiState,
    onRun: (String) -> Unit = {},
    onSave: () -> Unit = {},
    onPlayAll: (shuffle: Boolean) -> Unit = {},
    onPlayTrack: (Int) -> Unit = {},
    onJoinConcert: (String, Boolean) -> Unit = { _, _ -> },
    onMoodJourney: (MoodJourneySpec) -> Unit = {},
    onOpenStats: () -> Unit = {},
    onToast: (String) -> Unit = {},
    journeyHost: WireJourneyHost? = null,
    onBack: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    AiScreenSurface(modifier = modifier) {
        var prompt by rememberSaveable { mutableStateOf("") }
        var concertCode by rememberSaveable { mutableStateOf("") }
        var concertBusy by remember { mutableStateOf(false) }
        var concertJob by remember { mutableStateOf<Job?>(null) }
        var localJourneyBusy by remember { mutableStateOf<String?>(null) }
        val journeyGuard = remember { AtomicBoolean(false) }
        val concertScope = rememberCoroutineScope()
        val journeyScope = rememberCoroutineScope()
        val currentOnJoinConcert = rememberUpdatedState(onJoinConcert)
        val currentJourneyHost = rememberUpdatedState(journeyHost)
        val currentOnMoodJourney = rememberUpdatedState(onMoodJourney)
        val currentOnToast = rememberUpdatedState(onToast)
        val activeJourneyBusy = state.journeyBusy ?: localJourneyBusy
        DisposableEffect(Unit) {
            onDispose { concertJob?.cancel() }
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(bottom = 120.dp),
        ) {
            if (onBack != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 18.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    AiBackButton(onBack = onBack, tag = "ai-back")
                }
            }

            // ── ai-hero ──
            Column(modifier = Modifier.padding(horizontal = 18.dp, vertical = 8.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    PulseDot(size = 8.dp)
                    MonoText(
                        text = WireSpec.KICKER,
                        size = 9.5.sp,
                        color = PulseColors.orangeDeep,
                        bold = true,
                        letterSpacing = 2.2.sp,
                    )
                }
                Text(
                    text = WireSpec.HERO_LINE_1,
                    modifier = Modifier.padding(top = 10.dp),
                    color = PulseColors.ink,
                    style = PulseTypeStyles.heroDisplay.copy(fontSize = 34.sp, lineHeight = 36.sp),
                )
                OutlineText(
                    text = WireSpec.HERO_OUTLINE,
                    outline = 1.5.dp,
                    strokeColor = PulseColors.ink,
                    style = PulseTypeStyles.heroDisplay.copy(fontSize = 34.sp, lineHeight = 36.sp),
                )
                MonoText(
                    text = WireSpec.HERO_BODY,
                    modifier = Modifier.padding(top = 10.dp),
                    size = 11.sp,
                    color = PulseColors.ink60,
                    letterSpacing = 0.3.sp,
                )
            }

            // ── input row ──
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 18.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                AiTextField(
                    value = prompt,
                    onValueChange = { prompt = it },
                    placeholder = WireSpec.INPUT_PLACEHOLDER,
                    modifier = Modifier.weight(1f),
                    testTag = "wire-vibe-input",
                    enabled = !state.busy,
                )
                Brutal(
                    onClick = {
                        val text = prompt.trim()
                        if (text.isEmpty()) onToast(WireSpec.EMPTY_PROMPT_TOAST) else onRun(text)
                    },
                    enabled = !state.busy,
                    shadow = 3.dp,
                    onInk = true,
                    haptic = true,
                    modifier = Modifier.testTag("wire-send"),
                ) {
                    Box(
                        modifier = Modifier
                            .border(2.dp, PulseColors.ink)
                            .background(PulseColors.ink)
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        MonoText(text = "→", size = 14.sp, color = PulseColors.acid, bold = true)
                    }
                }
            }

            // ── idea chips ──
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 18.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                WireSpec.PROMPT_IDEAS.take(5).forEach { idea ->
                    Brutal(
                        onClick = {
                            prompt = idea
                            onRun(idea)
                        },
                        enabled = !state.busy,
                        shadow = 2.dp,
                        haptic = true,
                        modifier = Modifier.testTag("wire-idea-${WireSpec.PROMPT_IDEAS.indexOf(idea)}"),
                    ) {
                        Box(
                            modifier = Modifier
                                .border(1.5.dp, PulseColors.ink)
                                .background(PulseColors.paper)
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                        ) {
                            MonoText(
                                text = idea,
                                size = 10.sp,
                                color = PulseColors.ink,
                                bold = true,
                                letterSpacing = 0.4.sp,
                            )
                        }
                    }
                }
            }

            // ── pipeline (ink panel) ──
            if (state.busy) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 18.dp, vertical = 10.dp)
                        .background(PulseColors.ink)
                        .padding(14.dp)
                        .testTag("wire-pipeline"),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    WireSpec.STAGES.forEachIndexed { index, label ->
                        val done = WireSpec.stageDone(state.stage, index)
                        val active = WireSpec.stageActive(state.stage, index)
                        // F4 — the active stage's acid highlight eases in over
                        // the 540 ms design beat (5 stages × 540ms pipeline).
                        val stageHighlight by animateColorAsState(
                            targetValue = if (active) PulseColors.acid else PulseColors.onInk40,
                            animationSpec = tween(
                                durationMillis = if (active) WireSpec.STAGE_HIGHLIGHT_MS else 0,
                                easing = LinearEasing,
                            ),
                            label = "wireStageHighlight$index",
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            MonoText(
                                text = label,
                                size = 10.5.sp,
                                color = when {
                                    active -> stageHighlight
                                    done -> PulseColors.onInk
                                    else -> PulseColors.onInk40
                                },
                                bold = true,
                                letterSpacing = 1.sp,
                            )
                            MonoText(
                                text = (if (done) "✓ " else "") + String.format("%02d", index + 1),
                                size = 9.sp,
                                color = if (active) PulseColors.orange else PulseColors.onInk40,
                                bold = true,
                            )
                        }
                    }
                }
            }

            // ── result dispatch card ──
            val result = state.result
            if (result != null && !state.busy) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 18.dp, vertical = 10.dp)
                        .testTag("wire-dispatch"),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    AiCard(modifier = Modifier.testTag("wire-dispatch-card")) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            AiArtworkSlot(
                                label = result.tracks.firstOrNull()?.title ?: result.name,
                                size = 76.dp,
                                testTag = "wire-artwork",
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                MonoText(
                                    text = WireSpec.DISPATCH_KICKER,
                                    size = 8.5.sp,
                                    color = PulseColors.orange,
                                    bold = true,
                                    letterSpacing = 1.6.sp,
                                )
                                Text(
                                    text = result.name.uppercase(Locale.ROOT),
                                    modifier = Modifier.padding(top = 4.dp),
                                    color = PulseColors.ink,
                                    style = PulseTypeStyles.heroDisplay.copy(fontSize = 19.sp, lineHeight = 20.sp),
                                    maxLines = 2,
                                )
                                MonoText(
                                    text = WireSpec.dispatchTracksLabel(result.tracks.size, result.totalTarget),
                                    modifier = Modifier.padding(top = 4.dp),
                                    size = 9.5.sp,
                                    color = PulseColors.ink40,
                                )
                            }
                            Brutal(
                                onClick = { onPlayAll(false) },
                                modifier = Modifier.testTag("wire-play"),
                                shadow = 3.dp,
                                onInk = true,
                                haptic = true,
                            ) {
                                Box(
                                    modifier = Modifier
                                        .border(2.dp, PulseColors.ink)
                                        .background(PulseColors.ink)
                                        .padding(horizontal = 12.dp, vertical = 10.dp),
                                ) {
                                    MonoText(text = "▶", size = 12.sp, color = PulseColors.acid, bold = true)
                                }
                            }
                        }
                        if (result.description.isNotBlank()) {
                            MonoText(
                                text = result.description,
                                modifier = Modifier.padding(top = 10.dp),
                                size = 10.5.sp,
                                color = PulseColors.ink60,
                                letterSpacing = 0.3.sp,
                            )
                        }
                        Row(
                            modifier = Modifier.padding(top = 12.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            AiButton(
                                text = WireSpec.SHUFFLE_LABEL,
                                onClick = { onPlayAll(true) },
                                modifier = Modifier.testTag("wire-shuffle"),
                                shadow = 2.dp,
                            )
                            AiButton(
                                text = WireSpec.SAVE_LABEL,
                                onClick = onSave,
                                modifier = Modifier.testTag("wire-save"),
                                shadow = 2.dp,
                            )
                        }
                    }
                    result.tracks.forEachIndexed { index, track ->
                        WireTrackRow(track = track, index = index, onClick = { onPlayTrack(index) })
                    }
                }
            }

            // ── concert import card ──
            AiCard(
                modifier = Modifier
                    .padding(horizontal = 18.dp, vertical = 8.dp)
                    .testTag("concert-import-card"),
            ) {
                MonoText(
                    text = WireSpec.CONCERT_TITLE,
                    size = 10.sp,
                    color = PulseColors.ink,
                    bold = true,
                    letterSpacing = 2.sp,
                )
                AiTextField(
                    value = concertCode,
                    onValueChange = { concertCode = it },
                    placeholder = WireSpec.CONCERT_INPUT_PLACEHOLDER,
                    modifier = Modifier.padding(top = 10.dp),
                    testTag = "concert-import-input",
                    enabled = !concertBusy,
                    singleLine = false,
                    minHeight = 52.dp,
                )
                Row(
                    modifier = Modifier.padding(top = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    AiButton(
                        text = if (concertBusy) WireSpec.CONCERT_BUSY else WireSpec.CONCERT_JOIN_LABEL,
                        onClick = {
                            val code = concertCode.trim()
                            if (code.isEmpty() || concertBusy) return@AiButton
                            concertBusy = true
                            val payload = decodeConcert(code)
                            if (payload == null) {
                                onToast(WireSpec.CONCERT_PARSE_FAILED)
                                concertBusy = false
                                return@AiButton
                            }
                            val plan = concertStartPlan(payload, System.currentTimeMillis())
                            if (plan.delayMs > ConcertSpec.JOIN_SCHEDULE_THRESHOLD_MS) {
                                onToast(WireSpec.concertStartsInMessage(plan.delayMs))
                                concertCode = ""
                                concertJob?.cancel()
                                concertJob = concertScope.launch {
                                    delay(plan.delayMs)
                                    currentOnJoinConcert.value(code, plan.late)
                                }
                            } else {
                                concertJob?.cancel()
                                currentOnJoinConcert.value(code, plan.late)
                                concertCode = ""
                            }
                            concertBusy = false
                        },
                        testTag = "concert-import-btn",
                        enabled = concertCode.trim().isNotEmpty() && !concertBusy,
                        shadow = 2.dp,
                    )
                }
                MonoText(
                    text = WireSpec.CONCERT_FOOT,
                    modifier = Modifier.padding(top = 10.dp),
                    size = 8.sp,
                    color = PulseColors.ink40,
                    letterSpacing = 0.6.sp,
                )
            }

            // ── mood journey card ──
            AiCard(
                modifier = Modifier
                    .padding(horizontal = 18.dp, vertical = 8.dp)
                    .testTag("mood-journey-card"),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    MonoText(
                        text = WireSpec.MOOD_JOURNEY_TITLE,
                        size = 10.sp,
                        color = PulseColors.ink,
                        bold = true,
                        letterSpacing = 2.sp,
                    )
                    MonoText(
                        text = WireSpec.MOOD_JOURNEY_SUB,
                        size = 9.sp,
                        color = PulseColors.ink40,
                        letterSpacing = 1.sp,
                    )
                }
                WireSpec.MOOD_JOURNEYS.forEach { journey ->
                    val busy = activeJourneyBusy == journey.label
                    val rowModifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 10.dp)
                        .border(1.5.dp, PulseColors.ink)
                        .background(PulseColors.paper)
                        .clickable(enabled = activeJourneyBusy == null) {
                            val host = currentJourneyHost.value
                            if (host == null) {
                                if (state.recsOff) {
                                    onToast(WireSpec.MOOD_JOURNEY_BRAIN_OFF)
                                } else {
                                    onMoodJourney(journey)
                                }
                            } else if (journeyGuard.compareAndSet(false, true)) {
                                localJourneyBusy = journey.label
                                journeyScope.launch {
                                    try {
                                        val outcome = resolveMoodJourneyOutcome(journey, host)
                                        currentOnToast.value(moodJourneyToast(outcome))
                                    } finally {
                                        localJourneyBusy = null
                                        journeyGuard.set(false)
                                    }
                                }
                            }
                        }
                        .padding(horizontal = 12.dp, vertical = 10.dp)
                        .testTag(WireSpec.journeyTestTag(journey.label))
                        .semantics {
                            contentDescription = journey.label
                            role = Role.Button
                        }
                    Row(
                        modifier = rowModifier,
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        MonoText(
                            text = if (busy) WireSpec.MOOD_JOURNEY_BUSY else journey.label,
                            size = 9.5.sp,
                            color = PulseColors.ink,
                            bold = true,
                            letterSpacing = 1.6.sp,
                        )
                        MonoText(
                            text = if (busy) "…" else "▶",
                            size = 10.sp,
                            color = PulseColors.ink40,
                            bold = true,
                        )
                    }
                }
                MonoText(
                    text = WireSpec.MOOD_JOURNEY_FOOT,
                    modifier = Modifier.padding(top = 8.dp),
                    size = 8.sp,
                    color = PulseColors.ink40,
                    letterSpacing = 0.6.sp,
                )
            }

            // ── Your Sound audit box ──
            val sound = state.sound
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 18.dp, vertical = 8.dp)
                    .border(2.dp, PulseColors.ink)
                    .background(PulseColors.paper)
                    .clickable { onOpenStats() }
                    .padding(14.dp)
                    .testTag("your-sound")
                    .semantics {
                        contentDescription = "Your Sound — open The Audit"
                        role = Role.Button
                    },
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    MonoText(
                        text = WireSpec.YOUR_SOUND_TITLE,
                        size = 10.sp,
                        color = PulseColors.ink,
                        bold = true,
                        letterSpacing = 2.sp,
                    )
                    MonoText(
                        text = if ((sound?.streams ?: 0) > 0) {
                            "${sound!!.streams} STREAMS"
                        } else {
                            WireSpec.YOUR_SOUND_WARMING
                        },
                        size = 10.sp,
                        color = PulseColors.ink,
                        bold = true,
                        letterSpacing = 2.sp,
                    )
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 12.dp),
                ) {
                    SoundCell(
                        value = if (sound != null) WireSpec.fmtMinutes(sound.minutes) else "0",
                        label = WireSpec.YOUR_SOUND_MINUTES,
                        modifier = Modifier.weight(1f),
                    )
                    SoundCell(
                        value = sound?.streakDays?.let { "${it}D" } ?: "0D",
                        label = WireSpec.YOUR_SOUND_STREAK,
                        modifier = Modifier.weight(1f),
                    )
                    SoundCell(
                        value = sound?.skipRate?.let { "${Math.round(it)}%" } ?: "0%",
                        label = WireSpec.YOUR_SOUND_SKIP_RATE,
                        modifier = Modifier.weight(1f),
                    )
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = sound?.topArtist ?: WireSpec.YOUR_SOUND_ARTIST_FALLBACK,
                            color = PulseColors.ink,
                            style = PulseTypeStyles.body.copy(fontWeight = FontWeight.W600),
                            maxLines = 1,
                        )
                        MonoText(
                            text = if ((sound?.topArtistPlays ?: 0) > 0) {
                                "${sound!!.topArtistPlays} ${WireSpec.YOUR_SOUND_FULL_AUDIT}"
                            } else {
                                WireSpec.YOUR_SOUND_WARMING_LONG
                            },
                            modifier = Modifier.padding(top = 2.dp),
                            size = 9.5.sp,
                        )
                    }
                    MonoText(text = "›", size = 16.sp, color = PulseColors.ink40, bold = true)
                }
            }
        }
    }
}

@Composable
private fun SoundCell(value: String, label: String, modifier: Modifier = Modifier) {
    Column(modifier = modifier) {
        Text(
            text = value,
            color = PulseColors.ink,
            style = PulseTypeStyles.headline,
        )
        MonoText(
            text = label,
            modifier = Modifier.padding(top = 4.dp),
            size = 8.5.sp,
            color = PulseColors.ink40,
            bold = true,
            letterSpacing = 1.4.sp,
        )
    }
}

@Composable
private fun WireTrackRow(track: Track, index: Int, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .border(1.5.dp, PulseColors.ink)
            .background(PulseColors.paper)
            .clickable { onClick() }
            .padding(10.dp)
            .testTag("wire-track-$index"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        MonoText(
            text = String.format("%02d", index + 1),
            size = 10.sp,
            color = PulseColors.ink40,
            bold = true,
        )
        AiArtworkSlot(label = track.title, size = 40.dp)
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = track.title.uppercase(),
                color = PulseColors.ink,
                style = PulseTypeStyles.body.copy(fontWeight = FontWeight.W600),
                maxLines = 1,
            )
            MonoText(
                text = track.artist,
                modifier = Modifier.padding(top = 2.dp),
                size = 9.sp,
                maxLines = 1,
            )
        }
    }
}
