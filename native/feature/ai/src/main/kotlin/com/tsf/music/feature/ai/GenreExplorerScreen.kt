package com.tsf.music.feature.ai

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tsf.music.core.designsystem.MonoText
import com.tsf.music.core.designsystem.PulseColors
import com.tsf.music.core.designsystem.PulseFonts
import com.tsf.music.core.designsystem.PulseTypeStyles
import java.util.Locale

/**
 * Genre Explorer (F26) — the seeded bubble map.
 *
 * Ported from `src/screens/GenreExplorer.tsx`: fixed seed 1994, 26-genre
 * taxonomy, pan + pinch zoom clamped by the same constants, every bubble
 * 2px ink border + radius size/2 + energy-scaled opacity, one tap ⇒
 * `onPlayGenre` through the host's existing search/playback surface.
 * Zero image assets are added here; artwork probing is the host's job
 * and the per-run cache contract is ported in [GenreMap.kt].
 */
@Composable
fun GenreExplorerScreen(
    onBack: () -> Unit,
    onPlayGenre: (String) -> Unit = {},
    loadingGenre: String? = null,
    modifier: Modifier = Modifier,
) {
    val map = remember { genreMapLayout(null, GenreExplorerSpec.MAP_SEED) }
    var zoom by remember { mutableFloatStateOf(1f) }
    var pan by remember { mutableStateOf(Offset.Zero) }

    AiScreenSurface(modifier = modifier) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AiBackButton(onBack = onBack, tag = "genre-back")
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

        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .padding(horizontal = 14.dp),
        ) {
            val viewport = genreViewportFor(maxWidth.value.toDouble()).toFloat()
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(viewport.dp)
                    .border(2.dp, PulseColors.ink)
                    .background(PulseColors.paper2)
                    .clipToBounds()
                    .testTag("genre-map"),
            ) {
                Box(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .requiredSize(viewport.dp)
                        .pointerInput(Unit) {
                            detectTransformGestures { _, panChange, zoomChange, _ ->
                                val nextZoom = (zoom * zoomChange).coerceIn(
                                    GenreExplorerSpec.MIN_ZOOM.toFloat(),
                                    GenreExplorerSpec.MAX_ZOOM.toFloat(),
                                )
                                zoom = nextZoom
                                val damping = GenreExplorerSpec.PAN_DAMPING.toFloat()
                                val (nx, ny) = clampPan(
                                    (pan.x + panChange.x * damping).toDouble(),
                                    (pan.y + panChange.y * damping).toDouble(),
                                )
                                pan = Offset(nx.toFloat(), ny.toFloat())
                            }
                        }
                        .testTag("genre-map-inner"),
                ) {
                    map.values.forEach { bubble ->
                        val screen = mapToScreen(
                            bubble = bubble,
                            zoom = zoom,
                            panX = pan.x,
                            panY = pan.y,
                            viewport = viewport,
                        )
                        val bubbleSize = screen.size.toFloat().coerceAtLeast(24f)
                        Box(
                            modifier = Modifier
                                .offset(x = screen.left.toFloat().dp, y = screen.top.toFloat().dp)
                                .size(bubbleSize.dp)
                                .graphicsLayer { alpha = genreBubbleOpacity(bubble.energy) }
                                .clip(CircleShape)
                                .border(2.dp, PulseColors.ink, CircleShape)
                                .background(PulseColors.paper, CircleShape)
                                .clickable { onPlayGenre(bubble.genre) }
                                .testTag("genre-${bubble.genre}")
                                .semantics {
                                    contentDescription = "Play ${bubble.genre}"
                                    role = Role.Button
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
                                if (loadingGenre == bubble.genre) {
                                    MonoText(
                                        text = "…",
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
