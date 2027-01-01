package com.tsf.music

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import com.tsf.music.core.model.EventType
import com.tsf.music.core.mindbeat.AffinitySource
import com.tsf.music.core.mindbeat.Arm
import com.tsf.music.core.mindbeat.HistoricalDay
import com.tsf.music.core.mindbeat.HistoricalTrack
import com.tsf.music.core.mindbeat.ListenRecord
import com.tsf.music.core.mindbeat.SessionSnapshot
import com.tsf.music.core.model.ListenGrade
import com.tsf.music.core.model.SourceSurface
import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import com.tsf.music.core.network.FetchFn
import com.tsf.music.core.network.FetchResponse
import com.tsf.music.core.network.NetworkRuntime
import com.tsf.music.core.network.clearLrclibCachesForTests
import com.tsf.music.feature.ai.ConcertInput
import com.tsf.music.feature.ai.DnaWeight
import com.tsf.music.feature.ai.GenreExplorerSpec
import com.tsf.music.feature.ai.StatsSpec
import com.tsf.music.feature.ai.TasteDna
import com.tsf.music.feature.ai.TasteDnaSpec
import com.tsf.music.feature.ai.TasteSpec
import com.tsf.music.feature.ai.WireSpec
import com.tsf.music.feature.ai.encodeConcert
import com.tsf.music.feature.ai.encodeTasteDna
import com.tsf.music.feature.core.OnboardingSpec
import com.tsf.music.feature.core.PlayerController
import com.tsf.music.feature.core.PlayerUiState
import com.tsf.music.feature.core.PulseTestTags
import com.tsf.music.feature.core.WhatsNewSpec
import java.io.File
import java.net.URLDecoder
import java.util.Calendar
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

/**
 * #44 / #45 shipped-wiring lock: `TsfApp` drives the real Wire/Stats/Genre
 * host seams, hydrates Stats from the production ledger/mindbeat graph, mounts
 * the real overlay storage/ledger, and feeds cached synced LRC to SingAlong.
 * #46 lock: the Taste blend save drives the BLENDING busy state and keeps the
 * pasted DNA code when the save fails.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w400dp-h1600dp-mdpi")
class TsfWiringIntegrationTest {

    @get:Rule
    val compose = createComposeRule()

    private val providerRows = Collections.synchronizedList(ArrayList<String>())
    private val fetchedLyrics = AtomicInteger(0)

    @Before
    fun setUp() {
        NetworkRuntime.resetForTests()
        clearLrclibCachesForTests()
        NetworkRuntime.fetchImpl = FetchFn { _, _, _ -> FetchResponse(200, "{}") }
        TsfContainer.resetForTests()
        providerRows.clear()
        fetchedLyrics.set(0)
        clearAppState()
    }

    @After
    fun tearDown() {
        NetworkRuntime.fetchImpl = null
        NetworkRuntime.resetForTests()
        clearLrclibCachesForTests()
        TsfContainer.resetForTests()
        clearAppState()
    }

    private fun clearAppState() {
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("tsf.store.v1", Context.MODE_PRIVATE).edit().clear().commit()
        File(app.filesDir, "mindbeat.db").delete()
        File(app.filesDir, "mindbeat.db-wal").delete()
        File(app.filesDir, "mindbeat.db-shm").delete()
    }

    private fun markOverlaysDone(runtime: TsfContainer.Runtime) {
        runtime.store.putRaw(OnboardingSpec.DONE_KEY, "1")
        runtime.store.putRaw(WhatsNewSpec.SEEN_KEY, "1")
        runtime.store.putRaw(WhatsNewSpec.DISMISSED_KEY, "1")
        runtime.store.putRaw("${StoreTrustKV.PREFIX}onboardingDone", "true")
    }

    private fun installProviderStub() {
        NetworkRuntime.fetchImpl = FetchFn { url, _, _ ->
            when {
                url.contains("search.getResults") -> {
                    val q = queryParam(url, "q").orEmpty()
                    val id = "wire-track-${providerRows.size + 1}"
                    val title = "Result ${providerRows.size + 1}"
                    val artist = q.removeSuffix(" songs").ifBlank { "Catalog Artist" }
                    val row = """
                        {"id":"$id","title":"$title","image":"https://cdn/150x150.jpg",
                         "encrypted_media_url":"enc-$id","explicit_content":"0","duration":"200",
                         "play_count":900000,"more_info":{"artistMap":{"primary_artists":[{"name":"$artist"}]},
                         "320kbps":"true","album":"Result Album","album_id":"alb-$id","year":"2025"}}
                    """.trimIndent()
                    providerRows += id
                    FetchResponse(200, """{"results":[$row]}""")
                }
                url.contains("itunes.apple.com") -> FetchResponse(200, """{"results":[]}""")
                url.contains("lrclib.net") -> {
                    fetchedLyrics.incrementAndGet()
                    FetchResponse(
                        200,
                        """[{"trackName":"Kesariya","artistName":"Arijit Singh","plainLyrics":"plain","syncedLyrics":"[00:01.00]first line\n[00:02.00]second line"}]""",
                    )
                }
                else -> FetchResponse(200, "{}")
            }
        }
    }

    private fun queryParam(url: String, key: String): String? {
        val idx = url.indexOf('?')
        if (idx < 0) return null
        for (pair in url.substring(idx + 1).split('&')) {
            val eq = pair.indexOf('=')
            val k = if (eq < 0) pair else pair.substring(0, eq)
            if (URLDecoder.decode(k, "UTF-8") == key) {
                return if (eq < 0) "" else URLDecoder.decode(pair.substring(eq + 1), "UTF-8")
            }
        }
        return null
    }

    private fun awaitCondition(timeoutMs: Long = 10_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition() && System.currentTimeMillis() < deadline) {
            compose.mainClock.advanceTimeBy(100L)
            compose.waitForIdle()
            Thread.sleep(10L)
        }
        assertTrue("condition not met within ${timeoutMs}ms", condition())
    }

    private fun seedListening(runtime: TsfContainer.Runtime, count: Int = 12): Long {
        val now = System.currentTimeMillis()
        val store = runtime.mindbeat.ledgerStore
        val artists = listOf("Arijit Singh", "Pritam", "Dua Lipa")
        runBlocking {
            runtime.mindbeat.init()
            for (i in 0 until count) {
                store.appendListen(
                    ListenRecord(
                        trackId = "stats-track-${i + 1}",
                        artist = artists[i % artists.size],
                        title = "Stats Song ${i + 1}",
                        language = "hindi",
                        genre = if (i % 2 == 0) "bollywood" else "pop",
                        year = 2020 + (i % 5),
                        energy = 0.35 + i * 0.04,
                        valence = 0.45 + (i % 4) * 0.05,
                        sessionId = "stats-session-${i / 3}",
                        surface = SourceSurface.USER_QUEUE,
                        startedTs = now - 60_000L * (i + 1),
                        listenedMs = 180_000.0,
                        durationMs = 210_000.0,
                        completionRatio = 0.9,
                        grade = ListenGrade.COMPLETED,
                        wasRecommended = false,
                        explorationSlot = false,
                    ),
                )
            }
        }
        runBlocking { runtime.mindbeat.mindbeat.rebuildProfile() }
        return now
    }

    @Test
    fun shippedWireMoodJourneyAndGenreUseRealHostsWithFreshKillSwitch() {
        val app = RuntimeEnvironment.getApplication()
        val runtime = TsfContainer.init(app)
        markOverlaysDone(runtime)
        seedListening(runtime)
        installProviderStub()
        val mindbeat = runtime.mindbeat.mindbeat
        val fake = RecordingController()
        compose.setContent { TsfApp(controllerOverride = fake, initialScreen = TsfScreen.WIRE) }

        // Kill switch is checked fresh at press: no legacy fallback can bypass it.
        runBlocking { mindbeat.setDisabled(true) }
        compose.onNodeWithTag("app-nav-wire").performClick()
        val journey = WireSpec.MOOD_JOURNEYS.first()
        compose.onNodeWithTag(WireSpec.journeyTestTag(journey.label)).performClick()
        awaitCondition {
            runCatching {
                compose.onNodeWithText(WireSpec.MOOD_JOURNEY_BRAIN_OFF, ignoreCase = true).assertExists()
            }.isSuccess
        }
        assertTrue(fake.played.isEmpty())

        runBlocking { mindbeat.setDisabled(false) }
        compose.onNodeWithTag(WireSpec.journeyTestTag(journey.label)).performClick()
        awaitCondition { fake.played.isNotEmpty() }
        awaitCondition {
            runCatching {
                compose.onNodeWithText("JOURNEY", substring = true, ignoreCase = true).assertExists()
            }.isSuccess
        }
        val journeyTracks = fake.played.first()
        assertTrue("mood journey must queue resolved tracks", journeyTracks.isNotEmpty())

        val playsBeforeGenre = fake.played.size
        compose.onNodeWithTag("app-nav-genre").performClick()
        compose.onNodeWithTag("genre-bollywood").performClick()
        awaitCondition { fake.played.size > playsBeforeGenre }
        val genreQueued = fake.played.last().size
        awaitCondition {
            runCatching {
                compose.onNodeWithText(
                    GenreExplorerSpec.queuedMessage("bollywood", genreQueued),
                    ignoreCase = true,
                ).assertExists()
            }.isSuccess
        }
    }

    @Test
    fun shippedStatsHydratesRealLedgerAndDrivesSessionAndDecadeHosts() {
        val app = RuntimeEnvironment.getApplication()
        val runtime = TsfContainer.init(app)
        markOverlaysDone(runtime)
        val now = seedListening(runtime)
        installProviderStub()
        val ledger = runtime.mindbeat.ledgerStore
        val calendar = Calendar.getInstance().apply {
            timeInMillis = now
            add(Calendar.YEAR, -1)
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val lastYear = calendar.timeInMillis
        runBlocking {
            runtime.mindbeat.sessionStore.put(
                SessionSnapshot(
                    id = "snap-1",
                    vibeLabel = "Night Drive",
                    seedTrackIds = listOf("seed-1", "seed-2"),
                    startedAt = now - 600_000L,
                    endedAt = now - 300_000L,
                ),
            )
            ledger.upsertHistoricalDay(
                HistoricalDay(
                    dayKey = "2025-12-21",
                    dayStartTs = lastYear,
                    minutes = 42.0,
                    streams = 6,
                    topTracks = listOf(
                        HistoricalTrack("hist-1", "Last Year Song", "Arijit Singh", 4),
                    ),
                    topArtists = emptyList(),
                ),
            )
        }
        val fake = RecordingController()
        compose.setContent { TsfApp(controllerOverride = fake, initialScreen = TsfScreen.STATS) }
        compose.onNodeWithTag("app-nav-stats").performClick()

        awaitCondition {
            runCatching { compose.onNodeWithTag("session-memory-card").assertExists() }.isSuccess &&
                runCatching { compose.onNodeWithTag("decade-radio-btn").assertExists() }.isSuccess
        }
        compose.onNodeWithTag("session-memory-card").assertExists()
        compose.onNodeWithTag("decade-radio-btn").assertExists()
        compose.onNodeWithTag("taste-radar").assertExists()
        compose.onNodeWithTag("time-machine-card").assertExists()

        // Resume-session host path: real snapshot found, honest lost-spine copy
        // (distinct from the old "NOT WIRED YET" placeholder).
        compose.onNodeWithTag("resume-session-snap-1").performClick()
        awaitCondition {
            runCatching {
                compose.onNodeWithText(StatsSpec.SESSION_EMPTY, ignoreCase = true).assertExists()
            }.isSuccess
        }

        // Decade-radio host path: real catalog ladder + playQueue resolved count.
        compose.onNodeWithTag("decade-radio-btn").performClick()
        awaitCondition { fake.played.isNotEmpty() }
        awaitCondition {
            runCatching {
                compose.onNodeWithText("THE SOUND OF 2020s", substring = true, ignoreCase = true)
                    .assertExists()
            }.isSuccess
        }
        val queued = fake.played.last()
        assertTrue(queued.isNotEmpty())
    }

    @Test
    fun shippedFreshInstallShowsWhatsNewAndCompletesOnboardingThroughRealStorage() {
        val app = RuntimeEnvironment.getApplication()
        val runtime = TsfContainer.init(app)
        // Prove onboarding updates the warmed snapshot synchronously even
        // though the shell reads its masthead from the boot-warmed cache.
        runBlocking { TsfContainer.refreshAtBoot() }
        assertTrue(TsfContainer.pulseRepository().hasWarmedCacheForTests())
        val fake = RecordingController()
        compose.setContent { TsfApp(controllerOverride = fake) }

        awaitCondition {
            runCatching { compose.onNodeWithTag("whatsnew-continue").assertExists() }.isSuccess
        }
        compose.onNodeWithTag("whatsnew-continue").performClick()
        ShadowLooper.idleMainLooper(700, TimeUnit.MILLISECONDS)
        compose.waitForIdle()
        awaitCondition {
            runCatching { compose.onNodeWithTag("onboarding-screen").assertExists() }.isSuccess
        }
        compose.onNodeWithTag("onb-name-input").performTextInput("Meera")
        compose.onNodeWithTag("onb-continue").performClick()
        awaitCondition {
            compose.onAllNodesWithTag("onb-artist").fetchSemanticsNodes().size >= 3
        }
        repeat(3) { index ->
            compose.onAllNodesWithTag("onb-artist")[index].performClick()
        }
        compose.onNodeWithTag("onb-continue").performClick()
        awaitCondition {
            compose.onAllNodesWithTag("onb-genre").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onAllNodesWithTag("onb-genre")[0].performClick()
        compose.onNodeWithTag("onb-continue").performClick()
        awaitCondition {
            runCatching { compose.onNodeWithTag("onboarding-screen").assertDoesNotExist() }.isSuccess
        }
        assertNotNull(runtime.store.getRaw(OnboardingSpec.DONE_KEY))
        assertEquals(null, runtime.store.getRaw(OnboardingSpec.PROGRESS_KEY))
        assertFalse(runtime.store.getRaw(WhatsNewSpec.SEEN_KEY).isNullOrEmpty())
        assertFalse(runtime.store.getRaw(WhatsNewSpec.DISMISSED_KEY).isNullOrEmpty())
        val mindbeat = runtime.mindbeat.mindbeat
        awaitCondition {
            val seeds = runBlocking { runtime.mindbeat.trustKV.get("onboardingSeeds") } as? List<*>
            val arms = runBlocking { runtime.mindbeat.trustKV.get("banditArms") } as? Map<*, *>
            val name = runBlocking { runtime.mindbeat.trustKV.get("userName") }
            seeds?.size == 3 && !arms.isNullOrEmpty() && name == "Meera" &&
                mindbeat.profile.artists.isNotEmpty()
        }
        val seeds = runBlocking { runtime.mindbeat.trustKV.get("onboardingSeeds") } as List<*>
        val genres = runBlocking { runtime.mindbeat.trustKV.get("onboardingGenres") } as List<*>
        assertTrue(genres.isNotEmpty())
        assertNotNull(runtime.store.getRaw("${StoreTrustKV.PREFIX}onboardingSeedTs"))
        val arms = runBlocking { runtime.mindbeat.trustKV.get("banditArms") } as Map<*, *>
        val firstArtist = seeds.first().toString().trim().lowercase()
        val seededArm = arms["a:$firstArtist"] as? Arm
        assertNotNull("onboarding must seed the first artist's bandit arm", seededArm)
        assertEquals(3.0, seededArm!!.alpha, 1e-6)
        assertEquals(1.0, seededArm.beta, 1e-6)
        assertEquals(AffinitySource.ONBOARDING, mindbeat.profile.artists[firstArtist]?.source)
        assertEquals(3.0, mindbeat.profile.artists[firstArtist]?.w ?: 0.0, 1e-3)
        val firstGenre = genres.first().toString().trim().lowercase()
        assertEquals(2.2, mindbeat.profile.genres[firstGenre]?.w ?: 0.0, 1e-3)
        assertEquals("Meera", runBlocking { runtime.mindbeat.trustKV.get("userName") })
        // Reset clears trust seeds and bandit arms as well as raw gating keys.
        runBlocking { mindbeat.resetProfile() }
        assertTrue((runBlocking { runtime.mindbeat.trustKV.get("onboardingSeeds") } as? List<*>)?.isEmpty() == true)
        assertTrue(mindbeat.banditSnapshot().isEmpty())
        compose.onNodeWithTag("home-feed").assertIsDisplayed()
        // #93 — the entered onboarding name reaches the Home masthead.
        compose.onNodeWithText("MEERA").assertIsDisplayed()
    }

    @Test
    fun shippedWirePromptRunsGeneratorAndHydratesYourSound() {
        val app = RuntimeEnvironment.getApplication()
        val runtime = TsfContainer.init(app)
        markOverlaysDone(runtime)
        seedListening(runtime)
        installProviderStub()
        val stats = runBlocking { runtime.mindbeat.mindbeat.stats() }
        assertNotNull("ledger stats must hydrate", stats)
        assertEquals(12, stats!!.streams)
        val expectedTopArtist = stats.topArtists.first().artist
        val fake = RecordingController()
        compose.setContent { TsfApp(controllerOverride = fake, initialScreen = TsfScreen.WIRE) }

        compose.onNodeWithTag("app-nav-wire").performClick()
        awaitCondition {
            runCatching { compose.onNodeWithText("12 STREAMS").assertExists() }.isSuccess
        }
        compose.onNodeWithText(expectedTopArtist).assertExists()
        compose.onNodeWithTag("wire-vibe-input").performTextInput("arijit singh sad songs")
        compose.onNodeWithTag("wire-send").performClick()
        awaitCondition {
            runCatching { compose.onNodeWithTag("wire-track-0").assertExists() }.isSuccess
        }
        // The synthesized pre-#59 name/description are gone: the result is
        // the C42 generator's narrated dispatch, hunted via searchMusicV2.
        compose.onNodeWithText("ARIJIT SINGH SAD SONGS").assertDoesNotExist()
        compose.onNodeWithText("TSF AI ·", substring = true).assertExists()
        assertTrue("generator hunts must reach the real search provider", providerRows.isNotEmpty())
    }

    @Test
    fun shippedCompletedInstallSkipsOverlaysAndStaysInteractive() {
        val app = RuntimeEnvironment.getApplication()
        val runtime = TsfContainer.init(app)
        markOverlaysDone(runtime)
        val fake = RecordingController()
        compose.setContent { TsfApp(controllerOverride = fake) }
        compose.waitForIdle()
        compose.onNodeWithTag("whatsnew-continue").assertDoesNotExist()
        compose.onNodeWithTag("onboarding-screen").assertDoesNotExist()
        compose.onNodeWithTag("home-feed").assertExists()
        compose.onNodeWithTag("tab-wire").performClick()
        compose.onNodeWithTag("wire-send").assertExists()
    }

    @Test
    fun syncedLyricsFollowCoreTtlWithoutPersistentKeys() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        TsfContainer.init(app)
        val clock = AtomicLong(1_000_000L)
        NetworkRuntime.now = { clock.get() }
        val fetches = AtomicInteger(0)
        NetworkRuntime.fetchImpl = FetchFn { url, _, _ ->
            if (url.contains("lrclib.net")) {
                fetches.incrementAndGet()
                FetchResponse(
                    200,
                    """[{"trackName":"Kesariya","artistName":"Arijit Singh","plainLyrics":"plain","syncedLyrics":"[00:01.00]line"}]""",
                )
            } else {
                FetchResponse(200, "{}")
            }
        }
        val track = Track(
            id = "lrc-bounded-1",
            title = "Kesariya",
            artist = "Arijit Singh",
            artwork = "",
            duration = 210.0,
            source = TrackSource.SAAVN,
        )
        assertEquals("[00:01.00]line", loadSyncedLyricsForTrack(track))
        assertEquals(1, fetches.get())
        assertEquals("[00:01.00]line", loadSyncedLyricsForTrack(track))
        assertEquals("core LRU serves within TTL", 1, fetches.get())
        val prefs = app.getSharedPreferences("tsf.store.v1", Context.MODE_PRIVATE)
        assertNull(prefs.getString("tsf.lyrics.synced.v1.${track.id}", null))

        clock.addAndGet(30L * 60L * 1000L + 1L)
        assertEquals("[00:01.00]line", loadSyncedLyricsForTrack(track))
        assertEquals("expired hit TTL refetches through core", 2, fetches.get())
        assertNull(prefs.getString("tsf.lyrics.synced.v1.${track.id}", null))

        NetworkRuntime.fetchImpl = FetchFn { url, _, _ ->
            if (url.contains("lrclib.net")) FetchResponse(200, "[]") else FetchResponse(200, "{}")
        }
        clock.addAndGet(30L * 60L * 1000L + 1L)
        val miss = track.copy(id = "lrc-miss-1", title = "No Lyrics")
        assertNull(loadSyncedLyricsForTrack(miss))
        assertNull(prefs.getString("tsf.lyrics.synced.v1.${miss.id}", null))
        assertTrue(prefs.all.keys.none { it.startsWith("tsf.lyrics.synced.v1.") })
    }

    @Test
    fun singAlongUiLyricsMapEvictsPastBoundedCap() {
        var map = emptyMap<String, String>()
        for (i in 0 until SYNCED_LYRICS_UI_CAP + 5) {
            map = putSyncedLyricsBounded(map, "track-$i", "lrc-$i")
        }
        assertEquals(SYNCED_LYRICS_UI_CAP, map.size)
        assertFalse(map.containsKey("track-0"))
        assertFalse(map.containsKey("track-4"))
        assertEquals("lrc-5", map["track-5"])
        assertEquals("lrc-${SYNCED_LYRICS_UI_CAP + 4}", map["track-${SYNCED_LYRICS_UI_CAP + 4}"])
    }

    @Test
    fun shippedSearchVibeModeRoutesThroughVibeEngineAndRendersIntentChips() {
        val app = RuntimeEnvironment.getApplication()
        val runtime = TsfContainer.init(app)
        markOverlaysDone(runtime)
        val providerCalls = Collections.synchronizedList(ArrayList<Pair<String, String>>())
        fun row(id: String, title: String, artist: String, explicit: String): String = """
            {"id":"$id","title":"$title","image":"https://cdn/150x150.jpg",
             "encrypted_media_url":"enc-$id","explicit_content":"$explicit","duration":"200",
             "play_count":900000,"more_info":{"artistMap":{"primary_artists":[{"name":"$artist"}]},
             "320kbps":"true","album":"Vibe Album","album_id":"alb-$id","year":"2025"}}
        """.trimIndent()
        NetworkRuntime.fetchImpl = FetchFn { url, _, _ ->
            if (url.contains("search.getResults")) {
                val q = queryParam(url, "q").orEmpty()
                val n = queryParam(url, "n").orEmpty()
                providerCalls += q to n
                when (q) {
                    "arijit singh" -> FetchResponse(
                        200,
                        """{"results":[${row("vibe-a", "Vibe Clean A", "Arijit Singh", "0")}]}""",
                    )
                    "happy hindi songs" -> FetchResponse(
                        200,
                        """{"results":[${row("vibe-explicit", "Explicit Vibe Row", "Arijit Singh", "1")},${row("vibe-b", "Vibe Clean B", "Other Singer", "0")}]}""",
                    )
                    else -> FetchResponse(200, """{"results":[]}""")
                }
            } else {
                FetchResponse(200, "{}")
            }
        }
        val fake = RecordingController(PlayerUiState())
        compose.setContent { TsfApp(controllerOverride = fake) }
        compose.onNodeWithTag("tab-search").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("VIBE").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("search-input").performTextInput("arijit singh happy hindi songs")
        awaitCondition {
            synchronized(providerCalls) { providerCalls.size } >= 2
        }
        awaitCondition {
            runCatching {
                compose.onNodeWithTag(PulseTestTags.SEARCH_VIBE_CHIPS).assertExists()
                compose.onNodeWithText("VIBE CLEAN A").assertExists()
            }.isSuccess
        }

        val calls = synchronized(providerCalls) { providerCalls.toList() }
        assertTrue(
            "VIBE must query the clean catalog adapter for each parsed intent facet (25 * 0.8 = 20)",
            calls.containsAll(listOf("arijit singh" to "20", "happy hindi songs" to "20")),
        )
        assertFalse(
            "VIBE must never issue a keyword-pipeline query for the raw prompt",
            calls.any { it.first == "arijit singh happy hindi songs" },
        )
        compose.onNodeWithText("HAPPY").assertExists()
        compose.onNodeWithText("HINDI").assertExists()
        compose.onNodeWithText("2 VERIFIED").assertExists()
        compose.onNodeWithText("VIBE CLEAN A").assertExists()
        compose.onNodeWithText("VIBE CLEAN B").assertExists()
        compose.onNodeWithText("EXPLICIT VIBE ROW", substring = true).assertDoesNotExist()
        val facade = runtime.mindbeat.mindbeat
        awaitCondition {
            runBlocking {
                facade.eventsSince(0L).orEmpty().any {
                    it.type == EventType.SEARCH_QUERY &&
                        it.payload["query"] == "arijit singh happy hindi songs" &&
                        (it.payload["resultCount"] as? Number)?.toInt() == 2
                }
            }
        }
    }

    @Test
    fun shippedPlayerFetchesAndCachesSyncedLyricsForSingAlong() {
        val app = RuntimeEnvironment.getApplication()
        val runtime = TsfContainer.init(app)
        markOverlaysDone(runtime)
        installProviderStub()
        val track = Track(
            id = "lrc-track-1",
            title = "Kesariya",
            artist = "Arijit Singh",
            artwork = "",
            duration = 210.0,
            source = TrackSource.SAAVN,
        )
        val fake = RecordingController(
            PlayerUiState(
                queue = listOf(track),
                active = track,
                isPlaying = true,
                positionMs = 2500L,
                durationMs = 210_000L,
            ),
        )
        compose.setContent { TsfApp(controllerOverride = fake) }
        awaitCondition {
            runCatching { compose.onNodeWithTag("mini-player").assertExists() }.isSuccess &&
                fetchedLyrics.get() == 1
        }
        assertEquals(1, fetchedLyrics.get())
        assertNull("synced lyrics must not persist per track in KV", runtime.store.getRaw("tsf.lyrics.synced.v1.${track.id}"))
        assertTrue(
            app.getSharedPreferences("tsf.store.v1", Context.MODE_PRIVATE).all.keys
                .none { it.startsWith("tsf.lyrics.synced.v1.") },
        )
        awaitCondition {
            runCatching { compose.onNodeWithTag("mini-player").assertExists() }.isSuccess
        }
        compose.onNodeWithTag("mini-player").performClick()
        awaitCondition {
            runCatching { compose.onNodeWithTag("singalong-scroll").assertExists() }.isSuccess
        }
        compose.onNodeWithTag("singalong-scroll").assertExists()
        compose.onNodeWithText("second line").assertExists()
    }

    @Test
    fun shippedPlayerFetchesPlainOnlyLyricsIntoThreeLineExcerpt() {
        val app = RuntimeEnvironment.getApplication()
        val runtime = TsfContainer.init(app)
        markOverlaysDone(runtime)
        NetworkRuntime.fetchImpl = FetchFn { url, _, _ ->
            if (url.contains("lrclib.net")) {
                fetchedLyrics.incrementAndGet()
                FetchResponse(
                    200,
                    """[{"trackName":"Plain Song","artistName":"Plain Singer","plainLyrics":"[00:01.00]First plain line\n[00:02.00]Second plain line\n[00:03.00]Third plain line\n[00:04.00]Fourth plain line","syncedLyrics":""}]""",
                )
            } else {
                FetchResponse(200, "{}")
            }
        }
        val track = Track(
            id = "plain-lyrics-1",
            title = "Plain Song",
            artist = "Plain Singer",
            artwork = "",
            duration = 210.0,
            source = TrackSource.SAAVN,
        )
        val fake = RecordingController(
            PlayerUiState(
                queue = listOf(track),
                active = track,
                isPlaying = true,
                positionMs = 1200L,
                durationMs = 210_000L,
            ),
        )
        compose.setContent { TsfApp(controllerOverride = fake) }
        awaitCondition {
            runCatching { compose.onNodeWithTag("mini-player").assertExists() }.isSuccess &&
                fetchedLyrics.get() == 1
        }
        compose.onNodeWithTag("mini-player").performClick()
        awaitCondition {
            runCatching {
                compose.onNodeWithText("First plain line\nSecond plain line\nThird plain line").assertExists()
            }.isSuccess
        }
        compose.onNodeWithText("PLAIN LYRICS · ON DEVICE LOOKUP").assertExists()
        compose.onNodeWithText("Fourth plain line", substring = true).assertDoesNotExist()
        assertEquals(1, fetchedLyrics.get())
    }

    @Test
    fun shippedPlayerMissingLyricsShowsHonestMissAndTapRetries() {
        val app = RuntimeEnvironment.getApplication()
        val runtime = TsfContainer.init(app)
        markOverlaysDone(runtime)
        val clock = AtomicLong(1_000_000L)
        NetworkRuntime.now = { clock.get() }
        NetworkRuntime.fetchImpl = FetchFn { url, _, _ ->
            if (url.contains("lrclib.net")) {
                fetchedLyrics.incrementAndGet()
                FetchResponse(200, "[]")
            } else {
                FetchResponse(200, "{}")
            }
        }
        val track = Track(
            id = "missing-lyrics-1",
            title = "No Words Track",
            artist = "Silent Singer",
            artwork = "",
            duration = 210.0,
            source = TrackSource.SAAVN,
        )
        val fake = RecordingController(
            PlayerUiState(
                queue = listOf(track),
                active = track,
                isPlaying = true,
                positionMs = 1200L,
                durationMs = 210_000L,
            ),
        )
        compose.setContent { TsfApp(controllerOverride = fake) }
        // LRCLIB's two-shot contract issues precise + free-form requests when
        // the first returns no rows; both shapes still dedupe to one attempt.
        awaitCondition {
            runCatching { compose.onNodeWithTag("mini-player").assertExists() }.isSuccess &&
                fetchedLyrics.get() >= 2
        }
        val firstAttemptCalls = fetchedLyrics.get()
        assertEquals(2, firstAttemptCalls)
        compose.onNodeWithTag("mini-player").performClick()
        awaitCondition {
            runCatching {
                compose.onNodeWithText(
                    "NO LYRICS FILED · INSTRUMENTAL OR OFF-DESK — TAP TO RETRY",
                ).assertExists()
            }.isSuccess
        }
        // The core LRCLIB null tombstone is 60s; retry after expiry must
        // re-fetch both shapes instead of leaving the card dead.
        clock.addAndGet(61_000L)
        compose.onNodeWithTag(PulseTestTags.PLAYER_LYRICS_CARD).performClick()
        awaitCondition { fetchedLyrics.get() >= 4 }
        compose.onNodeWithText(
            "NO LYRICS FILED · INSTRUMENTAL OR OFF-DESK — TAP TO RETRY",
        ).assertExists()
        assertEquals(4, fetchedLyrics.get())
    }

    @Test
    fun shippedPlayerScoresFetchedLyricsIntoPersistedMoodCacheC33() {
        val app = RuntimeEnvironment.getApplication()
        val runtime = TsfContainer.init(app)
        markOverlaysDone(runtime)
        val mindbeat = runtime.mindbeat.mindbeat
        // Production audio boot runs the warm pass that hydrates the cache,
        // installs the lyric-delta provider, and rebuilds the profile.
        runBlocking {
            runtime.mindbeat.init()
            mindbeat.warmHeavyTables()
        }
        val title = "Bright Mood Track"
        val artist = "Mood Singer"
        val recordingKey = "bright mood track|mood singer"
        val before = mindbeat.featuresForTrack(artist, title, null)

        val lyricsLine = "love joy light beautiful wonderful happy sunshine smile"
        NetworkRuntime.fetchImpl = FetchFn { url, _, _ ->
            if (url.contains("lrclib.net")) {
                fetchedLyrics.incrementAndGet()
                FetchResponse(
                    200,
                    """[{"trackName":"$title","artistName":"$artist","plainLyrics":"$lyricsLine","syncedLyrics":"[00:01.00]$lyricsLine"}]""",
                )
            } else {
                FetchResponse(200, "{}")
            }
        }
        val track = Track(
            id = "lyric-mood-track-1",
            title = title,
            artist = artist,
            artwork = "",
            duration = 210.0,
            source = TrackSource.SAAVN,
        )
        val fake = RecordingController(
            PlayerUiState(
                queue = listOf(track),
                active = track,
                isPlaying = true,
                positionMs = 1200L,
                durationMs = 210_000L,
            ),
        )
        compose.setContent { TsfApp(controllerOverride = fake) }
        val moodKey = "tsf.mindbeat.trust.v1.lyricMoodCache"
        awaitCondition {
            runCatching { compose.onNodeWithTag("mini-player").assertExists() }.isSuccess &&
                fetchedLyrics.get() == 1 &&
                runtime.store.getRaw(moodKey) != null &&
                mindbeat.lyricMoodCache.get(recordingKey) != null
        }
        assertEquals(1, fetchedLyrics.get())
        val delta = mindbeat.lyricMoodCache.get(recordingKey)!!
        assertTrue("bounded C33 delta", kotlin.math.abs(delta) <= 0.25 + 1e-9)
        val persisted = runtime.store.getRaw(moodKey)!!
        assertTrue("persisted map carries the recording key", persisted.contains(recordingKey))
        assertNull("no per-track lyric KV persistence", runtime.store.getRaw("tsf.lyrics.synced.v1.${track.id}"))

        val after = mindbeat.featuresForTrack(artist, title, null)
        assertEquals("energy must stay identical (C33)", before.energy, after.energy, 1e-9)
        assertTrue("valence shifts by the lyric-mood delta", after.valence != before.valence)
    }

    @Test
    fun shippedBlendSaveShowsBusyStateAndKeepsCodeOnFailure() {
        val app = RuntimeEnvironment.getApplication()
        val runtime = TsfContainer.init(app)
        // 3 artists => the local DNA passes the share gate and createBlend
        // resolves Ready instead of TooYoung.
        seedListening(runtime, count = 9)
        markOverlaysDone(runtime)

        // The blend save resolves the catalog through a controllable fetch:
        // it hangs while held, then resolves nothing (offline catalog).
        val release = CountDownLatch(1)
        NetworkRuntime.fetchImpl = FetchFn { url, _, _ ->
            if (url.contains("search.getResults")) release.await()
            FetchResponse(200, """{"results":[]}""")
        }
        val friendCode = encodeTasteDna(
            TasteDna(
                version = TasteDnaSpec.VERSION,
                artists = listOf(DnaWeight("Pritam", 0.9), DnaWeight("Arijit Singh", 0.7)),
                genres = listOf(DnaWeight("bollywood", 0.8)),
                energy = 0.5,
                valence = 0.5,
                at = System.currentTimeMillis(),
            ),
        )

        compose.setContent { TsfApp(controllerOverride = RecordingController(), initialScreen = TsfScreen.TASTE) }
        compose.onNodeWithTag("app-nav-taste").performClick()
        awaitCondition {
            runCatching { compose.onNodeWithTag("taste-dna-input").assertExists() }.isSuccess
        }
        compose.onNodeWithTag("taste-dna-input").performScrollTo().performTextInput(friendCode)
        compose.onNodeWithTag("create-blend-btn").performScrollTo().performClick()

        // #46: while the save is suspended the button shows BLENDING… and is
        // disabled (no repeat taps), matching the TS setBlending(true) gate.
        awaitCondition {
            runCatching { compose.onNodeWithText(TasteSpec.BLENDING).assertExists() }.isSuccess
        }
        compose.onNodeWithTag("create-blend-btn").assertIsNotEnabled()
        release.countDown()

        // Nothing resolved: no playlist is persisted, the busy state resets,
        // the honest failure toast surfaces, and the pasted code survives for
        // a retry instead of being cleared before the outcome was known.
        awaitCondition {
            runtime.store.getPlaylists().none { it.name.startsWith("Taste DNA Blend") } &&
                runCatching { compose.onNodeWithText(TasteSpec.BLENDING).assertDoesNotExist() }.isSuccess
        }
        awaitCondition {
            runCatching {
                compose.onNodeWithText(friendCode.take(24), substring = true).assertExists()
            }.isSuccess
        }
        compose.onNodeWithTag("create-blend-btn").assertIsEnabled()
    }

    @Test
    fun shippedWireSaveRefreshesLiveLibraryPlaylistsWithoutRestart() {
        val app = RuntimeEnvironment.getApplication()
        val runtime = TsfContainer.init(app)
        markOverlaysDone(runtime)
        installProviderStub()
        val fake = RecordingController()
        compose.setContent { TsfApp(controllerOverride = fake) }
        compose.waitForIdle()

        compose.onNodeWithTag("tab-wire").performClick()
        compose.onNodeWithTag("wire-vibe-input").performTextInput("arijit singh sad songs")
        compose.onNodeWithTag("wire-send").performClick()
        awaitCondition {
            runCatching { compose.onNodeWithTag("wire-track-0").assertExists() }.isSuccess
        }
        compose.onNodeWithTag("wire-save").performScrollTo().performClick()
        awaitCondition { runtime.store.getPlaylists().isNotEmpty() }
        val saved = runtime.store.getPlaylists().first()

        compose.onNodeWithTag("tab-library").performClick()
        awaitCondition {
            compose.onAllNodesWithText(saved.name).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("library-item-${saved.id}").assertExists()
        // Persisted and visible without restart, through the repository write.
        assertTrue(runtime.store.getPlaylists().any { it.name == saved.name && it.tracks.isNotEmpty() })
    }

    @Test
    fun shippedConcertJoinReportsQueuedAndLateCopyFromTheRealHostCallback() {
        val app = RuntimeEnvironment.getApplication()
        val runtime = TsfContainer.init(app)
        markOverlaysDone(runtime)
        val fake = RecordingController()
        compose.setContent { TsfApp(controllerOverride = fake) }
        compose.waitForIdle()
        compose.onNodeWithTag("tab-wire").performClick()

        compose.onNodeWithTag("concert-import-input").performScrollTo()
        val now = System.currentTimeMillis()
        val immediate = encodeConcert(
            listOf(ConcertInput(id = "room-t1", title = "Room Song", artist = "Room Artist")),
            startAt = now + 1_400L,
            now = now,
        )!!
        compose.onNodeWithTag("concert-import-input").performTextInput(immediate)
        compose.onNodeWithTag("concert-import-btn").performScrollTo().performClick()
        awaitCondition {
            compose.onAllNodesWithText(WireSpec.concertJoinedMessage(1, false))
                .fetchSemanticsNodes().isNotEmpty()
        }

        val late = encodeConcert(
            listOf(ConcertInput(id = "room-t2", title = "Room Song Two", artist = "Room Artist")),
            startAt = now - 5_000L,
            now = now,
        )!!
        compose.onNodeWithTag("concert-import-input").performScrollTo().performTextInput(late)
        compose.onNodeWithTag("concert-import-btn").performScrollTo().performClick()
        awaitCondition {
            compose.onAllNodesWithText(WireSpec.concertJoinedMessage(1, true))
                .fetchSemanticsNodes().isNotEmpty()
        }
        assertTrue(fake.played.flatten().any { it.id == "room-t1" })
        assertTrue(fake.played.flatten().any { it.id == "room-t2" })
    }

    @Test
    fun concertJoinResultToastCoversResolveFailureQueuedAndLate() {
        assertEquals(WireSpec.CONCERT_RESOLVE_FAILED, concertJoinResultToast(0, false))
        assertEquals(WireSpec.CONCERT_RESOLVE_FAILED, concertJoinResultToast(-1, true))
        assertEquals(WireSpec.concertJoinedMessage(3, false), concertJoinResultToast(3, false))
        assertEquals(WireSpec.concertJoinedMessage(2, true), concertJoinResultToast(2, true))
    }

    private class RecordingController(
        initial: PlayerUiState = PlayerUiState(),
    ) : PlayerController {
        private val mutable = MutableStateFlow(initial)
        override val state: StateFlow<PlayerUiState> = mutable
        val played = Collections.synchronizedList(ArrayList<List<Track>>())

        override fun playQueue(tracks: List<Track>, startIndex: Int) {
            if (tracks.isEmpty()) return
            played += tracks
            val active = tracks.getOrNull(startIndex.coerceIn(0, tracks.lastIndex)) ?: return
            mutable.value = mutable.value.copy(
                queue = tracks,
                active = active,
                optimistic = null,
                isPlaying = true,
            )
        }

        override fun togglePlay() = Unit
        override fun next() = Unit
        override fun prev() = Unit
        override fun seekTo(positionMs: Long) = Unit
        override fun toggleLike(track: Track) = Unit
        override fun toggleShuffle() = Unit
        override fun cycleRepeat() = Unit
        override fun removeFromQueue(trackId: String) = Unit
        override fun setSmartShuffle(enabled: Boolean) = Unit
        override fun setAutoplay(enabled: Boolean) = Unit
        override fun setSmartVolume(enabled: Boolean) = Unit
        override fun armSleepTimer(minutes: Int?) = Unit
        override fun armFocus(minutes: Int) = Unit
        override fun cancelFocus() = Unit
        override fun skipFocusPhase() = Unit
        override fun setPlaybackRate(rate: Double) = Unit
        override fun setCrossfadeSeconds(seconds: Int) = Unit
    }
}
