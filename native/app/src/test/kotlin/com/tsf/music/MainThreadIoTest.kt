package com.tsf.music

import android.content.Context
import android.content.SharedPreferences
import android.os.Looper
import com.tsf.music.core.audio.HapticGenreMode
import com.tsf.music.core.audio.HapticSink
import com.tsf.music.core.audio.HapticSpec
import com.tsf.music.core.audio.PlaybackController
import com.tsf.music.core.audio.PrefsRawKeyValueStore
import com.tsf.music.core.audio.PrewarmManager
import com.tsf.music.core.audio.PrewarmResolver
import com.tsf.music.core.database.KeyValueStore
import com.tsf.music.core.database.SqliteTrace
import com.tsf.music.core.database.TsfStore
import com.tsf.music.core.mindbeat.BlockName
import com.tsf.music.core.mindbeat.DayKind
import com.tsf.music.core.mindbeat.ListenRecord
import com.tsf.music.core.mindbeat.SessionRecord
import com.tsf.music.core.model.ListenGrade
import com.tsf.music.core.model.SourceSurface
import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import com.tsf.music.core.network.FetchFn
import com.tsf.music.core.network.FetchResponse
import com.tsf.music.core.network.NetworkRuntime
import com.tsf.music.core.network.NetworkState
import com.tsf.music.core.network.networkStateProvider
import com.tsf.music.core.network.refreshNetworkKindNow
import com.tsf.music.core.network.resetImagePrewarmForTests
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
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
