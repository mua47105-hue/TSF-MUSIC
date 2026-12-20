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
 * is dead / errored / timed out). Implementations honor [timeoutMs] by
 * resolving null; the bridge additionally wraps the call in its own timeout.
 */
interface PoWebViewHost {
    fun isPageLive(): Boolean
    suspend fun request(payload: JsonObject, timeoutMs: Long): JsonObject?
    fun onPoisoned()
}

class YtPoTokenBridge(
    private val host: PoWebViewHost,
    private val sessionTimeoutMs: Long = YT_PO_SESSION_TIMEOUT_MS,
    private val playerTimeoutMs: Long = YT_PO_PLAYER_TIMEOUT_MS,
    private val pairTtlMs: Long = YT_PO_PAIR_TTL_MS,
    private val minTokenChars: Int = YT_PO_MIN_TOKEN_CHARS,
) {
    private data class CachedPair(val visitorData: String, val webPot: String, val expiresAt: Long)

    private val mintLock = Mutex()
    @Volatile private var cached: CachedPair? = null
    @Volatile private var generation: Long = 0L

    private fun validToken(token: String?): Boolean =
        token != null && token.length >= minTokenChars

    private suspend fun poison(stage: String) {
        try {
            host.onPoisoned()
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            NetworkRuntime.bestEffortFailure(stage, t)
        }
    }

    private fun toPair(p: CachedPair): YtPoTokenPair = YtPoTokenPair(
        visitorData = p.visitorData,
        webPot = p.webPot,
        mintPlayerPot = { videoId -> mintPlayerPot(videoId) },
    )

    private suspend fun ensurePair(): CachedPair? {
        if (!host.isPageLive()) return null
        val now = NetworkRuntime.nowMs()
        cached?.let { if (now < it.expiresAt) return it }
        return mintLock.withLock {
            val fresh = cached
            if (fresh != null && host.isPageLive() && NetworkRuntime.nowMs() < fresh.expiresAt) {
                return@withLock fresh
            }
            if (!host.isPageLive()) return@withLock null
            val gen = generation
            try {
                val req = buildJsonObject { put("type", "yt-mint-session") }
                val resp = withTimeoutOrNull(sessionTimeoutMs) {
                    host.request(req, sessionTimeoutMs)
                } ?: throw IllegalStateException("ytPoToken session timeout or dead page")
                val visitor = resp.str("visitorData") ?: ""
                val webPot = resp.str("webPot")
                if (!validToken(webPot)) throw IllegalStateException("ytPoToken invalid webPot")
                val pair = CachedPair(visitor, webPot!!, NetworkRuntime.nowMs() + pairTtlMs)
                if (generation == gen) cached = pair
                pair
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                // failed setup poisons the VM — force full reload next time
                cached = null
                NetworkRuntime.bestEffortFailure("ytPoToken.session", t)
                poison("ytPoToken.onPoisoned.session")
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
            val resp = withTimeoutOrNull(playerTimeoutMs) {
                host.request(req, playerTimeoutMs)
            } ?: throw IllegalStateException("ytPoToken player timeout or dead page")
            val pot = resp.str("pot")
            if (!validToken(pot)) throw IllegalStateException("ytPoToken invalid pot")
            pot!!
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            cached = null
            NetworkRuntime.bestEffortFailure("ytPoToken.player", t)
            poison("ytPoToken.onPoisoned.player")
            null
        }
    }

    /** The provider lambda installed into `youtube.ts` (`setPoTokenProvider`). */
    suspend fun mintPair(): YtPoTokenPair? {
        // TS parity (`ytPoToken.tsx`): a dead page always yields null, even
        // with a warm 11h pair cache, so requests go tokenless.
        if (!host.isPageLive()) return null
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
        generation += 1L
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
