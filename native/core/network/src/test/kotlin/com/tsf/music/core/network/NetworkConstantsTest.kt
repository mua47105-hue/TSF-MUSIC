package com.tsf.music.core.network

import com.tsf.music.core.model.BookmarkLimits
import com.tsf.music.core.model.META_OVERRIDES_CAP
import com.tsf.music.core.model.MemoryTagLimits
import com.tsf.music.core.model.SessionMemoryLimits
import com.tsf.music.core.model.StoryLimits
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * Literal locks for the network tuning constants ported verbatim from
 * `src/ai/core/constants.ts` and the PO-token bridge (`src/api/youtube.ts`).
 */
class NetworkConstantsTest {

    @Test
    @DisplayName("A2: PROVIDER_FETCH_TIMEOUT_MS is exactly 10000 and every fetch defaults to it")
    fun a2ProviderFetchTimeout() {
        assertEquals(10_000, PROVIDER_FETCH_TIMEOUT_MS)
        assertEquals(PROVIDER_FETCH_TIMEOUT_MS, FetchWithTimeoutOptions().timeoutMs)
    }

    @Test
    @DisplayName("A29: cipher cache TTL literal is exactly 6 hours (21,600,000 ms)")
    fun a29CipherTtl() {
        assertEquals(6L * 60L * 60L * 1000L, CIPHER_CACHE_TTL_MS)
        assertEquals(21_600_000L, CIPHER_CACHE_TTL_MS)
    }

    @Test
    @DisplayName("A33: PO-token WebView origin allowlist, timeouts, TTL and view size are exact")
    fun a33PoTokenConfig() {
        assertEquals(
            listOf(
                "https://www.youtube.com",
                "https://youtube.com",
                "https://jnn-pa.googleapis.com",
            ),
            YT_PO_ORIGIN_ALLOWLIST,
        )
        assertEquals(20_000L, YT_PO_SESSION_TIMEOUT_MS)
        assertEquals(12_000L, YT_PO_PLAYER_TIMEOUT_MS)
        assertEquals(11L * 60L * 60L * 1000L, YT_PO_PAIR_TTL_MS)
        assertEquals(16, YT_PO_MIN_TOKEN_CHARS)
        assertEquals("https://www.youtube.com", YT_PO_BASE_URL)
        assertEquals(1, YT_PO_VIEW_SIZE_DP)
        assertFalse(YT_PO_MULTIPLE_WINDOWS)

        val cfg = poWebViewConfig()
        assertEquals(YT_PO_ORIGIN_ALLOWLIST, cfg.originWhitelist)
        assertEquals(1, cfg.widthDp)
        assertEquals(1, cfg.heightDp)
        assertEquals(0.01f, cfg.alpha)
        assertFalse(cfg.supportMultipleWindows)
        assertTrue(cfg.javaScriptEnabled)
        assertTrue(cfg.domStorageEnabled)
        assertTrue(cfg.pointerEventsNone)
    }

    @Test
    @DisplayName("A46: fresh-share literal is 0.3 and honest copy strings are exact")
    fun a46HonestCopy() {
        assertEquals(0.3, SessionMemoryLimits.freshShare)
        assertEquals("≤30% freshly added rows", SessionCopy.FRESH_CLAIM)
        assertEquals("MOSTLY YOUR SESSION", SessionCopy.RESUME_TOAST)
    }

    @Test
    @DisplayName("Shared tuning literals from constants.ts are exact (supporting coverage)")
    fun featureCaps() {
        assertEquals(5, ImagePrewarmLimits.ahead)
        assertEquals(60, ImagePrewarmLimits.cap)
        assertEquals(10 * 60_000L, ImagePrewarmLimits.ttlMs)
        assertEquals(30_000L, ImagePrewarmLimits.netRefreshMs)
        assertEquals(1000, StoryLimits.cap)
        assertEquals(500, StoryLimits.maxChars)
        assertEquals(50, BookmarkLimits.perTrackCap)
        assertEquals(500, BookmarkLimits.totalCap)
        assertEquals(120, BookmarkLimits.maxNoteChars)
        assertEquals(550L, BookmarkLimits.longPressMs)
        assertEquals(10f, BookmarkLimits.moveTolerancePx)
        assertEquals(1000L, BookmarkLimits.snapMs)
        assertEquals(500, MemoryTagLimits.cap)
        assertEquals(240, MemoryTagLimits.maxNoteChars)
        assertEquals(3, SessionMemoryLimits.maxSnapshots)
        assertEquals(3, SessionMemoryLimits.minTracks)
        assertEquals(25, SessionMemoryLimits.maxSeedTracks)
        assertEquals(12, SessionMemoryLimits.resumeCount)
        assertEquals(500, META_OVERRIDES_CAP)
    }
}
