package com.tsf.music

import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import android.net.Uri
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.core.content.FileProvider
import com.tsf.music.feature.core.AndroidShareHost
import com.tsf.music.core.network.NetworkRuntime
import com.tsf.music.feature.core.ShareSpec
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * P1 #63: the shipped app registers the share FileProvider + cache path and
 * the default AndroidShareHost captures a real PNG to a content:// URI.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ShareProviderTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun fileProviderManifestAndAndroidShareHostCaptureWorkTogether() {
        val context = RuntimeEnvironment.getApplication()
        val authority = "${context.packageName}.fileprovider"
        val info = context.packageManager.resolveContentProvider(authority, PackageManager.GET_META_DATA)
        assertNotNull("FileProvider authority $authority not registered", info)
        assertEquals("androidx.core.content.FileProvider", info!!.name)
        assertFalse(info.exported)
        assertTrue(info.grantUriPermissions)
        assertTrue(
            info.metaData?.containsKey("android.support.FILE_PROVIDER_PATHS") == true,
        )

        // Direct FileProvider path check (same cacheDir root the host writes to).
        val dir = File(context.cacheDir, ShareSpec.FILE_DIR).apply { mkdirs() }
        val probe = File(dir, "probe.png").apply { writeBytes(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)) }
        val probeUri = FileProvider.getUriForFile(context, authority, probe)
        assertEquals("content", probeUri.scheme)
        assertEquals(authority, probeUri.authority)
        assertTrue(probeUri.toString().contains("probe.png"))

        lateinit var capturedLayer: GraphicsLayer
        composeRule.setContent {
            capturedLayer = rememberGraphicsLayer()
        }
        composeRule.waitForIdle()
        val failures = mutableListOf<Pair<String, Throwable>>()
        val previousObserver = NetworkRuntime.onBestEffortFailure
        NetworkRuntime.onBestEffortFailure = { stage, cause -> failures += stage to cause }
        val rendered = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply {
            eraseColor(AndroidColor.RED)
        }
        val uri = try {
            runBlocking {
                AndroidShareHost(context, renderLayer = { rendered }).captureCard(capturedLayer)
            }
        } finally {
            NetworkRuntime.onBestEffortFailure = previousObserver
        }
        assertTrue("capture failure observed: $failures", failures.isEmpty())
        assertNotNull("captureCard must return a FileProvider content URI; failures=$failures", uri)
        assertEquals(authority, Uri.parse(uri).authority)
        assertTrue(uri!!.startsWith("content://$authority/"))
        val file = File(dir, "${ShareSpec.FILE_NAME}.png")
        assertTrue("captured PNG missing at ${file.absolutePath}", file.isFile)
        assertTrue("captured PNG is empty", file.length() > 0)
    }
}
