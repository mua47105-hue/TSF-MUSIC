package com.tsf.music.feature.core

import android.view.HapticFeedbackConstants
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.StartOffset
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.SemanticsPropertyReceiver
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tsf.music.core.designsystem.Brutal
import com.tsf.music.core.designsystem.CssColor
import com.tsf.music.core.designsystem.MonoText
import com.tsf.music.core.designsystem.PulseColors
import com.tsf.music.core.designsystem.PulseFonts
import com.tsf.music.core.designsystem.PulseTypeStyles
import com.tsf.music.core.designsystem.hardShadow
import com.tsf.music.core.designsystem.orangeShadow
import com.tsf.music.core.model.Track

/**
 * PressableScale micro-interaction ported from `src/components/PressableScale.tsx`:
 * press compresses to 0.965 over 110ms, release springs back (RN Animated.spring
 * speed 22 / bounciness 6), optional light haptic on press-in. Unlike Brutal,
 * this surface scales rather than offsetting over its shadow.
 */
object PressScaleSpec {
    const val SCALE_TO = 0.965f
    const val PRESS_IN_MS = 110
    const val SPRING_SPEED = 22
    const val SPRING_BOUNCINESS = 6

    fun target(pressed: Boolean, enabled: Boolean = true, scaleTo: Float = SCALE_TO): Float =
        if (pressed && enabled) scaleTo else 1f
}

/** Semantics read-out for the PressableScale compression (test lock). */
internal val PulsePressScaleKey = SemanticsPropertyKey<Float>("PulsePressScale")
private var SemanticsPropertyReceiver.pulsePressScale by PulsePressScaleKey

@Composable
fun PulsePressableScale(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    haptic: Boolean = false,
    scaleTo: Float = PressScaleSpec.SCALE_TO,
    content: @Composable BoxScope.() -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val active = pressed && enabled
    val scale by animateFloatAsState(
        targetValue = PressScaleSpec.target(pressed, enabled, scaleTo),
        animationSpec = if (active) {
            tween(durationMillis = PressScaleSpec.PRESS_IN_MS)
        } else {
            spring(
                dampingRatio = Spring.DampingRatioMediumBouncy,
                stiffness = Spring.StiffnessMediumLow,
            )
        },
        label = "pulsePressScale",
    )
    val view = LocalView.current
    LaunchedEffect(active, haptic) {
        if (active && haptic) {
            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        }
    }
    Box(
        modifier = modifier
            .semantics { pulsePressScale = scale }
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = enabled,
                onClick = onClick,
            ),
    ) {
        Box(
            modifier = Modifier.graphicsLayer {
                scaleX = scale
                scaleY = scale
            },
            content = content,
        )
    }
}

/**
 * PULSE sheet presentation motion from `docs/PULSE-REDESIGN.md`: 400–500ms
 * cubic-bezier(.3,.9,.3,1) (the RN `Easing.bezier(.3,.9,.3,1)` approximation),
 * transform/opacity only with no blur.
 */
object SheetMotionSpec {
    const val MIN_DURATION_MS = 400
    const val MAX_DURATION_MS = 500
    const val DURATION_MS = 450
    const val CURVE_X1 = 0.3f
    const val CURVE_Y1 = 0.9f
    const val CURVE_X2 = 0.3f
    const val CURVE_Y2 = 1f
    val Curve = CubicBezierEasing(CURVE_X1, CURVE_Y1, CURVE_X2, CURVE_Y2)
}

/** Semantics read-out for sheet transition progress (0f hidden → 1f shown). */
internal val PulseSheetProgressKey = SemanticsPropertyKey<Float>("PulseSheetProgress")
private var SemanticsPropertyReceiver.pulseSheetProgress by PulseSheetProgressKey

/**
 * Animated sheet host: slides up from the bottom (queue) or fades (sleep /
 * focus) using the PULSE bezier, keeps content composed through exit, and
 * removes it once the 450ms transition settles.
 */
@Composable
fun PulseSheet(
    visible: Boolean,
    modifier: Modifier = Modifier,
    slideFromBottom: Boolean = true,
    content: @Composable () -> Unit,
) {
    val progress by animateFloatAsState(
        targetValue = if (visible) 1f else 0f,
        animationSpec = tween(
            durationMillis = SheetMotionSpec.DURATION_MS,
            easing = SheetMotionSpec.Curve,
        ),
        label = "pulseSheet",
    )
    if (visible || progress > 0f) {
        Box(
            modifier = modifier
                .graphicsLayer {
                    val eased = progress
                    alpha = if (slideFromBottom) 1f else eased
                    translationY = if (slideFromBottom) (1f - eased) * size.height else 0f
                }
                .semantics { pulseSheetProgress = progress },
        ) {
            content()
        }
    }
}

/** Deterministic brutalist artwork tile painted from the palette engine. */
@Composable
fun ArtworkTile(
    seed: String,
    size: Dp,
    modifier: Modifier = Modifier,
    palette: DynamicPalette? = null,
    fill: Color? = null,
    circular: Boolean = false,
    bordered: Boolean = true,
    label: String? = null,
    shadow: Dp = 0.dp,
) {
    val p = palette ?: PaletteEngine.fallbackPalette(seed)
    val shape = if (circular) CircleShape else RoundedCornerShape(0.dp)
    val base = fill
    val content: @Composable () -> Unit = {
        Box(
            modifier = modifier
                .then(if (shadow > 0.dp) Modifier.hardShadow(shadow) else Modifier)
                .size(size)
                .clip(shape)
                .then(if (bordered) Modifier.border(2.dp, PulseColors.ink, shape) else Modifier)
                .background(if (base != null) base else Color.Transparent)
                .drawBehind {
                    if (base == null) {
                        drawRect(
                            brush = Brush.linearGradient(
                                colors = listOf(
                                    CssColor.parse(p.deep),
                                    CssColor.parse(p.wash),
                                    CssColor.parse(p.glow),
                                ),
                            ),
                        )
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            val text = label ?: seed.trim().take(1).uppercase().ifEmpty { "♪" }
            Text(
                text = text,
                color = if (base != null) PulseColors.ink else CssColor.parse(p.deep),
                fontFamily = PulseFonts.display,
                fontSize = (size.value * 0.34f).coerceIn(11f, 42f).sp,
                maxLines = 1,
            )
        }
    }
    content()
}

/**
 * E10 display lens: applied at render boundaries only (TrackRow, Player
 * header/artwork, share card) so playback/ledger/mini-player remain
 * provider-native. Hosts provide the lens; the default is identity.
 */
val LocalTrackDisplayLens = staticCompositionLocalOf<(Track) -> Track> { { it } }

@Composable
fun TrackRow(
    track: Track,
    index: Int,
    modifier: Modifier = Modifier,
    playing: Boolean = false,
    showIndex: Boolean = true,
    onPress: () -> Unit,
    trailing: @Composable () -> Unit = {},
) {
    val shown = LocalTrackDisplayLens.current(track)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .testTag(PulseTestTags.TRACK_ROW)
            .clickable(onClick = onPress)
            .padding(horizontal = 18.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (showIndex) {
            MonoText(
                text = (index + 1).toString().padStart(2, '0'),
                size = 10.sp,
                bold = true,
                color = PulseColors.ink40,
                modifier = Modifier.width(22.dp),
            )
        }
        ArtworkTile(seed = shown.id, size = 44.dp, label = shown.title)
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = shown.title.uppercase(),
                color = PulseColors.ink,
                style = PulseTypeStyles.title.copy(fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                MonoText(
                    text = shown.artist,
                    size = 9.5.sp,
                    color = PulseColors.ink60,
                    maxLines = 1,
                )
                if (track.explicit) {
                    MonoText("EXPLICIT", size = 8.sp, bold = true, color = PulseColors.orangeDeep)
                }
                if (track.previewOnly) {
                    MonoText("30s preview", size = 8.sp, color = PulseColors.ink40)
                }
                if (playing) {
                    EqualizerBars(playing = true, sizeDp = 10)
                }
            }
            val reason = track.reason
            if (!reason.isNullOrBlank()) {
                MonoText(
                    text = reason,
                    size = 8.5.sp,
                    color = PulseColors.orangeDeep,
                    maxLines = 1,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
        trailing()
    }
}

/**
 * Playing EQ heartbeat: 3 acid bars, 900ms loop, 200ms stagger — runs only
 * while playing (PULSE-REDESIGN motion rules).
 */
object EqualizerSpec {
    const val BAR_COUNT = 3
    const val LOOP_MS = 900
    const val HALF_CYCLE_MS = LOOP_MS / 2
    const val STAGGER_MS = 200
}

@Composable
fun EqualizerBars(
    playing: Boolean,
    sizeDp: Int = 12,
    color: Color = PulseColors.acid,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.size(sizeDp.dp, sizeDp.dp),
        verticalAlignment = Alignment.Bottom,
        horizontalArrangement = Arrangement.spacedBy(1.5.dp),
    ) {
        val heights = if (playing) listOf(0.85f, 0.55f, 1f) else listOf(0.4f, 0.25f, 0.5f)
        heights.take(EqualizerSpec.BAR_COUNT).forEachIndexed { i, fraction ->
            val phase by if (playing) {
                rememberInfiniteTransition(label = "eq$i").animateFloat(
                    initialValue = 0.35f,
                    targetValue = 1f,
                    animationSpec = infiniteRepeatable(
                        animation = tween(durationMillis = EqualizerSpec.HALF_CYCLE_MS),
                        repeatMode = RepeatMode.Reverse,
                        initialStartOffset = StartOffset(i * EqualizerSpec.STAGGER_MS),
                    ),
                    label = "eqBar$i",
                )
            } else {
                androidx.compose.runtime.remember { androidx.compose.runtime.mutableFloatStateOf(fraction) }
            }
            Box(
                modifier = Modifier
                    .width((sizeDp / 4.5f).dp)
                    .height((sizeDp * if (playing) phase else fraction).dp)
                    .background(color),
            )
        }
    }
}

@Composable
fun PulseChip(
    label: String,
    active: Boolean = false,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    tag: String? = null,
) {
    val base = modifier
        .then(if (tag != null) Modifier.testTag(tag) else Modifier)
        .border(1.5.dp, PulseColors.ink)
        .background(if (active) PulseColors.acid else PulseColors.paper)
    val content: @Composable () -> Unit = {
        MonoText(
            text = label,
            size = 10.sp,
            bold = true,
            color = PulseColors.ink,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
            maxLines = 1,
        )
    }
    if (onClick != null) {
        Brutal(
            onClick = onClick,
            modifier = base,
            shadow = 2.dp,
            haptic = false,
            content = { content() },
        )
    } else {
        Box(base) { content() }
    }
}

/**
 * MiniPlayer — ink bar with orange hard shadow, 38px art + EQ scrim while
 * playing, uppercase title, TUNING IN… optimistic plant, orange heart when
 * favorite, 4px acid progress line. Instant-tap logic from `miniDisplay`.
 */
@Composable
fun MiniPlayer(
    active: Track?,
    optimistic: Track?,
    isPlaying: Boolean,
    loading: Boolean,
    favoriteIds: Set<String>,
    positionMs: Long,
    durationMs: Long,
    onOpen: () -> Unit,
    onToggleLike: (Track) -> Unit,
    onTogglePlay: () -> Unit,
    onNext: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val display = miniDisplay(active, optimistic)
    val shown = display.shown ?: return
    val isFav = favoriteIds.contains(shown.id)
    val pct = if (durationMs > 0L) {
        (positionMs.toDouble() / durationMs.toDouble()).coerceIn(0.0, 1.0).toFloat()
    } else {
        0f
    }
    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp)
            .orangeShadow(MiniSpec.SHADOW_DP.dp)
            .background(PulseColors.ink)
            .testTag(PulseTestTags.MINI_PLAYER),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onOpen)
                .padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(11.dp),
        ) {
            Box(contentAlignment = Alignment.BottomEnd) {
                ArtworkTile(
                    seed = shown.id,
                    size = MiniSpec.ART_SIZE_DP.dp,
                    bordered = false,
                    label = shown.title,
                )
                if (isPlaying) {
                    Box(
                        modifier = Modifier
                            .size(MiniSpec.ART_SIZE_DP.dp)
                            .background(Color(0x8C161513)),
                        contentAlignment = Alignment.BottomEnd,
                    ) {
                        EqualizerBars(
                            playing = true,
                            sizeDp = MiniSpec.EQ_SIZE_DP,
                            modifier = Modifier.padding(end = 4.dp, bottom = 4.dp),
                        )
                    }
                }
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = shown.title.uppercase(),
                    color = PulseColors.paper,
                    style = PulseTypeStyles.title.copy(fontSize = MiniSpec.TITLE_SIZE_SP.sp),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (display.tuning) {
                    Row(
                        modifier = Modifier.testTag(PulseTestTags.MINI_TUNING),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Box(Modifier.size(6.dp).background(PulseColors.orange))
                        MonoText(
                            text = MiniSpec.TUNING_LABEL,
                            size = 9.5.sp,
                            bold = true,
                            color = PulseColors.acid,
                            letterSpacing = 1.4.sp,
                        )
                    }
                } else {
                    MonoText(
                        text = shown.artist,
                        size = 9.5.sp,
                        color = PulseColors.onInk60,
                        maxLines = 1,
                    )
                }
            }
            Box(
                modifier = Modifier
                    .testTag(PulseTestTags.MINI_LIKE)
                    .clickable { onToggleLike(shown) }
                    .padding(6.dp),
            ) {
                Text(
                    text = if (isFav) "♥" else "♡",
                    color = if (isFav) PulseColors.orange else PulseColors.onInk,
                    fontSize = 19.sp,
                )
            }
            Box(
                modifier = Modifier
                    .testTag(PulseTestTags.MINI_TOGGLE)
                    .clickable(onClick = onTogglePlay)
                    .padding(6.dp),
            ) {
                if (loading || display.tuning) {
                    Box(
                        modifier = Modifier
                            .size(18.dp)
                            .border(2.dp, PulseColors.acid, CircleShape),
                    )
                } else {
                    Text(
                        text = if (isPlaying) "❚❚" else "▶",
                        color = PulseColors.onInk,
                        fontSize = 17.sp,
                    )
                }
            }
            Box(
                modifier = Modifier
                    .testTag(PulseTestTags.MINI_NEXT)
                    .clickable(onClick = onNext)
                    .padding(6.dp),
            ) {
                Text(text = "▶▶", color = PulseColors.onInk, fontSize = 13.sp)
            }
        }
        Box(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth(pct)
                .height(MiniSpec.PROGRESS_HEIGHT_DP.dp)
                .background(PulseColors.acid),
        )
    }
}

/** Lazy-screen fallback: 44px head block + 4 shimmer rows, no fake content. */
@Composable
fun ScreenSkeleton(modifier: Modifier = Modifier) {
    val transition = rememberInfiniteTransition(label = "screenSkeleton")
    val alpha by transition.animateFloat(
        initialValue = ScreenSkeletonSpec.MIN_ALPHA,
        targetValue = ScreenSkeletonSpec.MAX_ALPHA,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = ScreenSkeletonSpec.HALF_PERIOD_MS),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "screenSkeletonAlpha",
    )
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(PulseColors.paper)
            .testTag(PulseTestTags.LAZY_SCREEN_SKELETON)
            .padding(
                horizontal = ScreenSkeletonSpec.HORIZONTAL_PADDING_DP.dp,
                vertical = ScreenSkeletonSpec.TOP_PADDING_DP.dp,
            ),
        verticalArrangement = Arrangement.spacedBy(ScreenSkeletonSpec.GAP_DP.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth(ScreenSkeletonSpec.HEAD_WIDTH_FRACTION)
                .height(ScreenSkeletonSpec.HEAD_HEIGHT_DP.dp)
                .graphicsLayer { this.alpha = alpha }
                .background(PulseColors.ink16, RoundedCornerShape(ScreenSkeletonSpec.CORNER_RADIUS_DP.dp)),
        )
        repeat(ScreenSkeletonSpec.ROW_COUNT) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(ScreenSkeletonSpec.ROW_HEIGHT_DP.dp)
                    .graphicsLayer { this.alpha = alpha }
                    .background(PulseColors.ink16, RoundedCornerShape(ScreenSkeletonSpec.CORNER_RADIUS_DP.dp)),
            )
        }
    }
}

/** Home shelf placeholder: 2×3 bordered 150px blocks shimmering at 700ms. */
@Composable
fun ShelfSkeleton(modifier: Modifier = Modifier) {
    val transition = rememberInfiniteTransition(label = "shelfSkeleton")
    val alpha by transition.animateFloat(
        initialValue = ShelfSkeletonSpec.MIN_ALPHA,
        targetValue = ShelfSkeletonSpec.MAX_ALPHA,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = ShelfSkeletonSpec.HALF_PERIOD_MS),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "shelfSkeletonAlpha",
    )
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = ShelfSkeletonSpec.HORIZONTAL_PADDING_DP.dp)
            .padding(bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(ShelfSkeletonSpec.GAP_DP.dp),
    ) {
        repeat(ShelfSkeletonSpec.ROWS) {
            Row(horizontalArrangement = Arrangement.spacedBy(ShelfSkeletonSpec.GAP_DP.dp)) {
                repeat(ShelfSkeletonSpec.COLUMNS) {
                    Box(
                        modifier = Modifier
                            .size(ShelfSkeletonSpec.BLOCK_SIZE_DP.dp)
                            .graphicsLayer { this.alpha = alpha }
                            .border(ShelfSkeletonSpec.BORDER_DP.dp, PulseColors.ink)
                            .background(PulseColors.paper2),
                    )
                }
            }
        }
    }
}

@Composable
fun GradientBackdrop(
    stops: List<Pair<Float, String>>,
    modifier: Modifier = Modifier,
) {
    val sorted = stops.sortedBy { it.first }
    val colorStops = sorted.map { (at, css) -> at.coerceIn(0f, 1f) to CssColor.parse(css) }.toTypedArray()
    Box(
        modifier = modifier.drawBehind {
            drawRect(brush = Brush.verticalGradient(colorStops = colorStops))
        },
    )
}

@Composable
fun NoticeBar(message: String?, modifier: Modifier = Modifier) {
    if (message.isNullOrBlank()) return
    Box(
        modifier = modifier
            .fillMaxWidth()
            .background(PulseColors.ink)
            .padding(horizontal = 16.dp, vertical = 10.dp),
    ) {
        MonoText(text = message, size = 9.5.sp, bold = true, color = PulseColors.acid)
    }
}

@Composable
fun SectionRuleLabel(text: String, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        MonoText(text = text, size = 9.5.sp, bold = true, color = PulseColors.ink60, letterSpacing = 2.2.sp)
        Box(Modifier.weight(1f).height(2.dp).background(PulseColors.ink))
    }
}

@Composable
fun PulseToastHost(message: String?, modifier: Modifier = Modifier) {
    if (message.isNullOrBlank()) return
    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .border(2.dp, PulseColors.ink)
            .background(PulseColors.acid)
            .padding(horizontal = 14.dp, vertical = 10.dp),
    ) {
        MonoText(text = message, size = 10.sp, bold = true, color = PulseColors.ink, maxLines = 2)
    }
}

internal fun bodyTextStyle(size: Float = 13.5f, weight: FontWeight = FontWeight.Normal) =
    PulseTypeStyles.body.copy(fontSize = size.sp, fontWeight = weight)

internal fun spacerHeight(height: Dp): String = height.toString()
