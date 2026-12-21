package com.tsf.music.feature.ai

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tsf.music.core.designsystem.Brutal
import com.tsf.music.core.designsystem.MonoText
import com.tsf.music.core.designsystem.OutlineText
import com.tsf.music.core.designsystem.PulseColors
import com.tsf.music.core.designsystem.PulseFonts
import com.tsf.music.core.designsystem.PulseTypeStyles
import com.tsf.music.core.designsystem.hardShadow
import kotlinx.coroutines.launch
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Stats — "The Audit" (F21).
 *
 * Ported from `src/screens/StatsScreen.tsx`: tri-state Monthly Rewind
 * (unavailable ≠ empty ≠ summary), 30-day window + 30-second rule audit
 * box, streak/skip-rate/sessions line, six-axis taste radar with honest
 * cold/unavailable captions, session memory, Time Machine + decade radio
 * trigger, Taste DNA entry, top artists with trophy #1, 24-bar listening
 * clock (late-night bars orange) and top songs.
 */
@Composable
fun StatsScreen(
    state: StatsUiState,
    onBack: () -> Unit,
    onOpenTaste: () -> Unit = {},
    onShareRewind: (String) -> Unit = {},
    onShareRadar: (String) -> Unit = {},
    onResumeSession: (String) -> Unit = {},
    onDecadeRadio: (Int) -> Unit = {},
    onPlayTrack: (Int) -> Unit = {},
    onToast: (String) -> Unit = {},
    playbackHost: StatsPlaybackHost? = null,
    modifier: Modifier = Modifier,
) {
    AiScreenSurface(modifier = modifier) {
        var localResumeBusyId by remember { mutableStateOf<String?>(null) }
        var localDecadeBusy by remember { mutableStateOf(false) }
        val resumeGuard = remember { AtomicBoolean(false) }
        val decadeGuard = remember { AtomicBoolean(false) }
        val scope = rememberCoroutineScope()
        val currentPlaybackHost = rememberUpdatedState(playbackHost)
        val currentOnToast = rememberUpdatedState(onToast)
        val activeResumeBusyId = state.resumeBusyId ?: localResumeBusyId
        val activeDecadeBusy = state.decadeBusy || localDecadeBusy
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            AiBackButton(onBack = onBack, tag = "stats-back")
            MonoText(
                text = StatsSpec.WINDOW_LABEL,
                size = 9.5.sp,
                color = PulseColors.ink60,
                bold = true,
                letterSpacing = 2.sp,
            )
            // TS `styles.chevBtn`: a 38×38 bordered brutal square with the
            // fingerprint entry into Taste DNA (the native label is DNA).
            Brutal(
                onClick = onOpenTaste,
                modifier = Modifier.testTag("stats-taste-btn"),
                shadow = 0.dp,
                pressOffset = 1.dp,
                haptic = true,
            ) {
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .border(2.dp, PulseColors.ink)
                        .background(PulseColors.paper)
                        .semantics { contentDescription = StatsSpec.DNA_ENTRY_TITLE },
                    contentAlignment = Alignment.Center,
                ) {
                    MonoText(
                        text = "DNA",
                        size = 9.sp,
                        color = PulseColors.ink,
                        bold = true,
                        letterSpacing = 1.sp,
                    )
                }
            }
        }

        if (state.loading) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .testTag("stats-loading"),
                contentAlignment = Alignment.Center,
            ) {
                MonoText(
                    text = StatsSpec.LOADING,
                    size = 10.5.sp,
                    color = PulseColors.ink60,
                    bold = true,
                    letterSpacing = 2.sp,
                )
            }
            return@AiScreenSurface
        }

        val stats = state.stats
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 18.dp)
                .padding(bottom = 140.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // ── masthead ──
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 8.dp, bottom = 16.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .background(PulseColors.orange),
                    )
                    MonoText(
                        text = StatsSpec.MASTHEAD,
                        size = 9.5.sp,
                        color = PulseColors.ink60,
                        bold = true,
                        letterSpacing = 1.8.sp,
                    )
                }
                OutlineText(
                    text = StatsSpec.MAST_TITLE,
                    modifier = Modifier.padding(top = 8.dp),
                    outline = 1.4.dp,
                    strokeColor = PulseColors.ink,
                    style = PulseTypeStyles.heroDisplay.copy(
                        fontSize = 32.sp,
                        lineHeight = 34.sp,
                        letterSpacing = (-0.2).sp,
                    ),
                )
            }

            // ── Monthly Rewind tri-state ──
            when (val rewind = state.rewind) {
                RewindUiState.Loading -> Unit
                RewindUiState.Empty -> RewindEmptyCard()
                RewindUiState.Unavailable -> RewindUnavailableCard()
                is RewindUiState.Summary -> RewindCards(
                    summary = rewind.summary,
                    onShare = { onShareRewind(StatsSpec.rewindShareText(rewind.summary)) },
                )
            }

            // ── audit box ──
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("stats-audit-box"),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .hardShadow(offset = 5.dp, color = PulseColors.ink)
                        .border(2.dp, PulseColors.ink)
                        .background(PulseColors.paper),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(PulseColors.acid)
                            .padding(horizontal = 16.dp, vertical = 12.dp)
                            .testTag("stats-audit-head"),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        MonoText(
                            text = StatsSpec.AUDIT_WINDOW,
                            size = 10.sp,
                            color = PulseColors.ink,
                            bold = true,
                            letterSpacing = 2.sp,
                        )
                        MonoText(
                            text = StatsSpec.AUDIT_RULE,
                            size = 10.sp,
                            color = PulseColors.ink,
                            bold = true,
                            letterSpacing = 2.sp,
                        )
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(2.dp)
                            .background(PulseColors.ink),
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(IntrinsicSize.Min),
                    ) {
                        AuditCell(
                            value = StatsSpec.fmtMinutes(stats.minutesEstimate),
                            label = StatsSpec.AUDIT_MINUTES,
                            modifier = Modifier.weight(1f),
                        )
                        Box(
                            modifier = Modifier
                                .fillMaxHeight()
                                .width(1.dp)
                                .background(PulseColors.ink16),
                        )
                        AuditCell(
                            value = stats.totalPlays.toString(),
                            label = StatsSpec.AUDIT_STREAMS,
                            modifier = Modifier.weight(1f),
                        )
                        Box(
                            modifier = Modifier
                                .fillMaxHeight()
                                .width(1.dp)
                                .background(PulseColors.ink16),
                        )
                        AuditCell(
                            value = stats.distinctTracks.toString(),
                            label = StatsSpec.AUDIT_SONGS,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    if (state.streakDays != null && state.streakDays > 0) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(2.dp)
                                .background(PulseColors.ink),
                        )
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 12.dp)
                                .testTag("stats-streak-line"),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            MonoText(text = "▲", size = 11.sp, color = PulseColors.orange, bold = true)
                            MonoText(
                                text = StatsSpec.streakLine(
                                    streakDays = state.streakDays,
                                    skipRate = state.skipRate,
                                    sessions = state.sessionCount,
                                ),
                                size = 9.5.sp,
                                color = PulseColors.ink60,
                                bold = true,
                                letterSpacing = 0.6.sp,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }

            // ── Taste Radar ──
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .border(2.dp, PulseColors.ink)
                    .background(PulseColors.paper)
                    .padding(14.dp)
                    .testTag("stats-radar-card"),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    MonoText(
                        text = StatsSpec.RADAR_TITLE,
                        size = 10.sp,
                        color = PulseColors.ink,
                        bold = true,
                        letterSpacing = 2.sp,
                    )
                    val radar = state.radar
                    if (radar != null && !radar.isEmpty()) {
                        MonoText(
                            text = if (state.radarSharing) StatsSpec.RADAR_SHARING else StatsSpec.RADAR_SHARE,
                            modifier = Modifier
                                .clickable(enabled = !state.radarSharing) {
                                    if (!state.radarSharing) onShareRadar(radar.shareText())
                                }
                                .testTag("radar-share")
                                .semantics {
                                    contentDescription = "Share taste radar"
                                    role = Role.Button
                                },
                            size = 9.sp,
                            color = PulseColors.ink60,
                            bold = true,
                            letterSpacing = 1.6.sp,
                        )
                    }
                }
                val radar = state.radar
                if (radar != null && !radar.isEmpty()) {
                    RadarChart(
                        axes = radar,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 10.dp)
                            .testTag("taste-radar"),
                    )
                    Text(
                        text = String.format(Locale.US, StatsSpec.RADAR_FOOT_FMT, stats.totalPlays),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 8.dp),
                        color = PulseColors.ink40,
                        textAlign = TextAlign.Center,
                        style = TextStyle(
                            fontFamily = PulseFonts.spaceMono,
                            fontWeight = FontWeight.W400,
                            fontSize = 8.5.sp,
                            letterSpacing = 1.sp,
                        ),
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 10.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = if (radar == null) StatsSpec.RADAR_EMPTY_UNAVAILABLE else StatsSpec.RADAR_EMPTY_COLD,
                            modifier = Modifier.padding(vertical = 12.dp),
                            color = PulseColors.ink60,
                            textAlign = TextAlign.Center,
                            style = TextStyle(
                                fontFamily = PulseFonts.spaceMono,
                                fontWeight = FontWeight.W400,
                                fontSize = 10.sp,
                                letterSpacing = 0.6.sp,
                            ),
                        )
                    }
                }
            }

            // ── session memory ──
            if (state.sessions.isNotEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(2.dp, PulseColors.ink)
                        .background(PulseColors.paper2)
                        .padding(14.dp)
                        .testTag("session-memory-card"),
                ) {
                    MonoText(
                        text = StatsSpec.SESSION_CARD_TITLE,
                        size = 10.sp,
                        color = PulseColors.ink,
                        bold = true,
                        letterSpacing = 2.sp,
                    )
                    state.sessions.take(StatsSpec.SESSION_MAX_SNAPSHOTS).forEach { session ->
                        val resuming = activeResumeBusyId == session.id
                        Row(
                            modifier = Modifier
                                .padding(top = 10.dp)
                                .border(2.dp, PulseColors.ink)
                                .clickable(enabled = activeResumeBusyId == null) {
                                    val host = currentPlaybackHost.value
                                    if (host == null) {
                                        onResumeSession(session.id)
                                    } else if (resumeGuard.compareAndSet(false, true)) {
                                        localResumeBusyId = session.id
                                        scope.launch {
                                            try {
                                                val outcome = resolveSessionResumeOutcome(session.id, host)
                                                currentOnToast.value(StatsSpec.sessionResumeToast(outcome))
                                            } finally {
                                                localResumeBusyId = null
                                                resumeGuard.set(false)
                                            }
                                        }
                                    }
                                }
                                .padding(horizontal = 10.dp, vertical = 6.dp)
                                .testTag("resume-session-${session.id}")
                                .semantics {
                                    contentDescription = "Resume session ${session.vibeLabel}"
                                    role = Role.Button
                                },
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(7.dp),
                        ) {
                            MonoText(text = "▶", size = 11.sp, color = PulseColors.ink, bold = true)
                            MonoText(
                                text = if (resuming) {
                                    StatsSpec.SESSION_RESUMING
                                } else {
                                    "${session.vibeLabel} · ${session.seedTrackIds.size} TRACKS · " +
                                        StatsSpec.shortDate(session.endedAt)
                                },
                                size = 9.sp,
                                color = PulseColors.ink,
                                bold = true,
                                letterSpacing = 1.2.sp,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }

            // ── Time Machine ──
            if (!state.timeMachineLoading) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(2.dp, PulseColors.ink)
                        .background(PulseColors.paper2)
                        .padding(14.dp)
                        .testTag("time-machine-card"),
                ) {
                    MonoText(
                        text = StatsSpec.TIME_MACHINE_TITLE,
                        size = 10.sp,
                        color = PulseColors.ink,
                        bold = true,
                        letterSpacing = 2.sp,
                    )
                    val tm = state.timeMachine
                    if (tm != null) {
                        val year = yearOf(tm.dayStartTs)
                        Text(
                            text = "$year · ${longDate(tm.dayStartTs)}".uppercase(Locale.ROOT),
                            modifier = Modifier.padding(top = 8.dp),
                            color = PulseColors.ink,
                            style = PulseTypeStyles.heroDisplay.copy(
                                fontSize = 17.sp,
                                lineHeight = 19.sp,
                                letterSpacing = 0.sp,
                            ),
                        )
                        MonoText(
                            text = "${StatsSpec.fmtMinutes(tm.minutes)} · ${tm.streams} " +
                                (if (tm.streams == 1) "STREAM" else "STREAMS"),
                            modifier = Modifier.padding(top = 4.dp),
                            size = 9.5.sp,
                            color = PulseColors.ink60,
                            letterSpacing = 0.6.sp,
                        )
                        tm.topTracks.take(3).forEach { track ->
                            MonoText(
                                text = "▸ ${track.title} — ${track.artist}",
                                modifier = Modifier.padding(top = 6.dp),
                                size = 10.sp,
                                color = PulseColors.ink,
                                maxLines = 1,
                            )
                        }
                        Row(
                            modifier = Modifier
                                .padding(top = 10.dp)
                                .border(2.dp, PulseColors.ink)
                                .clickable(enabled = !activeDecadeBusy) {
                                    val host = currentPlaybackHost.value
                                    if (host == null) {
                                        onDecadeRadio(year)
                                    } else if (decadeGuard.compareAndSet(false, true)) {
                                        localDecadeBusy = true
                                        scope.launch {
                                            try {
                                                val outcome = resolveDecadeRadioOutcome(year, host)
                                                currentOnToast.value(StatsSpec.decadeRadioToast(outcome))
                                            } finally {
                                                localDecadeBusy = false
                                                decadeGuard.set(false)
                                            }
                                        }
                                    }
                                }
                                .padding(horizontal = 10.dp, vertical = 6.dp)
                                .testTag("decade-radio-btn")
                                .semantics {
                                    contentDescription = "Play the sound of $year"
                                    role = Role.Button
                                },
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(7.dp),
                        ) {
                            MonoText(text = "◉", size = 11.sp, color = PulseColors.ink, bold = true)
                            MonoText(
                                text = if (activeDecadeBusy) StatsSpec.DECADE_BUSY else "PLAY THE SOUND OF $year",
                                size = 9.sp,
                                color = PulseColors.ink,
                                bold = true,
                                letterSpacing = 1.6.sp,
                            )
                        }
                    } else {
                        MonoText(
                            text = StatsSpec.TIME_MACHINE_EMPTY,
                            modifier = Modifier.padding(top = 8.dp),
                            size = 10.sp,
                            color = PulseColors.ink60,
                            letterSpacing = 0.6.sp,
                        )
                    }
                }
            }

            // ── Taste DNA entry ──
            Brutal(
                onClick = onOpenTaste,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("stats-dna-entry"),
                shadow = 3.dp,
                haptic = true,
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.5.dp, PulseColors.ink)
                        .background(PulseColors.paper)
                        .padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    MonoText(text = "DNA", size = 12.sp, color = PulseColors.orange, bold = true)
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = StatsSpec.DNA_ENTRY_TITLE.uppercase(Locale.ROOT),
                            color = PulseColors.ink,
                            style = TextStyle(
                                fontFamily = PulseFonts.archivo,
                                fontWeight = FontWeight.Bold,
                                fontSize = 13.5.sp,
                                letterSpacing = 0.3.sp,
                            ),
                        )
                        MonoText(
                            text = StatsSpec.DNA_ENTRY_SUB,
                            modifier = Modifier.padding(top = 2.dp),
                            size = 9.sp,
                            maxLines = 1,
                        )
                    }
                    MonoText(text = "›", size = 16.sp, color = PulseColors.ink40, bold = true)
                }
            }

            // ── top artists ──
            AiSectionLabel(text = StatsSpec.TOP_ARTISTS)
            if (stats.topArtists.isEmpty()) {
                MonoText(text = StatsSpec.TOP_EMPTY, size = 10.sp, color = PulseColors.ink60)
            } else {
                Column(modifier = Modifier.fillMaxWidth()) {
                    stats.topArtists.forEachIndexed { index, artist ->
                        Column(modifier = Modifier.fillMaxWidth()) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 9.dp)
                                    .testTag("top-artist-$index"),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                MonoText(
                                    text = String.format(Locale.US, "%02d", index + 1),
                                    modifier = Modifier.width(24.dp),
                                    size = 10.sp,
                                    color = PulseColors.ink40,
                                    bold = true,
                                )
                                AiArtworkSlot(label = artist.artist, size = 44.dp)
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = artist.artist.uppercase(),
                                        color = PulseColors.ink,
                                        style = TextStyle(
                                            fontFamily = PulseFonts.archivo,
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 13.sp,
                                            letterSpacing = 0.2.sp,
                                        ),
                                        maxLines = 1,
                                    )
                                    MonoText(
                                        text = "${artist.plays} ${if (artist.plays == 1) "STREAM" else "STREAMS"}",
                                        modifier = Modifier.padding(top = 2.dp),
                                        size = 9.sp,
                                    )
                                }
                                if (index == 0) {
                                    MonoText(
                                        text = "★",
                                        modifier = Modifier.semantics { contentDescription = "TROPHY #1" },
                                        size = 16.sp,
                                        color = PulseColors.orange,
                                        bold = true,
                                    )
                                }
                            }
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(1.dp)
                                    .background(PulseColors.ink16),
                            )
                        }
                    }
                }
            }

            // ── listening clock ──
            if (state.byHour.isNotEmpty() && state.byHour.any { it > 0 }) {
                ListeningClock(byHour = state.byHour)
            }

            // ── top songs ──
            if (stats.topTracks.isNotEmpty()) {
                AiSectionLabel(text = StatsSpec.TOP_SONGS)
                Column(modifier = Modifier.fillMaxWidth()) {
                    stats.topTracks.forEachIndexed { index, entry ->
                        Column(modifier = Modifier.fillMaxWidth()) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { onPlayTrack(index) }
                                    .padding(vertical = 9.dp)
                                    .testTag("top-track-$index"),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                MonoText(
                                    text = String.format(Locale.US, "%02d", index + 1),
                                    modifier = Modifier.width(24.dp),
                                    size = 10.sp,
                                    color = PulseColors.ink40,
                                    bold = true,
                                )
                                AiArtworkSlot(label = entry.track.title, size = 44.dp)
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = entry.track.title.uppercase(),
                                        color = PulseColors.ink,
                                        style = TextStyle(
                                            fontFamily = PulseFonts.archivo,
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 13.sp,
                                            letterSpacing = 0.2.sp,
                                        ),
                                        maxLines = 1,
                                    )
                                    MonoText(
                                        text = "${entry.track.artist.uppercase()} · ${entry.count} " +
                                            (if (entry.count == 1) "STREAM" else "STREAMS"),
                                        modifier = Modifier.padding(top = 2.dp),
                                        size = 9.sp,
                                        maxLines = 1,
                                    )
                                }
                            }
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(1.dp)
                                    .background(PulseColors.ink16),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AuditCell(value: String, label: String, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.padding(vertical = 15.dp, horizontal = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = value,
            color = PulseColors.ink,
            style = PulseTypeStyles.heroDisplay.copy(
                fontSize = 20.sp,
                lineHeight = 22.sp,
                letterSpacing = 0.sp,
            ),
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
private fun RewindSectionLabel(text: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 14.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        MonoText(
            text = text,
            size = 9.5.sp,
            color = PulseColors.ink60,
            bold = true,
            letterSpacing = 2.2.sp,
        )
        Box(
            modifier = Modifier
                .weight(1f)
                .height(1.dp)
                .background(PulseColors.ink16),
        )
    }
}

@Composable
private fun RewindCards(summary: RewindSummaryUi, onShare: () -> Unit) {
    val cards = StatsSpec.rewindCards(summary)
    Column(modifier = Modifier.fillMaxWidth()) {
        RewindSectionLabel(StatsSpec.REWIND_HEADER)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .testTag("rewind-cards"),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            cards.forEachIndexed { index, card ->
                Column(
                    modifier = Modifier
                        .width(260.dp)
                        .testTag("rewind-card-$index"),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(320.dp)
                            .hardShadow(offset = 6.dp, color = PulseColors.ink)
                            .border(2.dp, PulseColors.ink)
                            .background(PulseColors.paper2)
                            .testTag("rewind-card-surface-$index")
                            .padding(18.dp),
                    ) {
                        Column(
                            modifier = Modifier.align(Alignment.CenterStart),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            MonoText(
                                text = card.kicker,
                                size = 8.5.sp,
                                color = PulseColors.orange,
                                bold = true,
                                letterSpacing = 2.sp,
                            )
                            Text(
                                text = card.title.uppercase(Locale.ROOT),
                                modifier = Modifier.padding(top = 6.dp),
                                color = PulseColors.ink,
                                style = PulseTypeStyles.heroDisplay.copy(
                                    fontSize = 26.sp,
                                    lineHeight = 28.sp,
                                    letterSpacing = (-0.2).sp,
                                ),
                                maxLines = 3,
                            )
                            MonoText(
                                text = card.sub.uppercase(Locale.ROOT),
                                modifier = Modifier.padding(top = 8.dp),
                                size = 9.5.sp,
                                color = PulseColors.ink60,
                                letterSpacing = 0.6.sp,
                                maxLines = 2,
                            )
                        }
                        MonoText(
                            text = "TSF REWIND",
                            modifier = Modifier
                                .align(Alignment.BottomStart)
                                .offset(y = 4.dp),
                            size = 8.sp,
                            color = PulseColors.ink40,
                            bold = true,
                            letterSpacing = 1.6.sp,
                        )
                    }
                    Brutal(
                        onClick = onShare,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 10.dp)
                            .testTag("rewind-share-$index"),
                        shadow = 0.dp,
                        pressOffset = 1.dp,
                        haptic = true,
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .border(2.dp, PulseColors.ink)
                                .background(PulseColors.acid)
                                .padding(vertical = 8.dp),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            MonoText(text = "↗", size = 11.sp, color = PulseColors.ink, bold = true)
                            MonoText(
                                text = "SHARE",
                                modifier = Modifier.padding(start = 6.dp),
                                size = 8.5.sp,
                                color = PulseColors.ink,
                                bold = true,
                                letterSpacing = 1.4.sp,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RewindEmptyCard() {
    Column(modifier = Modifier.fillMaxWidth()) {
        RewindSectionLabel(StatsSpec.REWIND_EMPTY_HEADER)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(320.dp)
                .hardShadow(offset = 6.dp, color = PulseColors.ink)
                .border(2.dp, PulseColors.ink)
                .background(PulseColors.paper2)
                .testTag("rewind-empty")
                .padding(18.dp),
        ) {
            Column(
                modifier = Modifier.align(Alignment.CenterStart),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                MonoText(
                    text = StatsSpec.REWIND_KICKER,
                    size = 8.5.sp,
                    color = PulseColors.orange,
                    bold = true,
                    letterSpacing = 2.sp,
                )
                Text(
                    text = StatsSpec.REWIND_EMPTY_TITLE,
                    modifier = Modifier.padding(top = 6.dp),
                    color = PulseColors.ink,
                    style = PulseTypeStyles.heroDisplay.copy(
                        fontSize = 20.sp,
                        lineHeight = 22.sp,
                        letterSpacing = 0.sp,
                    ),
                )
                MonoText(
                    text = StatsSpec.REWIND_EMPTY_SUB,
                    modifier = Modifier.padding(top = 8.dp),
                    size = 9.5.sp,
                    color = PulseColors.ink60,
                    letterSpacing = 0.6.sp,
                )
            }
        }
    }
}

@Composable
private fun RewindUnavailableCard() {
    Column(modifier = Modifier.fillMaxWidth()) {
        RewindSectionLabel(StatsSpec.REWIND_EMPTY_HEADER)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(320.dp)
                .hardShadow(offset = 6.dp, color = PulseColors.ink)
                .border(2.dp, PulseColors.ink)
                .background(PulseColors.paper2)
                .testTag("rewind-unavailable")
                .padding(18.dp),
        ) {
            Column(
                modifier = Modifier.align(Alignment.CenterStart),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                MonoText(
                    text = StatsSpec.REWIND_KICKER,
                    size = 8.5.sp,
                    color = PulseColors.orange,
                    bold = true,
                    letterSpacing = 2.sp,
                )
                Text(
                    text = StatsSpec.REWIND_UNAVAILABLE_TITLE,
                    modifier = Modifier.padding(top = 6.dp),
                    color = PulseColors.ink,
                    style = PulseTypeStyles.heroDisplay.copy(
                        fontSize = 20.sp,
                        lineHeight = 22.sp,
                        letterSpacing = 0.sp,
                    ),
                )
                MonoText(
                    text = StatsSpec.REWIND_UNAVAILABLE_SUB,
                    modifier = Modifier.padding(top = 8.dp),
                    size = 9.5.sp,
                    color = PulseColors.ink60,
                    letterSpacing = 0.6.sp,
                )
            }
        }
    }
}

@Composable
private fun RadarChart(axes: RadarAxesUi, modifier: Modifier = Modifier) {
    val geometry = remember(axes) { RadarSpec.geometry(axes) }
    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        Box(modifier = Modifier.size(RadarSpec.CHART_SIZE.dp)) {
            Canvas(modifier = Modifier.matchParentSize()) {
                val unit = 1.dp.toPx()
                fun offsetOf(point: RadarPointUi): Offset =
                    Offset(point.x.toFloat() * unit, point.y.toFloat() * unit)
                val center = offsetOf(geometry.center)
                geometry.frame.forEach { vertex ->
                    drawLine(
                        color = PulseColors.ink16,
                        start = center,
                        end = offsetOf(vertex),
                        strokeWidth = 1.dp.toPx(),
                        cap = StrokeCap.Butt,
                    )
                }
                for (i in 0 until 6) {
                    val j = (i + 1) % 6
                    drawLine(
                        color = PulseColors.ink,
                        start = offsetOf(geometry.frame[i]),
                        end = offsetOf(geometry.frame[j]),
                        strokeWidth = 2.dp.toPx(),
                        cap = StrokeCap.Butt,
                    )
                    drawLine(
                        color = PulseColors.orange,
                        start = offsetOf(geometry.data[i]),
                        end = offsetOf(geometry.data[j]),
                        strokeWidth = 2.5.dp.toPx(),
                        cap = StrokeCap.Butt,
                    )
                }
                val dotRadius = 3.5.dp.toPx()
                val dotBorder = 1.5.dp.toPx()
                geometry.data.forEach { point ->
                    val centerOfDot = offsetOf(point)
                    drawCircle(color = PulseColors.orange, radius = dotRadius, center = centerOfDot)
                    drawCircle(
                        color = PulseColors.ink,
                        radius = dotRadius - dotBorder / 2f,
                        center = centerOfDot,
                        style = Stroke(width = dotBorder),
                    )
                }
            }
            RadarSpec.AXIS_LABELS.forEachIndexed { index, label ->
                val (left, top) = RadarSpec.labelPosition(geometry.frame[index])
                Text(
                    text = label,
                    modifier = Modifier
                        .offset(x = left.toFloat().dp, y = top.toFloat().dp)
                        .width(40.dp)
                        .testTag("radar-axis-$label"),
                    color = PulseColors.ink60,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    style = TextStyle(
                        fontFamily = PulseFonts.spaceMono,
                        fontWeight = FontWeight.Bold,
                        fontSize = 8.sp,
                        letterSpacing = 1.sp,
                    ),
                )
            }
        }
    }
}

@Composable
private fun ListeningClock(byHour: List<Int>) {
    val bars = StatsSpec.clockBars(byHour)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .border(1.5.dp, PulseColors.ink)
            .background(PulseColors.paper)
            .padding(16.dp)
            .testTag("listening-clock"),
    ) {
        Text(
            text = StatsSpec.CLOCK_TITLE.uppercase(Locale.ROOT),
            color = PulseColors.ink,
            style = TextStyle(
                fontFamily = PulseFonts.archivo,
                fontWeight = FontWeight.Bold,
                fontSize = 13.5.sp,
                letterSpacing = 0.3.sp,
            ),
        )
        MonoText(
            text = StatsSpec.CLOCK_SUB,
            modifier = Modifier.padding(top = 3.dp, bottom = 14.dp),
            size = 9.5.sp,
            color = PulseColors.ink60,
            letterSpacing = 0.6.sp,
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(80.dp),
            horizontalArrangement = Arrangement.spacedBy(3.dp),
            verticalAlignment = Alignment.Bottom,
        ) {
            bars.forEach { bar ->
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .testTag("clock-bar-${bar.hour}"),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Bottom,
                ) {
                    Column(
                        modifier = Modifier.height(64.dp),
                        verticalArrangement = Arrangement.Bottom,
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(bar.heightDp.dp)
                                .background(if (bar.lateNight) PulseColors.orange else PulseColors.acid),
                        )
                    }
                    if (bar.showLabel) {
                        MonoText(
                            text = bar.hour.toString(),
                            modifier = Modifier.padding(top = 3.dp),
                            size = 9.sp,
                            color = PulseColors.ink40,
                        )
                    } else {
                        Box(modifier = Modifier.height(12.dp))
                    }
                }
            }
        }
    }
}

private fun yearOf(ts: Long): Int {
    val cal = Calendar.getInstance()
    cal.timeInMillis = ts
    return cal.get(Calendar.YEAR)
}

private fun longDate(ts: Long): String {
    val cal = Calendar.getInstance()
    cal.timeInMillis = ts
    val month = java.text.SimpleDateFormat("MMMM", Locale.US).format(cal.time)
    return "$month ${cal.get(Calendar.DAY_OF_MONTH)}"
}
