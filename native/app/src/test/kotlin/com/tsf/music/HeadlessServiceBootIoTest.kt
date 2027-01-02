package com.tsf.music

import android.content.Context
import android.os.Looper
import com.tsf.music.core.audio.MindbeatPlaybackAdapter
import com.tsf.music.core.audio.NullPlaybackMindbeat
import com.tsf.music.core.audio.PlaybackEngineGraph
import com.tsf.music.core.audio.PlaybackMindbeatProvider
import com.tsf.music.core.audio.PlaybackService
import com.tsf.music.core.audio.PlaybackServiceLogic
import com.tsf.music.core.database.SqliteTrace
import com.tsf.music.core.network.NetworkRuntime
import com.tsf.music.core.network.resetImagePrewarmForTests
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/**
 * #126: a headless PlaybackService boot (no TsfContainer.init) must resolve
 * the app-installed MINDBEAT runtime off the Android main looper. Building
 * the runtime opens mindbeat.db and runs schema/index-migration SQL, which
 * previously happened synchronously inside PlaybackService.onCreate on Main.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class HeadlessServiceBootIoTest {
    private val app get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        TsfContainer.resetForTests()
        TsfMindbeat.resetForTests()
        PlaybackEngineGraph.resetForTests()
        NetworkRuntime.resetForTests()
        resetImagePrewarmForTests()
        SqliteTrace.reset()
        val prefs = app.getSharedPreferences("tsf.store.v1", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        deleteMindbeatDb()
    }

    @After
    fun tearDown() {
        SqliteTrace.reset()
        PlaybackEngineGraph.resetForTests()
        PlaybackMindbeatProvider.install { context -> TsfMindbeat.get(context).playback }
        TsfMindbeat.resetForTests()
        TsfContainer.resetForTests()
        NetworkRuntime.resetForTests()
        resetImagePrewarmForTests()
        deleteMindbeatDb()
        val prefs = app.getSharedPreferences("tsf.store.v1", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
    }

    private fun deleteMindbeatDb() {
        listOf("mindbeat.db", "mindbeat.db-wal", "mindbeat.db-shm").forEach {
            File(app.filesDir, it).delete()
        }
    }

    private fun privateField(target: Any, name: String): Any {
        val field = target.javaClass.getDeclaredField(name)
        field.isAccessible = true
        return field.get(target)!!
    }

    private fun awaitCondition(timeoutMs: Long = 5_000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition() && System.currentTimeMillis() < deadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10L)
        }
        assertTrue("condition not met within ${timeoutMs}ms", condition())
    }

    @Test
    fun headlessServiceResolvesMindbeatProviderOffMainWithoutBlockingOnCreate() {
        val invokedThreads = CopyOnWriteArrayList<Thread>()
        val release = CountDownLatch(1)
        PlaybackMindbeatProvider.install { _ ->
            invokedThreads += Thread.currentThread()
            release.await(2, TimeUnit.SECONDS)
            NullPlaybackMindbeat
        }
        val service = Robolectric.buildService(PlaybackService::class.java).create().get()
        try {
            assertEquals(
                "PlaybackService.onCreate must not block waiting for the MINDBEAT provider",
                1L,
                release.count,
            )
            release.countDown()
            awaitCondition { invokedThreads.isNotEmpty() }
            val main = Looper.getMainLooper().thread
            assertTrue(
                "MINDBEAT provider invoked on main looper: $invokedThreads",
                invokedThreads.none { it === main },
            )
        } finally {
            release.countDown()
            service.onDestroy()
        }
    }

    @Test
    fun headlessServiceBootOpensMindbeatSqliteOffMainLooper() {
        val sqlThreads = CopyOnWriteArrayList<Thread>()
        val sqlQueries = CopyOnWriteArrayList<String>()
        SqliteTrace.onQuery = { sql ->
            sqlThreads += Thread.currentThread()
            sqlQueries += sql
        }
        PlaybackMindbeatProvider.install { context -> TsfMindbeat.get(context).playback }

        val service = Robolectric.buildService(PlaybackService::class.java).create().get()
        try {
            val logic = privateField(service, "logic") as PlaybackServiceLogic
            runBlocking { withTimeout(10_000L) { logic.initHeadless() } }
            awaitCondition { sqlQueries.isNotEmpty() }
            val threadsSnapshot = sqlThreads.toList()
            val queriesSnapshot = sqlQueries.toList()
            val main = Looper.getMainLooper().thread
            val mainSql = threadsSnapshot.withIndex()
                .filter { it.value === main }
                .map { queriesSnapshot[it.index] }
            assertTrue("expected MINDBEAT schema/queries on service boot", queriesSnapshot.isNotEmpty())
            assertTrue("headless service boot SQL ran on main looper: $mainSql", mainSql.isEmpty())
            val runtime = TsfMindbeat.get(app)
            assertTrue(
                "headless service boot must resolve the real MINDBEAT adapter",
                runtime.playback is MindbeatPlaybackAdapter,
            )
            assertFalse(
                "headless service boot must not initialize TsfContainer",
                TsfContainer.isInitialized(),
            )
        } finally {
            service.onDestroy()
        }
    }
}
