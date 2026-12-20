package com.tsf.music

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.webkit.JavascriptInterface
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.tsf.music.core.network.NetworkRuntime
import com.tsf.music.core.network.PoWebViewConfig
import com.tsf.music.core.network.PoWebViewHost
import com.tsf.music.core.network.YT_PO_ALPHA
import com.tsf.music.core.network.YT_PO_ORIGIN_ALLOWLIST
import com.tsf.music.core.network.YT_PO_PAGE_HTML
import com.tsf.music.core.network.YT_PO_VIEW_SIZE_DP
import com.tsf.music.core.network.YtPoTokenBridge
import com.tsf.music.core.network.poWebViewConfig
import com.tsf.music.core.network.str
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Exact three-origin check for the hidden PO-token WebView. Mirrors
 * react-native-webview's `originWhitelist` navigation gate: only the
 * allowlisted HTTPS origins (default port 443) may be navigated to.
 */
internal fun isAllowedPoTokenOrigin(url: String?): Boolean {
    if (url.isNullOrEmpty()) return false
    val uri = Uri.parse(url)
    if (!"https".equals(uri.scheme, ignoreCase = true)) return false
    val host = uri.host?.lowercase() ?: return false
    val port = uri.port
    val origin = if (port == -1 || port == 443) "https://$host" else "https://$host:$port"
    return origin in YT_PO_ORIGIN_ALLOWLIST
}

/** JS string literal encoder for injecting the request envelope into the page. */
internal fun jsStringLiteral(value: String): String = buildString {
    append('"')
    for (ch in value) {
        when (ch) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            '\u2028' -> append("\\u2028")
            '\u2029' -> append("\\u2029")
            else -> if (ch.code < 0x20) append("\\u%04x".format(ch.code)) else append(ch)
        }
    }
    append('"')
}

/** FrameLayout that never consumes touches (CSS `pointer-events: none`). */
internal class PoTokenPassThroughLayout(context: Context) : FrameLayout(context) {
    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean {
        return false
    }

    override fun onInterceptTouchEvent(ev: MotionEvent?): Boolean {
        return false
    }

    override fun onTouchEvent(event: MotionEvent?): Boolean {
        return false
    }
}

/** Public so the WebView JS bridge can reflectively invoke [postMessage]. */
class PoTokenPageBridge internal constructor(
    private val host: PoTokenWebViewHost,
) {
    @JavascriptInterface
    fun postMessage(raw: String?) {
        if (raw != null) host.handleBridgeMessage(raw)
    }
}

/**
 * A33 — real hidden Android WebView host for the BotGuard PO-token page.
 * Mounted once at the app root by [YtPoTokenHost].
 */
@SuppressLint("SetJavaScriptEnabled")
class PoTokenWebViewHost(context: Context) : PoWebViewHost {
    private val config: PoWebViewConfig = poWebViewConfig()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val pending = ConcurrentHashMap<String, CompletableDeferred<JsonObject?>>()
    private val requestSeq = AtomicLong(0L)
    @Volatile private var pageLive = false
    @Volatile private var destroyed = false

    val view: FrameLayout = PoTokenPassThroughLayout(context).apply {
        alpha = config.alpha
        setBackgroundColor(Color.TRANSPARENT)
        isClickable = false
        isFocusable = false
        isFocusableInTouchMode = false
    }

    private val webView: WebView = WebView(context).apply {
        alpha = config.alpha
        setBackgroundColor(Color.TRANSPARENT)
        isClickable = false
        isFocusable = false
        isFocusableInTouchMode = false
        settings.javaScriptEnabled = config.javaScriptEnabled
        settings.domStorageEnabled = config.domStorageEnabled
        settings.javaScriptCanOpenWindowsAutomatically = false
        settings.setSupportMultipleWindows(config.supportMultipleWindows)
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        settings.mediaPlaybackRequiresUserGesture = true
        webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                return !isAllowedPoTokenOrigin(request?.url?.toString())
            }

            @Deprecated("Deprecated in Java")
            override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                return !isAllowedPoTokenOrigin(url)
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?,
            ) {
                if (request?.isForMainFrame == true) pageLive = false
            }
        }
        addJavascriptInterface(PoTokenPageBridge(this@PoTokenWebViewHost), "ReactNativeWebView")
    }

    init {
        view.addView(webView, FrameLayout.LayoutParams(1, 1))
        reloadPage()
    }

    internal fun handleBridgeMessage(raw: String) {
        val message = try {
            Json.parseToJsonElement(raw) as? JsonObject
        } catch (t: Throwable) {
            NetworkRuntime.bestEffortFailure("ytPoToken.page.message", t)
            null
        } ?: return
        when (message.str("type")) {
            "yt-page-live" -> pageLive = true
            "yt-session", "yt-player-pot" -> completeRequest(message, message)
            "yt-error" -> completeRequest(message, null)
            else -> NetworkRuntime.bestEffortFailure(
                "ytPoToken.page.message",
                IllegalStateException("unknown page message type"),
            )
        }
    }

    private fun completeRequest(message: JsonObject, response: JsonObject?) {
        val reqId = message.str("reqId") ?: return
        val deferred = pending.remove(reqId) ?: return
        deferred.complete(response)
    }

    override fun isPageLive(): Boolean = pageLive && !destroyed

    override suspend fun request(payload: JsonObject, timeoutMs: Long): JsonObject? {
        if (!isPageLive()) return null
        val reqId = "r${requestSeq.incrementAndGet()}_${NetworkRuntime.nowMs()}"
        val envelope = buildJsonObject {
            payload.forEach { (key, value) -> put(key, value) }
            put("reqId", reqId)
        }
        val deferred = CompletableDeferred<JsonObject?>()
        pending[reqId] = deferred
        try {
            val script = "window.__ytOnMsg(${jsStringLiteral(envelope.toString())}); true;"
            runOnMain {
                if (!destroyed) webView.evaluateJavascript(script, null)
            }
            return withTimeoutOrNull(timeoutMs) { deferred.await() }
        } finally {
            pending.remove(reqId)
        }
    }

    override fun onPoisoned() {
        pageLive = false
        val pendingNow = pending.values.toList()
        pending.clear()
        pendingNow.forEach { it.complete(null) }
        reloadPage()
    }

    private fun reloadPage() {
        runOnMain {
            if (destroyed) return@runOnMain
            webView.stopLoading()
            pageLive = false
            webView.loadDataWithBaseURL(
                config.baseUrl,
                YT_PO_PAGE_HTML,
                "text/html",
                "utf-8",
                null,
            )
        }
    }

    fun destroy() {
        destroyed = true
        pageLive = false
        val pendingNow = pending.values.toList()
        pending.clear()
        pendingNow.forEach { it.complete(null) }
        runOnMain {
            view.removeView(webView)
            webView.removeJavascriptInterface("ReactNativeWebView")
            webView.stopLoading()
            webView.destroy()
        }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else mainHandler.post(block)
    }
}

/** Mounts the hidden 1×1 PO-token WebView once and wires/unwires the provider. */
@Composable
fun YtPoTokenHost(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val host = remember { PoTokenWebViewHost(context) }
    val bridge = remember(host) { YtPoTokenBridge(host) }
    DisposableEffect(bridge) {
        bridge.install()
        onDispose {
            bridge.uninstall()
            bridge.reset()
            host.destroy()
        }
    }
    AndroidView(
        factory = { host.view },
        modifier = modifier
            .size(YT_PO_VIEW_SIZE_DP.dp)
            .alpha(YT_PO_ALPHA)
            .testTag("yt-po-token-webview"),
    )
}
