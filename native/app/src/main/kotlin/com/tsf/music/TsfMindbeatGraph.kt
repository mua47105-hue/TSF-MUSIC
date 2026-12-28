package com.tsf.music

import android.content.Context
import com.tsf.music.core.audio.MindbeatPlaybackAdapter
import com.tsf.music.core.audio.PlaybackMindbeat
import com.tsf.music.core.audio.PlaybackMindbeatProvider
import com.tsf.music.core.database.AndroidSqliteDriver
import com.tsf.music.core.database.MindbeatDb
import com.tsf.music.core.database.TsfStore
import com.tsf.music.core.database.WeeklyCrateCache
import com.tsf.music.core.mindbeat.Arm
import com.tsf.music.core.mindbeat.CatalogApi
import com.tsf.music.core.mindbeat.Corrections
import com.tsf.music.core.mindbeat.LocalLibrary
import com.tsf.music.core.mindbeat.Mindbeat
import com.tsf.music.core.mindbeat.SessionSnapshot
import com.tsf.music.core.mindbeat.SessionSnapshotsStore
import com.tsf.music.core.mindbeat.TasteProfile
import com.tsf.music.core.mindbeat.TrustKV
import com.tsf.music.core.mindbeat.WeeklyCrateCacheEntry
import com.tsf.music.core.mindbeat.WeeklyCrateCacheStore
import com.tsf.music.core.mindbeat.correctionsFromJsonString
import com.tsf.music.core.mindbeat.correctionsToJsonString
import com.tsf.music.core.mindbeat.tasteProfileFromJson
import com.tsf.music.core.mindbeat.tasteProfileToJson
import com.tsf.music.core.model.PlayCountEntry
import com.tsf.music.core.model.Track
import com.tsf.music.core.model.WeeklyCrate
import com.tsf.music.core.network.FetchFn
import com.tsf.music.core.network.FetchInit
import com.tsf.music.core.network.FetchResponse
import com.tsf.music.core.network.NetworkRuntime
import com.tsf.music.core.network.getCharts
import com.tsf.music.core.network.getCollectionTracks
import com.tsf.music.core.network.searchSaavn
import java.io.File
import java.util.concurrent.atomic.AtomicReference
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
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * #32 — production TrustKV over the app's `TsfStore` KV (`tsf.store.v1`).
 * Stores the serialized TasteProfile snapshot, kill switch, onboarding
 * inputs, corrections and bandit arms so MINDBEAT state survives restarts.
 */
class StoreTrustKV(
    private val store: TsfStore,
    private val onFailure: (String, Throwable) -> Unit = { _, _ -> },
) : TrustKV {
    override suspend fun get(key: String): Any? {
        val raw = store.getRaw(PREFIX + key) ?: return null
        return try {
            decodeValue(key, raw)
        } catch (t: Throwable) {
            onFailure("mindbeat.trust.read.$key", t)
            null
        }
    }

    override suspend fun put(key: String, value: Any?) {
        val encoded = encodeValue(value)
        if (encoded == null) store.removeRaw(PREFIX + key) else store.putRaw(PREFIX + key, encoded)
    }

    private fun encodeValue(value: Any?): String? = when (value) {
        null -> null
        is Boolean -> JsonPrimitive(value).toString()
        is Number -> JsonPrimitive(value).toString()
        is String -> JsonPrimitive(value).toString()
        is TasteProfile -> tasteProfileToJson(value)
        is Corrections -> correctionsToJsonString(value)
        is Iterable<*> -> buildJsonArray { for (v in value) add(anyToJson(v)) }.toString()
        is Map<*, *> -> buildJsonObject {
            for ((k, v) in value) {
                if (k == null) continue
                val arm = v as? Arm
                if (arm != null) {
                    put(
                        k.toString(),
                        buildJsonObject {
                            put("alpha", arm.alpha)
                            put("beta", arm.beta)
                            arm.ts?.let { put("ts", it) }
                        },
                    )
                } else {
                    put(k.toString(), anyToJson(v))
                }
            }
        }.toString()
        else -> JsonPrimitive(value.toString()).toString()
    }

    private fun decodeValue(key: String, raw: String): Any? = when (key) {
        "intelligenceDisabled" -> Json.parseToJsonElement(raw).jsonPrimitive.booleanOrNull
        "profileSnapshot" -> tasteProfileFromJson(raw)
        "corrections" -> correctionsFromJsonString(raw)
        "onboardingSeeds", "onboardingGenres" ->
            Json.parseToJsonElement(raw).jsonArray.mapNotNull { (it as? JsonPrimitive)?.content }
        "onboardingSeedTs" -> Json.parseToJsonElement(raw).jsonPrimitive.longOrNull
        "banditArms" -> decodeArms(Json.parseToJsonElement(raw).jsonObject)
        else -> jsonToAny(Json.parseToJsonElement(raw))
    }

    private fun decodeArms(obj: JsonObject): Map<String, Arm> {
        val out = LinkedHashMap<String, Arm>()
        for ((key, element) in obj) {
            val arm = element as? JsonObject ?: continue
            val alpha = (arm["alpha"] as? JsonPrimitive)?.doubleOrNull ?: continue
            val beta = (arm["beta"] as? JsonPrimitive)?.doubleOrNull ?: continue
            val ts = (arm["ts"] as? JsonPrimitive)?.longOrNull
            out[key] = Arm(alpha, beta, ts)
        }
        return out
    }

    internal companion object {
        const val PREFIX = "tsf.mindbeat.trust.v1."
    }
}

/** Persisted session-memory snapshots in the app store KV (#32). */
class StoreSessionSnapshotsStore(
    private val store: TsfStore,
    private val onFailure: (String, Throwable) -> Unit = { _, _ -> },
) : SessionSnapshotsStore {
    private val mutex = Mutex()

    private fun read(): List<SessionSnapshot> {
        val raw = store.getRaw(KEY) ?: return emptyList()
        return try {
            val arr = Json.parseToJsonElement(raw) as? JsonArray ?: return emptyList()
            arr.mapNotNull { element ->
                val obj = element as? JsonObject ?: return@mapNotNull null
                SessionSnapshot(
                    id = obj.str("id"),
                    vibeLabel = obj.str("vibeLabel"),
                    seedTrackIds = (obj["seedTrackIds"] as? JsonArray)
                        ?.mapNotNull { (it as? JsonPrimitive)?.content }
                        ?: emptyList(),
                    startedAt = (obj["startedAt"] as? JsonPrimitive)?.longOrNull ?: 0L,
                    endedAt = (obj["endedAt"] as? JsonPrimitive)?.longOrNull ?: 0L,
                )
            }
        } catch (t: Throwable) {
            onFailure("mindbeat.sessions.read", t)
            emptyList()
        }
    }

    private fun write(rows: List<SessionSnapshot>) {
        val arr = buildJsonArray {
            for (row in rows) {
                add(
                    buildJsonObject {
                        put("id", row.id)
                        put("vibeLabel", row.vibeLabel)
                        putJsonArray("seedTrackIds") { for (id in row.seedTrackIds) add(JsonPrimitive(id)) }
                        put("startedAt", row.startedAt)
                        put("endedAt", row.endedAt)
                    },
                )
            }
        }
        store.putRaw(KEY, arr.toString())
    }

    override suspend fun put(snapshot: SessionSnapshot) = mutex.withLock {
        val rows = read().filterNot { it.id == snapshot.id }.toMutableList()
        rows.add(snapshot)
        write(rows)
    }

    override suspend fun all(): List<SessionSnapshot> = mutex.withLock { read() }

    override suspend fun del(id: String) = mutex.withLock {
        write(read().filterNot { it.id == id })
        Unit
    }

    private companion object {
        const val KEY = "tsf.mindbeat.sessions.v1"
    }
}

/** TsfStore-backed local library seam for MINDBEAT (#32). */
class StoreLocalLibrary(private val store: TsfStore) : LocalLibrary {
    override suspend fun favorites(): List<Track> = store.getFavorites()
    override suspend fun playCounts(): Map<String, PlayCountEntry> = store.getPlayCounts()
    override suspend fun recents(): List<Track> = store.getRecents()
}

/** TsfStore-backed weekly crate cache seam for MINDBEAT (#32). */
class StoreWeeklyCrateCacheStore(
    private val store: TsfStore,
    private val onPut: ((WeeklyCrateCacheEntry) -> Unit)? = null,
) : WeeklyCrateCacheStore {
    override suspend fun get(): WeeklyCrateCacheEntry? {
        val cache = store.getWeeklyCrateCache() ?: return null
        return WeeklyCrateCacheEntry(cache.weekKey, cache.crate, cache.prevIds)
    }

    override suspend fun put(entry: WeeklyCrateCacheEntry) {
        store.setWeeklyCrateCache(WeeklyCrateCache(entry.weekKey, entry.crate, entry.prevIds))
        onPut?.invoke(entry)
    }
}

/** TsfStore-backed lyric-mood delta persistence (C33, `lyricMoodCache`). */
class StoreLyricMoodKV(
    private val store: TsfStore,
    private val onFailure: (String, Throwable) -> Unit = { _, _ -> },
) : com.tsf.music.core.mindbeat.LyricMoodKV {
    override suspend fun get(key: String): Map<String, Double>? {
        val raw = store.getRaw(KEY_PREFIX + key) ?: return null
        return try {
            val obj = Json.parseToJsonElement(raw) as? JsonObject ?: return null
            val out = LinkedHashMap<String, Double>(obj.size)
            for ((k, v) in obj) {
                val d = (v as? JsonPrimitive)?.doubleOrNull
                if (d != null) out[k] = d
            }
            out
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            onFailure("mindbeat.lyricMood.read", t)
            null
        }
    }

    override suspend fun set(key: String, value: Map<String, Double>) {
        try {
            val obj = buildJsonObject {
                for ((k, v) in value) put(k, v)
            }
            store.putRaw(KEY_PREFIX + key, obj.toString())
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            onFailure("mindbeat.lyricMood.write", t)
        }
    }

    private companion object {
        const val KEY_PREFIX = "tsf.mindbeat.trust.v1."
    }
}

/** Production MINDBEAT catalog over the real `:core:network` JioSaavn pipeline (#32). */
class NetworkCatalogApi : CatalogApi {
    override suspend fun search(query: String, limit: Int): List<Track> =
        searchSaavn(query, limit = limit)

    override suspend fun artistTracks(artist: String, limit: Int): List<Track> =
        searchSaavn("$artist songs", limit = limit)

    override suspend fun trending(limit: Int): List<Track> {
        val chart = getCharts().firstOrNull() ?: return emptyList()
        return getCollectionTracks(chart.id).take(limit)
    }
}

/** Single app-owned MINDBEAT graph; shared by the audio graph and PlaybackService. */
class TsfMindbeatRuntime internal constructor(
    val dbPath: String,
    val db: MindbeatDb,
    val ledgerStore: SqliteLedgerStore,
    val trustKV: StoreTrustKV,
    val sessionStore: StoreSessionSnapshotsStore,
    val mindbeat: Mindbeat,
    val playback: PlaybackMindbeat,
) : AutoCloseable {
    /** #126: observes direct store mutations that feed the warmed UI cache. */
    @Volatile internal var onFavoriteGenreBackfilled: ((String, String) -> Unit)? = null
    @Volatile internal var onWeeklyCratePersisted: ((WeeklyCrate) -> Unit)? = null

    /**
     * Boot/playback initialization: opens the ledger + cold-start snapshot.
     * #126: the whole init (including its init mutex hold) runs on IO so a
     * Main.immediate boot launch cannot pin the ledger lock across a Main
     * resume.
     */
    suspend fun init() {
        withContext(Dispatchers.IO) { playback.init() }
    }

    override fun close() {
        try {
            // #148: cancel + settle background rebuilds before closing SQLite.
            kotlinx.coroutines.runBlocking { mindbeat.shutdown() }
        } finally {
            db.close()
        }
    }
}

fun buildTsfMindbeatRuntime(
    app: Context,
    store: TsfStore,
    catalog: CatalogApi = NetworkCatalogApi(),
    dbPath: String = File(app.filesDir, "mindbeat.db").absolutePath,
    clock: () -> Long = { System.currentTimeMillis() },
): TsfMindbeatRuntime {
    val onFailure: (String, Throwable) -> Unit = { stage, t ->
        NetworkRuntime.bestEffortFailure("app.mindbeat.$stage", t)
    }
    val db = MindbeatDb(dbPath)
    val ledgerStore = SqliteLedgerStore(db, onFailure = { stage, t -> onFailure(stage, t) })
    val trustKV = StoreTrustKV(store, onFailure = { stage, t -> onFailure(stage, t) })
    val sessionStore = StoreSessionSnapshotsStore(store, onFailure = { stage, t -> onFailure(stage, t) })
    // C33: the lyric-mood cache persists under the same TsfStore KV prefix.
    val lyricMoodKv = StoreLyricMoodKV(store, onFailure = { stage, t -> onFailure(stage, t) })
    val runtimeRef = AtomicReference<TsfMindbeatRuntime?>(null)
    val weeklyCacheStore = StoreWeeklyCrateCacheStore(store) { entry ->
        runtimeRef.get()?.onWeeklyCratePersisted?.invoke(entry.crate)
    }
    val mindbeat = Mindbeat(
        catalog = catalog,
        ledgerStore = ledgerStore,
        kv = trustKV,
        localLibrary = StoreLocalLibrary(store),
        sessionSnapshotsStore = sessionStore,
        weeklyCacheStore = weeklyCacheStore,
        lyricMoodKv = lyricMoodKv,
        clock = clock,
        onFailure = { stage, t -> onFailure(stage, t) },
    )
    // Phase 1 lazy backfill: a genre on play writes into the favorite row.
    mindbeat.onFavoriteGenreBackfill = { trackId, genre ->
        try {
            if (store.backfillFavoriteGenre(trackId, genre)) {
                runtimeRef.get()?.onFavoriteGenreBackfilled?.invoke(trackId, genre)
            }
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            onFailure("mindbeat.backfillFavoriteGenre", t)
        }
    }
    val playback = MindbeatPlaybackAdapter(
        mindbeat = mindbeat,
        onFailure = { stage, t -> onFailure(stage, t) },
    )
    return TsfMindbeatRuntime(dbPath, db, ledgerStore, trustKV, sessionStore, mindbeat, playback)
        .also { runtimeRef.set(it) }
}

object TsfMindbeat {
    @Volatile
    private var runtime: TsfMindbeatRuntime? = null

    @Synchronized
    fun get(context: Context): TsfMindbeatRuntime {
        runtime?.let { return it }
        AndroidSqliteDriver.install()
        val app = context.applicationContext
        val store = TsfStore(AndroidKeyValueStore(app))
        return get(app, store)
    }

    @Synchronized
    fun get(app: Context, store: TsfStore): TsfMindbeatRuntime {
        runtime?.let { return it }
        AndroidSqliteDriver.install()
        val built = buildTsfMindbeatRuntime(app, store)
        runtime = built
        PlaybackMindbeatProvider.install { context -> get(context).playback }
        return built
    }

    /** Test-only reset of the process singleton; production boots it once. */
    @Synchronized
    fun resetForTests() {
        runtime?.close()
        runtime = null
    }
}

private fun anyToJson(value: Any?): JsonElement = when (value) {
    null -> JsonNull
    is JsonElement -> value
    is String -> JsonPrimitive(value)
    is Number -> JsonPrimitive(value)
    is Boolean -> JsonPrimitive(value)
    is Iterable<*> -> buildJsonArray { for (v in value) add(anyToJson(v)) }
    is Map<*, *> -> buildJsonObject {
        for ((k, v) in value) if (k != null) put(k.toString(), anyToJson(v))
    }
    else -> JsonPrimitive(value.toString())
}

private fun jsonToAny(element: JsonElement): Any? = when (element) {
    is JsonNull -> null
    is JsonPrimitive -> when {
        element.isString -> element.content
        element.booleanOrNull != null -> element.booleanOrNull
        element.longOrNull != null -> element.longOrNull
        element.doubleOrNull != null -> element.doubleOrNull
        element.intOrNull != null -> element.intOrNull
        else -> element.content
    }
    is JsonObject -> LinkedHashMap<String, Any?>().apply {
        for ((k, v) in element) put(k, jsonToAny(v))
    }
    is JsonArray -> element.map(::jsonToAny)
}

private fun JsonObject.str(key: String): String =
    (this[key] as? JsonPrimitive)?.content ?: ""
