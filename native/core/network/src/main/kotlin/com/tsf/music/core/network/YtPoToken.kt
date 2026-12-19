package com.tsf.music.core.network

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * A33 — YouTube PO-token bridge contract (port of `src/api/ytPoToken.tsx`).
 *
 * The WebView itself lives in `:app` (Android-only); this module owns the
 * security/expiry/single-flight contract so it is testable on the JVM.
 *
 * - hidden 1×1 WebView, multiple windows OFF
 * - origin allowlist is EXACTLY the three Google origins the minter needs
 * - session pair valid 11h; session request 20s; player pot request 12s
 * - session mint is single-flight; token must be >= 16 chars
 * - any failure resolves null (provider stays tokenless); a failed session
 *   poisons the VM and triggers a full reload via [PoWebViewHost.onPoisoned]
 */

val YT_PO_ORIGIN_ALLOWLIST: List<String> = listOf(
    "https://www.youtube.com",
    "https://youtube.com",
    "https://jnn-pa.googleapis.com",
)

const val YT_PO_SESSION_TIMEOUT_MS: Long = 20_000L
const val YT_PO_PLAYER_TIMEOUT_MS: Long = 12_000L
const val YT_PO_PAIR_TTL_MS: Long = 11L * 60L * 60L * 1000L
const val YT_PO_MIN_TOKEN_CHARS: Int = 16
const val YT_PO_BASE_URL: String = "https://www.youtube.com"
const val YT_PO_VIEW_SIZE_DP: Int = 1
const val YT_PO_MULTIPLE_WINDOWS: Boolean = false
const val YT_PO_ALPHA: Float = 0.01f

/**
 * Host seam implemented by the app's hidden WebView. [request] posts the
 * page message and resolves the response JSON object (or null if the page
 * is dead / errored). Implementations are expected to honor [timeoutMs]
 * by rejecting; the bridge additionally wraps the call in its own timeout.
 */
interface PoWebViewHost {
    fun isPageLive(): Boolean
    suspend fun request(payload: JsonObject, timeoutMs: Long): JsonObject?
    fun onPoisoned()
}

class YtPoTokenBridge(private val host: PoWebViewHost) {
    private data class CachedPair(val visitorData: String, val webPot: String, val expiresAt: Long)

    private val mintLock = Mutex()
    @Volatile private var cached: CachedPair? = null

    private fun validToken(token: String?): Boolean =
        token != null && token.length >= YT_PO_MIN_TOKEN_CHARS

    private fun toPair(p: CachedPair): YtPoTokenPair = YtPoTokenPair(
        visitorData = p.visitorData,
        webPot = p.webPot,
        mintPlayerPot = { videoId -> mintPlayerPot(videoId) },
    )

    private suspend fun ensurePair(): CachedPair? {
        val now = NetworkRuntime.nowMs()
        cached?.let { if (now < it.expiresAt) return it }
        return mintLock.withLock {
            val fresh = cached
            if (fresh != null && NetworkRuntime.nowMs() < fresh.expiresAt) return@withLock fresh
            if (!host.isPageLive()) return@withLock null
            try {
                val req = buildJsonObject { put("type", "yt-mint-session") }
                val resp = withTimeoutOrNull(YT_PO_SESSION_TIMEOUT_MS) {
                    host.request(req, YT_PO_SESSION_TIMEOUT_MS)
                } ?: throw IllegalStateException("ytPoToken session timeout")
                val visitor = resp.str("visitorData") ?: ""
                val webPot = resp.str("webPot")
                if (!validToken(webPot)) throw IllegalStateException("invalid webPot")
                val pair = CachedPair(visitor, webPot!!, NetworkRuntime.nowMs() + YT_PO_PAIR_TTL_MS)
                cached = pair
                pair
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                // failed setup poisons the VM — force full reload next time
                cached = null
                try {
                    host.onPoisoned()
                } catch (poison: Throwable) {
                    if (poison is CancellationException) throw poison
                    NetworkRuntime.bestEffortFailure("ytPoToken.onPoisoned.session", poison)
                }
                null
            }
        }
    }

    private suspend fun mintPlayerPot(videoId: String): String? {
        if (!host.isPageLive()) return null
        return try {
            val req = buildJsonObject {
                put("type", "yt-mint-player")
                put("videoId", videoId)
            }
            val resp = withTimeoutOrNull(YT_PO_PLAYER_TIMEOUT_MS) {
                host.request(req, YT_PO_PLAYER_TIMEOUT_MS)
            }
            val pot = resp?.str("pot")
            if (!validToken(pot)) null else pot
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            cached = null
            try {
                host.onPoisoned()
            } catch (poison: Throwable) {
                if (poison is CancellationException) throw poison
                NetworkRuntime.bestEffortFailure("ytPoToken.onPoisoned.player", poison)
            }
            null
        }
    }

    /** The provider lambda installed into `youtube.ts` (`setPoTokenProvider`). */
    suspend fun mintPair(): YtPoTokenPair? {
        val pair = ensurePair() ?: return null
        return toPair(pair)
    }

    fun install() {
        setPoTokenProvider { mintPair() }
    }

    fun uninstall() {
        setPoTokenProvider(null)
    }

    fun reset() {
        cached = null
    }
}

/** WebView launch contract consumed by the app's hidden host. */
data class PoWebViewConfig(
    val originWhitelist: List<String> = YT_PO_ORIGIN_ALLOWLIST,
    val widthDp: Int = YT_PO_VIEW_SIZE_DP,
    val heightDp: Int = YT_PO_VIEW_SIZE_DP,
    val alpha: Float = YT_PO_ALPHA,
    val baseUrl: String = YT_PO_BASE_URL,
    val javaScriptEnabled: Boolean = true,
    val domStorageEnabled: Boolean = true,
    val supportMultipleWindows: Boolean = YT_PO_MULTIPLE_WINDOWS,
    val pointerEventsNone: Boolean = true,
)

fun poWebViewConfig(): PoWebViewConfig = PoWebViewConfig()

fun resetYtPoTokenBridge(bridge: YtPoTokenBridge? = null) {
    bridge?.reset()
    resetYtSession()
    setPoTokenProvider(null)
}
