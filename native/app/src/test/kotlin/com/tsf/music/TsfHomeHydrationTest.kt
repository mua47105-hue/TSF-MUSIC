package com.tsf.music

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.tsf.music.core.database.HomeFeed
import com.tsf.music.core.model.Collection
import com.tsf.music.core.model.DailyMix
import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import com.tsf.music.core.model.WeeklyCrate
import com.tsf.music.core.network.FetchFn
import com.tsf.music.core.network.FetchResponse
import com.tsf.music.core.network.NetworkRuntime
import com.tsf.music.core.network.resetSaavnMemosForTests
import com.tsf.music.feature.core.OnboardingSpec
import com.tsf.music.feature.core.WhatsNewSpec
import java.io.File
import java.net.URLDecoder
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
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

/**
 * #95 — Home caches (charts/homepage feed) and MINDBEAT AI shelves are
 * hydrated through production callers and persisted in the app store.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w400dp-h2400dp-mdpi")
class TsfHomeHydrationTest {

    @get:Rule
    val compose = createComposeRule()

    private val app get() = RuntimeEnvironment.getApplication()
    private val calls = Collections.synchronizedList(ArrayList<String>())

    @Before
    fun setUp() {
        NetworkRuntime.resetForTests()
        resetSaavnMemosForTests()
        TsfContainer.resetForTests()
        calls.clear()
        clearAppState()
    }

    @After
    fun tearDown() {
        NetworkRuntime.resetForTests()
        resetSaavnMemosForTests()
        TsfContainer.resetForTests()
        clearAppState()
    }

    private fun clearAppState() {
        app.getSharedPreferences("tsf.store.v1", Context.MODE_PRIVATE).edit().clear().commit()
        File(app.filesDir, "mindbeat.db").delete()
        File(app.filesDir, "mindbeat.db-wal").delete()
        File(app.filesDir, "mindbeat.db-shm").delete()
    }

    private fun track(
        id: String,
        title: String = "Song $id",
        artist: String = "Noor Ali",
        album: String? = "Monsoon Tapes",
    ) = Track(
        id = id,
        title = title,
        artist = artist,
        artwork = "https://cdn.test/$id-500x500.jpg",
        duration = 210.0,
        source = TrackSource.SAAVN,
        album = album,
        genre = "Bollywood",
    )

    private fun saavnRow(id: String, title: String, artist: String): String =
        """
        {"id":"$id","title":"$title","image":"https://cdn.test/150x150.jpg",
         "duration":"210","play_count":900000,"explicit_content":"0",
         "more_info":{"encrypted_media_url":"enc-$id",
         "artistMap":{"primary_artists":[{"name":"$artist"}]},
         "album":"Chart Album","year":"2025","320kbps":"true"}}
        """.trimIndent()

    private fun installHomeStub() {
        NetworkRuntime.fetchImpl = FetchFn { url, _, _ ->
            calls += url
            when {
                url.contains("content.getCharts") -> FetchResponse(
                    200,
                    """
                    [{"id":"chart-1","title":"Top Hits","image":"https://cdn.test/chart.jpg",
                      "count":"2","more_info":{"firstname":"JioSaavn"}}]
                    """.trimIndent(),
                )
                url.contains("playlist.getDetails") && url.contains("listid=chart-1") -> FetchResponse(
                    200,
                    """{"list":[${saavnRow("chart-track-1", "Chart Track One", "Chart Artist")},
                        ${saavnRow("chart-track-2", "Chart Track Two", "Chart Artist")}]}""",
                )
                url.contains("content.getHomepageData") -> FetchResponse(
                    200,
                    """
                    {"new_albums":[{"id":"alb-1","title":"Fresh Album",
                       "image":"https://cdn.test/alb.jpg",
                       "more_info":{"music":"Album","song_count":"8"}}],
                     "featured_playlists":[{"listid":"feat-1","title":"Featured Crate",
                       "image":"https://cdn.test/feat.jpg","subtitle":"Playlist","count":"12"}]}
                    """.trimIndent(),
                )
                url.contains("search.getResults") -> {
                    val q = URLDecoder.decode(url, "UTF-8").substringAfter("q=").substringBefore("&")
                    val artist = q.removeSuffix(" songs").ifBlank { "Noor Ali" }
                    FetchResponse(
                        200,
                        """{"results":[
                            ${saavnRow("search-1", "Search Cut One", artist)},
                            ${saavnRow("search-2", "Search Cut Two", artist)},
                            ${saavnRow("search-3", "Search Cut Three", artist)}
                        ]}""",
                    )
                }
                else -> FetchResponse(200, "{}")
            }
        }
    }

    private fun awaitCondition(
        label: String,
        timeoutMs: Long = 30_000,
        condition: () -> Boolean,
    ) {
        val deadlineNs = System.nanoTime() + timeoutMs * 1_000_000L
        while (!condition() && System.nanoTime() < deadlineNs) {
            compose.mainClock.advanceTimeBy(100L)
            compose.waitForIdle()
            Thread.sleep(10L)
        }
        assertTrue("$label not met within ${timeoutMs}ms", condition())
    }

    @Test
    fun hydrateHomeFetchesPersistsCachesAndHydratesAllShelves() {
        val runtime = TsfContainer.init(app)
        installHomeStub()
        val recent = track("recent-1", "Recent Song", "Noor Ali")
        runtime.store.toggleFavorite(recent)
        runtime.store.pushRecent(recent)
        runtime.store.incrementPlayCount(recent)

        val mixTrack = track("mix-track-1", "Mix Cut", "Noor Ali")
        val crateTrack = track("crate-track-1", "Crate Cut", "Noor Ali")
        val riseTracks = (1..3).map { track("rise-$it", "Rise $it", "Pritam") }
        val mix = DailyMix("mix-0-noor-ali", "Daily Mix 1", "Noor Ali", "", listOf(mixTrack))
        val crate = WeeklyCrate(
            id = "weekly-2026-w52",
            title = "The Weekly Crate",
            subtitle = "3 songs picked for your week",
            artwork = "",
            tracks = listOf(crateTrack),
            weekKey = "2026-W52",
        )
        val shelves = MindbeatShelves(
            dailyMixes = { listOf(mix) },
            weeklyCrate = { crate },
            onTheRise = { riseTracks },
        )
        val repository = TsfPulseRepository(
            store = runtime.store,
            content = runtime.content,
            downloads = runtime.downloads,
            shelves = shelves,
        )

        val home = runBlocking { repository.hydrateHome() }!!
        assertEquals(listOf(mix), home.dailyMixes)
        assertEquals(crate, home.weeklyCrate)
        assertEquals(riseTracks.map { it.id }, home.onTheRise.map { it.id })
        assertEquals("Noor Ali", home.because.first().artist)
        assertEquals(recent.id, home.because.first().seedTrack?.id)
        assertEquals(listOf("Top Hits", "Fresh Album", "Featured Crate"), home.charts.map { it.title })
        assertEquals(
            listOf("saavn-chart-track-1", "saavn-chart-track-2"),
            home.trending.map { it.id },
        )

        // Production cache setters were called and survive fresh repository hydration.
        val chartsCache = runtime.store.getChartsCache(allowStale = true)
        assertNotNull(chartsCache)
        assertEquals("chart-1", chartsCache!!.shelves.single().collection.id)
        assertEquals(2, chartsCache.shelves.single().tracks.size)
        val feedCache = runtime.store.getHomeFeedCache(allowStale = true)
        assertNotNull(feedCache)
        assertEquals("alb-1", feedCache!!.newAlbums.single().id)
        assertEquals("feat-1", feedCache.featured.single().id)
        assertEquals(listOf(mix), runtime.store.getDailyMixCache())
        assertEquals(crate, runtime.store.getWeeklyCrateCache()?.crate)

        val reopened = TsfPulseRepository(
            store = runtime.store,
            content = runtime.content,
            downloads = runtime.downloads,
        ).snapshot().home
        assertEquals(listOf(mix), reopened.dailyMixes)
        assertEquals(crate, reopened.weeklyCrate)
        assertEquals(listOf("Top Hits", "Fresh Album", "Featured Crate"), reopened.charts.map { it.title })
        assertEquals("Noor Ali", reopened.because.first().artist)
    }

    @Test
    fun dailyMixFallbackUsesTopArtistsWhenMindbeatReturnsEmpty() {
        val runtime = TsfContainer.init(app)
        installHomeStub()
        val favorite = track("fav-1", "Favorite Song", "Noor Ali")
        runtime.store.toggleFavorite(favorite)
        runtime.store.pushRecent(favorite)
        val repository = TsfPulseRepository(
            store = runtime.store,
            content = runtime.content,
            downloads = runtime.downloads,
        )

        val home = runBlocking { repository.hydrateHome() }!!
        assertEquals(1, home.dailyMixes.size)
        assertEquals("Daily Mix 1", home.dailyMixes.single().title)
        assertEquals(3, home.dailyMixes.single().tracks.size)
        assertTrue(
            calls.any {
                it.contains("search.getResults") &&
                    URLDecoder.decode(it, "UTF-8").contains("q=Noor Ali&")
            },
        )
        assertEquals(home.dailyMixes, runtime.store.getDailyMixCache())
    }

    @Test
    @Config(sdk = [33], qualifiers = "w400dp-h800dp-mdpi")
    fun pagerAlbumBatchesDoNotGrowOrReviveHomeFeedCache() {
        val runtime = TsfContainer.init(app)
        runtime.store.putRaw(OnboardingSpec.DONE_KEY, "1")
        runtime.store.putRaw(WhatsNewSpec.SEEN_KEY, "1")
        runtime.store.putRaw(WhatsNewSpec.DISMISSED_KEY, "1")
        runtime.store.putRaw("${StoreTrustKV.PREFIX}onboardingDone", "true")
        runtime.store.setHomeFeedCache(
            HomeFeed(
                newAlbums = listOf(Collection("home-alb", "Home Album", "")),
                featured = listOf(Collection("home-feat", "Home Featured", "")),
            ),
        )
        val editorialRaw = runtime.store.getRaw("tsf.homeFeedCache.v1")!!

        val albumPages = AtomicInteger(0)
        val firstAlbumGate = CompletableDeferred<Unit>()
        val secondAlbumGate = CompletableDeferred<Unit>()
        NetworkRuntime.fetchImpl = FetchFn { url, _, _ ->
            calls += url
            when {
                url.contains("search.getAlbumResults") -> {
                    val page = albumPages.incrementAndGet()
                    // #178: hold the first response until the scroll to the
                    // footer has settled so its layout change cannot interleave
                    // with scroll settling and trigger a second false→true footer reveal.
                    if (page == 1) firstAlbumGate.await()
                    // A load in flight ignores a fresh footer reveal (the pager
                    // busy latch). Hold page 2 so the test can observe the
                    // loading state and wait for the batch to settle before it
                    // scrolls away/back to request page 3.
                    if (page == 2) secondAlbumGate.await()
                    if (page <= 8) {
                        val rows = (1..12).joinToString(",") { i ->
                            """{"id":"pager-$page-$i","title":"Pager Album $page $i","image":"https://cdn.test/p.jpg","subtitle":"Album","song_count":"5"}"""
                        }
                        FetchResponse(200, """{"results":[$rows]}""")
                    } else {
                        FetchResponse(200, """{"results":[]}""")
                    }
                }
                url.contains("content.getCharts") -> FetchResponse(200, "[]")
                url.contains("content.getHomepageData") ->
                    FetchResponse(200, """{"new_albums":[],"featured_playlists":[]}""")
                url.contains("search.getResults") -> FetchResponse(200, """{"results":[]}""")
                url.contains("playlist.getDetails") -> FetchResponse(200, """{"list":[]}""")
                else -> FetchResponse(200, "{}")
            }
        }

        compose.setContent { TsfApp(controllerOverride = TsfContainer.playerController()) }
        awaitCondition("home-feed visible") {
            runCatching { compose.onNodeWithTag("home-feed").assertExists() }.isSuccess
        }
        compose.onNodeWithTag("home-feed").performScrollToNode(hasTestTag("endless-feed-footer"))
        compose.waitForIdle()
        awaitCondition("first pager album request in flight") { albumPages.get() >= 1 }
        compose.waitForIdle()
        firstAlbumGate.complete(Unit)
        awaitCondition("first pager album batch settled") {
            runCatching { compose.onNodeWithTag("endless-feed-loading").assertDoesNotExist() }.isSuccess
        }
        compose.waitForIdle()
        assertEquals("footer staying visible must not chain batches", 1, albumPages.get())
        compose.onNodeWithTag("home-feed").performScrollToNode(hasTestTag("home-refresh"))
        compose.waitForIdle()
        compose.onNodeWithTag("home-feed").performScrollToNode(hasTestTag("endless-feed-footer"))
        awaitCondition("second pager album request in flight") { albumPages.get() >= 2 }
        compose.waitForIdle()
        awaitCondition("second pager album loading visible") {
            runCatching { compose.onNodeWithTag("endless-feed-loading").assertExists() }.isSuccess
        }
        secondAlbumGate.complete(Unit)
        awaitCondition("second pager album batch settled") {
            runCatching { compose.onNodeWithTag("endless-feed-loading").assertDoesNotExist() }.isSuccess
        }
        compose.waitForIdle()
        assertEquals("pager batches must not grow the editorial cache", editorialRaw, runtime.store.getRaw("tsf.homeFeedCache.v1"))
        val kept = runtime.store.getHomeFeedCache()!!
        assertEquals(listOf("home-alb"), kept.newAlbums.map { it.id })
        assertEquals(listOf("home-feat"), kept.featured.map { it.id })

        val staleAt = System.currentTimeMillis() - 6L * 60L * 60L * 1000L - 60_000L
        val staleRaw = """{"at":$staleAt,"feed":{"newAlbums":[{"id":"stale-alb","title":"Stale Album","artwork":""}],"featured":[]}}"""
        val pagesBeforeStale = albumPages.get()
        runtime.store.putRaw("tsf.homeFeedCache.v1", staleRaw)
        compose.onNodeWithTag("home-feed").performScrollToNode(hasTestTag("home-refresh"))
        compose.waitForIdle()
        compose.onNodeWithTag("home-feed").performScrollToNode(hasTestTag("endless-feed-footer"))
        awaitCondition("pager album batch after stale cache overwrite") {
            albumPages.get() > pagesBeforeStale
        }
        compose.waitForIdle()
        assertEquals("pager batches must not revive stale cache", staleRaw, runtime.store.getRaw("tsf.homeFeedCache.v1"))
        assertNull("stale cache past 6h TTL must stay expired", runtime.store.getHomeFeedCache())
    }

    @Test
    fun shippedTsfAppHydratesHomeFromNetworkAndRendersRealRails() {
        val runtime = TsfContainer.init(app)
        runtime.store.putRaw(OnboardingSpec.DONE_KEY, "1")
        runtime.store.putRaw(WhatsNewSpec.SEEN_KEY, "1")
        runtime.store.putRaw(WhatsNewSpec.DISMISSED_KEY, "1")
        runtime.store.putRaw("${StoreTrustKV.PREFIX}onboardingDone", "true")
        val recent = track("recent-1", "Recent Song", "Noor Ali")
        runtime.store.toggleFavorite(recent)
        runtime.store.pushRecent(recent)
        runtime.store.incrementPlayCount(recent)
        installHomeStub()

        compose.setContent { TsfApp(controllerOverride = TsfContainer.playerController()) }
        awaitCondition("home rails hydrated from network") {
            calls.any { it.contains("content.getCharts") } &&
                runCatching { compose.onNodeWithText("Trending Now").assertExists() }.isSuccess
        }
        assertTrue(calls.any { it.contains("content.getHomepageData") })
        compose.onNodeWithText("Trending Now").assertIsDisplayed()
        compose.onNodeWithText("CHART TRACK ONE").assertExists()
        assertNotNull(runtime.store.getChartsCache(allowStale = true))
        assertNotNull(runtime.store.getHomeFeedCache(allowStale = true))
    }
}
