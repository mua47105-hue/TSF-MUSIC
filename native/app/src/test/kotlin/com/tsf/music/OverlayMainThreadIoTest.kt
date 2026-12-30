package com.tsf.music

import android.content.Context
import android.os.Looper
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import com.tsf.music.core.database.KeyValueStore
import com.tsf.music.core.database.TsfStore
import com.tsf.music.core.designsystem.PulseTheme
import com.tsf.music.feature.core.OnboardingSpec
import com.tsf.music.feature.core.PulseOverlayHost
import com.tsf.music.feature.core.PulseOverlayStorage
import com.tsf.music.feature.core.PulseTestTags
import com.tsf.music.feature.core.SharedPreferencesOverlayStorage
import com.tsf.music.feature.core.WhatsNewDialog
import com.tsf.music.feature.core.WhatsNewSpec
import java.util.concurrent.CopyOnWriteArrayList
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
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/**
 * #126 integration lock: the shipped onboarding / What's-New overlay path
 * (real [SharedPreferencesOverlayStorage] + [StoreOverlayLedger]) must run
 * every storage read/write off the Robolectric main looper thread. The test
 * thread IS the main thread, so every recorded call reveals its dispatcher.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w400dp-h900dp-mdpi")
class OverlayMainThreadIoTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val app get() = RuntimeEnvironment.getApplication()

    private class RecordingKV(private val delegate: KeyValueStore) : KeyValueStore {
        val events = CopyOnWriteArrayList<Pair<Thread, String>>()

        private fun record(key: String) {
            events.add(Thread.currentThread() to key)
        }

        fun clear() {
            events.clear()
        }

        override fun get(key: String): String? {
            record("get:$key")
            return delegate.get(key)
        }

        override fun set(key: String, value: String) {
            record("set:$key")
            delegate.set(key, value)
        }

        override fun remove(key: String) {
            record("remove:$key")
            delegate.remove(key)
        }
    }

    private class RecordingOverlayStorage(
        private val delegate: PulseOverlayStorage,
    ) : PulseOverlayStorage {
        val events = CopyOnWriteArrayList<Pair<Thread, String>>()

        private fun record(action: String, key: String) {
            events.add(Thread.currentThread() to "$action:$key")
        }

        override fun get(key: String): String? {
            record("get", key)
            return delegate.get(key)
        }

        override fun set(key: String, value: String) {
            record("set", key)
            delegate.set(key, value)
        }

        override fun remove(key: String) {
            record("remove", key)
            delegate.remove(key)
        }
    }

    @Before
    fun setUp() {
        rawPrefs().edit().clear().commit()
    }

    @After
    fun tearDown() {
        rawPrefs().edit().clear().commit()
    }

    private fun rawPrefs() =
        app.getSharedPreferences("tsf.store.v1", Context.MODE_PRIVATE)

    private fun awaitCondition(timeoutMs: Long = 15_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition() && System.currentTimeMillis() < deadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            composeRule.mainClock.advanceTimeBy(100L)
            composeRule.waitForIdle()
            Thread.sleep(10L)
        }
        assertTrue("condition not met within ${timeoutMs}ms", condition())
    }

    private fun assertOffMain(label: String, events: List<Pair<Thread, String>>) {
        val main = Looper.getMainLooper().thread
        val onMain = events.filter { it.first === main }.map { it.second }
        assertTrue("$label ran on the main looper thread: $onMain", onMain.isEmpty())
    }

    @Test
    fun onboardingAndWhatsNewOverlayIoRunsOffMainLooper() {
        val kv = RecordingKV(AndroidKeyValueStore(app))
        val store = TsfStore(kv)
        val prefsStorage = RecordingOverlayStorage(
            SharedPreferencesOverlayStorage(app, "tsf.store.v1"),
        )
        val ledgerStorage = RecordingOverlayStorage(StoreOverlayLedger(store))
        kv.clear()

        composeRule.setContent {
            PulseTheme {
                Box(modifier = Modifier.requiredSize(400.dp, 900.dp)) {
                    PulseOverlayHost(
                        storage = prefsStorage,
                        ledger = ledgerStorage,
                        ready = {},
                        sleep = {},
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }

        awaitCondition {
            runCatching {
                composeRule.onNodeWithTag(PulseTestTags.WHATS_NEW_CONTINUE).assertExists()
            }.isSuccess
        }
        composeRule.onNodeWithTag(PulseTestTags.WHATS_NEW_CONTINUE).assertIsDisplayed()

        composeRule.onNodeWithTag(PulseTestTags.WHATS_NEW_CONTINUE).performClick()
        awaitCondition {
            runCatching {
                composeRule.onNodeWithTag("onboarding-screen").assertExists()
            }.isSuccess
        }
        composeRule.onNodeWithTag(PulseTestTags.ONB_NAME_INPUT).performTextInput("Meera")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(PulseTestTags.ONB_CONTINUE).assertIsEnabled()
        composeRule.onNodeWithTag(PulseTestTags.ONB_CONTINUE).performClick()

        awaitCondition {
            composeRule.onAllNodesWithTag(PulseTestTags.ONB_ARTIST)
                .fetchSemanticsNodes().size >= 12
        }
        composeRule.onNodeWithTag(PulseTestTags.ONB_SEARCH).performTextInput("arijit")
        composeRule.waitForIdle()
        assertEquals(
            1,
            composeRule.onAllNodesWithTag(PulseTestTags.ONB_ARTIST)
                .fetchSemanticsNodes().size,
        )
        composeRule.onNodeWithTag(PulseTestTags.ONB_SEARCH).performTextClearance()
        composeRule.waitForIdle()
        repeat(3) { index ->
            composeRule.onAllNodesWithTag(PulseTestTags.ONB_ARTIST)[index].performClick()
            composeRule.waitForIdle()
        }
        composeRule.onNodeWithTag(PulseTestTags.ONB_CONTINUE).assertIsEnabled()
        composeRule.onNodeWithTag(PulseTestTags.ONB_CONTINUE).performClick()

        awaitCondition {
            composeRule.onAllNodesWithTag(PulseTestTags.ONB_GENRE)
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(PulseTestTags.ONB_CONTINUE).assertIsNotEnabled()
        composeRule.onAllNodesWithTag(PulseTestTags.ONB_GENRE)[0].performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(PulseTestTags.ONB_CONTINUE).performClick()
        awaitCondition {
            runCatching {
                composeRule.onNodeWithTag("onboarding-screen").assertDoesNotExist()
            }.isSuccess
        }
        composeRule.waitForIdle()

        val prefs = rawPrefs()
        assertNotNull(prefs.getString(WhatsNewSpec.SEEN_KEY, null))
        assertNotNull(prefs.getString(WhatsNewSpec.DISMISSED_KEY, null))
        assertNotNull(prefs.getString(OnboardingSpec.DONE_KEY, null))
        assertNull(prefs.getString(OnboardingSpec.PROGRESS_KEY, null))
        assertEquals("Meera", prefs.getString(OnboardingSpec.USER_NAME_KEY, null))
        assertEquals("Meera", prefs.getString(OnboardingSpec.KV_USER_NAME_KEY, null))
        assertTrue(prefs.getString(OnboardingSpec.KV_SEEDS_KEY, null)?.contains("Arijit Singh") == true)
        assertTrue(prefs.getString(OnboardingSpec.KV_GENRES_KEY, null)?.contains("bollywood") == true)

        val prefsEvents = prefsStorage.events.toList()
        val ledgerEvents = ledgerStorage.events.toList()
        val storeEvents = kv.events.toList()
        val prefsKeys = prefsEvents.map { it.second }
        listOf(
            "get:${WhatsNewSpec.SEEN_KEY}",
            "set:${WhatsNewSpec.SEEN_KEY}",
            "set:${WhatsNewSpec.DISMISSED_KEY}",
            "get:${OnboardingSpec.PROGRESS_KEY}",
            "set:${OnboardingSpec.PROGRESS_KEY}",
            "remove:${OnboardingSpec.PROGRESS_KEY}",
            "set:${OnboardingSpec.DONE_KEY}",
            "set:${OnboardingSpec.USER_NAME_KEY}",
        ).forEach { event ->
            assertTrue("missing overlay prefs event $event in $prefsKeys", event in prefsKeys)
        }
        val ledgerKeys = ledgerEvents.map { it.second }
        listOf(
            "get:${OnboardingSpec.DONE_KEY}",
            "set:${OnboardingSpec.DONE_KEY}",
            "set:${OnboardingSpec.KV_USER_NAME_KEY}",
            "set:${OnboardingSpec.KV_SEEDS_KEY}",
            "set:${OnboardingSpec.KV_GENRES_KEY}",
        ).forEach { event ->
            assertTrue("missing overlay ledger event $event in $ledgerKeys", event in ledgerKeys)
        }
        assertTrue("expected store KV I/O for ledger writes", storeEvents.isNotEmpty())
        assertOffMain("overlay SharedPreferences storage", prefsEvents)
        assertOffMain("overlay ledger storage", ledgerEvents)
        assertOffMain("overlay store KV", storeEvents)
    }

    @Test
    fun standaloneWhatsNewDialogReadsAndDismissesOffMainLooper() {
        val prefsStorage = RecordingOverlayStorage(
            SharedPreferencesOverlayStorage(app, "tsf.store.v1"),
        )
        composeRule.setContent {
            PulseTheme {
                Box(modifier = Modifier.requiredSize(400.dp, 900.dp)) {
                    WhatsNewDialog(
                        storage = prefsStorage,
                        modifier = Modifier.fillMaxSize(),
                        nowMs = { 1_700_000_000_123L },
                    )
                }
            }
        }

        awaitCondition {
            runCatching {
                composeRule.onNodeWithTag(PulseTestTags.WHATS_NEW_CONTINUE).assertExists()
            }.isSuccess
        }
        composeRule.onNodeWithTag(PulseTestTags.WHATS_NEW_CONTINUE).performClick()
        awaitCondition {
            rawPrefs().getString(WhatsNewSpec.DISMISSED_KEY, null) == "1700000000123"
        }
        awaitCondition {
            runCatching {
                composeRule.onNodeWithTag(PulseTestTags.WHATS_NEW_CONTINUE).assertDoesNotExist()
            }.isSuccess
        }

        val prefs = rawPrefs()
        assertEquals("1", prefs.getString(WhatsNewSpec.SEEN_KEY, null))
        assertEquals("1700000000123", prefs.getString(WhatsNewSpec.DISMISSED_KEY, null))
        val events = prefsStorage.events.toList()
        val keys = events.map { it.second }
        listOf(
            "get:${WhatsNewSpec.SEEN_KEY}",
            "set:${WhatsNewSpec.SEEN_KEY}",
            "set:${WhatsNewSpec.DISMISSED_KEY}",
        ).forEach { event ->
            assertTrue("missing standalone dialog event $event in $keys", event in keys)
        }
        assertOffMain("standalone What's-New dialog", events)
    }
}
