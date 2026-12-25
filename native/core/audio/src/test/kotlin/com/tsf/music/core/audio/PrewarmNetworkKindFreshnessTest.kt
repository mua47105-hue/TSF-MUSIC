package com.tsf.music.core.audio

import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import com.tsf.music.core.network.NetworkRuntime
import com.tsf.music.core.network.NetworkState
import com.tsf.music.core.network.currentNetworkKind
import com.tsf.music.core.network.networkStateProvider
import com.tsf.music.core.network.refreshNetworkKind
import com.tsf.music.core.network.resetImagePrewarmForTests
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * A47/F3 — the shipped prewarm gates (PrewarmManager + ImagePrewarmManager)
 * must observe Wi-Fi/cellular/offline transitions after boot through the
 * shared live network-kind probe, never a frozen boot snapshot.
 */
class PrewarmNetworkKindFreshnessTest {

    private fun track(id: String) = Track(
        id = id,
        title = "Title $id",
        artist = "Artist $id",
        artwork = "https://art/$id.jpg",
        duration = 180_000.0,
        source = TrackSource.SAAVN,
    )

    @AfterEach
    fun tearDown() {
        resetImagePrewarmForTests()
        NetworkRuntime.resetForTests()
    }

    @Test
    @DisplayName("A47/F3: shipped PrewarmManager gate observes WiFi->cellular->offline after boot")
    fun shippedPrewarmGateTracksTransportTransitions() = runBlocking {
        var clock = 40_000L
        var type = "WIFI"
        NetworkRuntime.now = { clock }
        networkStateProvider = { NetworkState(type) }
        refreshNetworkKind(force = true) // boot sample
        assertEquals("wifi", currentNetworkKind())

        val fetched = ArrayList<String>()
        val manager = PrewarmManager(
            dataSaverActive = { false },
            networkKind = { freshNetworkKind() },
            now = { clock },
            rangeFetcher = RangeFetcher { url, _ -> fetched += url },
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
        )
        assertTrue(manager.rangePrewarmUrl("https://cdn/a", RangeWarmOptions(now = 1_000L)))

        type = "CELLULAR"
        clock += 30_000L
        assertFalse(manager.rangePrewarmUrl("https://cdn/b", RangeWarmOptions(now = 2_000L)))

        type = "NONE"
        clock += 30_000L
        assertFalse(manager.rangePrewarmUrl("https://cdn/c", RangeWarmOptions(now = 3_000L)))
        assertEquals(listOf("https://cdn/a"), fetched)

        var resolverCalls = 0
        val primed = PrewarmManager(
            defaultResolver = PrewarmResolver {
                resolverCalls++
                PrewarmResult("https://cdn/${it.id}")
            },
            dataSaverActive = { false },
            networkKind = { freshNetworkKind() },
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
        )
        primed.primePrewarm(listOf(track("anchor"), track("b")), 0)
        assertEquals(0, resolverCalls, "offline must not resolve/park upcoming rows")
        assertEquals(0, primed.prewarmSize())
    }

    @Test
    @DisplayName("A47/F3: shipped ImagePrewarm gate stops on cellular + Data Saver and on offline")
    fun shippedImagePrewarmGateTracksTransportTransitions() = runBlocking {
        var clock = 50_000L
        var type = "WIFI"
        NetworkRuntime.now = { clock }
        networkStateProvider = { NetworkState(type) }
        refreshNetworkKind(force = true) // boot sample

        val fired = ArrayList<String>()
        val state = NetworkKindState(
            fetch = {
                refreshNetworkKind(force = false)
                freshNetworkKind()
            },
            fresh = { freshNetworkKind() },
        )
        val manager = ImagePrewarmManager(
            dataSaverActive = { true },
            networkState = state,
            prefetcher = ImagePrefetcher { uri -> fired += uri; true },
            now = { 1_000L },
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
        )
        val q = (0..6).map { track("t$it") }
        manager.primeImagePrewarm(q, 0)
        assertEquals((1 until 6).map { "https://art/t$it.jpg" }, fired)

        type = "CELLULAR"
        clock += 30_000L
        state.refresh(force = true)
        assertEquals(NetworkKind.CELLULAR, state.current())
        assertEquals(NetworkKind.CELLULAR, manager.currentNetworkKind())
        val before = fired.size
        manager.primeImagePrewarm(q, 1)
        assertEquals(before, fired.size, "cellular + data saver must not prefetch")
        assertEquals(5, manager.imagePrewarmSize())

        type = "NONE"
        clock += 30_000L
        state.refresh(force = true)
        assertEquals(NetworkKind.NONE, state.current())
        val offlineFired = ArrayList<String>()
        val offline = ImagePrewarmManager(
            dataSaverActive = { false },
            networkState = state,
            prefetcher = ImagePrefetcher { uri -> offlineFired += uri; true },
            now = { 1_000L },
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
        )
        offline.primeImagePrewarm(q, 0)
        assertTrue(offlineFired.isEmpty(), "offline must not prefetch artwork")
        assertEquals(0, offline.imagePrewarmSize())
    }
}
