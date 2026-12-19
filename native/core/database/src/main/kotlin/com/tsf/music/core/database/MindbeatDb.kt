package com.tsf.music.core.database

import java.sql.Connection

/**
 * E1 — the MINDBEAT event ledger lives in its own `mindbeat.db` file and
 * never shares a write path with `appcontent.db`. WAL + synchronous NORMAL,
 * byte-identical schema to `src/ai/core/storeSqlite.ts`, and the flag-gated
 * hot-path index migration (exactly idx_events_track_ts / type_ts / session).
 */
object MindbeatSchema {
    val SCHEMA_STATEMENTS: List<String> = listOf(
        """CREATE TABLE IF NOT EXISTS events (
            id TEXT PRIMARY KEY,
            ts INTEGER NOT NULL,
            type TEXT NOT NULL,
            sessionId TEXT NOT NULL,
            trackId TEXT,
            artistId TEXT,
            surface TEXT,
            payload TEXT NOT NULL
        )""",
        "CREATE INDEX IF NOT EXISTS idx_events_ts ON events(ts)",
        """CREATE TABLE IF NOT EXISTS listens (
            trackId TEXT NOT NULL,
            artistId TEXT,
            artist TEXT NOT NULL,
            title TEXT,
            language TEXT,
            genre TEXT,
            energy REAL NOT NULL,
            valence REAL NOT NULL,
            sessionId TEXT NOT NULL,
            surface TEXT NOT NULL,
            startedTs INTEGER NOT NULL,
            listenedMs INTEGER NOT NULL,
            durationMs INTEGER NOT NULL,
            completionRatio REAL NOT NULL,
            grade TEXT NOT NULL,
            skipBucket INTEGER,
            wasRecommended INTEGER NOT NULL,
            reasonCode TEXT,
            explorationSlot INTEGER NOT NULL
        )""",
        "CREATE INDEX IF NOT EXISTS idx_listens_ts ON listens(startedTs)",
        """CREATE TABLE IF NOT EXISTS sessions (
            id TEXT PRIMARY KEY,
            startTs INTEGER NOT NULL,
            endTs INTEGER,
            daypart TEXT NOT NULL,
            dayKind TEXT NOT NULL,
            trackCount INTEGER NOT NULL,
            totalListenMs INTEGER NOT NULL
        )""",
        """CREATE TABLE IF NOT EXISTS kv (
            key TEXT PRIMARY KEY,
            value TEXT NOT NULL
        )""",
        """CREATE TABLE IF NOT EXISTS historical_summary (
            dayKey TEXT PRIMARY KEY,
            dayStartTs INTEGER NOT NULL,
            minutes REAL NOT NULL,
            streams INTEGER NOT NULL,
            topTracks TEXT NOT NULL,
            topArtists TEXT NOT NULL
        )""",
        "CREATE INDEX IF NOT EXISTS idx_historical_start ON historical_summary(dayStartTs)",
    )

    const val FLAG_KEY: String = "mig.wave_a_indexes_v1"
    val INDEX_NAMES: List<String> = listOf(
        "idx_events_track_ts",
        "idx_events_type_ts",
        "idx_events_session",
    )
    val INDEX_DDL: Map<String, String> = linkedMapOf(
        "idx_events_track_ts" to "CREATE INDEX IF NOT EXISTS idx_events_track_ts ON events(trackId, ts DESC)",
        "idx_events_type_ts" to "CREATE INDEX IF NOT EXISTS idx_events_type_ts ON events(type, ts DESC)",
        "idx_events_session" to "CREATE INDEX IF NOT EXISTS idx_events_session ON events(sessionId)",
    )
}

data class IndexMigrationPlan(val create: List<String>, val setFlag: Boolean)

/** Pure migration law (E1): flag present ⇒ zero work; absent ⇒ probe then create only missing, always raise flag. */
fun planIndexMigration(flagPresent: Boolean, existingIndexNames: List<String>): IndexMigrationPlan {
    if (flagPresent) return IndexMigrationPlan(emptyList(), false)
    val have = existingIndexNames.toSet()
    return IndexMigrationPlan(MindbeatSchema.INDEX_NAMES.filterNot(have::contains), true)
}

class MindbeatDb(path: String) : AutoCloseable {
    val connection: Connection = openSqlite(path)
    @Volatile var migrationPlan: IndexMigrationPlan = IndexMigrationPlan(emptyList(), false)
        private set

    init {
        connection.execAll(MindbeatSchema.SCHEMA_STATEMENTS)
        // Failure never blocks open: a crashed migration re-runs next boot.
        try {
            migrateIndexes()
        } catch (t: Throwable) {
            DatabaseRuntime.degraded("mindbeat.indexMigration", t)
        }
    }

    private fun migrateIndexes() {
        val flagPresent = connection.queryOne("SELECT value FROM kv WHERE key = ?", MindbeatSchema.FLAG_KEY) { it.getString(1) } != null
        val existing = connection.queryAll(
            "SELECT name FROM sqlite_master WHERE type = 'index' AND name IN (?, ?, ?)",
            *MindbeatSchema.INDEX_NAMES.toTypedArray(),
        ) { it.getString(1) }
        val plan = planIndexMigration(flagPresent, existing)
        migrationPlan = plan
        if (plan.setFlag) {
            connection.execAll(plan.create.mapNotNull(MindbeatSchema.INDEX_DDL::get))
            connection.exec(
                "INSERT OR REPLACE INTO kv (key, value) VALUES (?, ?)",
                MindbeatSchema.FLAG_KEY,
                "1",
            )
        }
    }

    fun kvGet(key: String): String? =
        connection.queryOne("SELECT value FROM kv WHERE key = ?", key) { it.getString(1) }

    fun kvSet(key: String, value: String) =
        connection.exec("INSERT OR REPLACE INTO kv (key, value) VALUES (?, ?)", key, value)

    fun eventCount(): Long =
        connection.queryOne("SELECT COUNT(*) AS n FROM events") { it.getLong(1) } ?: 0L

    fun appendEvent(id: String, ts: Long, type: String, sessionId: String, trackId: String?, payload: String) =
        connection.exec(
            "INSERT OR IGNORE INTO events (id, ts, type, sessionId, trackId, payload) VALUES (?,?,?,?,?,?)",
            id, ts, type, sessionId, trackId, payload,
        )

    override fun close() = connection.close()
}
