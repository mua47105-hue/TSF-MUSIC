package com.tsf.music.core.mindbeat

import com.tsf.music.core.model.EventType
import com.tsf.music.core.model.ListenGrade
import com.tsf.music.core.model.SourceSurface
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * Wave 4 L1 lock tests — C8 (atomic fold, FIX-A1) and C9 (fold semantics,
 * F9 historical summary), ported from `tests/fix_a_ledger_atomicity.test.ts`
 * and `tests/wave2_historical_locks.test.ts`.
 */
class MindbeatHistoricalTest {
    private val day = 86_400_000L
    private val now = localTime(2025, 5, 15, 8, 0)
    private val watermark = HISTORICAL_WATERMARK

    private var n = 0
    private fun ev(
        ts: Long,
        type: EventType,
        trackId: String?,
        payload: Map<String, Any?> = emptyMap(),
    ): LedgerEvent {
        n += 1
        return LedgerEvent(
            id = "$ts-${n.toString().padStart(4, '0')}",
            ts = ts,
            type = type,
            sessionId = "s1",
            trackId = trackId,
            payload = payload,
        )
    }

    private suspend fun seedDoomedDay(store: LedgerStore) {
        val doomedDay = localTime(2025, 1, 10, 12, 0) // Feb 10
        store.appendEvents(
            listOf(
                ev(doomedDay, EventType.TRACK_START, "old1", mapOf("title" to "Memory", "artistId" to "ar-old")),
                ev(doomedDay + 2000, EventType.TRACK_END, "old1", mapOf("elapsedMs" to 120000)),
            ),
        )
        store.appendListen(
            ListenRecord(
                trackId = "old1",
                artist = "Past Artist",
                title = "Memory",
                sessionId = "s1",
                surface = SourceSurface.USER_QUEUE,
                startedTs = doomedDay,
                listenedMs = 120000.0,
                durationMs = 200000.0,
                completionRatio = 0.6,
                grade = ListenGrade.COMPLETED,
                energy = 0.5,
                valence = 0.5,
                wasRecommended = false,
                explorationSlot = false,
            ),
        )
    }

    /** Delegating store with injectable sabotage hooks (mirrors TS Proxy). */
    private class SabotageStore(
        private val delegate: HistoricalLedgerStore,
        var failUpsert: Boolean = false,
        var noDelete: Boolean = false,
        val ops: MutableList<String> = mutableListOf(),
    ) : HistoricalLedgerStore by delegate {
        override suspend fun upsertHistoricalDay(day: HistoricalDay) {
            ops.add("upsert:${day.dayKey}")
            if (failUpsert) throw IllegalStateException("injected: the summary table is unwritable")
            delegate.upsertHistoricalDay(day)
        }

        override suspend fun <T> setKV(key: String, value: T) {
            ops.add("setKV:$key=$value")
            delegate.setKV(key, value)
        }

        override suspend fun deleteEventsBefore(cutoffTs: Long): Int {
            ops.add("delete:$cutoffTs")
            if (noDelete) return 0
            return delegate.deleteEventsBefore(cutoffTs)
        }
    }

    /** Pre-F9 store: plain LedgerStore, no historical capabilities (L1/L4). */
    private class PreF9Store(private val delegate: LedgerStore) : LedgerStore by delegate

    // ── C8 ──────────────────────────────────────────────────────────────

    @Test
    @DisplayName("C8: upsert failure retains raw events, watermark unset, summary empty")
    fun c8UpsertFailureRetains() = runBlocking {
        val store = MemoryLedgerStore()
        seedDoomedDay(store)
        val bomb = SabotageStore(store, failUpsert = true)
        EventLedger(bomb, { now }).maybeCompact()
        assertEquals(2, store.getEvents().size)
        assertNull(store.getKV<Any?>(watermark))
        assertEquals(emptyList<HistoricalDay>(), store.getHistoricalDays())
    }

    @Test
    @DisplayName("C8: watermark is the fold's LAST write — every upsert precedes setKV")
    fun c8OrderLock() = runBlocking {
        val store = MemoryLedgerStore()
        seedDoomedDay(store)
        val recorder = SabotageStore(store)
        EventLedger(recorder, { now }).maybeCompact()
        assertTrue(recorder.ops.size >= 3, "ops=${recorder.ops}")
        val upserts = recorder.ops.filter { it.startsWith("upsert:") }
        assertEquals(1, upserts.size)
        val upsertIdx = recorder.ops.indexOf(upserts[0])
        val commitIdx = recorder.ops.indexOfFirst { it.startsWith("setKV:historical.foldedThroughTs=") }
        val deleteIdx = recorder.ops.indexOfFirst { it.startsWith("delete:") }
        assertTrue(upsertIdx >= 0 && commitIdx > upsertIdx, "ops=${recorder.ops}")
        assertTrue(deleteIdx > commitIdx, "commit must precede delete: ${recorder.ops}")
        assertEquals(1, store.getHistoricalDays().size)
        assertEquals(0, store.getEvents().size)
    }

    @Test
    @DisplayName("C8: success commits watermark = cutoff-1, then deletes raw events")
    fun c8SuccessPath() = runBlocking {
        val store = MemoryLedgerStore()
        seedDoomedDay(store)
        EventLedger(store, { now }).maybeCompact()
        val cutoff = now - Retention.RAW_EVENT_DAYS * day
        assertEquals(cutoff - 1, store.getKV<Long>(watermark))
        assertEquals(0, store.getEvents().size)
        assertEquals(1, store.getHistoricalDays().size)
        assertEquals(1, store.getHistoricalDays()[0].streams)
    }

    @Test
    @DisplayName("C8: a failed fold commits on the next compaction — events never lost in between")
    fun c8RecoveryNextCompaction() = runBlocking {
        val store = MemoryLedgerStore()
        seedDoomedDay(store)
        val flaky = SabotageStore(store, failUpsert = true)
        EventLedger(flaky, { now }).maybeCompact()
        assertEquals(2, store.getEvents().size)
        assertNull(store.getKV<Any?>(watermark))
        flaky.failUpsert = false
        EventLedger(flaky, { now + day }).maybeCompact()
        assertEquals(0, store.getEvents().size)
        assertEquals(now + day - Retention.RAW_EVENT_DAYS * day - 1, store.getKV<Long>(watermark))
        val days = store.getHistoricalDays()
        assertEquals(1, days.size)
        assertEquals(1, days[0].streams)
    }

    @Test
    @DisplayName("C8: pre-history-capability store — deletion proceeds byte-identically, nothing historical written")
    fun c8PreF9Store() = runBlocking {
        val store = MemoryLedgerStore()
        seedDoomedDay(store)
        val preF9 = PreF9Store(store)
        EventLedger(preF9, { now }).maybeCompact()
        assertEquals(0, store.getEvents().size)
        assertNull(store.getKV<Any?>(watermark))
        assertEquals(0, store.getHistoricalDays().size)
    }

    // ── C9 ──────────────────────────────────────────────────────────────

    @Test
    @DisplayName("C9: 30-second rule inclusive (30,000ms) with MAX-not-sum heartbeats")
    fun c9ThirtySecondRuleAndMax() {
        val base = localTime(2024, 5, 10, 1, 0)
        val events = listOf(
            ev(base, EventType.TRACK_START, "t1", mapOf("title" to "Song", "artistId" to "a1")),
            ev(base + 10000, EventType.TRACK_HEARTBEAT, "t1", mapOf("elapsedMs" to 30000)),
            ev(base + 20000, EventType.TRACK_HEARTBEAT, "t1", mapOf("elapsedMs" to 90000)),
            ev(base + 25000, EventType.TRACK_END, "t1", mapOf("elapsedMs" to 90000)),
            ev(base + 30000, EventType.TRACK_START, "t2", mapOf("title" to "Skip", "artistId" to "a2")),
            ev(base + 40000, EventType.TRACK_SKIP, "t2", mapOf("elapsedMs" to 5000)),
            // exact boundary: 30,000ms is a stream (inclusive)
            ev(base + 50000, EventType.TRACK_START, "t3", mapOf("title" to "Edge")),
            ev(base + 80000, EventType.TRACK_END, "t3", mapOf("elapsedMs" to 30000)),
        )
        val meta = mapOf(
            "t1" to TrackMeta(title = "Song", artist = "A"),
            "t2" to TrackMeta(title = "Skip", artist = "B"),
        )
        val folded = foldEventsIntoDays(events, emptyMap(), 5, meta)
        val d = folded[dayKeyOf(base)]!!
        assertEquals(2, d.streams) // t1 and t3 (exactly 30,000ms); t2 is 5s
        assertEquals(2.0, d.minutes, 1e-9) // 90000ms max (not 30+90+90 sum) + 30000ms boundary
        assertEquals(listOf("t1", "t3"), d.topTracks.map { it.id })
        assertEquals(HistoricalTrack("t1", "Song", "A", 1), d.topTracks[0])
        assertEquals(listOf(HistoricalArtist("A", 1), HistoricalArtist("Unknown", 1)), d.topArtists)
    }

    @Test
    @DisplayName("C9: no meta join degrades to honest 'Unknown', never fabricated; with join resolves")
    fun c9HonestUnknown() {
        val base = localTime(2024, 5, 10, 1, 0)
        val events = listOf(
            ev(base, EventType.TRACK_START, "t1", mapOf("title" to "Song", "artistId" to "a1")),
            ev(base + 1000, EventType.TRACK_END, "t1", mapOf("elapsedMs" to 60000)),
        )
        val unjoined = foldEventsIntoDays(events, emptyMap())[dayKeyOf(base)]!!
        assertEquals("Unknown", unjoined.topTracks[0].artist)
        assertEquals("Song", unjoined.topTracks[0].title)

        val joined = foldEventsIntoDays(
            events,
            emptyMap(),
            5,
            mapOf("t1" to TrackMeta(artist = "Real Artist")),
        )[dayKeyOf(base)]!!
        assertEquals("Real Artist", joined.topTracks[0].artist)
        assertEquals(listOf(HistoricalArtist("Real Artist", 1)), joined.topArtists)
    }

    @Test
    @DisplayName("C9: cross-pass merge SUMS disjoint folds of the same day and day-split merges by SUM")
    fun c9CrossPassSum() {
        val base = localTime(2024, 5, 10, 1, 0)
        val pass1 = foldEventsIntoDays(
            listOf(
                ev(base, EventType.TRACK_START, "t1", mapOf("title" to "One", "artistId" to "a1")),
                ev(base + 1000, EventType.TRACK_END, "t1", mapOf("elapsedMs" to 60000)),
            ),
            emptyMap(),
        )
        val pass2 = foldEventsIntoDays(
            listOf(
                ev(base + 7200_000, EventType.TRACK_START, "t2", mapOf("title" to "Two", "artist" to "B")),
                ev(base + 7300_000, EventType.TRACK_END, "t2", mapOf("elapsedMs" to 30000)),
            ),
            pass1,
        )
        val d = pass2[dayKeyOf(base)]!!
        assertEquals(2, d.streams)
        assertEquals(1.5, d.minutes, 1e-9)
        assertEquals(2, d.topTracks.size)
        assertEquals("t1", d.topTracks[0].id) // 60s > 30s

        // Disjoint weekly batches == single pass (exact equality).
        val start = localTime(2024, 0, 1)
        val events = fixtureEvents(start, 90)
        val meta = fixtureMeta()
        val single = foldEventsIntoDays(events, emptyMap(), 5, meta)
        var batched = emptyMap<String, HistoricalDay>()
        var prev = Long.MIN_VALUE
        for (week in 1..13) {
            val cutoff = start + week * 7 * day
            val batch = events.filter { it.ts >= prev && it.ts < cutoff }
            batched = foldEventsIntoDays(batch, batched, 5, meta)
            prev = cutoff
        }
        assertEquals(single.keys, batched.keys)
        for (k in single.keys) {
            assertEquals(single[k]!!.streams, batched[k]!!.streams, "streams $k")
            assertEquals(single[k]!!.minutes, batched[k]!!.minutes, 1e-9, "minutes $k")
            assertEquals(single[k]!!.topTracks, batched[k]!!.topTracks, "tracks $k")
            assertEquals(single[k]!!.topArtists, batched[k]!!.topArtists, "artists $k")
        }
    }

    @Test
    @DisplayName("C9: top-5 cap deterministic (strongest first, title/index tiebreak); purity preserved")
    fun c9TopFiveAndPurity() {
        val base = localTime(2024, 5, 10, 1, 0)
        val events = mutableListOf<LedgerEvent>()
        for (i in 0 until 7) {
            events.add(ev(base + i * 1000, EventType.TRACK_START, "t$i", mapOf("title" to "S$i", "artist" to "A$i")))
            events.add(ev(base + i * 1000 + 500, EventType.TRACK_END, "t$i", mapOf("elapsedMs" to (i + 1) * 30000)))
        }
        val d = foldEventsIntoDays(events, emptyMap())[dayKeyOf(base)]!!
        assertEquals(5, d.topTracks.size)
        assertEquals(listOf("t6", "t5", "t4", "t3", "t2"), d.topTracks.map { it.id })
        assertEquals(7, d.streams)

        // Equal-elapsed tiebreak: title asc before merge.
        val tie = listOf(
            ev(base, EventType.TRACK_START, "x", mapOf("title" to "Beta")),
            ev(base + 100, EventType.TRACK_END, "x", mapOf("elapsedMs" to 60000)),
            ev(base + 200, EventType.TRACK_START, "y", mapOf("title" to "Alpha")),
            ev(base + 300, EventType.TRACK_END, "y", mapOf("elapsedMs" to 60000)),
            ev(base + 400, EventType.TRACK_START, "z", mapOf("title" to "Gamma")),
            ev(base + 500, EventType.TRACK_END, "z", mapOf("elapsedMs" to 60000)),
        )
        val tied = foldEventsIntoDays(tie, emptyMap())[dayKeyOf(base)]!!
        assertEquals(listOf("y", "x", "z"), tied.topTracks.map { it.id })

        // Merge index tiebreak: existing ordering preserved on equal plays.
        val existing = mapOf(
            dayKeyOf(base) to HistoricalDay(
                dayKey = dayKeyOf(base),
                dayStartTs = dayStartOf(base),
                minutes = 2.0,
                streams = 2,
                topTracks = listOf(HistoricalTrack("b", "B", "AB", 2), HistoricalTrack("a", "A", "AA", 2)),
                topArtists = listOf(HistoricalArtist("AB", 2), HistoricalArtist("AA", 2)),
            ),
        )
        val newEv = listOf(
            ev(base + 600, EventType.TRACK_START, "c", mapOf("title" to "C")),
            ev(base + 700, EventType.TRACK_END, "c", mapOf("elapsedMs" to 30000)),
        )
        val merged = foldEventsIntoDays(newEv, existing)[dayKeyOf(base)]!!
        assertEquals(listOf("b", "a", "c"), merged.topTracks.map { it.id })
        assertEquals(2.5, merged.minutes, 1e-9)
        assertEquals(3, merged.streams)

        // Purity: input events and existing rows untouched.
        val snapshotExisting = existing[dayKeyOf(base)]!!.copy()
        val snapshotEvents = events.map { it.copy(payload = it.payload.toMap()) }
        foldEventsIntoDays(events, existing)
        assertEquals(snapshotExisting, existing[dayKeyOf(base)])
        assertEquals(snapshotEvents, events)
    }

    @Test
    @DisplayName("C9: summaries keep 3·365+1d retention, pickThisDay honest selector, storage under bars")
    fun c9RetentionSelectorStorage() = runBlocking {
        assertEquals(3 * 365 + 1, History.RETENTION_DAYS)

        // pickThisDay — most recent prior year with same month-day; cold = null.
        val today = localTime(2025, 2, 5, 1, 0)
        val rows = listOf(
            HistoricalDay("2023-03-05", localTime(2023, 2, 5), 10.0, 3, emptyList(), emptyList()),
            HistoricalDay("2024-03-05", localTime(2024, 2, 5), 20.0, 5, emptyList(), emptyList()),
            HistoricalDay("2025-03-04", localTime(2025, 2, 4), 99.0, 9, emptyList(), emptyList()),
        )
        assertEquals("2024-03-05", pickThisDay(rows, today)!!.dayKey)
        assertNull(pickThisDay(emptyList(), today))
        assertNull(
            pickThisDay(
                listOf(HistoricalDay("2025-03-05", localTime(2025, 2, 5), 1.0, 1, emptyList(), emptyList())),
                today,
            ),
        )

        // Summary retention runs in the same compaction pass.
        val store = MemoryLedgerStore()
        val old = HistoricalDay("2021-01-01", localTime(2021, 0, 1), 5.0, 1, emptyList(), emptyList())
        val fresh = HistoricalDay("2025-01-01", localTime(2025, 0, 1), 5.0, 1, emptyList(), emptyList())
        store.upsertHistoricalDay(old)
        store.upsertHistoricalDay(fresh)
        val removed = store.deleteHistoricalDaysBefore(localTime(2025, 0, 1))
        assertEquals(1, removed)
        assertEquals(listOf("2025-01-01"), store.getHistoricalDays().map { it.dayKey })

        // Compaction also prunes summaries older than 3y.
        val pruneStore = MemoryLedgerStore()
        pruneStore.upsertHistoricalDay(
            HistoricalDay("2020-01-01", localTime(2020, 0, 1), 5.0, 1, emptyList(), emptyList()),
        )
        pruneStore.upsertHistoricalDay(
            HistoricalDay(dayKeyOf(now - 10 * day), dayStartOf(now - 10 * day), 5.0, 1, emptyList(), emptyList()),
        )
        EventLedger(pruneStore, { now }).maybeCompact()
        assertEquals(1, pruneStore.getHistoricalDays().size)

        // Encoding locks.
        assertEquals(1.5, encodeMinutes(1.5))
        assertEquals(1.51, encodeMinutes(1.505))
        assertEquals(listOf(listOf<Any>("t1", "Song", "Artist", 2)), encodeTrackList(listOf(HistoricalTrack("t1", "Song", "Artist", 2))))
        assertEquals(listOf(listOf<Any>("Artist", 2)), encodeArtistList(listOf(HistoricalArtist("Artist", 2))))

        // Full day (top-5 tracks + top-5 artists) costs well under 400 bytes.
        val dayTs = localTime(2024, 5, 10)
        val dayEvents = mutableListOf<LedgerEvent>()
        for (i in 0 until 7) {
            dayEvents.add(ev(dayTs + (10 + i) * 3600_000L, EventType.TRACK_START, "trk$i", mapOf("title" to "Song $i", "artistId" to "ar${i % 5}")))
            dayEvents.add(ev(dayTs + (10 + i) * 3600_000L + 600, EventType.TRACK_END, "trk$i", mapOf("elapsedMs" to 60000 + i * 30000)))
        }
        val meta = (0 until 7).associate { i -> "trk$i" to TrackMeta("Song $i", "Artist ${i % 5}") }
        val fullDay = foldEventsIntoDays(dayEvents, emptyMap(), 5, meta).get(dayKeyOf(dayTs))!!
        assertEquals(5, fullDay.topTracks.size)
        assertEquals(5, fullDay.topArtists.size)
        val bytes = summarizeStorageBytes(listOf(fullDay))
        assertTrue(bytes in 1 until 400, "full day bytes=$bytes")

        // 400 scripted days fold under 100KB; determinism; 3-year under 250KB.
        val start = localTime(2024, 0, 1)
        val fixtureMeta = fixtureMeta()
        val events400 = fixtureEvents(start, 400)
        val table400 = foldEventsIntoDays(events400, emptyMap(), 5, fixtureMeta)
        val rows400 = table400.values.toList()
        assertTrue(rows400.size in 251..400, "rows=${rows400.size}")
        val bytes400 = summarizeStorageBytes(rows400)
        assertTrue(bytes400 < 100 * 1024, "bytes400=$bytes400")
        val again = foldEventsIntoDays(events400, emptyMap(), 5, fixtureMeta)
        assertEquals(rows400, again.values.toList())
        assertTrue(summarizeStorageBytes(foldEventsIntoDays(fixtureEvents(start, 1096), emptyMap(), 5, fixtureMeta).values.toList()) < 250 * 1024)
    }

    private fun fixtureMeta(): Map<String, TrackMeta> =
        (0 until 12).associate { t -> "trk$t" to TrackMeta("Song $t", "Artist ${t % 5}") }

    /** Deterministic realistic listener: 5 active days per week, 1–6 streams. */
    private fun fixtureEvents(start: Long, days: Int): List<LedgerEvent> {
        val events = mutableListOf<LedgerEvent>()
        for (d in 0 until days) {
            if (d % 7 >= 5) continue
            val dayTs = start + d * day
            val streams = (d % 6) + 1
            for (s in 0 until streams) {
                val tIdx = (d * 5 + s * 3) % 12
                val elapsed = 40000 + ((d * 13 + s * 7) % 110000)
                events.add(
                    ev(
                        dayTs + (9 + s) * 3600_000L,
                        EventType.TRACK_START,
                        "trk$tIdx",
                        mapOf("title" to "Song $tIdx", "artistId" to "ar${tIdx % 5}"),
                    ),
                )
                events.add(
                    ev(
                        dayTs + (9 + s) * 3600_000L + 500,
                        EventType.TRACK_END,
                        "trk$tIdx",
                        mapOf("elapsedMs" to elapsed),
                    ),
                )
            }
        }
        return events
    }
}
