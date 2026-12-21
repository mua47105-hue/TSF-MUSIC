package com.tsf.music.feature.core

import com.tsf.music.core.audio.parseLrc
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

class F24_ShareCardLockTest {
    private fun source(relative: String): String =
        File(moduleDir(), relative).readText()

    private fun cardSpecTs(): String = source("../../../src/share/cardSpec.ts")
    private fun shareTs(): String = source("../../../src/share/share.ts")
    private fun shareCardTs(): String = source("../../../src/share/ShareCard.tsx")

    @Test
    fun F24_shareSpecMatchesShippedCardSpecLiterals() {
        val ts = cardSpecTs()
        assertTrue(ts.contains("platform === 'native' ? 'card' : 'text'"))
        assertTrue(ts.contains("if (n <= 18) return 44;"))
        assertTrue(ts.contains("if (n <= 30) return 36;"))
        assertTrue(ts.contains("if (n <= 44) return 28;"))
        assertTrue(ts.contains("return 24;"))
        assertTrue(ts.contains("if (s.length > 96)"))
        assertTrue(ts.contains("Playing on TSF Music"))

        assertEquals(ShareMode.CARD, ShareSpec.shareMode(SharePlatform.NATIVE))
        assertEquals(ShareMode.TEXT, ShareSpec.shareMode(SharePlatform.WEB))

        assertEquals(44f, ShareSpec.fitTitleSize("a".repeat(18)))
        assertEquals(36f, ShareSpec.fitTitleSize("a".repeat(19)))
        assertEquals(36f, ShareSpec.fitTitleSize("a".repeat(30)))
        assertEquals(28f, ShareSpec.fitTitleSize("a".repeat(31)))
        assertEquals(28f, ShareSpec.fitTitleSize("a".repeat(44)))
        assertEquals(24f, ShareSpec.fitTitleSize("a".repeat(45)))
        assertEquals(44f, ShareSpec.fitTitleSize("  trimmed  "))

        assertEquals("Song — Artist\nPlaying on TSF Music", ShareSpec.shareText("Song", "Artist"))
        assertEquals("title — artist\nPlaying on TSF Music", ShareSpec.shareText("title", "artist"))
    }

    @Test
    fun F24_shareLyricSanitizerStripsStampsRejectsNonLettersAndCaps96() {
        assertNull(ShareSpec.sanitizeLyricLine(null))
        assertNull(ShareSpec.sanitizeLyricLine(""))
        assertNull(ShareSpec.sanitizeLyricLine("   "))
        assertNull(ShareSpec.sanitizeLyricLine("[00:12.34]"))
        assertNull(ShareSpec.sanitizeLyricLine("12345 !!! [00:10.00]"))
        assertNull(ShareSpec.sanitizeLyricLine("[ar:Artist]\n[ti:Title]\n[00:01.00]"))

        assertEquals(
            "Hello world",
            ShareSpec.sanitizeLyricLine("[ar:Artist] [00:12.34]  Hello   world "),
        )
        assertEquals("Café line", ShareSpec.sanitizeLyricLine("[00:01.00] Café\tline"))
        assertEquals("नमस्ते दुनिया", ShareSpec.sanitizeLyricLine("[00:01.00] नमस्ते दुनिया"))
        assertEquals("line brackets", ShareSpec.sanitizeLyricLine("line[with]brackets"))

        val exact96 = "x".repeat(96)
        assertEquals(exact96, ShareSpec.sanitizeLyricLine(exact96))
        val longer = "y".repeat(130)
        val capped = ShareSpec.sanitizeLyricLine(longer)
        assertEquals("y".repeat(93) + "…", capped)
        assertEquals(94, capped!!.length)

        // slice(0, 93).trimEnd() happens before the ellipsis is appended.
        val withTrailingSpace = "a".repeat(92) + " " + "b".repeat(10)
        assertEquals("a".repeat(92) + "…", ShareSpec.sanitizeLyricLine(withTrailingSpace))
    }

    @Test
    fun F24_shareCardConstantsAndTrimsMatchShippedComponent() {
        val ts = shareCardTs()
        assertTrue(ts.contains("width: 540"))
        assertTrue(ts.contains("height: 540"))
        assertTrue(ts.contains("borderWidth: 3"))
        assertTrue(ts.contains("padding: 24"))
        assertTrue(ts.contains("shadowOffset: { width: 8, height: 8 }"))
        assertTrue(ts.contains("testID=\"share-card\""))
        assertTrue(ts.contains("THE LINE RIGHT NOW"))
        assertTrue(ts.contains("SHARED FROM TSF MUSIC"))
        assertTrue(ts.contains("fontSize: titleSize, lineHeight: titleSize + 4"))
        assertTrue(ts.contains("lineHeight: 26"))
        assertTrue(ts.contains("numberOfLines={2}"))
        assertTrue(ts.contains("numberOfLines={1}"))

        assertEquals(540, ShareSpec.CARD_SIZE_DP)
        assertEquals(3, ShareSpec.CARD_BORDER_DP)
        assertEquals(24, ShareSpec.CARD_PADDING_DP)
        assertEquals(8, ShareSpec.CARD_SHADOW_DP)
        assertEquals(1080, ShareSpec.CAPTURE_PX)
        assertEquals(96, ShareSpec.LYRIC_MAX_CHARS)
        assertEquals("share-card", ShareSpec.CARD_TAG)
        assertEquals("TSF MUSIC", ShareSpec.DIALOG_TITLE)
        assertEquals("image/png", ShareSpec.MIME_PNG)
    }

    @Test
    fun F24_shareOrchestratorCapturesThenHandsOffCardOrFallsBackToText() = runBlocking {
        val track = testTrack("share-1", title = "Song One", artist = "Artist One")
        val log = mutableListOf<String>()
        val cardOutcome = shareNowPlaying(
            active = track,
            lyricLine = "[00:01.00]hello",
            cardAvailable = true,
            waitArtwork = { log += "wait"; true },
            capture = { log += "capture"; "content://tsf/share-card" },
            isSharingAvailable = { log += "available"; true },
            shareCard = { uri -> log += "card:$uri" },
            shareText = { message -> log += "text:$message" },
        )
        assertEquals(ShareOutcome.CARD, cardOutcome)
        assertEquals(
            listOf("wait", "capture", "available", "card:content://tsf/share-card"),
            log,
        )

        val webLog = mutableListOf<String>()
        val webOutcome = shareNowPlaying(
            active = track,
            lyricLine = "hello",
            cardAvailable = true,
            waitArtwork = { webLog += "wait"; error("web never waits") },
            capture = { webLog += "capture"; error("web never captures") },
            isSharingAvailable = { webLog += "available"; error("web never probes") },
            shareCard = { webLog += "card" },
            shareText = { message -> webLog += "text:$message" },
            platform = SharePlatform.WEB,
        )
        assertEquals(ShareOutcome.TEXT, webOutcome)
        assertEquals(listOf("text:Song One — Artist One\nPlaying on TSF Music"), webLog)

        val unavailableLog = mutableListOf<String>()
        val noCard = shareNowPlaying(
            active = track,
            lyricLine = "hello",
            cardAvailable = false,
            waitArtwork = { unavailableLog += "wait"; true },
            capture = { unavailableLog += "capture"; "uri" },
            isSharingAvailable = { true },
            shareCard = { unavailableLog += "card" },
            shareText = { unavailableLog += "text" },
        )
        assertEquals(ShareOutcome.TEXT, noCard)
        assertEquals(listOf("text"), unavailableLog)

        val noTrack = shareNowPlaying(
            active = null,
            lyricLine = "hello",
            cardAvailable = true,
            waitArtwork = { error("null track must not wait") },
            capture = { error("null track must not capture") },
            isSharingAvailable = { error("null track must not probe") },
            shareCard = { error("null track must not share") },
            shareText = { error("null track must not fall back") },
        )
        assertEquals(ShareOutcome.CANCEL, noTrack)
    }

    @Test
    fun F24_shareOrchestratorHonestFallbacksAndNeverStacksSheets() = runBlocking {
        val track = testTrack("share-2", title = "Song Two", artist = "Artist Two")

        suspend fun fallbackFrom(
            wait: suspend () -> Boolean = { true },
            capture: suspend () -> String? = { "content://card" },
            available: suspend () -> Boolean = { true },
        ): Pair<ShareOutcome, List<String>> {
            val log = mutableListOf<String>()
            val outcome = shareNowPlaying(
                active = track,
                lyricLine = null,
                cardAvailable = true,
                waitArtwork = wait,
                capture = capture,
                isSharingAvailable = available,
                shareCard = { log += "card" },
                shareText = { message -> log += "text:$message" },
            )
            return outcome to log
        }

        val (waitFalse, waitFalseLog) = fallbackFrom(wait = { false })
        assertEquals(ShareOutcome.TEXT, waitFalse)
        assertEquals(listOf("text:Song Two — Artist Two\nPlaying on TSF Music"), waitFalseLog)

        val (captureNull, captureNullLog) = fallbackFrom(capture = { null })
        assertEquals(ShareOutcome.TEXT, captureNull)
        assertEquals(listOf("text:Song Two — Artist Two\nPlaying on TSF Music"), captureNullLog)

        val (captureThrew, captureThrewLog) = fallbackFrom(capture = { error("no surface") })
        assertEquals(ShareOutcome.TEXT, captureThrew)
        assertEquals(listOf("text:Song Two — Artist Two\nPlaying on TSF Music"), captureThrewLog)

        val (unavailable, unavailableLog) = fallbackFrom(available = { false })
        assertEquals(ShareOutcome.TEXT, unavailable)
        assertEquals(listOf("text:Song Two — Artist Two\nPlaying on TSF Music"), unavailableLog)

        val stackLog = mutableListOf<String>()
        val showFailure = shareNowPlaying(
            active = track,
            lyricLine = null,
            cardAvailable = true,
            waitArtwork = { true },
            capture = { "content://card" },
            isSharingAvailable = { true },
            shareCard = { stackLog += "card"; error("dismissed sheet") },
            shareText = { stackLog += "text" },
        )
        assertEquals(ShareOutcome.CANCEL, showFailure)
        assertEquals(listOf("card"), stackLog)

        val textFailureLog = mutableListOf<String>()
        val textFailure = shareNowPlaying(
            active = track,
            lyricLine = null,
            cardAvailable = true,
            waitArtwork = { true },
            capture = { "content://card" },
            isSharingAvailable = { true },
            shareCard = { textFailureLog += "card" },
            shareText = { textFailureLog += "text"; error("no share target") },
            platform = SharePlatform.WEB,
        )
        assertEquals(ShareOutcome.CANCEL, textFailure)
        assertEquals(listOf("text"), textFailureLog)
    }

    @Test
    fun F24_shareOrchestratorPropagatesCancellation() {
        val track = testTrack("share-3")

        suspend fun captureCancellation() {
            shareNowPlaying(
                active = track,
                lyricLine = null,
                cardAvailable = true,
                waitArtwork = { true },
                capture = { throw CancellationException("capture cancelled") },
                isSharingAvailable = { error("cancelled capture must not probe") },
                shareCard = { error("cancelled capture must not share") },
                shareText = { error("cancelled capture must not fall back") },
            )
        }
        val captureCaught = runCatching { runBlocking { captureCancellation() } }.exceptionOrNull()
        assertTrue(captureCaught is CancellationException)

        suspend fun shareCancellation() {
            shareNowPlaying(
                active = track,
                lyricLine = null,
                cardAvailable = true,
                waitArtwork = { true },
                capture = { "content://card" },
                isSharingAvailable = { true },
                shareCard = { throw CancellationException("sheet cancelled") },
                shareText = { error("cancelled sheet must not stack text") },
            )
        }
        val shareCaught = runCatching { runBlocking { shareCancellation() } }.exceptionOrNull()
        assertTrue(shareCaught is CancellationException)

        suspend fun textCancellation() {
            shareNowPlaying(
                active = track,
                lyricLine = null,
                cardAvailable = false,
                waitArtwork = { true },
                capture = { null },
                isSharingAvailable = { false },
                shareCard = { error("text path must not share card") },
                shareText = { throw CancellationException("text cancelled") },
            )
        }
        val textCaught = runCatching { runBlocking { textCancellation() } }.exceptionOrNull()
        assertTrue(textCaught is CancellationException)
    }

    @Test
    fun F24_shareActiveLineTextUsesSharedTimelineAtPosition() {
        val lines = parseLrc("[00:01.00]first line\n[00:02.00]second line\n[00:04.00]third line")
        assertEquals(3, lines.size)
        assertEquals("first line", ShareSpec.activeLineText(lines, 1_000L))
        assertEquals("second line", ShareSpec.activeLineText(lines, 2_500L))
        assertEquals("third line", ShareSpec.activeLineText(lines, 99_000L))
        assertNull(ShareSpec.activeLineText(lines, 999L))
        assertNull(ShareSpec.activeLineText(emptyList(), 5_000L))
    }

    @Test
    fun F24_shareWiringIsRealAndNoFakeToastRemainsInMainSources() {
        val shareTs = shareTs()
        assertTrue(shareTs.contains("captureRef(cardRef"))
        assertTrue(shareTs.contains("width: 1080"))
        assertTrue(shareTs.contains("height: 1080"))
        assertTrue(shareTs.contains("textFallback"))
        assertTrue(shareTs.contains("return 'card'"))
        assertTrue(shareTs.contains("return 'text'"))
        assertTrue(shareTs.contains("return 'cancel'"))
        assertTrue(shareTs.contains("isAvailableAsync"))

        val card = mainSourceText("ShareCard.kt")
        assertTrue(card.contains("hardShadow(ShareSpec.CARD_SHADOW_DP.dp)"))
        assertTrue(card.contains("ShareSpec.CAPTURE_PX"))
        assertTrue(card.contains("FileProvider.getUriForFile"))
        assertTrue(card.contains("Bitmap.CompressFormat.PNG"))
        assertTrue(card.contains("Intent.ACTION_SEND"))
        assertTrue(card.contains("Intent.EXTRA_STREAM"))
        assertTrue(card.contains("FLAG_GRANT_READ_URI_PERMISSION"))
        assertTrue(card.contains("fun shareNowPlaying("))
        assertTrue(card.contains("ShareOutcome.CARD"))
        assertTrue(card.contains("ShareOutcome.TEXT"))
        assertTrue(card.contains("ShareOutcome.CANCEL"))

        val player = mainSourceText("PlayerScreen.kt")
        assertTrue(player.contains("ShareCard("))
        assertTrue(player.contains("shareNowPlaying("))
        assertTrue(player.contains("rememberGraphicsLayer()"))
        assertTrue(player.contains("shareCardLayer.record"))
        assertTrue(player.contains("ShareSpec.SETTLE_TIMEOUT_MS"))
        assertTrue(player.contains("ShareSpec.SETTLE_POLL_MS"))
        assertTrue(player.contains("activeShareHost.captureCard(shareCardLayer)"))
        assertTrue(player.contains("startShare()"))
        assertTrue(player.contains("shareHost: PlayerShareHost? = null"))
        assertFalse(player.contains("SHARE CARD READY"))

        val app = mainSourceText("PulseApp.kt")
        assertTrue(app.contains("shareHost: PlayerShareHost? = null"))
        assertTrue(app.contains("shareHost = shareHost"))
        // P1 #65: concert sharing is a real host seam, never a fake READY toast.
        assertTrue(app.contains("concertShareHost: ConcertShareHost? = null"))
        assertTrue(app.contains("host.shareConcert(queue)"))
        assertFalse(allMainSourceText().contains("SHARE CARD READY"))
        assertFalse(allMainSourceText().contains("CONCERT CODE READY"))
    }
}
