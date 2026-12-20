package com.tsf.music.feature.ai

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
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
import com.tsf.music.core.designsystem.PulseTypeStyles
import java.util.Calendar
import java.util.Locale
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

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
    modifier: Modifier = Modifier,
) {
    AiScreenSurface(modifier = modifier) {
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
                    .padding(top = 4.dp, bottom = 4.dp),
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
                    modifier = Modifier.padding(top = 6.dp),
                    outline = 1.4.dp,
                    strokeColor = PulseColors.ink,
                    style = PulseTypeStyles.heroDisplay.copy(fontSize = 40.sp, lineHeight = 42.sp),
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
                    .border(2.dp, PulseColors.ink)
                    .background(PulseColors.paper)
                    .padding(14.dp)
                    .testTag("stats-audit-box"),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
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
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 12.dp),
                ) {
                    AuditCell(
                        value = StatsSpec.fmtMinutes(stats.minutesEstimate),
                        label = StatsSpec.AUDIT_MINUTES,
                        modifier = Modifier.weight(1f),
                    )
                    AuditCell(
                        value = stats.totalPlays.toString(),
                        label = StatsSpec.AUDIT_STREAMS,
                        modifier = Modifier.weight(1f),
                    )
                    AuditCell(
                        value = stats.distinctTracks.toString(),
                        label = StatsSpec.AUDIT_SONGS,
                        modifier = Modifier.weight(1f),
                    )
                }
                if (state.streakDays != null && state.streakDays > 0) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 10.dp)
                            .testTag("stats-streak-line"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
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
                    MonoText(
                        text = String.format(Locale.US, StatsSpec.RADAR_FOOT_FMT, stats.totalPlays),
                        modifier = Modifier.padding(top = 6.dp),
                        size = 8.5.sp,
                        color = PulseColors.ink40,
                    )
                } else {
                    MonoText(
                        text = if (radar == null) StatsSpec.RADAR_EMPTY_UNAVAILABLE else StatsSpec.RADAR_EMPTY_COLD,
                        modifier = Modifier.padding(top = 10.dp),
                        size = 10.sp,
                        color = PulseColors.ink60,
                    )
                }
            }

            // ── session memory ──
            if (state.sessions.isNotEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(2.dp, PulseColors.ink)
                        .background(PulseColors.paper)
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
                        val resuming = state.resumeBusyId == session.id
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 10.dp)
                                .border(1.5.dp, PulseColors.ink)
                                .clickable(enabled = state.resumeBusyId == null) {
                                    onResumeSession(session.id)
                                }
                                .padding(horizontal = 10.dp, vertical = 9.dp)
                                .testTag("resume-session-${session.id}")
                                .semantics {
                                    contentDescription = "Resume session ${session.vibeLabel}"
                                    role = Role.Button
                                },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            MonoText(text = "▶", size = 10.sp, color = PulseColors.ink, bold = true)
                            MonoText(
                                text = if (resuming) {
                                    StatsSpec.SESSION_RESUMING
                                } else {
                                    "${session.vibeLabel} · ${session.seedTrackIds.size} TRACKS · " +
                                        StatsSpec.shortDate(session.endedAt)
                                },
                                modifier = Modifier.padding(start = 8.dp),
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
                        .background(PulseColors.paper)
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
                            text = "$year · ${longDate(tm.dayStartTs)}",
                            modifier = Modifier.padding(top = 8.dp),
                            color = PulseColors.ink,
                            style = PulseTypeStyles.title,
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
                                .fillMaxWidth()
                                .padding(top = 10.dp)
                                .border(1.5.dp, PulseColors.ink)
                                .clickable(enabled = !state.decadeBusy) { onDecadeRadio(year) }
                                .padding(horizontal = 10.dp, vertical = 9.dp)
                                .testTag("decade-radio-btn")
                                .semantics {
                                    contentDescription = "Play the sound of $year"
                                    role = Role.Button
                                },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            MonoText(
                                text = if (state.decadeBusy) StatsSpec.DECADE_BUSY else "PLAY THE SOUND OF $year",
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
                        .border(2.dp, PulseColors.ink)
                        .background(PulseColors.paper)
                        .padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    MonoText(text = "DNA", size = 12.sp, color = PulseColors.orange, bold = true)
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = StatsSpec.DNA_ENTRY_TITLE,
                            color = PulseColors.ink,
                            style = PulseTypeStyles.title,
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
                stats.topArtists.forEachIndexed { index, artist ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("top-artist-$index"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        MonoText(
                            text = String.format(Locale.US, "%02d", index + 1),
                            size = 10.sp,
                            color = PulseColors.ink40,
                            bold = true,
                        )
                        AiArtworkSlot(label = artist.artist, size = 44.dp)
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = artist.artist.uppercase(),
                                color = PulseColors.ink,
                                style = PulseTypeStyles.body.copy(fontWeight = FontWeight.W600),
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
                }
            }

            // ── listening clock ──
            if (state.byHour.isNotEmpty() && state.byHour.any { it > 0 }) {
                ListeningClock(byHour = state.byHour)
            }

            // ── top songs ──
            if (stats.topTracks.isNotEmpty()) {
                AiSectionLabel(text = StatsSpec.TOP_SONGS)
                stats.topTracks.forEachIndexed { index, entry ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onPlayTrack(index) }
                            .padding(vertical = 4.dp)
                            .testTag("top-track-$index"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        MonoText(
                            text = String.format(Locale.US, "%02d", index + 1),
                            size = 10.sp,
                            color = PulseColors.ink40,
                            bold = true,
                        )
                        AiArtworkSlot(label = entry.track.title, size = 44.dp)
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = entry.track.title.uppercase(),
                                color = PulseColors.ink,
                                style = PulseTypeStyles.body.copy(fontWeight = FontWeight.W600),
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
                }
            }
        }
    }
}

@Composable
private fun AuditCell(value: String, label: String, modifier: Modifier = Modifier) {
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
private fun RewindCards(summary: RewindSummaryUi, onShare: () -> Unit) {
    val cards = StatsSpec.rewindCards(summary)
    Column(modifier = Modifier.fillMaxWidth()) {
        AiSectionLabel(text = StatsSpec.REWIND_HEADER)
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
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .border(2.dp, PulseColors.ink)
                            .background(PulseColors.paper)
                            .padding(14.dp)
                            .height(260.dp),
                    ) {
                        MonoText(
                            text = card.kicker,
                            size = 8.5.sp,
                            color = PulseColors.orange,
                            bold = true,
                            letterSpacing = 2.sp,
                        )
                        Text(
                            text = card.title.uppercase(),
                            modifier = Modifier.padding(top = 12.dp),
                            color = PulseColors.ink,
                            style = PulseTypeStyles.heroDisplay.copy(fontSize = 24.sp, lineHeight = 26.sp),
                            maxLines = 3,
                        )
                        MonoText(
                            text = card.sub.uppercase(),
                            modifier = Modifier.padding(top = 8.dp),
                            size = 9.5.sp,
                            color = PulseColors.ink60,
                            letterSpacing = 0.6.sp,
                        )
                        MonoText(
                            text = "TSF REWIND",
                            modifier = Modifier.padding(top = 18.dp),
                            size = 8.sp,
                            color = PulseColors.ink40,
                            bold = true,
                            letterSpacing = 1.6.sp,
                        )
                    }
                    Row(modifier = Modifier.padding(top = 6.dp)) {
                        AiButton(
                            text = "SHARE",
                            onClick = onShare,
                            testTag = "rewind-share-$index",
                            shadow = 0.dp,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun RewindEmptyCard() {
    Column(modifier = Modifier.fillMaxWidth()) {
        AiSectionLabel(text = StatsSpec.REWIND_EMPTY_HEADER)
        AiCard(modifier = Modifier.testTag("rewind-empty")) {
            MonoText(
                text = StatsSpec.REWIND_KICKER,
                size = 8.5.sp,
                color = PulseColors.orange,
                bold = true,
                letterSpacing = 2.sp,
            )
            Text(
                text = StatsSpec.REWIND_EMPTY_TITLE,
                modifier = Modifier.padding(top = 8.dp),
                color = PulseColors.ink,
                style = PulseTypeStyles.title,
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

@Composable
private fun RewindUnavailableCard() {
    Column(modifier = Modifier.fillMaxWidth()) {
        AiSectionLabel(text = StatsSpec.REWIND_EMPTY_HEADER)
        AiCard(modifier = Modifier.testTag("rewind-unavailable")) {
            MonoText(
                text = StatsSpec.REWIND_KICKER,
                size = 8.5.sp,
                color = PulseColors.orange,
                bold = true,
                letterSpacing = 2.sp,
            )
            Text(
                text = StatsSpec.REWIND_UNAVAILABLE_TITLE,
                modifier = Modifier.padding(top = 8.dp),
                color = PulseColors.ink,
                style = PulseTypeStyles.title,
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

@Composable
private fun RadarChart(axes: RadarAxesUi, modifier: Modifier = Modifier) {
    val values = listOf(
        axes.energy,
        axes.valence,
        axes.diversity,
        axes.discovery,
        axes.loyalty,
        axes.eraSpread,
    ).map { it.coerceIn(0.0, 1.0) }
    Canvas(modifier = modifier.height(220.dp)) {
        val center = Offset(size.width / 2f, size.height / 2f)
        val radius = min(size.width, size.height) / 2f - 12f
        fun point(index: Int, scale: Double): Offset {
            val angle = -PI / 2.0 + index * (2.0 * PI / 6.0)
            return Offset(
                x = center.x + (cos(angle) * radius * scale).toFloat(),
                y = center.y + (sin(angle) * radius * scale).toFloat(),
            )
        }
        // rings
        listOf(0.25, 0.5, 0.75, 1.0).forEach { ring ->
            val path = Path()
            for (i in 0 until 6) {
                val p = point(i, ring)
                if (i == 0) path.moveTo(p.x, p.y) else path.lineTo(p.x, p.y)
            }
            path.close()
            drawPath(path, color = PulseColors.ink16, style = Stroke(width = 1.5f))
        }
        // spokes
        for (i in 0 until 6) {
            drawLine(PulseColors.ink16, center, point(i, 1.0), strokeWidth = 1.5f)
        }
        // data polygon
        val dataPath = Path()
        values.forEachIndexed { i, value ->
            val p = point(i, max(0.0, value))
            if (i == 0) dataPath.moveTo(p.x, p.y) else dataPath.lineTo(p.x, p.y)
        }
        dataPath.close()
        drawPath(dataPath, color = PulseColors.orange.copy(alpha = 0.22f))
        drawPath(dataPath, color = PulseColors.orange, style = Stroke(width = 2.5f))
        values.forEachIndexed { i, value ->
            val p = point(i, max(0.0, value))
            drawCircle(PulseColors.ink, radius = 4f, center = p)
        }
    }
}

@Composable
private fun ListeningClock(byHour: List<Int>) {
    val bars = StatsSpec.clockBars(byHour)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .border(2.dp, PulseColors.ink)
            .background(PulseColors.paper)
            .padding(14.dp)
            .testTag("listening-clock"),
    ) {
        Text(
            text = StatsSpec.CLOCK_TITLE,
            color = PulseColors.ink,
            style = PulseTypeStyles.title,
        )
        MonoText(
            text = StatsSpec.CLOCK_SUB,
            modifier = Modifier.padding(top = 2.dp),
            size = 9.sp,
            color = PulseColors.ink60,
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 12.dp)
                .height(84.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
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
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(bar.heightDp.dp)
                            .background(if (bar.lateNight) PulseColors.orange else PulseColors.acid),
                    )
                    if (bar.showLabel) {
                        MonoText(
                            text = bar.hour.toString(),
                            modifier = Modifier.padding(top = 2.dp),
                            size = 7.sp,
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
