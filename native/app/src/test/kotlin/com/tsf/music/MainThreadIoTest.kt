package com.tsf.music

import android.os.Looper
import com.tsf.music.core.database.KeyValueStore
import com.tsf.music.core.database.SqliteTrace
import com.tsf.music.core.database.TsfStore
import com.tsf.music.core.mindbeat.BlockName
import com.tsf.music.core.mindbeat.DayKind
import com.tsf.music.core.mindbeat.ListenRecord
import com.tsf.music.core.mindbeat.SessionRecord
import com.tsf.music.core.model.ListenGrade
import com.tsf.music.core.model.SourceSurface
import com.tsf.music.core.network.FetchFn
import com.tsf.music.core.network.FetchResponse
import com.tsf.music.core.network.NetworkRuntime
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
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

        private fun record(key: String) {
            threads.add(Thread.currentThread())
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
}
