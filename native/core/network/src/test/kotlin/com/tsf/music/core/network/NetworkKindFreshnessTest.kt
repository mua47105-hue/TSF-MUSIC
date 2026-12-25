package com.tsf.music.core.network

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * A47/F3 — the shipped network-kind cache must not stay frozen at its boot
 * sample: every gate read re-probes the installed provider on the 30s window,
 * forced refresh bypasses the throttle, and transient failures keep the
 * last-known kind while remaining observable (G8).
 */
class NetworkKindFreshnessTest {

    @AfterEach
    fun tearDown() {
        resetImagePrewarmForTests()
        NetworkRuntime.resetForTests()
    }

    @Test
    @DisplayName("A47/F3: currentNetworkKind reprobes the provider after the 30s window without an explicit refresh")
    fun a47CurrentKindObservesTransitionsAfterThrottleWindow() {
        var clock = 40_000L
        var type = "WIFI"
        var probes = 0
        NetworkRuntime.now = { clock }
        networkStateProvider = { probes++; NetworkState(type) }

        assertEquals("wifi", currentNetworkKind())
        assertEquals(1, probes)

        type = "CELLULAR"
        clock += 29_999L
        assertEquals("wifi", currentNetworkKind(), "within the 30s window the cached kind is pinned")
        assertEquals(1, probes)

        clock += 1L
        assertEquals("cellular", currentNetworkKind())
        assertEquals(2, probes)

        type = "MOBILE"
        clock += 30_000L
        assertEquals("cellular", currentNetworkKind())
        assertEquals(3, probes)

        type = "NONE"
        clock += 30_000L
        assertEquals("none", currentNetworkKind())
        assertEquals(4, probes)

        type = "ETHERNET"
        clock += 30_000L
        assertEquals("unknown", currentNetworkKind(), "unknown must never be fabricated as wifi")
        assertEquals(5, probes)
    }

    @Test
    @DisplayName("A47/F3: transient probe failure keeps last-known kind and retries in the next window")
    fun a47CurrentKindKeepsLastKnownOnTransientFailureAndRetries() {
        var clock = 100_000L
        var fail = false
        var type = "WIFI"
        val seen = ArrayList<String>()
        NetworkRuntime.onBestEffortFailure = { stage, _ -> seen.add(stage) }
        NetworkRuntime.now = { clock }
        networkStateProvider = {
            if (fail) throw IllegalStateException("provider blip")
            NetworkState(type)
        }

        assertEquals("wifi", currentNetworkKind())
        fail = true
        type = "CELLULAR"
        clock += 30_000L
        assertEquals("wifi", currentNetworkKind())
        assertEquals(listOf("network.kind"), seen)

        fail = false
        clock += 30_000L
        assertEquals("cellular", currentNetworkKind())
        assertFalse(isNetworkModuleFailed())
    }

    @Test
    @DisplayName("A47/F3: refreshNetworkKindNow(force=true) probes immediately regardless of throttle")
    fun a47ForcedRefreshIgnoresThrottle() {
        var clock = 40_000L
        var type = "WIFI"
        var probes = 0
        NetworkRuntime.now = { clock }
        networkStateProvider = { probes++; NetworkState(type) }

        assertEquals("wifi", currentNetworkKind())
        type = "NONE"
        refreshNetworkKindNow(force = true)
        assertEquals(2, probes)
        assertEquals("none", currentNetworkKind())
    }
}
