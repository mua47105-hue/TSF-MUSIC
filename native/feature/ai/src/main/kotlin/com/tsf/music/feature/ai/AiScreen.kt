package com.tsf.music.feature.ai

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/**
 * AI deep-link screen (F9) — a THIN wrapper around the single Wire
 * surface, exact port of `src/screens/AIScreen.tsx`.
 *
 * The legacy "AI" stack route keeps its back header and renders the
 * exact same MINDBEAT dispatch desk; there is no duplicate generator
 * body or top-level copy here (the TypeScript lazy-import split is
 * represented by this module-level delegation — `:feature:ai` is the
 * lazy feature module, `MindbeatWireScreen` is its single body).
 */
@Composable
fun AiScreen(
    state: WireUiState,
    onBack: () -> Unit,
    onRun: (String) -> Unit = {},
    onSave: () -> Unit = {},
    onPlayAll: (shuffle: Boolean) -> Unit = {},
    onPlayTrack: (Int) -> Unit = {},
    onJoinConcert: (String, Boolean) -> Unit = { _, _ -> },
    onMoodJourney: (MoodJourneySpec) -> Unit = {},
    onOpenStats: () -> Unit = {},
    onToast: (String) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    MindbeatWireScreen(
        state = state,
        onRun = onRun,
        onSave = onSave,
        onPlayAll = onPlayAll,
        onPlayTrack = onPlayTrack,
        onJoinConcert = onJoinConcert,
        onMoodJourney = onMoodJourney,
        onOpenStats = onOpenStats,
        onToast = onToast,
        onBack = onBack,
        modifier = modifier,
    )
}
