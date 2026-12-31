package com.tsf.music

import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import com.tsf.music.core.database.DownloadHttp
import com.tsf.music.core.database.DownloadManager
import com.tsf.music.core.model.Collection
import com.tsf.music.core.model.CollectionKind
import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import com.tsf.music.core.network.FetchFn
import com.tsf.music.core.network.FetchResponse
import com.tsf.music.core.network.NetworkRuntime
import com.tsf.music.core.model.TopArtist as DemoCatalogArtist
import com.tsf.music.feature.core.ArtworkPixelSource
import com.tsf.music.feature.core.DemoCatalog
import com.tsf.music.feature.core.PaletteExtractor
import com.tsf.music.feature.core.PixelImage
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * #34 app integration: the shipped `TsfApp` injects a repository over the real
 * `TsfStore`, `ContentStore`, `DownloadManager` and `PaletteExtractor`, so
 * persisted rows survive repository/app recreation instead of living in
 * transient `PulseApp` maps.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TsfPulseRepositoryTest {

    @get:Rule
    val compose = createComposeRule()

    private val app get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        NetworkRuntime.resetForTests()
        NetworkRuntime.fetchImpl = FetchFn { _, _, _ -> FetchResponse(200, "{}") }
        TsfContainer.resetForTests()
        TsfContainer.init(app)
    }

    @After
    fun tearDown() {
        NetworkRuntime.resetForTests()
        TsfContainer.resetForTests()
    }

    private fun hostTrack(id: String = "host-track-1") = Track(
        id = id,
        title = "Baarish Aaye",
        artist = "Noor Ali",
        artwork = "https://example.test/art/$id.jpg",
        duration = 241.0,
        source = TrackSource.SAAVN,
        album = "Monsoon Tapes",
        previewUrl = "https://example.test/audio/$id.m4a",
    )

    private fun repository(
        runtime: TsfContainer.Runtime = TsfContainer.get(),
        downloads: DownloadManager = runtime.downloads,
        source: ArtworkPixelSource = ArtworkPixelSource { null },
    ) = TsfPulseRepository(
        store = runtime.store,
        content = runtime.content,
        downloads = downloads,
        paletteExtractor = PaletteExtractor(source),
    )

    @Test
    fun emptyStoreSnapshotRendersHonestEmptyShellWithZeroDemoCatalogRows() {
        val repository = repository()
        val snapshot = repository.snapshot()

        // #34 — empty persisted stores must NOT fall back to DemoCatalog:
        // every rail is honestly empty instead of showing demo rows.
        assertTrue(snapshot.catalogTracks.isEmpty())
        assertTrue(snapshot.playlists.isEmpty())
        assertTrue(snapshot.recents.isEmpty())
        assertTrue(snapshot.favorites.isEmpty())
        assertTrue(snapshot.downloads.isEmpty())
        assertTrue(snapshot.crates.orEmpty().isEmpty())
        assertTrue(snapshot.artistAlbums.isEmpty())
        assertTrue(snapshot.home.trending.isEmpty())
        assertTrue(snapshot.home.charts.isEmpty())
        assertTrue(snapshot.home.popularArtists.isEmpty())
        assertTrue(snapshot.home.favorites.isEmpty())
        assertTrue(snapshot.home.weeklyCrate == null)
        assertEquals("liked", snapshot.likedCollection.id)
        assertEquals("Liked Songs", snapshot.likedCollection.title)

        // No demo track id or title leaks anywhere in the snapshot.
        val demoIds = DemoCatalog.tracks.map { it.id }.toSet()
        val demoTitles = DemoCatalog.tracks.map { it.title }.toSet()
        val everyTrack = snapshot.home.trending + snapshot.home.recents + snapshot.home.favorites +
            snapshot.catalogTracks + snapshot.downloads + snapshot.playlists.flatMap { it.tracks } +
            snapshot.crates.orEmpty().flatMap { it.tracks }
        assertTrue(everyTrack.none { it.id in demoIds })
        assertTrue(everyTrack.none { it.title in demoTitles })
        assertTrue(snapshot.home.popularArtists.none { it.artist in DemoCatalog.homeData.popularArtists.map(DemoCatalogArtist::artist) })
    }

    @Test
    fun shippedAppRendersZeroDemoCatalogRowsOnAnEmptyRealStore() {
        compose.setContent { TsfApp(controllerOverride = TsfContainer.playerController()) }
        compose.waitForIdle()

        // The shipped Home surface must show real (empty) state, never any
        // of the 8 hardcoded DemoCatalog titles.
        DemoCatalog.tracks.forEach { demo ->
            compose.onNodeWithText(demo.title).assertDoesNotExist()
        }
        // Demo chart/crate titles must not appear either.
        DemoCatalog.charts.forEach { chart ->
            compose.onNodeWithText(chart.title).assertDoesNotExist()
        }
        compose.onNodeWithText("The Weekly Crate").assertDoesNotExist()
    }

    @Test
    fun repositoryPersistsPlaylistsLikesMemoriesBookmarksDownloadsAndPalette() {
        val runtime = TsfContainer.get()
        val track = hostTrack()
        val writes = ArrayList<String>()
        val fakeDownload = DownloadHttp { url, target, onProgress ->
            writes.add(url)
            FileOutputStream(target).use { it.write(byteArrayOf(1, 2, 3, 4)) }
            onProgress(1f)
            200
        }
        val downloads = DownloadManager(app.filesDir.absolutePath, runtime.store, fakeDownload)
        val solid = PixelImage(
            width = 1,
            height = 1,
            rgba = byteArrayOf(255.toByte(), 0, 0, 255.toByte()),
        )
        var paletteCalls = 0
        val first = repository(
            runtime = runtime,
            downloads = downloads,
            source = ArtworkPixelSource { paletteCalls += 1; solid },
        )

        val created = first.createPlaylist("Night Drive")
        assertNotNull(created)
        assertTrue(first.renamePlaylist(created!!.id, "Night Drive II"))
        assertTrue(first.setPlaylistPinned(created.id, true))
        assertFalse(first.removeTrackFromPlaylist(created.id, "missing"))
        assertFalse(first.createPlaylist("   ") != null)
        assertTrue(runtime.store.toggleFavorite(track).let { it })
        assertEquals(listOf(track.id), first.favoriteTracks(setOf(track.id)).map { it.id })

        val memories = first.addMemory(track.id, "rain on the window")
        assertNotNull(memories)
        assertEquals(1, memories!!.size)
        assertFalse(first.addMemory(track.id, "  ") != null)
        val bookmarks = first.saveBookmark(track.id, 42.0)
        assertNotNull(bookmarks)
        assertEquals(listOf(42.0), bookmarks!!.map { Math.round(it * 100.0) / 100.0 })
        assertEquals(2, first.saveBookmark(track.id, 43.0)?.size)

        assertTrue(runBlocking { first.downloadTrack(track) })
        assertTrue(File(downloads.localPathForForTest(track.id)).exists())
        assertEquals(1, writes.size)
        val palette = runBlocking { first.paletteFor(track.id, track.artwork) }
        assertNotNull(palette)
        assertEquals(1, paletteCalls)

        // Fresh repository over the same real stores restores every mutation.
        val second = repository(runtime = runtime, downloads = downloads)
        val snapshot = second.snapshot()
        val restored = snapshot.playlists.single { it.id == created.id }
        assertEquals("Night Drive II", restored.name)
        assertNotNull(restored.pinnedAt)
        assertEquals(listOf(track.id), snapshot.favorites.map { it.id })
        assertEquals(listOf(track.id), snapshot.downloads.map { it.id })
        assertTrue(snapshot.catalogTracks.any { it.id == track.id })
        assertEquals("rain on the window", second.memories(track.id).single().note)
        assertEquals(2, second.bookmarks(track.id).size)
        assertEquals(listOf(42.0, 43.0), second.bookmarks(track.id).map { Math.round(it * 10.0) / 10.0 })

        assertEquals(0, second.deleteMemory(track.id, second.memories(track.id).single().id)!!.size)
        assertEquals(1, second.deleteBookmark(track.id, 42.0)!!.size)
        assertTrue(second.deletePlaylist(created.id))
        assertTrue(runtime.store.getPlaylists().none { it.id == created.id })
    }

    @Test
    fun savedWirePlaylistPersistsTracksAndAppearsInFreshSnapshot() {
        val track = hostTrack("wire-saved-1")
        val first = repository()
        val created = first.createPlaylist("Wire Dispatch", listOf(track))
        assertNotNull(created)
        assertEquals(listOf("wire-saved-1"), created!!.tracks.map { it.id })

        val second = repository()
        val restored = second.snapshot().playlists.single { it.id == created.id }
        assertEquals("Wire Dispatch", restored.name)
        assertEquals(listOf("wire-saved-1"), restored.tracks.map { it.id })
    }

    @Test
    fun refreshCatalogIndexWaitsOnTheSharedRepositoryLock() {
        val runtime = TsfContainer.get()
        val track = hostTrack("lock-track")
        runtime.store.toggleFavorite(track)
        val repo = repository(runtime = runtime)
        assertTrue(repo.snapshot().catalogTracks.any { it.id == track.id })
        val lockField = TsfPulseRepository::class.java.getDeclaredField("lock").apply { isAccessible = true }
        val knownField = TsfPulseRepository::class.java.getDeclaredField("knownTracks").apply { isAccessible = true }
        val lock = lockField.get(repo)!!
        val started = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>(null)
        val worker = Thread({
            started.countDown()
            try {
                repo.createPlaylist("Lock Discipline")
            } catch (t: Throwable) {
                failure.set(t)
            } finally {
                finished.countDown()
            }
        }, "pulse-refresh-lock-probe")
        try {
            synchronized(lock) {
                val iterator = (knownField.get(repo) as Map<*, *>).keys.iterator()
                assertTrue(iterator.hasNext())
                worker.start()
                assertTrue(started.await(2, TimeUnit.SECONDS))
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                while (
                    System.nanoTime() < deadline &&
                    finished.count > 0 &&
                    worker.state != Thread.State.BLOCKED
                ) {
                    Thread.sleep(5)
                }
                // The old @Synchronized(this) refresh completed while `lock`
                // was held; the fixed refresh must block on the shared lock.
                assertEquals("refreshCatalogIndex must wait for the shared repository lock", 1L, finished.count)
                assertEquals(Thread.State.BLOCKED, worker.state)
                // Iterating the catalog while the lock is held stays safe.
                assertNotNull(iterator.next())
            }
            assertTrue(finished.await(5, TimeUnit.SECONDS))
            worker.join(5_000)
            assertFalse(worker.isAlive)
            assertTrue("createPlaylist failed: ${failure.get()}", failure.get() == null)
            assertTrue(repo.snapshot().playlists.any { it.name == "Lock Discipline" })
        } finally {
            if (worker.isAlive) worker.join(5_000)
        }
    }

    @Test
    fun concurrentSnapshotFavoriteAndCollectionMutationsNeverThrowOrDropCatalogRows() {
        val runtime = TsfContainer.get()
        val seeded = (0 until 12).map { hostTrack("race-$it") }
        seeded.forEach { runtime.store.toggleFavorite(it) }
        val repo = repository(runtime = runtime)
        val failures = ConcurrentLinkedQueue<Throwable>()
        val start = CountDownLatch(1)
        val done = CountDownLatch(4)
        val collection = Collection(
            id = "artist-race",
            title = "Race Artist",
            artwork = "",
            kind = CollectionKind.ARTIST,
        )
        val extra = hostTrack("race-extra")
        val workers = listOf(
            Thread {
                try {
                    start.await()
                    repeat(80) { i ->
                        val snap = repo.snapshot()
                        assertTrue(snap.catalogTracks.isNotEmpty())
                        assertTrue(snap.catalogTracks.any { it.id == "race-${i % 12}" })
                    }
                } catch (t: Throwable) {
                    failures.add(t)
                } finally {
                    done.countDown()
                }
            },
            Thread {
                try {
                    start.await()
                    repeat(120) { repo.favoriteTracks(seeded.map { it.id }.toSet()) }
                } catch (t: Throwable) {
                    failures.add(t)
                } finally {
                    done.countDown()
                }
            },
            Thread {
                try {
                    start.await()
                    repeat(120) { i ->
                        repo.cacheCollectionTracks(collection, listOf(extra.copy(id = "race-cache-$i")))
                    }
                } catch (t: Throwable) {
                    failures.add(t)
                } finally {
                    done.countDown()
                }
            },
            Thread {
                try {
                    start.await()
                    repeat(80) { repo.snapshot() }
                } catch (t: Throwable) {
                    failures.add(t)
                } finally {
                    done.countDown()
                }
            },
        )
        workers.forEach { it.start() }
        start.countDown()
        assertTrue(done.await(30, TimeUnit.SECONDS))
        workers.forEach { it.join(5_000) }
        assertTrue("concurrent repository access failed: ${failures.peek()}", failures.isEmpty())
        val finalIds = repo.snapshot().catalogTracks.map { it.id }.toSet()
        assertTrue(finalIds.containsAll(seeded.map { it.id }))
    }

    @Test
    fun shippedAppLibraryReadsAndWritesPersistedPlaylists() {
        val runtime = TsfContainer.get()
        val seeded = runtime.store.createPlaylist("Persisted Crate", listOf(hostTrack()))
        compose.setContent { TsfApp(controllerOverride = TsfContainer.playerController()) }

        compose.onNodeWithTag("tab-library").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("library-list")
            .performScrollToNode(hasTestTag("library-item-${seeded.id}"))
        compose.onNodeWithTag("library-item-${seeded.id}").assertExists()

        compose.onNodeWithTag("library-list").performScrollToIndex(0)
        compose.onNodeWithTag("library-create-btn").performClick()
        compose.onNodeWithTag("library-dialog-input").performTextInput("Road Trip")
        compose.onNodeWithTag("library-dialog-confirm").performClick()
        compose.waitForIdle()
        val created = runtime.store.getPlaylists().single { it.name == "Road Trip" }
        compose.onNodeWithTag("library-list")
            .performScrollToNode(hasTestTag("library-item-${created.id}"))
        compose.onNodeWithTag("library-item-${created.id}").assertExists()
    }
}

/** Real download path used by production [DownloadManager]. */
private fun DownloadManager.localPathForForTest(trackId: String): String {
    val dir = File(RuntimeEnvironment.getApplication().filesDir, "tsf-downloads")
    return File(dir, trackId.replace(Regex("[^a-zA-Z0-9_-]"), "_") + ".m4a").absolutePath
}
