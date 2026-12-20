package com.tsf.music.core.mindbeat

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * In-memory LedgerStore — parity with `src/ai/core/storeMemory.ts`
 * (replay tests + web harness). Deterministic ordering identical to TS.
 */
class MemoryLedgerStore : HistoricalLedgerStore {
    private val lock = Mutex()
    private val events = mutableListOf<LedgerEvent>()
    private val listens = mutableListOf<ListenRecord>()
    private val sessions = LinkedHashMap<String, SessionRecord>()
    private val kv = LinkedHashMap<String, Any?>()
    private val historical = LinkedHashMap<String, HistoricalDay>()

    override suspend fun appendEvents(events: List<LedgerEvent>) = lock.withLock {
        this.events.addAll(events)
        this.events.sortWith(compareBy<LedgerEvent>({ it.ts }, { it.id }))
    }

    override suspend fun getEvents(sinceTs: Long?): List<LedgerEvent> = lock.withLock {
        if (sinceTs == null) events.toList() else events.filter { it.ts >= sinceTs }
    }

    override suspend fun countEvents(): Int = lock.withLock { events.size }

    override suspend fun deleteEventsBefore(cutoffTs: Long): Int = lock.withLock {
        val before = events.size
        events.removeAll { it.ts < cutoffTs }
        before - events.size
    }

    override suspend fun appendListen(record: ListenRecord) = lock.withLock {
        listens.add(record)
        listens.sortBy { it.startedTs }
    }

    override suspend fun getListens(sinceTs: Long?): List<ListenRecord> = lock.withLock {
        if (sinceTs == null) listens.toList() else listens.filter { it.startedTs >= sinceTs }
    }

    override suspend fun deleteListensBefore(cutoffTs: Long): Int = lock.withLock {
        val before = listens.size
        listens.removeAll { it.startedTs < cutoffTs }
        before - listens.size
    }

    override suspend fun upsertSession(session: SessionRecord) = lock.withLock {
        sessions[session.id] = session
    }

    override suspend fun getSessions(sinceTs: Long?): List<SessionRecord> = lock.withLock {
        val all = sessions.values.sortedBy { it.startTs }
        if (sinceTs == null) all else all.filter { it.startTs >= sinceTs }
    }

    @Suppress("UNCHECKED_CAST")
    override suspend fun <T> getKV(key: String): T? = lock.withLock { kv[key] as? T }

    override suspend fun <T> setKV(key: String, value: T) = lock.withLock {
        kv[key] = value
    }

    override suspend fun upsertHistoricalDay(day: HistoricalDay) = lock.withLock {
        historical[day.dayKey] = day
    }

    override suspend fun getHistoricalDays(sinceTs: Long?): List<HistoricalDay> = lock.withLock {
        val all = historical.values.sortedBy { it.dayStartTs }
        if (sinceTs == null) all else all.filter { it.dayStartTs >= sinceTs }
    }

    override suspend fun deleteHistoricalDaysBefore(cutoffTs: Long): Int = lock.withLock {
        val doomed = historical.values.filter { it.dayStartTs < cutoffTs }.map { it.dayKey }
        for (k in doomed) historical.remove(k)
        doomed.size
    }

    override suspend fun close() {
        // Memory store holds no external resource — repeated calls are safe.
    }
}
