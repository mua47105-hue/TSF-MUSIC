package com.tsf.music.feature.ai

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import com.tsf.music.core.mindbeat.ListenRecord
import com.tsf.music.core.mindbeat.TasteProfile
import com.tsf.music.core.mindbeat.emptyProfile
import com.tsf.music.core.model.ListenGrade
import com.tsf.music.core.model.ListeningStats
import com.tsf.music.core.model.PlayCountEntry
import com.tsf.music.core.model.SourceSurface
import com.tsf.music.core.model.TopArtist
import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale

/**
 * Compose/Robolectric screen locks for the Wave 6b `:feature:ai`
 * screens. These drive the real composables against `:core:model`
 * interfaces (no shipped logic is mocked) and pin the F-invariant
 * visible copy + callbacks.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AiScreensRobolectricTest {

    @get:Rule
    val compose = createComposeRule()

    private fun coreTasteFixture(): TasteProfile = emptyProfile(1000L).apply {
        sessionCount = 3
    }

    private fun coreListenFixture(): ListenRecord = ListenRecord(
        trackId = "track-core-1",
        artist = "Arijit Singh",
        title = "Kesariya",
        energy = 0.5,
        valence = 0.5,
        sessionId = "session-1",
        surface = SourceSurface.SEARCH,
        startedTs = 1000L,
        listenedMs = 31_000.0,
        durationMs = 60_000.0,
        completionRatio = 0.5167,
        grade = ListenGrade.COMPLETED,
        wasRecommended = false,
        explorationSlot = false,
    )

    private fun fieldText(tag: String): String =
        compose.onNodeWithTag(tag).fetchSemanticsNode().config
            .getOrNull(SemanticsProperties.EditableText)?.text.orEmpty()

    @Test
    fun premiumScreenRendersHonestCopyAndWiresActions() {
        val toasts = mutableListOf<String>()
        var statsOpened = 0
        compose.setContent {
            PremiumScreen(
                onBack = {},
                onOpenStats = { statsOpened += 1 },
                onToast = { toasts.add(it) },
            )
        }
        compose.onNodeWithText(PremiumSpec.HONEST_COPY).assertExists()
        compose.onNodeWithText("Ad-free music, forever").assertExists()
        compose.onNodeWithText("Full 320 kbps audio on every track").assertExists()
        compose.onNodeWithTag("premium-cta").performScrollTo().performClick()
        assertEquals(listOf(PremiumSpec.CTA_TOAST), toasts)
        compose.onNodeWithTag("premium-sound-btn").performScrollTo().performClick()
        assertEquals(1, statsOpened)
    }

    @Test
    fun wireScreenShowsPipelineAndChecksKillSwitchFreshAtPress() {
        val runs = mutableListOf<String>()
        val journeys = mutableListOf<MoodJourneySpec>()
        val toasts = mutableListOf<String>()
        val state = mutableStateOf(WireUiState(busy = true, stage = 1, recsOff = true))
        compose.setContent {
            MindbeatWireScreen(
                state = state.value,
                onRun = { runs.add(it) },
                onMoodJourney = { journeys.add(it) },
                onToast = { toasts.add(it) },
            )
        }
        compose.onNodeWithText(WireSpec.KICKER).assertExists()
        compose.onNodeWithText("UNDERSTANDING YOUR VIBE").assertExists()
        compose.onNodeWithText("HUNTING THE CATALOG").assertExists()
        compose.runOnIdle { state.value = state.value.copy(busy = false) }
        compose.onNodeWithTag("wire-send").performClick()
        assertEquals(WireSpec.EMPTY_PROMPT_TOAST, toasts.last())

        compose.onNodeWithTag("wire-idea-1").performClick()
        assertEquals(listOf("Punjabi gym bangers"), runs)

        compose.onNodeWithTag("journey-anxious").performScrollTo().performClick()
        assertTrue(journeys.isEmpty())
        assertEquals(WireSpec.MOOD_JOURNEY_BRAIN_OFF, toasts.last())
    }

    @Test
    @DisplayName("F23: Wire journey host owns busy state, fresh kill-switch check, and skipped-slot toast")
    fun F23WireJourneyHostOwnsBusyAndFreshKillSwitch() {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<MoodJourneyMix>()
        val calls = mutableListOf<String>()
        val toasts = mutableListOf<String>()
        var brainDisabled = false
        val tracks = listOf(
            statsHostTrack("m1", 2000),
            statsHostTrack("m2", 2001),
        )
        val host = object : WireJourneyHost {
            override suspend fun isBrainDisabled(): Boolean {
                calls.add("disabled")
                return brainDisabled
            }

            override suspend fun moodJourney(journey: MoodJourneySpec): MoodJourneyMix {
                calls.add("journey:${journey.label}")
                if (journey.label.startsWith("ANXIOUS")) {
                    started.complete(Unit)
                    return release.await()
                }
                return MoodJourneyMix(tracks, skippedSlots = 0)
            }

            override suspend fun playQueue(tracks: List<Track>, startIndex: Int): Int {
                calls.add("queue:${tracks.size}:$startIndex")
                return 4
            }
        }
        compose.setContent {
            MindbeatWireScreen(
                state = WireUiState(),
                onToast = { toasts.add(it) },
                journeyHost = host,
            )
        }
        compose.onNodeWithTag("journey-anxious").performScrollTo().performClick()
        compose.waitForIdle()
        assertTrue("journey should start on tap", started.isCompleted)
        compose.onNodeWithText(WireSpec.MOOD_JOURNEY_BUSY).assertExists()
        compose.onNodeWithTag("journey-flat").assertIsNotEnabled()
        release.complete(MoodJourneyMix(tracks, skippedSlots = 1))
        compose.waitForIdle()
        assertEquals(
            listOf("disabled", "journey:ANXIOUS → CALM", "queue:2:0"),
            calls,
        )
        assertEquals("JOURNEY · 4 SONGS · 1 SLOTS SKIPPED HONESTLY", toasts.last())

        compose.runOnIdle { brainDisabled = true }
        calls.clear()
        compose.onNodeWithTag("journey-flat").performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(listOf("disabled"), calls)
        assertEquals(WireSpec.MOOD_JOURNEY_BRAIN_OFF, toasts.last())

        compose.runOnIdle { brainDisabled = false }
        calls.clear()
        compose.onNodeWithTag("journey-flat").performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(
            listOf("disabled", "journey:FLAT → LIFTED", "queue:2:0"),
            calls,
        )
        assertEquals("JOURNEY · 4 SONGS · ALL SLOTS FILLED", toasts.last())
    }

    @Test
    fun wireScreenConcertImportRejectsMalformedCodeAndPinsFootCopy() {
        val joins = mutableListOf<String>()
        val toasts = mutableListOf<String>()
        compose.setContent {
            MindbeatWireScreen(
                state = WireUiState(),
                onJoinConcert = { code, _ -> joins.add(code) },
                onToast = { toasts.add(it) },
            )
        }
        compose.onNodeWithText(WireSpec.CONCERT_FOOT).assertExists()
        compose.onNodeWithTag("concert-import-btn").assertIsNotEnabled()
        compose.onNodeWithTag("concert-import-input").performScrollTo().performTextInput("garbage!!!")
        compose.onNodeWithTag("concert-import-btn").performScrollTo().performClick()
        assertEquals(listOf(WireSpec.CONCERT_PARSE_FAILED), toasts)
        assertTrue(joins.isEmpty())
    }

    @Test
    fun wireScreenConcertImportJoinsImmediatelyAndClearsTheInput() {
        val joins = mutableListOf<String>()
        val lateFlags = mutableListOf<Boolean>()
        val toasts = mutableListOf<String>()
        compose.setContent {
            MindbeatWireScreen(
                state = WireUiState(),
                onJoinConcert = { code, late -> joins.add(code); lateFlags.add(late) },
                onToast = { toasts.add(it) },
            )
        }
        compose.onNodeWithTag("concert-import-input").performScrollTo()
        val now = System.currentTimeMillis()
        val code = encodeConcert(
            listOf(ConcertInput(id = "t1", title = "Tum Hi Ho", artist = "Arijit Singh")),
            startAt = now + 1_400L,
            now = now,
        )!!
        compose.onNodeWithTag("concert-import-input").performTextInput(code)
        compose.onNodeWithTag("concert-import-btn").assertIsEnabled()
        compose.onNodeWithTag("concert-import-btn").performScrollTo().performClick()
        assertEquals(listOf(code), joins)
        assertEquals(listOf(false), lateFlags)
        assertTrue(toasts.isEmpty())
        compose.onNodeWithTag("concert-import-btn").assertIsNotEnabled()
    }

    @Test
    fun wireScreenConcertImportForwardsLateFlagForAlreadyStartedRoom() {
        val joins = mutableListOf<String>()
        val lateFlags = mutableListOf<Boolean>()
        val now = System.currentTimeMillis()
        val code = encodeConcert(
            listOf(ConcertInput(id = "t-late", title = "Tum Hi Ho", artist = "Arijit Singh")),
            startAt = now - 5_000L,
            now = now,
        )!!
        compose.setContent {
            MindbeatWireScreen(
                state = WireUiState(),
                onJoinConcert = { value, late -> joins.add(value); lateFlags.add(late) },
            )
        }
        compose.onNodeWithTag("concert-import-input").performScrollTo().performTextInput(code)
        compose.onNodeWithTag("concert-import-btn").performScrollTo().performClick()
        assertEquals(listOf(code), joins)
        assertEquals(listOf(true), lateFlags)
    }

    @Test
    fun wireScreenConcertImportSchedulesFutureRoomAndShowsStartsInToast() {
        val joins = mutableListOf<String>()
        val toasts = mutableListOf<String>()
        val now = System.currentTimeMillis()
        val startAt = now + 5_000L
        val code = encodeConcert(
            listOf(ConcertInput(id = "t1", title = "Tum Hi Ho", artist = "Arijit Singh")),
            startAt = startAt,
            now = now,
        )!!
        compose.setContent {
            MindbeatWireScreen(
                state = WireUiState(),
                onJoinConcert = { code, _ -> joins.add(code) },
                onToast = { toasts.add(it) },
            )
        }
        compose.onNodeWithTag("concert-import-input").performScrollTo().performTextInput(code)
        val before = System.currentTimeMillis()
        compose.onNodeWithTag("concert-import-btn").performScrollTo().performClick()
        val after = System.currentTimeMillis()
        val expected = setOf(
            ConcertMessages.startsInMessage((startAt - before).coerceAtLeast(0L)),
            ConcertMessages.startsInMessage((startAt - after).coerceAtLeast(0L)),
        )
        assertTrue("unexpected starts-in toast: ${toasts.single()}", toasts.single() in expected)
        assertTrue(joins.isEmpty())
    }

    @Test
    fun tasteScreenBlendHonestStatusesAndExport() {
        val toasts = mutableListOf<String>()
        val sharedCodes = mutableListOf<String>()
        val blends = mutableListOf<TasteBlend>()
        val exports = mutableListOf<String>()
        val boosted = mutableListOf<String>()
        val muted = mutableListOf<Pair<String, Boolean>>()
        val dna = TasteDna(
            version = 1,
            artists = listOf(
                DnaWeight("arijit singh", 4.0),
                DnaWeight("pritam", 2.0),
                DnaWeight("dua lipa", 1.0),
            ),
            genres = listOf(DnaWeight("bollywood", 3.0)),
            energy = 0.62,
            valence = 0.48,
            at = 0L,
        )
        val profile = TasteProfileUi(
            sessionCount = 3,
            artistCount = 3,
            epsilon = 0.25,
            artists = listOf(
                ArtistWeightUi("arijit singh", 4.0),
                ArtistWeightUi("pritam", 2.0),
            ),
            genres = listOf(WeightPillUi("bollywood", 3.0)),
            languages = listOf(WeightPillUi("hindi", 2.0)),
            daypart = mapOf(
                TasteSpec.daypartKey("night") to DaypartCellUi(listOf("arijit singh"), 0.42, 2),
            ),
            mutedArtists = setOf("pritam"),
        )
        compose.setContent {
            TasteScreen(
                state = TasteUiState(
                    profile = profile,
                    myDna = dna,
                    coreProfile = coreTasteFixture(),
                    listens = listOf(coreListenFixture()),
                ),
                onBack = {},
                onShareCode = { sharedCodes.add(it) },
                onBlendCreated = { blends.add(it) },
                onBoostArtist = { boosted.add(it) },
                onToggleMute = { artist, wasMuted -> muted.add(artist to wasMuted) },
                onExportJson = { exports.add(it) },
                onToast = { toasts.add(it) },
            )
        }
        compose.onNodeWithTag("muted-tag-pritam").assertExists()
        compose.onNodeWithTag("boost-arijit singh").performScrollTo().performClick()
        assertEquals(listOf("arijit singh"), boosted)
        assertEquals("Arijit Singh boosted", toasts.last())
        compose.onNodeWithTag("mute-pritam").performScrollTo().performClick()
        assertEquals(listOf("pritam" to true), muted)
        assertEquals("Pritam un-muted", toasts.last())

        compose.onNodeWithTag("share-dna-btn").performScrollTo().performClick()
        assertEquals(1, sharedCodes.size)
        assertEquals(dna, decodeTasteDna(sharedCodes.first()))

        compose.onNodeWithTag("taste-dna-input").performScrollTo().performTextInput("garbage!!!")
        compose.onNodeWithTag("create-blend-btn").performScrollTo().performClick()
        assertEquals(TasteDnaActions.BAD_CODE, toasts.last())
        assertTrue(blends.isEmpty())

        compose.onNodeWithTag("taste-export").performScrollTo().performClick()
        assertEquals(1, exports.size)
        assertEquals(TasteSpec.EXPORT_DONE_MSG, toasts.last())
        val exported = exports.single()
        assertTrue(exported.contains("\"profile\""))
        assertTrue(exported.contains("\"listens\""))
        assertTrue(exported.contains("\"sessions\""))
        assertTrue(exported.contains("\"exportedAt\""))
        assertTrue(exported.contains("track-core-1"))
        assertTrue(exported.contains("listenedMs"))
        assertFalse(exported.contains("streamUrl"))
    }

    @Test
    @DisplayName("F22: Taste blend host shows BLENDING, disables, clears code only on Saved, keeps it on failures")
    fun F22TasteBlendHostOwnsBusyAndCodeRetention() {
        val toasts = mutableListOf<String>()
        val saveStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<TasteBlendOutcome>()
        val queuedOutcomes = ArrayDeque<TasteBlendOutcome>()
        var throwNext = false
        var saves = 0
        val host = object : TasteBlendHost {
            override suspend fun saveBlend(blend: TasteBlend): TasteBlendOutcome {
                saves += 1
                if (throwNext) {
                    throwNext = false
                    throw IllegalStateException("offline")
                }
                if (!saveStarted.isCompleted) {
                    saveStarted.complete(Unit)
                    return releaseFirst.await()
                }
                return queuedOutcomes.removeFirstOrNull()
                    ?: TasteBlendOutcome.Saved(added = 1, shared = 1, partial = false)
            }
        }
        val mine = TasteDna(
            version = 1,
            artists = listOf(
                DnaWeight("arijit singh", 4.0),
                DnaWeight("pritam", 2.0),
                DnaWeight("dua lipa", 1.0),
            ),
            genres = listOf(DnaWeight("bollywood", 3.0)),
            energy = 0.6,
            valence = 0.5,
            at = 0L,
        )
        val theirs = mine.copy(
            artists = listOf(
                DnaWeight("pritam", 3.0),
                DnaWeight("dua lipa", 2.0),
                DnaWeight("coldplay", 1.0),
            ),
        )
        val code = encodeTasteDna(theirs)
        val profile = TasteProfileUi(
            sessionCount = 2,
            artistCount = 3,
            epsilon = 0.2,
            artists = listOf(ArtistWeightUi("arijit singh", 4.0)),
            genres = emptyList(),
            languages = emptyList(),
            daypart = emptyMap(),
        )
        compose.setContent {
            TasteScreen(
                state = TasteUiState(profile = profile, myDna = mine),
                onBack = {},
                onToast = { toasts.add(it) },
                blendHost = host,
            )
        }
        compose.onNodeWithTag("taste-dna-input").performScrollTo().performTextInput(code)
        compose.onNodeWithTag("create-blend-btn").performScrollTo().performClick()
        compose.waitForIdle()
        assertTrue("blend save should start on tap", saveStarted.isCompleted)
        compose.onNodeWithText(TasteSpec.BLENDING).assertExists()
        compose.onNodeWithTag("create-blend-btn").assertIsNotEnabled()
        assertEquals(code, fieldText("taste-dna-input"))
        releaseFirst.complete(TasteBlendOutcome.NothingResolved)
        compose.waitForIdle()
        assertEquals(TasteDnaActions.NOTHING_RESOLVED, toasts.last())
        compose.onNodeWithText(TasteSpec.BLEND_BTN).assertExists()
        compose.onNodeWithTag("create-blend-btn").assertIsEnabled()
        assertEquals(code, fieldText("taste-dna-input"))

        queuedOutcomes.addLast(TasteBlendOutcome.Saved(added = 5, shared = 2, partial = true))
        compose.onNodeWithTag("create-blend-btn").performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals("BLEND CREATED · 5 SONGS · 2 SHARED · PARTIAL (TIME)", toasts.last())
        assertEquals("", fieldText("taste-dna-input"))

        compose.onNodeWithTag("taste-dna-input").performScrollTo().performTextInput(code)
        queuedOutcomes.addLast(TasteBlendOutcome.Failed)
        compose.onNodeWithTag("create-blend-btn").performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(TasteDnaActions.SAVE_FAILED, toasts.last())
        assertEquals(code, fieldText("taste-dna-input"))

        throwNext = true
        compose.onNodeWithTag("create-blend-btn").performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(TasteDnaActions.BLEND_FAILED, toasts.last())
        assertEquals(code, fieldText("taste-dna-input"))
        assertEquals(4, saves)
    }

    @Test
    @DisplayName("F22: legacy blend callback owns busy state, clears only when told, and toasts caught failures")
    fun F22TasteLegacyBlendCallbackBusyRetentionAndCaughtFailure() {
        val toasts = mutableListOf<String>()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Boolean>()
        var calls = 0
        var throwNext = false
        val mine = TasteDna(
            version = 1,
            artists = listOf(
                DnaWeight("arijit singh", 4.0),
                DnaWeight("pritam", 2.0),
                DnaWeight("dua lipa", 1.0),
            ),
            genres = listOf(DnaWeight("bollywood", 3.0)),
            energy = 0.6,
            valence = 0.5,
            at = 0L,
        )
        val theirs = mine.copy(
            artists = listOf(
                DnaWeight("pritam", 3.0),
                DnaWeight("dua lipa", 2.0),
                DnaWeight("coldplay", 1.0),
            ),
        )
        val code = encodeTasteDna(theirs)
        val profile = TasteProfileUi(
            sessionCount = 2,
            artistCount = 3,
            epsilon = 0.2,
            artists = listOf(ArtistWeightUi("arijit singh", 4.0)),
            genres = emptyList(),
            languages = emptyList(),
            daypart = emptyMap(),
        )
        compose.setContent {
            TasteScreen(
                state = TasteUiState(profile = profile, myDna = mine),
                onBack = {},
                onBlendCreated = {
                    calls += 1
                    if (throwNext) {
                        throwNext = false
                        throw IllegalStateException("store offline")
                    }
                    if (calls == 1) {
                        started.complete(Unit)
                        release.await()
                    } else {
                        false
                    }
                },
                onToast = { toasts.add(it) },
            )
        }
        compose.onNodeWithTag("taste-dna-input").performScrollTo().performTextInput(code)
        compose.onNodeWithTag("create-blend-btn").performScrollTo().performClick()
        compose.waitForIdle()
        assertTrue("legacy blend callback should start on tap", started.isCompleted)
        compose.onNodeWithText(TasteSpec.BLENDING).assertExists()
        compose.onNodeWithTag("create-blend-btn").assertIsNotEnabled()
        assertEquals(code, fieldText("taste-dna-input"))
        release.complete(true)
        compose.waitForIdle()
        assertEquals("", fieldText("taste-dna-input"))
        assertTrue("host owns success toasts; screen adds none", toasts.isEmpty())
        compose.onNodeWithText(TasteSpec.BLEND_BTN).assertExists()
        compose.onNodeWithTag("create-blend-btn").assertIsEnabled()

        // Boolean false retains the pasted code and emits no screen toast.
        compose.onNodeWithTag("taste-dna-input").performScrollTo().performTextInput(code)
        compose.onNodeWithTag("create-blend-btn").performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(code, fieldText("taste-dna-input"))
        assertTrue(toasts.isEmpty())
        assertEquals(2, calls)

        // A thrown callback maps to the exact TS caught toast, retains the
        // code, clears busy and leaves the control retryable.
        throwNext = true
        compose.onNodeWithTag("create-blend-btn").performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(TasteDnaActions.BLEND_FAILED, toasts.last())
        assertEquals(code, fieldText("taste-dna-input"))
        assertEquals(3, calls)
        compose.onNodeWithText(TasteSpec.BLEND_BTN).assertExists()
        compose.onNodeWithTag("create-blend-btn").assertIsEnabled()
    }

    @Test
    fun tasteScreenResetRequiresConfirmationAndExportFailureIsHonest() {
        val toasts = mutableListOf<String>()
        var resets = 0
        var exports = 0
        val profile = TasteProfileUi(
            sessionCount = 1,
            artistCount = 1,
            epsilon = 0.25,
            artists = listOf(ArtistWeightUi("arijit singh", 2.0)),
            genres = emptyList(),
            languages = emptyList(),
            daypart = emptyMap(),
        )
        compose.setContent {
            TasteScreen(
                state = TasteUiState(profile = profile, coreProfile = coreTasteFixture()),
                onBack = {},
                onExportJson = {
                    exports += 1
                    throw IllegalStateException("disk full")
                },
                onReset = { resets += 1 },
                onToast = { toasts.add(it) },
            )
        }
        compose.onNodeWithTag("taste-export").performScrollTo().performClick()
        assertEquals(1, exports)
        assertEquals(TasteSpec.EXPORT_FAIL_MSG, toasts.last())

        compose.onNodeWithTag("reset-confirm-panel").assertDoesNotExist()
        compose.onNodeWithTag("taste-reset").performScrollTo().performClick()
        compose.onNodeWithTag("reset-confirm-panel").assertExists()
        compose.onNodeWithText(TasteSpec.RESET_ALERT_TITLE.uppercase(Locale.ROOT)).assertExists()
        compose.onNodeWithText(TasteSpec.RESET_ALERT_BODY.uppercase(Locale.ROOT)).assertExists()
        compose.onNodeWithTag("reset-cancel").performScrollTo().performClick()
        compose.onNodeWithTag("reset-confirm-panel").assertDoesNotExist()
        assertEquals(0, resets)

        compose.onNodeWithTag("taste-reset").performScrollTo().performClick()
        compose.onNodeWithTag("reset-confirm").performScrollTo().performClick()
        compose.onNodeWithTag("reset-confirm-panel").assertDoesNotExist()
        assertEquals(1, resets)
        assertEquals(TasteSpec.RESET_DONE_MSG, toasts.last())
    }

    @Test
    fun tasteExportRefusesMissingCoreProfileHonestly() {
        val toasts = mutableListOf<String>()
        var exports = 0
        val profile = TasteProfileUi(
            sessionCount = 1,
            artistCount = 0,
            epsilon = 0.25,
            artists = emptyList(),
            genres = emptyList(),
            languages = emptyList(),
            daypart = emptyMap(),
        )
        compose.setContent {
            TasteScreen(
                state = TasteUiState(profile = profile),
                onBack = {},
                onExportJson = { exports += 1 },
                onToast = { toasts.add(it) },
            )
        }
        compose.onNodeWithTag("taste-export").performScrollTo().performClick()
        assertEquals(0, exports)
        assertEquals(TasteSpec.EXPORT_FAIL_MSG, toasts.last())
    }

    /**
     * F12: the daypart matrix measures its real window width and re-chunks the
     * five cells (3 columns at 1000dp, 1 column at 360dp) without a remount.
     */
    @Test
    fun F22TastePressableScaleCardsCompressAndRestore() {
        val toasts = mutableListOf<String>()
        val profile = TasteProfileUi(
            sessionCount = 1,
            artistCount = 0,
            epsilon = 0.25,
            artists = emptyList(),
            genres = emptyList(),
            languages = emptyList(),
            daypart = emptyMap(),
        )
        compose.setContent {
            TasteScreen(
                state = TasteUiState(profile = profile),
                onBack = {},
                onToast = { toasts.add(it) },
            )
        }
        val export = compose.onNodeWithTag("taste-export").performScrollTo()
        assertEquals(
            "unpressed PressableScale starts at 1.0",
            1f,
            export.fetchSemanticsNode().config[PressScaleSemanticsKey],
            0.001f,
        )

        compose.mainClock.autoAdvance = false
        export.performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(1_000)
        val pressedScale = export.fetchSemanticsNode().config[PressScaleSemanticsKey]
        assertEquals("press must settle at 0.965", 0.965f, pressedScale, 0.001f)

        export.performTouchInput { up() }
        compose.mainClock.advanceTimeBy(1_000)
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        assertEquals(
            "release must spring back to 1.0",
            1f,
            export.fetchSemanticsNode().config[PressScaleSemanticsKey],
            0.01f,
        )
        assertEquals(TasteSpec.EXPORT_FAIL_MSG, toasts.last())
    }

    /**
     * F22: the 34dp artist boost/mute actions are PressableScale surfaces
     * (TS `styles.miniBtn`), compress on press, restore on release, and are
     * disabled while the screen is busy.
     */
    @Test
    fun F22TasteArtistMiniActionsArePressableScaleSurfaces() {
        val boosted = mutableListOf<String>()
        val muted = mutableListOf<Pair<String, Boolean>>()
        val toasts = mutableListOf<String>()
        val profile = TasteProfileUi(
            sessionCount = 2,
            artistCount = 1,
            epsilon = 0.25,
            artists = listOf(ArtistWeightUi("arijit singh", 2.0)),
            genres = emptyList(),
            languages = emptyList(),
            daypart = emptyMap(),
        )
        var busy by mutableStateOf(false)
        compose.setContent {
            TasteScreen(
                state = TasteUiState(profile = profile, busy = busy),
                onBack = {},
                onBoostArtist = { boosted.add(it) },
                onToggleMute = { artist, wasMuted -> muted.add(artist to wasMuted) },
                onToast = { toasts.add(it) },
            )
        }

        val boost = compose.onNodeWithTag("boost-arijit singh").performScrollTo()
        val mute = compose.onNodeWithTag("mute-arijit singh").performScrollTo()
        assertEquals(1f, boost.fetchSemanticsNode().config[PressScaleSemanticsKey], 0.001f)
        assertEquals(1f, mute.fetchSemanticsNode().config[PressScaleSemanticsKey], 0.001f)

        compose.mainClock.autoAdvance = false
        boost.performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(1_000)
        assertEquals(
            "artist boost must settle at 0.965",
            0.965f,
            boost.fetchSemanticsNode().config[PressScaleSemanticsKey],
            0.001f,
        )
        boost.performTouchInput { up() }
        compose.mainClock.advanceTimeBy(1_000)
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        assertEquals(
            "release must spring back to 1.0",
            1f,
            boost.fetchSemanticsNode().config[PressScaleSemanticsKey],
            0.01f,
        )
        assertEquals(listOf("arijit singh"), boosted)
        assertEquals("Arijit Singh boosted", toasts.last())

        compose.onNodeWithTag("mute-arijit singh").performScrollTo().performClick()
        assertEquals(listOf("arijit singh" to false), muted)
        assertEquals("Arijit Singh muted", toasts.last())

        compose.runOnIdle { busy = true }
        compose.waitForIdle()
        compose.onNodeWithTag("boost-arijit singh").assertIsNotEnabled()
        compose.onNodeWithTag("mute-arijit singh").assertIsNotEnabled()
        compose.onNodeWithTag("boost-arijit singh").performClick()
        assertEquals("disabled boost must not fire", listOf("arijit singh"), boosted)
    }

    /**
     * F22: the Taste DNA topBar back control is the shipped PressableScale
     * surface (TS wraps the bare chevron in `PressableScale`, not Brutal):
     * it compresses to 0.965 over 110ms, restores on release and calls onBack.
     */
    @Test
    fun F22TasteBackControlIsPressableScaleSurface() {
        var backs = 0
        val profile = TasteProfileUi(
            sessionCount = 1,
            artistCount = 0,
            epsilon = 0.25,
            artists = emptyList(),
            genres = emptyList(),
            languages = emptyList(),
            daypart = emptyMap(),
        )
        compose.setContent {
            TasteScreen(
                state = TasteUiState(profile = profile),
                onBack = { backs++ },
            )
        }
        val back = compose.onNodeWithTag("taste-back")
        assertEquals(
            "unpressed Taste back starts at 1.0",
            1f,
            back.fetchSemanticsNode().config[PressScaleSemanticsKey],
            0.001f,
        )

        compose.mainClock.autoAdvance = false
        back.performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(1_000)
        assertEquals(
            "Taste back must settle at 0.965",
            0.965f,
            back.fetchSemanticsNode().config[PressScaleSemanticsKey],
            0.001f,
        )
        back.performTouchInput { up() }
        compose.mainClock.advanceTimeBy(1_000)
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        assertEquals(
            "release must spring back to 1.0",
            1f,
            back.fetchSemanticsNode().config[PressScaleSemanticsKey],
            0.01f,
        )
        assertEquals("the PressableScale surface must invoke onBack", 1, backs)
    }

    @Test
    fun F12TasteDaypartMatrixUsesWindowWidthAdaptiveColumns() {
        val profile = TasteProfileUi(
            sessionCount = 5,
            artistCount = 1,
            epsilon = 0.25,
            artists = listOf(ArtistWeightUi("arijit singh", 2.0)),
            genres = emptyList(),
            languages = emptyList(),
            daypart = TasteSpec.BLOCK_LABELS.associate { (block, _) ->
                TasteSpec.daypartKey(block) to DaypartCellUi(listOf("arijit singh"), 0.5, 2)
            },
        )
        var width by mutableStateOf(1000.dp)
        compose.setContent {
            Box(modifier = Modifier.requiredSize(width = width, height = 1800.dp)) {
                TasteScreen(state = TasteUiState(profile = profile), onBack = {})
            }
        }

        fun cellY(block: String): Float =
            compose.onNodeWithTag("daypart-$block").fetchSemanticsNode().positionInRoot.y

        val wideMorning = cellY("morning")
        assertEquals(wideMorning.toDouble(), cellY("afternoon").toDouble(), 0.5)
        assertEquals(wideMorning.toDouble(), cellY("evening").toDouble(), 0.5)
        assertEquals(cellY("night").toDouble(), cellY("lateNight").toDouble(), 0.5)
        assertTrue("night must wrap below the first expanded row", cellY("night") > wideMorning)

        compose.runOnIdle { width = 360.dp }
        compose.waitForIdle()

        val compactYs = TasteSpec.BLOCK_LABELS.map { (block, _) -> cellY(block) }
        assertEquals("compact width must stack one cell per row", compactYs.sorted(), compactYs)
        assertEquals(5, compactYs.distinct().size)
    }

    /**
     * F12: the Premium feature list follows the same measured window width
     * (2 columns at 1000dp, 1 column at 360dp).
     */
    @Test
    fun F12PremiumFeatureRowsUseWindowWidthAdaptiveColumns() {
        val first = "Ad-free music, forever"
        val second = "Unlimited skips and replays"
        val third = "Offline downloads for any song"
        var width by mutableStateOf(1000.dp)
        compose.setContent {
            Box(modifier = Modifier.requiredSize(width = width, height = 1600.dp)) {
                PremiumScreen(onBack = {})
            }
        }

        fun featureY(text: String): Float =
            compose.onNodeWithText(text).fetchSemanticsNode().positionInRoot.y

        assertEquals(featureY(first).toDouble(), featureY(second).toDouble(), 0.5)
        assertTrue("third feature must wrap below the expanded row", featureY(third) > featureY(first))

        compose.runOnIdle { width = 360.dp }
        compose.waitForIdle()

        val compactYs = listOf(first, second, third).map(::featureY)
        assertEquals("compact width must stack one feature per row", compactYs.sorted(), compactYs)
        assertEquals(3, compactYs.distinct().size)
    }

    private fun statsFixture(): ListeningStats = ListeningStats(
        totalPlays = 42,
        distinctTracks = 17,
        topArtists = listOf(
            TopArtist("arijit singh", 12),
            TopArtist("pritam", 5),
        ),
        topTracks = listOf(
            PlayCountEntry(
                track = Track(
                    id = "t1",
                    title = "Kesariya",
                    artist = "Arijit Singh",
                    artwork = "",
                    duration = 240.0,
                    source = TrackSource.SAAVN,
                ),
                count = 8,
                lastAt = 1_000L,
            ),
        ),
        minutesEstimate = 125.0,
    )

    private fun summaryFixture(): RewindSummaryUi = RewindSummaryUi(
        streams = 1234,
        minutes = 5678,
        topArtist = RewindPersonUi("Arijit Singh", 120),
        topTrack = RewindTrackUi("Kesariya", "Arijit Singh", 90),
        midnight = RewindTrackUi("Tum Hi Ho", "Arijit Singh", 12),
        aura = RewindAuraUi("GOLDEN_HOUR", 0.8, 0.7),
        streakDays = 3,
        streakEndTs = 1_772_000_000_000L,
    )

    @Test
    @DisplayName("F21: Stats loading state shows honest crunching copy before data arrives")
    fun statsScreenLoadingStateIsHonest() {
        val loading = mutableStateOf(true)
        compose.setContent {
            StatsScreen(
                state = StatsUiState(
                    stats = statsFixture(),
                    rewind = RewindUiState.Empty,
                    radar = null,
                    loading = loading.value,
                ),
                onBack = {},
            )
        }
        compose.onNodeWithText(StatsSpec.WINDOW_LABEL).assertExists()
        compose.onNodeWithText(StatsSpec.LOADING).assertExists()
        compose.onNodeWithTag("stats-audit-box").assertDoesNotExist()

        compose.runOnIdle { loading.value = false }
        compose.onNodeWithText(StatsSpec.LOADING).assertDoesNotExist()
        compose.onNodeWithTag("stats-audit-box").assertExists()
    }

    @Test
    @DisplayName("F21: Stats radar share shows SHARING… and ignores repeat taps while busy")
    fun statsRadarShareBusyState() {
        val shares = mutableListOf<String>()
        val sharing = mutableStateOf(true)
        val radar = RadarAxesUi(0.9, 0.8, 0.7, 0.6, 0.5, 0.4)
        compose.setContent {
            StatsScreen(
                state = StatsUiState(
                    stats = statsFixture(),
                    rewind = RewindUiState.Empty,
                    radar = radar,
                    radarSharing = sharing.value,
                ),
                onBack = {},
                onShareRadar = { shares.add(it) },
            )
        }
        compose.onNodeWithText(StatsSpec.RADAR_SHARING).assertExists()
        compose.onNodeWithTag("radar-share").performScrollTo().assertIsNotEnabled()
        assertTrue(shares.isEmpty())

        compose.runOnIdle { sharing.value = false }
        compose.onNodeWithText(StatsSpec.RADAR_SHARE).assertExists()
        compose.onNodeWithTag("radar-share").performScrollTo().assertIsEnabled().performClick()
        assertEquals(listOf(radar.shareText()), shares)
    }

    @Test
    fun statsScreenRendersRewindRadarClockAndWires() {
        val rewindShares = mutableListOf<String>()
        val radarShares = mutableListOf<String>()
        var tasteOpened = 0
        var playedTrack = -1
        val byHour = MutableList(24) { 0 }
        byHour[0] = 5
        byHour[12] = 10
        byHour[23] = 2
        val state = StatsUiState(
            stats = statsFixture(),
            rewind = RewindUiState.Summary(summaryFixture()),
            radar = RadarAxesUi(0.9, 0.8, 0.7, 0.6, 0.5, 0.4),
            byHour = byHour,
            streakDays = 3,
            skipRate = 0.12,
            sessionCount = 4,
        )
        compose.setContent {
            StatsScreen(
                state = state,
                onBack = {},
                onOpenTaste = { tasteOpened += 1 },
                onShareRewind = { rewindShares.add(it) },
                onShareRadar = { radarShares.add(it) },
                onPlayTrack = { playedTrack = it },
            )
        }
        compose.onNodeWithText(StatsSpec.WINDOW_LABEL).assertExists()
        compose.onNodeWithText("THE HEADLINER").assertExists()
        compose.onNodeWithText(StatsSpec.streakLine(3, 0.12, 4)).assertExists()
        compose.onNodeWithTag("taste-radar").assertExists()
        compose.onNodeWithContentDescription("TROPHY #1").assertExists()
        compose.onNodeWithTag("listening-clock").assertExists()
        compose.onNodeWithTag("clock-bar-12").assertExists()

        compose.onNodeWithTag("radar-share").performScrollTo().performClick()
        assertEquals(
            listOf(RadarAxesUi(0.9, 0.8, 0.7, 0.6, 0.5, 0.4).shareText()),
            radarShares,
        )
        compose.onNodeWithTag("rewind-share-0").performScrollTo().performClick()
        assertTrue(rewindShares.single().startsWith("MY MONTH IN MUSIC · TSF REWIND"))
        compose.onNodeWithTag("top-track-0").performScrollTo().performClick()
        assertEquals(0, playedTrack)
        compose.onNodeWithTag("stats-dna-entry").performScrollTo().performClick()
        assertEquals(1, tasteOpened)
    }

    @Test
    @DisplayName("F21: Stats audit, rewind and radar chrome match the shipped broadsheet")
    fun F21StatsBroadsheetChromeParity() {
        val byHour = MutableList(24) { 0 }
        byHour[0] = 5
        byHour[12] = 10
        val state = StatsUiState(
            stats = statsFixture(),
            rewind = RewindUiState.Summary(summaryFixture()),
            radar = RadarAxesUi(0.9, 0.8, 0.7, 0.6, 0.5, 0.4),
            byHour = byHour,
            streakDays = 3,
            skipRate = 0.12,
            sessionCount = 4,
        )
        compose.setContent {
            StatsScreen(state = state, onBack = {})
        }

        // Audit box: acid header row spans the card top, cells follow, streak foot below.
        compose.onNodeWithTag("stats-audit-box").assertExists()
        compose.onNodeWithTag("stats-audit-head").assertExists()
        compose.onNodeWithText(StatsSpec.AUDIT_WINDOW).assertExists()
        compose.onNodeWithText(StatsSpec.AUDIT_RULE).assertExists()
        compose.onNodeWithText("2h 5m").assertExists()
        compose.onNodeWithText("42").assertExists()
        compose.onNodeWithText("17").assertExists()
        compose.onNodeWithTag("stats-streak-line").assertExists()
        val box = compose.onNodeWithTag("stats-audit-box").fetchSemanticsNode().boundsInRoot
        val head = compose.onNodeWithTag("stats-audit-head").fetchSemanticsNode().boundsInRoot
        val streak = compose.onNodeWithTag("stats-streak-line").fetchSemanticsNode().boundsInRoot
        assertEquals(box.left, head.left, 1f)
        assertEquals(box.right, head.right, 1f)
        assertTrue("audit header must sit at the top of the box", head.top >= box.top - 1f)
        assertTrue("streak foot must sit below the audit header", streak.top >= head.bottom)

        // Rewind card surface is the shipped 260×320 paper2 card with hard shadow.
        compose.onNodeWithTag("rewind-card-surface-0")
            .assertExists()
            .assertWidthIsEqualTo(260.dp)
            .assertHeightIsEqualTo(320.dp)

        // Taste radar renders the six shipped axis labels around the fix-sized chart.
        compose.onNodeWithTag("taste-radar").assertExists()
        RadarSpec.AXIS_LABELS.forEach { label ->
            compose.onNodeWithTag("radar-axis-$label").assertExists().assertTextEquals(label)
        }
    }

    @Test
    fun statsRewindTriStateKeepsUnavailableDistinctFromEmpty() {
        val rewind = mutableStateOf<RewindUiState>(RewindUiState.Unavailable)
        val radar = mutableStateOf<RadarAxesUi?>(null)
        compose.setContent {
            StatsScreen(
                state = StatsUiState(
                    stats = statsFixture(),
                    rewind = rewind.value,
                    radar = radar.value,
                ),
                onBack = {},
            )
        }
        compose.onNodeWithTag("rewind-unavailable").assertExists()
        compose.onNodeWithTag("rewind-empty").assertDoesNotExist()
        compose.onNodeWithText(StatsSpec.RADAR_EMPTY_UNAVAILABLE).assertExists()

        compose.runOnIdle {
            rewind.value = RewindUiState.Empty
            radar.value = RadarAxesUi(0.0, 0.0, 0.0, 0.0, 0.0, 0.0)
        }
        compose.onNodeWithTag("rewind-empty").assertExists()
        compose.onNodeWithTag("rewind-unavailable").assertDoesNotExist()
        compose.onNodeWithText(StatsSpec.REWIND_EMPTY_TITLE).assertExists()
        compose.onNodeWithText(StatsSpec.RADAR_EMPTY_COLD).assertExists()
    }

    @Test
    fun statsScreenCapsSessionsAndReflectsResumeAndDecadeBusyStates() {
        val resumeBusy = mutableStateOf<String?>("s1")
        val decadeBusy = mutableStateOf(true)
        val resumes = mutableListOf<String>()
        val decades = mutableListOf<Int>()
        val sessions = listOf(
            SessionSnapshotUi("s1", "Late night", listOf("t1", "t2"), 1_700_000_000_000L),
            SessionSnapshotUi("s2", "Commute", listOf("t3"), 1_700_000_100_000L),
            SessionSnapshotUi("s3", "Focus", listOf("t4"), 1_700_000_200_000L),
            SessionSnapshotUi("s4", "Overflow", listOf("t5"), 1_700_000_300_000L),
        )
        compose.setContent {
            StatsScreen(
                state = StatsUiState(
                    stats = statsFixture(),
                    rewind = RewindUiState.Empty,
                    radar = null,
                    sessions = sessions,
                    timeMachine = TimeMachineUi(
                        dayStartTs = 1_623_715_200_000L,
                        minutes = 30,
                        streams = 12,
                        topTracks = emptyList(),
                    ),
                    resumeBusyId = resumeBusy.value,
                    decadeBusy = decadeBusy.value,
                ),
                onBack = {},
                onResumeSession = { resumes.add(it) },
                onDecadeRadio = { decades.add(it) },
            )
        }
        compose.onNodeWithTag("resume-session-s4").assertDoesNotExist()
        compose.onNodeWithText(StatsSpec.SESSION_RESUMING).assertExists()
        compose.onNodeWithText(StatsSpec.DECADE_BUSY).assertExists()
        compose.onNodeWithTag("resume-session-s1").assertIsNotEnabled()
        compose.onNodeWithTag("resume-session-s2").assertIsNotEnabled()
        compose.onNodeWithTag("decade-radio-btn").assertIsNotEnabled()

        compose.runOnIdle {
            resumeBusy.value = null
            decadeBusy.value = false
        }
        compose.onNodeWithText(StatsSpec.SESSION_RESUMING).assertDoesNotExist()
        compose.onNodeWithTag("resume-session-s1").assertIsEnabled()
            .performScrollTo().performClick()
        assertEquals(listOf("s1"), resumes)
        compose.onNodeWithTag("decade-radio-btn").assertIsEnabled()
            .performScrollTo().performClick()
        assertEquals(listOf(2021), decades)
    }

    private fun statsHostTrack(id: String, year: Int?): Track = Track(
        id = id,
        title = "Host Track $id",
        artist = "Artist",
        artwork = "",
        duration = 180.0,
        source = TrackSource.SAAVN,
        year = year,
    )

    @Test
    @DisplayName("F21: Stats playback host owns busy state, queued counts, undated copy, and fresh kill-switch check")
    fun F21StatsPlaybackHostOwnsResumeAndDecadeFlow() {
        val resumeStarted = CompletableDeferred<Unit>()
        val resumeRelease = CompletableDeferred<List<Track>>()
        val calls = mutableListOf<String>()
        val toasts = mutableListOf<String>()
        var brainDisabled = false
        val sessionRows = listOf(statsHostTrack("s1", 1999), statsHostTrack("s2", 2000))
        val decadeRows = listOf(
            statsHostTrack("d1", 1999),
            statsHostTrack("d2", null),
            statsHostTrack("d3", 0),
        )
        val host = object : StatsPlaybackHost {
            override suspend fun resumeSession(sessionId: String): List<Track>? {
                calls.add("resume:$sessionId")
                if (sessionId == "s1") {
                    resumeStarted.complete(Unit)
                    return resumeRelease.await()
                }
                return null
            }

            override suspend fun playQueue(tracks: List<Track>, startIndex: Int): Int {
                calls.add("queue:${tracks.size}:$startIndex")
                return tracks.size
            }

            override suspend fun isBrainDisabled(): Boolean {
                calls.add("disabled")
                return brainDisabled
            }

            override suspend fun decadeRadio(year: Int): DecadeRadioMix {
                calls.add("radio:$year")
                return DecadeRadioMix(1990, "1990s", thin = true, tracks = decadeRows)
            }
        }
        val sessions = listOf(
            SessionSnapshotUi("s1", "Late night", listOf("a", "b"), 1_700_000_000_000L),
            SessionSnapshotUi("s2", "Commute", listOf("c"), 1_700_000_100_000L),
        )
        compose.setContent {
            StatsScreen(
                state = StatsUiState(
                    stats = statsFixture(),
                    rewind = RewindUiState.Empty,
                    radar = null,
                    sessions = sessions,
                    timeMachine = TimeMachineUi(
                        dayStartTs = 1_623_715_200_000L,
                        minutes = 30,
                        streams = 12,
                        topTracks = emptyList(),
                    ),
                ),
                onBack = {},
                onToast = { toasts.add(it) },
                playbackHost = host,
            )
        }
        compose.onNodeWithTag("resume-session-s1").performScrollTo().performClick()
        compose.waitForIdle()
        assertTrue("resume should start on tap", resumeStarted.isCompleted)
        compose.onNodeWithText(StatsSpec.SESSION_RESUMING).assertExists()
        compose.onNodeWithTag("resume-session-s2").assertIsNotEnabled()
        resumeRelease.complete(sessionRows)
        compose.waitForIdle()
        compose.onNodeWithText(StatsSpec.SESSION_RESUMING).assertDoesNotExist()
        assertEquals("RESUMED · 2 SONGS · MOSTLY YOUR SESSION", toasts.last())
        assertEquals(listOf("resume:s1", "queue:2:0"), calls)

        compose.onNodeWithTag("resume-session-s2").performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(StatsSpec.SESSION_EMPTY, toasts.last())

        calls.clear()
        compose.onNodeWithTag("decade-radio-btn").performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(listOf("disabled", "radio:2021", "queue:3:0"), calls)
        assertEquals("THE SOUND OF 1990s · THIN CATALOG · 3 SONGS · 2 UNDATED", toasts.last())

        compose.runOnIdle { brainDisabled = true }
        calls.clear()
        compose.onNodeWithTag("decade-radio-btn").performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(listOf("disabled"), calls)
        assertEquals(StatsSpec.DECADE_BRAIN_OFF, toasts.last())
    }

    @Test
    fun genreExplorerBubblesAreClickable() {
        val played = mutableListOf<String>()
        compose.setContent {
            GenreExplorerScreen(
                onBack = {},
                onPlayGenre = { played.add(it) },
            )
        }
        compose.onNodeWithText("GENRE EXPLORER").assertExists()
        compose.onNodeWithTag("genre-map").assertExists()
        compose.onNodeWithTag("genre-bollywood").assertExists().performClick()
        assertEquals(listOf("bollywood"), played)
        compose.onNodeWithTag("genre-metal").assertExists()
    }

    @Test
    @DisplayName("F26: Genre Explorer back control is the shipped bare 34dp square")
    fun F26GenreBackControlIsBare34Square() {
        var backs = 0
        compose.setContent {
            GenreExplorerScreen(onBack = { backs += 1 })
        }
        compose.onNodeWithTag("genre-back")
            .assertWidthIsEqualTo(34.dp)
            .assertHeightIsEqualTo(34.dp)
            .performClick()
        assertEquals(1, backs)
    }

    @Test
    @DisplayName("F21: Stats topBar Taste DNA control is the shipped 38dp brutal square")
    fun F21StatsTasteDnaTopBarControlIs38Square() {
        var tasteOpened = 0
        compose.setContent {
            StatsScreen(
                state = StatsUiState(
                    stats = statsFixture(),
                    rewind = RewindUiState.Empty,
                    radar = null,
                ),
                onBack = {},
                onOpenTaste = { tasteOpened += 1 },
            )
        }
        compose.onNodeWithTag("stats-taste-btn")
            .assertWidthIsEqualTo(38.dp)
            .assertHeightIsEqualTo(38.dp)
            .performClick()
        assertEquals(1, tasteOpened)
    }

    @Test
    @DisplayName("F26: genre tap runs clean search + queue, guards repeats, and toasts the resolved count")
    fun F26GenreTapOwnsSearchQueueToastsAndBusyGuard() {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<List<Track>>()
        val calls = mutableListOf<String>()
        val toasts = mutableListOf<String>()
        val rows = (1..4).map { index ->
            Track(
                id = "g$index",
                title = "Genre Song $index",
                artist = "Artist",
                artwork = "",
                duration = 180.0,
                source = TrackSource.SAAVN,
            )
        }
        var searches = 0
        val host = object : GenrePlaybackHost {
            override suspend fun searchRows(query: String, limit: Int): List<Track> {
                searches += 1
                calls.add("search:$query:$limit")
                if (searches == 1) {
                    started.complete(Unit)
                    return release.await()
                }
                return rows
            }

            override suspend fun playQueue(tracks: List<Track>, startIndex: Int): Int {
                calls.add("queue:${tracks.size}:$startIndex")
                return tracks.size
            }
        }
        compose.setContent {
            GenreExplorerScreen(
                onBack = {},
                playbackHost = host,
                onToast = { toasts.add(it) },
            )
        }
        compose.onNodeWithTag("genre-bollywood").performClick()
        compose.waitForIdle()
        assertTrue("search should start on tap", started.isCompleted)
        compose.onNodeWithTag("genre-loading-bollywood").assertExists()
        compose.onNodeWithTag("genre-metal").performClick()
        compose.waitForIdle()
        assertEquals(1, searches)
        release.complete(rows)
        compose.waitForIdle()
        assertEquals(listOf("search:bollywood songs:16", "queue:4:0"), calls)
        assertEquals(listOf("BOLLYWOOD · 4 SONGS"), toasts)
        compose.onNodeWithTag("genre-loading-bollywood").assertDoesNotExist()
    }

    @Test
    @DisplayName("F26: genre tap emits exact empty/queue-failed/caught toasts and clears busy for retry")
    fun F26GenreTapHonestOutcomes() {
        var mode = "empty"
        val toasts = mutableListOf<String>()
        val rows = listOf(
            Track(
                id = "g1",
                title = "Genre Song",
                artist = "Artist",
                artwork = "",
                duration = 180.0,
                source = TrackSource.SAAVN,
            ),
            Track(
                id = "g2",
                title = "Genre Song 2",
                artist = "Artist",
                artwork = "",
                duration = 180.0,
                source = TrackSource.SAAVN,
            ),
        )
        val host = object : GenrePlaybackHost {
            override suspend fun searchRows(query: String, limit: Int): List<Track> {
                if (mode == "throw") throw IllegalStateException("offline")
                return if (mode == "empty") emptyList() else rows
            }

            override suspend fun playQueue(tracks: List<Track>, startIndex: Int): Int =
                if (mode == "zero") 0 else tracks.size
        }
        compose.setContent {
            GenreExplorerScreen(
                onBack = {},
                playbackHost = host,
                onToast = { toasts.add(it) },
            )
        }
        compose.onNodeWithTag("genre-bollywood").performClick()
        compose.waitForIdle()
        compose.runOnIdle { mode = "zero" }
        compose.onNodeWithTag("genre-bollywood").performClick()
        compose.waitForIdle()
        compose.runOnIdle { mode = "throw" }
        compose.onNodeWithTag("genre-bollywood").performClick()
        compose.waitForIdle()
        compose.runOnIdle { mode = "ok" }
        compose.onNodeWithTag("genre-bollywood").performClick()
        compose.waitForIdle()
        assertEquals(
            listOf(
                "NO BOLLYWOOD ROWS IN THE CATALOG YET",
                "COULD NOT START BOLLYWOOD — NOTHING RESOLVED",
                "THE MAP IS QUIET RIGHT NOW — TRY AGAIN",
                "BOLLYWOOD · 2 SONGS",
            ),
            toasts,
        )
        compose.onNodeWithTag("genre-loading-bollywood").assertDoesNotExist()
    }

    @Test
    fun aiScreenDeepLinksToWireWithBack() {
        var backs = 0
        compose.setContent {
            AiScreen(
                state = WireUiState(),
                onBack = { backs += 1 },
            )
        }
        compose.onNodeWithText(WireSpec.KICKER).assertIsDisplayed()
        compose.onNodeWithTag("ai-back").performClick()
        assertEquals(1, backs)
    }
}
