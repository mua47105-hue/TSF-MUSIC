package com.tsf.music.core.network

import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * A33 (#5) — PO-token bridge contract against a fake [PoWebViewHost]:
 * single-flight minting, 20s/12s timeouts, token length gate, dead page,
 * poisoning/reload, 11h cache, install/uninstall/reset, cancellation and
 * the intentional tokenless fallback in `Youtube.kt`.
 */
class YtPoTokenBridgeTest {

    private class FakePoWebViewHost(live: Boolean = true) : PoWebViewHost {
        @Volatile var live: Boolean = live
        @Volatile var handler: suspend (JsonObject, Long) -> JsonObject? = { _, _ -> null }
        @Volatile var poisonAction: () -> Unit = {}
        val requests = CopyOnWriteArrayList<Pair<JsonObject, Long>>()
        @Volatile var poisonCount: Int = 0

        override fun isPageLive(): Boolean = live

        override suspend fun request(payload: JsonObject, timeoutMs: Long): JsonObject? {
            requests.add(payload to timeoutMs)
            return handler(payload, timeoutMs)
        }

        override fun onPoisoned() {
            poisonCount += 1
            poisonAction()
        }

        fun sessionRequests(): Int = requests.count { it.first.str("type") == "yt-mint-session" }
        fun playerRequests(): Int = requests.count { it.first.str("type") == "yt-mint-player" }
    }

    private fun sessionResponse(
        webPot: String = "0123456789abcdef",
        visitor: String = "visitor-A",
    ): JsonObject = jsonObj(
        """{"type":"yt-session","reqId":"r","visitorData":"$visitor","webPot":"$webPot"}""",
    )

    private fun playerResponse(pot: String): JsonObject =
        jsonObj("""{"type":"yt-player-pot","reqId":"r","pot":"$pot"}""")

    private fun webPotFor(n: Int): String = "webPot-" + n.toString().padStart(9, '0')

    @AfterEach
    fun tearDown() {
        resetYtPoTokenBridge()
        resetYtSession()
        resetYtKillSwitch()
        clearYtCaches()
        setYtFetch(null)
        setPoTokenProvider(null)
        NetworkRuntime.resetForTests()
    }

    @Test
    @DisplayName("A33: concurrent mintPair is single-flight; default timeouts are 20s session / 12s player")
    fun a33SingleFlightMintAndDefaultTimeouts() = runBlocking {
        val host = FakePoWebViewHost()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        host.handler = { payload, _ ->
            when (payload.str("type")) {
                "yt-mint-session" -> {
                    started.complete(Unit)
                    release.await()
                    sessionResponse("0123456789abcdef", "visitor-single")
                }
                "yt-mint-player" -> playerResponse("fedcba9876543210")
                else -> null
            }
        }
        val bridge = YtPoTokenBridge(host)

        val first = async { bridge.mintPair() }
        val second = async { bridge.mintPair() }
        started.await()
        yield()
        release.complete(Unit)
        val a = first.await()
        val b = second.await()

        assertNotNull(a)
        assertNotNull(b)
        assertEquals("visitor-single", a!!.visitorData)
        assertEquals("0123456789abcdef", a.webPot)
        assertEquals(a.webPot, b!!.webPot)
        assertEquals(1, host.sessionRequests(), "concurrent callers share one session mint")
        val sessionCall = host.requests.first { it.first.str("type") == "yt-mint-session" }
        assertEquals(20_000L, sessionCall.second)
        assertEquals(YT_PO_SESSION_TIMEOUT_MS, sessionCall.second)

        assertEquals("fedcba9876543210", a.mintPlayerPot("video123456"))
        assertEquals(1, host.playerRequests())
        val playerCall = host.requests.first { it.first.str("type") == "yt-mint-player" }
        assertEquals(12_000L, playerCall.second)
        assertEquals(YT_PO_PLAYER_TIMEOUT_MS, playerCall.second)
        assertEquals("video123456", playerCall.first.str("videoId"))
        assertEquals(0, host.poisonCount)
    }

    @Test
    @DisplayName("A33: short/empty/missing tokens are rejected (>=16 chars required)")
    fun a33TokenLengthGate() = runBlocking {
        val host = FakePoWebViewHost()
        val bridge = YtPoTokenBridge(host)
        val stages = ArrayList<String>()
        NetworkRuntime.onBestEffortFailure = { stage, _ -> stages.add(stage) }

        var sessionRaw = """{"type":"yt-session","reqId":"r","visitorData":"v","webPot":"123456789012345"}"""
        var playerPot = "123456789012345"
        host.handler = { payload, _ ->
            if (payload.str("type") == "yt-mint-session") jsonObj(sessionRaw) else playerResponse(playerPot)
        }

        assertNull(bridge.mintPair(), "15-char webPot must be rejected")
        assertEquals(1, host.poisonCount)
        assertTrue(stages.contains("ytPoToken.session"))

        sessionRaw = """{"type":"yt-session","reqId":"r","visitorData":"v","webPot":""}"""
        assertNull(bridge.mintPair(), "empty webPot must be rejected")
        sessionRaw = """{"type":"yt-session","reqId":"r","visitorData":"v"}"""
        assertNull(bridge.mintPair(), "missing webPot must be rejected")
        assertEquals(3, host.poisonCount)

        sessionRaw = """{"type":"yt-session","reqId":"r","visitorData":"v","webPot":"1234567890123456"}"""
        val pair = bridge.mintPair()
        assertNotNull(pair, "16-char webPot is valid")
        assertEquals("1234567890123456", pair!!.webPot)

        assertNull(pair.mintPlayerPot("video-1"), "15-char player pot must be rejected")
        playerPot = ""
        assertNull(pair.mintPlayerPot("video-2"), "empty player pot must be rejected")
        assertEquals(5, host.poisonCount)
        assertTrue(stages.contains("ytPoToken.player"), "player failures are observable")

        playerPot = "fedcba9876543210"
        assertEquals("fedcba9876543210", pair.mintPlayerPot("video-3"))
        assertEquals(5, host.poisonCount)
    }

    @Test
    @DisplayName("A33: session and player request timeouts resolve null, poison and report")
    fun a33Timeouts() = runBlocking {
        val stages = ArrayList<String>()
        NetworkRuntime.onBestEffortFailure = { stage, _ -> stages.add(stage) }

        val sessionHost = FakePoWebViewHost()
        sessionHost.handler = { payload, _ ->
            if (payload.str("type") == "yt-mint-session") awaitCancellation() else sessionResponse()
        }
        val sessionBridge = YtPoTokenBridge(sessionHost, sessionTimeoutMs = 40L, playerTimeoutMs = 40L)
        assertNull(sessionBridge.mintPair())
        assertEquals(40L, sessionHost.requests.single().second)
        assertEquals(1, sessionHost.poisonCount)
        assertTrue(stages.contains("ytPoToken.session"))

        val playerHost = FakePoWebViewHost()
        playerHost.handler = { payload, _ ->
            when (payload.str("type")) {
                "yt-mint-session" -> sessionResponse()
                "yt-mint-player" -> awaitCancellation()
                else -> null
            }
        }
        val playerBridge = YtPoTokenBridge(playerHost, sessionTimeoutMs = 40L, playerTimeoutMs = 40L)
        val pair = playerBridge.mintPair()
        assertNotNull(pair)
        assertNull(pair!!.mintPlayerPot("video123456"))
        assertEquals(40L, playerHost.requests.last().second)
        assertEquals(1, playerHost.poisonCount)
        assertTrue(stages.contains("ytPoToken.player"))
    }

    @Test
    @DisplayName("A33: dead page resolves null with no request and no poison")
    fun a33DeadPage() = runBlocking {
        val stages = ArrayList<String>()
        NetworkRuntime.onBestEffortFailure = { stage, _ -> stages.add(stage) }

        val dead = FakePoWebViewHost(live = false)
        val deadBridge = YtPoTokenBridge(dead)
        assertNull(deadBridge.mintPair())
        assertTrue(dead.requests.isEmpty())
        assertEquals(0, dead.poisonCount)

        val host = FakePoWebViewHost()
        host.handler = { payload, _ ->
            if (payload.str("type") == "yt-mint-session") sessionResponse() else playerResponse("fedcba9876543210")
        }
        val bridge = YtPoTokenBridge(host)
        val pair = bridge.mintPair()
        assertNotNull(pair)
        val before = host.requests.size
        host.live = false
        // #29: a warm 11h pair cache must not bypass page liveness — the
        // provider returns null (tokenless) without a request or poison.
        assertNull(bridge.mintPair())
        assertNull(pair!!.mintPlayerPot("video123456"))
        assertEquals(before, host.requests.size)
        assertEquals(0, host.poisonCount)
        assertTrue(stages.isEmpty())
    }

    @Test
    @DisplayName("A33: poisoned VM calls onPoisoned for a full reload and recovers; poison errors are reported")
    fun a33PoisonedVmReload() = runBlocking {
        val host = FakePoWebViewHost()
        var failSession = true
        host.handler = { payload, _ ->
            if (payload.str("type") == "yt-mint-session") {
                if (failSession) throw IllegalStateException("yt-error inside page")
                sessionResponse(visitor = "visitor-recovered")
            } else {
                null
            }
        }
        host.poisonAction = { failSession = false }
        val bridge = YtPoTokenBridge(host)
        val stages = ArrayList<String>()
        NetworkRuntime.onBestEffortFailure = { stage, _ -> stages.add(stage) }

        assertNull(bridge.mintPair())
        assertEquals(1, host.poisonCount, "failed session triggers onPoisoned")
        assertTrue(stages.contains("ytPoToken.session"))
        val recovered = bridge.mintPair()
        assertNotNull(recovered)
        assertEquals("visitor-recovered", recovered!!.visitorData)
        assertEquals(2, host.sessionRequests())
        assertEquals(1, host.poisonCount)

        val poisonErrorHost = FakePoWebViewHost()
        poisonErrorHost.handler = { _, _ -> throw IllegalStateException("page error") }
        poisonErrorHost.poisonAction = { throw IllegalStateException("reload failed") }
        val poisonStages = ArrayList<String>()
        NetworkRuntime.onBestEffortFailure = { stage, _ -> poisonStages.add(stage) }
        assertNull(YtPoTokenBridge(poisonErrorHost).mintPair())
        assertEquals(
            listOf("ytPoToken.session", "ytPoToken.onPoisoned.session"),
            poisonStages,
        )
    }

    @Test
    @DisplayName("A33: session pair is cached for 11h then renewed")
    fun a33PairExpiryAndCache() = runBlocking {
        var now = 1_000_000L
        NetworkRuntime.now = { now }
        val host = FakePoWebViewHost()
        var n = 0
        host.handler = { payload, _ ->
            if (payload.str("type") == "yt-mint-session") {
                n += 1
                sessionResponse(webPotFor(n), "visitor-$n")
            } else {
                playerResponse("fedcba9876543210")
            }
        }
        val bridge = YtPoTokenBridge(host)
        val first = bridge.mintPair()
        assertNotNull(first)
        assertEquals(webPotFor(1), first!!.webPot)
        assertEquals(1, host.sessionRequests())

        assertEquals(webPotFor(1), bridge.mintPair()!!.webPot)
        assertEquals(1, host.sessionRequests(), "fresh pair is cached")

        now += YT_PO_PAIR_TTL_MS - 1L
        assertEquals(webPotFor(1), bridge.mintPair()!!.webPot)
        assertEquals(1, host.sessionRequests(), "pair still valid just before 11h")

        now += 1L
        val renewed = bridge.mintPair()
        assertNotNull(renewed)
        assertEquals(webPotFor(2), renewed!!.webPot)
        assertEquals(2, host.sessionRequests(), "pair expires at 11h")
    }

    @Test
    @DisplayName("A33: reset clears cache; install/uninstall wire the real YT provider")
    fun a33InstallUninstallReset() = runBlocking {
        val host = FakePoWebViewHost()
        var n = 0
        host.handler = { payload, _ ->
            when (payload.str("type")) {
                "yt-mint-session" -> {
                    n += 1
                    sessionResponse(webPotFor(n), "visitor-$n")
                }
                "yt-mint-player" -> playerResponse("fedcba9876543210")
                else -> null
            }
        }
        val bridge = YtPoTokenBridge(host)
        assertNotNull(bridge.mintPair())
        assertEquals(1, host.sessionRequests())
        bridge.reset()
        val afterReset = bridge.mintPair()
        assertNotNull(afterReset)
        assertEquals(webPotFor(2), afterReset!!.webPot)
        assertEquals(2, host.sessionRequests())

        val bodies = ArrayList<JsonObject>()
        NetworkRuntime.fetchImpl = FetchFn { url, init, _ ->
            when {
                url.contains("/visitor_id") -> FetchResponse(
                    200,
                    """{"responseContext":{"visitorData":"visitor-test"}}""",
                )
                url.contains("/search") -> {
                    bodies.add(jsonObj(init.body ?: "{}"))
                    FetchResponse(200, ytShelfBody(emptyList()))
                }
                else -> FetchResponse(200, "{}")
            }
        }
        resetYtSession()
        resetYtKillSwitch()

        bridge.install()
        ytSearchMusic("installed")
        assertTrue(bodies.isNotEmpty())
        assertTrue(bodies.all { it.obj("context")?.obj("client")?.str("poToken") == webPotFor(2) })
        assertTrue(bodies.all { it.obj("serviceIntegrityDimensions")?.str("poToken") == webPotFor(2) })
        val sessionCalls = host.sessionRequests()

        bodies.clear()
        bridge.uninstall()
        ytSearchMusic("uninstalled")
        assertTrue(bodies.isNotEmpty())
        assertTrue(bodies.all { it.obj("context")?.obj("client")?.str("poToken") == null })
        assertTrue(bodies.all { it["serviceIntegrityDimensions"] == null })
        assertEquals(sessionCalls, host.sessionRequests())

        bridge.install()
        resetYtPoTokenBridge(bridge)
        bodies.clear()
        ytSearchMusic("reset")
        assertTrue(bodies.isNotEmpty())
        assertTrue(bodies.all { it.obj("context")?.obj("client")?.str("poToken") == null })

        bridge.install()
        bodies.clear()
        ytSearchMusic("reinstalled")
        assertTrue(bodies.isNotEmpty())
        assertTrue(bodies.all { it.obj("context")?.obj("client")?.str("poToken") == webPotFor(3) })
    }

    @Test
    @DisplayName("A33: cancellation from host rethrows instead of poisoning or falling back")
    fun a33CancellationRethrows() = runBlocking {
        val stages = ArrayList<String>()
        NetworkRuntime.onBestEffortFailure = { stage, _ -> stages.add(stage) }

        val sessionHost = FakePoWebViewHost()
        val sessionStarted = CompletableDeferred<Unit>()
        sessionHost.handler = { _, _ ->
            sessionStarted.complete(Unit)
            awaitCancellation()
        }
        val sessionBridge = YtPoTokenBridge(sessionHost)
        var sessionCaught: Throwable? = null
        val sessionJob = launch {
            try {
                sessionBridge.mintPair()
            } catch (t: Throwable) {
                sessionCaught = t
            }
        }
        sessionStarted.await()
        sessionJob.cancelAndJoin()
        assertTrue(sessionCaught is CancellationException, "expected cancellation, got $sessionCaught")
        assertEquals(0, sessionHost.poisonCount)
        assertTrue(stages.isEmpty())

        val playerHost = FakePoWebViewHost()
        val playerStarted = CompletableDeferred<Unit>()
        playerHost.handler = { payload, _ ->
            when (payload.str("type")) {
                "yt-mint-session" -> sessionResponse()
                else -> {
                    playerStarted.complete(Unit)
                    awaitCancellation()
                }
            }
        }
        val pair = YtPoTokenBridge(playerHost).mintPair()
        assertNotNull(pair)
        val activePair = pair!!
        var playerCaught: Throwable? = null
        val playerJob = launch {
            try {
                activePair.mintPlayerPot("video123456")
            } catch (t: Throwable) {
                playerCaught = t
            }
        }
        playerStarted.await()
        playerJob.cancelAndJoin()
        assertTrue(playerCaught is CancellationException, "expected player cancellation, got $playerCaught")
        assertEquals(0, playerHost.poisonCount)
        assertTrue(stages.isEmpty())
    }

    @Test
    @DisplayName("A33: Youtube tokenless fallback is intentional, observable and tested")
    fun a33YoutubeTokenlessFallback() = runBlocking {
        val bodies = ArrayList<JsonObject>()
        NetworkRuntime.fetchImpl = FetchFn { url, init, _ ->
            when {
                url.contains("/visitor_id") -> FetchResponse(
                    200,
                    """{"responseContext":{"visitorData":"visitor-test"}}""",
                )
                url.contains("/search") -> {
                    bodies.add(jsonObj(init.body ?: "{}"))
                    FetchResponse(200, ytShelfBody(emptyList()))
                }
                else -> FetchResponse(200, "{}")
            }
        }
        resetYtSession()
        resetYtKillSwitch()
        val stages = ArrayList<String>()
        NetworkRuntime.onBestEffortFailure = { stage, _ -> stages.add(stage) }

        setPoTokenProvider { null }
        ytSearchMusic("tokenless")
        assertTrue(bodies.isNotEmpty())
        assertTrue(bodies.all { it.obj("context")?.obj("client")?.str("poToken") == null })
        assertTrue(stages.isEmpty(), "null provider is the normal tokenless mode")

        bodies.clear()
        setPoTokenProvider { throw IllegalStateException("minter down") }
        ytSearchMusic("degraded")
        assertTrue(bodies.isNotEmpty())
        assertTrue(bodies.all { it.obj("context")?.obj("client")?.str("poToken") == null })
        assertTrue(stages.isNotEmpty() && stages.all { it == "youtube.poToken.attach" })
    }

    @Test
    @DisplayName("A33: Youtube provider cancellation rethrows instead of tokenless fallback")
    fun a33YoutubeProviderCancellationRethrows() = runBlocking {
        val started = CompletableDeferred<Unit>()
        setPoTokenProvider {
            started.complete(Unit)
            awaitCancellation()
        }
        NetworkRuntime.fetchImpl = FetchFn { url, _, _ ->
            if (url.contains("/visitor_id")) {
                FetchResponse(200, """{"responseContext":{"visitorData":"visitor-test"}}""")
            } else {
                FetchResponse(200, ytShelfBody(emptyList()))
            }
        }
        resetYtSession()
        resetYtKillSwitch()
        var caught: Throwable? = null
        val job = launch {
            try {
                ytSearchMusic("cancel-provider")
            } catch (t: Throwable) {
                caught = t
            }
        }
        started.await()
        job.cancelAndJoin()
        assertTrue(caught is CancellationException, "expected CancellationException, got $caught")
    }

    @Test
    @DisplayName("A33: BotGuard page engine and hidden WebView config are fully ported")
    fun a33PageEngineAndConfig() {
        val cfg = poWebViewConfig()
        assertTrue(cfg.pointerEventsNone)
        assertTrue(cfg.javaScriptEnabled)
        assertTrue(cfg.domStorageEnabled)
        assertEquals("https://www.youtube.com", cfg.baseUrl)
        assertFalse(cfg.supportMultipleWindows)
        assertEquals(1, cfg.widthDp)
        assertEquals(1, cfg.heightDp)
        assertEquals(0.01f, cfg.alpha)

        val page = YT_PO_PAGE_HTML
        assertTrue(page.startsWith("<!doctype html>"))
        assertTrue(page.contains(YT_PO_PAGE_ENGINE))
        for (marker in listOf(
            "window.ReactNativeWebView.postMessage",
            "window.__ytOnMsg",
            "yt-page-live",
            "yt-session",
            "yt-player-pot",
            "yt-error",
            "ytcfg.set(",
            "ytAtN",
            "vm.a(",
            "https://jnn-pa.googleapis.com/\$rpc/google.internal.waa.v1.Waa/GenerateIT",
            "AIzaSyDyT5W0Jh49F30Pqqtyfdf7pDLFKLJoAnw",
            "11 * 60 * 60 * 1000",
            "pot.length < 16",
        )) {
            assertTrue(YT_PO_PAGE_ENGINE.contains(marker), "page engine missing $marker")
        }
        assertTrue(
            YT_PO_PAGE_ENGINE.contains("catch (e) { return; }"),
            "page bridge send must not contain an empty catch",
        )
    }
}
