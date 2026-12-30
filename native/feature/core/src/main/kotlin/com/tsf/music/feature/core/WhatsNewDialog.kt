package com.tsf.music.feature.core

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tsf.music.core.designsystem.Brutal
import com.tsf.music.core.designsystem.MonoText
import com.tsf.music.core.designsystem.PulseColors
import com.tsf.music.core.designsystem.PulseTypeStyles
import com.tsf.music.core.designsystem.hardShadow
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * F10 overlay storage seam. Synchronous for the deterministic model code and
 * storage adapters; Compose hosts dispatch every read/write on
 * `Dispatchers.IO` so this seam never performs disk I/O on Main. The Android
 * implementation writes the same raw keys and preference file
 * (`tsf.store.v1`) as `TsfStore`.
 */
interface PulseOverlayStorage {
    fun get(key: String): String?
    fun set(key: String, value: String)
    fun remove(key: String)
}

class SharedPreferencesOverlayStorage(
    context: Context,
    prefsName: String = "tsf.store.v1",
) : PulseOverlayStorage {
    private val prefs = context.applicationContext
        .getSharedPreferences(prefsName, Context.MODE_PRIVATE)

    override fun get(key: String): String? = prefs.getString(key, null)

    override fun set(key: String, value: String) {
        prefs.edit().putString(key, value).apply()
    }

    override fun remove(key: String) {
        prefs.edit().remove(key).apply()
    }
}

/** Exact copy/keys from `src/components/WhatsNewDialog.tsx` (F10/F11). */
object WhatsNewSpec {
    const val SEEN_KEY = "tsf.whatsNew.v5_3_0"
    const val DISMISSED_KEY = "tsf.whatsNewDismissed"
    const val KICKER = "MORNING EDITION · EXTRA"
    const val TITLE = "What's new"
    const val VERSION_LINE = "TSF MUSIC 5.3.0 — SPOTIFY RE INTELLIGENCE & AUDIO LIFT"
    const val CTA_LABEL = "START READING ▸"
    const val SHEET_MAX_WIDTH_DP = 360
    const val SCROLL_MAX_HEIGHT_DP = 380
    const val SHADOW_DP = 8
    const val BACKDROP_ALPHA = 0.55f

    val CHANGES: List<String> = listOf(
        "ALBUMS PLAY LIKE ALBUMS — loudness normalization now has an ALBUM MODE: every track on one record gets the same gain from the album's average loudness, so the quiet ballad stays quieter than the loud closer exactly as the mastering engineer intended. Powered by a re-baked knowledge table that now carries loudness, tempo and acoustic fingerprints for 71,750 songs.",
        "SHUFFLE THAT ACTUALLY SHUFFLES — the queue reorder is now an artist-SPREADING shuffle (the model Spotify itself moved to after users complained of artist clustering): same-artist back-to-back is engineered to zero while the order stays random-feeling, and it's seeded so it never repeats a fluke.",
        "IT RETREATS WHEN YOU SAY NO — skip two Smart Shuffle recommendations in a row and the mixer backs off: fewer, safer picks that sit closer to your session's energy until one of them earns a full listen.",
        "HOME LEARNS YOUR SHELVES — the AI shelves (The Weekly Crate, Daily Mixes, On The Rise, Because You Listened) are ordered by a tiny on-device bandit that learns which shelf YOU open at which time of day, and its older evidence fades with a 30-day half-life so last month's taste can't outvote this week's.",
        "FASTER FIRST BEAT + SMOOTHER LAST BEAT — the next track's connection is pre-warmed with a 64 kB head request the moment it resolves (Spotify's own instant-start trick, on-device), and the crossfade now follows the equal-power DJ curve — no more volume cliff when the fade kicks in.",
        "THE LYRICS ARE LISTENING BACK — finish a song with the Sing Along view open for half of it and that artist quietly earns a little more of your home feed. Attention, recorded honestly — nothing leaves the device.",
        "As always: zero servers, zero accounts, zero telemetry — every bit of intelligence runs on your phone.",
    )
}

object WhatsNewModel {
    fun shouldShow(storage: PulseOverlayStorage): Boolean =
        storage.get(WhatsNewSpec.SEEN_KEY).isNullOrEmpty()

    fun markSeen(storage: PulseOverlayStorage) {
        storage.set(WhatsNewSpec.SEEN_KEY, "1")
    }

    fun dismiss(storage: PulseOverlayStorage, nowMs: Long) {
        storage.set(WhatsNewSpec.DISMISSED_KEY, nowMs.toString())
    }
}

/**
 * One-time PULSE broadsheet bulletin (port of `WhatsNewDialog.tsx`).
 * Shown exactly once per release key; the CTA stays outside the scroll
 * region so it can never be pushed off-screen.
 */
@Composable
fun WhatsNewDialog(
    storage: PulseOverlayStorage,
    modifier: Modifier = Modifier,
    nowMs: () -> Long = System::currentTimeMillis,
    onClose: () -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    var visible by remember(storage) { mutableStateOf(false) }
    LaunchedEffect(storage) {
        val shouldShow = withContext(Dispatchers.IO) {
            if (WhatsNewModel.shouldShow(storage)) {
                WhatsNewModel.markSeen(storage)
                true
            } else {
                false
            }
        }
        if (shouldShow) visible = true
    }
    if (!visible) return

    fun close() {
        if (!visible) return
        visible = false
        val dismissedAt = nowMs()
        scope.launch {
            withContext(Dispatchers.IO) { WhatsNewModel.dismiss(storage, dismissedAt) }
            onClose()
        }
    }

    BackHandler(enabled = visible) { close() }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(PulseColors.ink.copy(alpha = WhatsNewSpec.BACKDROP_ALPHA))
            .padding(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = WhatsNewSpec.SHEET_MAX_WIDTH_DP.dp)
                .hardShadow(offset = WhatsNewSpec.SHADOW_DP.dp, color = PulseColors.ink)
                .background(PulseColors.paper)
                .border(2.dp, PulseColors.ink)
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.padding(bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(Modifier.size(7.dp).background(PulseColors.orange))
                MonoText(
                    text = WhatsNewSpec.KICKER,
                    size = 9.5.sp,
                    bold = true,
                    color = PulseColors.ink60,
                    letterSpacing = 2.sp,
                )
            }
            Text(
                text = WhatsNewSpec.TITLE.uppercase(Locale.ROOT),
                color = PulseColors.ink,
                style = PulseTypeStyles.heroDisplay.copy(fontSize = 26.sp, lineHeight = 27.sp),
            )
            MonoText(
                text = WhatsNewSpec.VERSION_LINE,
                size = 10.sp,
                bold = true,
                color = PulseColors.orangeDeep,
                letterSpacing = 1.sp,
                modifier = Modifier.padding(bottom = 6.dp),
            )
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = WhatsNewSpec.SCROLL_MAX_HEIGHT_DP.dp)
                    .verticalScroll(rememberScrollState())
                    .drawBehind {
                        drawLine(
                            color = Color(0xFF161513),
                            start = Offset(0f, 0f),
                            end = Offset(size.width, 0f),
                            strokeWidth = 1.5.dp.toPx(),
                        )
                    }
                    .padding(top = 14.dp, bottom = 20.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                WhatsNewSpec.CHANGES.forEach { change ->
                    Row(
                        modifier = Modifier.padding(horizontal = 2.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Box(Modifier.padding(top = 6.dp).size(6.dp).background(PulseColors.orange))
                        Text(
                            text = change,
                            color = PulseColors.ink,
                            style = PulseTypeStyles.body.copy(
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                                lineHeight = 19.sp,
                            ),
                        )
                    }
                }
            }
            Brutal(
                onClick = { close() },
                onInk = true,
                shadow = 3.dp,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 6.dp)
                    .testTag(PulseTestTags.WHATS_NEW_CONTINUE),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(PulseColors.ink)
                        .padding(vertical = 14.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    MonoText(
                        text = WhatsNewSpec.CTA_LABEL,
                        size = 11.sp,
                        bold = true,
                        color = PulseColors.acid,
                        letterSpacing = 2.sp,
                    )
                }
            }
        }
    }
}
