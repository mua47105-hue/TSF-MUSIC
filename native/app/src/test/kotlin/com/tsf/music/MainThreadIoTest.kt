package com.tsf.music

import android.content.Context
import android.content.SharedPreferences
import android.os.Looper
import com.tsf.music.core.audio.HapticGenreMode
import com.tsf.music.core.audio.HapticSink
import com.tsf.music.core.audio.HapticSpec
import com.tsf.music.core.audio.PlaybackController
import com.tsf.music.core.audio.PlaybackLibraryStore
import com.tsf.music.core.audio.PrefsRawKeyValueStore
import com.tsf.music.core.audio.PrewarmManager
import com.tsf.music.core.audio.PrewarmResolver
import com.tsf.music.core.database.ChartShelf
import com.tsf.music.core.database.DownloadHttp
import com.tsf.music.core.database.DownloadManager
import com.tsf.music.core.database.Downloads
import com.tsf.music.core.database.KeyValueStore
import com.tsf.music.core.database.SqliteTrace
import com.tsf.music.core.database.TsfStore
import com.tsf.music.core.mindbeat.BlockName
import com.tsf.music.core.mindbeat.DayKind
import com.tsf.music.core.mindbeat.ListenRecord
import com.tsf.music.core.mindbeat.SessionRecord
import com.tsf.music.core.model.Collection
import com.tsf.music.core.model.CollectionKind
import com.tsf.music.core.model.ListenGrade
import com.tsf.music.core.model.SourceSurface
import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import com.tsf.music.core.model.recordingKey
import com.tsf.music.core.model.WeeklyCrate
import com.tsf.music.core.network.FetchFn
import com.tsf.music.core.network.FetchResponse
import com.tsf.music.core.network.NetworkRuntime
import com.tsf.music.core.network.NetworkState
import com.tsf.music.core.network.networkStateProvider
import com.tsf.music.core.network.refreshNetworkKindNow
import com.tsf.music.core.network.resetImagePrewarmForTests
import com.tsf.music.feature.ai.DnaWeight
import com.tsf.music.feature.ai.TasteBlend
import java.io.File
import java.io.FileOutputStream
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/**
 * #126 integration lock: blocking SQLite and SharedPreferences-backed store
 * I/O on the shipped app paths must never execute on the Android main looper.
 * The test thread IS the Robolectric main thread, so every traced SQLite query
 * and key/value access reveals whether the production path hopped off Main.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class MainThreadIoTest {

    private class RecordingKV(private val delegate: KeyValueStore) : KeyValueStore {
        val threads = CopyOnWriteArrayList<Thread>()
        val keys = CopyOnWriteArrayList<String>()
        val events = CopyOnWriteArrayList<Pair<Thread, String>>()

        fun clear() {
            threads.clear()
            keys.clear()
            events.clear()
        }

        private fun record(key: String) {
            val thread = Thread.currentThread()
            events.add(thread to key)
            threads.add(thread)
            keys.add(key)
        }

        override fun get(key: String): String? {
            record(key)
            return delegate.get(key)
        }

        override fun set(key: String, value: String) {
            record(key)
            delegate.set(key, value)
        }

        override fun remove(key: String) {
            record(key)
            delegate.remove(key)
        }
    }

    @Before
    fun setUp() {
        SqliteTrace.reset()
        NetworkRuntime.resetForTests()
        TsfContainer.resetForTests()
    }

    @After
    fun tearDown() {
        SqliteTrace.reset()
        NetworkRuntime.fetchImpl = null
        NetworkRuntime.resetForTests()
        TsfContainer.resetForTests()
    }

    private fun deleteDb(path: File) {
        File(path.path).delete()
        File("${path.path}-wal").delete()
        File("${path.path}-shm").delete()
    }

    private fun resetStoreFiles(app: android.app.Application) {
        app.getSharedPreferences("tsf.store.v1", Context.MODE_PRIVATE).edit().clear().commit()
        listOf("appcontent.db", "mindbeat.db", "mindbeat.db-wal", "mindbeat.db-shm").forEach {
            File(app.filesDir, it).delete()
        }
    }

    private fun warmContainerWithRecordingKv(
        app: android.app.Application,
    ): Pair<RecordingKV, TsfContainer.Runtime> {
        resetStoreFiles(app)
        NetworkRuntime.fetchImpl = FetchFn { _, _, _ -> FetchResponse(200, "{}") }
        val kv = RecordingKV(AndroidKeyValueStore(app))
        TsfContainer.keyValueStoreFactory = { kv }
        val runtime = TsfContainer.init(app)
        return kv to runtime
    }

    /**
     * #126: the graph's boot chain resumes on the paused Robolectric main
     * looper and reads the library store; drain it before the test locks the
     * same store from its own runBlocking block.
     */
    private fun awaitAudioBoot(graph: TsfAudioGraph, timeoutMs: Long = 15_000L) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (graph.bootJob.isActive && System.currentTimeMillis() < deadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10L)
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertTrue("audio boot did not complete within ${timeoutMs}ms", graph.bootJob.isCompleted)
    }

    private fun warmedTrack(id: String = "warm-track-1"): Track = Track(
        id = id,
        title = "Warm Song $id",
        artist = "Warm Artist",
        artwork = "",
        duration = 200.0,
        source = TrackSource.SAAVN,
        album = "Warm Album",
    )

    private suspend fun seedStore(store: SqliteLedgerStore) {
        val now = System.currentTimeMillis()
        store.appendListen(
            ListenRecord(
                trackId = "io-track-1",
                artist = "IO Artist",
                title = "IO Song",
                language = "hindi",
                genre = "pop",
                energy = 0.5,
                valence = 0.5,
                sessionId = "io-session-1",
                surface = SourceSurface.USER_QUEUE,
                startedTs = now - 60_000L,
                listenedMs = 180_000.0,
                durationMs = 210_000.0,
                completionRatio = 0.9,
                grade = ListenGrade.COMPLETED,
                wasRecommended = false,
                explorationSlot = false,
            ),
        )
        store.upsertSession(
            SessionRecord(
                id = "io-session-1",
                startTs = now - 600_000L,
                endTs = now - 60_000L,
                daypart = BlockName.NIGHT,
                dayKind = DayKind.WEEKDAY,
                trackCount = 1,
                totalListenMs = 180_000.0,
            ),
        )
    }

    private fun assertOffMain(label: String, threads: List<Thread>, keys: List<String>) {
        val mainThread = Looper.getMainLooper().thread
        assertTrue("thread/key recorder lost sync", threads.size == keys.size)
        val onMain = threads.withIndex()
            .filter { it.value === mainThread }
            .map { keys[it.index] }
        assertTrue("$label ran on the main looper thread: $onMain", onMain.isEmpty())
    }

    @Test
    fun sqliteLedgerStoreRunsEverySqlStatementOffMainLooper() {
        val app = RuntimeEnvironment.getApplication()
        val runtime = TsfContainer.init(app)
        val sqlThreads = CopyOnWriteArrayList<Thread>()
        val sqlQueries = CopyOnWriteArrayList<String>()
        val sqlCount = AtomicInteger()
        SqliteTrace.onQuery = { sql ->
            sqlCount.incrementAndGet()
            sqlThreads.add(Thread.currentThread())
            sqlQueries.add(sql)
        }
        try {
            runBlocking {
                val store = runtime.mindbeat.ledgerStore
                seedStore(store)
                store.setKV("io-key", "io-value")
                assertEquals("io-value", store.getKV<String>("io-key"))
                assertTrue(store.getListens(0L).any { it.trackId == "io-track-1" })
                assertTrue(store.getSessions(0L).any { it.id == "io-session-1" })
                assertTrue(store.getEvents(0L).isEmpty())
            }
        } finally {
            SqliteTrace.reset()
        }
        assertTrue("expected SQLite statements to be traced", sqlCount.get() > 0)
        assertTrue("expected SQLite query text", sqlQueries.isNotEmpty())
        assertOffMain("SqliteLedgerStore SQLite", sqlThreads, sqlQueries)
    }

    @Test
    fun appHydrationLoadersRunStoreAndLedgerIoOffMainLooper() {
        val app = RuntimeEnvironment.getApplication()
        val base = TsfContainer.init(app)
        val kv = RecordingKV(AndroidKeyValueStore(app))
        val store = TsfStore(kv)
        val dbPath = File(app.filesDir, "main-thread-io-loaders.db")
        deleteDb(dbPath)
        val mindbeat = buildTsfMindbeatRuntime(app, store, dbPath = dbPath.absolutePath)
        try {
            runBlocking { seedStore(mindbeat.ledgerStore) }
            kv.threads.clear()
            kv.keys.clear()

            val sqlThreads = CopyOnWriteArrayList<Thread>()
            val sqlQueries = CopyOnWriteArrayList<String>()
            SqliteTrace.onQuery = { sql ->
                sqlThreads.add(Thread.currentThread())
                sqlQueries.add(sql)
            }
            val runtime = TsfContainer.Runtime(
                appContext = app,
                kv = kv,
                store = store,
                content = base.content,
                downloads = base.downloads,
                mindbeat = mindbeat,
                haptics = base.haptics,
            )
            try {
                runBlocking {
                    loadTasteUiState(runtime, dataSaver = false)
                    loadWireSound(runtime)
                    loadStatsUiState(runtime)
                }
            } finally {
                SqliteTrace.reset()
            }
            assertTrue("expected ledger reads during hydration", sqlThreads.isNotEmpty())
            assertOffMain("Taste/Wire/Stats loaders SQLite", sqlThreads, sqlQueries)
            assertTrue("expected store KV I/O during hydration", kv.threads.isNotEmpty())
            assertOffMain("Taste/Wire/Stats loaders store KV", kv.threads, kv.keys)
        } finally {
            mindbeat.close()
            deleteDb(dbPath)
        }
    }

    @Test
    fun pulseRepositoryHydrateHomeRunsStoreIoOffMainLooper() {
        val app = RuntimeEnvironment.getApplication()
        val base = TsfContainer.init(app)
        val kv = RecordingKV(AndroidKeyValueStore(app))
        val store = TsfStore(kv)
        NetworkRuntime.fetchImpl = FetchFn { _, _, _ -> FetchResponse(200, "{}") }
        val repository = TsfPulseRepository(
            store = store,
            content = base.content,
            downloads = base.downloads,
        )
        kv.threads.clear()
        kv.keys.clear()
        val home = runBlocking { repository.hydrateHome() }
        assertNotNull(home)
        assertTrue("expected store I/O during hydrateHome", kv.threads.isNotEmpty())
        assertOffMain("hydrateHome store KV", kv.threads, kv.keys)
    }

    @Test
    fun warmedPulseRepositoryReadPathsRunWithoutMainLooperStoreOrSqliteIo() {
        val app = RuntimeEnvironment.getApplication()
        val (kv, runtime) = warmContainerWithRecordingKv(app)
        val track = warmedTrack()
        runtime.store.toggleFavorite(track)
        runtime.store.pushRecent(track)
        runtime.store.incrementPlayCount(track)
        val playlist = runtime.store.createPlaylist("Offline Crate", listOf(track))
        val downloaded = track.copy(localUri = "/tmp/${track.id}.m4a")
        runtime.store.setDownloadIndex(listOf(downloaded))
        val chartCollection = Collection(
            id = "warm-chart",
            title = "Warm Chart",
            artwork = "",
            kind = CollectionKind.CHART,
        )
        val chartTrack = track.copy(id = "warm-chart-track", title = "Chart Track")
        runtime.store.setChartsCache(listOf(ChartShelf(chartCollection, listOf(chartTrack))))

        runBlocking { TsfContainer.refreshAtBoot() }
        val repository = TsfContainer.pulseRepository()
        assertTrue("boot must warm the cached store snapshot", repository.hasWarmedCacheForTests())

        val main = Looper.getMainLooper().thread
        val sqlThreads = CopyOnWriteArrayList<Thread>()
        SqliteTrace.onQuery = { sqlThreads.add(Thread.currentThread()) }
        try {
            kv.clear()

            val snapshot = repository.snapshot()
            assertEquals(listOf(track.id), snapshot.favorites.map { it.id })
            assertEquals(listOf(track.id), snapshot.recents.map { it.id })
            assertEquals(listOf(playlist.id), snapshot.playlists.map { it.id })
            assertEquals(listOf(downloaded.id), snapshot.downloads.map { it.id })
            assertEquals(downloaded.localUri, snapshot.downloads.single().localUri)
            assertTrue(snapshot.home.popularArtists.any { it.artist == track.artist })
            assertEquals(
                listOf(track.id),
                repository.favoriteTracks(setOf(track.id)).map { it.id },
            )
            assertEquals(
                listOf(track.id),
                repository.tracksForCollection(
                    Collection(
                        id = playlist.id,
                        title = playlist.name,
                        artwork = "",
                        kind = CollectionKind.ALBUM,
                    ),
                ).map { it.id },
            )
            assertEquals(
                listOf(chartTrack.id),
                repository.tracksForCollection(chartCollection).map { it.id },
            )
            // A second read proves no path falls back to read-through.
            repository.snapshot()

            val mainKeys = kv.events.filter { it.first === main }.map { it.second }
            assertTrue("warmed repository reads touched KV on main: $mainKeys", mainKeys.isEmpty())
            assertEquals(
                "warmed repository reads ran SQLite on main",
                0,
                sqlThreads.count { it === main },
            )
        } finally {
            SqliteTrace.reset()
        }
    }

    @Test
    fun warmedPulseRepositoryContentReadsRunWithoutMainLooperSqlite() {
        val app = RuntimeEnvironment.getApplication()
        val (_, runtime) = warmContainerWithRecordingKv(app)
        val track = warmedTrack("content-track")
        runtime.store.toggleFavorite(track)
        val key = recordingKey(track)
        assertNotNull(runtime.content.attachTag(key, 1_000L, "seeded memory"))
        assertNotNull(runtime.content.addBookmark(key, 42_000L, "", 2_000L))

        runBlocking { TsfContainer.refreshAtBoot() }
        val repository = TsfContainer.pulseRepository()
        assertTrue(repository.hasWarmedCacheForTests())

        val main = Looper.getMainLooper().thread
        val sqlThreads = CopyOnWriteArrayList<Thread>()
        SqliteTrace.onQuery = { sqlThreads.add(Thread.currentThread()) }
        try {
            val memories = repository.memories(track)
            val bookmarks = repository.bookmarks(track)
            assertEquals(listOf("seeded memory"), memories.map { it.note })
            assertEquals(listOf(42.0), bookmarks)
            // A second read proves no path falls back to SQLite read-through.
            assertEquals(1, repository.memories(track).size)
            assertEquals(1, repository.bookmarks(track).size)
            assertEquals(
                "warmed content reads ran SQLite on main",
                0,
                sqlThreads.count { it === main },
            )
        } finally {
            SqliteTrace.reset()
        }
    }

    @Test
    fun warmedPulseRepositoryContentMutationsKeepCacheCoherentWithContentStore() {
        val app = RuntimeEnvironment.getApplication()
        val (kv, runtime) = warmContainerWithRecordingKv(app)
        val track = warmedTrack("content-mutation-track")
        runtime.store.toggleFavorite(track)
        runBlocking { TsfContainer.refreshAtBoot() }
        val repository = TsfContainer.pulseRepository()
        assertTrue(repository.hasWarmedCacheForTests())

        val main = Looper.getMainLooper().thread
        val sqlThreads = CopyOnWriteArrayList<Thread>()
        SqliteTrace.onQuery = { sqlThreads.add(Thread.currentThread()) }
        try {
            kv.clear()
            val added = repository.addMemory(track, "first memory")
            assertNotNull(added)
            assertEquals(listOf("first memory"), added!!.map { it.note })
            assertEquals(listOf(42.0), repository.saveBookmark(track, 42.0))
            assertEquals(listOf(42.0, 43.0), repository.saveBookmark(track, 43.0))

            val memories = repository.memories(track)
            assertEquals(1, memories.size)
            assertEquals(0, repository.deleteMemory(track, memories.single().id)!!.size)
            assertEquals(listOf(43.0), repository.deleteBookmark(track, 42.0))
            assertEquals(listOf(43.0), repository.bookmarks(track))
        } finally {
            SqliteTrace.reset()
        }
        val mainQueries = sqlThreads.count { it === main }
        assertEquals("content mutations ran SQLite on main ($mainQueries)", 0, mainQueries)
        assertTrue("expected content mutations to touch SQLite", sqlThreads.isNotEmpty())
        val key = recordingKey(track)
        assertEquals(0, runtime.content.listTags(key).size)
        assertEquals(1, runtime.content.listBookmarks(key).size)
        val mainKeys = kv.events.filter { it.first === main }.map { it.second }
        assertTrue("content mutations touched KV on main: $mainKeys", mainKeys.isEmpty())

        // A freshly warmed repository restores the persisted content rows.
        val fresh = TsfPulseRepository(
            store = runtime.store,
            content = runtime.content,
            downloads = runtime.downloads,
        )
        runBlocking { fresh.warmCache() }
        assertTrue(fresh.memories(track).isEmpty())
        assertEquals(listOf(43.0), fresh.bookmarks(track))
    }

    @Test
    fun warmedPulseRepositoryMutationsKeepCacheCoherentWithStore() {
        val app = RuntimeEnvironment.getApplication()
        val (kv, runtime) = warmContainerWithRecordingKv(app)
        runBlocking { TsfContainer.refreshAtBoot() }
        val repository = TsfContainer.pulseRepository()
        assertTrue(repository.hasWarmedCacheForTests())
        val track = warmedTrack("mutation-track")
        val main = Looper.getMainLooper().thread
        kv.clear()

        val first = repository.createPlaylist("Drive")!!
        assertTrue(repository.renamePlaylist(first.id, "Night Drive"))
        val withTracks = repository.createPlaylist("Crate", listOf(track))!!
        assertTrue(repository.setPlaylistPinned(withTracks.id, true))
        assertTrue(repository.removeTrackFromPlaylist(withTracks.id, track.id))
        assertTrue(repository.deletePlaylist(first.id))

        val cached = repository.snapshot().playlists
        val mainKeys = kv.events.filter { it.first === main }.map { it.second }
        assertTrue("playlist CRUD touched KV on main: $mainKeys", mainKeys.isEmpty())
        assertTrue("expected playlist CRUD to touch KV", kv.events.isNotEmpty())
        val persisted = runtime.store.getPlaylists()
        assertEquals(persisted, cached)
        assertEquals(listOf(withTracks.id), cached.map { it.id })
        assertNotNull(cached.single().pinnedAt)
        assertTrue(cached.single().tracks.isEmpty())
    }

    @Test
    fun warmedPulseRepositoryDownloadRunsHttpAndStoreIoOffMainLooper() {
        val app = RuntimeEnvironment.getApplication()
        val (kv, runtime) = warmContainerWithRecordingKv(app)
        val downloadThreads = CopyOnWriteArrayList<Thread>()
        val writes = CopyOnWriteArrayList<String>()
        val http = DownloadHttp { url, target, onProgress ->
            downloadThreads.add(Thread.currentThread())
            writes.add(url)
            FileOutputStream(target).use { it.write(byteArrayOf(1, 2, 3, 4)) }
            onProgress(1f)
            200
        }
        val downloads = DownloadManager(app.filesDir.absolutePath, runtime.store, http)
        val repository = TsfPulseRepository(
            store = runtime.store,
            content = runtime.content,
            downloads = downloads,
            downloadLocalPath = { id ->
                Downloads.localPathFor(app.filesDir.absolutePath, id)
            },
        )
        runBlocking { repository.warmCache() }
        assertTrue(repository.hasWarmedCacheForTests())
        val track = warmedTrack("download-offmain").copy(streamUrl = "https://example.invalid/song.m4a")
        val main = Looper.getMainLooper().thread
        kv.clear()

        assertTrue(runBlocking { repository.downloadTrack(track) })

        assertEquals(listOf(track.streamUrl), writes)
        assertTrue("download HTTP ran on main", downloadThreads.none { it === main })
        val mainKeys = kv.events.filter { it.first === main }.map { it.second }
        assertTrue("download store writes touched KV on main: $mainKeys", mainKeys.isEmpty())
        assertTrue("expected download to persist the index", kv.events.isNotEmpty())
        val snapshot = repository.snapshot()
        assertEquals(listOf(track.id), snapshot.downloads.map { it.id })
        assertTrue(File(snapshot.downloads.single().localUri).exists())
    }

    @Test
    fun pulseRepositorySuspendDownloadDoesNotBlockCallerWhileHttpInFlight() {
        val app = RuntimeEnvironment.getApplication()
        val (kv, runtime) = warmContainerWithRecordingKv(app)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val downloadThread = AtomicReference<Thread>()
        val http = DownloadHttp { _, target, onProgress ->
            downloadThread.set(Thread.currentThread())
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS)) { "test never released blocking HTTP" }
            FileOutputStream(target).use { it.write(byteArrayOf(7, 6, 5, 4)) }
            onProgress(1f)
            200
        }
        val downloads = DownloadManager(app.filesDir.absolutePath, runtime.store, http)
        val repository = TsfPulseRepository(
            store = runtime.store,
            content = runtime.content,
            downloads = downloads,
            downloadLocalPath = { id -> Downloads.localPathFor(app.filesDir.absolutePath, id) },
        )
        runBlocking { repository.warmCache() }
        val main = Looper.getMainLooper().thread
        kv.clear()
        val track = warmedTrack("download-suspend").copy(streamUrl = "https://example.invalid/long.m4a")
        val callerExecutor = Executors.newSingleThreadExecutor()
        val callerDispatcher = callerExecutor.asCoroutineDispatcher()
        try {
            val callerThread = AtomicReference<Thread>()
            val result = CompletableDeferred<Boolean>()
            val job = CoroutineScope(SupervisorJob() + callerDispatcher).launch {
                callerThread.set(Thread.currentThread())
                result.complete(repository.downloadTrack(track))
            }
            assertTrue("download HTTP never started", entered.await(5, TimeUnit.SECONDS))
            // The single caller thread must be free again while the HTTP body is still blocked.
            val ping = CompletableDeferred<Unit>()
            CoroutineScope(SupervisorJob() + callerDispatcher).launch { ping.complete(Unit) }
            runBlocking { withTimeout(2_000) { ping.await() } }
            assertFalse("download returned before HTTP completed", result.isCompleted)
            assertNotSame(callerThread.get(), downloadThread.get())
            assertNotSame(main, downloadThread.get())
            assertTrue("download store writes touched KV on main", kv.events.none { it.first === main })
            release.countDown()
            assertTrue(runBlocking { withTimeout(5_000) { result.await() } })
            runBlocking { job.join() }
            val snapshot = repository.snapshot()
            assertEquals(listOf(track.id), snapshot.downloads.map { it.id })
            assertTrue(kv.events.isNotEmpty())
        } finally {
            release.countDown()
            callerDispatcher.close()
            callerExecutor.shutdownNow()
        }
    }

    @Test
    fun warmedPulseRepositoryFollowsAudioLibraryAndMindbeatExternalWrites() {
        val app = RuntimeEnvironment.getApplication()
        val (kv, runtime) = warmContainerWithRecordingKv(app)
        val seeded = warmedTrack("seeded-favorite")
        runtime.store.toggleFavorite(seeded)
        runBlocking { TsfContainer.refreshAtBoot() }
        val repository = TsfContainer.pulseRepository()
        assertTrue(repository.hasWarmedCacheForTests())

        val graph = TsfContainer.audioGraph()
        awaitAudioBoot(graph)
        val libraryField = PlaybackController::class.java
            .getDeclaredField("library")
            .apply { isAccessible = true }
        val library = libraryField.get(graph.audio) as PlaybackLibraryStore

        val audioTrack = warmedTrack("audio-track")
        val main = Looper.getMainLooper().thread
        kv.clear()
        runBlocking {
            library.toggleFavorite(audioTrack)
            library.pushRecent(audioTrack)
            library.incrementPlayCount(audioTrack)
        }
        val mainKeys = kv.events.filter { it.first === main }.map { it.second }
        assertTrue("audio writes refreshed container KV on main: $mainKeys", mainKeys.isEmpty())

        val afterAudio = repository.snapshot()
        assertEquals(listOf(audioTrack.id, seeded.id), afterAudio.favorites.map { it.id })
        assertEquals(audioTrack.id, afterAudio.recents.first().id)
        assertTrue(afterAudio.home.popularArtists.any { it.artist == audioTrack.artist })

        // Mindbeat lazy favorite-genre backfill writes TsfStore directly.
        runtime.mindbeat.mindbeat.onFavoriteGenreBackfill?.invoke(audioTrack.id, "pop")
        kv.clear()
        val afterGenre = repository.snapshot()
        assertEquals("pop", afterGenre.favorites.first { it.id == audioTrack.id }.genre)
        assertTrue(kv.events.none { it.first === main })

        // Mindbeat weekly crate cache writes flow through the runtime observer.
        val crate = WeeklyCrate(
            id = "weekly-warm",
            title = "The Weekly Crate",
            subtitle = "3 songs picked for your week",
            artwork = "",
            tracks = listOf(audioTrack),
            weekKey = "2026-W52",
        )
        runtime.mindbeat.onWeeklyCratePersisted?.invoke(crate)
        kv.clear()
        val afterCrate = repository.snapshot()
        assertEquals(crate, afterCrate.home.weeklyCrate)
        assertTrue(kv.events.none { it.first === main })

        // Onboarding/reset name mirrors update the warmed snapshot immediately.
        repository.updateCachedUserName("Meera")
        assertEquals("Meera", repository.snapshot().home.userName)
        repository.updateCachedUserName(null)
        assertEquals("Reader", repository.snapshot().home.userName)
    }

    @Test
    fun warmedPlaylistPinPreservesDirectStoreWritesAndKeepsCacheCoherent() {
        val app = RuntimeEnvironment.getApplication()
        val (_, runtime) = warmContainerWithRecordingKv(app)
        runBlocking { TsfContainer.refreshAtBoot() }
        val repository = TsfContainer.pulseRepository()
        assertTrue(repository.hasWarmedCacheForTests())

        val existing = repository.createPlaylist("Existing Crate")!!
        val blendTrack = warmedTrack("blend-track")
        // Taste DNA Blend writes directly through TsfStore, bypassing the
        // repository and its warmed playlist cache.
        val blend = runtime.store.createPlaylist("Taste DNA Blend · Dec 28", listOf(blendTrack))

        assertFalse(repository.setPlaylistPinned("missing-playlist", true))
        assertTrue(repository.setPlaylistPinned(existing.id, true))

        val persistedPinned = runtime.store.getPlaylists()
        assertTrue("pin must preserve direct-store blend", persistedPinned.any { it.id == blend.id })
        val pinnedRow = persistedPinned.first { it.id == existing.id }
        assertNotNull(pinnedRow.pinnedAt)
        assertEquals(persistedPinned, repository.snapshot().playlists)

        assertTrue(repository.setPlaylistPinned(existing.id, false))
        val persistedUnpinned = runtime.store.getPlaylists()
        assertTrue("unpin must preserve direct-store blend", persistedUnpinned.any { it.id == blend.id })
        assertEquals(persistedUnpinned, repository.snapshot().playlists)
        assertEquals(null, persistedUnpinned.first { it.id == existing.id }.pinnedAt)
    }

    @Test
    fun tasteBlendPersistencePublishesWarmedCacheEvenWhenCallerCancelled() {
        val app = RuntimeEnvironment.getApplication()
        val (_, runtime) = warmContainerWithRecordingKv(app)
        runBlocking { TsfContainer.refreshAtBoot() }
        val repository = TsfContainer.pulseRepository()
        assertTrue(repository.hasWarmedCacheForTests())

        val track = warmedTrack("blend-cancelled-track")
        val blend = TasteBlend(
            shared = listOf(DnaWeight(name = "Warm Artist", weight = 1.0)),
            bridge = emptyList(),
            energy = 0.5,
            valence = 0.5,
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        lateinit var job: Job
        job = scope.launch(start = CoroutineStart.LAZY) {
            runCatching {
                saveTasteBlendPlaylist(
                    blend = blend,
                    store = runtime.store,
                    searchArtist = { _, _ ->
                        // Cancel the caller while resolution is still on the
                        // stack: persistence and cache publication must still
                        // complete as one non-cancellable unit.
                        job.cancel()
                        listOf(track)
                    },
                    onPlaylistPersisted = { repository.notePersistedPlaylist(it) },
                )
            }
        }
        runBlocking {
            job.start()
            job.join()
        }
        assertTrue("caller job should be cancelled", job.isCancelled)

        val persisted = runtime.store.getPlaylists()
        val saved = persisted.firstOrNull { it.name.startsWith("Taste DNA Blend") }
        assertNotNull("blend playlist must be persisted", saved)
        assertTrue(saved!!.tracks.any { it.id == track.id })
        assertTrue(
            "warmed snapshot must include the persisted blend",
            repository.snapshot().playlists.any { it.id == saved.id },
        )
    }

    @Test
    fun hapticsSettersPersistOffMainLooper() {
        val app = RuntimeEnvironment.getApplication()
        val kv = RecordingKV(AndroidKeyValueStore(app))
        val store = TsfStore(kv)
        val sink = object : HapticSink {
            override suspend fun fire(spec: HapticSpec) = Unit
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val host = TsfHapticsRuntime(store, sink, scope)
        try {
            host.hydrate()
            kv.threads.clear()
            kv.keys.clear()
            host.setReducedHaptics(true)
            assertEquals(HapticGenreMode.UNIFORM, host.cycleGenreMode())
            val observer = TsfStore(AndroidKeyValueStore(app))
            val deadline = System.currentTimeMillis() + 3_000L
            while (
                !(observer.getReducedHaptics() && observer.getHapticGenreMode() == "uniform") &&
                System.currentTimeMillis() < deadline
            ) {
                Thread.sleep(5L)
            }
            assertTrue(observer.getReducedHaptics())
            assertEquals("uniform", observer.getHapticGenreMode())
            assertTrue("expected persisted haptic KV writes", kv.keys.isNotEmpty())
            assertOffMain("haptics persistence KV", kv.threads.toList(), kv.keys.toList())
            observer.setReducedHaptics(false)
            observer.setHapticGenreMode("auto")
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun audioGraphPrewarmGateReadsCachedDataSaverNotStoreOnMainLooper() {
        val app = RuntimeEnvironment.getApplication()
        val delegate = AndroidKeyValueStore(app)
        // Seed persistence and prove the real container boot hydrates the cache.
        TsfStore(delegate).setDataSaver(true)
        val kv = RecordingKV(delegate)
        TsfContainer.keyValueStoreFactory = { kv }
        try {
            TsfContainer.init(app)
            assertTrue("container boot must hydrate the data saver cache", NetworkRuntime.dataSaverActive)

            networkStateProvider = { NetworkState("CELLULAR") }
            refreshNetworkKindNow(force = true)

            val graph = TsfContainer.audioGraph()
            val prewarm = PlaybackController::class.java
                .getDeclaredField("prewarm")
                .apply { isAccessible = true }
                .get(graph.audio) as PrewarmManager
            // Deterministic stub resolver: proves gate entry without real network work.
            prewarm.setPrewarmResolver(PrewarmResolver { null })

            val queue = listOf(
                Track(
                    id = "gate-active",
                    title = "Gate Active",
                    artist = "Artist",
                    artwork = "",
                    duration = 30.0,
                    source = TrackSource.SAAVN,
                    streamUrl = "https://example.test/active.m4a",
                ),
                Track(
                    id = "gate-next",
                    title = "Gate Next",
                    artist = "Artist",
                    artwork = "",
                    duration = 30.0,
                    source = TrackSource.YOUTUBE,
                    streamUrl = "https://example.test/next.m4a",
                ),
            )
            runBlocking {
                graph.engine.setQueue(queue, 0)
            }

            // Exercise only the synchronous Main-thread graph prewarm path.
            val controller = graph.audio
            kv.events.clear()
            runBlocking {
                assertTrue(NetworkRuntime.dataSaverActive)
                controller.primeWave1("gate-active")
                assertEquals(
                    "data-saver on cellular must block ahead prewarm",
                    0,
                    prewarm.prewarmSize(),
                )

                NetworkRuntime.dataSaverActive = false
                prewarm.resetPrewarm()
                controller.primeWave1("gate-active")
                assertEquals(
                    "clearing the cached flag must open the cellular prewarm gate",
                    1,
                    prewarm.prewarmSize(),
                )

                NetworkRuntime.dataSaverActive = true
                prewarm.resetPrewarm()
                controller.primeWave1("gate-active")
                assertEquals(
                    "restoring the cached flag must close the gate again",
                    0,
                    prewarm.prewarmSize(),
                )

                val main = Looper.getMainLooper().thread
                val mainKeys = kv.events
                    .filter { it.first === main }
                    .map { it.second }
                assertTrue(
                    "audio prewarm data-saver gate accessed KV on the main looper: $mainKeys",
                    mainKeys.isEmpty(),
                )
            }
        } finally {
            networkStateProvider = null
            resetImagePrewarmForTests()
            TsfStore(delegate).setDataSaver(false)
        }
    }

    @Test
    fun audioPrefsStoreRunsReadsAndWritesOffMainLooper() {
        val app = RuntimeEnvironment.getApplication()
        val prefs = app.getSharedPreferences("audio-io-prefs", Context.MODE_PRIVATE)
        val threads = CopyOnWriteArrayList<Thread>()
        val raw = PrefsRawKeyValueStore(recordingPreferences(prefs, threads))
        runBlocking {
            raw.setRaw("audio-io-key", "audio-io-value")
            assertEquals("audio-io-value", raw.getRaw("audio-io-key"))
        }
        assertTrue("expected SharedPreferences access to be traced", threads.size >= 2)
        val main = Looper.getMainLooper().thread
        val onMain = threads.count { it === main }
        assertEquals("SharedPreferences I/O ran $onMain times on the main looper thread", 0, onMain)
    }

    private fun recordingPreferences(
        delegate: SharedPreferences,
        threads: MutableList<Thread>,
    ): SharedPreferences {
        val handler = java.lang.reflect.InvocationHandler { proxy, method, args ->
            if (method.declaringClass == Any::class.java) {
                method.invoke(proxy, *(args ?: emptyArray<Any?>()))
            } else {
                threads.add(Thread.currentThread())
                if (method.name == "edit") {
                    val editor = delegate.edit()
                    Proxy.newProxyInstance(
                        SharedPreferences.Editor::class.java.classLoader,
                        arrayOf(SharedPreferences.Editor::class.java),
                    ) { editorProxy, editorMethod, editorArgs ->
                        if (editorMethod.declaringClass == Any::class.java) {
                            editorMethod.invoke(editorProxy, *(editorArgs ?: emptyArray<Any?>()))
                        } else {
                            threads.add(Thread.currentThread())
                            val result = editorMethod.invoke(editor, *(editorArgs ?: emptyArray<Any?>()))
                            if (result === editor) editorProxy else result
                        }
                    }
                } else {
                    method.invoke(delegate, *(args ?: emptyArray<Any?>()))
                }
            }
        }
        return Proxy.newProxyInstance(
            SharedPreferences::class.java.classLoader,
            arrayOf(SharedPreferences::class.java),
            handler,
        ) as SharedPreferences
    }
}
