package com.tsf.music.core.network

import java.util.logging.Level
import java.util.logging.Logger
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

/**
 * Runtime seams for the provider layer. Production defaults point at the
 * real endpoints; tests inject OkHttp MockWebServer base URLs, an injected
 * fetch, a fixed clock and the data-saver gate.
 */
object NetworkRuntime {
    @Volatile var saavnApi: String = "https://www.jiosaavn.com/api.php"
    @Volatile var itunesSearch: String = "https://itunes.apple.com/search"
    @Volatile var lrclibSearch: String = "https://lrclib.net/api/search"
    @Volatile var youtubeBase: String = "https://www.youtube.com"
    @Volatile var youtubeiBase: String = "https://www.youtube.com/youtubei/v1"
    @Volatile var musicYoutubeiBase: String = "https://music.youtube.com/youtubei/v1"
    @Volatile var fetchImpl: FetchFn? = null
    @Volatile var now: () -> Long = { System.currentTimeMillis() }
    /** Audio-quality gate (src/player/audioQuality.ts dataSaverActive). */
    @Volatile var dataSaverActive: Boolean = false
    /** True once [dataSaverActive] has been hydrated from persisted storage (#171). */
    @Volatile var dataSaverHydrated: Boolean = false
        private set

    /** Publish the persisted Data Saver value read off-Main (#171). */
    @Synchronized
    fun hydrateDataSaver(active: Boolean) {
        dataSaverActive = active
        dataSaverHydrated = true
    }

    /**
     * #171: conservative headless-boot gate. Until the persisted read lands,
     * assume Data Saver is on so a service-first boot cannot leak cellular
     * prewarm or 320-resolution URLs.
     */
    @Synchronized
    fun beginDataSaverHydration() {
        if (!dataSaverHydrated) dataSaverActive = true
    }

    /**
     * Publish an async headless hydration unless a newer container/UI
     * hydration already won the race; a late boot read must not overwrite the
     * user's live setting.
     */
    @Synchronized
    fun completeDataSaverHydration(active: Boolean) {
        if (dataSaverHydrated) return
        dataSaverActive = active
        dataSaverHydrated = true
    }
    /** Persistent KV for the parsed YT cipher program (A29–A32). The app
     *  wires its DataStore-backed store here; tests inject in-memory deps. */
    @Volatile var cipherCacheDeps: CipherCacheDeps? = null

    /**
     * Best-effort failures (image prewarm, optional artist metadata, cipher
     * cache writes, cleanup) are deliberately non-fatal: the caller proceeds
     * with a degraded-but-valid fallback. They are never silently swallowed —
     * production logs them at FINE and tests may inject an observer to assert
     * that the failure was observed with the correct stage label (G8).
     */
    @Volatile var onBestEffortFailure: ((stage: String, Throwable) -> Unit)? = null

    private val bestEffortLogger: Logger = Logger.getLogger("com.tsf.music.core.network.best-effort")

    /** Record a non-fatal provider failure and keep the documented fallback. */
    fun bestEffortFailure(stage: String, cause: Throwable) {
        val observer = onBestEffortFailure
        if (observer != null) {
            observer(stage, cause)
        } else {
            bestEffortLogger.log(Level.FINE, "best-effort provider failure: $stage", cause)
        }
    }

    fun nowMs(): Long = now()

    @Synchronized
    fun resetForTests() {
        saavnApi = "https://www.jiosaavn.com/api.php"
        itunesSearch = "https://itunes.apple.com/search"
        lrclibSearch = "https://lrclib.net/api/search"
        youtubeBase = "https://www.youtube.com"
        youtubeiBase = "https://www.youtube.com/youtubei/v1"
        musicYoutubeiBase = "https://music.youtube.com/youtubei/v1"
        fetchImpl = null
        now = { System.currentTimeMillis() }
        dataSaverActive = false
        dataSaverHydrated = false
        cipherCacheDeps = null
        onBestEffortFailure = null
    }
}

fun effectiveFetch(): FetchFn = NetworkRuntime.fetchImpl ?: defaultFetch

fun JsonElement?.objOrNull(): JsonObject? = this as? JsonObject

fun JsonElement?.arrOrNull(): JsonArray? = this as? JsonArray

fun JsonElement?.strOrNull(): String? {
    if (this == null || this === JsonNull) return null
    return (this as? JsonPrimitive)?.content
}

fun JsonElement?.strictStringOrNull(): String? {
    val p = this as? JsonPrimitive ?: return null
    if (p === JsonNull || !p.isString) return null
    return p.content
}

fun JsonElement?.boolOrNull(): Boolean? {
    val p = this as? JsonPrimitive ?: return null
    if (p === JsonNull) return null
    return p.booleanOrNull
}

fun JsonElement?.longOrNullLenient(): Long? {
    val p = this as? JsonPrimitive ?: return null
    if (p === JsonNull) return null
    return p.longOrNull ?: p.content.trim().toLongOrNull()
}

fun JsonElement?.intOrNullLenient(): Int? = longOrNullLenient()?.toInt()

fun JsonElement?.doubleOrNullLenient(): Double? {
    val p = this as? JsonPrimitive ?: return null
    if (p === JsonNull) return null
    return p.doubleOrNull ?: p.content.trim().toDoubleOrNull()
}

/** JS parseInt semantics for the provider fields we consume. */
fun jsParseInt(value: JsonElement?): Int? {
    if (value == null || value === JsonNull) return null
    val p = value as? JsonPrimitive ?: return null
    if (p.isString) {
        val m = Regex("^\\s*([+-]?\\d+)").find(p.content) ?: return null
        return m.groupValues[1].toIntOrNull()
    }
    return p.intOrNull ?: p.content.trim().toDoubleOrNull()?.toInt()
}

fun JsonObject.str(key: String): String? = this[key].strOrNull()
fun JsonObject.strictStr(key: String): String? = this[key].strictStringOrNull()
fun JsonObject.obj(key: String): JsonObject? = this[key].objOrNull()
fun JsonObject.arr(key: String): JsonArray? = this[key].arrOrNull()
fun JsonObject.bool(key: String): Boolean? = this[key].boolOrNull()
fun JsonObject.intLenient(key: String): Int? = this[key].intOrNullLenient()
fun JsonObject.longLenient(key: String): Long? = this[key].longOrNullLenient()
fun JsonObject.doubleLenient(key: String): Double? = this[key].doubleOrNullLenient()

fun JsonElement.asStringOrNull(): String? = strOrNull()

fun truthyExplicit(value: JsonElement?): Boolean {
    if (value == null || value === JsonNull) return false
    val p = value as? JsonPrimitive ?: return false
    if (p.isString) return p.content == "1" || p.content == "true"
    if (p.booleanOrNull == true) return true
    return p.longOrNull == 1L || p.intOrNull == 1
}

/** Collapse whitespace and trim (used by provider/feed album matching). */
fun collapseSpaces(s: String): String = s.lowercase().replace(Regex("\\s+"), " ").trim()

/** Decode the small HTML entity set the provider emits. */
fun decodeEntities(s: String): String = s
    .replace("&quot;", "\"")
    .replace("&amp;", "&")
    .replace(Regex("&#0?39;"), "'")
    .replace("&apos;", "'")
    .replace("&lt;", "<")
    .replace("&gt;", ">")
