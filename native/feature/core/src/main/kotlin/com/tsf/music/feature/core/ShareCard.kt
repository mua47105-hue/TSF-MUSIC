package com.tsf.music.feature.core

import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import com.tsf.music.core.audio.LrcLine
import com.tsf.music.core.audio.activeLrcIndex
import com.tsf.music.core.designsystem.CssColor
import com.tsf.music.core.designsystem.MonoText
import com.tsf.music.core.designsystem.PulseColors
import com.tsf.music.core.designsystem.PulseFonts
import com.tsf.music.core.designsystem.hardShadow
import com.tsf.music.core.model.Track
import com.tsf.music.core.network.NetworkRuntime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * PULSE share artifact — pure spec + Compose card + capture/handoff
 * orchestrator ported from `src/share/cardSpec.ts`, `src/share/ShareCard.tsx`
 * and `src/share/share.ts` (Wave 6a).
 *
 * Native: capture the off-screen 540dp `ShareCard` into a 1080×1080 PNG and
 * hand it to the OS share sheet; any capture/image-channel failure falls back
 * to the v4.0.5 text line. Web: text share deterministically. A sheet that is
 * already open is never stacked with a second one (outcome CANCEL).
 */

enum class SharePlatform { WEB, NATIVE }

enum class ShareMode { CARD, TEXT }

enum class ShareOutcome { CARD, TEXT, CANCEL }

object ShareSpec {
    const val CARD_TAG = "share-card"
    const val ART_TAG = "share-artwork"
    const val CARD_SIZE_DP = 540
    const val CARD_BORDER_DP = 3
    const val CARD_PADDING_DP = 24
    const val CARD_SHADOW_DP = 8
    const val HEAD_MARGIN_BOTTOM_DP = 14
    const val BRAND_SQUARE_DP = 18
    const val BRAND_SQUARE_BORDER_DP = 2
    const val BRAND_SQUARE_GAP_DP = 10
    const val BRAND_SIZE_SP = 17f
    const val BRAND_LETTER_SPACING_SP = 2.4f
    const val STATE_SIZE_SP = 11f
    const val STATE_LETTER_SPACING_SP = 1.6f
    const val ART_BORDER_DP = 2
    const val ART_EMPTY_GLYPH_SIZE_SP = 64f
    const val LYRIC_STRIP_TOP_DP = 14
    const val LYRIC_KICKER_SIZE_SP = 10f
    const val LYRIC_KICKER_LETTER_SPACING_SP = 2f
    const val LYRIC_KICKER_GAP_DP = 4
    const val LYRIC_LINE_SIZE_SP = 20f
    const val LYRIC_LINE_HEIGHT_SP = 26f
    const val LYRIC_MAX_CHARS = 96
    const val TITLE_TOP_DP = 12
    const val TITLE_LINE_EXTRA_SP = 4f
    const val TITLE_SMALL_MAX_CHARS = 18
    const val TITLE_MEDIUM_MAX_CHARS = 30
    const val TITLE_LARGE_MAX_CHARS = 44
    const val TITLE_SIZES_SP = 24f
    const val TITLE_SIZE_MEDIUM_SP = 28f
    const val TITLE_SIZE_LARGE_SP = 36f
    const val TITLE_SIZE_XLARGE_SP = 44f
    const val ARTIST_SIZE_SP = 15f
    const val ARTIST_LETTER_SPACING_SP = 1.2f
    const val ARTIST_TOP_DP = 6
    const val FOOT_RULE_HEIGHT_DP = 2
    const val FOOT_RULE_TOP_DP = 14
    const val FOOT_SIZE_SP = 10f
    const val FOOT_LETTER_SPACING_SP = 2f
    const val FOOT_TOP_DP = 8
    const val CAPTURE_PX = 1080
    const val CAPTURE_QUALITY = 100
    const val FILE_NAME = "tsf-share-card"
    const val FILE_DIR = "share"
    const val SETTLE_POLL_MS = 120L
    const val SETTLE_TIMEOUT_MS = 2000L
    const val ARTWORK_TIMEOUT_MS = 5_000
    const val MIME_PNG = "image/png"
    const val MIME_TEXT = "text/plain"
    const val DIALOG_TITLE = "TSF MUSIC"

    private val lrcTag = Regex("\\[[^\\]]*\\]")
    private val whitespace = Regex("\\s+")
    private val letter = Regex("[A-Za-z\\u00C0-\\u024F\\u0900-\\u097F]")

    fun shareMode(platform: SharePlatform): ShareMode =
        if (platform == SharePlatform.NATIVE) ShareMode.CARD else ShareMode.TEXT

    /** Archivo Black display size that survives 2 lines for any title length. */
    fun fitTitleSize(title: String): Float {
        val n = title.trim().length
        return when {
            n <= TITLE_SMALL_MAX_CHARS -> TITLE_SIZE_XLARGE_SP
            n <= TITLE_MEDIUM_MAX_CHARS -> TITLE_SIZE_LARGE_SP
            n <= TITLE_LARGE_MAX_CHARS -> TITLE_SIZE_MEDIUM_SP
            else -> TITLE_SIZES_SP
        }
    }

    /**
     * A synced-lyric line safe to print on the card: LRC stamps stripped,
     * whitespace collapsed, non-letter lines (digits/punct only) rejected,
     * 96-char hard cap with an ellipsis.
     */
    fun sanitizeLyricLine(line: String?): String? {
        if (line.isNullOrEmpty()) return null
        var s = lrcTag.replace(line, " ")
        s = whitespace.replace(s, " ").trim()
        if (s.isEmpty()) return null
        if (!letter.containsMatchIn(s)) return null
        if (s.length > LYRIC_MAX_CHARS) {
            s = s.substring(0, LYRIC_MAX_CHARS - 3).trimEnd() + "…"
        }
        return s
    }

    /** The exact text-share message (v4.0.5 contract — never changed). */
    fun shareText(title: String, artist: String): String =
        "$title — $artist\nPlaying on TSF Music"

    /** Exact synced line at a playback position, or null when none exists. */
    fun activeLineText(lines: List<LrcLine>, positionMs: Long): String? {
        if (lines.isEmpty()) return null
        val index = activeLrcIndex(lines, positionMs)
        return lines.getOrNull(index)?.text
    }
}

/**
 * Platform hand-off contract for the captured share card. The default
 * [AndroidShareHost] captures the recorded Compose layer to a 1080px PNG and
 * hands it through the Android share sheet; hosts/tests may replace it.
 */
interface PlayerShareHost {
    suspend fun isSharingAvailable(): Boolean
    suspend fun captureCard(layer: GraphicsLayer): String?
    suspend fun shareImage(uri: String, mimeType: String, dialogTitle: String)
    suspend fun shareText(message: String)
}

/**
 * Pure capture/handoff orchestrator mirroring `shareNowPlaying` from
 * `src/share/share.ts`. Never stacks a second sheet once a card sheet was
 * opened: image-share failure reports CANCEL instead of opening text under it.
 * Cancellation always propagates.
 */
suspend fun shareNowPlaying(
    active: Track?,
    lyricLine: String?,
    cardAvailable: Boolean,
    waitArtwork: suspend () -> Boolean,
    capture: suspend () -> String?,
    isSharingAvailable: suspend () -> Boolean,
    shareCard: suspend (String) -> Unit,
    shareText: suspend (String) -> Unit,
    platform: SharePlatform = SharePlatform.NATIVE,
): ShareOutcome {
    suspend fun textFallback(): ShareOutcome {
        val track = active ?: return ShareOutcome.CANCEL
        val message = ShareSpec.shareText(track.title, track.artist)
        return try {
            shareText(message)
            ShareOutcome.TEXT
        } catch (c: CancellationException) {
            throw c
        } catch (_: Throwable) {
            ShareOutcome.CANCEL
        }
    }

    if (ShareSpec.shareMode(platform) == ShareMode.TEXT) return textFallback()
    if (!cardAvailable || active == null) return textFallback()
    if (!waitArtwork()) return textFallback()

    val uri = try {
        capture()
    } catch (c: CancellationException) {
        throw c
    } catch (_: Throwable) {
        null
    }
    if (uri == null) return textFallback()

    val available = try {
        isSharingAvailable()
    } catch (c: CancellationException) {
        throw c
    } catch (_: Throwable) {
        false
    }
    if (!available) return textFallback()

    return try {
        shareCard(uri)
        ShareOutcome.CARD
    } catch (c: CancellationException) {
        throw c
    } catch (_: Throwable) {
        ShareOutcome.CANCEL
    }
}

/**
 * Loads cover art for the share card. Production uses [HttpShareArtworkLoader]
 * over the real artwork URL; tests inject a deterministic loader to lock
 * load-success / load-failure settle ordering.
 */
fun interface ShareArtworkLoader {
    suspend fun load(url: String): ImageBitmap?
}

/** Real HTTP + BitmapFactory artwork loader matching the TS `<Image uri>`. */
object HttpShareArtworkLoader : ShareArtworkLoader {
    override suspend fun load(url: String): ImageBitmap? = withContext(Dispatchers.IO) {
        var connection: HttpURLConnection? = null
        try {
            connection = (URL(url).openConnection() as? HttpURLConnection) ?: return@withContext null
            connection.requestMethod = "GET"
            connection.connectTimeout = ShareSpec.ARTWORK_TIMEOUT_MS
            connection.readTimeout = ShareSpec.ARTWORK_TIMEOUT_MS
            connection.setRequestProperty("Accept", "image/jpeg,image/png,image/webp")
            if (connection.responseCode !in 200..299) return@withContext null
            connection.inputStream.use { input ->
                BitmapFactory.decodeStream(input)?.asImageBitmap()
            }
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            NetworkRuntime.bestEffortFailure("share.artwork", t)
            null
        } finally {
            connection?.disconnect()
        }
    }
}

/**
 * Off-screen 540×540 PULSE share card (`src/share/ShareCard.tsx`): paper
 * canvas, ink frame, mono kickers, artwork-owned middle, the exact synced
 * line right now, fitted Archivo Black title, artist, rule + provenance.
 */
@Composable
fun ShareCard(
    active: Track?,
    lyricLine: String?,
    modifier: Modifier = Modifier,
    onArtworkSettled: (Boolean) -> Unit = {},
    artworkLoader: ShareArtworkLoader = HttpShareArtworkLoader,
) {
    val line = remember(lyricLine) { ShareSpec.sanitizeLyricLine(lyricLine) }
    val title = remember(active?.title) { (active?.title ?: "").trim() }
    val artist = remember(active?.artist) { (active?.artist ?: "").trim() }
    val titleSize = remember(title) { ShareSpec.fitTitleSize(title) }
    val artworkUrl = active?.artwork?.takeIf { it.isNotBlank() }
    val hasArtwork = artworkUrl != null
    val palette = remember(active?.id) { PaletteEngine.fallbackPalette(active?.id ?: "share") }
    var artwork by remember(artworkUrl) { mutableStateOf<ImageBitmap?>(null) }
    val reportSettled by rememberUpdatedState(onArtworkSettled)

    LaunchedEffect(artworkUrl, artworkLoader) {
        artwork = null
        if (artworkUrl == null) return@LaunchedEffect
        val loaded = try {
            artworkLoader.load(artworkUrl)
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            NetworkRuntime.bestEffortFailure("share.artwork.compose", t)
            null
        }
        artwork = loaded
        reportSettled(loaded != null)
    }

    Column(
        modifier = modifier
            .requiredSize(ShareSpec.CARD_SIZE_DP.dp)
            .hardShadow(ShareSpec.CARD_SHADOW_DP.dp)
            .background(PulseColors.paper)
            .border(ShareSpec.CARD_BORDER_DP.dp, PulseColors.ink)
            .testTag(ShareSpec.CARD_TAG)
            .padding(ShareSpec.CARD_PADDING_DP.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(ShareSpec.BRAND_SQUARE_DP.dp)
                        .background(PulseColors.acid)
                        .border(ShareSpec.BRAND_SQUARE_BORDER_DP.dp, PulseColors.ink),
                )
                Spacer(Modifier.width(ShareSpec.BRAND_SQUARE_GAP_DP.dp))
                MonoText(
                    text = "TSF MUSIC",
                    size = ShareSpec.BRAND_SIZE_SP.sp,
                    bold = true,
                    color = PulseColors.ink,
                    letterSpacing = ShareSpec.BRAND_LETTER_SPACING_SP.sp,
                )
            }
            MonoText(
                text = "NOW PLAYING",
                size = ShareSpec.STATE_SIZE_SP.sp,
                color = PulseColors.ink40,
                letterSpacing = ShareSpec.STATE_LETTER_SPACING_SP.sp,
            )
        }
        Spacer(Modifier.height(ShareSpec.HEAD_MARGIN_BOTTOM_DP.dp))

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .border(ShareSpec.ART_BORDER_DP.dp, PulseColors.ink)
                .background(PulseColors.paper2),
            contentAlignment = Alignment.Center,
        ) {
            val loadedArtwork = artwork
            if (loadedArtwork != null) {
                Image(
                    bitmap = loadedArtwork,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize().testTag(ShareSpec.ART_TAG),
                )
            } else if (hasArtwork) {
                Box(
                    modifier = Modifier.fillMaxSize().drawBehind {
                        drawRect(
                            brush = Brush.linearGradient(
                                colors = listOf(
                                    CssColor.parse(palette.deep),
                                    CssColor.parse(palette.wash),
                                    CssColor.parse(palette.glow),
                                ),
                            ),
                        )
                    },
                )
            } else {
                Text(
                    text = "♪",
                    color = PulseColors.ink16,
                    fontFamily = PulseFonts.display,
                    fontSize = ShareSpec.ART_EMPTY_GLYPH_SIZE_SP.sp,
                )
            }
        }

        if (line != null) {
            Spacer(Modifier.height(ShareSpec.LYRIC_STRIP_TOP_DP.dp))
            MonoText(
                text = "THE LINE RIGHT NOW",
                size = ShareSpec.LYRIC_KICKER_SIZE_SP.sp,
                bold = true,
                color = PulseColors.orangeDeep,
                letterSpacing = ShareSpec.LYRIC_KICKER_LETTER_SPACING_SP.sp,
            )
            Spacer(Modifier.height(ShareSpec.LYRIC_KICKER_GAP_DP.dp))
            Text(
                text = line,
                color = PulseColors.ink,
                fontFamily = PulseFonts.display,
                fontSize = ShareSpec.LYRIC_LINE_SIZE_SP.sp,
                lineHeight = ShareSpec.LYRIC_LINE_HEIGHT_SP.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Spacer(Modifier.height(ShareSpec.TITLE_TOP_DP.dp))
        Text(
            text = title,
            color = PulseColors.ink,
            fontFamily = PulseFonts.display,
            fontSize = titleSize.sp,
            lineHeight = (titleSize + ShareSpec.TITLE_LINE_EXTRA_SP).sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(ShareSpec.ARTIST_TOP_DP.dp))
        Text(
            text = artist,
            color = PulseColors.ink60,
            fontFamily = PulseFonts.spaceMono,
            fontSize = ShareSpec.ARTIST_SIZE_SP.sp,
            letterSpacing = ShareSpec.ARTIST_LETTER_SPACING_SP.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(ShareSpec.FOOT_RULE_TOP_DP.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(ShareSpec.FOOT_RULE_HEIGHT_DP.dp)
                .background(PulseColors.ink),
        )
        Spacer(Modifier.height(ShareSpec.FOOT_TOP_DP.dp))
        MonoText(
            text = "SHARED FROM TSF MUSIC",
            size = ShareSpec.FOOT_SIZE_SP.sp,
            color = PulseColors.ink40,
            letterSpacing = ShareSpec.FOOT_LETTER_SPACING_SP.sp,
        )
    }
}

/**
 * Android share host: renders the recorded Compose [GraphicsLayer] into a
 * 1080×1080 PNG in the app cache, exposes it through `FileProvider`
 * (`<package>.fileprovider`), and opens the OS share chooser. When the
 * provider is absent or capture fails, `captureCard` returns null so the
 * orchestrator falls back to the honest text share.
 */
class AndroidShareHost(
    private val context: Context,
    /**
     * Layer-to-bitmap rasterization seam. Production renders the recorded
     * Compose [GraphicsLayer]; Robolectric lacks RenderNode readback, so the
     * manifest/host test injects a real bitmap to exercise PNG + FileProvider.
     */
    private val renderLayer: suspend (GraphicsLayer) -> Bitmap = { layer ->
        layer.toImageBitmap().asAndroidBitmap()
    },
    /**
     * Target-bitmap creation seam (#76). Production allocates the 1080×1080
     * ARGB target; the recycle lock injects a tracked bitmap to assert the
     * direct `isRecycled` contract on both the normal and exception paths.
     */
    private val createTarget: (Int) -> Bitmap = { px ->
        Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
    },
) : PlayerShareHost {
    override suspend fun isSharingAvailable(): Boolean = true // Android always owns an ACTION_SEND chooser.

    override suspend fun captureCard(layer: GraphicsLayer): String? {
        // The 1080×1080 ARGB target (~4.7 MB) and the rendered source are
        // recycled on EVERY path — success, compress-failure, exception
        // (#76): no bitmap outlives the capture call.
        var source: Bitmap? = null
        var target: Bitmap? = null
        return try {
            source = renderLayer(layer)
            val drawn = createTarget(ShareSpec.CAPTURE_PX)
            target = drawn
            val canvas = Canvas(drawn)
            canvas.drawBitmap(
                source,
                null,
                Rect(0, 0, ShareSpec.CAPTURE_PX, ShareSpec.CAPTURE_PX),
                Paint(Paint.FILTER_BITMAP_FLAG),
            )
            val dir = File(context.cacheDir, ShareSpec.FILE_DIR).apply { mkdirs() }
            val file = File(dir, "${ShareSpec.FILE_NAME}.png")
            var ok = false
            FileOutputStream(file).use { out ->
                ok = drawn.compress(Bitmap.CompressFormat.PNG, ShareSpec.CAPTURE_QUALITY, out)
            }
            if (!ok) return null
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            uri.toString()
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            NetworkRuntime.bestEffortFailure("share.capture", t)
            null
        } finally {
            // Defensive recycle: each bitmap at most once, never re-thrown.
            val s = source
            val t = target
            if (s != null && s !== t) runCatching { s.recycle() }
            if (t != null) runCatching { t.recycle() }
        }
    }

    override suspend fun shareImage(uri: String, mimeType: String, dialogTitle: String) {
        val parsed = Uri.parse(uri)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(Intent.EXTRA_STREAM, parsed)
            clipData = ClipData.newUri(context.contentResolver, ShareSpec.FILE_NAME, parsed)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        launch(Intent.createChooser(send, dialogTitle))
    }

    override suspend fun shareText(message: String) {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = ShareSpec.MIME_TEXT
            putExtra(Intent.EXTRA_TEXT, message)
        }
        launch(Intent.createChooser(send, ShareSpec.DIALOG_TITLE))
    }

    private fun launch(intent: Intent) {
        if (context !is Activity) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }
}
