package com.tsf.music.core.search

import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import com.tsf.music.core.network.NetworkRuntime
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.math.abs

/** B23 learning locks (`src/search/learn.ts`, S8 replay lock). */
class SearchLearnTest {
    private class MemDeps(
        initialEvents: List<LearnEvent> = emptyList(),
        var disabledFlag: Boolean = false,
    ) : LearnDeps {
        val kv = LinkedHashMap<String, Any?>()
        val events = initialEvents.toList()
        var setCalls = 0
        var sinceArg: Long? = null
        override suspend fun <T> kvGet(key: String): T? {
            @Suppress("UNCHECKED_CAST")
            return kv[key] as? T
        }

        override suspend fun kvSet(key: String, value: Any?) {
            setCalls += 1
            kv[key] = value
        }

        override suspend fun eventsSince(ts: Long): List<LearnEvent> {
            sinceArg = ts
            return events.filter { it.ts >= ts }
        }

        override fun disabled(): Boolean = disabledFlag
    }

    private fun track(id: String, title: String, artist: String, saavnId: String? = null) = Track(
        id = id,
        title = title,
        artist = artist,
        artwork = "",
        duration = 200.0,
        source = TrackSource.SAAVN,
        saavnId = saavnId,
    )

    @BeforeEach
    fun setUp() {
        NetworkRuntime.resetForTests()
    }

    @AfterEach
    fun tearDown() {
        NetworkRuntime.resetForTests()
    }

    @Test
    @DisplayName("B23: rememberResolve/recallResolve kv roundtrip, cap 500 evict oldest, kill switch zero writes")
    fun b23FragmentMemoryAndKillSwitch() = runBlocking {
        val deps = MemDeps()
        assertEquals("searchResolves", FRAGMENT_KEY)
        assertEquals(500, MAX_RESOLVES)
        rememberResolve(
            deps,
            "hum tere bin ab reh nahi sakte",
            track("saavn-1", "Tum Hi Ho", "Mithoon, Arijit Singh", saavnId = "1"),
        )
        assertEquals(1, deps.setCalls)
        val hit = recallResolve(deps, "hum tere bin ab reh nahi sakte")
        assertNotNull(hit)
        assertEquals("saavn-1", hit!!.trackId)
        assertEquals("1", hit.saavnId)
        assertEquals("Tum Hi Ho", hit.title)
        assertEquals("Mithoon, Arijit Singh", hit.artist)
        assertTrue(hit.at > 0L)
        assertNull(recallResolve(deps, "no such query"))

        // evict oldest when >500: prepopulate 500 with ascending timestamps
        val capDeps = MemDeps()
        val seeded = LinkedHashMap<String, ResolvedFragment>()
        for (i in 1..500) {
            seeded["q$i"] = ResolvedFragment("t$i", null, "T$i", "A$i", i.toLong())
        }
        capDeps.kv[FRAGMENT_KEY] = seeded
        NetworkRuntime.now = { 10_000_000L }
        rememberResolve(capDeps, "newest", track("new", "New", "A"))
        @Suppress("UNCHECKED_CAST")
        val map = capDeps.kv[FRAGMENT_KEY] as Map<String, ResolvedFragment>
        assertEquals(500, map.size)
        assertFalse(map.containsKey("q1"))
        assertTrue(map.containsKey("q2"))
        assertTrue(map.containsKey("newest"))
        assertEquals(10_000_000L, map["newest"]!!.at)

        // kill switch pauses S5 writes
        val off = MemDeps(disabledFlag = true)
        rememberResolve(off, "x y z q w e", track("t", "T", "A"))
        assertEquals(0, off.setCalls)
        assertTrue(off.kv.isEmpty())
        // reads still work through recall (returns null on empty kv)
        assertNull(recallResolve(off, "x y z q w e"))
    }

    @Test
    @DisplayName("B23: engagementForQuery same query only, 0.6/click 21d half-life cap 1.2; credibleSearchClicks ≥30% ratio")
    fun b23EngagementAndCredibleClicks() = runBlocking {
        val now = 1_800_000_000_000L
        val hour = 3600_000L
        val day = 24 * hour
        val events = listOf(
            LearnEvent("SEARCH_CLICK", now - hour, "saavn-5", mapOf("normalizedQuery" to "tum hi ho")),
            LearnEvent("SEARCH_CLICK", now - hour / 2, "saavn-5", mapOf("normalizedQuery" to "tum hi ho")),
            // ignored: other query / wrong type / missing trackId / missing payload key
            LearnEvent("SEARCH_CLICK", now - hour, "other-q", mapOf("normalizedQuery" to "kesariya")),
            LearnEvent("TRACK_STARTED", now - hour, "saavn-9", mapOf("normalizedQuery" to "tum hi ho")),
            LearnEvent("SEARCH_CLICK", now - hour, null, mapOf("normalizedQuery" to "tum hi ho")),
            LearnEvent("SEARCH_CLICK", now - hour, "no-q", emptyMap()),
        )
        val deps = MemDeps(events)
        val engagement = engagementForQuery(deps, "tum hi ho", now)
        assertEquals(setOf("saavn-5"), engagement.keys)
        val v = engagement["saavn-5"]!!
        assertTrue(v > 0.8 && v <= 1.2, "v=$v")
        // exact: 0.6·exp(-ln2·1h/21d) + 0.6·exp(-ln2·0.5h/21d)
        val lambda = Math.log(2.0) / (21.0 * 24 * hour)
        val expected = 0.6 * Math.exp(-lambda * hour) + 0.6 * Math.exp(-lambda * hour / 2)
        assertEquals(expected, v, 1e-9)
        assertEquals(now - 21 * day, deps.sinceArg)

        // cap at 1.2 with many fresh clicks
        val many = (1..10).map {
            LearnEvent("SEARCH_CLICK", now, "hot", mapOf("normalizedQuery" to "tum hi ho"))
        }
        assertEquals(1.2, engagementForQuery(MemDeps(many), "tum hi ho", now)["hot"]!!, 1e-9)

        // 21-day decay halves the per-click contribution: 0.6 → 0.3
        val aged = listOf(
            LearnEvent("SEARCH_CLICK", now - 21 * day, "old", mapOf("normalizedQuery" to "tum hi ho")),
        )
        val agedDeps = MemDeps(aged)
        // eventsSince boundary is inclusive in fixture; real ledger reads since
        val decayed = engagementForQuery(agedDeps, "tum hi ho", now)["old"]!!
        assertEquals(0.3, decayed, 1e-9)
        assertEquals(now - 21 * day, agedDeps.sinceArg)

        // kill switch ⇒ empty map
        assertTrue(engagementForQuery(MemDeps(events, disabledFlag = true), "tum hi ho", now).isEmpty())

        // credibleSearchClicks: clicked + listened ratio ≥30%
        val clickEvents = listOf(
            LearnEvent("SEARCH_CLICK", 1, "a", emptyMap()),
            LearnEvent("SEARCH_CLICK", 2, "b", emptyMap()),
            LearnEvent("TRACK_STARTED", 3, "d", emptyMap()),
            LearnEvent("SEARCH_CLICK", 4, "c", emptyMap()),
        )
        val listens = listOf(
            ListenEvidence("a", 3, 0.45),
            ListenEvidence("b", 4, 0.10),
            ListenEvidence("c", 5, 0.299999),
            ListenEvidence("d", 6, 0.95),
        )
        val credited = credibleSearchClicks(clickEvents, listens)
        assertEquals(setOf("a"), credited)
        // exact 30% counts
        assertEquals(
            setOf("c"),
            credibleSearchClicks(listOf(LearnEvent("SEARCH_CLICK", 1, "c")), listOf(ListenEvidence("c", 2, 0.30))),
        )
        assertTrue(abs(30.0 - 0.30 * 100.0) < 1e-9)
    }
}
