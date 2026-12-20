package com.tsf.music.feature.core

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tsf.music.core.designsystem.Brutal
import com.tsf.music.core.designsystem.MonoText
import com.tsf.music.core.designsystem.OutlineText
import com.tsf.music.core.designsystem.PulseColors
import com.tsf.music.core.designsystem.PulseTypeStyles
import kotlinx.coroutines.delay

/**
 * Premium — PULSE subscription bulletin (F28).
 *
 * Giant outlined display title, honest "TSF MUSIC IS FREE" headline, the five
 * included rows, an ink CTA whose confirmation is the truth (one month free
 * unlocked), fine print, and the audit path.
 */
@Composable
fun PremiumScreen(
    onBack: () -> Unit = {},
    onAudit: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    var toast by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(toast) {
        if (toast != null) {
            delay(2600L)
            toast = null
        }
    }

    Box(modifier = modifier.fillMaxSize().background(PulseColors.paper)) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(bottom = 90.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 18.dp).padding(top = 14.dp),
            ) {
                Brutal(
                    onClick = onBack,
                    shadow = 0.dp,
                    pressOffset = 1.dp,
                    modifier = Modifier
                        .size(38.dp)
                        .testTag("premium-back")
                        .border(2.dp, PulseColors.ink)
                        .background(PulseColors.paper),
                ) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text("‹", color = PulseColors.ink, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 36.dp)
                    .padding(top = 10.dp, bottom = 18.dp)
                    .border(0.dp, PulseColors.ink),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.padding(bottom = 10.dp),
                ) {
                    Box(Modifier.size(7.dp).background(PulseColors.orange))
                    MonoText(
                        text = PremiumSpec.KICKER,
                        size = 9.5.sp,
                        bold = true,
                        color = PulseColors.ink60,
                        letterSpacing = 1.8.sp,
                    )
                }
                OutlineText(
                    text = PremiumSpec.TITLE.uppercase(),
                    outline = 1.8.dp,
                    style = PulseTypeStyles.heroDisplay.copy(
                        fontSize = 52.sp,
                        lineHeight = 54.sp,
                        letterSpacing = (-0.5).sp,
                    ),
                )
                MonoText(
                    text = PremiumSpec.HEADLINE,
                    size = 11.sp,
                    color = PulseColors.ink60,
                    letterSpacing = 0.4.sp,
                    modifier = Modifier.padding(top = 12.dp),
                )
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 18.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    MonoText(
                        text = "INCLUDED IN TSF MUSIC",
                        size = 9.5.sp,
                        bold = true,
                        color = PulseColors.ink60,
                        letterSpacing = 2.2.sp,
                    )
                    Box(Modifier.weight(1f).height(2.dp).background(PulseColors.ink))
                }
                PremiumSpec.FEATURES.forEach { feature ->
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(20.dp)
                                .border(1.5.dp, PulseColors.ink)
                                .background(PulseColors.acid),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text("✓", color = PulseColors.ink, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        }
                        Text(
                            text = feature,
                            color = PulseColors.ink,
                            style = PulseTypeStyles.body.copy(fontSize = 13.5.sp),
                        )
                    }
                }

                Brutal(
                    onClick = { toast = PremiumSpec.CTA_NOTICE },
                    onInk = true,
                    shadow = 4.dp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp)
                        .background(PulseColors.ink)
                        .testTag("premium-cta")
                        .padding(vertical = 14.dp),
                ) {
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        MonoText(
                            text = PremiumSpec.CTA,
                            size = 11.5.sp,
                            bold = true,
                            color = PulseColors.acid,
                            letterSpacing = 2.sp,
                        )
                    }
                }

                MonoText(
                    text = PremiumSpec.FINE_PRINT,
                    size = 9.sp,
                    color = PulseColors.ink40,
                    letterSpacing = 0.5.sp,
                    modifier = Modifier.padding(top = 2.dp),
                )

                Brutal(
                    onClick = onAudit,
                    shadow = 3.dp,
                    modifier = Modifier
                        .padding(top = 4.dp)
                        .border(1.5.dp, PulseColors.ink)
                        .background(PulseColors.paper)
                        .testTag("premium-audit")
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                ) {
                    MonoText(
                        text = "◉ ${PremiumSpec.AUDIT}",
                        size = 10.sp,
                        bold = true,
                        color = PulseColors.ink,
                        letterSpacing = 1.sp,
                    )
                }
            }
        }
        PulseToastHost(
            message = toast,
            modifier = Modifier.align(Alignment.BottomCenter).padding(horizontal = 16.dp, vertical = 98.dp),
        )
    }
}
