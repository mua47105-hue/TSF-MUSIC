package com.tsf.music.core.mindbeat

/**
 * Ledger storage contract — a DOMAIN interface, not SQL
 * (ported from `src/ai/core/store.ts`).
 */
interface LedgerStore {
    /** Append raw events (batched by the ledger's write chain). */
    suspend fun appendEvents(events: List<LedgerEvent>)

    /** Raw events in [sinceTs, ∞), oldest first. */
    suspend fun getEvents(sinceTs: Long? = null): List<LedgerEvent>

    /** Count of raw events — cheap probe for compaction checks. */
    suspend fun countEvents(): Int

    /** Delete raw events older than the cutoff, returning the count removed. */
    suspend fun deleteEventsBefore(cutoffTs: Long): Int

    suspend fun appendListen(record: ListenRecord)

    /** ListenRecords in [sinceTs, ∞), oldest first. */
    suspend fun getListens(sinceTs: Long? = null): List<ListenRecord>

    /** Retention: drop graded listens older than cutoff. */
    suspend fun deleteListensBefore(cutoffTs: Long): Int

    suspend fun upsertSession(session: SessionRecord)
    suspend fun getSessions(sinceTs: Long? = null): List<SessionRecord>

    suspend fun <T> getKV(key: String): T?
    suspend fun <T> setKV(key: String, value: T)

    /** Close + (for SQLite) checkpoint. Safe to call repeatedly. */
    suspend fun close()
}

/**
 * F9 · historical_summary (OPTIONAL capabilities): implementations that
 * predate F9 simply implement plain [LedgerStore] and the ledger skips the
 * fold (honest degradation — L1/L4).
 */
interface HistoricalLedgerStore : LedgerStore {
    /** Upsert one day summary (keyed by dayKey). */
    suspend fun upsertHistoricalDay(day: HistoricalDay)

    /** Day summaries with dayStartTs ≥ sinceTs, oldest first. */
    suspend fun getHistoricalDays(sinceTs: Long? = null): List<HistoricalDay>

    /** Retention: drop summaries older than the cutoff, return count removed. */
    suspend fun deleteHistoricalDaysBefore(cutoffTs: Long): Int
}
