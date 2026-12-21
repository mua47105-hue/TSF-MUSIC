package com.tsf.music

import android.content.ContextWrapper
import android.graphics.Bitmap
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.core.content.FileProvider
import com.tsf.music.feature.core.AndroidShareHost
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * #76 direct bitmap-recycle lock: `AndroidShareHost.captureCard` recycles
 * BOTH bitmaps (the rendered source and the 1080×1080 ARGB target) on the
 * normal path AND the exception path — no bitmap outlives the capture call.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ShareCardBitmapRecycleLockTest {

    @get:Rule
    val compose = createComposeRule()

    private val app get() = RuntimeEnvironment.getApplication()

    private var layerRef: androidx.compose.ui.graphics.layer.GraphicsLayer? = null

    private fun acquireLayer() {
        compose.setContent {
            val layer = rememberGraphicsLayer()
            layerRef = layer
        }
        compose.waitForIdle()
    }

    private fun sourceBitmap(): Bitmap =
        Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)

    /**
     * androidx `FileProvider` keeps a process-static path-strategy cache keyed
     * by authority and resolved against the FIRST installing context's cache
     * dir. Robolectric hands every test class a fresh data dir, so the roots
     * cached by an earlier class (or by this one) would break FileProvider
     * users in other classes — clear it before and after use.
     */
    @Before
    fun clearFileProviderStrategyCacheBefore() {
        clearFileProviderStrategyCache()
    }

    @After
    fun clearFileProviderStrategyCacheAfter() {
        clearFileProviderStrategyCache()
    }

    private fun clearFileProviderStrategyCache() {
        runCatching {
            val field = FileProvider::class.java.getDeclaredField("sCache")
            field.isAccessible = true
            @Suppress("UNCHECKED_CAST")
            (field.get(null) as? MutableMap<Any, Any>)?.clear()
        }
    }

    @Test
    fun bothBitmapsAreRecycledOnTheSuccessAndExceptionPaths() {
        acquireLayer()
        val layer = layerRef!!

        // ── success path ────────────────────────────────────────────────
        var sourceA: Bitmap? = null
        var targetA: Bitmap? = null
        val okHost = AndroidShareHost(
            context = app,
            renderLayer = { sourceA = sourceBitmap(); sourceA!! },
            createTarget = { px ->
                targetA = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
                targetA!!
            },
        )
        val uri = runBlocking { okHost.captureCard(layer) }
        assertNotNull("capture must succeed with real pixels", uri)
        assertTrue("source bitmap must be recycled after capture success (#76)", sourceA!!.isRecycled)
        assertTrue("target bitmap must be recycled after capture success (#76)", targetA!!.isRecycled)

        // ── exception path (cache dir becomes unavailable mid-capture) ──
        var sourceB: Bitmap? = null
        var targetB: Bitmap? = null
        val hostile = object : ContextWrapper(app) {
            override fun getCacheDir(): File = throw IllegalStateException("disk gone")
        }
        val failHost = AndroidShareHost(
            context = hostile,
            renderLayer = { sourceB = sourceBitmap(); sourceB!! },
            createTarget = { px ->
                targetB = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
                targetB!!
            },
        )
        val failed = runBlocking { failHost.captureCard(layer) }
        assertNull("capture must fail honestly on the exception path", failed)
        assertTrue("source bitmap must be recycled after failure (#76)", sourceB!!.isRecycled)
        assertTrue("target bitmap must be recycled after failure (#76)", targetB!!.isRecycled)
    }
}
