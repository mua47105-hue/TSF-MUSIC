package com.tsf.music

import android.content.Context
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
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
import com.tsf.music.feature.ai.DnaWeight
import com.tsf.music.feature.ai.TasteDna
import com.tsf.music.feature.ai.TasteDnaActions
import com.tsf.music.feature.ai.TasteSpec
import com.tsf.music.feature.ai.encodeTasteDna
import com.tsf.music.feature.core.OnboardingSpec
import java.io.File
import java.net.URLDecoder
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
 * #33 shipped-wiring lock: the real `TsfApp` hydrates Taste from the
 * production MINDBEAT trust/profile/ledger and wires kill switch,
 * data saver, export, boost/mute, blend save and reset to persisted state.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w400dp-h1600dp-mdpi")
class TsfTasteIntegrationTest {

    @get:Rule
    val compose = createComposeRule()

    @Before
    fun setUp() {
        NetworkRuntime.resetForTests()
        NetworkRuntime.fetchImpl = FetchFn { _, _, _ -> FetchResponse(200, "{}") }
        TsfContainer.resetForTests()
        clearAppState()
    }

    @After
    fun tearDown() {
        NetworkRuntime.fetchImpl = null
        NetworkRuntime.resetForTests()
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

    // #122: async SQLite/KV work runs on real threads, so its completion is
    // polled against a monotonic deadline with realistic headroom for the
    // full parallel Gradle gate (isolated runtime ≈6s; 30s avoids flakes).
    private fun awaitCondition(timeoutMs: Long = 30_000, condition: () -> Boolean) {
        val deadlineNs = System.nanoTime() + timeoutMs * 1_000_000L
        while (!condition() && System.nanoTime() < deadlineNs) {
            compose.mainClock.advanceTimeBy(100L)
            compose.waitForIdle()
            Thread.sleep(10L)
        }
        assertTrue("condition not met within ${timeoutMs}ms", condition())
    }

    private fun seedListening(runtime: TsfContainer.Runtime, artists: List<String>): Long {
        val now = System.currentTimeMillis()
        val store = runtime.mindbeat.ledgerStore
        val sessions = ArrayList<SessionRecord>()
        runBlockingSeed {
            artists.forEachIndexed { i, artist ->
                store.appendListen(
                    ListenRecord(
                        trackId = "taste-track-${i + 1}",
                        artist = artist,
                        title = "Taste Song ${i + 1}",
                        language = "hindi",
                        genre = if (i == 0) "bollywood" else "pop",
                        energy = 0.42 + i * 0.03,
                        valence = 0.5,
                        sessionId = "taste-session-${i + 1}",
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
                sessions.add(
                    SessionRecord(
                        id = "taste-session-${i + 1}",
                        startTs = now - 600_000L - 60_000L * (i + 1),
                        endTs = now - 60_000L * (i + 1),
                        daypart = BlockName.NIGHT,
                        dayKind = DayKind.WEEKDAY,
                        trackCount = 2,
                        totalListenMs = 400_000.0,
                    ),
                )
            }
            sessions.forEach { store.upsertSession(it) }
        }
        return now
    }

    private fun runBlockingSeed(block: suspend () -> Unit) {
        kotlinx.coroutines.runBlocking { block() }
    }

    @Test
    fun shippedTasteHydratesControlsAndPersistsRealState() {
        val app = RuntimeEnvironment.getApplication()
        val runtime = TsfContainer.init(app)
        runBlockingSeed { runtime.mindbeat.init() }
        runtime.store.putRaw(OnboardingSpec.DONE_KEY, "1")
        runtime.store.putRaw(OnboardingSpec.PROGRESS_KEY, "{}")
        runtime.store.putRaw("${StoreTrustKV.PREFIX}onboardingDone", "true")
        runtime.store.putRaw("${StoreTrustKV.PREFIX}userName", "\"Meera\"")
        seedListening(runtime, listOf("Arijit Singh", "Pritam"))
        val mindbeat = runtime.mindbeat.mindbeat
        kotlinx.coroutines.runBlocking { mindbeat.rebuildProfile() }
        assertTrue(mindbeat.profile.artists.containsKey("arijit singh"))
        assertEquals(2, mindbeat.profile.sessionCount)

        val controller = TsfContainer.playerController()
        compose.setContent { TsfApp(controllerOverride = controller, initialScreen = TsfScreen.TASTE) }

        compose.onNodeWithTag("app-nav-taste").performClick()
        awaitCondition {
            runCatching { compose.onNodeWithTag("taste-glance").assertExists() }.isSuccess
        }
        // Real profile content and all four persisted controls render.
        compose.onNodeWithTag("taste-artist-arijit singh").assertExists()
        compose.onNodeWithTag("daypart-night").assertExists()
        compose.onNodeWithTag("taste-kill-switch").assertExists()
        compose.onNodeWithTag("taste-export").assertExists()
        compose.onNodeWithTag("taste-data-saver").assertExists()
        compose.onNodeWithTag("taste-reset").assertExists()
        compose.onNodeWithText("Taste DNA Blend").assertExists()

        // Boost persists in the trust profile snapshot + corrections KV.
        compose.onNodeWithTag("boost-arijit singh").performScrollTo().performClick()
        awaitCondition {
            runtime.store.getRaw("${StoreTrustKV.PREFIX}profileSnapshot")
                ?.contains("\"arijit singh\":2.0") == true
        }
        assertEquals(2.0, mindbeat.profile.corrections.boosts["arijit singh"] ?: 0.0, 0.0001)
        assertTrue(
            runtime.store.getRaw("${StoreTrustKV.PREFIX}corrections")
                ?.contains("\"arijit singh\":2.0") == true,
        )

        // Mute persists and rehydrates into the MUTED tag; un-mute clears it.
        compose.onNodeWithTag("mute-arijit singh").performScrollTo().performClick()
        awaitCondition {
            mindbeat.profile.corrections.mutedArtists.contains("arijit singh") &&
                runCatching { compose.onNodeWithTag("muted-tag-arijit singh").assertExists() }.isSuccess
        }
        assertTrue(
            runtime.store.getRaw("${StoreTrustKV.PREFIX}corrections")
                ?.contains("\"mutedArtists\":[\"arijit singh\"]") == true,
        )
        compose.onNodeWithTag("mute-arijit singh").performScrollTo().performClick()
        awaitCondition {
            !mindbeat.profile.corrections.mutedArtists.contains("arijit singh") &&
                runCatching { compose.onNodeWithTag("muted-tag-arijit singh").assertDoesNotExist() }.isSuccess
        }

        // Kill switch persists in TrustKV.
        compose.onNodeWithTag("taste-kill-switch").performScrollTo().performClick()
        awaitCondition {
            runtime.store.getRaw("${StoreTrustKV.PREFIX}intelligenceDisabled") == "true"
        }
        assertTrue(kotlinx.coroutines.runBlocking { mindbeat.isDisabled() })

        // Data saver persists through TsfStore + NetworkRuntime.
        compose.onNodeWithTag("taste-data-saver").performScrollTo().performClick()
        awaitCondition { runtime.store.getDataSaver() && NetworkRuntime.dataSaverActive }

        // Export writes the real 180-day profile/listens/sessions JSON.
        compose.onNodeWithTag("taste-export").performScrollTo().performClick()
        awaitCondition { File(app.filesDir, "tsf-taste-profile.json").exists() }
        val exported = File(app.filesDir, "tsf-taste-profile.json").readText()
        assertTrue(exported.contains("\"profile\""))
        assertTrue(exported.contains("\"listens\""))
        assertTrue(exported.contains("\"sessions\""))
        assertTrue(exported.contains("\"exportedAt\""))
        assertTrue(exported.contains("taste-track-1"))
        assertTrue(exported.contains("taste-session-1"))
        assertFalse(exported.contains("streamUrl"))
        assertFalse(exported.contains("http://"))
        assertFalse(exported.contains("https://"))
        awaitCondition {
            runCatching {
                compose.onNodeWithText(TasteSpec.EXPORT_DONE_MSG, ignoreCase = true).assertExists()
            }.isSuccess
        }

        // A fresh process-style runtime over the same DB/prefs restores the
        // persisted kill switch + profile corrections.
        val fresh = buildTsfMindbeatRuntime(
            app,
            TsfStore(AndroidKeyValueStore(app)),
            dbPath = runtime.mindbeat.dbPath,
        )
        try {
            runBlockingSeed { fresh.init() }
            assertTrue(kotlinx.coroutines.runBlocking { fresh.mindbeat.isDisabled() })
            assertEquals(2.0, fresh.mindbeat.profile.corrections.boosts["arijit singh"] ?: 0.0, 0.0001)
        } finally {
            fresh.close()
        }

        // Reset wipes profile/ledger and clears onboarding completion flags.
        compose.onNodeWithTag("taste-reset").performScrollTo().performClick()
        compose.onNodeWithTag("reset-confirm").performScrollTo().performClick()
        // resetProfile() flips `profile` to empty BEFORE the async ledger
        // deletes land (deleteListensBefore/sessions run after the profile
        // write) — gate on the FULL async reset completing, not just the
        // profile+UI flip, so the ledger assertions below never race the
        // still-in-flight reset coroutine.
        awaitCondition {
            mindbeat.profile.artists.isEmpty() &&
                runCatching {
                    compose.onNodeWithText(TasteSpec.ARTISTS_EMPTY, ignoreCase = true).assertExists()
                }.isSuccess &&
                kotlinx.coroutines.runBlocking { mindbeat.ledger!!.getListens(180).isEmpty() } &&
                mindbeat.profile.sessionCount == 0
        }
        assertTrue(kotlinx.coroutines.runBlocking { mindbeat.ledger!!.getListens(180).isEmpty() })
        assertEquals(0, mindbeat.profile.sessionCount)
        assertTrue(mindbeat.profile.corrections.boosts.isEmpty())
        assertTrue(mindbeat.profile.corrections.mutedArtists.isEmpty())
        assertNull(runtime.store.getRaw(OnboardingSpec.DONE_KEY))
        assertNull(runtime.store.getRaw(OnboardingSpec.PROGRESS_KEY))
        assertNull(runtime.store.getRaw("${StoreTrustKV.PREFIX}onboardingDone"))
        assertNull(runtime.store.getRaw("${StoreTrustKV.PREFIX}userName"))
        assertTrue(File(app.filesDir, "tsf-taste-profile.json").exists())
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

    @Test
    fun shippedTasteBlendResolvesCatalogAndSavesDatedPlaylist() {
        val app = RuntimeEnvironment.getApplication()
        val runtime = TsfContainer.init(app)
        runBlockingSeed { runtime.mindbeat.init() }
        seedListening(runtime, listOf("Arijit Singh", "Pritam", "Dua Lipa"))
        val mindbeat = runtime.mindbeat.mindbeat
        kotlinx.coroutines.runBlocking { mindbeat.rebuildProfile() }

        val friend = TasteDna(
            version = 1,
            artists = listOf(
                DnaWeight("arijit singh", 3.0),
                DnaWeight("pritam", 2.0),
                DnaWeight("neha kakkar", 1.0),
            ),
            genres = listOf(DnaWeight("bollywood", 2.0)),
            energy = 0.5,
            valence = 0.5,
            at = 0L,
        )
        val friendCode = encodeTasteDna(friend)

        var queryCount = 0
        NetworkRuntime.fetchImpl = FetchFn { url, _, _ ->
            when {
                url.contains("search.getResults") -> {
                    val q = queryParam(url, "q").orEmpty()
                    queryCount += 1
                    val slug = q.replace(Regex("[^a-z0-9]+", RegexOption.IGNORE_CASE), "-").take(20)
                    val id = "blend-track-$queryCount"
                    val title = "Blend Result $slug $queryCount"
                    val artist = q.removeSuffix(" songs")
                    val row = """
                        {"id":"$id","title":"$title","image":"https://cdn/150x150.jpg",
                         "encrypted_media_url":"enc-$id","explicit_content":"0","duration":"200",
                         "play_count":900000,"more_info":{"artistMap":{"primary_artists":[{"name":"$artist"}]},
                         "320kbps":"true","album":"Blend Album","album_id":"alb-$id","year":"2024"}}
                    """.trimIndent()
                    FetchResponse(200, """{"results":[$row]}""")
                }
                url.contains("itunes.apple.com") -> FetchResponse(200, """{"results":[]}""")
                url.contains("lrclib.net") -> FetchResponse(200, "[]")
                else -> FetchResponse(200, "{}")
            }
        }

        // Warm the container repository so the blend playlist must reconcile
        // the boot cache after its off-Main direct TsfStore write.
        runBlockingSeed { TsfContainer.refreshAtBoot() }
        assertTrue(TsfContainer.pulseRepository().hasWarmedCacheForTests())
        val controller = TsfContainer.playerController()
        compose.setContent { TsfApp(controllerOverride = controller, initialScreen = TsfScreen.TASTE) }
        compose.onNodeWithTag("app-nav-taste").performClick()
        awaitCondition {
            runCatching { compose.onNodeWithTag("taste-glance").assertExists() }.isSuccess
        }

        compose.onNodeWithTag("taste-dna-input").performScrollTo().performTextInput(friendCode)
        compose.onNodeWithTag("create-blend-btn").performScrollTo().performClick()
        awaitCondition { runtime.store.getPlaylists().isNotEmpty() }

        val playlist = runtime.store.getPlaylists().first()
        assertTrue("expected dated blend playlist, got ${playlist.name}", playlist.name.startsWith("Taste DNA Blend ·"))
        assertTrue("blend must resolve catalog rows", playlist.tracks.isNotEmpty())
        assertTrue("catalog was queried for blend artists", queryCount >= 3)
        val msg = TasteDnaActions.blendCreatedMessage(
            added = playlist.tracks.size,
            shared = 2,
            partial = false,
        )
        awaitCondition {
            runCatching { compose.onNodeWithText(msg, ignoreCase = true).assertExists() }.isSuccess
        }
        assertTrue(
            "warmed snapshot must include the saved blend playlist",
            TsfContainer.pulseRepository().snapshot().playlists.any { it.id == playlist.id },
        )
    }
}
