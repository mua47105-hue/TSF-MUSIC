package com.tsf.music.feature.ai

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tsf.music.core.designsystem.MonoText
import com.tsf.music.core.designsystem.OutlineText
import com.tsf.music.core.designsystem.PulseColors
import com.tsf.music.core.designsystem.PulseTypeStyles

/**
 * Premium (F28) — PULSE subscription bulletin.
 *
 * Ported from `src/screens/PremiumScreen.tsx`: giant display headline,
 * honest "EVERYTHING UNLOCKED. NOTHING TO PAY — TSF MUSIC IS FREE."
 * copy, 5 acid-check feature rows, ink CTA that honestly confirms the
 * free unlock, fine print, and SEE YOUR SOUND → The Audit.
 */
@Composable
fun PremiumScreen(
    onBack: () -> Unit,
    onOpenStats: () -> Unit = {},
    onToast: (String) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    AiScreenSurface(modifier = modifier) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AiBackButton(onBack = onBack, tag = "premium-back")
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(bottom = 140.dp),
        ) {
            // ── hero ──
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 18.dp)
                    .padding(top = 6.dp, bottom = 18.dp),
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
                        text = PremiumSpec.EDITION,
                        size = 9.5.sp,
                        color = PulseColors.ink60,
                        bold = true,
                        letterSpacing = 1.8.sp,
                    )
                }
                OutlineText(
                    text = PremiumSpec.TITLE.uppercase(),
                    modifier = Modifier.padding(top = 10.dp),
                    outline = 1.8.dp,
                    strokeColor = PulseColors.ink,
                    style = PulseTypeStyles.heroDisplay.copy(fontSize = 52.sp, lineHeight = 54.sp),
                )
                MonoText(
                    text = PremiumSpec.HONEST_COPY,
                    modifier = Modifier.padding(top = 12.dp),
                    size = 11.sp,
                    color = PulseColors.ink60,
                    letterSpacing = 0.4.sp,
                )
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 18.dp)
                    .background(PulseColors.ink)
                    .padding(vertical = 1.dp),
            )

            // ── body ──
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                AiSectionLabel(text = PremiumSpec.INCLUDED_LABEL)

                BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                    val columns = adaptiveFeatureColumns(maxWidth.value)
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        chunkRows(PremiumSpec.FEATURES, columns).forEach { row ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                row.forEach { feature ->
                                    FeatureRow(
                                        text = feature,
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                                repeat(columns - row.size) {
                                    Box(modifier = Modifier.weight(1f))
                                }
                            }
                        }
                    }
                }

                AiButton(
                    text = PremiumSpec.CTA_LABEL,
                    onClick = { onToast(PremiumSpec.CTA_TOAST) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp)
                        .testTag("premium-cta"),
                    onInk = true,
                    shadow = 4.dp,
                )

                MonoText(
                    text = PremiumSpec.FINE_PRINT,
                    size = 9.sp,
                    color = PulseColors.ink40,
                    letterSpacing = 0.6.sp,
                )

                AiButton(
                    text = PremiumSpec.SOUND_LABEL,
                    onClick = onOpenStats,
                    modifier = Modifier.testTag("premium-sound-btn"),
                    shadow = 3.dp,
                )
            }
        }
    }
}

@Composable
private fun FeatureRow(text: String, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier.padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            modifier = Modifier
                .size(20.dp)
                .background(PulseColors.acid)
                .border(1.5.dp, PulseColors.ink),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "✓",
                color = PulseColors.ink,
                style = PulseTypeStyles.caption.copy(fontWeight = FontWeight.Bold, fontSize = 12.sp),
            )
        }
        Text(
            text = text,
            modifier = Modifier.weight(1f),
            color = PulseColors.ink,
            style = PulseTypeStyles.body.copy(fontSize = 14.sp, fontWeight = FontWeight.W600),
        )
    }
}
