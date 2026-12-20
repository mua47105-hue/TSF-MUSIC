package com.tsf.music

import android.content.Context
import android.os.SystemClock
import android.view.MotionEvent
import android.webkit.WebView
import com.tsf.music.core.network.NetworkRuntime
import java.io.File
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/**
 * A33 (#5) — Robolectric + source lock for the real hidden WebView host:
 * exact three-origin navigation gate, 1×1 alpha=0.01 pointer-events-none
 * container, JavaScript/DOM/multiple-window settings, page message plumbing
 * and install/uninstall/reset wiring at the app root.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class A33_PoTokenWebViewHostTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
    }

    @After
    fun tearDown() {
        NetworkRuntime.resetForTests()
    }

    @Test
    fun originAllowlistIsExactlyThreeHttpsOrigins() {
        assertTrue(isAllowedPoTokenOrigin("https://www.youtube.com/"))
        assertTrue(isAllowedPoTokenOrigin("https://youtube.com"))
        assertTrue(isAllowedPoTokenOrigin("https://jnn-pa.googleapis.com/\$rpc/google.internal.waa.v1.Waa/GenerateIT"))
        assertTrue(isAllowedPoTokenOrigin("https://WWW.YOUTUBE.COM:443/watch"))
        assertFalse(isAllowedPoTokenOrigin("http://www.youtube.com/"))
        assertFalse(isAllowedPoTokenOrigin("https://www.youtube.com.evil.example/"))
        assertFalse(isAllowedPoTokenOrigin("https://www.youtube.com@evil.example/"))
        assertFalse(isAllowedPoTokenOrigin("https://m.youtube.com/"))
        assertFalse(isAllowedPoTokenOrigin("https://www.youtube.com:444/"))
        assertFalse(isAllowedPoTokenOrigin("https://jnn-pa.googleapis.com.evil.example/"))
        assertFalse(isAllowedPoTokenOrigin("about:blank"))
        assertFalse(isAllowedPoTokenOrigin(""))
        assertFalse(isAllowedPoTokenOrigin(null))
    }

    @Test
    fun hiddenHostConfigIsOneByOneAlpha001PointerNoneMultipleWindowsOff() {
        val host = PoTokenWebViewHost(context)
        try {
            val container = host.view
            assertEquals(0.01f, container.alpha, 0.0001f)
            assertEquals(1, container.childCount)
            val web = container.getChildAt(0) as WebView
            assertEquals(0.01f, web.alpha, 0.0001f)
            assertTrue(web.settings.javaScriptEnabled)
            assertTrue(web.settings.domStorageEnabled)
            assertFalse(web.settings.supportMultipleWindows())
            assertFalse(web.settings.javaScriptCanOpenWindowsAutomatically)
            assertFalse(web.settings.allowFileAccess)
            assertFalse(web.isClickable)
            assertFalse(web.isFocusable)
            assertFalse(web.isFocusableInTouchMode)

            val shadow = Shadows.shadowOf(web)
            assertNotNull(shadow.getJavascriptInterface("ReactNativeWebView"))
            val loaded = shadow.lastLoadDataWithBaseURL
            assertNotNull(loaded)
            assertEquals("https://www.youtube.com", loaded.baseUrl)
            assertEquals("text/html", loaded.mimeType)
            assertTrue(loaded.data.contains("window.__ytOnMsg"))
            assertTrue(
                loaded.data.contains(
                    "https://jnn-pa.googleapis.com/\$rpc/google.internal.waa.v1.Waa/GenerateIT",
                ),
            )

            val down = MotionEvent.obtain(
                SystemClock.uptimeMillis(),
                SystemClock.uptimeMillis(),
                MotionEvent.ACTION_DOWN,
                0.5f,
                0.5f,
                0,
            )
            assertFalse("host must not consume touches", container.dispatchTouchEvent(down))
            down.recycle()

            assertFalse(host.isPageLive())
            host.handleBridgeMessage("""{"type":"yt-page-live"}""")
            assertTrue(host.isPageLive())
        } finally {
            host.destroy()
        }
    }

    @Test
    fun hostPostsRequestsToPageAndResolvesPageReplies() = runBlocking {
        NetworkRuntime.now = { 1234L }
        val host = PoTokenWebViewHost(context)
        try {
            val web = host.view.getChildAt(0) as WebView
            val shadow = Shadows.shadowOf(web)
            host.handleBridgeMessage("""{"type":"yt-page-live"}""")
            assertTrue(host.isPageLive())

            var result: JsonObject? = null
            val job = async {
                result = host.request(buildJsonObject { put("type", "yt-mint-session") }, 5_000L)
            }
            yield()
            val script = shadow.lastEvaluatedJavascript
            assertNotNull(script)
            assertTrue(script.contains("window.__ytOnMsg("))
            assertTrue(script.contains("r1_1234"))
            host.handleBridgeMessage(
                """{"type":"yt-session","reqId":"r1_1234","visitorData":"v","webPot":"0123456789abcdef"}""",
            )
            job.await()
            assertNotNull(result)
            assertEquals("0123456789abcdef", result!!["webPot"]?.toString()?.trim('"'))

            var errorResult: JsonObject? = null
            val errorJob = async {
                errorResult = host.request(
                    buildJsonObject {
                        put("type", "yt-mint-player")
                        put("videoId", "video123456")
                    },
                    5_000L,
                )
            }
            yield()
            assertTrue(shadow.lastEvaluatedJavascript.contains("r2_1234"))
            host.handleBridgeMessage("""{"type":"yt-error","reqId":"r2_1234","error":"bad"}""")
            errorJob.await()
            assertNull(errorResult)

            host.onPoisoned()
            assertFalse(host.isPageLive())
            assertTrue(shadow.lastLoadDataWithBaseURL.data.contains("window.__ytOnMsg"))
            host.handleBridgeMessage("""{"type":"yt-page-live"}""")
            assertTrue(host.isPageLive())
        } finally {
            host.destroy()
        }
    }

    @Test
    fun appRootMountsHostOnceAndSourceLocksWebViewSettings() {
        val appDir = System.getProperty("tsf.app.dir")?.let(::File) ?: File(".")
        val hostSource = File(appDir, "src/main/kotlin/com/tsf/music/PoTokenWebViewHost.kt").readText()
        val appSource = File(appDir, "src/main/kotlin/com/tsf/music/TsfApp.kt").readText()
        for (marker in listOf(
            "class PoTokenWebViewHost(context: Context) : PoWebViewHost",
            "settings.javaScriptEnabled = config.javaScriptEnabled",
            "settings.domStorageEnabled = config.domStorageEnabled",
            "settings.setSupportMultipleWindows(config.supportMultipleWindows)",
            "isAllowedPoTokenOrigin(request?.url?.toString())",
            "loadDataWithBaseURL(",
            "YT_PO_PAGE_HTML",
            "addJavascriptInterface(PoTokenPageBridge",
            "window.__ytOnMsg",
            "override fun onPoisoned()",
            "bridge.install()",
            "bridge.uninstall()",
            "bridge.reset()",
            ".size(YT_PO_VIEW_SIZE_DP.dp)",
            ".alpha(YT_PO_ALPHA)",
            "PoTokenPassThroughLayout",
            "dispatchTouchEvent(ev: MotionEvent?): Boolean",
        )) {
            assertTrue("host source missing $marker", hostSource.contains(marker))
        }
        assertEquals(
            "YtPoTokenHost must mount exactly once at the app root",
            1,
            Regex("YtPoTokenHost\\(").findAll(appSource).count(),
        )
        assertTrue(appSource.contains("YtPoTokenHost(modifier = Modifier.align(Alignment.TopStart))"))

        val configPath = File(
            appDir.parentFile,
            "core/network/src/main/kotlin/com/tsf/music/core/network/YtPoToken.kt",
        )
        val configSource = configPath.readText()
        assertTrue(configSource.contains("val pointerEventsNone: Boolean = true"))
        assertTrue(configSource.contains("val supportMultipleWindows: Boolean = YT_PO_MULTIPLE_WINDOWS"))
    }
}
