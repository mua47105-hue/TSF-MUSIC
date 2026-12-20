package com.tsf.music.core.mindbeat

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * SESSION MEMORY (MAGNUM OPUS · F15) — exact port of
 * `src/ai/sessionMemory.ts`. Snapshots are factual user data (kill
 * switch never gates them); FIFO cap 3, minimum 3 tracks, seed spine
 * capped at 25, resume mix keeps fresh rows at or below 30% of the
 * ACTUAL mix (using the `floor(seeds × 3/7)` short-spine bound).
 */

data class SessionSnapshot(
    val id: String,
    val vibeLabel: String,
    val seedTrackIds: List<String>,
    val startedAt: Long,
    val endedAt: Long,
)

interface SessionSnapshotsStore {
    suspend fun put(snapshot: SessionSnapshot)
    suspend fun all(): List<SessionSnapshot>
    suspend fun del(id: String)
}

class MemorySessionSnapshotsStore : SessionSnapshotsStore {
    private val lock = Mutex()
    private val rows = LinkedHashMap<String, SessionSnapshot>()

    override suspend fun put(snapshot: SessionSnapshot) = lock.withLock {
        rows[snapshot.id] = snapshot
    }

    override suspend fun all(): List<SessionSnapshot> = lock.withLock { rows.values.toList() }

    override suspend fun del(id: String) = lock.withLock {
        rows.remove(id)
        Unit
    }
}

/** A session qualifies when it carried at least minTracks tracks. */
fun shouldSnapshot(trackCount: Int): Boolean = trackCount >= SessionMemory.MIN_TRACKS

/** FIFO eviction: ids to delete so at most `max` snapshots remain. */
fun evictFIFO(
    all: List<SessionSnapshot>,
    max: Int = SessionMemory.MAX_SNAPSHOTS,
): List<String> {
    val ordered = all.sortedBy { it.endedAt }
    val drop = maxOf(0, ordered.size - max)
    return ordered.take(drop).map { it.id }
}

interface SessionSnapshotsService {
    suspend fun save(snapshot: SessionSnapshot): SessionSnapshot
    suspend fun list(): List<SessionSnapshot>
    suspend fun get(id: String): SessionSnapshot?
    suspend fun remove(id: String): Boolean
    suspend fun count(): Int
}

fun createSessionSnapshots(store: SessionSnapshotsStore): SessionSnapshotsService =
    object : SessionSnapshotsService {
        override suspend fun save(snapshot: SessionSnapshot): SessionSnapshot {
            val normalized = snapshot.copy(
                seedTrackIds = snapshot.seedTrackIds.take(SessionMemory.MAX_SEED_TRACKS),
            )
            store.put(normalized)
            for (id in evictFIFO(store.all())) store.del(id)
            return normalized
        }

        override suspend fun list(): List<SessionSnapshot> =
            store.all().sortedByDescending { it.endedAt }

        override suspend fun get(id: String): SessionSnapshot? =
            store.all().firstOrNull { it.id == id }

        override suspend fun remove(id: String): Boolean {
            val had = store.all().any { it.id == id }
            store.del(id)
            return had
        }

        override suspend fun count(): Int = store.all().size
    }

data class ResumeMix<T>(val mix: List<T>, val freshUsed: Int)

/**
 * mixResumeSession (PURE): seeds first (order preserved, deduped), fresh
 * after, with a three-way cap on fresh rows (share of target, room left,
 * and the spine's own share bound).
 */
fun <T> mixResumeSession(
    seeds: List<T>,
    freshCandidates: List<T>,
    idOf: (T) -> String,
    targetCount: Int = SessionMemory.RESUME_COUNT,
): ResumeMix<T> {
    val seen = HashSet<String>()
    val uniqueSeeds = seeds.filter { seen.add(idOf(it)) }
    val maxFresh = minOf(
        floor(max(0, targetCount) * SessionMemory.FRESH_SHARE).toInt(),
        max(0, targetCount - uniqueSeeds.size),
        floor(uniqueSeeds.size * (SessionMemory.FRESH_SHARE / (1.0 - SessionMemory.FRESH_SHARE))).toInt(),
    )
    val fresh = mutableListOf<T>()
    for (t in freshCandidates) {
        if (fresh.size >= maxFresh) break
        val id = idOf(t)
        if (!seen.add(id)) continue
        fresh.add(t)
    }
    return ResumeMix(
        mix = (uniqueSeeds + fresh).take(targetCount),
        freshUsed = fresh.size,
    )
}
