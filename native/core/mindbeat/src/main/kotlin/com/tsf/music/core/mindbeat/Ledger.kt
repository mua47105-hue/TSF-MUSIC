package com.tsf.music.core.mindbeat

import kotlinx.coroutines.CancellationException

import com.tsf.music.core.model.EventType
import com.tsf.music.core.model.ListenGrade
import com.tsf.music.core.model.ReasonCode
import com.tsf.music.core.model.SourceSurface
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.ceil
import kotlin.math.min

/**
 * L1 — THE EVENT LEDGER (§5, "Signal Telescope"), ported from
 * `src/ai/core/ledger.ts`.
 *
 * Every meaningful interaction becomes graded evidence:
 *   • append-only raw events (90-day retention, bounded ≤20k by compaction)
 *   • ListenRecords — graded outcomes (skip taxonomy §5.2)
 *   • session records (30-min gap rule, §5.3)
 *   • crash-safe: 10s heartbeats let the next boot reconstruct a partial
 *     listen ("killing the app mid-track loses zero evidence" — §5.5).
 *
 * Write protocol (§5.4): a serialized write chain; heartbeats accumulate
 * in memory and flush every HEARTBEAT_SECONDS so the amortized write cost
 * stays ≪10 ms.
 */

private const val DAY_MS: Long = 86_400_000L
internal const val HISTORICAL_WATERMARK: String = "historical.foldedThroughTs"

/** Global monotonic counter (module-level in TS). Zero-padded base-36. */
private val eventIdCounter = AtomicLong(0L)

/**
 * Monotonic under STRING comparison (store tiebreaks sort by id text):
 * the counter is zero-padded base-36, so "…-000z" < "…-0010" always.
 * 36^4 = 1.68M same-ms events before degradation (cap is 20k total).
 * LOCKED by tests/ai/search_rank.test.ts R-LOCK-1.
 */
internal fun formatEventId(ts: Long, counter: Long): String =
    "${ts.toString(36)}-${counter.toString(36).padStart(4, '0')}"

internal fun nextEventId(ts: Long): String = formatEventId(ts, eventIdCounter.incrementAndGet())

/** Reset for deterministic unit tests of id formatting only. */
internal fun resetEventIdCounterForTest() {
    eventIdCounter.set(0L)
}

data class TrackBrief(
    val id: String,
    val artist: String,
    val artistId: String? = null,
)

data class QueryCorrection(val from: String, val to: String)

private data class CurrentListen(
    val meta: TrackStartMeta,
    val startTs: Long,
    var surface: SourceSurface,
    var listenedMs: Double = 0.0,
    var lastFlushMs: Double = 0.0,
    var pendingSkip: Boolean = false,
)

class EventLedger(
    private val store: LedgerStore,
    private val now: () -> Long = { System.currentTimeMillis() },
    /** Best-effort failure observer — never swallows errors silently. */
    private val onFailure: (String, Throwable) -> Unit = { _, _ -> },
) {
    private val writeMutex = Mutex()

    private var sessionId: String = ""
    private var sessionStartTs: Long = 0L
    private var sessionTrackCount: Int = 0
    private var sessionListenMs: Double = 0.0
    private var lastActivityTs: Long = 0L
    private var lastCompactionDay: String = ""

    /** Single-owner instrumentation state: last started track + ts. */
    private var lastStartedId: String = ""
    private var lastStartedTs: Long = 0L

    /** trackId → ts of recent COMPLETED listens (cheap REPLAY checks). */
    private val recentCompletions = LinkedHashMap<String, Long>()
    private val recoveredStartIds = mutableSetOf<String>()

    /** The in-flight listen (TRACK_START … finalize). */
    private var current: CurrentListen? = null

    private var eventsSinceStart: Int = 0

    // ── Boot ───────────────────────────────────────────────────────────

    /** Open-time recovery + compaction (first open of day). Idempotent. */
    suspend fun init() {
        recoverPartialListen()
        maybeCompact()
        // Hydrate the REPLAY cache from recent completions (cross-boot replays).
        try {
            val recent = store.getListens(
                now() - SkipThresholds.REPLAY_WINDOW_DAYS * DAY_MS,
            )
            for (l in recent) {
                if (l.grade == ListenGrade.COMPLETED || l.grade == ListenGrade.REPLAY) {
                    recentCompletions[l.trackId] = l.startedTs
                }
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            onFailure("ledger.init.replayCache", t) // cache is an optimization
        }
    }

    /**
     * Crash recovery (§5.5): find the last TRACK_START whose track never got
     * a TRACK_SKIP/TRACK_END, rebuild the partial listen from heartbeats.
     */
    private suspend fun recoverPartialListen() {
        try {
            val events = store.getEvents()
            val lastStartIdx = findLastUnclosedStart(events) ?: return
            val start = events[lastStartIdx]
            // Idempotence: recovery must append the partial listen EXACTLY ONCE.
            // Closing the start with a synthetic TRACK_END means the next boot's
            // findLastUnclosedStart skips it.
            if (recoveredStartIds.contains(start.id)) return
            recoveredStartIds.add(start.id)
            val meta = start.payload
            var listenedMs = 0.0
            for (i in lastStartIdx + 1 until events.size) {
                val e = events[i]
                if (e.type == EventType.TRACK_HEARTBEAT && e.trackId == start.trackId) {
                    listenedMs = payloadDouble(e.payload["elapsedMs"], 0.0)
                }
                if (e.type == EventType.TRACK_START) break // a new track started — the old one is done
            }
            val durationRaw = payloadDouble(meta["durationMs"], 0.0)
            val durationMs = if (durationRaw != 0.0) durationRaw else 1.0
            if (listenedMs <= 0.0) {
                // Still close the start (no listen worth recording <10s).
                store.appendEvents(listOf(syntheticClose(start)))
                return
            }
            val ratio = min(1.0, listenedMs / durationMs)
            val record = ListenRecord(
                trackId = start.trackId ?: "",
                artistId = meta["artistId"] as? String,
                artist = (meta["artist"] as? String) ?: "Unknown",
                title = meta["title"] as? String,
                language = meta["language"] as? String,
                genre = meta["genre"] as? String,
                year = (meta["year"] as? Number)?.toInt(),
                energy = payloadDouble(meta["energy"], 0.5),
                valence = payloadDouble(meta["valence"], 0.5),
                sessionId = start.sessionId,
                surface = start.surface ?: SourceSurface.USER_QUEUE,
                startedTs = start.ts,
                listenedMs = listenedMs,
                durationMs = durationMs,
                completionRatio = ratio,
                grade = gradeFor(false, listenedMs, durationMs, ratio),
                skipBucket = skipBucketOf(ratio),
                wasRecommended = payloadBool(meta["wasRecommended"]),
                reasonCode = payloadReasonCode(meta["reasonCode"]),
                explorationSlot = payloadBool(meta["explorationSlot"]),
            )
            store.appendListen(record)
            // Close the reconstructed start so the next boot never re-appends it.
            store.appendEvents(listOf(syntheticClose(start)))
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            onFailure("ledger.recoverPartialListen", t) // recovery is best-effort — never block boot
        }
    }

    /** A closing event for crash-recovered TRACK_STARTs (idempotence). */
    private fun syntheticClose(start: LedgerEvent): LedgerEvent = LedgerEvent(
        id = "${start.id}-rc",
        ts = start.ts + 1,
        type = EventType.TRACK_END,
        sessionId = start.sessionId,
        trackId = start.trackId,
        payload = mapOf("recovered" to true),
    )

    /**
     * First-open-of-day compaction + hard cap (§5.4).
     *
     * FIX-A1: the fold GATES the deletion. A failed fold RETAINS the raw
     * events and the next compaction retries.
     */
    suspend fun maybeCompact() {
        val today = dayKeyOf(now())
        if (today == lastCompactionDay) return
        lastCompactionDay = today
        try {
            val now = now()
            val cutoff = now - Retention.RAW_EVENT_DAYS * DAY_MS
            if (foldDoomedEventsIntoHistory(cutoff)) {
                store.deleteEventsBefore(cutoff)
            }
            val count = store.countEvents()
            if (count > Retention.MAX_RAW_EVENTS) {
                // Hard cap: keep the newest (max - compactBatch) events.
                val events = store.getEvents()
                val keepIdx = maxOf(0, events.size - (Retention.MAX_RAW_EVENTS - Retention.COMPACT_BATCH))
                val keepFrom = events.getOrNull(keepIdx)
                if (keepFrom != null && foldDoomedEventsIntoHistory(keepFrom.ts)) {
                    store.deleteEventsBefore(keepFrom.ts)
                }
            }
            // L3 — the summary's own retention, same pass.
            if (store is HistoricalLedgerStore) {
                try {
                    store.deleteHistoricalDaysBefore(now - History.RETENTION_DAYS * DAY_MS)
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    onFailure("ledger.historyRetention", t)
                }
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            onFailure("ledger.maybeCompact", t) // compaction failures are non-fatal
        }
    }

    /**
     * F9 — fold the events about to be deleted (ts < cutoffTs) into the
     * historical summary. Returns TRUE when the caller may delete the raw
     * events (nothing to fold, or EVERY summary row persisted AND the
     * watermark committed); FALSE when the fold failed.
     *
     * THE ATOMICITY LAW (FIX-A1): the watermark is the LAST write of the
     * fold. Only after every summary row is durable does the watermark
     * move. A crash AFTER commit but BEFORE delete leaves folded events
     * fenced off by the watermark (never double-counted).
     */
    private suspend fun foldDoomedEventsIntoHistory(cutoffTs: Long): Boolean {
        val hstore = store as? HistoricalLedgerStore ?: return true // pre-F9 store: deletion proceeds as before
        try {
            val prevWatermark = (hstore.getKV<Any?>(HISTORICAL_WATERMARK) as? Number)?.toLong() ?: 0L
            val doomed = hstore.getEvents().filter { it.ts < cutoffTs && it.ts > prevWatermark }
            if (doomed.isEmpty()) return true // nothing to fold — deletion may proceed
            val newWatermark = maxOf(prevWatermark, cutoffTs - 1)
            val meta = LinkedHashMap<String, TrackMeta>()
            try {
                val listens = hstore.getListens(doomed[0].ts)
                for (l in listens) {
                    if (l.trackId.isEmpty()) continue
                    val cur = meta.getOrPut(l.trackId) { TrackMeta() }
                    if (cur.artist.isNullOrEmpty() && l.artist.isNotEmpty()) cur.artist = l.artist
                    if (cur.title.isNullOrEmpty() && !l.title.isNullOrEmpty()) cur.title = l.title
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                // a listen-join failure degrades to the honest Unknown, never blocks
                onFailure("ledger.fold.listenJoin", t)
            }
            val existingRows = hstore.getHistoricalDays()
            val existingByDay = LinkedHashMap<String, HistoricalDay>()
            val firstDay = dayStartOf(doomed[0].ts)
            val lastDay = dayStartOf(doomed[doomed.size - 1].ts)
            for (row in existingRows) {
                // only merge rows whose day could overlap the doomed window
                if (row.dayStartTs >= firstDay && row.dayStartTs <= lastDay) {
                    existingByDay[row.dayKey] = row
                }
            }
            val folded = foldEventsIntoDays(doomed, existingByDay, History.TOP_N, meta)
            // FIX-A1: EVERY summary row for this fold must persist BEFORE the
            // watermark moves. A failed upsert is counted, never swallowed.
            var upsertFailures = 0
            for (day in folded.values) {
                if (existingByDay.containsKey(day.dayKey) || day.streams > 0) {
                    try {
                        hstore.upsertHistoricalDay(day)
                    } catch (t: Throwable) {
                        if (t is CancellationException) throw t
                        upsertFailures += 1
                        onFailure("ledger.fold.upsert", t)
                    }
                }
            }
            if (upsertFailures > 0) return false // raw events retained, watermark unchanged
            // THE COMMIT — the watermark is the fold's LAST write.
            hstore.setKV(HISTORICAL_WATERMARK, newWatermark)
            return true
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            onFailure("ledger.fold", t)
            return false // any fold-setup failure retains the raw events too
        }
    }

    // ── Sessions (§5.3) ─────────────────────────────────────────────────

    /** App became active. Starts a session after a ≥30 min gap. */
    suspend fun onAppActive(): String {
        val now = now()
        val gapMin = (now - lastActivityTs) / 60000.0
        if (sessionId.isEmpty() || gapMin >= SessionConfig.GAP_MINUTES || lastActivityTs == 0L) {
            if (sessionId.isNotEmpty()) closeSession(now)
            sessionId = "s-${nextEventId(now)}"
            sessionStartTs = now
            sessionTrackCount = 0
            sessionListenMs = 0.0
            emit(EventType.SESSION_START, emptyMap())
        }
        lastActivityTs = now
        return sessionId
    }

    /**
     * App backgrounded: checkpoint the session (app-kill durability) but do
     * NOT finalize the in-flight listen — music typically keeps playing in
     * the background and the service keeps sending heartbeats.
     */
    suspend fun onAppBackground() {
        lastActivityTs = now()
        emit(
            EventType.APP_BACKGROUND,
            mapOf("sessionDurationMs" to (now() - sessionStartTs)),
        )
        if (sessionId.isNotEmpty()) {
            val inFlightMs = current?.listenedMs ?: 0.0
            store.upsertSession(
                SessionRecord(
                    id = sessionId,
                    startTs = sessionStartTs,
                    daypart = blockOf(sessionStartTs),
                    dayKind = dayKindOf(sessionStartTs),
                    trackCount = sessionTrackCount,
                    totalListenMs = sessionListenMs + inFlightMs,
                ),
            )
        }
    }

    private suspend fun closeSession(endTs: Long) {
        if (sessionId.isEmpty()) return
        val record = SessionRecord(
            id = sessionId,
            startTs = sessionStartTs,
            endTs = endTs,
            daypart = blockOf(sessionStartTs),
            dayKind = dayKindOf(sessionStartTs),
            trackCount = sessionTrackCount,
            totalListenMs = sessionListenMs,
        )
        store.upsertSession(record)
        sessionId = ""
    }

    // ── Track lifecycle ─────────────────────────────────────────────────

    suspend fun trackStarted(meta: TrackStartMeta, surface: SourceSurface) {
        // SINGLE-OWNER GUARD: two instrumenters (UI effect + background service
        // tick) may both report the same transition. Re-starting the identical
        // in-flight track is a no-op — never a phantom finalize+restart.
        val cur = current
        if (cur != null && cur.meta.trackId == meta.trackId && cur.listenedMs < 15000.0) {
            cur.surface = surface
            return
        }
        if (lastStartedId == meta.trackId && current == null && now() - lastStartedTs < 2000L) {
            return // duplicate start event for an already-finalized track
        }
        // A new TRACK_START implicitly finalizes any in-flight listen as a skip
        // (the user jumped away) unless it was already finalized.
        if (current != null) finalizeTrack(true, "jump")
        val now = now()
        lastStartedId = meta.trackId
        lastStartedTs = now
        current = CurrentListen(meta = meta, startTs = now, surface = surface)
        sessionTrackCount += 1
        lastActivityTs = now
        if (sessionId.isNotEmpty()) {
            emit(
                EventType.TRACK_START,
                mapOf(
                    "artistId" to meta.artistId,
                    "durationMs" to meta.durationMs,
                    "energy" to meta.energy,
                    "valence" to meta.valence,
                    "language" to meta.language,
                    "genre" to meta.genre,
                    "title" to meta.title,
                    "wasRecommended" to meta.wasRecommended,
                    "reasonCode" to meta.reasonCode?.wire,
                    "explorationSlot" to (meta.explorationSlot ?: false),
                    "queuePosition" to sessionTrackCount,
                ),
                trackId = meta.trackId,
                artistId = meta.artistId,
                surface = surface,
            )
        }
    }

    /**
     * Progress tick (1 s). Accumulates listened time; flushes a heartbeat
     * event every HEARTBEAT_SECONDS of accumulated listen.
     */
    suspend fun heartbeat(elapsedMs: Double) {
        val cur = current ?: return
        val cap = if (cur.meta.durationMs != 0.0) cur.meta.durationMs else elapsedMs
        cur.listenedMs = maxOf(cur.listenedMs, min(elapsedMs, cap))
        val sinceFlush = cur.listenedMs - cur.lastFlushMs
        if (sinceFlush >= HEARTBEAT_SECONDS * 1000) {
            cur.lastFlushMs = cur.listenedMs
            emit(
                EventType.TRACK_HEARTBEAT,
                mapOf("elapsedMs" to cur.listenedMs),
                trackId = cur.meta.trackId,
            )
        }
        lastActivityTs = now()
    }

    /** User scrubbed. Backward seeks are replay-evidence (§5.1). */
    suspend fun seek(fromMs: Double, toMs: Double) {
        val cur = current ?: return
        emit(
            EventType.TRACK_SEEK,
            mapOf("fromMs" to fromMs, "toMs" to toMs),
            trackId = cur.meta.trackId,
        )
    }

    /** Mark the in-flight listen as user-initiated-skip (pressed Next). */
    fun markPendingSkip() {
        current?.pendingSkip = true
    }

    /**
     * Grade + persist the in-flight listen (§5.2). Called on skip, natural
     * end, track jump, or session close. Idempotent per track. Returns the
     * persisted record (or null) so callers can feed the SessionBrain.
     */
    suspend fun finalizeTrack(
        userInitiated: Boolean,
        cause: String = "end",
    ): ListenRecord? {
        val cur = current ?: return null
        current = null
        // A marked pending skip (RemoteNext / next button) always grades as
        // user-initiated even when the caller's flag is stale.
        val skipped = userInitiated || cur.pendingSkip || cause == "jump"
        val now = now()
        val durationMs = if (cur.meta.durationMs != 0.0) cur.meta.durationMs else maxOf(cur.listenedMs, 1.0)
        val ratio = min(1.0, cur.listenedMs / durationMs)
        var grade = gradeFor(skipped, cur.listenedMs, durationMs, ratio)

        // REPLAY: completed/late + same track finalized COMPLETED again within 7d.
        if (grade == ListenGrade.COMPLETED) {
            val priorTs = recentCompletions[cur.meta.trackId]
            if (priorTs != null && now - priorTs <= SkipThresholds.REPLAY_WINDOW_DAYS * DAY_MS) {
                grade = ListenGrade.REPLAY
            }
        }

        val record = ListenRecord(
            trackId = cur.meta.trackId,
            artistId = cur.meta.artistId,
            artist = cur.meta.artist,
            title = cur.meta.title,
            language = cur.meta.language,
            genre = cur.meta.genre,
            year = cur.meta.year,
            energy = cur.meta.energy,
            valence = cur.meta.valence,
            sessionId = sessionId,
            surface = cur.surface,
            startedTs = cur.startTs,
            listenedMs = cur.listenedMs,
            durationMs = durationMs,
            completionRatio = ratio,
            grade = grade,
            skipBucket = skipBucketOf(ratio),
            wasRecommended = cur.meta.wasRecommended,
            reasonCode = cur.meta.reasonCode,
            explorationSlot = cur.meta.explorationSlot ?: false,
        )
        sessionListenMs += cur.listenedMs

        store.appendListen(record)
        // Remember recent completions in-memory for cheap REPLAY detection.
        if (grade == ListenGrade.COMPLETED || grade == ListenGrade.REPLAY) {
            recentCompletions[record.trackId] = now
            if (recentCompletions.size > 400) {
                val oldest = recentCompletions.entries.sortedBy { it.value }.take(100)
                for ((k, _) in oldest) recentCompletions.remove(k)
            }
        }
        emit(
            if (skipped) EventType.TRACK_SKIP else EventType.TRACK_END,
            mapOf(
                "elapsedMs" to cur.listenedMs,
                "completionRatio" to ratio,
                "grade" to grade.wire,
                "cause" to cause,
            ),
            trackId = cur.meta.trackId,
        )
        return record
    }

    // ── Discrete signals ────────────────────────────────────────────────

    suspend fun liked(track: TrackBrief, surface: SourceSurface) {
        emit(
            EventType.TRACK_LIKE,
            mapOf("artist" to track.artist),
            trackId = track.id,
            artistId = track.artistId,
            surface = surface,
        )
    }

    suspend fun unliked(track: TrackBrief) {
        emit(EventType.TRACK_UNLIKE, mapOf("artist" to track.artist), trackId = track.id)
    }

    suspend fun downloaded(track: TrackBrief) {
        emit(EventType.TRACK_DOWNLOAD, mapOf("artist" to track.artist), trackId = track.id)
    }

    /**
     * BAR 7 — the SingAlong dwell signal: the synced-lyrics view was open
     * ≥ SINGALONG_DWELL.minOpenRatio of a COMPLETED track. Evidence of
     * ATTENTION, never a second listen.
     */
    suspend fun singalongDwell(track: TrackBrief, openRatio: Double, surface: SourceSurface? = null) {
        emit(
            EventType.SINGALONG_DWELL,
            mapOf("artist" to track.artist, "openRatio" to openRatio),
            trackId = track.id,
            surface = surface,
        )
    }

    suspend fun queueAdded(track: TrackBrief, targetSurface: SourceSurface) {
        emit(
            EventType.QUEUE_ADD_MANUAL,
            mapOf("targetSurface" to targetSurface.wire, "artist" to track.artist),
            trackId = track.id,
        )
    }

    suspend fun queueRemoved(trackId: String, wasRecommended: Boolean) {
        emit(EventType.QUEUE_REMOVE, mapOf("wasRecommended" to wasRecommended), trackId = trackId)
    }

    /** A recommended track entered the visible queue (survivorship-safe metrics). */
    suspend fun recExposed(trackId: String, surface: SourceSurface, rankInPool: Int, exploration: Boolean) {
        emit(
            EventType.REC_EXPOSURE,
            mapOf("rankInPool" to rankInPool, "exploration" to exploration),
            trackId = trackId,
            surface = surface,
        )
    }

    suspend fun searchQueried(query: String, resultCount: Int) {
        emit(EventType.SEARCH_QUERY, mapOf("query" to query, "resultCount" to resultCount))
    }

    /** SEARCH V2 (§5.6): correlated query event — joins to SEARCH_CLICK. */
    suspend fun searchQueriedV2(
        query: String,
        normalized: String,
        resultCount: Int,
        planKind: String,
        probes: List<String>,
        latencyMs: Double,
        corrections: List<QueryCorrection>,
        correlationId: String,
    ) {
        emit(
            EventType.SEARCH_QUERY,
            mapOf(
                "query" to query,
                "normalized" to normalized,
                "resultCount" to resultCount,
                "planKind" to planKind,
                "probes" to probes,
                "latencyMs" to latencyMs,
                "corrections" to corrections.map { mapOf("from" to it.from, "to" to it.to) },
                "correlationId" to correlationId,
                "v" to 2,
            ),
        )
    }

    suspend fun searchClicked(trackId: String, rankInResults: Int) {
        emit(EventType.SEARCH_CLICK, mapOf("rankInResults" to rankInResults), trackId = trackId)
    }

    /** SEARCH V2 (§5.6): correlated click — the learning join key. */
    suspend fun searchClickedV2(
        trackId: String,
        rankInResults: Int,
        query: String,
        normalizedQuery: String,
        correlationId: String,
        lyricVerified: Boolean = false,
    ) {
        emit(
            EventType.SEARCH_CLICK,
            mapOf(
                "v" to 2,
                "rankInResults" to rankInResults,
                "query" to query,
                "normalizedQuery" to normalizedQuery,
                "correlationId" to correlationId,
                "lyricVerified" to lyricVerified,
            ),
            trackId = trackId,
        )
    }

    suspend fun aiPlaylistSaved(playlistId: String, promptHash: String) {
        emit(EventType.PLAYLIST_SAVE_AI, mapOf("promptHash" to promptHash), trackId = playlistId)
    }

    suspend fun aiRegenerated(promptHash: String, variantIndex: Int) {
        emit(EventType.AI_REGENERATE, mapOf("promptHash" to promptHash, "variantIndex" to variantIndex))
    }

    suspend fun notForMe(trackId: String, surface: SourceSurface, reasonCode: String? = null) {
        emit(EventType.NOT_FOR_ME, mapOf("surface" to surface.wire, "reasonCode" to reasonCode), trackId = trackId)
    }

    suspend fun stationEnded(tracksServed: Int, avgListenRatio: Double) {
        emit(
            EventType.STATION_ENDED,
            mapOf("tracksServed" to tracksServed, "avgListenRatio" to avgListenRatio),
        )
    }

    // ── Read paths ──────────────────────────────────────────────────────

    suspend fun getListens(days: Int = 180): List<ListenRecord> =
        store.getListens(now() - days * DAY_MS)

    suspend fun getSessions(days: Int = 180): List<SessionRecord> =
        store.getSessions(now() - days * DAY_MS)

    suspend fun getEventsSince(sinceTs: Long): List<LedgerEvent> = store.getEvents(sinceTs)

    val activeSessionId: String get() = sessionId

    val inFlightTrackId: String? get() = current?.meta?.trackId

    val storeHandle: LedgerStore get() = store

    // ── Write chain ─────────────────────────────────────────────────────

    private suspend fun emit(
        type: EventType,
        payload: Map<String, Any?>,
        trackId: String? = null,
        artistId: String? = null,
        surface: SourceSurface? = null,
    ) {
        writeMutex.withLock {
            val ts = now()
            val event = LedgerEvent(
                id = nextEventId(ts),
                ts = ts,
                type = type,
                sessionId = sessionId.ifEmpty { "boot" },
                trackId = trackId,
                artistId = artistId,
                surface = surface,
                payload = payload,
            )
            eventsSinceStart += 1
            store.appendEvents(listOf(event))
        }
    }
}

// ── Grading helpers (pure — unit-tested) ────────────────────────────────

fun gradeFor(
    @Suppress("UNUSED_PARAMETER") userInitiated: Boolean,
    listenedMs: Double,
    @Suppress("UNUSED_PARAMETER") durationMs: Double,
    ratio: Double,
): ListenGrade {
    if (ratio >= SkipThresholds.COMPLETED_RATIO) return ListenGrade.COMPLETED
    val seconds = listenedMs / 1000.0
    if (seconds < SkipThresholds.INSTANT_SECONDS) return ListenGrade.INSTANT_REJECT
    if (seconds < SkipThresholds.EARLY_SECONDS) return ListenGrade.EARLY_SKIP
    if (ratio < SkipThresholds.LATE_RATIO) return ListenGrade.MID_SKIP
    return ListenGrade.LATE_SKIP
}

/** Decile 1..10 where the listen stopped (skip-position histogram §5.2). */
fun skipBucketOf(ratio: Double): Int =
    maxOf(1, minOf(10, ceil(ratio * 10.0).toInt()))

/** Index of the last TRACK_START that never got a closing event. */
internal fun findLastUnclosedStart(events: List<LedgerEvent>): Int? {
    var lastStart: Int? = null
    for (i in events.indices) {
        val e = events[i]
        if (e.type == EventType.TRACK_START) {
            lastStart = i
        } else if ((e.type == EventType.TRACK_SKIP || e.type == EventType.TRACK_END) && lastStart != null) {
            val closedId = events[lastStart].trackId
            if (closedId == e.trackId) lastStart = null
        }
    }
    return lastStart
}

// ── Payload coercion helpers (recovery path) ────────────────────────────

private fun payloadDouble(v: Any?, default: Double): Double = when (v) {
    null -> default
    is Number -> v.toDouble()
    is String -> v.toDoubleOrNull() ?: default
    is Boolean -> if (v) 1.0 else 0.0
    else -> default
}

private fun payloadBool(v: Any?): Boolean = when (v) {
    null -> false
    is Boolean -> v
    is Number -> v.toDouble() != 0.0
    is String -> v.isNotEmpty()
    else -> true
}

private fun payloadReasonCode(v: Any?): ReasonCode? = when (v) {
    is ReasonCode -> v
    is String -> ReasonCode.entries.firstOrNull { it.wire == v }
    else -> null
}
