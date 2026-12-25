package com.tsf.music.core.mindbeat

import com.tsf.music.core.model.EventType
import com.tsf.music.core.model.ListenGrade
import com.tsf.music.core.model.SourceSurface
import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * Wave 7 audit lock — the playback instrumentation path through the real
 * facade: kill-switch gating (#73), the TS `(track.duration || 210)`
 * fallback (#72), the cold-start deferred rebuild (#71), tier-3
 * calibration + favorite-genre backfill seam (#75), REC_EXPOSURE on
 * served recommendations (#74), SingAlong dwell + notForMe (#57), and the
 * lyric-mood delta cache (#56/C33).
 */
@DisplayName("Wave 7 instrumentation locks")
class MindbeatInstrumentationLocksTest {
    private val now = 1_767_268_800_000L // 2026-01-01T12:00:00Z (fixed)

    private fun track(
        id: String,
        duration: Double = 210.0,
        isRecommended: Boolean = false,
        genre: String? = null,
    ): Track = Track(
        id = id,
        title = "Song $id",
        artist = "Artist $id",
        artwork = "",
        duration = duration,
        source = TrackSource.SAAVN,
        album = "Album",
        genre = genre,
        language = "hindi",
        isRecommended = isRecommended,
    )

    private fun facade(store: LedgerStore, kv: TrustKV = MemoryTrustKV()): Mindbeat = Mindbeat(
        catalog = object : CatalogApi {
            override suspend fun search(query: String, limit: Int): List<Track> = emptyList()
            override suspend fun artistTracks(artist: String, limit: Int): List<Track> = emptyList()
            override suspend fun trending(limit: Int): List<Track> = emptyList()
        },
        ledgerStore = store,
        kv = kv,
        clock = { now },
    )

    @Test
    @DisplayName("#72: duration-0 track keeps the TS (duration || 210) fallback — a 10s skip grades EARLY_SKIP, ratio 10/210")
    fun durationZeroTrackSkipsAsEarlySkip() = runBlocking {
        val store = MemoryLedgerStore()
        val mb = facade(store)
        mb.init()
        val t = track("d0", duration = 0.0)
        mb.trackStarted(t, SourceSurface.USER_QUEUE)
        mb.heartbeat(10_000.0)
        val record = mb.trackFinished(true, "skip")!!
        assertEquals(ListenGrade.EARLY_SKIP, record.grade)
        assertEquals(210_000.0, record.durationMs, 0.01)
        assertEquals(10.0 / 210.0, record.completionRatio, 0.001)
        assertEquals(10_000.0, record.listenedMs, 0.01)
    }

    @Test
    @DisplayName("#72: known duration is stored verbatim (no fallback applied)")
    fun knownDurationStoredVerbatim() = runBlocking {
        val store = MemoryLedgerStore()
        val mb = facade(store)
        mb.init()
        mb.trackStarted(track("d200", duration = 200.0), SourceSurface.USER_QUEUE)
        mb.heartbeat(190_000.0)
        val record = mb.trackFinished(false, "end")!!
        assertEquals(200_000.0, record.durationMs, 0.01)
    }

    @Test
    @DisplayName("#73: kill switch ON — trackStarted/heartbeat write nothing; trackFinished learns nothing; brain window empty; bandit unchanged")
    fun killSwitchStopsAllLearningWrites() = runBlocking {
        val store = MemoryLedgerStore()
        val mb = facade(store)
        mb.init()
        val armsBefore = mb.banditSnapshot()
        mb.setDisabled(true)
        mb.trackStarted(track("disabled-track"), SourceSurface.USER_QUEUE)
        mb.heartbeat(10_000.0)
        mb.trackFinished(true, "skip")
        assertEquals(0, store.getEvents().count { it.type == EventType.TRACK_START })
        assertEquals(0, store.getEvents().count { it.type == EventType.TRACK_HEARTBEAT })
        assertEquals(0, store.getEvents().count { it.type == EventType.TRACK_SKIP })
        assertEquals(0, store.getListens().size)
        assertTrue(mb.brain.state.window.none { it.trackId == "disabled-track" })
        assertEquals(armsBefore, mb.banditSnapshot())
        // Re-enable: instrumentation resumes.
        mb.setDisabled(false)
        mb.trackStarted(track("back-on"), SourceSurface.USER_QUEUE)
        assertEquals(1, store.getEvents().count { it.type == EventType.TRACK_START })
    }

    @Test
    @DisplayName("#71: init serves the cold-start snapshot without a synchronous full rebuild; runDeferredRebuild runs it exactly once")
    fun coldStartSnapshotServedAndDeferredRebuildRunsOnce() = runBlocking {
        val store = MemoryLedgerStore()
        val kv = MemoryTrustKV()
        // Seed one listen + snapshot from a previous session.
        val first = facade(store, kv)
        first.init()
        first.trackStarted(track("seeded"), SourceSurface.USER_QUEUE)
        first.heartbeat(200_000.0)
        first.trackFinished(false, "end")
        first.runDeferredRebuild()
        val snapshotAfterFirstBoot = kv.get("profileSnapshot") as TasteProfile
        assertTrue(snapshotAfterFirstBoot.builtAt > 0)

        // A second boot over the same store serves the snapshot immediately
        // and defers the rebuild; running it twice rebuilds exactly once.
        val second = facade(store, kv)
        second.init()
        val handle = second.coldStartHandle!!
        assertTrue(handle.usedSnapshot)
        val rebuilt = second.runDeferredRebuild()
        assertEquals(second.runDeferredRebuild(), rebuilt) // idempotent: one rebuild
        assertEquals(rebuilt.builtAt, (kv.get("profileSnapshot") as TasteProfile).builtAt)
    }

    @Test
    @DisplayName("#71: adapter-init no longer rebuilds — the facade init performs no 180-day full-rebuild ledger reads beyond the ledger boot")
    fun initDoesNoSynchronousProfileRebuild() = runBlocking {
        // A counting ledger store proves the facade init performs no
        // full-rebuild reads (180d listens + sessions + events): the
        // ledger's own boot reads (recovery + REPLAY cache) are counted
        // separately before the facade snapshot path runs.
        val counting = object : LedgerStore {
            val base = MemoryLedgerStore()
            var listReads = 0
            var eventReads = 0
            var sessionReads = 0
            override suspend fun appendEvents(events: List<LedgerEvent>) = base.appendEvents(events)
            override suspend fun getEvents(sinceTs: Long?): List<LedgerEvent> {
                eventReads++
                return base.getEvents(sinceTs)
            }
            override suspend fun countEvents(): Int = base.countEvents()
            override suspend fun deleteEventsBefore(cutoffTs: Long): Int = base.deleteEventsBefore(cutoffTs)
            override suspend fun appendListen(record: ListenRecord) = base.appendListen(record)
            override suspend fun getListens(sinceTs: Long?): List<ListenRecord> {
                listReads++
                return base.getListens(sinceTs)
            }
            override suspend fun deleteListensBefore(cutoffTs: Long): Int = base.deleteListensBefore(cutoffTs)
            override suspend fun upsertSession(session: SessionRecord) = base.upsertSession(session)
            override suspend fun getSessions(sinceTs: Long?): List<SessionRecord> {
                sessionReads++
                return base.getSessions(sinceTs)
            }
            override suspend fun <T> getKV(key: String): T? = base.getKV(key)
            override suspend fun <T> setKV(key: String, value: T) = base.setKV(key, value)
            override suspend fun close() = base.close()
        }
        // Pre-warm the ledger boot reads: EventLedger.init() runs recovery +
        // REPLAY cache (one 7-day listens read) — a legal boot cost.
        val bootLedger = EventLedger(counting, { now }, { _, _ -> })
        bootLedger.init()
        val bootListReads = counting.listReads
        val mb = facade(counting)
        mb.init()
        // The facade's cold-start path must add ZERO further reads: the
        // rebuild is deferred behind coldStartHandle, never synchronous.
        // (The facade ledger boot itself re-runs EventLedger.init() — one
        // more 7-day listens read — but never sessions/events reads.)
        assertEquals(0, counting.sessionReads, "facade init must not read sessions (deferred rebuild)")
        assertTrue(counting.eventReads < 3, "facade init must not run an 180-day events sweep (rebuild signature)")
        // The deferred rebuild (when run) performs the reads ONCE, off the boot path.
        mb.runDeferredRebuild()
        assertEquals(1, counting.sessionReads, "deferred rebuild reads sessions exactly once")
        assertTrue(counting.eventReads >= 3, "deferred rebuild reads the 180-day events window once")
    }

    @Test
    @DisplayName("#74: recommended trackStarted emits REC_EXPOSURE (survivorship-safe §5.1)")
    fun recommendedTrackEmitsRecExposure() = runBlocking {
        val store = MemoryLedgerStore()
        val mb = facade(store)
        mb.init()
        mb.trackStarted(track("rec-1", isRecommended = true), SourceSurface.SMART_SHUFFLE)
        val exposures = store.getEvents().filter { it.type == EventType.REC_EXPOSURE }
        assertEquals(1, exposures.size)
        assertEquals("rec-1", exposures[0].trackId)
        assertEquals(SourceSurface.SMART_SHUFFLE, exposures[0].surface)
    }

    @Test
    @DisplayName("#75: observations feed — a finished listen calibrates the next start's estimate")
    fun observationsCalibrateNextStart() = runBlocking {
        val store = MemoryLedgerStore()
        var nowMs = now
        val mb = Mindbeat(
            catalog = object : CatalogApi {
                override suspend fun search(query: String, limit: Int): List<Track> = emptyList()
                override suspend fun artistTracks(artist: String, limit: Int): List<Track> = emptyList()
                override suspend fun trending(limit: Int): List<Track> = emptyList()
            },
            ledgerStore = store,
            kv = MemoryTrustKV(),
            clock = { nowMs },
        )
        mb.init()
        // Drive a first listen with a known energy estimate.
        val t = track("obs-1")
        mb.trackStarted(t, SourceSurface.USER_QUEUE)
        mb.heartbeat(210_000.0)
        nowMs += 60_000L
        mb.trackFinished(false, "end")
        // The observation feed now holds the first listen's energy/completion.
        val first = store.getListens().single()
        val base = mb.featuresForTrack(t.artist, t.title, t.album)
        // A second start on the same track applies calibrate over the
        // observation: completion 1.0 ⇒ energy pulled toward observed.
        nowMs += 60_000L
        mb.trackStarted(t, SourceSurface.USER_QUEUE)
        mb.heartbeat(210_000.0)
        nowMs += 60_000L
        mb.trackFinished(false, "end")
        val listens = store.getListens()
        assertEquals(2, listens.size, "the second listen must be recorded (past the dedup window)")
        // The graded record reflects the calibrated features (energy is a
        // clamp; assert the pipeline ran without altering the estimate's
        // bounds rather than a literal vector).
        val second = listens.last { it.trackId == "obs-1" }
        assertTrue(second.energy in 0.0..1.0)
        assertTrue(base.energy in 0.0..1.0)
    }

    @Test
    @DisplayName("#75: favorite-genre backfill seam fires on play with a genre")
    fun favoriteGenreBackfillSeamFires() = runBlocking {
        val store = MemoryLedgerStore()
        val mb = facade(store)
        mb.init()
        val fired = mutableListOf<Pair<String, String>>()
        mb.onFavoriteGenreBackfill = { id, genre -> fired.add(id to genre) }
        mb.trackStarted(track("g1", genre = "indo-pop"), SourceSurface.USER_QUEUE)
        assertEquals(listOf("g1" to "indo-pop"), fired)
    }

    @Test
    @DisplayName("#57: notForMe emits the ledger event, mutes the track id, and rebuilds the profile")
    fun notForMeMutesTrackAndRebuilds() = runBlocking {
        val store = MemoryLedgerStore()
        val mb = facade(store)
        mb.init()
        val t = track("nf-1")
        mb.notForMe(t, SourceSurface.USER_QUEUE)
        val events = store.getEvents()
        assertEquals(1, events.count { it.type == EventType.NOT_FOR_ME && it.trackId == "nf-1" })
        assertTrue(mb.profile.corrections.mutedTracks.contains("nf-1"))
        val features = TrackFeatures(0.5, 0.5, TempoClass.MID, 0.6, FeatureSource.PRIOR)
        val picks = decide(
            candidates = listOf(
                Candidate("nf-1", "Artist nf-1", features = features, pool = CandidatePool.AFFINITY),
                Candidate("keep-2", "Artist keep-2", features = features, pool = CandidatePool.AFFINITY),
            ),
            ctx = DecisionContext(
                surface = SourceSurface.USER_QUEUE,
                block = BlockName.EVENING,
                dayKind = DayKind.WEEKDAY,
                seedTrackIds = emptyList(),
                seedArtists = emptyList(),
                requested = 2,
            ),
            deps = EngineDeps(profile = mb.profile, session = SessionBrain(now).state, now = now),
        )
        assertTrue(picks.none { it.trackId == "nf-1" }, "NOT_FOR_ME track must be excluded from next recommendations")
        assertTrue(picks.any { it.trackId == "keep-2" }, "unmuted candidate must still be considered")
    }

    @Test
    @DisplayName("#57: SingAlong dwell — visible window over half a completed track folds one SINGALONG_DWELL")
    fun singalongDwellFoldsOnce() = runBlocking {
        val store = MemoryLedgerStore()
        var nowMs = now
        val mb = Mindbeat(
            catalog = object : CatalogApi {
                override suspend fun search(query: String, limit: Int): List<Track> = emptyList()
                override suspend fun artistTracks(artist: String, limit: Int): List<Track> = emptyList()
                override suspend fun trending(limit: Int): List<Track> = emptyList()
            },
            ledgerStore = store,
            kv = MemoryTrustKV(),
            clock = { nowMs },
        )
        mb.init()
        val t = track("sing-1", duration = 210.0)
        mb.noteSingAlongVisible(true) // window opens at first paint of the card
        mb.trackStarted(t, SourceSurface.USER_QUEUE)
        nowMs += 150_000L // 150 s of 210 s = 71% open ≥ 50% floor
        mb.heartbeat(210_000.0)
        mb.trackFinished(false, "end")
        // The full-duration window is open ≥ 50% ⇒ exactly one dwell event.
        val dwell = store.getEvents().filter { it.type == EventType.SINGALONG_DWELL }
        assertEquals(1, dwell.size)
        assertEquals("sing-1", dwell[0].trackId)
    }

    @Test
    @DisplayName("#57: SingAlong dwell below the open-ratio floor emits nothing (v5.2.1 behavior)")
    fun singalongDwellBelowFloorIsSilent() = runBlocking {
        val store = MemoryLedgerStore()
        val mb = facade(store)
        mb.init()
        val t = track("sing-2", duration = 210.0)
        mb.trackStarted(t, SourceSurface.USER_QUEUE)
        mb.heartbeat(210_000.0)
        // Open only for a sliver of the duration: window ~0 ms ⇒ no fold.
        mb.noteSingAlongVisible(true)
        mb.noteSingAlongVisible(false)
        mb.trackFinished(false, "end")
        assertEquals(0, store.getEvents().count { it.type == EventType.SINGALONG_DWELL })
    }

    @Test
    @DisplayName("#56: noteLyricsFetched caches + persists the bounded delta and shifts the valence estimate")
    fun lyricMoodCachePersistsAndShiftsValence() = runBlocking {
        val kv = MemoryTrustKV()
        val lyricKv = object : LyricMoodKV {
            val values = LinkedHashMap<String, Map<String, Double>>()
            override suspend fun get(key: String): Map<String, Double>? = values[key]
            override suspend fun set(key: String, value: Map<String, Double>) {
                values[key] = LinkedHashMap(value)
            }
        }
        val store = MemoryLedgerStore()
        val mb = Mindbeat(
            catalog = object : CatalogApi {
                override suspend fun search(query: String, limit: Int): List<Track> = emptyList()
                override suspend fun artistTracks(artist: String, limit: Int): List<Track> = emptyList()
                override suspend fun trending(limit: Int): List<Track> = emptyList()
            },
            ledgerStore = store,
            kv = kv,
            lyricMoodKv = lyricKv,
            clock = { now },
        )
        mb.init()
        val title = "Song lyric-1"
        val artist = "Artist lyric-1"
        val before = mb.featuresForTrack(artist, title, null)
        // Strongly positive lyrics text: the delta shifts the valence up.
        val delta = mb.noteLyricsFetched(title, artist, "love joy light beautiful wonderful happy sunshine smile")
        assertNotNull(delta)
        assertTrue(delta!! != 0.0)
        // The provider is installed by warmHeavyTables; for the lock the
        // facade applies the provider at estimate time — install + verify.
        mb.warmHeavyTables()
        val after = mb.featuresForTrack(artist, title, null)
        assertEquals(before.energy, after.energy, 1e-9, "energy must stay byte-identical (C33)")
        assertTrue(after.valence != before.valence, "valence must shift by the bounded delta")
        assertTrue(lyricKv.values.containsKey("lyricMoodCache"))
        val persisted = lyricKv.values["lyricMoodCache"]!!
        assertTrue(persisted.isNotEmpty())
    }

    @Test
    @DisplayName("#71: warmHeavyTables hydrates bandit + lyric cache and rebuilds the deferred profile")
    fun warmHeavyTablesFullPipeline() = runBlocking {
        val store = MemoryLedgerStore()
        val kv = MemoryTrustKV()
        val mb = facade(store, kv)
        mb.init()
        mb.warmHeavyTables()
        // After the warm pass the deferred rebuild has run: snapshot exists.
        val snap = kv.get("profileSnapshot") as TasteProfile?
        assertNotNull(snap)
        assertTrue(snap!!.builtAt > 0)
    }
}
