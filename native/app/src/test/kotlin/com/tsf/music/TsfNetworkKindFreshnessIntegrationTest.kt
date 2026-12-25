package com.tsf.music

import com.tsf.music.core.audio.NetworkKind
import com.tsf.music.core.audio.freshNetworkKind
import com.tsf.music.core.network.NetworkRuntime
import com.tsf.music.core.network.NetworkState
import com.tsf.music.core.network.currentNetworkKind
import com.tsf.music.core.network.networkStateProvider
import com.tsf.music.core.network.refreshNetworkKind
import com.tsf.music.core.network.resetImagePrewarmForTests
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * A47/F3 — shipped wiring lock for the frozen-boot network kind: the app
 * registers connectivity-change refreshes, both the in-app graph and the
 * background PlaybackService wire fresh probes into prewarm gates, and the
 * manifest carries ACCESS_NETWORK_STATE for the real ConnectivityManager.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TsfNetworkKindFreshnessIntegrationTest {
    private val appDir = System.getProperty("tsf.app.dir")?.let(::File) ?: File(".")
    private val nativeDir = appDir.parentFile ?: File(".")

    @Before
    fun setUp() {
        resetImagePrewarmForTests()
        NetworkRuntime.resetForTests()
        TsfContainer.resetForTests()
    }

    @After
    fun tearDown() {
        TsfContainer.resetForTests()
        NetworkRuntime.resetForTests()
        resetImagePrewarmForTests()
    }

    @Test
    fun shippedGraphAndServiceWiringUsesFreshNetworkKind() {
        val graph = File(appDir, "src/main/kotlin/com/tsf/music/TsfAudioGraph.kt").readText()
        val service = File(
            nativeDir,
            "core/audio/src/main/kotlin/com/tsf/music/core/audio/PlaybackService.kt",
        ).readText()
        val container = File(appDir, "src/main/kotlin/com/tsf/music/TsfContainer.kt").readText()
        for ((name, source) in listOf("TsfAudioGraph" to graph, "PlaybackService" to service)) {
            assertTrue("$name prewarm gate must use the fresh probe", source.contains("networkKind = { freshNetworkKind() }"))
            assertTrue(
                "$name NetworkKindState fetch must trigger the core refresh",
                source.contains("refreshNetworkKind(force = false)"),
            )
            assertTrue(
                "$name NetworkKindState must consult the live kind on reads",
                source.contains("fresh = { freshNetworkKind() }"),
            )
        }
        assertTrue(
            "TsfContainer must register a connectivity-change callback",
            container.contains("registerDefaultNetworkCallback(callback)"),
        )
        assertTrue(
            "TsfContainer connectivity callback must force-refresh the cache",
            container.contains("refreshNetworkKindNow(force = true)"),
        )
        assertTrue("TsfContainer boot refresh must stay wired", container.contains("refreshNetworkKind(force = true)"))
        val manifest = File(appDir, "src/main/AndroidManifest.xml").readText()
        assertTrue(manifest.contains("android.permission.ACCESS_NETWORK_STATE"))
    }

    @Test
    fun shippedAudioGraphBootsAndObservesProviderTransitions() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        TsfContainer.init(app)
        // Robolectric installs a default ConnectivityManager provider; swap in
        // a mutable provider to simulate transport changes after boot.
        var clock = 40_000L
        var type = "WIFI"
        NetworkRuntime.now = { clock }
        networkStateProvider = { NetworkState(type) }
        refreshNetworkKind(force = true)
        val graph = TsfContainer.audioGraph()
        assertNotNull(graph.player)
        assertEquals("wifi", currentNetworkKind())

        type = "CELLULAR"
        clock += 30_000L
        assertEquals("cellular", currentNetworkKind())
        assertEquals(NetworkKind.CELLULAR, freshNetworkKind())

        type = "NONE"
        clock += 30_000L
        assertEquals("none", currentNetworkKind())
        assertEquals(NetworkKind.NONE, freshNetworkKind())

        TsfContainer.resetForTests()
    }
}
