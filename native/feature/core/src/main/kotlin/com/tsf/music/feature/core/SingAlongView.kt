package com.tsf.music.feature.core

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tsf.music.core.audio.LrcLine
import com.tsf.music.core.audio.activeLrcIndex
import com.tsf.music.core.audio.kineticLineSpec
import com.tsf.music.core.audio.kineticScrollTarget
import com.tsf.music.core.designsystem.CssColor
import com.tsf.music.core.designsystem.PulseColors
import com.tsf.music.core.designsystem.PulseFonts
import kotlin.math.roundToInt

/**
 * SingAlong card — port of `src/components/SingAlong.tsx` (F24 lyrics card /
 * the shared kinetic typography contract). The pure timeline math is owned by
 * `:core:audio` (`parseLrc`, `activeLrcIndex`, `kineticLineSpec`,
 * `kineticScrollTarget`); this layer only paints the fixed-height viewport
 * (190dp, uniform 40dp rows, active line 24sp in the palette glow tint,
 * inactive 14sp at 0.38 opacity), auto-scrolls when the active line changes,
 * and seeks to a tapped line's timestamp in seconds.
 */
object SingAlongViewSpec {
    const val VIEW_HEIGHT_DP = 190
    const val SCROLL_TAG = "singalong-scroll"
    const val ACTIVE_ROW_TAG = "singalong-active"
    const val BOTTOM_BREATHING_DP = 75

    fun lineTag(index: Int): String = "singalong-line-$index"
}

@Composable
fun SingAlongCard(
    lines: List<LrcLine>,
    positionMs: Long,
    tint: String?,
    onSeek: (Double) -> Unit,
    modifier: Modifier = Modifier,
) {
    val activeIdx = activeLrcIndex(lines, positionMs)
    val scrollState = rememberScrollState()
    val density = LocalDensity.current
    val viewportPx = with(density) { SingAlongViewSpec.VIEW_HEIGHT_DP.dp.roundToPx() }
    val activeTint = remember(tint) { tint?.let { CssColor.parse(it) } }

    // Auto-scroll only when the active line changes, matching SingAlong.tsx.
    LaunchedEffect(activeIdx, viewportPx) {
        if (activeIdx >= 0) {
            scrollState.animateScrollTo(
                kineticScrollTarget(activeIdx, viewportPx).roundToInt().coerceAtLeast(0),
            )
        }
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .height(SingAlongViewSpec.VIEW_HEIGHT_DP.dp)
            .verticalScroll(scrollState)
            .testTag(SingAlongViewSpec.SCROLL_TAG),
    ) {
        lines.forEachIndexed { index, line ->
            val active = index == activeIdx
            val spec = kineticLineSpec(active, tint)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(spec.lineHeight.dp)
                    .testTag(
                        if (active) SingAlongViewSpec.ACTIVE_ROW_TAG else SingAlongViewSpec.lineTag(index),
                    )
                    .graphicsLayer { alpha = spec.opacity.toFloat() }
                    .clickable { onSeek(line.tMs / 1000.0) },
                contentAlignment = Alignment.CenterStart,
            ) {
                Text(
                    text = line.text,
                    color = when {
                        active -> activeTint ?: PulseColors.ink
                        else -> PulseColors.ink40
                    },
                    fontFamily = PulseFonts.archivo,
                    fontSize = spec.fontSize.sp,
                    lineHeight = spec.lineHeight.sp,
                    letterSpacing = 0.2.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        // Bottom breathing room so the last line can center too (TS 75px).
        Spacer(Modifier.height(SingAlongViewSpec.BOTTOM_BREATHING_DP.dp))
    }
}
