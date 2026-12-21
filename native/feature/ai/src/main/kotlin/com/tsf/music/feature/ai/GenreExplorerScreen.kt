package com.tsf.music.feature.ai

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tsf.music.core.designsystem.MonoText
import com.tsf.music.core.designsystem.PulseColors
import com.tsf.music.core.designsystem.PulseFonts
import com.tsf.music.core.designsystem.PulseTypeStyles
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.hypot

/**
 * Genre Explorer (F26) — the seeded bubble map.
 *
 * Ported from `src/screens/GenreExplorer.tsx`: fixed seed 1994, 26-genre
 * taxonomy, fixed 340dp viewport, pan + pinch zoom clamped by the same
 * constants, release-classified tap/hit-test through the one shared
 * transform (the same `isTap` + `hitTestGenreBubble` pure port), every
 * bubble 2px ink border + radius size/2 + energy-scaled opacity, and one
 * tap ⇒ clean search + resolved-count queue toast. Supplying [playbackHost]
 * runs the full shipped lifecycle in-screen (busy guard, exact outcome copy,
 * cancellation-safe cleanup); callers that still resolve playback themselves
 * keep the legacy [onPlayGenre] callback. Zero image assets are added here;
 * artwork probing is the host's job and the per-run cache contract is ported
 * in [GenreMap.kt].
 */
@Composable
fun GenreExplorerScreen(
    onBack: () -> Unit,
    onPlayGenre: (String) -> Unit = {},
    loadingGenre: String? = null,
    playbackHost: GenrePlaybackHost? = null,
    onToast: (String) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val map = remember { genreMapLayout(null, GenreExplorerSpec.MAP_SEED) }
    var zoom by remember { mutableFloatStateOf(1f) }
    var pan by remember { mutableStateOf(Offset.Zero) }
    var localLoadingGenre by remember { mutableStateOf<String?>(null) }
    val loadingGuard = remember { AtomicBoolean(false) }
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current.density
    val currentOnPlayGenre = rememberUpdatedState(onPlayGenre)
    val currentPlaybackHost = rememberUpdatedState(playbackHost)
    val currentOnToast = rememberUpdatedState(onToast)
    val activeLoading = loadingGenre ?: localLoadingGenre
    val currentActiveLoading = rememberUpdatedState(activeLoading)

    val onGenreTap: (String) -> Unit = { genre ->
        val host = currentPlaybackHost.value
        if (host == null) {
            if (currentActiveLoading.value == null) currentOnPlayGenre.value(genre)
        } else if (currentActiveLoading.value == null && loadingGuard.compareAndSet(false, true)) {
            localLoadingGenre = genre
            scope.launch {
                try {
                    val outcome = playGenreOutcome(genre, host)
                    currentOnToast.value(genrePlayToast(outcome))
                } finally {
                    localLoadingGenre = null
                    loadingGuard.set(false)
                }
            }
        }
    }
    val currentOnGenreTap = rememberUpdatedState(onGenreTap)

    AiScreenSurface(modifier = modifier) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // TS `styles.chevBtn`: a bare 34×34 Brutal chevron (no border/fill).
            AiBackButton(
                onBack = onBack,
                tag = "genre-back",
                size = 34.dp,
                bordered = false,
            )
            Column(modifier = Modifier.padding(start = 12.dp)) {
                Text(
                    text = GenreExplorerSpec.MAP_HEADER.uppercase(Locale.ROOT),
                    color = PulseColors.ink,
                    style = PulseTypeStyles.title,
                )
                MonoText(
                    text = GenreExplorerSpec.MAP_HINT,
                    modifier = Modifier.padding(top = 2.dp),
                    size = 9.sp,
                    color = PulseColors.ink60,
                    letterSpacing = 1.2.sp,
                )
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .padding(horizontal = 14.dp),
            contentAlignment = Alignment.TopCenter,
        ) {
            val viewport = GenreExplorerSpec.VIEWPORT.toFloat()
            Box(
                modifier = Modifier
                    .size(viewport.dp)
                    .border(2.dp, PulseColors.ink)
                    .background(PulseColors.paper2)
                    .clipToBounds()
                    .testTag("genre-map")
                    .semantics { contentDescription = "Genre map" }
                    .pointerInput(map) {
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            val startTime = System.currentTimeMillis()
                            val startPan = pan
                            var lastPosition = down.position
                            var pinchDistance = 0f
                            var pinchSeen = false
                            while (true) {
                                val event = awaitPointerEvent()
                                val pressed = event.changes.filter { it.pressed }
                                if (pressed.isEmpty()) break
                                if (pressed.size >= 2) {
                                    val a = pressed[0].position
                                    val b = pressed[1].position
                                    val distance = hypot(
                                        (a.x - b.x).toDouble(),
                                        (a.y - b.y).toDouble(),
                                    ).toFloat()
                                    if (pinchDistance > 0f && distance > 0f) {
                                        zoom = (zoom * (distance / pinchDistance)).coerceIn(
                                            GenreExplorerSpec.MIN_ZOOM.toFloat(),
                                            GenreExplorerSpec.MAX_ZOOM.toFloat(),
                                        )
                                    }
                                    pinchDistance = distance
                                    pinchSeen = true
                                    lastPosition = Offset((a.x + b.x) / 2f, (a.y + b.y) / 2f)
                                    pressed.forEach { it.consume() }
                                } else {
                                    pinchDistance = 0f
                                    val change = pressed[0]
                                    val position = change.position
                                    if (position != lastPosition) {
                                        val dxDp = (position.x - down.position.x) / density
                                        val dyDp = (position.y - down.position.y) / density
                                        val (nx, ny) = clampPan(
                                            startPan.x.toDouble() + dxDp.toDouble() * GenreExplorerSpec.PAN_DAMPING,
                                            startPan.y.toDouble() + dyDp.toDouble() * GenreExplorerSpec.PAN_DAMPING,
                                        )
                                        pan = Offset(nx.toFloat(), ny.toFloat())
                                        lastPosition = position
                                        change.consume()
                                    }
                                }
                            }
                            val elapsed = System.currentTimeMillis() - startTime
                            // RN gestureState dx/dy are density-independent
                            // points; convert Compose pixel travel to dp before
                            // comparing with the 6dp tap slop.
                            val travelDp = if (pinchSeen) {
                                Double.MAX_VALUE
                            } else {
                                hypot(
                                    (lastPosition.x - down.position.x).toDouble(),
                                    (lastPosition.y - down.position.y).toDouble(),
                                ) / density
                            }
                            if (isTap(travelDp, elapsed) && currentActiveLoading.value == null) {
                                val localX = down.position.x / density
                                val localY = down.position.y / density
                                val hit = hitTestGenreBubble(
                                    map = map,
                                    localX = localX.toDouble(),
                                    localY = localY.toDouble(),
                                    zoom = zoom.toDouble(),
                                    panX = pan.x.toDouble(),
                                    panY = pan.y.toDouble(),
                                    viewport = viewport.toDouble(),
                                )
                                if (hit != null) currentOnGenreTap.value(hit.genre)
                            }
                        }
                    },
            ) {
                map.values.forEach { bubble ->
                    val screen = mapToScreen(
                        bubble = bubble,
                        zoom = zoom,
                        panX = pan.x,
                        panY = pan.y,
                        viewport = viewport,
                    )
                    // Raw transform size (TS renders `size` with no floor).
                    val bubbleSize = screen.size.toFloat()
                    Box(
                        modifier = Modifier
                            .offset(x = screen.left.toFloat().dp, y = screen.top.toFloat().dp)
                            .size(bubbleSize.dp)
                            .graphicsLayer { alpha = genreBubbleOpacity(bubble.energy) }
                            .clip(CircleShape)
                            .border(2.dp, PulseColors.ink, CircleShape)
                            .background(PulseColors.paper, CircleShape)
                            .testTag("genre-${bubble.genre}")
                            .semantics {
                                contentDescription = "Play ${bubble.genre}"
                                role = Role.Button
                                onClick(label = "Play ${bubble.genre}") {
                                    if (currentActiveLoading.value == null) {
                                        currentOnGenreTap.value(bubble.genre)
                                    }
                                    true
                                }
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            modifier = Modifier.padding(4.dp),
                        ) {
                            Text(
                                text = bubble.genre.uppercase(Locale.ROOT),
                                color = PulseColors.ink,
                                textAlign = TextAlign.Center,
                                maxLines = 2,
                                style = PulseTypeStyles.caption.copy(
                                    fontFamily = PulseFonts.spaceMono,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 9.sp,
                                ),
                            )
                            if (activeLoading == bubble.genre) {
                                MonoText(
                                    text = "…",
                                    modifier = Modifier.testTag("genre-loading-${bubble.genre}"),
                                    size = 9.sp,
                                    color = PulseColors.orange,
                                    bold = true,
                                )
                            }
                        }
                    }
                }
            }
        }

        MonoText(
            text = GenreExplorerSpec.MAP_FOOT,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 10.dp),
            size = 8.sp,
            color = PulseColors.ink40,
            letterSpacing = 0.8.sp,
        )
    }
}
