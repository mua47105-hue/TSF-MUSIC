package com.tsf.music.feature.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class F24_LockTest {
    @Test
    fun F24_playerWashAndProgressConstantsMatchSourceContract() {
        assertEquals(0.14, PlayerSpec.WASH_ART_OPACITY, 1e-9)
        assertEquals(0.55, PlayerSpec.WASH_MID_ALPHA, 1e-9)
        assertEquals(0.45f, PlayerSpec.WASH_MID_LOCATION)
        assertEquals(58, PlayerSpec.STAMP_SIZE_DP)
        assertEquals(8f, PlayerSpec.STAMP_ROTATION_DEG)
        assertEquals(28f, PlayerSpec.TITLE_SIZE_SP)
        assertEquals(8, PlayerSpec.ART_CARD_SHADOW_DP)
        assertEquals(66, PlayerSpec.PLAY_BUTTON_DP)
        assertEquals(42, PlayerSpec.SMALL_BUTTON_DP)
        assertEquals(40, PlayerSpec.LIKE_BUTTON_DP)
        assertEquals(0.78f, PlayerSpec.QUEUE_SHEET_FRACTION)
        assertEquals(3, PlayerSpec.QUEUE_SHEET_BORDER_DP)
        assertEquals(8, PlayerSpec.QUEUE_PILL_SWITCH_DP)
        assertEquals(34, PlayerSpec.QUEUE_SHEET_PILL_HEIGHT_DP)
        assertEquals(640L, PlayerSpec.HEART_BURST_MS)
        assertEquals(listOf(0.75, 1.0, 1.25, 1.5, 2.0), PlayerSpec.PLAYBACK_RATES)
        assertEquals(listOf(0, 2, 4, 6, 8, 12), PlayerSpec.CROSSFADE_CHOICES)
        assertEquals(4, PlayerSpec.VIBE_MIN_TRACKS)
        assertEquals(8000L, PlayerSpec.FOCUS_FADE_MS)
        assertEquals(5 * 60_000L, PlayerSpec.FOCUS_BREAK_MS)
        assertEquals(3, PlayerSpec.MEMORY_PREVIEW_COUNT)
        assertEquals(240, PlayerSpec.MEMORY_MAX_NOTE_CHARS)
        assertEquals(listOf(15, 25, 45), PlayerSpec.FOCUS_CHOICES_MINUTES)

        assertEquals(90, ProgressSpec.STRIPE_COUNT)
        assertEquals(14, ProgressSpec.TRACK_HEIGHT_DP)
        assertEquals(2, ProgressSpec.TRACK_BORDER_DP)
        assertEquals(6, ProgressSpec.STRIPE_WIDTH_DP)
        assertEquals(2, ProgressSpec.STRIPE_GAP_DP)
        assertEquals(6, ProgressSpec.BOOKMARK_DOT_WIDTH_DP)
        assertEquals(1, ProgressSpec.BOOKMARK_DOT_INSET_DP)
        assertEquals(550L, ProgressSpec.LONG_PRESS_MS)
        assertEquals(10.0, ProgressSpec.MOVE_TOLERANCE_PX, 1e-9)
        assertEquals(1000L, ProgressSpec.SNAP_MS)
        assertEquals(14.0, ProgressSpec.DOT_HIT_PX, 1e-9)
        assertEquals(4.0, ProgressSpec.DOT_DELETE_PX, 1e-9)
        assertEquals(50, ProgressSpec.PER_TRACK_CAP)
        assertEquals(500, ProgressSpec.TOTAL_CAP)
        assertEquals(120, ProgressSpec.MAX_NOTE_CHARS)
    }

    @Test
    fun f24PlayerVibeSpecMapsSessionWireLabelsAndHonestColdDefault() {
        assertEquals("WARMING UP", PlayerVibeSpec.label("WARMUP"))
        assertEquals("IN FLOW", PlayerVibeSpec.label("FLOW"))
        assertEquals("PEAK", PlayerVibeSpec.label("PEAK"))
        assertEquals("WINDING DOWN", PlayerVibeSpec.label("WIND_DOWN"))
        assertEquals("NOT FEELING IT", PlayerVibeSpec.label("SKIP_STORM"))
        assertEquals("EXPLORING", PlayerVibeSpec.label("EXPLORING"))
        assertEquals("UNKNOWN_WIRE", PlayerVibeSpec.label("UNKNOWN_WIRE"))
        assertEquals("WARMUP", PlayerVibeSpec.COLD.vibe)
        assertEquals(0.0, PlayerVibeSpec.COLD.energy, 1e-9)
        assertEquals(0, PlayerVibeSpec.COLD.listens)
    }

    @Test
    fun F24_playerWashStopsUsePaperAndExactWashAlphaAt045() {
        val palette = PaletteEngine.fallbackPalette("wash-track")
        val stops = PlayerSpec.playerWashStops(palette)
        assertEquals(3, stops.size)
        assertEquals(0f to "#F4F1EA", stops[0])
        assertEquals(0.45f to PaletteEngine.withAlpha(palette.wash, 0.55), stops[1])
        assertEquals(1f to "#F4F1EA", stops[2])
        assertEquals(
            listOf(0f to "#000000", 0.45f to PaletteEngine.withAlpha(palette.wash, 0.55), 1f to "#000000"),
            PlayerSpec.playerWashStops(palette, paper = "#000000"),
        )
    }

    @Test
    fun F24_progressRatioSnapBookmarkIdsAndTimeLabels() {
        assertEquals(0.5f, ProgressSpec.progressRatio(50_000L, 100_000L))
        assertEquals(0f, ProgressSpec.progressRatio(50_000L, 0L))
        assertEquals(0f, ProgressSpec.progressRatio(50_000L, -5L))
        assertEquals(0f, ProgressSpec.progressRatio(-250L, 100_000L))
        assertEquals(1f, ProgressSpec.progressRatio(150_000L, 100_000L))
        assertEquals(1f, ProgressSpec.progressRatio(100_000L, 100_000L))

        assertEquals(0L, ProgressSpec.snapBookmarkPosition(0L))
        assertEquals(1000L, ProgressSpec.snapBookmarkPosition(1499L))
        assertEquals(2000L, ProgressSpec.snapBookmarkPosition(1500L))
        assertEquals(2000L, ProgressSpec.snapBookmarkPosition(2499L))
        assertEquals(0L, ProgressSpec.snapBookmarkPosition(-2000L))

        assertEquals("rec:1", ProgressSpec.bookmarkIdOf("rec", 1499L))
        assertEquals("rec:2", ProgressSpec.bookmarkIdOf("rec", 1500L))
        assertEquals("rec:0", ProgressSpec.bookmarkIdOf("rec", -1000L))

        assertEquals("0:00", ProgressSpec.bookmarkTimeLabel(0L))
        assertEquals("0:01", ProgressSpec.bookmarkTimeLabel(500L))
        assertEquals("1:00", ProgressSpec.bookmarkTimeLabel(59_500L))
        assertEquals("1:01", ProgressSpec.bookmarkTimeLabel(61_000L))
        assertEquals("60:00", ProgressSpec.bookmarkTimeLabel(3_600_000L))
        assertEquals("0:00", ProgressSpec.bookmarkTimeLabel(-10_000L))
    }

    @Test
    fun F24_sanitizeBookmarkNoteStripsC0AndDelThenTrimsAndCaps() {
        val raw = "  A\u0000B\tC\nD\rE\u007FF\u000BG\u000C  "
        assertEquals("AB\tC\nD\rEFG", ProgressSpec.sanitizeBookmarkNote(raw))
        assertEquals("plain note", ProgressSpec.sanitizeBookmarkNote("  plain note  "))
        val long = "x".repeat(130)
        assertEquals(120, ProgressSpec.sanitizeBookmarkNote(long).length)
        assertEquals("x".repeat(120), ProgressSpec.sanitizeBookmarkNote(long))
        // C1 controls are outside the exact C0/DEL regex and survive untouched.
        assertEquals("\u0080ok", ProgressSpec.sanitizeBookmarkNote("  \u0080ok  "))
    }

    @Test
    fun F24_classifyPressAndNearestBookmarkRespectBoundaries() {
        assertEquals(PressVerdict.BOOKMARK, ProgressSpec.classifyPress(550L, 10.0))
        assertEquals(PressVerdict.SCRUB, ProgressSpec.classifyPress(549L, 0.0))
        assertEquals(PressVerdict.SCRUB, ProgressSpec.classifyPress(1000L, 10.1))
        assertEquals(PressVerdict.BOOKMARK, ProgressSpec.classifyPress(1000L, 0.0))

        val bookmarks = listOf(10.0, 20.0, 80.0)
        assertEquals(20.0, ProgressSpec.nearestBookmark(21.0, 100.0, 100.0, bookmarks, 14.0))
        assertEquals(20.0, ProgressSpec.nearestBookmark(34.0, 100.0, 100.0, bookmarks, 14.0))
        assertNull(ProgressSpec.nearestBookmark(35.0, 100.0, 100.0, bookmarks, 14.0))
        assertEquals(80.0, ProgressSpec.nearestBookmark(88.0, 100.0, 100.0, bookmarks, 14.0))
        assertNull(ProgressSpec.nearestBookmark(50.0, 100.0, 100.0, emptyList(), 14.0))
        // A zero width falls back to a 1px surface without dividing by zero.
        assertEquals(10.0, ProgressSpec.nearestBookmark(0.0, 0.0, 100.0, listOf(10.0), 2.0))
    }

    @Test
    fun F24_resolveReleaseClassifiesTapJumpScrubAndHoldBookmarks() {
        val dots = listOf(20.0)
        assertEquals(
            ProgressRelease.DeleteBookmark(20.0),
            ProgressSpec.resolveRelease(600L, 0.0, 22.0, 100.0, 100.0, dots, 0.0),
        )
        assertEquals(
            ProgressRelease.SaveBookmark(50.0),
            ProgressSpec.resolveRelease(600L, 0.0, 50.0, 100.0, 100.0, dots, 10.0),
        )
        assertEquals(
            ProgressRelease.JumpBookmark(20.0),
            ProgressSpec.resolveRelease(100L, 2.0, 33.0, 100.0, 100.0, dots, 99.0),
        )
        assertEquals(
            ProgressRelease.ScrubEnd(50.0),
            ProgressSpec.resolveRelease(100L, 2.0, 50.0, 100.0, 100.0, dots, 50.0),
        )
        assertEquals(
            ProgressRelease.ScrubEnd(42.5),
            ProgressSpec.resolveRelease(550L, 10.1, 20.0, 100.0, 100.0, dots, 42.5),
        )
        // Non-finite scrub values fall back to the clamped release position.
        assertEquals(
            ProgressRelease.ScrubEnd(60.0),
            ProgressSpec.resolveRelease(100L, 4.0, 60.0, 100.0, 100.0, dots, Double.NaN),
        )
        assertEquals(
            ProgressRelease.ScrubEnd(100.0),
            ProgressSpec.resolveRelease(100L, 4.0, 150.0, 100.0, 100.0, dots, Double.NaN),
        )
        assertEquals(
            ProgressRelease.ScrubEnd(0.0),
            ProgressSpec.resolveRelease(100L, 4.0, -10.0, 100.0, 100.0, dots, Double.NaN),
        )
        // Drag past move tolerance cannot jump even if it started on a dot.
        assertEquals(
            ProgressRelease.ScrubEnd(30.0),
            ProgressSpec.resolveRelease(100L, 11.0, 20.0, 100.0, 100.0, dots, 30.0),
        )
    }

    @Test
    fun F24_queueVibeFocusAndSleepSpecsHonestMath() {
        val queue = listOf(
            testTrack("a"),
            testTrack("b"),
            testTrack("c"),
        )
        assertEquals(listOf(queue[2]), PlayerSpec.upNext(queue, "b"))
        assertTrue(PlayerSpec.upNext(queue, "c").isEmpty())
        assertEquals(queue, PlayerSpec.upNext(queue, null))
        assertEquals(queue, PlayerSpec.upNext(queue, "missing"))
        assertTrue(PlayerSpec.upNext(emptyList(), "a").isEmpty())

        assertEquals("5 TRACKS · SMART SHUFFLE ON", PlayerSpec.queueMeta(4, true))
        assertEquals("5 TRACKS · SMART SHUFFLE OFF", PlayerSpec.queueMeta(4, false))
        assertEquals("SHUFFLE BY VIBE", PlayerSpec.vibeSortNote(4))
        assertEquals("SHUFFLE BY VIBE", PlayerSpec.vibeSortNote(9))
        assertEquals(
            "QUEUE 3/4 — SHUFFLE BY VIBE NEEDS 4 UPCOMING TRACKS",
            PlayerSpec.vibeSortNote(3),
        )

        assertEquals(1_501_000L, PlayerSpec.focusEndAt(25, 1000L))
        assertEquals(61_000L, PlayerSpec.focusEndAt(0, 1000L))
        assertEquals(61_000L, PlayerSpec.focusEndAt(-10, 1000L))
        assertEquals(0.5, PlayerSpec.focusFadeFactor(4000L, 8000L), 1e-9)
        assertEquals(1.0, PlayerSpec.focusFadeFactor(9000L, 8000L), 1e-9)
        assertEquals(0.0, PlayerSpec.focusFadeFactor(0L, 8000L), 1e-9)
        assertEquals(0.0, PlayerSpec.focusFadeFactor(-20L, 8000L), 1e-9)
        assertEquals(0.0, PlayerSpec.focusFadeFactor(0L, 0L), 1e-9)
        assertEquals(1.0, PlayerSpec.focusFadeFactor(1L, 0L), 1e-9)
        assertEquals("00:00", PlayerSpec.focusClock(0L))
        assertEquals("00:59", PlayerSpec.focusClock(59_999L))
        assertEquals("01:01", PlayerSpec.focusClock(61_000L))
        assertEquals("60:00", PlayerSpec.focusClock(3_600_000L))
        assertEquals("00:00", PlayerSpec.focusClock(-100L))
        assertEquals(172, PlayerSpec.focusArtSize(240))
        assertEquals(72, PlayerSpec.focusArtSize(100))
        assertEquals(0, PlayerSpec.focusArtSize(1))

        assertEquals(listOf(15, 30, 45, 60), SleepSpec.CHOICES_MINUTES)
        assertEquals(8000L, SleepSpec.FADE_MS)
        assertEquals(901_000L, SleepSpec.endAtMs(15, 1000L))
        assertEquals(0.5, SleepSpec.fadeFactor(4000L), 1e-9)
        assertEquals(1.0, SleepSpec.fadeFactor(9000L), 1e-9)
        assertEquals(0.0, SleepSpec.fadeFactor(-1L), 1e-9)
        assertEquals(0.0, SleepSpec.fadeFactor(0L), 1e-9)
        assertEquals(
            "THE QUEUE WAVES GOODNIGHT — NO SUDDEN SILENCE",
            SleepSpec.statusLine(null, 0L),
        )
        assertEquals(
            "MUSIC STOPS IN 15 MIN · FADES THE LAST 8S",
            SleepSpec.statusLine(900_000L, 0L),
        )
        assertEquals(
            "MUSIC STOPS IN 1 MIN · FADES THE LAST 8S",
            SleepSpec.statusLine(30_001L, 0L),
        )
        assertEquals(
            "MUSIC STOPS IN 1 MIN · FADES THE LAST 8S",
            SleepSpec.statusLine(-5000L, 0L),
        )
        assertEquals("SLEEP", SleepSpec.chipLabel(null, null, 0L))
        assertEquals("SLEEP", SleepSpec.chipLabel(15, null, 0L))
        assertEquals("SLEEP · 15M", SleepSpec.chipLabel(15, 900_000L, 0L))
        assertEquals("SLEEP · 2M", SleepSpec.chipLabel(30, 90_001L, 0L))
        assertEquals("SLEEP · 1M", SleepSpec.chipLabel(45, -100L, 0L))
    }

    @Test
    fun F24_inMemoryControllerPlaysQueuesAndUpdatesState() {
        val tracks = listOf(
            testTrack("t1", title = "One", duration = 100.0),
            testTrack("t2", title = "Two", duration = 200.0),
            testTrack("t3", title = "Three", duration = 300.0),
        )
        val controller = InMemoryPlayerController()
        assertNull(controller.state.value.active)
        assertFalse(controller.state.value.isPlaying)
        controller.togglePlay()
        assertFalse(controller.state.value.isPlaying, "toggle without a queue is a no-op")

        controller.playQueue(emptyList(), 0)
        assertNull(controller.state.value.active)
        controller.playQueue(tracks, 1)
        var state = controller.state.value
        assertEquals(tracks, state.queue)
        assertEquals("t2", state.active?.id)
        assertTrue(state.isPlaying)
        assertEquals(0L, state.positionMs)
        assertEquals(200_000L, state.durationMs)

        controller.togglePlay()
        assertFalse(controller.state.value.isPlaying)
        controller.togglePlay()
        assertTrue(controller.state.value.isPlaying)

        controller.next()
        assertEquals("t3", controller.state.value.active?.id)
        assertEquals(300_000L, controller.state.value.durationMs)
        controller.next()
        assertEquals("t1", controller.state.value.active?.id)
        controller.prev()
        assertEquals("t3", controller.state.value.active?.id)

        controller.seekTo(-10L)
        assertEquals(0L, controller.state.value.positionMs)
        controller.seekTo(150_000L)
        assertEquals(150_000L, controller.state.value.positionMs)
        controller.seekTo(999_999L)
        assertEquals(300_000L, controller.state.value.positionMs)

        controller.toggleLike(tracks[0])
        assertEquals(setOf("t1"), controller.state.value.favorites)
        controller.toggleLike(tracks[0])
        assertTrue(controller.state.value.favorites.isEmpty())

        controller.toggleShuffle()
        assertTrue(controller.state.value.shuffle)
        controller.toggleShuffle()
        assertFalse(controller.state.value.shuffle)
        assertEquals(PlayerRepeatMode.OFF, controller.state.value.repeatMode)
        assertFalse(controller.state.value.repeatMode.active)
        controller.cycleRepeat()
        assertEquals(PlayerRepeatMode.QUEUE, controller.state.value.repeatMode)
        assertTrue(controller.state.value.repeatMode.active)
        assertFalse(controller.state.value.repeatOne)
        controller.cycleRepeat()
        assertEquals(PlayerRepeatMode.TRACK, controller.state.value.repeatMode)
        assertTrue(controller.state.value.repeatMode.active)
        assertTrue(controller.state.value.repeatOne)
        controller.cycleRepeat()
        assertEquals(PlayerRepeatMode.OFF, controller.state.value.repeatMode)

        controller.setSmartShuffle(true)
        controller.setAutoplay(false)
        controller.setSmartVolume(true)
        controller.setPlaybackRate(1.25)
        controller.setPlaybackRate(9.0)
        controller.setCrossfadeSeconds(8)
        controller.setCrossfadeSeconds(7)
        state = controller.state.value
        assertTrue(state.smartShuffle)
        assertFalse(state.autoplay)
        assertTrue(state.smartVolume)
        assertEquals(1.25, state.playbackRate, 1e-9)
        assertEquals(8, state.crossfadeSeconds)

        controller.armSleepTimer(30)
        val armed = controller.state.value
        assertEquals(30, armed.sleepMinutes)
        assertTrue(armed.sleepEndAtMs != null)
        controller.armSleepTimer(null)
        assertNull(controller.state.value.sleepMinutes)
        assertNull(controller.state.value.sleepEndAtMs)
        controller.armSleepTimer(15)
        controller.armSleepTimer(0)
        assertNull(controller.state.value.sleepMinutes)

        controller.removeFromQueue("t2")
        assertEquals(listOf("t1", "t3"), controller.state.value.queue.map { it.id })
        assertEquals("t3", controller.state.value.active?.id)
        controller.removeFromQueue("t3")
        assertEquals("t1", controller.state.value.active?.id)
        controller.removeFromQueue("t1")
        assertTrue(controller.state.value.queue.isEmpty())
        assertNull(controller.state.value.active)
        assertFalse(controller.state.value.isPlaying)
        assertEquals(0L, controller.state.value.durationMs)
    }

    @Test
    fun F24_playerScreenAndContractSourceExposeRealPlayerBehaviors() {
        val source = mainSourceText("PlayerScreen.kt")
        listOf(
            "PulseTestTags.PLAYER_DISMISS",
            "PulseTestTags.PLAYER_QUEUE_BTN",
            "PulseTestTags.PLAYER_ARTWORK",
            "PulseTestTags.PLAYER_PREV",
            "PulseTestTags.PLAYER_TOGGLE",
            "PulseTestTags.PLAYER_NEXT",
            "PulseTestTags.PROGRESS_BAR",
            "PulseTestTags.SONG_STORY_LINE",
            "PulseTestTags.MEMORY_CHIP",
            "PulseTestTags.MEMORY_LIST",
            "PulseTestTags.MEMORY_TAG_BTN",
            "PulseTestTags.MEMORY_TAG_EDITOR",
            "PulseTestTags.MEMORY_TAG_INPUT",
            "PulseTestTags.MEMORY_TAG_CANCEL",
            "PulseTestTags.MEMORY_TAG_SAVE",
            "PulseTestTags.VIBE_SORT_BTN",
            "PulseTestTags.SURPRISE_ME_BTN",
            "PulseTestTags.CONCERT_SHARE_BTN",
            "PulseTestTags.FOCUS_TOGGLE",
            "PulseTestTags.QUEUE_SHEET",
            "PulseTestTags.SLEEP_SHEET",
        ).forEach { needle ->
            assertTrue(source.contains(needle), "PlayerScreen.kt must reference $needle")
        }
        assertTrue(source.contains("TSF\\n320\\nKBPS"))
        assertTrue(source.contains("TSF\\n96\\nSAVER"))
        assertTrue(source.contains("AuraVisualizer"))
        assertTrue(source.contains("PlayerSpec.playerWashStops"))
        assertTrue(source.contains("PlayerSpec.WASH_ART_OPACITY"))
        assertTrue(source.contains("isDoubleTap("))
        assertTrue(source.contains("ProgressSpec.resolveRelease"))
        assertTrue(mainSourceText("PlayerLogic.kt").contains("ProgressSpec.classifyPress")
            || mainSourceText("PlayerLogic.kt").contains("fun classifyPress"))
        assertTrue(source.contains("controller.seekTo"))
        assertTrue(source.contains("controller.toggleLike"))
        assertTrue(source.contains("PlayerSpec.FOCUS_CHOICES_MINUTES"))
        assertTrue(source.contains("SleepSpec.CHOICES_MINUTES"))
        assertTrue(source.contains("SleepSpec.statusLine"))
        assertTrue(source.contains("PlayerSpec.PLAYBACK_RATES"))
        assertTrue(source.contains("PlayerSpec.CROSSFADE_CHOICES"))
        assertFalse(source.contains("AmbientBackdrop"))
        assertTrue(source.contains("\"SHUFFLE BY VIBE\""))
        assertTrue(source.contains("NOW PLAYING · "))
        assertTrue(source.contains("FOCUS — FIND YOUR RHYTHM"))
    }
}

class F25_LockTest {
    @Test
    fun F25_miniSpecConstantsAndDisplayPrecedence() {
        assertEquals(500, MiniSpec.PROGRESS_POLL_MS)
        assertEquals(38, MiniSpec.ART_SIZE_DP)
        assertEquals(12, MiniSpec.EQ_SIZE_DP)
        assertEquals(4, MiniSpec.SHADOW_DP)
        assertEquals(4, MiniSpec.PROGRESS_HEIGHT_DP)
        assertEquals(12.5f, MiniSpec.TITLE_SIZE_SP)
        assertEquals("TUNING IN…", MiniSpec.TUNING_LABEL)
        assertEquals(66, MiniSpec.FLOAT_BOTTOM_OFFSET_DP)
        assertEquals(148, MiniSpec.TOAST_BOTTOM_DP)
        assertEquals("mini-player", PulseTestTags.MINI_PLAYER)
        assertEquals("mini-like", PulseTestTags.MINI_LIKE)
        assertEquals("mini-toggle", PulseTestTags.MINI_TOGGLE)
        assertEquals("mini-next", PulseTestTags.MINI_NEXT)
        assertEquals("mini-tuning", PulseTestTags.MINI_TUNING)

        val active = testTrack("active")
        val optimistic = testTrack("optimistic")
        assertEquals(MiniDisplay(active, false), miniDisplay(active, optimistic))
        assertEquals(MiniDisplay(optimistic, true), miniDisplay(null, optimistic))
        assertEquals(MiniDisplay(null, false), miniDisplay(null, null))
    }

    @Test
    fun F25_doubleTapUses320MsInclusiveWindow() {
        assertEquals(320L, DOUBLE_TAP_MS)
        assertFalse(isDoubleTap(5000L, 0L))
        assertFalse(isDoubleTap(5000L, -1L))
        assertTrue(isDoubleTap(5000L, 5000L))
        assertTrue(isDoubleTap(5320L, 5000L))
        assertFalse(isDoubleTap(5321L, 5000L))
        assertFalse(isDoubleTap(4999L, 5000L))
        assertTrue(isDoubleTap(5100L, 5000L, windowMs = 100L))
        assertFalse(isDoubleTap(5101L, 5000L, windowMs = 100L))
        assertTrue(isDoubleTap(5320L, 5000L, windowMs = 320L))
    }

    @Test
    fun F25_miniPlayerUsesInkBarOrangeShadowTuningAndInstantTapTags() {
        val source = mainSourceText("PulseComponents.kt")
        assertTrue(source.contains("MiniSpec.SHADOW_DP.dp"))
        assertTrue(source.contains("orangeShadow(MiniSpec.SHADOW_DP.dp)"))
        assertTrue(source.contains("PulseColors.ink"))
        assertTrue(source.contains("MiniSpec.ART_SIZE_DP.dp"))
        assertTrue(source.contains("MiniSpec.EQ_SIZE_DP"))
        assertTrue(source.contains("MiniSpec.TITLE_SIZE_SP.sp"))
        assertTrue(source.contains("MiniSpec.TUNING_LABEL"))
        assertTrue(source.contains("MiniSpec.PROGRESS_HEIGHT_DP.dp"))
        assertTrue(source.contains("onToggleLike(shown)"))
        assertTrue(source.contains("onTogglePlay"))
        assertTrue(source.contains("onNext"))
        assertTrue(source.contains("PulseTestTags.MINI_PLAYER"))
        assertTrue(source.contains("PulseTestTags.MINI_LIKE"))
        assertTrue(source.contains("PulseTestTags.MINI_TOGGLE"))
        assertTrue(source.contains("PulseTestTags.MINI_NEXT"))
        assertTrue(source.contains("PulseTestTags.MINI_TUNING"))
        assertTrue(source.contains("fillMaxWidth(pct)"))

        val app = mainSourceText("PulseApp.kt")
        assertTrue(app.contains("MiniPlayer("))
        assertTrue(app.contains("MiniSpec.FLOAT_BOTTOM_OFFSET_DP.dp"))
        assertTrue(app.contains("MiniSpec.TOAST_BOTTOM_DP.dp"))
        assertTrue(app.contains("PulseToastHost("))
        assertTrue(app.contains("PulseOverlay.Player"))
    }
}
