package com.tsf.music

import android.content.Context
import android.os.Looper
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import com.tsf.music.core.database.KeyValueStore
import com.tsf.music.core.database.SqliteTrace
import com.tsf.music.core.network.FetchFn
import com.tsf.music.core.network.FetchResponse
import com.tsf.music.core.network.NetworkRuntime
import com.tsf.music.feature.core.OnboardingSpec
import com.tsf.music.feature.core.WhatsNewSpec
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/**
 * #126 integration lock: the real MainActivity boot path opens SQLite and
 * hydrates SharedPreferences-backed state off the Android main looper, waits
 * for the container before composing the shell, and still renders the shipped
 * PULSE shell once boot completes.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w400dp-h1400dp-mdpi")
class MainActivityBootIoTest {

    private class RecordingKV(
        private val delegate: KeyValueStore,
        private val threads: MutableList<Thread>,
        private val keys: MutableList<String>,
        private val bootGate: CountDownLatch,
    ) : KeyValueStore {
        private fun record(key: String) {
            check(bootGate.await(15, TimeUnit.SECONDS)) { "boot gate timed out before KV access" }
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

    private val bootGate = CountDownLatch(1)

    private val sqlThreads = CopyOnWriteArrayList<Thread>()
    private val sqlQueries = CopyOnWriteArrayList<String>()
    private val kvThreads = CopyOnWriteArrayList<Thread>()
    private val kvKeys = CopyOnWriteArrayList<String>()
    private val sqlCount = AtomicInteger()

    private val bootRule = object : ExternalResource() {
        override fun before() {
            val app = RuntimeEnvironment.getApplication()
            NetworkRuntime.resetForTests()
            NetworkRuntime.fetchImpl = FetchFn { _, _, _ -> FetchResponse(200, "{}") }
            TsfContainer.resetForTests()
            SqliteTrace.reset()
            val prefs = app.getSharedPreferences("tsf.store.v1", Context.MODE_PRIVATE)
            prefs.edit().clear().commit()
            prefs.edit()
                .putString(OnboardingSpec.DONE_KEY, "1")
                .putString(WhatsNewSpec.SEEN_KEY, "1")
                .putString(WhatsNewSpec.DISMISSED_KEY, "1")
                .putString("${StoreTrustKV.PREFIX}onboardingDone", "true")
                .commit()
            listOf("appcontent.db", "mindbeat.db", "mindbeat.db-wal", "mindbeat.db-shm").forEach {
                File(app.filesDir, it).delete()
            }
            val recording = RecordingKV(AndroidKeyValueStore(app), kvThreads, kvKeys, bootGate)
            TsfContainer.keyValueStoreFactory = { recording }
            sqlThreads.clear()
            sqlQueries.clear()
            kvThreads.clear()
            kvKeys.clear()
            sqlCount.set(0)
            SqliteTrace.onQuery = { sql ->
                sqlCount.incrementAndGet()
                sqlThreads.add(Thread.currentThread())
                sqlQueries.add(sql)
            }
        }

        override fun after() {
            SqliteTrace.reset()
            NetworkRuntime.fetchImpl = null
            NetworkRuntime.resetForTests()
            TsfContainer.resetForTests()
        }
    }

    private val composeRule = createAndroidComposeRule<MainActivity>()

    @get:Rule
    val chain: RuleChain = RuleChain.outerRule(bootRule).around(composeRule)

    @Test
    fun mainActivityBootsContainerAndHydratesStoreOffMainLooper() {
        // Hold the IO boot until the test owns the paused looper, so the
        // snapshot below captures the boot coroutine without shell reads.
        bootGate.countDown()
        val deadline = System.currentTimeMillis() + 15_000L
        while (!TsfContainer.isInitialized() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10L)
        }
        assertTrue("MainActivity did not initialize the container", TsfContainer.isInitialized())
        // The main looper is still paused here (no compose/idle pumping yet),
        // so these snapshots capture only the boot coroutine's I/O phase.
        val bootSqlThreads = sqlThreads.toList()
        val bootSqlQueries = sqlQueries.toList()
        val bootKvThreads = kvThreads.toList()
        val bootKvKeys = kvKeys.toList()
        assertTrue("expected SQLite boot I/O", sqlCount.get() > 0)
        assertTrue("expected KV boot hydration I/O", bootKvKeys.isNotEmpty())
        val main = Looper.getMainLooper().thread
        val mainSql = bootSqlThreads.withIndex()
            .filter { it.value === main }
            .map { bootSqlQueries[it.index] }
        assertTrue("container boot SQL ran on main looper: $mainSql", mainSql.isEmpty())
        val mainKv = bootKvThreads.withIndex()
            .filter { it.value === main }
            .map { bootKvKeys[it.index] }
        assertTrue("container boot KV ran on main looper: $mainKv", mainKv.isEmpty())

        // Let the boot gate finish and prove the shipped shell composes.
        val shellDeadline = System.currentTimeMillis() + 15_000L
        var shellReady = false
        while (!shellReady && System.currentTimeMillis() < shellDeadline) {
            composeRule.mainClock.advanceTimeBy(100L)
            composeRule.waitForIdle()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            shellReady = runCatching {
                composeRule.onNodeWithTag("pulse-tab-bar").assertExists()
            }.isSuccess
            if (!shellReady) Thread.sleep(10L)
        }
        assertTrue("shipped shell did not compose after boot gate", shellReady)
    }
}
