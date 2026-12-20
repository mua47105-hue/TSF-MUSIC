package com.tsf.music.feature.core

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.animateFloat
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import com.tsf.music.core.designsystem.CssColor
import kotlin.math.cos
import kotlin.math.floor

/** Pure Aura motion spec — exact port of `src/theme/aura.ts` + AURA constants (F16). */
data class AuraMotion(
    val pulseMs: Int,
    val minGlow: Double,
    val maxGlow: Double,
)

enum class AuraMode(val wire: String) {
    FULL("full"),
    CALM("calm"),
    FROZEN("frozen"),
}

object AuraSpec {
    const val SLOW_PULSE_MS = 5200
    const val FAST_PULSE_MS = 2100
    const val MIN_GLOW = 0.14
    const val MAX_GLOW = 0.34
    const val DATA_SAVER_CALMS = true
    const val LAYER_COUNT = 3
    const val CALM_SCALE = 2
    const val PHASE_DIVISOR = 3.0
    val FROZEN_OPACITIES: List<Double> = listOf(0.5, 0.2, 0.8)

    fun auraMotion(energy: Double?): AuraMotion {
        val e = if (energy != null && energy.isFinite()) {
            energy.coerceIn(0.0, 1.0)
        } else {
            0.0
        }
        val span = SLOW_PULSE_MS - FAST_PULSE_MS
        val pulse = floor(SLOW_PULSE_MS - e * span + 0.5).toInt()
        return AuraMotion(
            pulseMs = pulse,
            minGlow = MIN_GLOW,
            maxGlow = MIN_GLOW + (MAX_GLOW - MIN_GLOW) * (0.4 + 0.6 * e),
        )
    }

    fun auraMode(reduceMotion: Boolean, dataSaver: Boolean): AuraMode = when {
        reduceMotion -> AuraMode.FROZEN
        dataSaver && DATA_SAVER_CALMS -> AuraMode.CALM
        else -> AuraMode.FULL
    }

    fun scaleFor(mode: AuraMode): Int = if (mode == AuraMode.CALM) CALM_SCALE else 1

    fun effectivePulseMs(motion: AuraMotion, mode: AuraMode): Int =
        motion.pulseMs * scaleFor(mode)

    fun halfCycleMs(motion: AuraMotion, mode: AuraMode): Int =
        floor(effectivePulseMs(motion, mode) / 2.0 + 0.5).toInt()

    fun phaseOffsetMs(motion: AuraMotion, mode: AuraMode): Int =
        floor((motion.pulseMs * scaleFor(mode)) / PHASE_DIVISOR + 0.5).toInt()

    /** Opacity of layer [layer] at normalized loop progress [progress] (0..1). */
    fun layerOpacity(motion: AuraMotion, mode: AuraMode, layer: Int, progress: Float): Double {
        if (mode == AuraMode.FROZEN) return FROZEN_OPACITIES[layer % LAYER_COUNT]
        val shifted = progress.toDouble() + layer.toDouble() / LAYER_COUNT.toDouble()
        val wave = 0.5 - cos(2.0 * Math.PI * shifted) / 2.0
        return motion.minGlow + (motion.maxGlow - motion.minGlow) * wave
    }

    fun layerColors(palette: DynamicPalette): List<List<Pair<Float, String>>> = listOf(
        listOf(
            0f to PaletteEngine.withAlpha(palette.deep, 0.9),
            0.5f to PaletteEngine.withAlpha(palette.dominant, 0.25),
            1f to "rgba(0,0,0,0)",
        ),
        listOf(
            0f to "rgba(0,0,0,0)",
            0.5f to PaletteEngine.withAlpha(palette.vibrant, 0.22),
            1f to "rgba(0,0,0,0)",
        ),
        listOf(
            0f to "rgba(0,0,0,0)",
            1f to PaletteEngine.withAlpha(palette.glow, 0.16),
        ),
    )
}

/**
 * The living backdrop: exactly 3 gradient layers animating ONLY opacity.
 * Reduce-motion renders a static wash (no infinite transition is created);
 * data saver doubles the period; layers phase-offset by period/3.
 */
@Composable
fun AuraVisualizer(
    palette: DynamicPalette,
    energy: Double?,
    dataSaver: Boolean,
    reduceMotion: Boolean,
    modifier: Modifier = Modifier,
) {
    val motion = AuraSpec.auraMotion(energy)
    val mode = AuraSpec.auraMode(reduceMotion, dataSaver)
    Box(modifier = modifier.fillMaxSize().testTag(PulseTestTags.AURA_VISUALIZER)) {
        if (mode == AuraMode.FROZEN) {
            for (layer in 0 until AuraSpec.LAYER_COUNT) {
                AuraLayer(
                    palette = palette,
                    layer = layer,
                    alpha = AuraSpec.FROZEN_OPACITIES[layer],
                )
            }
        } else {
            val transition = rememberInfiniteTransition(label = "aura")
            val progress by transition.animateFloat(
                initialValue = 0f,
                targetValue = 1f,
                animationSpec = infiniteRepeatable(
                    animation = tween(
                        durationMillis = AuraSpec.effectivePulseMs(motion, mode),
                        easing = LinearEasing,
                    ),
                    repeatMode = RepeatMode.Restart,
                ),
                label = "auraProgress",
            )
            for (layer in 0 until AuraSpec.LAYER_COUNT) {
                AuraLayer(
                    palette = palette,
                    layer = layer,
                    alpha = AuraSpec.layerOpacity(motion, mode, layer, progress),
                )
            }
        }
    }
}

@Composable
private fun AuraLayer(palette: DynamicPalette, layer: Int, alpha: Double) {
    val stops = AuraSpec.layerColors(palette)[layer]
    val colorStops = stops.map { (position, css) -> position to CssColor.parse(css) }.toTypedArray()
    val start: Offset
    val end: Offset
    when (layer) {
        0 -> {
            start = Offset(0.2f, 0f)
            end = Offset(0.8f, 1f)
        }
        1 -> {
            start = Offset(1f, 0.1f)
            end = Offset(0f, 0.9f)
        }
        else -> {
            start = Offset(0.5f, 0.55f)
            end = Offset(0.5f, 1f)
        }
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .graphicsLayer { this.alpha = alpha.toFloat() }
            .drawBehind {
                drawRect(
                    brush = Brush.linearGradient(
                        colorStops = colorStops,
                        start = Offset(start.x * size.width, start.y * size.height),
                        end = Offset(end.x * size.width, end.y * size.height),
                    ),
                )
            },
    )
}

/** Compose color helper for the slice constants (kept here to avoid unused import churn elsewhere). */
internal fun colorOfCss(css: String): Color = CssColor.parse(css)
