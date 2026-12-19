package com.tsf.music.core.network

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * Network-kind mapping (A47) and honest fresh-share copy (A46).
 */
class NetworkKindAndCopyTest {

    @AfterEach
    fun tearDown() {
        resetImagePrewarmForTests()
        NetworkRuntime.resetForTests()
    }

    @Test
    @DisplayName("A46: maxFreshRowsForResume caps freshly added rows at 30% at every size")
    fun a46FreshRowCap() {
        assertEquals(0, maxFreshRowsForResume(0, 0))
        assertEquals(3, maxFreshRowsForResume(10, 7))
        assertEquals(5, maxFreshRowsForResume(30, 25))
        assertEquals(0, maxFreshRowsForResume(3, 3))
        // Never exceeds floor(target * freshShare).
        for (target in 0..60) {
            val seeds = maxOf(1, target - 3)
            val fresh = maxFreshRowsForResume(target, seeds)
            assertFalse(fresh > kotlin.math.floor(target * 0.3).toInt())
            assertFalse(fresh > maxOf(0, target - seeds))
        }
    }

    @Test
    @DisplayName("A47: WIFI->wifi, CELLULAR/MOBILE->cellular, NONE->none, unknown never fabricated")
    fun a47NetworkKindMapping() = runBlocking {
        var type = "WIFI"
        networkStateProvider = { NetworkState(type) }
        refreshNetworkKind(force = true)
        assertEquals("wifi", currentNetworkKind())

        type = "CELLULAR"
        refreshNetworkKind(force = true)
        assertEquals("cellular", currentNetworkKind())
        type = "MOBILE"
        refreshNetworkKind(force = true)
        assertEquals("cellular", currentNetworkKind())
        type = "NONE"
        refreshNetworkKind(force = true)
        assertEquals("none", currentNetworkKind())
        type = "ETHERNET"
        refreshNetworkKind(force = true)
        assertEquals("unknown", currentNetworkKind())
    }

    @Test
    @DisplayName("A47: transient state failure keeps last-known kind; injection overrides provider")
    fun a47TransientAndInjection() = runBlocking {
        val seen = ArrayList<String>()
        NetworkRuntime.onBestEffortFailure = { stage, _ -> seen.add(stage) }
        var calls = 0
        networkStateProvider = {
            calls++
            if (calls == 1) NetworkState("WIFI") else throw IllegalStateException("transient")
        }
        refreshNetworkKind(force = true)
        assertEquals("wifi", currentNetworkKind())
        refreshNetworkKind(force = true)
        assertEquals("wifi", currentNetworkKind()) // last-known retained
        // The transient failure is observable, not silently swallowed (G8).
        assertEquals(listOf("network.kind"), seen)
        assertFalse(isNetworkModuleFailed())

        setNetworkKindForTests("cellular")
        assertEquals("cellular", currentNetworkKind())
        refreshNetworkKind(force = true)
        assertEquals("cellular", currentNetworkKind()) // injected wins, no provider call
        assertEquals(2, calls)
    }

    @Test
    @DisplayName("G8/A47: missing network-state provider degrades to unknown and is reported")
    fun a47MissingProviderIsObservable() = runBlocking {
        networkStateProvider = null
        setNetworkKindForTests("cellular")
        refreshNetworkKind(force = true) // injected kind wins; no provider probe
        assertEquals("cellular", currentNetworkKind())
        assertFalse(isNetworkModuleFailed())

        setNetworkKindForTests(null)
        val seen = ArrayList<String>()
        NetworkRuntime.onBestEffortFailure = { stage, _ -> seen.add(stage) }
        refreshNetworkKind(force = true)
        assertEquals("unknown", currentNetworkKind())
        assertTrue(isNetworkModuleFailed())
        assertEquals(listOf("network.kind.missing"), seen)
    }

    @Test
    @DisplayName("A47: network kind refresh is throttled to 30_000ms")
    fun a47Throttle() = runBlocking {
        var clock = 40_000L
        NetworkRuntime.now = { clock }
        var calls = 0
        networkStateProvider = { calls++; NetworkState("WIFI") }
        refreshNetworkKind()
        assertEquals(1, calls)
        refreshNetworkKind()
        assertEquals(1, calls) // throttled
        clock += 30_000L
        refreshNetworkKind()
        assertEquals(2, calls)
        assertEquals(30_000L, ImagePrewarmLimits.netRefreshMs)
    }
}
