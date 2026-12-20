package com.tsf.music.feature.core

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.tsf.music.core.designsystem.PulseColors

/**
 * Parallax motion spec — exact port of `src/components/ParallaxArtwork.tsx`
 * + PARALLAX constants (`src/ai/core/constants.ts`) (F27).
 *
 * Drift: translateY = clamp(scrollY × 0.15, −20, +20) dp.
 * Gates: visible ∧ ¬reduceMotion ∧ ¬dataSaver — all live, never boot-frozen.
 */
object ParallaxSpec {
    const val FACTOR = 0.15
    const val CAP_DP = 20.0
    const val EDGE_SCROLL_DP = CAP_DP / FACTOR
    const val ITEM_VISIBLE_PERCENT_THRESHOLD = 15
    const val BORDER_DP = 1.5

    fun parallaxMode(reduceMotion: Boolean, dataSaver: Boolean, visible: Boolean): Boolean =
        visible && !reduceMotion && !dataSaver

    fun parallaxOffset(scrollYDp: Double): Double {
        val raw = scrollYDp * FACTOR
        return raw.coerceIn(-CAP_DP, CAP_DP)
    }
}

/**
 * UI-thread scroll accumulator for LazyColumn lists. Reads happen inside
 * `graphicsLayer` blocks, so scrolling invalidates layers only — no
 * coroutine frame loop, no recomposition per scroll event.
 */
class ParallaxScrollState {
    var scrollPx by mutableFloatStateOf(0f)
        private set

    val connection: NestedScrollConnection = object : NestedScrollConnection {
        override fun onPostScroll(
            consumed: Offset,
            available: Offset,
            source: NestedScrollSource,
        ): Offset {
            // Compose reports finger-down drag as positive consumed.y; RN's
            // contentOffset.y (and parallax scrollY) grows positive when the
            // content scrolls down.
            if (consumed.y != 0f) scrollPx -= consumed.y
            return Offset.Zero
        }
    }
}

@Composable
fun rememberParallaxScrollState(): ParallaxScrollState = remember { ParallaxScrollState() }

/**
 * Keys whose on-screen overlap meets the 15% viewability threshold —
 * Compose's equivalent of RN's `itemVisiblePercentThreshold`.
 */
fun LazyListState.visibleParallaxKeys(
    thresholdPercent: Int = ParallaxSpec.ITEM_VISIBLE_PERCENT_THRESHOLD,
): Set<Any> {
    val info = layoutInfo
    val start = info.viewportStartOffset
    val end = info.viewportEndOffset
    if (end <= start) return emptySet()
    return info.visibleItemsInfo.mapNotNull { item ->
        val size = item.size
        if (size <= 0) return@mapNotNull null
        val overlap = (minOf(item.offset + size, end) - maxOf(item.offset, start)).coerceAtLeast(0)
        if (overlap * 100 >= size * thresholdPercent) item.key else null
    }.toSet()
}

/**
 * Cover with native-driver-equivalent parallax drift. When any gate is
 * closed (invisible row, Reduce Motion, Data Saver) or no scroll source is
 * handed in, renders the plain `ArtworkTile` — bit-identical fallback.
 *
 * Active: the inner art is oversized by 2×cap and clipped by the bordered
 * frame, so a ±20 dp drift never reveals an edge.
 */
@Composable
fun ParallaxArtwork(
    seed: String,
    size: Dp,
    modifier: Modifier = Modifier,
    label: String? = null,
    circular: Boolean = false,
    bordered: Boolean = true,
    scrollYDp: (() -> Float)? = null,
    visible: Boolean = true,
    reduceMotion: Boolean = false,
    dataSaver: Boolean = false,
) {
    val scrollYFn = scrollYDp
    if (scrollYFn == null || !ParallaxSpec.parallaxMode(reduceMotion, dataSaver, visible)) {
        ArtworkTile(
            seed = seed,
            size = size,
            modifier = modifier.testTag(PulseTestTags.PARALLAX_PLAIN),
            label = label,
            circular = circular,
            bordered = bordered,
        )
        return
    }
    val cap = ParallaxSpec.CAP_DP.dp
    val innerSize = size + cap * 2
    Box(
        modifier = modifier
            .requiredSize(size)
            .clipToBounds()
            .background(PulseColors.paper2)
            .then(if (bordered) Modifier.border(ParallaxSpec.BORDER_DP.dp, PulseColors.ink) else Modifier)
            .testTag(PulseTestTags.PARALLAX_FRAME),
        contentAlignment = Alignment.TopStart,
    ) {
        Box(
            modifier = Modifier
                .requiredSize(innerSize)
                .graphicsLayer {
                    val drift = ParallaxSpec.parallaxOffset(scrollYFn().toDouble()).toFloat()
                    translationX = -cap.toPx()
                    translationY = -cap.toPx() + drift.dp.toPx()
                }
                .testTag(PulseTestTags.PARALLAX_INNER),
        ) {
            ArtworkTile(
                seed = seed,
                size = innerSize,
                bordered = false,
                circular = false,
                label = label,
            )
        }
    }
}
