package com.tsf.music.core.network

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.coroutines.resumeWithException

/**
 * LRCLIB catalog locks (A18, A19) against `src/api/lrclib.ts`:
 * two-shot order, first-row discipline, TTLs, UA/5s budget, LRU-100,
 * abort-never-caches and in-flight slot hygiene. No network: every call
 * is routed through the injected fetch seam.
 */
class LrclibCacheTest {

    @AfterEach
    fun tearDown() {
        NetworkRuntime.resetForTests()
        clearLrclibCachesForTests()
    }

    private fun lrclibRow(plain: String? = null, synced: String? = null): String {
        val parts = ArrayList<String>()
        if (plain != null) parts.add("\"plainLyrics\":${jsonStr(plain)}")
        if (synced != null) parts.add("\"syncedLyrics\":${jsonStr(synced)}")
        return "{${parts.joinToString(",")}}"
    }

    @Test
    @DisplayName("A18: two-shot order track_name+artist_name then q, headers/UA exact, !ok and blank first row fall through")
    fun a18TwoShotOrderAndHeaders() = runBlocking {
        val urls = ArrayList<String>()
        val headers = ArrayList<Map<String, String>>()
        val methods = ArrayList<String>()
        var shot = 0
        val title = "Tum Hi Ho & More"
        val artist = "Arijit Singh"

        NetworkRuntime.fetchImpl = FetchFn { url, init, _ ->
            urls.add(url)
            headers.add(init.headers)
            methods.add(init.method)
            shot += 1
            when (shot) {
                // 1) precise shot fails (!ok) => fall through to free-form q
                1 -> FetchResponse(503, "unavailable")
                // 2) free-form shot returns the hit
                2 -> FetchResponse(200, "[${lrclibRow(plain = "from-freeform", synced = "[00:01.00] synced")}]")
                // 3) precise shot returns [] => fall through
                3 -> FetchResponse(200, "[]")
                // 4) free-form returns the hit
                4 -> FetchResponse(200, "[${lrclibRow(plain = "from-second-shot")}]")
                // 5) precise shot returns a blank first row => falls through too
                5 -> FetchResponse(200, "[${lrclibRow(plain = "", synced = "")}]")
                6 -> FetchResponse(200, "[${lrclibRow(plain = "after-blank")}]")
                // 7) precise shot succeeds => no second shot
                else -> FetchResponse(200, "[${lrclibRow(plain = "first-shot-hit")}]")
            }
        }

        assertEquals("from-freeform", fetchPlainLyrics(title, artist))
        assertEquals(2, urls.size)
        val firstQuery = urls[0].substringAfter('?')
        val expectedFirst = "track_name=${java.net.URLEncoder.encode(title, "UTF-8")}" +
            "&artist_name=${java.net.URLEncoder.encode(artist, "UTF-8")}"
        assertEquals(expectedFirst, firstQuery)
        assertEquals("track_name=Tum+Hi+Ho+%26+More&artist_name=Arijit+Singh", firstQuery)
        assertTrue(urls[0].startsWith("https://lrclib.net/api/search?"))
        val secondQuery = urls[1].substringAfter('?')
        assertEquals("q=Tum+Hi+Ho+%26+More+Arijit+Singh", secondQuery)
        for ((i, h) in headers.withIndex()) {
            assertEquals("TSF-Music/3.3 (https://github.com/mua47105-hue/TSF-MUSIC)", h["User-Agent"], "UA on call $i")
            assertEquals("application/json", h["Accept"], "Accept on call $i")
            assertEquals("GET", methods[i])
        }

        // Empty rows on the precise shot also fall through.
        assertEquals("from-second-shot", fetchPlainLyrics("Empty First", "Artist"))
        assertEquals(4, urls.size)

        // A blank first row (instrumental placeholder) falls through as well.
        assertEquals("after-blank", fetchPlainLyrics("Blank First", "Artist"))
        assertEquals(6, urls.size)

        // Successful precise shot stops after ONE call (two-shot is lazy).
        assertEquals("first-shot-hit", fetchPlainLyrics("One Shot", "Artist"))
        assertEquals(7, urls.size)
    }

    @Test
    @DisplayName("A18: first row only — plain+synced read from the same row; synced-only row feeds plain; plain-only leaves synced null")
    fun a18FirstRowDiscipline() = runBlocking {
        var calls = 0
        var body = ""
        NetworkRuntime.fetchImpl = FetchFn { _, _, _ ->
            calls += 1
            FetchResponse(200, body)
        }

        // Two rows: only row[0] may be consumed.
        body = "[${lrclibRow(plain = "ROW0 plain", synced = "[00:01.00] ROW0 synced")}," +
            "${lrclibRow(plain = "ROW1 plain", synced = "[00:02.00] ROW1 synced")}]"
        assertEquals("ROW0 plain", fetchPlainLyrics("Row Discipline", "Artist"))
        assertEquals("[00:01.00] ROW0 synced", fetchSyncedLyrics("Row Discipline", "Artist"))
        assertEquals(1, calls, "plain + synced share ONE catalog call / cache entry")

        // Synced-only row: TS `plain = plainLyrics || syncedLyrics || ''` => plain mirrors synced.
        body = "[${lrclibRow(synced = "[00:03.00] only synced")}]"
        assertEquals("[00:03.00] only synced", fetchPlainLyrics("Synced Only", "Artist"))
        assertEquals("[00:03.00] only synced", fetchSyncedLyrics("Synced Only", "Artist"))
        assertEquals(2, calls)

        // Plain-only row: synced must stay null (never borrowed).
        body = "[${lrclibRow(plain = "only plain")}]"
        assertNull(fetchSyncedLyrics("Plain Only", "Artist"))
        assertEquals("only plain", fetchPlainLyrics("Plain Only", "Artist"))
        assertEquals(3, calls)
    }

    @Test
    @DisplayName("A18: hit TTL 30min, null tombstone TTL 60s, expiry refetches")
    fun a18Ttls() = runBlocking {
        var clock = 1_000_000L
        NetworkRuntime.now = { clock }
        var calls = 0
        var payload = "[${lrclibRow(plain = "v1")}]"
        var status = 200

        NetworkRuntime.fetchImpl = FetchFn { _, _, _ ->
            calls += 1
            FetchResponse(status, payload)
        }

        val hitTtl = 30 * 60 * 1000L
        val nullTtl = 60 * 1000L

        // Hit cached at t0 and fresh at t0 + 30min - 1ms.
        assertEquals("v1", fetchPlainLyrics("Hit Song", "Artist"))
        assertEquals(1, calls)
        clock += hitTtl - 1
        assertEquals("v1", fetchPlainLyrics("Hit Song", "Artist"))
        assertEquals(1, calls)
        // At exactly t0 + 30min the entry expires and refetches.
        payload = "[${lrclibRow(plain = "v2")}]"
        clock += 1
        assertEquals("v2", fetchPlainLyrics("Hit Song", "Artist"))
        assertEquals(2, calls)

        // Null tombstone: all shots fail => two fetches, cached null for 60s.
        status = 500
        val nullCallsBefore = calls
        assertNull(fetchPlainLyrics("Missing Song", "Artist"))
        assertEquals(nullCallsBefore + 2, calls, "failed lookup tries both shots")
        clock += nullTtl - 1
        assertNull(fetchPlainLyrics("Missing Song", "Artist"))
        assertEquals(nullCallsBefore + 2, calls, "tombstone serves null without refetch")
        // At exactly 60s the tombstone expires.
        clock += 1
        assertNull(fetchPlainLyrics("Missing Song", "Artist"))
        assertEquals(nullCallsBefore + 4, calls, "expired tombstone refetches")
    }

    @Test
    @DisplayName("A18: LRU-100 evicts least-recently-used; get refreshes recency")
    fun a18Lru100() = runBlocking {
        val fetched = ArrayList<String>()
        NetworkRuntime.fetchImpl = FetchFn { url, _, _ ->
            val title = queryParams(url)["track_name"] ?: "?"
            fetched.add(title)
            FetchResponse(200, "[${lrclibRow(plain = "lyrics-$title")}]")
        }

        for (i in 0 until 100) {
            assertEquals("lyrics-k$i", fetchPlainLyrics("k$i", "a"))
        }
        assertEquals(100, fetched.size)

        // Touch k0 => recency refreshed (no fetch).
        assertEquals("lyrics-k0", fetchPlainLyrics("k0", "a"))
        assertEquals(100, fetched.size)

        // Add k100 => capacity 101 evicts the true LRU (k1), not k0.
        assertEquals("lyrics-k100", fetchPlainLyrics("k100", "a"))
        assertEquals(101, fetched.size)
        assertEquals("lyrics-k0", fetchPlainLyrics("k0", "a"))
        assertEquals(101, fetched.size, "k0 stayed resident after recency refresh")

        // k1 was evicted => refetch.
        assertEquals("lyrics-k1", fetchPlainLyrics("k1", "a"))
        assertEquals(102, fetched.size)
        assertEquals("k1", fetched.last())

        // Inserting the refetched k1 bumped the next-oldest entry (k2) out.
        assertEquals("lyrics-k2", fetchPlainLyrics("k2", "a"))
        assertEquals(103, fetched.size)
        assertEquals("k2", fetched.last())
    }

    @Test
    @DisplayName("A18: 5s catalog budget aborts a hung lookup to null")
    fun a18FiveSecondTimeout() = runBlocking {
        assertEquals(5000, LRCLIB_TIMEOUT_MS)
        var requests = 0
        var aborted = false
        NetworkRuntime.fetchImpl = FetchFn { _, _, sig ->
            requests += 1
            suspendCancellableCoroutine { cont ->
                sig?.onAbort {
                    aborted = true
                    if (cont.isActive) cont.resumeWithException(FetchException("aborted"))
                }
            }
        }
        val start = System.nanoTime()
        assertNull(fetchPlainLyrics("Hung Song", "Hung Artist"))
        val elapsedMs = (System.nanoTime() - start) / 1_000_000
        assertEquals(1, requests, "timeout on the precise shot returns null immediately")
        assertTrue(aborted, "the timed-out request was aborted")
        assertTrue(elapsedMs >= 4_500, "waited the 5s budget, elapsed=${elapsedMs}ms")
        assertTrue(elapsedMs < 9_000, "settled at the 5s budget, elapsed=${elapsedMs}ms")
    }

    @Test
    @DisplayName("A19: pre-aborted signal never fetches and never writes the cache")
    fun a19PreAbortedNeverCaches() = runBlocking {
        val controller = AbortController()
        controller.abort()
        var calls = 0
        NetworkRuntime.fetchImpl = FetchFn { _, _, _ ->
            calls += 1
            FetchResponse(200, "[${lrclibRow(plain = "fresh", synced = "[00:01.00] fresh")}]")
        }

        assertNull(fetchPlainLyrics("Pre Aborted", "Artist", controller.signal))
        assertNull(fetchSyncedLyrics("Pre Aborted", "Artist", controller.signal))
        assertEquals(0, calls, "pre-aborted calls open no request")

        // Nothing cached: an unaborted call performs the real lookup.
        assertEquals("fresh", fetchPlainLyrics("Pre Aborted", "Artist"))
        assertEquals(1, calls)
    }

    @Test
    @DisplayName("A19: abort while in flight never writes cache and always clears the in-flight slot")
    fun a19InFlightAbortClearsSlot() = runBlocking {
        val controller = AbortController()
        var calls = 0
        NetworkRuntime.fetchImpl = FetchFn { _, _, _ ->
            calls += 1
            // Abort the caller's signal while the request is in flight.
            controller.abort()
            throw FetchException("aborted mid-flight")
        }

        assertNull(fetchPlainLyrics("Mid Flight", "Artist", controller.signal))
        assertEquals(1, calls, "the aborted generation ran its request then settled null")

        // The aborted outcome must not be cached and the in-flight slot must be free:
        // the next unaborted call performs a fresh fetch and succeeds.
        NetworkRuntime.fetchImpl = FetchFn { _, _, _ ->
            calls += 1
            FetchResponse(200, "[${lrclibRow(plain = "recovered plain", synced = "[00:09.00] recovered synced")}]")
        }
        assertEquals("recovered plain", fetchPlainLyrics("Mid Flight", "Artist"))
        assertEquals(2, calls)
        assertEquals("[00:09.00] recovered synced", fetchSyncedLyrics("Mid Flight", "Artist"))
        assertEquals(2, calls, "the recovered result is cached normally")
    }

    @Test
    @DisplayName("A19: concurrent identical lookups share one in-flight fetch and clear the slot")
    fun a19InFlightDedupe() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var calls = 0
        NetworkRuntime.fetchImpl = FetchFn { _, _, _ ->
            calls += 1
            entered.complete(Unit)
            release.await()
            FetchResponse(200, "[${lrclibRow(plain = "shared plain", synced = "[00:01.00] shared synced")}]")
        }
        val scope = CoroutineScope(Dispatchers.Default)
        val a = scope.async { fetchPlainLyrics("Dedupe Song", "Artist") }
        val b = scope.async { fetchSyncedLyrics("Dedupe Song", "Artist") }
        entered.await()
        release.complete(Unit)
        assertEquals("shared plain", a.await())
        assertEquals("[00:01.00] shared synced", b.await())
        assertEquals(1, calls, "one catalog call served both shapes")
    }

    @Test
    @DisplayName("P1 #16: caller cancellation propagates as CancellationException; shared fetch still completes and caches")
    fun callerCancellationPropagates() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var calls = 0
        NetworkRuntime.fetchImpl = FetchFn { _, _, _ ->
            calls += 1
            entered.complete(Unit)
            release.await()
            FetchResponse(200, "[${lrclibRow(plain = "shared late")}]")
        }
        val scope = CoroutineScope(Dispatchers.Default)
        val caller = scope.async { fetchPlainLyrics("Cancel Song", "Artist") }
        withTimeout(2_000) { entered.await() }
        caller.cancel()
        val outcome = runCatching { caller.await() }
        assertTrue(
            outcome.exceptionOrNull() is CancellationException,
            "caller cancellation must propagate instead of becoming a null result",
        )
        release.complete(Unit)
        assertEquals("shared late", fetchPlainLyrics("Cancel Song", "Artist"))
        assertEquals(1, calls, "the shared fetch stayed single-flight and cached after the waiter cancelled")
    }
}
