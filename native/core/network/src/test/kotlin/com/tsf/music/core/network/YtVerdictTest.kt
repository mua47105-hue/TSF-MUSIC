package com.tsf.music.core.network

import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.time.Instant

/**
 * YouTube supplemental locks (A22–A25, A28) against `src/api/youtube.ts`.
 * Every request is routed through the injected fetch seam — no network.
 */
class YtVerdictTest {

    private val visitorBody =
        """{"responseContext":{"visitorData":"visitor-test"}}"""

    @AfterEach
    fun tearDown() {
        resetYtKillSwitch()
        resetYtSession()
        clearYtCaches()
        setPoTokenProvider(null)
        setYtFetch(null)
        NetworkRuntime.resetForTests()
    }

    private fun playerRouter(block: (client: String, videoId: String, init: FetchInit) -> FetchResponse): FetchFn =
        FetchFn { url, init, _ ->
            when {
                url.contains("/visitor_id") -> FetchResponse(200, visitorBody)
                url.contains("/player") -> {
                    val body = init.body?.let { jsonObj(it) }
                    val client = body?.obj("context")?.obj("client")?.str("clientName") ?: ""
                    val videoId = body?.str("videoId") ?: ""
                    block(client, videoId, init)
                }
                else -> FetchResponse(200, "{}")
            }
        }

    private fun mkTrack(
        id: String,
        title: String,
        artist: String,
        artistsFull: List<String>? = null,
    ): Track = Track(
        id = id,
        title = title,
        artist = artist,
        artwork = "",
        duration = 200.0,
        source = TrackSource.YOUTUBE,
        artistsFull = artistsFull,
    )

    private fun ytAlbumRow(browseId: String, title: String, subtitle: String): String =
        """{"musicResponsiveListItemRenderer":{"flexColumns":[
            {"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":${jsonStr(title)}}]}}},
            {"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":${jsonStr(subtitle)}}]}}}
        ],"navigationEndpoint":{"browseEndpoint":{"browseId":${jsonStr(browseId)}}}}}"""

    private fun generalBodyWithChip(rows: List<String>, chipParams: String, chipLabel: String = "Songs"): String {
        val shelf = ytShelfBody(rows)
        val chip = """{
            "chips": [{
                "chipCloudChipRenderer": {
                    "text": {"runs": [{"text": ${jsonStr(chipLabel)}}]},
                    "navigationEndpoint": {"searchEndpoint": {"params": ${jsonStr(chipParams)}}}
                }
            }]
        }"""
        return shelf.dropLast(1) + ""","chipCloudRenderer":$chip}"""
    }

    // ── A22 ──────────────────────────────────────────────────────────────

    @Test
    @DisplayName("#149: API-24-safe ISO-8601 UTC formatting matches Instant.toString across millisecond shapes")
    fun a22IsoTimestampParityWithoutJavaTime() {
        val samples = listOf(
            0L, 1L, 120L, 123L, 999L,
            1_750_000_000_000L, 1_750_000_000_123L, 1_750_000_000_120L, -1L,
        )
        for (ms in samples) {
            assertEquals(Instant.ofEpochMilli(ms).toString(), isoUtcMillis(ms), "parity for $ms")
        }
    }

    @Test
    @DisplayName("#149: resolve trail header is stamped without java.time (works on API 24/25)")
    fun a22ResolveTrailHeaderIsApi24Safe() = runBlocking {
        val fixed = 1_750_000_000_123L
        NetworkRuntime.now = { fixed }
        NetworkRuntime.fetchImpl = playerRouter { _, _, _ ->
            FetchResponse(200, ytPlayerBody("LOGIN_REQUIRED", reason = "sign in"))
        }
        val out = ytResolveStream("iso-ts")
        assertEquals("resolve iso-ts @${Instant.ofEpochMilli(fixed)}", out.trail!![0])
    }

    @Test
    @DisplayName("A22: video-only verdicts (OK-no-audio / UNPLAYABLE / ERROR) return no-audio and reset the streak")
    fun a22VideoOnlyIsSuccessNoAudio() = runBlocking {
        val fixed = 1_000_000L
        NetworkRuntime.now = { fixed }
        NetworkRuntime.fetchImpl = playerRouter { client, _, _ ->
            when (client) {
                "VISIONOS" -> FetchResponse(200, ytPlayerBody("OK"))
                "WEB_REMIX" -> FetchResponse(200, ytPlayerBody("UNPLAYABLE", reason = "bad video"))
                else -> FetchResponse(200, ytPlayerBody("ERROR", reason = "gone"))
            }
        }
        resetYtKillSwitch()
        noteYtFailure(fixed)
        noteYtFailure(fixed) // streak = 2

        val out = ytResolveStream("videoOnly1")
        assertFalse(out.ok)
        assertEquals("no-audio", out.reason)
        val trail = out.trail!!
        assertTrue(trail.any { it == "VISIONOS: OK but 0 direct audio urls" }, "0-audio rung recorded: $trail")
        assertTrue(trail.any { it.startsWith("WEB_REMIX: UNPLAYABLE") })
        assertTrue(trail.any { it.startsWith("ANDROID_VR: ERROR") })
        assertTrue(trail.none { it.contains("RESOLVED") })

        // The video-only verdict reset the streak (no wall observed => success).
        assertTrue(ytAvailable())
        noteYtFailure(fixed)
        noteYtFailure(fixed) // two fresh strikes
        assertTrue(ytAvailable(), "video-only verdict must have reset the failure streak")
    }

    @Test
    @DisplayName("A22: mixed wall+video verdict is neutral — neither success nor failure accounting")
    fun a22MixedWallVideoNeutral() = runBlocking {
        val fixed = 2_000_000L
        NetworkRuntime.now = { fixed }
        NetworkRuntime.fetchImpl = playerRouter { client, _, _ ->
            when (client) {
                "VISIONOS" -> FetchResponse(200, ytPlayerBody("LOGIN_REQUIRED", reason = "sign in"))
                else -> FetchResponse(200, ytPlayerBody("UNPLAYABLE", reason = "bad video"))
            }
        }
        resetYtKillSwitch()
        noteYtFailure(fixed)
        noteYtFailure(fixed) // streak = 2

        val out = ytResolveStream("mix-1")
        assertFalse(out.ok)
        assertEquals("no-audio", out.reason)
        val trail = out.trail!!
        assertTrue(trail.any { it == "VISIONOS: LOGIN_REQUIRED (sign in)" }, trail.toString())
        assertTrue(trail.any { it == "WEB_REMIX: UNPLAYABLE (bad video)" }, trail.toString())
        assertTrue(trail.none { it.contains("RESOLVED") })

        // Neutral: two strikes stayed two, so ONE more strike trips the switch.
        noteYtFailure(fixed)
        assertFalse(ytAvailable(), "mixed verdict must be neutral (success must not fire after a wall)")
    }

    @Test
    @DisplayName("A22: walls-only => failure + bot-walled; all-threw => failure + network")
    fun a22WallsAndThrows() = runBlocking {
        val fixed = 3_000_000L
        NetworkRuntime.now = { fixed }

        // Walls-only: every client answers LOGIN_REQUIRED.
        NetworkRuntime.fetchImpl = playerRouter { _, _, _ ->
            FetchResponse(200, ytPlayerBody("LOGIN_REQUIRED", reason = "bot wall"))
        }
        resetYtKillSwitch()
        clearYtCaches()
        noteYtFailure(fixed)
        noteYtFailure(fixed) // streak = 2
        val walled = ytResolveStream("wall-1")
        assertFalse(walled.ok)
        assertEquals("bot-walled", walled.reason)
        assertEquals(3, walled.trail!!.count { it.contains("LOGIN_REQUIRED") })
        assertFalse(ytAvailable(), "walls-only verdict counted a systemic failure")
        // Gated before any request while disabled.
        var disabledFetches = 0
        NetworkRuntime.fetchImpl = FetchFn { _, _, _ ->
            disabledFetches += 1
            FetchResponse(200, ytPlayerBody("OK", audioUrl = "https://media.example/d.m4a"))
        }
        val gated = ytResolveStream("wall-2")
        assertFalse(gated.ok)
        assertEquals("disabled", gated.reason)
        assertEquals(0, disabledFetches)

        // All-threw: transport exceptions from every rung => network failure.
        resetYtKillSwitch()
        clearYtCaches()
        NetworkRuntime.fetchImpl = FetchFn { url, _, _ ->
            if (url.contains("/visitor_id")) FetchResponse(200, visitorBody)
            else throw FetchException("offline")
        }
        noteYtFailure(fixed)
        noteYtFailure(fixed) // streak = 2
        val thrown = ytResolveStream("err-1")
        assertFalse(thrown.ok)
        assertEquals("network", thrown.reason)
        assertEquals(3, thrown.trail!!.count { it.contains("threw offline") })
        assertFalse(ytAvailable(), "all-threw verdict counted a systemic failure")
    }

    // ── A23 ──────────────────────────────────────────────────────────────

    @Test
    @DisplayName("A23: per-client cooldown 10min latched on LOGIN_REQUIRED/UNPLAYABLE; SKIP lines in trail")
    fun a23ClientCooldown() = runBlocking {
        val t0 = 5_000_000L
        var clock = t0
        NetworkRuntime.now = { clock }
        val attempts = ArrayList<Pair<String, String>>()
        NetworkRuntime.fetchImpl = playerRouter { client, videoId, _ ->
            attempts.add(client to videoId)
            when (client) {
                "VISIONOS" -> FetchResponse(200, ytPlayerBody("LOGIN_REQUIRED", reason = "wall"))
                "WEB_REMIX" -> FetchResponse(200, ytPlayerBody("UNPLAYABLE", reason = "bad"))
                else -> FetchResponse(200, ytPlayerBody("OK", audioUrl = "https://media.example/$videoId.m4a"))
            }
        }
        resetYtKillSwitch()
        clearYtCaches()

        val first = ytResolveStream("cool-1")
        assertTrue(first.ok)
        assertEquals("https://media.example/cool-1.m4a", first.audio?.url)
        assertEquals(listOf("VISIONOS", "WEB_REMIX", "ANDROID_VR"), attempts.map { it.first })

        // 10min - 1ms later: VISIONOS and WEB_REMIX are on cooldown and skipped.
        clock = t0 + 10 * 60 * 1000L - 1
        attempts.clear()
        val second = ytResolveStream("cool-2")
        assertTrue(second.ok)
        assertEquals("https://media.example/cool-2.m4a", second.audio?.url)
        assertEquals(listOf("ANDROID_VR"), attempts.map { it.first })
        val trail = second.trail!!
        assertTrue(trail[0].startsWith("resolve cool-2 @"), "trail header: ${trail[0]}")
        assertEquals("VISIONOS: SKIP (cooldown after LOGIN_REQUIRED)", trail[1])
        assertEquals("WEB_REMIX: SKIP (cooldown after UNPLAYABLE)", trail[2])
        assertEquals(trail, ytLastDiagnostics())

        // At exactly 10min the cooldown expires and every rung is tried again.
        clock = t0 + 10 * 60 * 1000L
        attempts.clear()
        val third = ytResolveStream("cool-3")
        assertTrue(third.ok)
        assertEquals(listOf("VISIONOS", "WEB_REMIX", "ANDROID_VR"), attempts.map { it.first })
        assertTrue(third.trail!!.none { it.contains("SKIP") })
    }

    @Test
    @DisplayName("A23: concurrent cooldown reads/writes and cache clears are thread-safe")
    fun a23ConcurrentCooldownAndCacheAccess() = runBlocking {
        NetworkRuntime.fetchImpl = playerRouter { client, videoId, _ ->
            if (client == "VISIONOS") {
                FetchResponse(200, ytPlayerBody("LOGIN_REQUIRED", reason = "wall"))
            } else {
                FetchResponse(200, ytPlayerBody("OK", audioUrl = "https://media.example/$videoId.m4a"))
            }
        }
        resetYtKillSwitch()
        clearYtCaches()
        coroutineScope {
            val resolvers = (0 until 4).map { worker ->
                async(Dispatchers.Default) {
                    repeat(15) { round ->
                        ytResolveStream("health-$worker-$round")
                    }
                }
            }
            val clearer = launch(Dispatchers.Default) {
                repeat(200) { clearYtCaches() }
            }
            resolvers.awaitAll()
            clearer.join()
        }
    }

    // ── A24 ──────────────────────────────────────────────────────────────

    @Test
    @DisplayName("A24: stream cache expiry is save+5.5h; expired entry refetches")
    fun a24StreamCacheExpiry() = runBlocking {
        val t0 = 10_000_000L
        var clock = t0
        NetworkRuntime.now = { clock }
        var playerCalls = 0
        NetworkRuntime.fetchImpl = playerRouter { _, videoId, _ ->
            playerCalls += 1
            FetchResponse(200, ytPlayerBody("OK", audioUrl = "https://media.example/$videoId-$playerCalls.m4a"))
        }
        resetYtKillSwitch()
        clearYtCaches()

        val first = ytResolveStream("cacheVid")
        assertTrue(first.ok)
        val stored = first.audio!!
        assertEquals(t0 + 5L * 60 * 60 * 1000 + 30L * 60 * 1000, stored.expiresAt) // 5.5h
        assertEquals(1, playerCalls)

        // One millisecond before expiry: cache hit, zero fetches.
        clock = stored.expiresAt - 1
        val hit = ytResolveStream("cacheVid")
        assertTrue(hit.ok)
        assertEquals(stored.url, hit.audio?.url)
        assertEquals(1, playerCalls)

        // At exactly expiry: refetch and store a fresh 5.5h expiry.
        clock = stored.expiresAt
        val refreshed = ytResolveStream("cacheVid")
        assertTrue(refreshed.ok)
        assertEquals(2, playerCalls)
        assertEquals("https://media.example/cacheVid-2.m4a", refreshed.audio?.url)
        assertEquals(clock + 5L * 60 * 60 * 1000 + 30L * 60 * 1000, refreshed.audio!!.expiresAt)
    }

    @Test
    @DisplayName("A24: ytRefreshStream deletes the cache entry first; hit refreshes LRU recency at cap 100")
    fun a24RefreshDeletesAndLruRecency() = runBlocking {
        val fixed = 11_000_000L
        NetworkRuntime.now = { fixed }
        var playerCalls = 0
        NetworkRuntime.fetchImpl = playerRouter { _, videoId, _ ->
            playerCalls += 1
            FetchResponse(200, ytPlayerBody("OK", audioUrl = "https://media.example/$videoId-$playerCalls.m4a"))
        }
        resetYtKillSwitch()
        clearYtCaches()

        // Populate the cache, then refresh: refresh must not serve the stale entry.
        val first = ytResolveStream("refVid")
        assertTrue(first.ok)
        assertEquals("https://media.example/refVid-1.m4a", first.audio?.url)
        assertEquals(1, playerCalls)
        val track = Track(
            id = "yt-refVid",
            title = "T",
            artist = "A",
            artwork = "",
            duration = 180.0,
            source = TrackSource.YOUTUBE,
            youtubeId = null,
        )
        assertEquals("https://media.example/refVid-2.m4a", ytRefreshStream(track))
        assertEquals(2, playerCalls, "ytRefreshStream deleted the cached entry before resolving")
        // The refreshed URL is cached in turn.
        assertEquals("https://media.example/refVid-2.m4a", ytStreamUrlForTrack(track))
        assertEquals(2, playerCalls)
        // No id => honest null without a request.
        assertNull(ytRefreshStream(track.copy(id = "")))
        assertEquals(2, playerCalls)

        // LRU-100: fill to 100, touch vid-0 (recency refresh), insert one more => vid-1 evicted.
        clearYtCaches()
        playerCalls = 0
        for (i in 0 until 100) {
            assertTrue(ytResolveStream("lru-$i").ok)
        }
        assertEquals(100, playerCalls)
        assertEquals("https://media.example/lru-0-1.m4a", ytResolveStream("lru-0").audio?.url)
        assertEquals(100, playerCalls, "cache hit refreshes recency without a fetch")
        assertTrue(ytResolveStream("lru-100").ok)
        assertEquals(101, playerCalls)
        assertTrue(ytResolveStream("lru-0").ok)
        assertEquals(101, playerCalls, "lru-0 survived eviction because its hit refreshed recency")
        assertTrue(ytResolveStream("lru-1").ok)
        assertEquals(102, playerCalls, "lru-1 was the evicted least-recently-used entry")
    }

    private class CipherDeps(var now: Long) : CipherCacheDeps {
        val kv = HashMap<String, String>()
        var reads = 0
        var failReads = false
        override suspend fun getRaw(key: String): String? {
            reads += 1
            if (failReads) throw IllegalStateException("storage down")
            return kv[key]
        }
        override suspend fun setRaw(key: String, value: String) {
            kv[key] = value
        }
        override fun now(): Long = now
    }

    @Test
    @DisplayName("A24: cipher resolution order RAM cache -> KV cache -> bounded fetch https://www.youtube.com<jsPath>")
    fun a24CipherResolutionOrder() = runBlocking {
        val fixed = 12_000_000L
        NetworkRuntime.now = { fixed }
        val jsPath = "/s/player/testbase.js"
        val cipherPayload = """{"playabilityStatus":{"status":"OK"},
            "streamingData":{"adaptiveFormats":[{"mimeType":"audio/webm;codecs=opus","itag":251,
              "bitrate":160000,
              "signatureCipher":"s=abcdef&sp=sig&url=https%3A%2F%2Fmedia.example%2Fcipher.m4a"}]},
            "assets":{"js":${jsonStr(jsPath)}}}"""
        val jsSource = """var de=function(a){a=a.split("");a.reverse();return a.join("")};"""
        val jsFetches = ArrayList<String>()
        NetworkRuntime.fetchImpl = FetchFn { url, init, _ ->
            when {
                url.contains("/visitor_id") -> FetchResponse(200, visitorBody)
                url.contains("/s/player/") -> {
                    jsFetches.add(url)
                    FetchResponse(200, jsSource)
                }
                url.contains("/player") -> {
                    when (clientNameOf(init)) {
                        "WEB_REMIX" -> FetchResponse(200, cipherPayload)
                        else -> FetchResponse(200, ytPlayerBody("UNPLAYABLE", reason = "skip"))
                    }
                }
                else -> FetchResponse(200, "{}")
            }
        }
        val deps = CipherDeps(fixed)
        NetworkRuntime.cipherCacheDeps = deps
        val cachedBody = "function de(a){a=a.split(\"\");a.reverse();return a.join(\"\");}; return de(s);"
        saveCipherCache(deps, jsPath, cachedBody)
        resetYtKillSwitch()
        clearYtCaches()

        // 1) Cold RAM, warm KV: KV answers, no base.js fetch.
        val first = ytResolveStream("cipher1")
        assertTrue(first.ok, "cipher resolution failed: ${first.trail}")
        assertEquals("https://media.example/cipher.m4a&sig=fedcba", first.audio?.url)
        assertEquals(1, deps.reads)
        assertTrue(jsFetches.isEmpty(), "warm KV must skip the network fetch")

        // 2) RAM answers before KV: KV reads now throw, yet resolution still succeeds.
        deps.failReads = true
        val second = ytResolveStream("cipher2")
        assertTrue(second.ok)
        assertEquals("https://media.example/cipher.m4a&sig=fedcba", second.audio?.url)
        assertEquals(1, deps.reads, "RAM cipher cache must serve before touching KV")
        assertTrue(jsFetches.isEmpty())

        // 3) RAM drained (clearYtCaches), KV survives: KV answers again, still no fetch.
        clearYtCaches()
        deps.failReads = false
        val third = ytResolveStream("cipher3")
        assertTrue(third.ok)
        assertEquals("https://media.example/cipher.m4a&sig=fedcba", third.audio?.url)
        assertEquals(2, deps.reads)
        assertTrue(jsFetches.isEmpty())

        // 4) RAM drained and KV cold: bounded fetch against youtubeBase + jsPath.
        clearYtCaches()
        deps.kv.clear()
        val fourth = ytResolveStream("cipher4")
        assertTrue(fourth.ok, "fresh decipher fetch failed: ${fourth.trail}")
        assertEquals("https://media.example/cipher.m4a&sig=fedcba", fourth.audio?.url)
        assertEquals(listOf("https://www.youtube.com/s/player/testbase.js"), jsFetches)
        assertEquals(3, deps.reads)
        assertTrue(deps.kv.containsKey(cipherCacheKey(jsPath)), "freshly fetched program is saved to KV")
    }

    // ── A25 ──────────────────────────────────────────────────────────────

    @Test
    @DisplayName("A25: parallel probes, songs->general-songs->videos merge, duration filter, id+key dedupe, 6 albums, card excluded")
    fun a25SearchMergeAndFilters() = runBlocking {
        val fixed = 20_000_000L
        NetworkRuntime.now = { fixed }
        val barrier = CompletableDeferred<Unit>()
        val lock = Any()
        var arrivals = 0
        val searchParams = ArrayList<String?>()
        val searchClients = ArrayList<String>()

        val songsBody = ytShelfBody(
            listOf(
                ytRowJson("s0000000001", "Song One", "Artist X • Album • 3:00"),
                ytRowJson("s0000000002", "Shared Title", "Artist Y • Album2 • 3:30"),
            ),
            continuation = "TOK-A25",
        )
        val generalRows = listOf(
            // duplicate youtubeId of a songs-shelf row
            ytRowJson("s0000000001", "Song One (General)", "Song • Artist X • 3:00"),
            // genuine general song
            ytRowJson("g0000000001", "General Song", "Song • Artist Z • 3:00"),
            // same recordingKey as songs row "Shared Title|Artist Y"
            ytRowJson("g0000000002", "Shared Title", "Song • Artist Y • 4:00"),
            // genuine video, within 15 min
            ytRowJson("v0000000001", "Music Video", "Video • Artist V • 4:00"),
            // video > 15 min => excluded
            ytRowJson("v0000000002", "Long Video", "Video • Artist V • 16:00"),
            // video with unparseable duration (0) => excluded
            ytRowJson("v0000000003", "Live Stream", "Video • Channel • 6.2M views"),
            // video re-listing the SAME recording as the songs row => dropped by recordingKey
            ytRowJson("v0000000004", "Song One", "Video • Artist X • 3:00"),
        ) + (1..7).map { i ->
            ytAlbumRow("ALBUM$i", "Album $i", "Album • Album $i • 2024")
        } + """
            {"musicCardShelfRenderer":{"contents":[
                ${ytRowJson("p0000000001", "Card Polluter", "Song • Polluter • 3:00")}
            ]}}
        """.trimIndent()

        NetworkRuntime.fetchImpl = FetchFn { url, init, _ ->
            when {
                url.contains("/visitor_id") -> FetchResponse(200, visitorBody)
                url.contains("/search") -> {
                    val body = jsonObj(init.body!!)
                    val params = body.str("params")
                    val query = body.str("query")
                    synchronized(lock) {
                        searchParams.add(params)
                        searchClients.add(clientNameOf(init))
                    }
                    if (params == SONGS_FILTER_PARAMS || (params == null && query != null)) {
                        synchronized(lock) {
                            arrivals += 1
                            if (arrivals == 2) barrier.complete(Unit)
                        }
                        // Parallel probes: this only completes if BOTH requests are in flight.
                        withTimeout(5_000L) { barrier.await() }
                    }
                    when {
                        params == SONGS_FILTER_PARAMS -> FetchResponse(200, songsBody)
                        query != null -> FetchResponse(200, ytShelfBody(generalRows))
                        else -> FetchResponse(200, "{}")
                    }
                }
                else -> FetchResponse(200, "{}")
            }
        }
        resetYtKillSwitch()
        clearYtCaches()

        val res = withTimeout(15_000L) { ytSearchMusic("my query", 30) }
        assertEquals(2, arrivals, "both probes fired without waiting for each other")
        assertEquals(2, searchParams.size, "no rotation retry on the happy path")
        assertEquals(1, searchParams.count { it == SONGS_FILTER_PARAMS })
        assertEquals(1, searchParams.count { it == null })
        assertTrue(searchClients.all { it == "WEB_REMIX" }, searchClients.toString())

        // Order: songs shelf -> general songs -> videos; id+recordingKey dedupe applied.
        assertEquals(
            listOf("yt-s0000000001", "yt-s0000000002", "yt-g0000000001", "yt-v0000000001"),
            res.tracks.map { it.id },
            "merged ids: ${res.tracks.map { it.id }}",
        )
        assertEquals(
            listOf("s0000000001", "s0000000002", "g0000000001", "v0000000001"),
            res.tracks.map { it.youtubeId },
        )
        assertEquals(listOf("Song One", "Shared Title", "General Song", "Music Video"), res.tracks.map { it.title })
        assertTrue(res.tracks.none { it.youtubeId == "p0000000001" }, "musicCardShelfRenderer must never be collected")
        assertEquals((1..6).map { "Album $it" }, res.albums.map { it.title }, "albums are capped at 6")
        assertEquals((1..6).map { "ALBUM$it" }, res.albums.map { it.browseId })
        // merged=4 is below min(limit,20)=20 and songsParsed=2 < 18 => continuation dropped.
        assertNull(res.continuation)
        assertEquals(0L, res.latencyMs, "clock fixed => deterministic latency")
    }

    @Test
    @DisplayName("A25: continuation kept only if songsParsed>=18 or merged>=min(limit,20)")
    fun a25ContinuationRule() = runBlocking {
        val fixed = 21_000_000L
        NetworkRuntime.now = { fixed }
        val songs18 = (1..18).map { i ->
            ytRowJson("a%010d".format(i), "Track $i", "Artist $i • Album $i • 3:00")
        }
        var mode = "18"

        NetworkRuntime.fetchImpl = FetchFn { url, init, _ ->
            when {
                url.contains("/visitor_id") -> FetchResponse(200, visitorBody)
                url.contains("/search") -> {
                    val body = jsonObj(init.body!!)
                    val params = body.str("params")
                    val query = body.str("query")
                    when {
                        mode == "18" -> when {
                            params == SONGS_FILTER_PARAMS -> FetchResponse(200, ytShelfBody(songs18, "TOK-18"))
                            query != null -> FetchResponse(200, """{"contents":{}}""")
                            else -> FetchResponse(200, "{}")
                        }
                        else -> when {
                            params == SONGS_FILTER_PARAMS -> FetchResponse(
                                200,
                                ytShelfBody(
                                    listOf(
                                        ytRowJson("b0000000001", "Song B1", "Artist B1 • A • 3:00"),
                                        ytRowJson("b0000000002", "Song B2", "Artist B2 • A • 3:00"),
                                    ),
                                    "TOK-LIM",
                                ),
                            )
                            query != null -> FetchResponse(
                                200,
                                ytShelfBody(
                                    listOf(
                                        ytRowJson("c0000000001", "General 1", "Song • G1 • 3:00"),
                                        ytRowJson("c0000000002", "General 2", "Song • G2 • 3:00"),
                                    ),
                                ),
                            )
                            else -> FetchResponse(200, "{}")
                        }
                    }
                }
                else -> FetchResponse(200, "{}")
            }
        }
        resetYtKillSwitch()
        clearYtCaches()

        // songsParsed >= 18 keeps the token even though merged (18) < min(30,20).
        val eighteen = ytSearchMusic("many songs", 30)
        assertEquals(18, eighteen.tracks.size)
        assertEquals("TOK-18", eighteen.continuation)

        mode = "limit"
        // merged=4 >= min(limit=4,20) => kept.
        val kept = ytSearchMusic("four rows", 4)
        assertEquals(4, kept.tracks.size)
        assertEquals("TOK-LIM", kept.continuation)

        // merged=4 < min(limit=5,20) and songsParsed=2 < 18 => dropped.
        val dropped = ytSearchMusic("four rows", 5)
        assertEquals(4, dropped.tracks.size)
        assertNull(dropped.continuation)
    }

    @Test
    @DisplayName("A25: songs probe empty/rotation chip => exactly one params-rotation retry")
    fun a25ParamsRotationRetryOnce() = runBlocking {
        val fixed = 22_000_000L
        NetworkRuntime.now = { fixed }
        // The two probes run on Dispatchers.IO concurrently, so record them
        // through a thread-safe list; their relative arrival order is not
        // part of the contract.
        val requests = java.util.concurrent.CopyOnWriteArrayList<String?>()
        var rotatedBody = ytShelfBody(
            listOf(ytRowJson("s0000000009", "Rotated Song", "Artist R • Album • 3:00")),
            "TOK-ROT",
        )
        var chip = "ROTATED_PARAMS"

        NetworkRuntime.fetchImpl = FetchFn { url, init, _ ->
            when {
                url.contains("/visitor_id") -> FetchResponse(200, visitorBody)
                url.contains("/search") -> {
                    val body = jsonObj(init.body!!)
                    val params = body.str("params")
                    val query = body.str("query")
                    if (query != null) requests.add(params)
                    when {
                        params == SONGS_FILTER_PARAMS -> FetchResponse(200, """{"contents":{}}""")
                        query != null && params == null -> FetchResponse(
                            200,
                            generalBodyWithChip(
                                listOf(ytRowJson("v0000000009", "Video Nine", "Video • Artist V • 4:00")),
                                chip,
                            ),
                        )
                        params == "ROTATED_PARAMS" -> FetchResponse(200, rotatedBody)
                        else -> FetchResponse(200, "{}")
                    }
                }
                else -> FetchResponse(200, "{}")
            }
        }
        resetYtKillSwitch()
        clearYtCaches()

        val rotated = ytSearchMusic("rotate q", 2)
        assertEquals(3, requests.size, "pinned probe + general probe + ONE rotation retry")
        assertEquals(1, requests.count { it == SONGS_FILTER_PARAMS })
        assertEquals(1, requests.count { it == null })
        assertEquals(
            "ROTATED_PARAMS",
            requests.last(),
            "pinned probe empty => ONE rotation retry with the general response's chip params",
        )
        assertEquals(listOf("yt-s0000000009", "yt-v0000000009"), rotated.tracks.map { it.id })
        assertEquals("TOK-ROT", rotated.continuation)

        // If the rotated response is also empty, there is NO second retry.
        requests.clear()
        rotatedBody = """{"contents":{}}"""
        val stillEmpty = ytSearchMusic("rotate q", 2)
        assertEquals(3, requests.size, "no second retry after an empty rotated response")
        assertEquals(1, requests.count { it == SONGS_FILTER_PARAMS })
        assertEquals(1, requests.count { it == null })
        assertEquals("ROTATED_PARAMS", requests.last())
        assertEquals(listOf("yt-v0000000009"), stillEmpty.tracks.map { it.id })
        assertNull(stillEmpty.continuation)

        // Chip params equal to the pinned value => no retry at all.
        requests.clear()
        chip = SONGS_FILTER_PARAMS
        rotatedBody = ytShelfBody(
            listOf(ytRowJson("s0000000009", "Rotated Song", "Artist R • Album • 3:00")),
            "TOK-UNUSED",
        )
        val noRetry = ytSearchMusic("same chip", 2)
        assertEquals(2, requests.size, "chip params equal to pinned => no rotation retry")
        assertEquals(1, requests.count { it == SONGS_FILTER_PARAMS })
        assertEquals(1, requests.count { it == null })
        assertTrue(requests.none { it == "ROTATED_PARAMS" })
        assertEquals(listOf("yt-v0000000009"), noRetry.tracks.map { it.id })
    }

    // ── A28 ──────────────────────────────────────────────────────────────

    @Test
    @DisplayName("A28: continuation transport failure => error:true; page-2 rows deduped; flipped-credit rows never render")
    fun a28ContinuationFailureAndFlippedCredits() = runBlocking {
        val fixed = 30_000_000L
        NetworkRuntime.now = { fixed }
        val continuationBodies = ArrayList<String>()
        NetworkRuntime.fetchImpl = FetchFn { url, init, _ ->
            when {
                url.contains("/visitor_id") -> FetchResponse(200, visitorBody)
                url.contains("/search") -> {
                    val body = jsonObj(init.body!!)
                    val cont = body.str("continuation") ?: ""
                    continuationBodies.add(cont)
                    when (cont) {
                        "TOK-ERR" -> throw FetchException("network blip")
                        "TOK-HTTP" -> FetchResponse(503, "unavailable")
                        "TOK-PAGE2" -> FetchResponse(
                            200,
                            ytShelfBody(
                                listOf(
                                    ytRowJson("k0000000001", "Kesariya", "Song • Arijit Singh • 3:30"),
                                    ytRowJson("k0000000001", "Kesariya (dup id)", "Song • Arijit Singh • 3:30"),
                                    ytRowJson("k0000000002", "Kesariya (From \"Brahmastra\")", "Song • Arijit Singh • 3:30"),
                                    ytRowJson("k0000000003", "Other Song", "Song • Artist O • 3:00"),
                                ),
                                continuation = "TOK-NEXT",
                            ),
                        )
                        else -> FetchResponse(200, "{}")
                    }
                }
                else -> FetchResponse(200, "{}")
            }
        }
        resetYtKillSwitch()
        clearYtCaches()

        // Transport failure: honest error:true, no rows, no next token — caller keeps its token.
        val failed = ytSearchMusicMore("TOK-ERR")
        assertTrue(failed.error == true)
        assertTrue(failed.tracks.isEmpty())
        assertNull(failed.continuation)

        // Non-2xx is also a transport failure.
        val httpFailed = ytSearchMusicMore("TOK-HTTP")
        assertTrue(httpFailed.error == true)
        assertTrue(httpFailed.tracks.isEmpty())
        assertNull(httpFailed.continuation)

        // Page-2 within-page dedupe: duplicate id and re-credited title collapse.
        val page2 = ytSearchMusicMore("TOK-PAGE2")
        assertNull(page2.error)
        assertEquals(listOf("yt-k0000000001", "yt-k0000000003"), page2.tracks.map { it.id })
        assertEquals("TOK-NEXT", page2.continuation)
        assertTrue(continuationBodies.containsAll(listOf("TOK-ERR", "TOK-HTTP", "TOK-PAGE2")))

        // A page-2 row that only flips credit order is dropped by mergeUniqueTracks.
        val prev = listOf(
            mkTrack("a", "Tum Hi Ho (From \"Aashiqui 2\")", "Arijit Singh, Mithoon", listOf("Arijit Singh", "Mithoon")),
        )
        val next = listOf(
            mkTrack("b", "Tum Hi Ho (From \"Aashiqui 2\")", "Mithoon, Arijit Singh", listOf("Mithoon", "Arijit Singh")),
            mkTrack("c", "Zara Sa", "KK, Pritam", listOf("KK", "Pritam")),
        )
        val merged = mergeUniqueTracks(prev, next)
        assertEquals(listOf("a", "c"), merged.map { it.id })
        assertFalse(merged.any { it.id == "b" }, "flipped-credit page-2 row must never render")
        assertNotNull(merged.first { it.id == "a" })
    }
}
