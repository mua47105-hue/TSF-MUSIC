package com.tsf.music.feature.ai

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tsf.music.core.designsystem.MonoText
import com.tsf.music.core.designsystem.PulseColors
import com.tsf.music.core.designsystem.PulseFonts
import com.tsf.music.core.designsystem.PulseTypeStyles
import com.tsf.music.core.model.ReasonCode
import com.tsf.music.core.model.ReasonLines
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max

/**
 * Taste DNA (F22) — the transparency surface.
 *
 * Ported from `src/screens/TasteScreen.tsx`: serverless DNA blend card
 * (share/paste/create with honest per-status messages), belief glance
 * (sessions/artists/exploration), artist weight bars + boost/mute +
 * MUTED tags, genre/language grids, 5-card daypart matrix, the 7-code
 * reason vocabulary, kill switch, data saver, JSON export and reset.
 */
@Composable
fun TasteScreen(
    state: TasteUiState,
    onBack: () -> Unit,
    onShareCode: (String) -> Unit = {},
    onBlendCreated: suspend (TasteBlend) -> Boolean = { true },
    onBoostArtist: (String) -> Unit = {},
    onToggleMute: (String, Boolean) -> Unit = { _, _ -> },
    onToggleKill: (Boolean) -> Unit = {},
    onToggleDataSaver: (Boolean) -> Unit = {},
    onExportJson: (String) -> Unit = {},
    onReset: () -> Unit = {},
    onToast: (String) -> Unit = {},
    blendHost: TasteBlendHost? = null,
    modifier: Modifier = Modifier,
) {
    AiScreenSurface(modifier = modifier) {
        // TS `styles.topBar`: 18/12 padding, a 2dp ink bottom rule and a bare
        // PressableScale chevron (not the Brutal stack square used elsewhere).
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 18.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                AiPressableScale(
                    onClick = onBack,
                    modifier = Modifier
                        .testTag("taste-back")
                        .semantics { contentDescription = AiSpec.BACK_LABEL },
                ) {
                    Text(
                        text = "←",
                        color = PulseColors.ink,
                        style = TextStyle(
                            fontFamily = PulseFonts.spaceMono,
                            fontWeight = FontWeight.Bold,
                            fontSize = 22.sp,
                        ),
                    )
                }
                Text(
                    text = TasteSpec.TITLE.uppercase(Locale.ROOT),
                    color = PulseColors.ink,
                    style = TextStyle(
                        fontFamily = PulseFonts.display,
                        fontSize = 16.sp,
                        letterSpacing = 0.2.sp,
                    ),
                )
                Spacer(modifier = Modifier.width(26.dp))
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(2.dp)
                    .background(PulseColors.ink),
            )
        }

        val profile = state.profile
        if (profile == null) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentAlignment = Alignment.Center,
            ) {
                MonoText(
                    text = TasteSpec.LOADING,
                    size = 10.sp,
                    color = PulseColors.orange,
                    bold = true,
                    letterSpacing = 1.6.sp,
                )
            }
        } else {
            TasteContent(
                state = state,
                profile = profile,
                modifier = Modifier.weight(1f),
                onShareCode = onShareCode,
                onBlendCreated = onBlendCreated,
                onBoostArtist = onBoostArtist,
                onToggleMute = onToggleMute,
                onToggleKill = onToggleKill,
                onToggleDataSaver = onToggleDataSaver,
                onExportJson = onExportJson,
                onReset = onReset,
                onToast = onToast,
                blendHost = blendHost,
            )
        }
    }
}

@Composable
private fun TasteContent(
    state: TasteUiState,
    profile: TasteProfileUi,
    modifier: Modifier = Modifier,
    onShareCode: (String) -> Unit,
    onBlendCreated: suspend (TasteBlend) -> Boolean,
    onBoostArtist: (String) -> Unit,
    onToggleMute: (String, Boolean) -> Unit,
    onToggleKill: (Boolean) -> Unit,
    onToggleDataSaver: (Boolean) -> Unit,
    onExportJson: (String) -> Unit,
    onReset: () -> Unit,
    onToast: (String) -> Unit,
    blendHost: TasteBlendHost?,
) {
    var blendCode by rememberSaveable { mutableStateOf("") }
    var blendInFlight by remember { mutableStateOf(false) }
    val blendGuard = remember { AtomicBoolean(false) }
    val blendScope = rememberCoroutineScope()
    var confirmReset by remember { mutableStateOf(false) }
    val currentBlendHost = rememberUpdatedState(blendHost)
    val currentOnBlendCreated = rememberUpdatedState(onBlendCreated)
    val currentOnToast = rememberUpdatedState(onToast)
    val blending = state.blending || blendInFlight

    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp)
            .padding(bottom = 120.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // ── Taste DNA Blend card ──
        AiCard(modifier = Modifier.testTag("taste-blend-card")) {
            Text(
                text = TasteSpec.BLEND_TITLE,
                color = PulseColors.ink,
                style = PulseTypeStyles.title,
            )
            MonoText(
                text = TasteSpec.BLEND_SUB,
                modifier = Modifier.padding(top = 4.dp),
                size = 10.sp,
                color = PulseColors.ink60,
                letterSpacing = 0.4.sp,
            )
            BlendButton(
                text = TasteSpec.SHARE_BTN,
                onClick = {
                    when (val res = TasteDnaActions.shareCode(state.myDna)) {
                        is DnaShareResult.Code -> onShareCode(res.code)
                        DnaShareResult.TooYoung -> onToast(TasteDnaActions.TOO_YOUNG_SHARE)
                    }
                },
                modifier = Modifier.padding(top = 10.dp),
                testTag = "share-dna-btn",
                background = PulseColors.orangeDeep,
            )
            AiTextField(
                value = blendCode,
                onValueChange = { blendCode = it },
                placeholder = TasteSpec.BLEND_INPUT_PLACEHOLDER,
                modifier = Modifier.padding(top = 10.dp),
                testTag = "taste-dna-input",
                singleLine = false,
                minHeight = 56.dp,
            )
            BlendButton(
                text = if (blending) TasteSpec.BLENDING else TasteSpec.BLEND_BTN,
                onClick = {
                    if (blendCode.trim().isEmpty() || blending) return@BlendButton
                    if (!blendGuard.compareAndSet(false, true)) return@BlendButton
                    val submitCode = blendCode
                    val myDna = state.myDna
                    val host = currentBlendHost.value
                    blendInFlight = true
                    blendScope.launch {
                        try {
                            when (val res = TasteDnaActions.createBlend(myDna, submitCode)) {
                                is DnaBlendResult.Ready -> {
                                    if (host == null) {
                                        // Integration seam: the app owns the status-ladder
                                        // toasts and returns whether the code should clear.
                                        // A thrown failure still maps to the exact TS
                                        // caught toast without swallowing cancellation.
                                        when (
                                            val save = resolveTasteBlendSave(
                                                res.blend,
                                                currentOnBlendCreated.value,
                                            )
                                        ) {
                                            is TasteBlendSaveResult.Completed ->
                                                if (save.clearCode) blendCode = ""
                                            TasteBlendSaveResult.Caught ->
                                                currentOnToast.value(TasteDnaActions.BLEND_FAILED)
                                        }
                                    } else {
                                        // Lane-owned seam: exact TS status ladder + retention.
                                        val outcome = resolveTasteBlendOutcome(res.blend, host)
                                        if (outcome is TasteBlendOutcome.Saved) blendCode = ""
                                        currentOnToast.value(tasteBlendToast(outcome))
                                    }
                                }
                                DnaBlendResult.TooYoung ->
                                    currentOnToast.value(TasteDnaActions.TOO_YOUNG_BLEND)
                                DnaBlendResult.BadCode ->
                                    currentOnToast.value(TasteDnaActions.BAD_CODE)
                            }
                        } finally {
                            blendInFlight = false
                            blendGuard.set(false)
                        }
                    }
                },
                modifier = Modifier.padding(top = 10.dp),
                testTag = "create-blend-btn",
                enabled = !blending,
                background = PulseColors.acid,
            )
        }

        // ── belief glance ──
        AiCard(modifier = Modifier.testTag("taste-glance")) {
            Text(
                text = TasteSpec.GLANCE_TITLE,
                color = PulseColors.ink,
                style = PulseTypeStyles.title,
            )
            MonoText(
                text = "${profile.sessionCount} sessions learned · ${profile.artistCount} artists · " +
                    "${Math.round(profile.epsilon * 100)}% exploration",
                modifier = Modifier.padding(top = 4.dp),
                size = 10.sp,
                color = PulseColors.ink60,
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 10.dp)
                    .height(10.dp)
                    .border(1.5.dp, PulseColors.ink),
            ) {
                Box(
                    modifier = Modifier
                        .weight(max(0.08f, profile.epsilon.toFloat()).coerceAtLeast(0.08f))
                        .height(10.dp)
                        .background(PulseColors.orange),
                )
                Box(
                    modifier = Modifier
                        .weight(max(0.08f, (1.0 - profile.epsilon).toFloat()).coerceAtLeast(0.08f))
                        .height(10.dp)
                        .background(PulseColors.paper2),
                )
            }
            MonoText(
                text = TasteSpec.explorationLabel(profile.epsilon),
                modifier = Modifier.padding(top = 6.dp),
                size = 9.sp,
                color = PulseColors.ink40,
            )
        }

        // ── artists with weights + boost/mute ──
        AiSectionLabel(text = TasteSpec.ARTISTS_TITLE)
        val artists = TasteSpec.visibleArtists(profile.artists)
        if (artists.isEmpty()) {
            MonoText(text = TasteSpec.ARTISTS_EMPTY, size = 10.sp, color = PulseColors.ink60)
        } else {
            val maxWeight = max(0.001, artists.maxOf { it.weight })
            artists.forEach { artist ->
                val isMuted = artist.artist in profile.mutedArtists
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.5.dp, PulseColors.ink)
                        .background(PulseColors.paper)
                        .padding(10.dp)
                        .testTag("taste-artist-${artist.artist}"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = TasteSpec.titleCase(artist.artist),
                                color = if (isMuted) PulseColors.ink40 else PulseColors.ink,
                                style = PulseTypeStyles.body.copy(fontWeight = FontWeight.W600),
                                maxLines = 1,
                            )
                            if (isMuted) {
                                Box(
                                    modifier = Modifier
                                        .padding(start = 6.dp)
                                        .background(PulseColors.ink)
                                        .padding(horizontal = 5.dp, vertical = 2.dp)
                                        .testTag("muted-tag-${artist.artist}"),
                                ) {
                                    MonoText(
                                        text = TasteSpec.MUTED_TAG,
                                        size = 7.5.sp,
                                        color = PulseColors.onInk,
                                        bold = true,
                                        letterSpacing = 1.sp,
                                    )
                                }
                            }
                        }
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 6.dp)
                                .height(8.dp)
                                .background(PulseColors.paper2)
                                .border(1.dp, PulseColors.ink),
                        ) {
                            val fraction = (max(6.0, (artist.weight / maxWeight) * 100.0) / 100.0)
                                .toFloat().coerceIn(0.06f, 1f)
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth(fraction)
                                    .height(8.dp)
                                    .background(PulseColors.acid),
                            )
                        }
                    }
                    MiniPressButton(
                        label = "↑",
                        labelSize = 15.sp,
                        labelColor = PulseColors.orange,
                        onClick = {
                            onBoostArtist(artist.artist)
                            onToast(TasteSpec.boostMessage(artist.artist))
                        },
                        testTag = "boost-${artist.artist}",
                        enabled = !state.busy,
                    )
                    MiniPressButton(
                        label = if (isMuted) "UNMUTE" else "MUTE",
                        onClick = {
                            onToggleMute(artist.artist, isMuted)
                            onToast(TasteSpec.muteMessage(artist.artist, isMuted))
                        },
                        testTag = "mute-${artist.artist}",
                        enabled = !state.busy,
                        labelColor = if (isMuted) PulseColors.orange else PulseColors.ink40,
                    )
                }
            }
        }

        // ── moods/genres + languages ──
        val genres = TasteSpec.visibleGenres(profile.genres)
        if (genres.isNotEmpty()) {
            AiSectionLabel(text = TasteSpec.GENRES_TITLE)
            PillGrid("genres", genres)
        }
        val languages = TasteSpec.visibleLanguages(profile.languages)
        if (languages.isNotEmpty()) {
            AiSectionLabel(text = TasteSpec.LANGUAGES_TITLE)
            PillGrid("languages", languages)
        }

        // ── daypart matrix (adaptive columns) ──
        AiSectionLabel(text = TasteSpec.DAY_TITLE)
        BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
            val columns = adaptiveColumns(maxWidth.value)
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                chunkRows(TasteSpec.BLOCK_LABELS, columns).forEach { row ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        row.forEach { (block, label) ->
                            val cell = profile.daypart[TasteSpec.daypartKey(block)]
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .border(1.5.dp, PulseColors.ink)
                                    .background(PulseColors.paper)
                                    .padding(10.dp)
                                    .testTag("daypart-$block"),
                            ) {
                                MonoText(
                                    text = label,
                                    size = 9.sp,
                                    color = PulseColors.ink60,
                                    bold = true,
                                    letterSpacing = 1.2.sp,
                                )
                                if (cell != null && cell.topArtists.isNotEmpty()) {
                                    Text(
                                        text = cell.topArtists.take(2).joinToString(" · ") { TasteSpec.titleCase(it) },
                                        modifier = Modifier.padding(top = 4.dp),
                                        color = PulseColors.ink,
                                        style = PulseTypeStyles.caption.copy(fontWeight = FontWeight.W600),
                                        maxLines = 2,
                                    )
                                    MonoText(
                                        text = String.format(
                                            Locale.US,
                                            "energy %.2f · %d sessions",
                                            cell.energyMean,
                                            cell.sessionCount,
                                        ),
                                        modifier = Modifier.padding(top = 2.dp),
                                        size = 8.5.sp,
                                        color = PulseColors.ink40,
                                    )
                                } else {
                                    MonoText(
                                        text = TasteSpec.DAY_EMPTY,
                                        modifier = Modifier.padding(top = 4.dp),
                                        size = 9.sp,
                                        color = PulseColors.ink40,
                                    )
                                }
                            }
                        }
                        repeat(columns - row.size) {
                            Spacer(modifier = Modifier.weight(1f))
                        }
                    }
                }
            }
        }

        // ── reason vocabulary ──
        AiSectionLabel(text = TasteSpec.REASONS_TITLE)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .border(1.5.dp, PulseColors.ink)
                .background(PulseColors.paper)
                .padding(12.dp)
                .testTag("taste-reasons"),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            TasteSpec.REASON_CODES.forEach { code: ReasonCode ->
                MonoText(
                    text = "\"${ReasonLines.forCode(code, "an artist")}\"",
                    size = 9.5.sp,
                    color = PulseColors.ink,
                )
            }
            MonoText(
                text = TasteSpec.REASONS_FOOT,
                modifier = Modifier.padding(top = 4.dp),
                size = 8.5.sp,
                color = PulseColors.ink40,
            )
        }

        // ── controls ──
        AiSectionLabel(text = TasteSpec.CONTROLS_TITLE)
        ControlCard(
            title = TasteSpec.KILL_TITLE,
            sub = TasteSpec.KILL_SUB,
            checked = state.recsOff,
            testTag = "taste-kill-switch",
            onClick = {
                onToggleKill(!state.recsOff)
                onToast(if (state.recsOff) TasteSpec.KILL_ON_MSG else TasteSpec.KILL_OFF_MSG)
            },
        )
        ControlCard(
            title = TasteSpec.EXPORT_TITLE,
            sub = TasteSpec.EXPORT_SUB,
            testTag = "taste-export",
            onClick = {
                val coreProfile = state.coreProfile
                if (coreProfile == null) {
                    // No full profile/ledger slice was supplied: refuse to
                    // fabricate a partial export that claims to be "your data".
                    onToast(TasteSpec.EXPORT_FAIL_MSG)
                } else {
                    try {
                        onExportJson(
                            TasteExport.exportJson(
                                profile = coreProfile,
                                listens = state.listens,
                                sessions = state.sessions,
                            ),
                        )
                        onToast(TasteSpec.EXPORT_DONE_MSG)
                    } catch (e: Exception) {
                        if (e is kotlinx.coroutines.CancellationException) throw e
                        onToast(TasteSpec.EXPORT_FAIL_MSG)
                    }
                }
            },
        )
        ControlCard(
            title = TasteSpec.DATA_SAVER_TITLE,
            sub = if (state.dataSaver) TasteSpec.DATA_SAVER_ON_SUB else TasteSpec.DATA_SAVER_OFF_SUB,
            checked = state.dataSaver,
            testTag = "taste-data-saver",
            onClick = {
                onToggleDataSaver(!state.dataSaver)
                onToast(if (state.dataSaver) TasteSpec.DATA_SAVER_OFF_MSG else TasteSpec.DATA_SAVER_ON_MSG)
            },
        )
        ControlCard(
            title = TasteSpec.RESET_TITLE,
            sub = TasteSpec.RESET_SUB,
            testTag = "taste-reset",
            danger = true,
            onClick = { confirmReset = true },
        )
        if (confirmReset) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .border(2.dp, PulseColors.ink)
                    .background(PulseColors.paper2)
                    .padding(12.dp)
                    .testTag("reset-confirm-panel"),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                MonoText(
                    text = TasteSpec.RESET_ALERT_TITLE.uppercase(Locale.ROOT),
                    size = 9.5.sp,
                    color = PulseColors.ink,
                    bold = true,
                    letterSpacing = 1.sp,
                )
                MonoText(
                    text = TasteSpec.RESET_ALERT_BODY,
                    size = 8.5.sp,
                    color = PulseColors.ink60,
                    letterSpacing = 0.4.sp,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    AiButton(
                        text = "CANCEL",
                        onClick = { confirmReset = false },
                        testTag = "reset-cancel",
                        shadow = 0.dp,
                    )
                    AiButton(
                        text = "RESET",
                        onClick = {
                            confirmReset = false
                            onReset()
                            onToast(TasteSpec.RESET_DONE_MSG)
                        },
                        testTag = "reset-confirm",
                        onInk = true,
                        shadow = 2.dp,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PillGrid(tagPrefix: String, pills: List<WeightPillUi>) {
    FlowRow(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("taste-pills-$tagPrefix"),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        pills.forEachIndexed { index, pill ->
            Row(
                modifier = Modifier
                    .border(1.5.dp, PulseColors.ink)
                    .background(PulseColors.paper)
                    .padding(horizontal = 8.dp, vertical = 6.dp)
                    .testTag("taste-pill-$tagPrefix-$index"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                MonoText(
                    text = TasteSpec.titleCase(pill.label.replace("__", "")),
                    size = 9.sp,
                    color = PulseColors.ink,
                    bold = true,
                )
                MonoText(
                    text = String.format(Locale.US, "%.1f", pill.weight),
                    size = 8.5.sp,
                    color = PulseColors.ink40,
                )
            }
        }
    }
}

@Composable
private fun ControlCard(
    title: String,
    sub: String,
    testTag: String,
    onClick: () -> Unit,
    checked: Boolean? = null,
    danger: Boolean = false,
) {
    AiPressableScale(
        onClick = onClick,
        modifier = Modifier
            .fillMaxWidth()
            .border(1.5.dp, PulseColors.ink)
            .background(PulseColors.paper)
            .testTag(testTag)
            .semantics {
                contentDescription = title
                role = Role.Button
            },
        haptic = true,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    color = if (danger) PulseColors.orangeDeep else PulseColors.ink,
                    style = PulseTypeStyles.body.copy(fontWeight = FontWeight.W600),
                )
                MonoText(
                    text = sub,
                    modifier = Modifier.padding(top = 2.dp),
                    size = 8.5.sp,
                    color = PulseColors.ink40,
                )
            }
            if (checked != null) {
                Box(
                    modifier = Modifier
                        .width(38.dp)
                        .height(20.dp)
                        .border(1.5.dp, PulseColors.ink)
                        .background(if (checked) PulseColors.acid else PulseColors.paper2),
                    contentAlignment = if (checked) Alignment.CenterEnd else Alignment.CenterStart,
                ) {
                    Box(
                        modifier = Modifier
                            .size(14.dp)
                            .padding(1.dp)
                            .background(if (checked) PulseColors.ink else PulseColors.ink40),
                    )
                }
            }
        }
    }
}

/**
 * 34dp square artist action matching TS `styles.miniBtn`, wrapped in
 * PressableScale (0.965 / 110ms compression, no offset shadow).
 */
@Composable
private fun MiniPressButton(
    label: String,
    onClick: () -> Unit,
    testTag: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    labelSize: androidx.compose.ui.unit.TextUnit = 6.5.sp,
    labelColor: androidx.compose.ui.graphics.Color = PulseColors.ink,
) {
    AiPressableScale(
        onClick = onClick,
        modifier = modifier
            .size(34.dp)
            .testTag(testTag),
        enabled = enabled,
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .border(1.5.dp, PulseColors.ink)
                .background(PulseColors.paper),
            contentAlignment = Alignment.Center,
        ) {
            MonoText(
                text = label,
                size = labelSize,
                color = labelColor,
                bold = true,
                letterSpacing = 0.4.sp,
                maxLines = 1,
            )
        }
    }
}

/** Taste blend action: exact TS blendBtn (1.5 ink border, accent fill, PressableScale + haptic). */
@Composable
private fun BlendButton(
    text: String,
    onClick: () -> Unit,
    testTag: String,
    background: androidx.compose.ui.graphics.Color,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    AiPressableScale(
        onClick = onClick,
        modifier = modifier
            .fillMaxWidth()
            .testTag(testTag),
        enabled = enabled,
        haptic = true,
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .border(1.5.dp, PulseColors.ink)
                .background(background)
                .padding(vertical = 12.dp),
            contentAlignment = Alignment.Center,
        ) {
            MonoText(
                text = text,
                size = 11.sp,
                color = PulseColors.ink,
                bold = true,
                letterSpacing = 1.sp,
            )
        }
    }
}
