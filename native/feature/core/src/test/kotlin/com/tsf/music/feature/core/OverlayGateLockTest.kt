package com.tsf.music.feature.core

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.io.File

class OverlayGateLockTest {
    @DisplayName("F10: WhatsNewDialog shows once, marks seen, close writes dismissed timestamp")
    @Test
    fun whatsNewShowsOnceMarksSeenAndCloseWritesDismissedTimestamp() {
        val storage = MemoryOverlayStorage()
        assertTrue(WhatsNewModel.shouldShow(storage))
        assertEquals("tsf.whatsNew.v5_3_0", WhatsNewSpec.SEEN_KEY)
        assertEquals("tsf.whatsNewDismissed", WhatsNewSpec.DISMISSED_KEY)
        assertEquals(7, WhatsNewSpec.CHANGES.size)
        assertTrue(WhatsNewSpec.CHANGES.first().startsWith("ALBUMS PLAY LIKE ALBUMS"))
        assertTrue(WhatsNewSpec.CHANGES.first().contains("71,750 songs"))
        assertTrue(WhatsNewSpec.CHANGES.last().startsWith("As always: zero servers, zero accounts, zero telemetry"))
        assertEquals("MORNING EDITION · EXTRA", WhatsNewSpec.KICKER)
        assertEquals("TSF MUSIC 5.3.0 — SPOTIFY RE INTELLIGENCE & AUDIO LIFT", WhatsNewSpec.VERSION_LINE)
        assertEquals("START READING ▸", WhatsNewSpec.CTA_LABEL)
        assertEquals(360, WhatsNewSpec.SHEET_MAX_WIDTH_DP)
        assertEquals(380, WhatsNewSpec.SCROLL_MAX_HEIGHT_DP)
        assertEquals(8, WhatsNewSpec.SHADOW_DP)

        WhatsNewModel.markSeen(storage)
        assertEquals("1", storage.get(WhatsNewSpec.SEEN_KEY))
        assertFalse(WhatsNewModel.shouldShow(storage))

        WhatsNewModel.dismiss(storage, 1_700_000_000_123L)
        assertEquals("1700000000123", storage.get(WhatsNewSpec.DISMISSED_KEY))
        assertEquals("1", storage.get(WhatsNewSpec.SEEN_KEY))
    }

    @DisplayName("F10: onboarding gate races mindbeat ready 4s and honors the dual done flag")
    @Test
    fun gateRacesMindbeatReadyWithFourSecondsAndHonorsDualDoneFlag() = runBlocking {
        val prefs = MemoryOverlayStorage()
        val ledger = MemoryOverlayStorage(mapOf(OnboardingSpec.DONE_KEY to "true"))
        val timeoutSeen = mutableListOf<Long>()
        var readyCalls = 0
        val kvDone = OverlayGate.decideOnboarding(
            prefs = prefs,
            ledger = ledger,
            ready = { readyCalls += 1 },
            awaitReady = { timeout, ready ->
                timeoutSeen += timeout
                ready()
            },
            sleep = { error("done gate must not poll") },
        )
        assertFalse(kvDone.show)
        assertEquals(1, readyCalls)
        assertEquals(listOf(OnboardingSpec.READY_TIMEOUT_MS), timeoutSeen)

        val prefsDone = MemoryOverlayStorage(mapOf(OnboardingSpec.DONE_KEY to "1"))
        val prefOnly = OverlayGate.decideOnboarding(
            prefs = prefsDone,
            ledger = MemoryOverlayStorage(),
            ready = {},
            awaitReady = { _, ready -> ready() },
            sleep = { error("done gate must not poll") },
        )
        assertFalse(prefOnly.show)

        val notDone = OverlayGate.decideOnboarding(
            prefs = MemoryOverlayStorage(mapOf(WhatsNewSpec.DISMISSED_KEY to "1700")),
            ledger = MemoryOverlayStorage(),
            ready = {},
            awaitReady = { _, ready -> ready() },
            sleep = { error("dismissed flag must not poll") },
        )
        assertTrue(notDone.show)
    }

    @Test
    fun gatePollsDismissedAtSixHundredMsFiftyTimesAndStopsWhenDismissed() = runBlocking {
        val prefs = MemoryOverlayStorage()
        val delays = mutableListOf<Long>()
        var polls = 0
        val early = OverlayGate.decideOnboarding(
            prefs = prefs,
            ledger = MemoryOverlayStorage(),
            ready = {},
            awaitReady = { _, ready -> ready() },
            sleep = { ms ->
                delays += ms
                polls += 1
                if (polls == 2) prefs.set(WhatsNewSpec.DISMISSED_KEY, "1700")
            },
        )
        assertTrue(early.show)
        assertEquals(listOf(600L, 600L), delays)

        val neverPrefs = MemoryOverlayStorage()
        val neverDelays = mutableListOf<Long>()
        val capped = OverlayGate.decideOnboarding(
            prefs = neverPrefs,
            ledger = MemoryOverlayStorage(),
            ready = {},
            awaitReady = { _, ready -> ready() },
            sleep = { ms -> neverDelays += ms },
        )
        assertTrue(capped.show)
        assertEquals(50, neverDelays.size)
        assertTrue(neverDelays.all { it == 600L })
    }

    @Test
    fun progressCodecIsJsonRoundTripAndResumesValidatedCheckpoint() = runBlocking {
        val progress = OnboardingProgress(
            step = OnboardingStep.GENRES,
            name = "A\"r\\u\nn",
            picked = listOf("Arijit Singh", "AP Dhillon", "DIVINE"),
            genres = listOf("bollywood", "lofi"),
        )
        val encoded = OnboardingProgressCodec.encode(progress)
        assertTrue(encoded.startsWith("{\"step\":\"genres\",\"name\":\""))
        assertTrue(encoded.contains("\"picked\":[\"Arijit Singh\",\"AP Dhillon\",\"DIVINE\"]"))
        assertEquals(progress, OnboardingProgressCodec.decode(encoded))
        assertNull(OnboardingProgressCodec.decode("not json"))
        assertNull(OnboardingProgressCodec.decode("{\"step\":\"name\"}"))
        assertNull(OnboardingProgressCodec.decode(""))

        val prefs = MemoryOverlayStorage(
            mapOf(
                OnboardingSpec.PROGRESS_KEY to encoded,
                WhatsNewSpec.DISMISSED_KEY to "1",
            ),
        )
        val resumed = OverlayGate.decideOnboarding(
            prefs = prefs,
            ledger = MemoryOverlayStorage(),
            ready = {},
            awaitReady = { _, ready -> ready() },
            sleep = { error("dismissed flag must not poll") },
        )
        assertTrue(resumed.show)
        assertEquals(progress, resumed.resumed)

        val restored = OnboardingModel.initial(resumed.resumed)
        assertEquals(OnboardingStep.GENRES, restored.step)
        assertEquals("A\"r\\u\nn", restored.name)
        assertEquals(setOf("Arijit Singh", "AP Dhillon", "DIVINE"), restored.picked)
        assertEquals(setOf("bollywood", "lofi"), restored.genres)
    }

    @Test
    fun onboardingModelEnforcesArtistBoundsLabelsSearchAndMoreChunks() {
        var state = OnboardingModel.initial(null)
        assertEquals(OnboardingStep.NAME, state.step)
        assertTrue(OnboardingModel.ctaDisabled(state))
        state = OnboardingModel.setName(state, "x".repeat(40))
        assertEquals(OnboardingSpec.NAME_MAX_CHARS, state.name.length)
        assertFalse(OnboardingModel.ctaDisabled(state))

        val prefs = MemoryOverlayStorage()
        state = OnboardingModel.goStep(prefs, state, OnboardingStep.ARTISTS)
        assertEquals(OnboardingStep.ARTISTS, state.step)
        val saved = OnboardingProgressCodec.decode(prefs.get(OnboardingSpec.PROGRESS_KEY))
        assertNotNull(saved)
        assertEquals(OnboardingStep.ARTISTS, saved!!.step)
        assertEquals("x".repeat(24), saved.name)

        assertEquals("Choose 3 artists", OnboardingModel.ctaLabel(state))
        assertTrue(OnboardingModel.ctaDisabled(state))
        state = OnboardingModel.toggleArtist(state, "Arijit Singh")
        assertEquals("Choose 2 more", OnboardingModel.ctaLabel(state))
        assertTrue(OnboardingModel.ctaDisabled(state))
        state = OnboardingModel.toggleArtist(state, "AP Dhillon")
        assertEquals("Choose 1 more", OnboardingModel.ctaLabel(state))
        assertTrue(OnboardingModel.ctaDisabled(state))
        state = OnboardingModel.toggleArtist(state, "DIVINE")
        assertEquals("Continue", OnboardingModel.ctaLabel(state))
        assertFalse(OnboardingModel.ctaDisabled(state))

        var capped = OnboardingModel.initial(null)
        OnboardingSpec.ARTIST_SEEDS.forEach { capped = OnboardingModel.toggleArtist(capped, it.name) }
        assertEquals(OnboardingSpec.MAX_ARTISTS, capped.picked.size)
        val extra = OnboardingSpec.ARTIST_SEEDS.first { it.name !in capped.picked }.name
        capped = OnboardingModel.toggleArtist(capped, extra)
        assertEquals(OnboardingSpec.MAX_ARTISTS, capped.picked.size)
        capped = OnboardingModel.toggleArtist(capped, "Arijit Singh")
        assertEquals(OnboardingSpec.MAX_ARTISTS - 1, capped.picked.size)

        state = OnboardingModel.setSearchQuery(state, "arijit")
        assertEquals(listOf("Arijit Singh"), OnboardingModel.visibleArtists(state).map { it.name })
        assertFalse(OnboardingModel.hasMoreArtists(state))
        state = OnboardingModel.loadMore(state)
        assertEquals(listOf("Arijit Singh"), OnboardingModel.visibleArtists(state).map { it.name })
        state = OnboardingModel.setSearchQuery(state, "zzzz")
        assertTrue(OnboardingModel.visibleArtists(state).isEmpty())
        state = OnboardingModel.setSearchQuery(state, "  ")
        assertNull(state.searchHits)
        assertEquals(OnboardingSpec.SEED_CHUNK, OnboardingModel.visibleArtists(state).size)
        assertTrue(OnboardingModel.hasMoreArtists(state))
        state = OnboardingModel.loadMore(state)
        assertEquals(OnboardingSpec.SEED_CHUNK * 2, OnboardingModel.visibleArtists(state).size)
        repeat(4) { state = OnboardingModel.loadMore(state) }
        assertEquals(OnboardingSpec.ARTIST_SEEDS.size, OnboardingModel.visibleArtists(state).size)
        assertFalse(OnboardingModel.hasMoreArtists(state))
    }

    @Test
    fun onboardingFinishDualWritesDoneRemovesProgressAndSeedsLedger() {
        val prefs = MemoryOverlayStorage(
            mapOf(OnboardingSpec.PROGRESS_KEY to "{\"step\":\"artists\"}"),
        )
        val ledger = MemoryOverlayStorage()
        var state = OnboardingModel.initial(null)
        state = OnboardingModel.setName(state, "  Meera  ")
        state = OnboardingModel.goStep(prefs, state, OnboardingStep.ARTISTS)
        state = OnboardingModel.toggleArtist(state, "Arijit Singh")
        state = OnboardingModel.toggleArtist(state, "AP Dhillon")
        state = OnboardingModel.toggleArtist(state, "DIVINE")
        assertEquals("Choose 3 artists", OnboardingModel.ctaLabel(state.copy(picked = emptySet())))
        state = OnboardingModel.goStep(prefs, state, OnboardingStep.GENRES)
        assertEquals("Pick at least one", OnboardingModel.ctaLabel(state))
        assertTrue(OnboardingModel.ctaDisabled(state))
        state = OnboardingModel.toggleGenre(state, "lofi")
        assertEquals("Continue", OnboardingModel.ctaLabel(state))
        assertFalse(OnboardingModel.ctaDisabled(state))

        val result = OnboardingModel.finish(prefs, ledger, state)
        assertEquals("Meera", result.name)
        assertEquals(listOf("Arijit Singh", "AP Dhillon", "DIVINE"), result.picked)
        assertEquals(listOf("lofi"), result.genres)
        assertEquals("1", prefs.get(OnboardingSpec.DONE_KEY))
        assertNull(prefs.get(OnboardingSpec.PROGRESS_KEY))
        assertEquals("Meera", prefs.get(OnboardingSpec.USER_NAME_KEY))
        assertEquals("true", ledger.get(OnboardingSpec.DONE_KEY))
        assertEquals("Meera", ledger.get(OnboardingSpec.KV_USER_NAME_KEY))
        assertEquals(
            "[\"Arijit Singh\",\"AP Dhillon\",\"DIVINE\"]",
            ledger.get(OnboardingSpec.KV_SEEDS_KEY),
        )
        assertEquals("[\"lofi\"]", ledger.get(OnboardingSpec.KV_GENRES_KEY))

        val postFinish = runBlocking {
            OverlayGate.decideOnboarding(
                prefs = prefs,
                ledger = ledger,
                ready = {},
                awaitReady = { _, ready -> ready() },
                sleep = { error("finished onboarding must not poll") },
            )
        }
        assertFalse(postFinish.show)
    }

    @Test
    fun onboardingResumeDropsUnknownPicksGenresAndClampsShownCount() {
        val resumed = OnboardingProgress(
            step = OnboardingStep.ARTISTS,
            name = "Reader",
            picked = listOf("Unknown", "Arijit Singh", "Arijit Singh"),
            genres = listOf("bogus", "pop"),
        )
        val state = OnboardingModel.initial(resumed)
        assertEquals(OnboardingStep.ARTISTS, state.step)
        assertEquals(setOf("Arijit Singh"), state.picked)
        assertEquals(setOf("pop"), state.genres)
        assertEquals(OnboardingSpec.SEED_CHUNK, state.shownCount)

        val lateResume = OnboardingModel.initial(
            OnboardingProgress(
                step = OnboardingStep.ARTISTS,
                name = "",
                picked = listOf("Ravi Basrur"),
                genres = emptyList(),
            ),
        )
        assertTrue(lateResume.shownCount > OnboardingSpec.SEED_CHUNK)
        assertTrue(lateResume.shownCount <= OnboardingSpec.ARTIST_SEEDS.size)
    }
}

class F11_LockTest {
    @Test
    fun F11_allListedTestIdsSurviveAcrossCoreAndAiSource() {
        val coreRoot = File(moduleDir(), "src/main/kotlin")
        val aiRoot = File(moduleDir(), "../ai/src/main/kotlin")
        val source = sequenceOf(coreRoot, aiRoot)
            .filter { it.exists() }
            .flatMap { root -> root.walkTopDown().filter { it.isFile && it.extension == "kt" } }
            .joinToString("\n") { it.readText() }

        val literalTags = listOf(
            "track-row",
            "mini-player",
            "mini-like",
            "mini-toggle",
            "mini-next",
            "player-queue-btn",
            "player-artwork",
            "player-toggle",
            "progress-bar",
            "shelf-card",
            "search-input",
            "search-clear",
            "search-suggest-rail",
            "search-suggest-row",
            "search-suggest-topquery",
            "stack-chip",
            "chart-chip",
            "liked-hero",
            "premium-banner",
            "endless-feed-songs",
            "endless-feed-song",
            "endless-feed-end",
            "home-avatar",
            "home-artist",
            "genre-map-btn",
            "crate-pin",
            "collection-like-all",
            "collection-download-crate",
            "vibe-sort-btn",
            "surprise-me-btn",
            "concert-share-btn",
            "memory-chip",
            "memory-list",
            "song-story-line",
            "wire-vibe-input",
            "mood-journey-card",
            "decade-radio-btn",
            "taste-radar",
            "artist-timeline",
            "whatsnew-continue",
            "aura-visualizer",
        )
        literalTags.forEach { tag ->
            assertTrue(source.contains("\"$tag\""), "missing invariant testID literal: $tag")
        }
        listOf(
            "source-toggle-",
            "resume-session-",
            "timeline-",
            "genre-",
        ).forEach { prefix ->
            assertTrue(source.contains(prefix), "missing dynamic testID prefix: $prefix")
        }
        assertEquals("whatsnew-continue", PulseTestTags.WHATS_NEW_CONTINUE)
        assertEquals("onb-continue", PulseTestTags.ONB_CONTINUE)
        assertEquals("genre-lo-fi", PulseTestTags.genre("Lo-Fi"))
        assertEquals("source-toggle-youtube", PulseTestTags.sourceToggle("youtube"))
        assertEquals("timeline-1990", PulseTestTags.timeline(1990))
    }

    /**
     * #86 — `shelf-card` must be APPLIED through the `HomeShelf` testTag
     * parameter at the shipped call sites, not merely declared as a
     * constant literal (the literal check above is satisfied by the
     * declaration alone and cannot detect a missing UI wiring).
     */
    @Test
    fun F11_shelfCardTagIsAppliedAtHomeShelfCallSitesNotJustDeclared() {
        assertEquals("shelf-card", PulseTestTags.SHELF_CARD)
        val homeScreen = File(moduleDir(), "src/main/kotlin/com/tsf/music/feature/core/HomeScreen.kt")
            .readText()
        val applied = Regex("testTag\\s*=\\s*PulseTestTags\\.SHELF_CARD").findAll(homeScreen).count()
        assertTrue(
            applied >= 8,
            "HomeScreen must apply PulseTestTags.SHELF_CARD at its HomeShelf call sites (found $applied)",
        )
        val artistApplied = Regex("testTag\\s*=\\s*PulseTestTags\\.HOME_ARTIST").findAll(homeScreen).count()
        assertTrue(
            artistApplied >= 1,
            "HomeScreen must apply PulseTestTags.HOME_ARTIST at the artist shelf call site (found $artistApplied)",
        )
        // The HomeShelf composable itself must forward the tag onto the card
        // modifier (the applied-to-rendered-node behavior is additionally
        // locked at runtime by F17_HomeShelvesComposeTest).
        val forwardsTag = homeScreen.contains("Modifier.testTag(testTag)")
        assertTrue(forwardsTag, "HomeShelf must forward its testTag onto card modifiers")
    }
}
