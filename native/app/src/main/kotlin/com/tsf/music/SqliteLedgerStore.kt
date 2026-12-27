package com.tsf.music

import com.tsf.music.core.database.MindbeatDb
import com.tsf.music.core.database.SqliteRow
import com.tsf.music.core.database.exec
import com.tsf.music.core.database.getInt
import com.tsf.music.core.database.getLong
import com.tsf.music.core.database.getString
import com.tsf.music.core.database.getStringOrNull
import com.tsf.music.core.database.queryAll
import com.tsf.music.core.database.queryOne
import com.tsf.music.core.mindbeat.BlockName
import com.tsf.music.core.mindbeat.DayKind
import com.tsf.music.core.mindbeat.HistoricalArtist
import com.tsf.music.core.mindbeat.HistoricalDay
import com.tsf.music.core.mindbeat.HistoricalLedgerStore
import com.tsf.music.core.mindbeat.HistoricalTrack
import com.tsf.music.core.mindbeat.LedgerEvent
import com.tsf.music.core.mindbeat.ListenRecord
import com.tsf.music.core.mindbeat.SessionRecord
import com.tsf.music.core.model.EventType
import com.tsf.music.core.model.ListenGrade
import com.tsf.music.core.model.ReasonCode
import com.tsf.music.core.model.SourceSurface
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * #32 — production Android SQLite `LedgerStore` over the real `mindbeat.db`
 * schema (`MindbeatDb`). Every MINDBEAT event/listen/session/historical row
 * persists across restarts; reads/writes are serialized on one connection.
 */
class SqliteLedgerStore(
    private val db: MindbeatDb,
    private val onFailure: (String, Throwable) -> Unit = { _, _ -> },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : HistoricalLedgerStore {
    private val mutex = Mutex()
    private var closed = false
    private val connection get() = db.connection

    /**
     * #126: every SQLite call runs on [ioDispatcher] while holding the
     * single-connection [mutex]. The coroutine-friendly lock stays held across
     * the dispatcher switch so connection access is strictly serialized and a
     * cancelled caller releases the lock without corrupting the write chain.
     */
    private suspend fun <T> lockedIo(block: suspend () -> T): T =
        mutex.withLock { withContext(ioDispatcher) { block() } }

    override suspend fun appendEvents(events: List<LedgerEvent>) = lockedIo {
        for (e in events) {
            connection.exec(
                "INSERT OR IGNORE INTO events (id, ts, type, sessionId, trackId, artistId, surface, payload) VALUES (?,?,?,?,?,?,?,?)",
                e.id,
                e.ts,
                e.type.wire,
                e.sessionId,
                e.trackId,
                e.artistId,
                e.surface?.wire,
                toJson(e.payload).toString(),
            )
        }
    }

    override suspend fun getEvents(sinceTs: Long?): List<LedgerEvent> = lockedIo {
        val sql = buildString {
            append("SELECT id, ts, type, sessionId, trackId, artistId, surface, payload FROM events")
            if (sinceTs != null) append(" WHERE ts >= ?")
            append(" ORDER BY ts ASC, id ASC")
        }
        val rows = if (sinceTs == null) {
            connection.queryAll(sql) { it.toEvent() }
        } else {
            connection.queryAll(sql, sinceTs) { it.toEvent() }
        }
        rows
    }

    override suspend fun countEvents(): Int = lockedIo {
        connection.queryOne("SELECT COUNT(*) AS n FROM events") { it.getLong(1) }?.toInt() ?: 0
    }

    override suspend fun deleteEventsBefore(cutoffTs: Long): Int = lockedIo {
        val count = connection.queryOne("SELECT COUNT(*) AS n FROM events WHERE ts < ?", cutoffTs) {
            it.getLong(1)
        }?.toInt() ?: 0
        connection.exec("DELETE FROM events WHERE ts < ?", cutoffTs)
        count
    }

    override suspend fun appendListen(record: ListenRecord) = lockedIo {
        connection.exec(
            "INSERT INTO listens (trackId, artistId, artist, title, language, genre, energy, valence, " +
                "sessionId, surface, startedTs, listenedMs, durationMs, completionRatio, grade, " +
                "skipBucket, wasRecommended, reasonCode, explorationSlot) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
            record.trackId,
            record.artistId,
            record.artist,
            record.title,
            record.language,
            record.genre,
            record.energy,
            record.valence,
            record.sessionId,
            record.surface.wire,
            record.startedTs,
            record.listenedMs,
            record.durationMs,
            record.completionRatio,
            record.grade.wire,
            record.skipBucket,
            if (record.wasRecommended) 1 else 0,
            record.reasonCode?.wire,
            if (record.explorationSlot) 1 else 0,
        )
    }

    override suspend fun getListens(sinceTs: Long?): List<ListenRecord> = lockedIo {
        val sql = buildString {
            append(
                "SELECT trackId, artistId, artist, title, language, genre, energy, valence, sessionId, " +
                    "surface, startedTs, listenedMs, durationMs, completionRatio, grade, skipBucket, " +
                    "wasRecommended, reasonCode, explorationSlot FROM listens",
            )
            if (sinceTs != null) append(" WHERE startedTs >= ?")
            append(" ORDER BY startedTs ASC")
        }
        if (sinceTs == null) {
            connection.queryAll(sql) { it.toListen() }
        } else {
            connection.queryAll(sql, sinceTs) { it.toListen() }
        }
    }

    override suspend fun deleteListensBefore(cutoffTs: Long): Int = lockedIo {
        val count = connection.queryOne("SELECT COUNT(*) AS n FROM listens WHERE startedTs < ?", cutoffTs) {
            it.getLong(1)
        }?.toInt() ?: 0
        connection.exec("DELETE FROM listens WHERE startedTs < ?", cutoffTs)
        count
    }

    override suspend fun upsertSession(session: SessionRecord) = lockedIo {
        connection.exec(
            "INSERT OR REPLACE INTO sessions (id, startTs, endTs, daypart, dayKind, trackCount, totalListenMs) VALUES (?,?,?,?,?,?,?)",
            session.id,
            session.startTs,
            session.endTs,
            session.daypart.wire,
            session.dayKind.wire,
            session.trackCount,
            session.totalListenMs,
        )
    }

    override suspend fun getSessions(sinceTs: Long?): List<SessionRecord> = lockedIo {
        val sql = buildString {
            append("SELECT id, startTs, endTs, daypart, dayKind, trackCount, totalListenMs FROM sessions")
            if (sinceTs != null) append(" WHERE startTs >= ?")
            append(" ORDER BY startTs ASC")
        }
        if (sinceTs == null) {
            connection.queryAll(sql) { it.toSession() }
        } else {
            connection.queryAll(sql, sinceTs) { it.toSession() }
        }
    }

    @Suppress("UNCHECKED_CAST")
    override suspend fun <T> getKV(key: String): T? = lockedIo {
        val raw = connection.queryOne("SELECT value FROM kv WHERE key = ?", key) { it.getString(1) }
            ?: return@lockedIo null
        try {
            jsonToAny(Json.parseToJsonElement(raw)) as? T
        } catch (t: Throwable) {
            onFailure("mindbeat.ledger.kv.read.$key", t)
            null
        }
    }

    override suspend fun <T> setKV(key: String, value: T) = lockedIo {
        connection.exec(
            "INSERT OR REPLACE INTO kv (key, value) VALUES (?, ?)",
            key,
            toJson(value).toString(),
        )
    }

    override suspend fun upsertHistoricalDay(day: HistoricalDay) = lockedIo {
        val tracks = buildJsonArray {
            for (t in day.topTracks) {
                add(
                    buildJsonObject {
                        put("id", t.id)
                        put("title", t.title)
                        put("artist", t.artist)
                        put("plays", t.plays)
                    },
                )
            }
        }
        val artists = buildJsonArray {
            for (a in day.topArtists) {
                add(
                    buildJsonObject {
                        put("name", a.name)
                        put("plays", a.plays)
                    },
                )
            }
        }
        connection.exec(
            "INSERT OR REPLACE INTO historical_summary (dayKey, dayStartTs, minutes, streams, topTracks, topArtists) VALUES (?,?,?,?,?,?)",
            day.dayKey,
            day.dayStartTs,
            day.minutes,
            day.streams,
            tracks.toString(),
            artists.toString(),
        )
    }

    override suspend fun getHistoricalDays(sinceTs: Long?): List<HistoricalDay> = lockedIo {
        val sql = buildString {
            append("SELECT dayKey, dayStartTs, minutes, streams, topTracks, topArtists FROM historical_summary")
            if (sinceTs != null) append(" WHERE dayStartTs >= ?")
            append(" ORDER BY dayStartTs ASC")
        }
        val rows = if (sinceTs == null) {
            connection.queryAll(sql) { it.toHistoricalDay() }
        } else {
            connection.queryAll(sql, sinceTs) { it.toHistoricalDay() }
        }
        rows
    }

    override suspend fun deleteHistoricalDaysBefore(cutoffTs: Long): Int = lockedIo {
        val count = connection.queryOne(
            "SELECT COUNT(*) AS n FROM historical_summary WHERE dayStartTs < ?",
            cutoffTs,
        ) { it.getLong(1) }?.toInt() ?: 0
        connection.exec("DELETE FROM historical_summary WHERE dayStartTs < ?", cutoffTs)
        count
    }

    override suspend fun close() = lockedIo {
        if (!closed) {
            closed = true
            db.close()
        }
    }

    private fun SqliteRow.toEvent(): LedgerEvent = LedgerEvent(
        id = getString("id"),
        ts = getLong("ts"),
        type = EventType.entries.firstOrNull { it.wire == getString("type") }
            ?: throw IllegalStateException("Unknown EventType ${getString("type")}"),
        sessionId = getString("sessionId"),
        trackId = getStringOrNull("trackId"),
        artistId = getStringOrNull("artistId"),
        surface = getStringOrNull("surface")?.let { wire ->
            SourceSurface.entries.firstOrNull { it.wire == wire }
                ?: throw IllegalStateException("Unknown SourceSurface $wire")
        },
        payload = parsePayload(getString("payload")),
    )

    private fun SqliteRow.toListen(): ListenRecord {
        val gradeWire = getString("grade")
        val surfaceWire = getString("surface")
        val reasonWire = getStringOrNull("reasonCode")
        val energy = (column("energy") as? Number)?.toDouble() ?: 0.0
        val valence = (column("valence") as? Number)?.toDouble() ?: 0.0
        val listenedMs = (column("listenedMs") as? Number)?.toDouble() ?: 0.0
        val durationMs = (column("durationMs") as? Number)?.toDouble() ?: 0.0
        val completionRatio = (column("completionRatio") as? Number)?.toDouble() ?: 0.0
        return ListenRecord(
            trackId = getString("trackId"),
            artistId = getStringOrNull("artistId"),
            artist = getString("artist"),
            title = getStringOrNull("title"),
            language = getStringOrNull("language"),
            genre = getStringOrNull("genre"),
            year = null,
            energy = energy,
            valence = valence,
            sessionId = getString("sessionId"),
            surface = SourceSurface.entries.firstOrNull { it.wire == surfaceWire }
                ?: throw IllegalStateException("Unknown SourceSurface $surfaceWire"),
            startedTs = getLong("startedTs"),
            listenedMs = listenedMs,
            durationMs = durationMs,
            completionRatio = completionRatio,
            grade = ListenGrade.entries.firstOrNull { it.wire == gradeWire }
                ?: throw IllegalStateException("Unknown ListenGrade $gradeWire"),
            skipBucket = getStringOrNull("skipBucket")?.toIntOrNull()
                ?: (column("skipBucket") as? Number)?.toInt(),
            wasRecommended = getInt("wasRecommended") != 0,
            reasonCode = reasonWire?.let { wire ->
                ReasonCode.entries.firstOrNull { it.wire == wire }
                    ?: throw IllegalStateException("Unknown ReasonCode $wire")
            },
            explorationSlot = getInt("explorationSlot") != 0,
        )
    }

    private fun SqliteRow.toSession(): SessionRecord {
        val daypartWire = getString("daypart")
        val dayKindWire = getString("dayKind")
        return SessionRecord(
            id = getString("id"),
            startTs = getLong("startTs"),
            endTs = getStringOrNull("endTs")?.toLongOrNull() ?: (column("endTs") as? Number)?.toLong(),
            daypart = BlockName.fromWire(daypartWire)
                ?: throw IllegalStateException("Unknown BlockName $daypartWire"),
            dayKind = DayKind.entries.firstOrNull { it.wire == dayKindWire }
                ?: throw IllegalStateException("Unknown DayKind $dayKindWire"),
            trackCount = getInt("trackCount"),
            totalListenMs = (column("totalListenMs") as? Number)?.toDouble() ?: 0.0,
        )
    }

    private fun SqliteRow.toHistoricalDay(): HistoricalDay {
        val key = getString("dayKey")
        return try {
            val tracks = (Json.parseToJsonElement(getString("topTracks")) as? JsonArray)?.mapNotNull { e ->
                val o = e as? JsonObject ?: return@mapNotNull null
                HistoricalTrack(
                    id = o.str("id"),
                    title = o.str("title"),
                    artist = o.str("artist"),
                    plays = (o["plays"] as? JsonPrimitive)?.longOrNull?.toInt() ?: 0,
                )
            } ?: emptyList()
            val artists = (Json.parseToJsonElement(getString("topArtists")) as? JsonArray)?.mapNotNull { e ->
                val o = e as? JsonObject ?: return@mapNotNull null
                HistoricalArtist(
                    name = o.str("name"),
                    plays = (o["plays"] as? JsonPrimitive)?.longOrNull?.toInt() ?: 0,
                )
            } ?: emptyList()
            HistoricalDay(
                dayKey = key,
                dayStartTs = getLong("dayStartTs"),
                minutes = (column("minutes") as? Number)?.toDouble() ?: 0.0,
                streams = getInt("streams"),
                topTracks = tracks,
                topArtists = artists,
            )
        } catch (t: Throwable) {
            onFailure("mindbeat.ledger.historical.read.$key", t)
            HistoricalDay(
                dayKey = key,
                dayStartTs = getLong("dayStartTs"),
                minutes = (column("minutes") as? Number)?.toDouble() ?: 0.0,
                streams = getInt("streams"),
                topTracks = emptyList(),
                topArtists = emptyList(),
            )
        }
    }

    private fun parsePayload(raw: String): Map<String, Any?> = try {
        val obj = Json.parseToJsonElement(raw) as? JsonObject
        obj?.entries?.associate { (k, v) -> k to jsonToAny(v) } ?: emptyMap()
    } catch (t: Throwable) {
        onFailure("mindbeat.ledger.event.payload", t)
        emptyMap()
    }

    private fun JsonObject.str(key: String): String =
        (this[key] as? JsonPrimitive)?.content ?: ""
}

private fun toJson(value: Any?): JsonElement = when (value) {
    null -> JsonNull
    is JsonElement -> value
    is String -> JsonPrimitive(value)
    is Number -> JsonPrimitive(value)
    is Boolean -> JsonPrimitive(value)
    is Map<*, *> -> buildJsonObject {
        for ((k, v) in value) if (k != null) put(k.toString(), toJson(v))
    }
    is Iterable<*> -> buildJsonArray { for (v in value) add(toJson(v)) }
    is Array<*> -> buildJsonArray { for (v in value) add(toJson(v)) }
    else -> JsonPrimitive(value.toString())
}

private fun jsonToAny(element: JsonElement): Any? = when (element) {
    is JsonNull -> null
    is JsonPrimitive -> when {
        element.isString -> element.content
        element.booleanOrNull != null -> element.booleanOrNull
        element.longOrNull != null -> element.longOrNull
        element.doubleOrNull != null -> element.doubleOrNull
        else -> element.content
    }
    is JsonObject -> LinkedHashMap<String, Any?>().apply {
        for ((k, v) in element) put(k, jsonToAny(v))
    }
    is JsonArray -> element.map(::jsonToAny)
}
