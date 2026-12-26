package com.tsf.music.core.mindbeat

import com.tsf.music.core.model.EventType
import com.tsf.music.core.model.ListenGrade
import com.tsf.music.core.model.SourceSurface
import com.tsf.music.core.model.Track
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * #148: cold-start/debounced profile rebuilds racing Taste reset must never
 * resurrect the wiped profile, snapshot, or ledger. A gated ledger pauses a
 * rebuild AFTER it has read pre-reset listens; reset then wipes everything;
 * the in-flight rebuild resumes and must be rejected by its stale epoch.
 */
@DisplayName("#148 profile rebuild vs reset serialization")
class MindbeatResetRaceTest {
    private val now = 1_750_000_000_000L

    private class GatedLedgerStore(private val delegate: MemoryLedgerStore) : HistoricalLedgerStore by delegate {
        @Volatile
        var armed: Boolean = false

        @Volatile
        var readStarted: CompletableDeferred<Unit> = CompletableDeferred()

        @Volatile
        var release: CompletableDeferred<Unit> = CompletableDeferred()

        fun arm() {
            readStarted = CompletableDeferred()
            release = CompletableDeferred()
            armed = true
        }

        override suspend fun getListens(sinceTs: Long?): List<ListenRecord> {
            val snapshot = delegate.getListens(sinceTs)
            if (armed) {
                readStarted.complete(Unit)
                release.await()
            }
            return snapshot
        }
    }

    private fun listen(id: String, artist: String): ListenRecord = ListenRecord(
        trackId = id,
        artist = artist,
        title = "Song $id",
        language = "hindi",
        genre = "bollywood",
        energy = 0.5,
        valence = 0.5,
        sessionId = "s-$id",
        surface = SourceSurface.USER_QUEUE,
        startedTs = now - 60_000L,
        listenedMs = 180_000.0,
        durationMs = 210_000.0,
        completionRatio = 0.9,
        grade = ListenGrade.COMPLETED,
        wasRecommended = false,
        explorationSlot = false,
    )

    private fun facade(store: LedgerStore, kv: TrustKV): Mindbeat = Mindbeat(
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
    @DisplayName("#148: reset wins over an in-flight deferred rebuild that already read pre-reset listens")
    fun resetSupersedesInFlightDeferredRebuild() = runBlocking {
        val base = MemoryLedgerStore().apply {
            appendEvents(listOf(LedgerEvent("old-event", now - 5_000L, EventType.TRACK_START, "s-old", trackId = "old-track")))
            appendListen(listen("old-track", "Arijit Singh"))
        }
        val gated = GatedLedgerStore(base)
        val kv = MemoryTrustKV()
        kv.put("profileSnapshot", emptyProfile(now - 5_000L).apply {
            sessionCount = 4
            artists["arijit singh"] = AffinityEntry(2.5, now - 10_000L, 7, AffinitySource.HEART)
        })
        val mb = facade(gated, kv)
        mb.init()
        gated.arm()

        val job = launch(Dispatchers.Default) { mb.runDeferredRebuild() }
        withTimeout(5_000) { gated.readStarted.await() }
        mb.resetProfile()
        gated.release.complete(Unit)
        withTimeout(5_000) { job.join() }

        assertTrue(mb.profile.artists.isEmpty(), "stale rebuild resurrected artists: ${mb.profile.artists.keys}")
        assertEquals(0, mb.profile.sessionCount)
        val snapshot = kv.get("profileSnapshot") as TasteProfile
        assertTrue(snapshot.artists.isEmpty(), "stale snapshot resurrected artists")
        assertEquals(0, snapshot.sessionCount)
        assertTrue(base.getListens().isEmpty())
        assertTrue(base.getEvents().none { it.id == "old-event" })
        assertTrue(kv.get("corrections") == Corrections())
    }

    @Test
    @DisplayName("#148: shutdown cancels and settles an in-flight debounced rebuild before DB close")
    fun shutdownCancelsAndSettlesDebouncedRebuild() = runBlocking {
        val base = MemoryLedgerStore().apply { appendListen(listen("old-track", "Pritam")) }
        val gated = GatedLedgerStore(base)
        val kv = MemoryTrustKV()
        val mb = facade(gated, kv)
        mb.init()
        val before = mb.profile

        gated.arm()
        mb.scheduleRebuild()
        withTimeout(5_000) { gated.readStarted.await() }
        withTimeout(5_000) { mb.shutdown() }
        gated.release.complete(Unit)

        assertEquals(before, mb.profile)
        assertTrue(mb.profile.artists.isEmpty())
    }
}
