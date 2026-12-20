package com.tsf.music.core.mindbeat

import com.tsf.music.core.model.EventType
import com.tsf.music.core.model.GradeWeights
import com.tsf.music.core.model.ListenGrade
import com.tsf.music.core.model.ReasonCode
import com.tsf.music.core.model.SourceSurface
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * Wave 4 L1 lock tests — C2–C9 against the shipped TS fixtures
 * (`tests/ai/ledger.test.ts`, `tests/ai/gauntlet-r2.test.ts` R1/R2/R9/R17).
 */
class MindbeatLedgerTest {
    private val t0 = localTime(2025, 5, 15, 8, 0)

    private fun meta(
        id: String,
        artist: String = "arijit singh",
        energy: Double = 0.4,
        durationMs: Double = 210000.0,
    ) = TrackStartMeta(
        trackId = id,
        artist = artist,
        title = "Song $id",
        durationMs = durationMs,
        energy = energy,
        valence = 0.4,
        wasRecommended = false,
    )

    // ── C2 ──────────────────────────────────────────────────────────────

    @Test
    @DisplayName("C2: gradeFor uses only time/ratio thresholds; skipBucket deciles 1..10")
    fun c2Grading() {
        val dur = 210000.0
        assertEquals(ListenGrade.INSTANT_REJECT, gradeFor(true, 2000.0, dur, 2000.0 / dur))
        assertEquals(ListenGrade.INSTANT_REJECT, gradeFor(true, 4999.0, dur, 4999.0 / dur))
        assertEquals(ListenGrade.EARLY_SKIP, gradeFor(true, 5000.0, dur, 5000.0 / dur))
        assertEquals(ListenGrade.EARLY_SKIP, gradeFor(true, 15000.0, dur, 15000.0 / dur))
        assertEquals(ListenGrade.EARLY_SKIP, gradeFor(true, 29999.0, dur, 29999.0 / dur))
        assertEquals(ListenGrade.MID_SKIP, gradeFor(true, 30000.0, dur, 30000.0 / dur))
        assertEquals(ListenGrade.MID_SKIP, gradeFor(true, 90000.0, dur, 0.43))
        assertEquals(ListenGrade.LATE_SKIP, gradeFor(true, 180000.0, dur, 0.857))
        assertEquals(ListenGrade.LATE_SKIP, gradeFor(true, 180000.0, 240000.0, 0.75))
        assertEquals(ListenGrade.COMPLETED, gradeFor(true, 205000.0, dur, 0.976))
        assertEquals(ListenGrade.COMPLETED, gradeFor(false, dur, dur, 1.0))
        // completed-ratio check runs first
        assertEquals(ListenGrade.COMPLETED, gradeFor(true, 1000.0, 1000.0, 1.0))

        assertEquals(1, skipBucketOf(0.0))
        assertEquals(1, skipBucketOf(-0.2))
        assertEquals(1, skipBucketOf(0.05))
        assertEquals(1, skipBucketOf(0.1))
        assertEquals(2, skipBucketOf(0.1001))
        assertEquals(5, skipBucketOf(0.5))
        assertEquals(6, skipBucketOf(0.55))
        assertEquals(10, skipBucketOf(1.0))
        assertEquals(10, skipBucketOf(1.5))
    }

    @Test
    @DisplayName("L1 parity: REPLAY upgrades a completed re-listen within 7d (cross-boot hydration too)")
    fun replayUpgrade() = runBlocking {
        val store = MemoryLedgerStore()
        var now = t0
        val ledger = EventLedger(store, { now })
        ledger.init()
        ledger.onAppActive()
        ledger.trackStarted(meta("t-replay"), SourceSurface.USER_QUEUE)
        ledger.heartbeat(210000.0)
        ledger.finalizeTrack(false, "end")
        now += 3600_000
        ledger.trackStarted(meta("t-replay"), SourceSurface.USER_QUEUE)
        ledger.heartbeat(210000.0)
        ledger.finalizeTrack(false, "end")
        val listens = store.getListens().sortedBy { it.startedTs }
        assertEquals(ListenGrade.COMPLETED, listens[0].grade)
        assertEquals(ListenGrade.REPLAY, listens[1].grade)

        // Cross-boot hydration: a fresh ledger boots within 7d and upgrades.
        now += 3600_000
        val ledger2 = EventLedger(store, { now })
        ledger2.init()
        ledger2.onAppActive()
        ledger2.trackStarted(meta("t-replay"), SourceSurface.USER_QUEUE)
        ledger2.heartbeat(210000.0)
        ledger2.finalizeTrack(false, "end")
        val all = store.getListens().sortedBy { it.startedTs }
        assertEquals(3, all.size)
        assertEquals(ListenGrade.REPLAY, all[2].grade)
    }

    // ── C3 ──────────────────────────────────────────────────────────────

    @Test
    @DisplayName("C3: blame splits locked — INSTANT .4/.2/.2/.2, COMPLETED .6/.3/.1/0, HEART .7/.3/0/0")
    fun c3BlameSplits() {
        val instant = BlameSplits.INSTANT_REJECT
        assertEquals(0.4, instant.artist)
        assertEquals(0.2, instant.track)
        assertEquals(0.2, instant.mood)
        assertEquals(0.2, instant.session)
        assertEquals(1.0, instant.total, 1e-12)

        val early = BlameSplits.EARLY_SKIP
        assertEquals(0.5, early.artist)
        assertEquals(0.25, early.track)
        assertEquals(0.25, early.mood)
        assertEquals(0.0, early.session)

        for (split in listOf(BlameSplits.MID_SKIP, BlameSplits.LATE_SKIP, BlameSplits.COMPLETED)) {
            assertEquals(0.6, split.artist)
            assertEquals(0.3, split.track)
            assertEquals(0.1, split.mood)
            assertEquals(0.0, split.session)
        }

        val heart = BlameSplits.HEART
        assertEquals(0.7, heart.artist)
        assertEquals(0.3, heart.track)
        assertEquals(0.0, heart.mood)
        assertEquals(0.0, heart.session)
        assertEquals(BlameSplits.HEART, BlameSplits.DOWNLOAD)

        // Numeric anchors from the TS ledger test.
        assertEquals(-1.2, GradeWeights.INSTANT_REJECT * BlameSplits.INSTANT_REJECT.artist, 1e-12)
        assertEquals(1.2, GradeWeights.COMPLETED * BlameSplits.COMPLETED.artist, 1e-12)
        assertEquals(2.8, GradeWeights.HEART * BlameSplits.HEART.artist, 1e-12)

        assertEquals(BlameSplits.INSTANT_REJECT, BlameSplits.forGrade(ListenGrade.INSTANT_REJECT))
        assertEquals(BlameSplits.EARLY_SKIP, BlameSplits.forGrade(ListenGrade.EARLY_SKIP))
        assertEquals(BlameSplits.MID_SKIP, BlameSplits.forGrade(ListenGrade.MID_SKIP))
        assertEquals(BlameSplits.LATE_SKIP, BlameSplits.forGrade(ListenGrade.LATE_SKIP))
        assertEquals(BlameSplits.COMPLETED, BlameSplits.forGrade(ListenGrade.COMPLETED))
        assertEquals(BlameSplits.COMPLETED, BlameSplits.forGrade(ListenGrade.REPLAY))
        assertNull(BlameSplits.forGrade(ListenGrade.HEART))
        assertNull(BlameSplits.forGrade(ListenGrade.DOWNLOAD))
        assertNull(BlameSplits.forGrade(ListenGrade.NOT_FOR_ME))
    }

    // ── C4 ──────────────────────────────────────────────────────────────

    @Test
    @DisplayName("C4: sessions — new after ≥30min gap, 45min cap NOT enforced, APP_BACKGROUND checkpoints only")
    fun c4Sessions() = runBlocking {
        assertEquals(30, SessionConfig.GAP_MINUTES)
        assertEquals(2700, SessionConfig.MAX_MINUTES)

        val store = MemoryLedgerStore()
        var now = t0
        val ledger = EventLedger(store, { now })
        ledger.init()
        val s1 = ledger.onAppActive()
        assertTrue(s1.startsWith("s-"))
        now += 29 * 60_000L
        assertEquals(s1, ledger.onAppActive()) // 29 min gap → same session
        now += 29 * 60_000L
        assertEquals(s1, ledger.onAppActive()) // gap measured from last activity (29 min)
        now += 30 * 60_000L
        val s2 = ledger.onAppActive() // ≥30 min gap → new session
        assertNotEquals(s1, s2)
        val sessions = store.getSessions()
        val old = sessions.first { it.id == s1 }
        assertNotNull(old.endTs)
        assertEquals(now, old.endTs)
        assertEquals(s2, ledger.activeSessionId)

        // 45-min cap constant exists but is NOT enforced (parity).
        val capStore = MemoryLedgerStore()
        var capNow = t0
        val capLedger = EventLedger(capStore, { capNow })
        capLedger.init()
        val first = capLedger.onAppActive()
        for (i in 1..90) {
            capNow += 60_000L
            assertEquals(first, capLedger.onAppActive())
        }
        assertEquals(first, capLedger.activeSessionId)

        // APP_BACKGROUND checkpoints the session but never finalizes the live listen.
        val bgStore = MemoryLedgerStore()
        var bgNow = t0
        val bgLedger = EventLedger(bgStore, { bgNow })
        bgLedger.init()
        bgLedger.onAppActive()
        bgLedger.trackStarted(meta("t-bg"), SourceSurface.USER_QUEUE)
        bgNow += 60_000L
        bgLedger.heartbeat(60_000.0)
        bgLedger.onAppBackground()
        assertEquals("t-bg", bgLedger.inFlightTrackId)
        assertEquals(0, bgStore.getListens().size)
        val bgSessions = bgStore.getSessions()
        assertEquals(1, bgSessions.size)
        assertEquals(1, bgSessions[0].trackCount)
        assertEquals(60_000.0, bgSessions[0].totalListenMs, 1e-9)
        assertNull(bgSessions[0].endTs)
        val events = bgStore.getEvents()
        assertTrue(events.any { it.type == EventType.APP_BACKGROUND })
        assertTrue(events.any { it.type == EventType.APP_BACKGROUND && (it.payload["sessionDurationMs"] as Number).toLong() == 60_000L })
    }

    // ── C5 ──────────────────────────────────────────────────────────────

    @Test
    @DisplayName("C5: 10s heartbeats; boot recovery rebuilds partial listen + synthetic <id>-rc TRACK_END exactly once")
    fun c5CrashRecovery() = runBlocking {
        assertEquals(10, HEARTBEAT_SECONDS)
        // Heartbeat flush cadence: every 10 000 ms of accumulated listen.
        val store = MemoryLedgerStore()
        var now = t0
        val ledger = EventLedger(store, { now })
        ledger.init()
        ledger.onAppActive()
        ledger.trackStarted(meta("hb"), SourceSurface.USER_QUEUE)
        ledger.heartbeat(9999.0)
        assertEquals(0, store.getEvents().count { it.type == EventType.TRACK_HEARTBEAT })
        ledger.heartbeat(10_000.0)
        val hbs1 = store.getEvents().filter { it.type == EventType.TRACK_HEARTBEAT }
        assertEquals(1, hbs1.size)
        assertEquals(10_000.0, (hbs1[0].payload["elapsedMs"] as Number).toDouble(), 1e-9)
        ledger.heartbeat(20_000.0)
        val hbs2 = store.getEvents().filter { it.type == EventType.TRACK_HEARTBEAT }
        assertEquals(2, hbs2.size)
        assertEquals(20_000.0, (hbs2[1].payload["elapsedMs"] as Number).toDouble(), 1e-9)
        ledger.heartbeat(15_000.0) // max-not-overwrite: elapsed goes back, nothing new flushes
        assertEquals(2, store.getEvents().count { it.type == EventType.TRACK_HEARTBEAT })

        // Crash session: boot 1 plays 30s then dies with no finalize.
        val crashStore = MemoryLedgerStore()
        var crashNow = t0
        val l1 = EventLedger(crashStore, { crashNow })
        l1.init()
        val sid = l1.onAppActive()
        l1.trackStarted(meta("t-crash"), SourceSurface.USER_QUEUE)
        crashNow += 30_000L
        l1.heartbeat(30_000.0)
        // (app killed — no finalize, no closeSession)
        crashNow += 3600_000L
        val l2 = EventLedger(crashStore, { crashNow })
        l2.init()
        val listens = crashStore.getListens()
        assertEquals(1, listens.size)
        val rec = listens[0]
        assertEquals("t-crash", rec.trackId)
        assertEquals(30_000.0, rec.listenedMs, 1e-9)
        assertEquals(30_000.0 / 210_000.0, rec.completionRatio, 1e-3)
        assertEquals(ListenGrade.MID_SKIP, rec.grade)
        assertEquals(sid, rec.sessionId)
        assertEquals(SourceSurface.USER_QUEUE, rec.surface)
        assertFalse(rec.wasRecommended)
        assertEquals("Unknown", rec.artist) // producer shape carries artistId, never the name

        val startEvent = crashStore.getEvents().first { it.type == EventType.TRACK_START }
        val synthetic = crashStore.getEvents().filter { it.type == EventType.TRACK_END && it.payload["recovered"] == true }
        assertEquals(1, synthetic.size)
        assertEquals("${startEvent.id}-rc", synthetic[0].id)
        assertEquals(startEvent.ts + 1, synthetic[0].ts)
        assertEquals("t-crash", synthetic[0].trackId)

        // Repeated init on same instance + fresh instances across 4 boots: still exactly one listen.
        l2.init()
        for (boot in 3..4) {
            crashNow += 3600_000L
            EventLedger(crashStore, { crashNow }).init()
        }
        assertEquals(1, crashStore.getListens().size)

        // No heartbeat: closes the start with synthetic close, appends no listen.
        val zeroStore = MemoryLedgerStore()
        var zeroNow = t0
        val z1 = EventLedger(zeroStore, { zeroNow })
        z1.init()
        z1.onAppActive()
        z1.trackStarted(meta("t-zero"), SourceSurface.USER_QUEUE)
        zeroNow += 60_000L
        EventLedger(zeroStore, { zeroNow }).init()
        assertEquals(0, zeroStore.getListens().size)
        assertEquals(1, zeroStore.getEvents().count { it.type == EventType.TRACK_END && it.payload["recovered"] == true })
        zeroNow += 60_000L
        EventLedger(zeroStore, { zeroNow }).init()
        assertEquals(1, zeroStore.getEvents().count { it.type == EventType.TRACK_END && it.payload["recovered"] == true })
    }

    // ── C6 ──────────────────────────────────────────────────────────────

    @Test
    @DisplayName("C6: single-owner — re-start <15s no-op, duplicate start <2s skipped, dual instrumentation one listen")
    fun c6SingleOwner() = runBlocking {
        // R1: UI + service report the same start 1s apart → one TRACK_START, one COMPLETED listen.
        val store = MemoryLedgerStore()
        var now = t0
        val ledger = EventLedger(store, { now })
        ledger.init()
        ledger.onAppActive()
        ledger.trackStarted(meta("t-dual"), SourceSurface.USER_QUEUE)
        now += 1000L
        ledger.trackStarted(meta("t-dual"), SourceSurface.USER_QUEUE)
        now += 200_000L
        ledger.heartbeat(201_000.0)
        ledger.finalizeTrack(false, "end")
        val listens = store.getListens()
        assertEquals(1, listens.size)
        assertEquals(ListenGrade.COMPLETED, listens[0].grade)
        assertEquals(1, store.getEvents().count { it.type == EventType.TRACK_START })

        // Re-start same in-flight track <15s is a no-op (surface updated only).
        val reStore = MemoryLedgerStore()
        var reNow = t0
        val reLedger = EventLedger(reStore, { reNow })
        reLedger.init()
        reLedger.onAppActive()
        reLedger.trackStarted(meta("t-same"), SourceSurface.USER_QUEUE)
        reNow += 14_000L
        reLedger.trackStarted(meta("t-same"), SourceSurface.RADIO)
        assertEquals(1, reStore.getEvents().count { it.type == EventType.TRACK_START })
        reNow += 6000L
        reLedger.heartbeat(20_000.0)
        val reListen = reLedger.finalizeTrack(false, "end")
        assertNotNull(reListen)
        assertEquals(SourceSurface.RADIO, reListen!!.surface)
        assertEquals(1, reStore.getListens().size)

        // Re-start after ≥15s in-flight finalizes (jump) and restarts.
        val lateStore = MemoryLedgerStore()
        var lateNow = t0
        val lateLedger = EventLedger(lateStore, { lateNow })
        lateLedger.init()
        lateLedger.onAppActive()
        lateLedger.trackStarted(meta("t-late"), SourceSurface.USER_QUEUE)
        lateNow += 16_000L
        lateLedger.heartbeat(16_000.0)
        lateLedger.trackStarted(meta("t-late"), SourceSurface.USER_QUEUE)
        assertEquals(1, lateStore.getListens().size)
        assertEquals(ListenGrade.EARLY_SKIP, lateStore.getListens()[0].grade)
        assertEquals(2, lateStore.getEvents().count { it.type == EventType.TRACK_START })

        // Duplicate start for an already-finalized track within 2s is skipped.
        val dupStore = MemoryLedgerStore()
        var dupNow = t0
        val dupLedger = EventLedger(dupStore, { dupNow })
        dupLedger.init()
        dupLedger.onAppActive()
        dupLedger.trackStarted(meta("t-dup"), SourceSurface.USER_QUEUE)
        dupNow += 500L
        dupLedger.heartbeat(500.0)
        dupLedger.finalizeTrack(false, "end")
        assertEquals(null, dupLedger.inFlightTrackId)
        dupNow = t0 + 1999L
        dupLedger.trackStarted(meta("t-dup"), SourceSurface.USER_QUEUE)
        assertEquals(null, dupLedger.inFlightTrackId) // skipped
        assertEquals(1, dupStore.getEvents().count { it.type == EventType.TRACK_START })
        dupNow = t0 + 2000L
        dupLedger.trackStarted(meta("t-dup"), SourceSurface.USER_QUEUE)
        assertEquals("t-dup", dupLedger.inFlightTrackId) // accepted at exactly 2s
        assertEquals(2, dupStore.getEvents().count { it.type == EventType.TRACK_START })
    }

    @Test
    @DisplayName("C6: jump transitions grade exactly one MID_SKIP per listened track (no phantom 0ms)")
    fun c6JumpTransitions() = runBlocking {
        val store = MemoryLedgerStore()
        var now = t0
        val ledger = EventLedger(store, { now })
        ledger.init()
        ledger.onAppActive()
        // Track A plays 90s then a backgrounded transition to track B.
        ledger.trackStarted(
            TrackStartMeta("A", "arijit singh", durationMs = 210_000.0, energy = 0.4, valence = 0.4, wasRecommended = false),
            SourceSurface.USER_QUEUE,
        )
        now += 90_000L
        ledger.heartbeat(90_000.0)
        ledger.finalizeTrack(false, "jump")
        ledger.trackStarted(
            TrackStartMeta("B", "pritam", durationMs = 210_000.0, energy = 0.5, valence = 0.5, wasRecommended = false),
            SourceSurface.RADIO,
        )
        now += 120_000L
        ledger.heartbeat(120_000.0)
        ledger.finalizeTrack(false, "jump")
        val listens = store.getListens().sortedBy { it.startedTs }
        assertEquals(2, listens.size)
        assertEquals(ListenGrade.MID_SKIP, listens[0].grade)
        assertEquals(90_000.0, listens[0].listenedMs, 1e-9)
        assertEquals(120_000.0, listens[1].listenedMs, 1e-9)
        assertFalse(listens.any { it.listenedMs == 0.0 })
        assertEquals(2, store.getEvents().count { it.type == EventType.TRACK_SKIP })
        assertTrue(store.getEvents().filter { it.type == EventType.TRACK_SKIP }.all { it.payload["cause"] == "jump" })

        // Natural end emits TRACK_END; marked pending skip emits TRACK_SKIP.
        val evStore = MemoryLedgerStore()
        var evNow = t0
        val evLedger = EventLedger(evStore, { evNow })
        evLedger.init()
        evLedger.onAppActive()
        evLedger.trackStarted(meta("nat"), SourceSurface.USER_QUEUE)
        evLedger.heartbeat(200_000.0)
        evLedger.finalizeTrack(false, "end")
        assertEquals(1, evStore.getEvents().count { it.type == EventType.TRACK_END && it.payload["cause"] == "end" })
        evLedger.trackStarted(meta("pend"), SourceSurface.USER_QUEUE)
        evLedger.heartbeat(200_000.0)
        evLedger.markPendingSkip()
        evLedger.finalizeTrack(false, "end")
        assertEquals(1, evStore.getEvents().count { it.type == EventType.TRACK_SKIP && it.payload["cause"] == "end" })
        assertEquals(2, evStore.getListens().size)
    }

    // ── C7 ──────────────────────────────────────────────────────────────

    @Test
    @DisplayName("C7: ids zero-padded base-36 string-monotonic past counter 35 (R-LOCK-1)")
    fun c7Ids() = runBlocking {
        val tsAbc = 10 * 36 * 36 + 11 * 36 + 12 // 13368 == "abc" in base-36
        assertEquals("abc-000z", formatEventId(tsAbc.toLong(), 35))
        assertEquals("abc-0010", formatEventId(tsAbc.toLong(), 36))
        assertTrue(formatEventId(tsAbc.toLong(), 35) < formatEventId(tsAbc.toLong(), 36))

        resetEventIdCounterForTest()
        val store = MemoryLedgerStore()
        val ledger = EventLedger(store, { t0 })
        ledger.init()
        for (i in 0 until 40) {
            ledger.searchQueried("q$i", i)
        }
        val events = store.getEvents()
        assertEquals(40, events.size)
        val ids = events.map { it.id }
        // Same timestamp → string order must equal emission order.
        for (i in 0 until ids.size - 1) assertTrue(ids[i] < ids[i + 1], "id[$i] ${ids[i]} < id[${i + 1}] ${ids[i + 1]}")
        assertEquals("000z", ids[34].substringAfter('-'))
        assertEquals("0010", ids[35].substringAfter('-'))
        assertTrue(ids.all { Regex("^[0-9a-z]+-[0-9a-z]{4,}$").matches(it) })
    }

    @Test
    @DisplayName("C7: retention — 90d raw events, 20k cap keeps newest 18k, first-open-of-day, sessions 180d view")
    fun c7Retention() = runBlocking {
        assertEquals(90, Retention.RAW_EVENT_DAYS)
        assertEquals(20_000, Retention.MAX_RAW_EVENTS)
        assertEquals(2_000, Retention.COMPACT_BATCH)
        assertEquals(180, Retention.SESSION_DAYS)
        val day = 86_400_000L
        val now = localTime(2025, 5, 15, 8, 0)

        // 90-day raw retention.
        val store = MemoryLedgerStore()
        store.appendEvents(
            listOf(
                LedgerEvent("old", now - 91 * day, EventType.TRACK_HEARTBEAT, "s", "t"),
                LedgerEvent("keep", now - 10 * day, EventType.TRACK_HEARTBEAT, "s", "t"),
            ),
        )
        EventLedger(store, { now }).maybeCompact()
        assertEquals(listOf("keep"), store.getEvents().map { it.id })

        // Hard cap: 22 000 events → exactly 18 000 remain.
        val capStore = MemoryLedgerStore()
        val base = 1700000000000L
        capStore.appendEvents(
            (0 until 22_000).map { i ->
                LedgerEvent("e-$i", base + i * 1000L, EventType.TRACK_HEARTBEAT, "s", null, payload = emptyMap())
            },
        )
        EventLedger(capStore, { base + 22_001_000L }).maybeCompact()
        assertEquals(18_000, capStore.countEvents())
        assertTrue(capStore.getEvents().all { it.id.removePrefix("e-").toInt() >= 4000 })
        assertFalse(capStore.getEvents().any { it.id == "e-3999" })

        // First-open-of-day: second compaction on the same day is a no-op; next day runs.
        val dailyStore = MemoryLedgerStore()
        var dailyNow = now
        val dailyLedger = EventLedger(dailyStore, { dailyNow })
        dailyLedger.maybeCompact()
        dailyStore.appendEvents(listOf(LedgerEvent("doomed", dailyNow - 91 * day, EventType.TRACK_HEARTBEAT, "s", "t")))
        dailyLedger.maybeCompact()
        assertEquals(1, dailyStore.countEvents()) // same day → skipped
        dailyNow += day
        dailyLedger.maybeCompact()
        assertEquals(0, dailyStore.countEvents())

        // Sessions read window defaults to 180d (older rows filtered; wider window sees them).
        val sessStore = MemoryLedgerStore()
        sessStore.upsertSession(
            SessionRecord("old-s", now - 200 * day, daypart = BlockName.MORNING, dayKind = DayKind.WEEKDAY, trackCount = 1, totalListenMs = 1000.0),
        )
        sessStore.upsertSession(
            SessionRecord("new-s", now - 10 * day, daypart = BlockName.MORNING, dayKind = DayKind.WEEKDAY, trackCount = 2, totalListenMs = 2000.0),
        )
        val sessLedger = EventLedger(sessStore, { now })
        assertEquals(listOf("new-s"), sessLedger.getSessions().map { it.id })
        assertEquals(listOf("old-s", "new-s"), sessLedger.getSessions(365).map { it.id })
    }

    // ── L1 parity: event taxonomy ───────────────────────────────────────

    @Test
    @DisplayName("L1 parity: scripted session fires the full event taxonomy with complete fields")
    fun eventTaxonomy() = runBlocking {
        val store = MemoryLedgerStore()
        var now = t0
        val ledger = EventLedger(store, { now })
        ledger.init()
        ledger.onAppActive()
        ledger.trackStarted(meta("t1"), SourceSurface.USER_QUEUE)
        now += 10_000L
        ledger.heartbeat(10_000.0)
        now += 10_000L
        ledger.heartbeat(20_000.0)
        ledger.recExposed("t9", SourceSurface.SMART_SHUFFLE, 1, true)
        ledger.searchQueried("arijit", 20)
        ledger.searchClicked("t2", 0)
        now += 5_000L
        ledger.markPendingSkip()
        ledger.finalizeTrack(true, "skip")
        ledger.liked(TrackBrief("t2", "pritam"), SourceSurface.SEARCH)
        ledger.queueAdded(TrackBrief("t3", "pritam"), SourceSurface.USER_QUEUE)
        ledger.queueRemoved("t3", false)
        ledger.notForMe("t4", SourceSurface.RADIO)
        ledger.stationEnded(5, 0.62)
        ledger.onAppBackground()

        val events = store.getEvents()
        val types = events.map { it.type }.toSet()
        val expected = listOf(
            EventType.SESSION_START, EventType.TRACK_START, EventType.TRACK_HEARTBEAT,
            EventType.TRACK_SKIP, EventType.TRACK_LIKE, EventType.QUEUE_ADD_MANUAL,
            EventType.QUEUE_REMOVE, EventType.REC_EXPOSURE, EventType.SEARCH_QUERY,
            EventType.SEARCH_CLICK, EventType.NOT_FOR_ME, EventType.STATION_ENDED,
            EventType.APP_BACKGROUND,
        )
        for (t in expected) assertTrue(types.contains(t), "missing event type $t")
        for (e in events) {
            assertTrue(e.id.isNotEmpty())
            assertTrue(e.ts > 0)
            assertTrue(e.sessionId.isNotEmpty())
        }
        val listens = store.getListens()
        assertEquals(1, listens.size)
        assertEquals(ListenGrade.EARLY_SKIP, listens[0].grade) // 20s of 210s
        val sessionStartIdx = events.indexOfFirst { it.type == EventType.SESSION_START }
        assertTrue(sessionStartIdx >= 0)
    }

    @Test
    @DisplayName("L1 parity: discrete signals, seeks and SEARCH v2 payloads")
    fun discreteSignals() = runBlocking {
        val store = MemoryLedgerStore()
        var now = t0
        val ledger = EventLedger(store, { now })
        ledger.init()
        ledger.onAppActive()
        ledger.trackStarted(meta("t1"), SourceSurface.USER_QUEUE)
        ledger.seek(10_000.0, 5_000.0)
        ledger.heartbeat(50_000.0)
        ledger.finalizeTrack(false, "end")
        ledger.unliked(TrackBrief("t1", "arijit singh"))
        ledger.downloaded(TrackBrief("t1", "arijit singh"))
        ledger.singalongDwell(TrackBrief("t1", "arijit singh"), 0.75, SourceSurface.LIKED)
        ledger.searchQueriedV2(
            query = "tum hi ho",
            normalized = "tum hi ho",
            resultCount = 12,
            planKind = "song",
            probes = listOf("tum hi ho"),
            latencyMs = 42.0,
            corrections = listOf(QueryCorrection("tum hi ho", "tum hi ho aashiqui 2")),
            correlationId = "corr-1",
        )
        ledger.searchClickedV2("t1", 0, "tum hi ho", "tum hi ho", "corr-1", true)
        ledger.aiPlaylistSaved("pl-1", "hash-1")
        ledger.aiRegenerated("hash-1", 2)

        val events = store.getEvents()
        val seek = events.first { it.type == EventType.TRACK_SEEK }
        assertEquals("t1", seek.trackId)
        assertEquals(10_000.0, (seek.payload["fromMs"] as Number).toDouble(), 1e-9)
        assertEquals(5_000.0, (seek.payload["toMs"] as Number).toDouble(), 1e-9)
        assertTrue(events.any { it.type == EventType.TRACK_UNLIKE && it.trackId == "t1" })
        assertTrue(events.any { it.type == EventType.TRACK_DOWNLOAD && it.payload["artist"] == "arijit singh" })
        val dwell = events.first { it.type == EventType.SINGALONG_DWELL }
        assertEquals(0.75, (dwell.payload["openRatio"] as Number).toDouble(), 1e-9)
        assertEquals(SourceSurface.LIKED, dwell.surface)
        val sq = events.first { it.type == EventType.SEARCH_QUERY }
        assertEquals(2, sq.payload["v"])
        assertEquals("corr-1", sq.payload["correlationId"])
        assertEquals(listOf("tum hi ho"), sq.payload["probes"])
        @Suppress("UNCHECKED_CAST")
        val corrections = sq.payload["corrections"] as List<Map<String, String>>
        assertEquals(mapOf("from" to "tum hi ho", "to" to "tum hi ho aashiqui 2"), corrections[0])
        val sc = events.first { it.type == EventType.SEARCH_CLICK }
        assertEquals(2, sc.payload["v"])
        assertEquals("corr-1", sc.payload["correlationId"])
        assertEquals(true, sc.payload["lyricVerified"])
        assertTrue(events.any { it.type == EventType.PLAYLIST_SAVE_AI && it.trackId == "pl-1" && it.payload["promptHash"] == "hash-1" })
        assertTrue(events.any { it.type == EventType.AI_REGENERATE && it.payload["variantIndex"] == 2 })
        assertEquals(ReasonCode.BECAUSE_PLAYED.wire, "BECAUSE_PLAYED")
    }
}
