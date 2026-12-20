package com.tsf.music.core.audio

import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AudioTimersKaraokeTest {

    private fun focusScope() = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @Test
    fun `D35 sleep timer fade fire cancel and re-arm`() = runBlocking {
        assertEquals(500L, SleepTuning.TICK_MS)
        assertEquals(1.0, sleepFadeFactor(8000.0), 0.0)
        assertEquals(1.0, sleepFadeFactor(12000.0), 0.0)
        assertEquals(0.0, sleepFadeFactor(0.0), 0.0)
        assertEquals(0.0, sleepFadeFactor(-10.0), 0.0)
        assertEquals(0.5, sleepFadeFactor(4000.0), 1e-15)
        assertEquals(7999.0 / 8000.0, sleepFadeFactor(7999.0), 1e-15)

        var now = 100_000L
        val bus = VolumeBus()
        var pauses = 0
        val states = mutableListOf<SleepTimerState>()
        val timer = SleepTimer(
            bus = bus,
            pause = { pauses += 1 },
            now = { now },
            scope = focusScope(),
            autoTick = false,
        )
        timer.subscribeSleepTimer { states.add(it) }
        assertNull(timer.getSleepTimerState().endAt)
        timer.armSleepTimer(10.0)
        val armed = timer.getSleepTimerState()
        assertEquals(now + 600_000L, armed.endAt)
        assertEquals(10.0, armed.minutes)
        assertEquals(1, states.size)
        timer.tick(now + 500_000L)
        assertNull(bus.activeFadeOwner())
        timer.tick(now + 600_000L - 4000L)
        assertEquals(FadeOwner.SLEEP, bus.activeFadeOwner())
        assertEquals(0.5, bus.activeFadeFactor(), 1e-15)
        // re-arm clears the mid-fade ramp and resets the window
        now += 10_000L
        timer.armSleepTimer(2.0)
        assertNull(bus.activeFadeOwner())
        assertEquals(now + 120_000L, timer.getSleepTimerState().endAt)
        assertEquals(2.0, timer.getSleepTimerState().minutes)
        timer.tick(now + 120_000L)
        assertEquals(1, pauses)
        assertNull(bus.activeFadeOwner())
        assertNull(timer.getSleepTimerState().endAt)
        assertNull(timer.getSleepTimerState().minutes)
        assertEquals(3, states.size) // arm(10) + arm(2) + fire

        // cancel keeps playback untouched and releases the fade
        timer.armSleepTimer(1.0)
        timer.tick(timer.getSleepTimerState().endAt!! - 1000L)
        assertEquals(FadeOwner.SLEEP, bus.activeFadeOwner())
        timer.cancelSleepTimer()
        assertEquals(1, pauses)
        assertNull(bus.activeFadeOwner())
        assertNull(timer.getSleepTimerState().endAt)
        assertEquals(5, states.size) // + arm(1) + cancel

        // pause failure still clears state/fade
        val throwingBus = VolumeBus()
        val throwing = SleepTimer(
            bus = throwingBus,
            pause = { throw RuntimeException("pause failed") },
            now = { now },
            scope = focusScope(),
            autoTick = false,
        )
        throwing.armSleepTimer(1.0)
        throwing.tick(now + 1000L)
        throwing.tick(now + 60_000L)
        assertNull(throwingBus.activeFadeOwner())
        assertNull(throwing.getSleepTimerState().endAt)
    }

    @Test
    fun `D36 focus choices fade break playlist skip and cancel`() = runBlocking {
        assertEquals(listOf(15, 25, 45), FocusTuning.CHOICES_MINUTES)
        assertEquals(25, defaultFocusMinutes())
        assertEquals(1000L + 25L * 60_000L, focusEndAt(25, 1000L))
        assertEquals(1000L + 60_000L, focusEndAt(0, 1000L))
        assertEquals(1000L + 60_000L, focusEndAt(-5, 1000L))
        assertEquals(1.0, focusFadeFactor(8000.0), 0.0)
        assertEquals(0.5, focusFadeFactor(4000.0), 1e-15)
        assertEquals(0.0, focusFadeFactor(0.0), 0.0)

        val tracks = (0 until 15).map { i -> testTrack("t$i") }
        val energies = listOf<Double?>(
            0.45, 0.46, 0.1, null, Double.NaN, Double.POSITIVE_INFINITY,
            0.0, 0.3, 0.4, 0.2, 0.44, 0.45, 0.12, 0.05, 0.25, 0.33,
        )
        val picks = focusPlaylistPicks(tracks.zip(energies))
        assertEquals(listOf("t0", "t2", "t6", "t7", "t8", "t9", "t10", "t11", "t12", "t13", "t14"), picks.map { it.id })
        val many = (0 until 20).map { testTrack("p$it") to 0.2 }
        assertEquals(12, focusPlaylistPicks(many).size)

        var now = 1_000_000L
        val bus = VolumeBus()
        var pauses = 0
        var plays = 0
        var pulses = 0
        val states = mutableListOf<FocusState>()
        val focus = FocusMode(
            bus = bus,
            pause = { pauses += 1 },
            play = { plays += 1 },
            hapticPulse = { pulses += 1 },
            now = { now },
            scope = focusScope(),
            autoTick = false,
        )
        focus.subscribeFocus { states.add(it) }
        focus.armFocus(25, wasPlaying = true)
        var st = focus.getFocusState()
        assertEquals(FocusPhase.FOCUS, st.phase)
        assertEquals(25, st.minutes)
        assertEquals(now + 1_500_000L, st.endAt)
        assertFalse(st.fading)
        focus.focusTick(now + 1_500_000L - 4000L)
        st = focus.getFocusState()
        assertTrue(st.fading)
        assertEquals(FadeOwner.FOCUS, bus.activeFadeOwner())
        assertEquals(0.5, bus.activeFadeFactor(), 1e-15)
        assertTrue(focus.focusOwnsFade())
        // sleep outranks focus; clearing sleep resumes focus ownership
        bus.setFadeFactor(FadeOwner.SLEEP, 0.2)
        assertEquals(FadeOwner.SLEEP, bus.activeFadeOwner())
        assertFalse(focus.focusOwnsFade())
        bus.clearFadeFactor(FadeOwner.SLEEP)
        assertEquals(FadeOwner.FOCUS, bus.activeFadeOwner())
        assertTrue(focus.focusOwnsFade())

        focus.focusTick(now + 1_500_000L)
        assertEquals(1, pulses)
        assertEquals(1, pauses)
        assertNull(bus.activeFadeOwner())
        st = focus.getFocusState()
        assertEquals(FocusPhase.BREAK, st.phase)
        assertEquals(5, st.minutes)
        assertEquals(now + 300_000L, st.endAt)
        // break end clears state and pulses, does not pause again
        focus.focusTick(now + 300_000L)
        assertEquals(2, pulses)
        assertEquals(1, pauses)
        st = focus.getFocusState()
        assertNull(st.phase)
        assertNull(st.minutes)
        assertNull(st.endAt)

        // skip-phase guarded: inactive is a no-op; active skips each phase once
        focus.skipFocusPhase()
        assertEquals(2, pulses)
        focus.armFocus(15)
        focus.skipFocusPhase()
        assertEquals(FocusPhase.BREAK, focus.getFocusState().phase)
        assertEquals(3, pulses)
        assertEquals(2, pauses)
        focus.skipFocusPhase()
        assertEquals(4, pulses)
        assertEquals(2, pauses)
        assertNull(focus.getFocusState().phase)
        focus.skipFocusPhase()
        assertEquals(4, pulses)

        // cancelFocus resumes only when caller says playing
        focus.armFocus(25)
        focus.focusTick(focus.getFocusState().endAt!! - 2000L)
        assertEquals(FadeOwner.FOCUS, bus.activeFadeOwner())
        focus.cancelFocus(false)
        assertEquals(0, plays)
        assertNull(bus.activeFadeOwner())
        assertNull(focus.getFocusState().phase)
        focus.armFocus(25)
        focus.cancelFocus(true)
        assertEquals(1, plays)
        assertTrue(states.isNotEmpty())

        // reentrancy guard: finishPhase is guarded; a tick at/after end is safe
        focus.armFocus(1)
        now += 60_000L
        focus.focusTick(now)
        focus.focusTick(now)
        assertEquals(5, focus.getFocusState().minutes)
    }

    @Test
    fun `D37 playback rate snapping persistence and boot restore`() = runBlocking {
        assertEquals(listOf(0.75, 1.0, 1.25, 1.5, 2.0), PlaybackRateTuning.ALLOWED)
        assertEquals(2.0, nearestAllowedRate(3.0), 0.0)
        assertEquals(0.75, nearestAllowedRate(0.1), 0.0)
        assertEquals(1.0, nearestAllowedRate(Double.NaN), 0.0)
        assertEquals(1.0, nearestAllowedRate(null), 0.0)
        assertEquals(1.0, nearestAllowedRate("1.5"), 0.0)
        assertEquals(1.0, nearestAllowedRate(Double.POSITIVE_INFINITY), 0.0)
        assertEquals(1.25, nearestAllowedRate(1.24), 0.0)
        assertEquals(1.5, nearestAllowedRate(1.6), 0.0)
        assertEquals(0.75, nearestAllowedRate(0.8), 0.0)

        val store = MemoryRawKeyValueStore()
        val applied = mutableListOf<Double>()
        val controller = PlaybackRateController(store, applyRate = { applied.add(it) })
        var notified: Double? = null
        controller.subscribe { notified = it }
        assertEquals(1.0, controller.currentRate, 0.0)
        controller.setPlaybackRate(1.6)
        assertEquals(1.5, controller.currentRate, 0.0)
        assertEquals("1.5", store.getRaw(PlaybackRateTuning.KEY))
        assertEquals(listOf(1.5), applied)
        assertEquals(1.5, notified)
        controller.setPlaybackRate(3.0)
        assertEquals(2.0, controller.currentRate, 0.0)
        assertEquals("2.0", store.getRaw(PlaybackRateTuning.KEY))
        controller.setPlaybackRate(null)
        assertEquals(1.0, controller.currentRate, 0.0)
        assertEquals("1.0", store.getRaw(PlaybackRateTuning.KEY))
        controller.reapplyPlaybackRate()
        assertEquals(1.0, applied.last(), 0.0)

        val bootStore = MemoryRawKeyValueStore()
        bootStore.setRaw(PlaybackRateTuning.KEY, "1.25")
        val bootApplied = mutableListOf<Double>()
        val booted = PlaybackRateController(bootStore, applyRate = { bootApplied.add(it) })
        booted.initPlaybackRate()
        booted.initPlaybackRate()
        assertEquals(1.25, booted.currentRate, 0.0)
        assertEquals(listOf(1.25), bootApplied)
        booted.reapplyPlaybackRate()
        assertEquals(listOf(1.25, 1.25), bootApplied)

        val corruptStore = MemoryRawKeyValueStore()
        corruptStore.setRaw(PlaybackRateTuning.KEY, "not-a-rate")
        val corruptApplied = mutableListOf<Double>()
        val corrupt = PlaybackRateController(corruptStore, applyRate = { corruptApplied.add(it) })
        corrupt.initPlaybackRate()
        assertEquals(1.0, corrupt.currentRate, 0.0)
        assertTrue(corruptApplied.isEmpty())
        val missing = PlaybackRateController(MemoryRawKeyValueStore(), applyRate = { corruptApplied.add(it) })
        missing.initPlaybackRate()
        assertTrue(corruptApplied.isEmpty())
    }

    @Test
    fun `D38 singalong lrc parse spans words and memo`() {
        val raw = listOf(
            "[ar:Artist]",
            "[ti:Song]",
            "[offset:+500]",
            "[00:01.2345][00:02.00]hello",
            "[00:03.00]",
            "[00:04.5]world",
        ).joinToString("\n")
        val lines = parseLrc(raw)
        assertEquals(3, lines.size)
        assertEquals(LrcLine(1734L, "hello"), lines[0])
        assertEquals(LrcLine(2500L, "hello"), lines[1])
        assertEquals(LrcLine(5000L, "world"), lines[2])
        assertEquals(2, parseLrc("[00:02.00]b\n[00:01.00]a\n[ar:meta]").size)
        val sorted = parseLrc("[00:02.00]b\n[00:01.00]a")
        assertEquals(listOf(1000L, 2000L), sorted.map { it.tMs })
        assertEquals(listOf(LrcLine(750L, "a")), parseLrc("[OFFSET: -250]\n[00:01.00]a"))
        assertEquals(emptyList(), parseLrc(null))
        assertEquals(emptyList(), parseLrc(""))
        assertEquals(emptyList(), parseLrc("[ar:Artist]\nno stamps here"))
        assertEquals(listOf(LrcLine(1500L, "x")), parseLrc("[00:01:50]x"))
        assertEquals(listOf(LrcLine(1000L, "x")), parseLrc("[00:01]x"))

        assertEquals(-1, activeLrcIndex(emptyList(), 100L))
        assertEquals(-1, activeLrcIndex(lines, 1733L))
        assertEquals(0, activeLrcIndex(lines, 1734L))
        assertEquals(0, activeLrcIndex(lines, 2499L))
        assertEquals(1, activeLrcIndex(lines, 2500L))
        assertEquals(2, activeLrcIndex(lines, 9999L))

        val spanLines = listOf(
            LrcLine(0L, "aa b"),
            LrcLine(1000L, "hi there"),
            LrcLine(2000L, "last"),
        )
        val words = withWordSpans(spanLines, durationMs = 20_000L)
        assertEquals(1000L, words[0].endMs)
        assertEquals(2000L, words[1].endMs)
        assertEquals(8000L, words[2].endMs)
        assertEquals(listOf("aa", "b"), words[0].words.map { it.word })
        assertEquals(0L, words[0].words[0].startMs)
        assertEquals(667L, words[0].words[0].endMs)
        assertEquals(667L, words[0].words[1].startMs)
        assertEquals(1000L, words[0].words[1].endMs)
        assertEquals(listOf(285L, 715L), words[1].words.map { it.endMs - it.startMs })
        assertEquals(listOf(1000L, 1285L, 2000L), words[1].words.flatMap { listOf(it.startMs, it.endMs) }.let { listOf(it[0], it[2], it[3]) })
        assertTrue(words[2].words.isEmpty())

        val lastLong = withWordSpans(listOf(LrcLine(5000L, "tail")), durationMs = 9000L)
        assertEquals(9000L, lastLong[0].endMs)
        val lastNoDur = withWordSpans(listOf(LrcLine(5000L, "tail")))
        assertEquals(11000L, lastNoDur[0].endMs)
        val lastShortDur = withWordSpans(listOf(LrcLine(5000L, "tail")), durationMs = 20_000L)
        assertEquals(11000L, lastShortDur[0].endMs)

        val tie = withWordSpans(listOf(LrcLine(0L, "ab cd"), LrcLine(11L, "next")))
        assertEquals(listOf(6L, 5L), tie[0].words.map { it.endMs - it.startMs })
        assertEquals(-1, activeWord(tie[0], -1L))
        assertEquals(0, activeWord(tie[0], 0L))
        assertEquals(0, activeWord(tie[0], 5L))
        assertEquals(1, activeWord(tie[0], 6L))
        assertEquals(1, activeWord(tie[0], 10L))
        assertEquals(-1, activeWord(tie[0], 11L))
        assertEquals(-1, activeWord(tie[0], 14000L))
        assertEquals(-1, activeWord(words[2], 2000L))

        val degraded = withWordSpans(listOf(LrcLine(0L, "a b c"), LrcLine(2L, "x")))
        assertTrue(degraded[0].words.isEmpty())
        assertEquals(-1, activeWord(degraded[0], 1L))

        val memo = SingalongMemo(durationMs = 20_000L)
        val first = memo.linesFor(raw)
        val second = memo.linesFor(raw)
        assertTrue(first === second)
        assertEquals(1, memo.parseCount)
        assertEquals(emptyList(), memo.linesFor(null))
        assertEquals(1, memo.parseCount)
        memo.linesFor("[00:01.00]other")
        assertEquals(2, memo.parseCount)
        memo.linesFor("[00:02.00]third")
        assertEquals(3, memo.parseCount)
        memo.linesFor(raw)
        assertEquals(3, memo.parseCount)
        for (k in 0 until 6) memo.linesFor("[00:0${k % 6}.00]key$k")
        assertEquals(9, memo.parseCount)
        memo.linesFor(raw) // raw was evicted as the oldest of 8 keys
        assertEquals(10, memo.parseCount)
        memo.reset()
        assertEquals(0, memo.parseCount)
        memo.linesFor(raw)
        assertEquals(1, memo.parseCount)

        val spec = kineticLineSpec(true, "#fff")
        assertEquals(24, spec.fontSize)
        assertEquals(40, spec.lineHeight)
        assertEquals(1.0, spec.opacity, 0.0)
        assertEquals("#fff", spec.activeTint)
        assertEquals(14, kineticLineSpec(false, "#fff").fontSize)
        assertEquals(0.0, kineticScrollTarget(0, 200), 0.0)
        assertEquals(10.0, kineticScrollTarget(1, 100), 0.0)
    }

    @Test
    fun `D39 cinema arm ttl double tap and decision table`() {
        val from = Rect(10.0, 20.0, 100.0, 100.0)
        val to = Rect(200.0, 300.0, 200.0, 200.0)
        val plan = planCinemaFlight(from, to)
        assertEquals(-240.0, plan.dx0, 1e-12)
        assertEquals(-330.0, plan.dy0, 1e-12)
        assertEquals(0.5, plan.scale0, 1e-12)
        assertEquals(340L, CinemaTuning.DURATION_MS)
        assertEquals(600L, CinemaTuning.ARM_TTL_MS)
        assertEquals(150L, CinemaTuning.CONSUME_RETRY_MS)
        assertEquals(800L, CinemaTuning.LOAD_WAIT_MS)
        assertEquals(320L, CinemaTuning.DOUBLE_TAP_WINDOW_MS)

        assertTrue(shouldFly(true, false, false, true))
        assertFalse(shouldFly(false, false, false, true))
        assertFalse(shouldFly(true, true, false, true))
        assertFalse(shouldFly(true, false, true, true))
        assertFalse(shouldFly(true, false, false, false))

        assertEquals(FlightAction.WAIT, flightStartDecision(false, false, false, false))
        assertEquals(FlightAction.START, flightStartDecision(true, false, false, false))
        assertEquals(FlightAction.SKIP, flightStartDecision(true, true, false, false))
        assertEquals(FlightAction.SKIP, flightStartDecision(true, false, true, false))
        assertEquals(FlightAction.SKIP, flightStartDecision(true, false, false, true))
        assertEquals(FlightAction.SKIP, flightStartDecision(false, true, false, false))

        val cinema = CinemaController()
        cinema.armFlight("", from, 1000L)
        cinema.armFlight("u", Rect(0.0, 0.0, 0.0, 10.0), 1000L)
        cinema.armFlight("u", Rect(0.0, 0.0, 10.0, 0.0), 1000L)
        assertNull(cinema.consumeFlight(1000L))
        cinema.armFlight("u", from, 1000L)
        cinema.armFlight("u2", from, 1320L) // 320ms gap: double tap suppressed
        val first = cinema.consumeFlight(1320L)
        assertNotNull(first)
        assertEquals("u", first.uri)
        assertNull(cinema.consumeFlight(1320L))
        cinema.armFlight("late", from, 1321L)
        assertNotNull(cinema.consumeFlight(1321L))
        // TTL boundary: 600ms is live, 601ms is stale and never replayed
        val c2 = CinemaController()
        c2.armFlight("live", from, 1000L)
        assertNotNull(c2.consumeFlight(1600L))
        c2.armFlight("stale", from, 2000L)
        assertNull(c2.consumeFlight(2601L))
        assertNull(c2.consumeFlight(2601L))
        val c3 = CinemaController()
        c3.armFlight("cold", from, 0L)
        assertNotNull(c3.consumeFlight(0L))
    }

    @Test
    fun `D40 track ownership dual owner gate`() {
        assertTrue(providerOwnsTransition("active", "new", "old"))
        assertTrue(providerOwnsTransition("active", "new", ""))
        assertTrue(providerOwnsTransition("active", "new", null))
        assertFalse(providerOwnsTransition("active", "same", "same"))
        assertFalse(providerOwnsTransition("active", null, "old"))
        assertFalse(providerOwnsTransition("active", "", "old"))
        assertFalse(providerOwnsTransition("background", "new", "old"))
        assertFalse(providerOwnsTransition(null, "new", "old"))
        assertFalse(serviceOwnsTransition("active"))
        assertTrue(serviceOwnsTransition("background"))
        assertTrue(serviceOwnsTransition("inactive"))
        assertTrue(serviceOwnsTransition(null))
        for (state in listOf("active", "background", "inactive", null)) {
            val provider = providerOwnsTransition(state, "new", "old")
            val service = serviceOwnsTransition(state)
            assertTrue(provider xor service)
        }
    }

    @Test
    fun `D41 mini display optimistic plant and double tap window`() {
        val real = testTrack("real")
        val plant = testTrack("plant")
        val d1 = miniDisplay(real, plant)
        assertEquals("real", d1.shown?.id)
        assertFalse(d1.tuning)
        val d2 = miniDisplay(null, plant)
        assertEquals("plant", d2.shown?.id)
        assertTrue(d2.tuning)
        val d3 = miniDisplay(null, null)
        assertNull(d3.shown)
        assertFalse(d3.tuning)
        val d4 = miniDisplay(real, null)
        assertEquals("real", d4.shown?.id)
        assertFalse(d4.tuning)
        assertEquals(320L, DOUBLE_TAP_MS)
        assertTrue(isDoubleTap(1000L, 800L))
        assertTrue(isDoubleTap(1000L, 680L))
        assertFalse(isDoubleTap(1000L, 679L))
        assertFalse(isDoubleTap(1000L, 100L))
        assertFalse(isDoubleTap(1000L, 0L))
        assertFalse(isDoubleTap(500L, 800L))
        assertTrue(isDoubleTap(1000L, 1000L, 0L))
    }

    @Test
    fun `D42 haptics hydration reduced heart beat intervals and genre modes`() {
        HapticsRuntime.resetHapticsHydrationForTests()
        assertFalse(HapticsRuntime.isHapticsHydrated())
        val track = HapticTrackInput(TempoClass.MID, "edm")
        val settings = HapticsSettings()
        assertNull(HapticsRuntime.hapticEvent(HapticAction.HEART_TAP, track, 0.0, settings))
        assertEquals(0, HapticGenreMode.fromWire("garbage").ordinal)
        assertEquals(HapticGenreMode.AUTO, HapticGenreMode.fromWire(null))
        assertEquals(HapticGenreMode.UNIFORM, HapticGenreMode.fromWire(" Uniform "))
        assertEquals(HapticGenreMode.OFF, HapticGenreMode.fromWire("off"))
        assertEquals(HapticAction.HEART_TAP, HapticAction.fromWire("heart-tap"))
        assertNull(HapticAction.fromWire("nope"))

        HapticsRuntime.markHapticsHydrated()
        assertTrue(HapticsRuntime.isHapticsHydrated())
        val heart = HapticsRuntime.hapticEvent(HapticAction.HEART_TAP, track, 0.0, settings)
        assertEquals(HapticSpec("impact", "medium"), heart?.spec)
        val heartHydrated = HapticsRuntime.hapticEvent(HapticAction.HEART_TAP, track, 0.0, settings)
        assertEquals("medium", heartHydrated?.spec?.style)
        val crate = hapticEvent(HapticAction.CRATE_GENERATE, track, 0.0, settings, true)
        assertEquals(HapticSpec("notification", "success"), crate?.spec)
        val bookmark = hapticEvent(HapticAction.BOOKMARK_SAVE, track, 0.0, settings, true)
        assertEquals(HapticSpec("notification", "success"), bookmark?.spec)
        assertNull(hapticEvent(HapticAction.HEART_TAP, track, 0.0, settings.copy(reducedHaptics = true), true))
        for (action in HapticAction.entries) {
            assertNull(hapticEvent(action, track, 5000.0, settings.copy(reducedHaptics = true), true))
            assertNull(hapticEvent(action, track, 5000.0, settings, false))
        }
        HapticsRuntime.resetHapticsHydrationForTests()
        assertNull(HapticsRuntime.hapticEvent(HapticAction.HEART_TAP, track, 0.0, settings))

        val slow = HapticTrackInput(TempoClass.SLOW, null)
        val mid = HapticTrackInput(TempoClass.MID, null)
        val fast = HapticTrackInput(TempoClass.FAST, null)
        assertEquals(857L, HapticsTuning.BEAT_SLOW_MS)
        assertEquals(667L, HapticsTuning.BEAT_MID_MS)
        assertEquals(500L, HapticsTuning.BEAT_FAST_MS)
        assertEquals(500L, HapticsTuning.FLOOR_INTERVAL_MS)
        val s0 = HapticsSettings()
        assertNull(hapticEvent(HapticAction.BEAT_TICK, mid, 666.0, s0, true))
        val first = hapticEvent(HapticAction.BEAT_TICK, mid, 667.0, s0, true)
        assertEquals(1, first?.beatIndex)
        assertEquals("impact", first?.spec?.kind)
        assertEquals("light", first?.spec?.style)
        assertNull(hapticEvent(HapticAction.BEAT_TICK, mid, 800.0, s0.copy(lastBeatIndex = 1), true))
        val second = hapticEvent(HapticAction.BEAT_TICK, mid, 1334.0, s0.copy(lastBeatIndex = 1), true)
        assertEquals(2, second?.beatIndex)
        assertEquals(1, hapticEvent(HapticAction.BEAT_TICK, slow, 857.0, s0, true)?.beatIndex)
        assertNull(hapticEvent(HapticAction.BEAT_TICK, slow, 856.0, s0, true))
        assertEquals(1, hapticEvent(HapticAction.BEAT_TICK, fast, 500.0, s0, true)?.beatIndex)
        assertNull(hapticEvent(HapticAction.BEAT_TICK, fast, 499.0, s0, true))
        assertNull(hapticEvent(HapticAction.BEAT_TICK, HapticTrackInput(null, null), 500.0, s0, true))
        assertEquals(1, hapticEvent(HapticAction.BEAT_TICK, HapticTrackInput(null, null), 667.0, s0, true)?.beatIndex)

        val edmPattern = hapticPattern("EDM", TempoClass.FAST)
        assertEquals(listOf(0), edmPattern.fireOn)
        assertEquals("heavy", edmPattern.style)
        assertFalse(edmPattern.disabled)
        assertEquals("heavy", hapticPattern("hip hop", TempoClass.MID).style)
        assertEquals("heavy", hapticPattern("trap", TempoClass.MID).style)
        val edmAuto = HapticsSettings()
        assertNull(hapticEvent(HapticAction.BEAT_TICK, HapticTrackInput(TempoClass.MID, "edm"), 667.0, edmAuto, true))
        assertNull(hapticEvent(HapticAction.BEAT_TICK, HapticTrackInput(TempoClass.MID, "edm"), 1334.0, edmAuto, true))
        assertNull(hapticEvent(HapticAction.BEAT_TICK, HapticTrackInput(TempoClass.MID, "edm"), 2001.0, edmAuto, true))
        val edmHeavy = hapticEvent(HapticAction.BEAT_TICK, HapticTrackInput(TempoClass.MID, "edm"), 2668.0, edmAuto, true)
        assertEquals(4, edmHeavy?.beatIndex)
        assertEquals("heavy", edmHeavy?.spec?.style)

        val classical = HapticSettingsClass("classical")
        assertEquals(listOf(0, 1, 2, 3), hapticPattern("classical", TempoClass.MID).fireOn)
        assertEquals("soft", hapticPattern("jazz", TempoClass.MID).style)
        val classTick = hapticEvent(HapticAction.BEAT_TICK, HapticTrackInput(TempoClass.FAST, "jazz"), 500.0, edmAuto, true)
        assertEquals("soft", classTick?.spec?.style)
        assertEquals(listOf(0, 2), hapticPattern("bollywood", TempoClass.MID).fireOn)
        assertEquals("medium", hapticPattern("bollywood", TempoClass.MID).style)
        assertNull(hapticEvent(HapticAction.BEAT_TICK, HapticTrackInput(TempoClass.MID, "bollywood"), 667.0, edmAuto, true))
        assertEquals("medium", hapticEvent(HapticAction.BEAT_TICK, HapticTrackInput(TempoClass.MID, "bollywood"), 1334.0, edmAuto, true)?.spec?.style)
        val lofi = hapticPattern("lo-fi", TempoClass.MID)
        assertTrue(lofi.disabled)
        assertTrue(lofi.fireOn.isEmpty())
        assertTrue(hapticPattern("ambient", TempoClass.SLOW).disabled)
        assertNull(hapticEvent(HapticAction.BEAT_TICK, HapticTrackInput(TempoClass.MID, "lofi"), 2668.0, edmAuto, true))
        assertEquals("medium", hapticPattern("rock", TempoClass.MID).style)
        assertEquals("medium", hapticPattern("pop", TempoClass.MID).style)
        assertEquals(listOf(0, 1, 2, 3), hapticPattern(null, TempoClass.SLOW).fireOn)
        assertEquals("soft", hapticPattern("unknown-genre", TempoClass.SLOW).style)
        assertEquals("light", hapticPattern("unknown-genre", TempoClass.MID).style)

        assertNull(hapticEvent(HapticAction.BEAT_TICK, HapticTrackInput(TempoClass.MID, "edm"), 2668.0, HapticsSettings(genreMode = HapticGenreMode.OFF), true))
        val uniform = hapticEvent(
            HapticAction.BEAT_TICK,
            HapticTrackInput(TempoClass.MID, "lofi"),
            667.0,
            HapticsSettings(genreMode = HapticGenreMode.UNIFORM),
            true,
        )
        assertEquals("light", uniform?.spec?.style)
        assertEquals(1, uniform?.beatIndex)
        commandUnusedCheck(settings, classical)
    }

    private data class HapticSettingsClass(val genre: String)

    private fun commandUnusedCheck(settings: HapticsSettings, holder: HapticSettingsClass?) {
        assertNotNull(settings)
        assertNotNull(holder)
    }

    @Test
    fun `D43 saavn rescue id prefix one fetch and failure cache`() = runBlocking {
        assertEquals("abc", saavnRescueId(testTrack("saavn-abc")))
        assertEquals("abc", saavnRescueId(testTrack("raw-id", saavnId = "  abc  ")))
        assertEquals("xyz", saavnRescueId(testTrack("saavn-other", saavnId = "xyz")))
        assertEquals("plain", saavnRescueId(testTrack("plain")))
        assertNull(saavnRescueId(testTrack("saavn-")))
        assertNull(saavnRescueId(testTrack("   ")))
        assertNull(saavnRescueId(testTrack("saavn-yt", source = TrackSource.YOUTUBE)))
        assertNull(saavnRescueId(testTrack("saavn-it", source = TrackSource.ITUNES)))

        val fetchCounts = HashMap<String, Int>()
        var result: Track? = null
        val rescue = SaavnRescue { id ->
            fetchCounts[id] = (fetchCounts[id] ?: 0) + 1
            result
        }
        assertNull(rescue.resolveSaavnRow(testTrack("saavn-bad")))
        assertEquals(1, fetchCounts["bad"])
        assertNull(rescue.resolveSaavnRow(testTrack("saavn-bad")))
        assertEquals(1, fetchCounts["bad"])
        assertEquals(1, rescue.failedCount())
        assertNull(rescue.resolveSaavnRow(testTrack("saavn-yt", source = TrackSource.YOUTUBE)))
        assertEquals(0, rescue.failedCount() - 1)
        assertNull(rescue.resolveSaavnRow(testTrack("saavn-it", source = TrackSource.ITUNES)))

        val good = SaavnRescue { id ->
            fetchCounts[id] = (fetchCounts[id] ?: 0) + 1
            testTrack("fresh-$id", streamUrl = "https://fresh/$id")
        }
        val fresh = good.resolveSaavnRow(testTrack("saavn-ok"))
        assertEquals("fresh-ok", fresh?.id)
        assertEquals("https://fresh/ok", fresh?.streamUrl)
        assertEquals(0, good.failedCount())
        good.resolveSaavnRow(testTrack("saavn-ok"))
        assertEquals(2, fetchCounts["ok"])

        val throwing = SaavnRescue { throw RuntimeException("offline") }
        assertNull(throwing.resolveSaavnRow(testTrack("saavn-boom")))
        assertNull(throwing.resolveSaavnRow(testTrack("saavn-boom")))
        assertEquals(1, throwing.failedCount())

        var calls = 0
        val cap = SaavnRescue { id ->
            calls += 1
            if (id.startsWith("new-")) testTrack(id) else null
        }
        for (i in 0..200) {
            assertNull(cap.resolveSaavnRow(testTrack("saavn-f$i")))
        }
        assertEquals(200, cap.failedCount())
        assertNull(cap.resolveSaavnRow(testTrack("saavn-f0")))
        assertEquals(202, calls)
        assertNull(cap.resolveSaavnRow(testTrack("saavn-f200")))
        assertEquals(202, calls)
        val freshAfterEvict = cap.resolveSaavnRow(testTrack("saavn-new-0"))
        assertEquals("new-0", freshAfterEvict?.id)
        assertEquals(203, calls)
        assertEquals(200, cap.failedCount())
        cap.resetForTests()
        assertEquals(0, cap.failedCount())
    }

    @Test
    fun `D43 production resolver wires rescue cache metadata builder and prewarm`() = runBlocking {
        val fetchCalls = mutableListOf<String>()
        val syncInputs = mutableListOf<String?>()
        val freshBase = Track(
            id = "saavn-fresh",
            title = "Fresh Title",
            artist = "Fresh Artist",
            artwork = "https://art/fresh.jpg",
            duration = 123_000.0,
            source = TrackSource.SAAVN,
            album = "Fresh Album",
            saavnId = "fresh",
            encryptedUrl = "enc-fresh",
            has320 = true,
            previewUrl = "https://preview/fresh",
        )
        fun freshFor(rawId: String): Track = freshBase.copy(
            id = "saavn-$rawId",
            saavnId = rawId,
            encryptedUrl = "enc-$rawId",
        )
        val resolver = NetworkPlaybackResolver(
            fetchSongById = { id ->
                fetchCalls.add(id)
                if (id.startsWith("dead")) null else freshFor(id)
            },
            resolveSyncUrl = { t ->
                syncInputs.add(t.encryptedUrl)
                t.saavnId?.let { raw -> "https://cdn/${raw}_320.mp4" }
            },
        )

        // Production rescue: strips the saavn- prefix, fetches the full provider
        // row once, resolves its URL and preserves the fresh metadata.
        val rescued = resolver.rescueSaavn(testTrack("saavn-ok", artist = "Ledger Artist"))
        assertNotNull(rescued)
        assertEquals("Fresh Title", rescued.title)
        assertEquals("Fresh Artist", rescued.artist)
        assertEquals("https://art/fresh.jpg", rescued.artwork)
        assertEquals("Fresh Album", rescued.album)
        assertEquals("ok", rescued.saavnId)
        assertEquals("enc-ok", rescued.encryptedUrl)
        assertEquals(true, rescued.has320)
        assertEquals("https://preview/fresh", rescued.previewUrl)
        assertEquals("https://cdn/ok_320.mp4", rescued.streamUrl)
        assertEquals(listOf("ok"), fetchCalls)
        assertEquals(listOf<String?>("enc-ok"), syncInputs)

        // Negative cache is session-scoped on the production resolver; non-saavn
        // rows never touch fetch.
        assertNull(resolver.rescueSaavn(testTrack("saavn-dead")))
        assertNull(resolver.rescueSaavn(testTrack("other-id", saavnId = "dead")))
        assertEquals(1, fetchCalls.count { it == "dead" })
        assertNull(resolver.rescueSaavn(testTrack("yt-1", source = TrackSource.YOUTUBE)))
        assertNull(resolver.rescueSaavn(testTrack("it-1", source = TrackSource.ITUNES)))
        assertEquals(listOf("ok", "dead"), fetchCalls)

        // Builder rescue keeps the original row identity and merges fresh fields.
        val builder = PlayableBuilder(resolver)
        val built = builder.build(listOf(testTrack("saavn-legacy", artist = "Ledger Artist")))
        assertEquals(1, built.rows.size)
        val rescuedRow = built.rows[0]
        assertEquals(PlayableOrigin.RESCUE, rescuedRow.origin)
        assertEquals("https://cdn/legacy_320.mp4", rescuedRow.url)
        assertEquals("saavn-legacy", rescuedRow.track.id)
        assertEquals("Title saavn-legacy", rescuedRow.track.title)
        assertEquals("Ledger Artist", rescuedRow.track.artist)
        assertEquals("https://art/fresh.jpg", rescuedRow.track.artwork)
        assertEquals("Fresh Album", rescuedRow.track.album)
        assertEquals("legacy", rescuedRow.track.saavnId)
        assertEquals("enc-legacy", rescuedRow.track.encryptedUrl)
        assertEquals("https://preview/fresh", rescuedRow.track.previewUrl)
        assertEquals(true, rescuedRow.track.has320)
        assertEquals("https://cdn/legacy_320.mp4", rescuedRow.track.streamUrl)
        assertEquals(1, built.stats.rescueCalls)
        assertEquals(1, fetchCalls.count { it == "legacy" })

        // Repeated builder attempts for a dead id reuse the negative cache.
        val deadBuilt1 = builder.build(listOf(testTrack("saavn-dead2")))
        assertTrue(deadBuilt1.rows.isEmpty())
        assertEquals(1, deadBuilt1.stats.failures)
        val deadBuilt2 = builder.build(listOf(testTrack("saavn-dead2")))
        assertTrue(deadBuilt2.rows.isEmpty())
        assertEquals(1, fetchCalls.count { it == "dead2" })

        // Production prewarm helper uses the same rescue cache and parks the
        // fresh provider row alongside the resolved URL.
        val anchor = testTrack("anchor", streamUrl = "https://cdn/anchor")
        val pm = PrewarmManager(
            defaultResolver = networkPrewarmResolver(resolver),
            dataSaverActive = { false },
            networkKind = { NetworkKind.WIFI },
            now = { 1_000L },
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
        )
        pm.primePrewarm(listOf(anchor, testTrack("saavn-pm")), 0)
        val parked = pm.takePrewarmed("saavn-pm")
        assertNotNull(parked)
        assertEquals("https://cdn/pm_320.mp4", parked.url)
        assertEquals("saavn-pm", parked.row?.id)
        assertEquals("Fresh Album", parked.row?.album)
        assertEquals("enc-pm", parked.row?.encryptedUrl)
        assertEquals(1, fetchCalls.count { it == "pm" })

        val pmDead = PrewarmManager(
            defaultResolver = networkPrewarmResolver(resolver),
            dataSaverActive = { false },
            networkKind = { NetworkKind.WIFI },
            now = { 2_000L },
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
        )
        val deadRow = testTrack("saavn-dead3")
        pmDead.primePrewarm(listOf(anchor, deadRow), 0)
        assertNull(pmDead.takePrewarmed("saavn-dead3"))
        assertEquals(1, fetchCalls.count { it == "dead3" })
        pmDead.primePrewarm(listOf(testTrack("anchor2", streamUrl = "https://cdn/a2"), deadRow), 0)
        assertNull(pmDead.takePrewarmed("saavn-dead3"))
        assertEquals(1, fetchCalls.count { it == "dead3" })

        val buildPm = PrewarmManager(
            defaultResolver = networkPrewarmResolver(resolver),
            dataSaverActive = { false },
            networkKind = { NetworkKind.WIFI },
            now = { 5_000L },
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
        )
        val queued = testTrack("saavn-pm2", artist = "Ledger PM Artist")
        buildPm.primePrewarm(listOf(testTrack("anchor3", streamUrl = "https://cdn/a3"), queued), 0)
        val pmBuilder = PlayableBuilder(resolver = resolver, prewarm = buildPm, now = { 6_000L })
        val pmBuilt = pmBuilder.build(listOf(queued))
        assertEquals(1, pmBuilt.rows.size)
        assertEquals(PlayableOrigin.PREWARM, pmBuilt.rows[0].origin)
        assertEquals("https://cdn/pm2_320.mp4", pmBuilt.rows[0].url)
        assertEquals("saavn-pm2", pmBuilt.rows[0].track.id)
        assertEquals("Ledger PM Artist", pmBuilt.rows[0].track.artist)
        assertEquals("https://art/fresh.jpg", pmBuilt.rows[0].track.artwork)
        assertEquals("Fresh Album", pmBuilt.rows[0].track.album)
        assertEquals("enc-pm2", pmBuilt.rows[0].track.encryptedUrl)
        assertEquals("pm2", pmBuilt.rows[0].track.saavnId)
        assertEquals(1, fetchCalls.count { it == "pm2" })
    }

    @Test
    fun `D44 spread shuffle deterministic adjacency gap demand and seed bucket`() {
        assertEquals(2166136261L, hash32Unsigned(""))
        assertEquals(0xe40c292cL, hash32Unsigned("a"))
        assertEquals(0xbf9cf968L, hash32Unsigned("foobar"))
        val rng = seededRandom(42)
        assertEquals(0.60110375192016363, rng(), 1e-15)
        assertEquals(0.44829055899754167, rng(), 1e-15)
        assertEquals(0.85246579349040985, rng(), 1e-15)
        assertEquals(0.66973404143936932, rng(), 1e-15)
        for (v in seededRandom(7).let { r -> List(20) { r() } }) {
            assertTrue(v >= 0.0 && v < 1.0)
        }
        val sameA = List(5) { seededRandom(123)() }
        assertTrue(sameA.all { it == sameA[0] })

        fun playlist(nArtists: Int = 6, perArtist: Int = 5): List<SpreadItem> {
            val out = ArrayList<SpreadItem>()
            for (a in 0 until nArtists) for (i in 0 until perArtist) {
                out.add(SpreadItem("t$a-$i", "artist$a"))
            }
            return out
        }
        val p = playlist()
        assertEquals(30, p.size)
        assertTrue(spreadShuffle(emptyList<SpreadItem>()) { 0.5 }.isEmpty())
        for (run in 0 until 25) {
            val out = spreadShuffle(p, seededRandom(0xc0ffee + run))
            assertEquals(p.size, out.size)
            assertEquals(p.map { it.id }.sorted(), out.map { it.id }.sorted())
        }
        val a = spreadShuffle(p, seededRandom(42)).map { it.id }
        val b = spreadShuffle(p, seededRandom(42)).map { it.id }
        assertEquals(a, b)
        val c = spreadShuffle(p, seededRandom(43)).map { it.id }
        assertNotEquals(a, c)
        val sequences = HashSet<String>()
        for (run in 0 until 30) {
            val out = spreadShuffle(p, seededRandom(0xd1ce + run))
            sequences.add(out.joinToString(">") { it.artist })
        }
        assertTrue(sequences.size > 1)

        var adjacent = 0
        for (run in 0 until 300) {
            val out = spreadShuffle(p, seededRandom(0xbeef + run))
            for (i in 1 until out.size) {
                if (out[i].artist == out[i - 1].artist) adjacent += 1
            }
        }
        assertEquals(0, adjacent)

        var gapSum = 0
        var gapCount = 0
        for (run in 0 until 100) {
            val out = spreadShuffle(p, seededRandom(0xfeed + run))
            for (i in 1 until out.size) {
                for (j in i - 1 downTo 0) {
                    if (out[j].artist == out[i].artist) {
                        gapSum += i - j
                        gapCount += 1
                        break
                    }
                }
            }
        }
        assertTrue(gapCount > 0)
        assertTrue(gapSum.toDouble() / gapCount >= 3.75)

        val dominant = ArrayList<SpreadItem>()
        for (i in 0 until 9) dominant.add(SpreadItem("x$i", "X"))
        dominant.add(SpreadItem("y", "Y"))
        var firstOrLast = 0
        for (run in 0 until 200) {
            val out = spreadShuffle(dominant, seededRandom(0x99 + run))
            if (out.first().id == "y" || out.last().id == "y") firstOrLast += 1
        }
        assertTrue(firstOrLast.toDouble() / 200.0 < 0.2)

        val credited = listOf(
            SpreadItem("1", "A, B"),
            SpreadItem("2", "a & C"),
            SpreadItem("3", " A "),
        )
        val grouped = spreadShuffle(credited, seededRandom(5))
        assertEquals(listOf("1", "2", "3"), grouped.map { it.id }.sorted())

        val ids = listOf("a", "b", "c")
        val s1 = shuffleSeedFor(ids, 10_000L, ::hash32)
        val s2 = shuffleSeedFor(ids, 10_233L, ::hash32)
        val s3 = shuffleSeedFor(ids, 11_300L, ::hash32)
        assertEquals(s1, s2)
        assertNotEquals(s1, s3)
        assertEquals(1024L, SpreadShuffleTuning.SEED_BUCKET_MS)
    }
}
