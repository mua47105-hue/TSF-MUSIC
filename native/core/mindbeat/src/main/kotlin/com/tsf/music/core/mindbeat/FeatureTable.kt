package com.tsf.music.core.mindbeat

import kotlinx.coroutines.CancellationException

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * THE BAKED FEATURE TABLE (Phase 2) — ported from
 * `src/ai/core/featureTable.ts`.
 *
 * A pre-baked knowledge table of Spotify audio features (energy/valence/
 * danceability/loudness/tempo/acousticness/speechiness/instrumentalness)
 * shipped inside the app bundle as a static resource. Loading is lazy
 * (after first paint), memoized, and degrades honestly to null when the
 * asset is unavailable.
 */

/** The baked row shape: e=energy, v=valence, d=danceability,
 *  l=loudness LUFS, t=tempo BPM, a=acousticness, s=speechiness,
 *  i=instrumentalness. All optional DSP columns are nullable so missing
 *  columns keep the exact pre-bake no-op contract. */
data class BakedFeatures(
    val e: Double,
    val v: Double,
    val d: Double,
    val l: Double? = null,
    val t: Double? = null,
    val a: Double? = null,
    val s: Double? = null,
    val i: Double? = null,
)

data class FeatureLookupInput(
    val title: String? = null,
    val artist: String? = null,
)

interface FeatureTable {
    /** Version string of the bake run (stamped by the script). */
    val version: String

    /** ISO date of the bake run. */
    val bakedAt: String

    /** Number of valid baked rows. */
    val size: Int

    fun get(key: String): BakedFeatures?
}

/** Map-backed table (synthetic test tables + the parsed real asset). */
class MapFeatureTable(
    override val version: String,
    override val bakedAt: String,
    private val rows: Map<String, BakedFeatures>,
) : FeatureTable {
    override val size: Int get() = rows.size

    override fun get(key: String): BakedFeatures? = rows[key]

    /** Read-only row snapshot for diagnostics and lock tests. */
    fun entries(): Map<String, BakedFeatures> = rows
}

private const val FEATURE_TABLE_RESOURCE = "baked_features.json"
private const val META_KEY = "__meta"

@Volatile
private var activeTable: FeatureTable? = null

@Volatile
private var loadAttempted: Boolean = false

@Volatile
private var tableLoadError: Throwable? = null

private val tableLoadLock = Any()

/**
 * Load the baked table (idempotent, lazy). Returns null when the asset is
 * unavailable — every caller degrades to the pre-Phase-2 estimator path.
 */
fun loadFeatureTable(): FeatureTable? {
    activeTable?.let { return it }
    synchronized(tableLoadLock) {
        activeTable?.let { return it }
        if (loadAttempted) return activeTable
        loadAttempted = true
        val loaded = try {
            parseBakedAsset(readClasspathResource(FEATURE_TABLE_RESOURCE))
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            tableLoadError = e
            null
        }
        activeTable = loaded
        return loaded
    }
}

/** Synchronous accessor for an already-loaded table (null before load). */
fun featureTable(): FeatureTable? = activeTable

/** Failure detail for diagnostics/tests (null while healthy). */
fun featureTableLoadError(): Throwable? = tableLoadError

/** Test/laboratory hook: drop the memoized table. */
fun resetFeatureTableForTests() {
    synchronized(tableLoadLock) {
        activeTable = null
        loadAttempted = false
        tableLoadError = null
    }
}

/** Test-only injection: pin a synthetic table (deterministic rung locks). */
fun setFeatureTableForTests(table: FeatureTable) {
    synchronized(tableLoadLock) {
        activeTable = table
        loadAttempted = true
        tableLoadError = null
    }
}

internal fun readClasspathResource(name: String): String {
    val stream = FeatureTable::class.java.classLoader.getResourceAsStream(name)
        ?: throw IllegalStateException("missing resource $name")
    return stream.use { it.readBytes().toString(Charsets.UTF_8) }
}

private fun parseBakedAsset(json: String): FeatureTable? {
    val root = Json.parseToJsonElement(json) as? JsonObject ?: return null
    val meta = root[META_KEY] as? JsonObject
    val version = (meta?.get("version") as? JsonPrimitive)?.content ?: "unknown"
    val bakedAt = (meta?.get("bakedAt") as? JsonPrimitive)?.content ?: "unknown"
    val rows = LinkedHashMap<String, BakedFeatures>(72_000)
    for ((key, element) in root) {
        if (key == META_KEY) continue
        val row = element as? JsonObject ?: continue
        val e = (row["e"] as? JsonPrimitive)?.content?.toDoubleOrNull()
        val v = (row["v"] as? JsonPrimitive)?.content?.toDoubleOrNull()
        val d = (row["d"] as? JsonPrimitive)?.content?.toDoubleOrNull()
        if (e == null || v == null || d == null) continue
        rows[key] = BakedFeatures(
            e = e,
            v = v,
            d = d,
            l = (row["l"] as? JsonPrimitive)?.content?.toDoubleOrNull(),
            t = (row["t"] as? JsonPrimitive)?.content?.toDoubleOrNull(),
            a = (row["a"] as? JsonPrimitive)?.content?.toDoubleOrNull(),
            s = (row["s"] as? JsonPrimitive)?.content?.toDoubleOrNull(),
            i = (row["i"] as? JsonPrimitive)?.content?.toDoubleOrNull(),
        )
    }
    return MapFeatureTable(version = version, bakedAt = bakedAt, rows = rows)
}

/**
 * Three-rung lookup, each rung normalized exactly like the bake script:
 *   1. recordingKey  — "normalized title|normalized primary artist"
 *   2. titleKey      — bare normalized title
 *   3. clusterKey    — decoration-stripped title
 */
fun lookupBakedFeatures(input: FeatureLookupInput): BakedFeatures? {
    val table = activeTable ?: return null
    val artist = (input.artist ?: "").trim()
    val title = (input.title ?: "").trim()
    if (title.isEmpty()) return null
    if (artist.isNotEmpty()) {
        val hit = table.get(recordingKeyOf(title, artist))
        if (hit != null) return hit
    }
    val bare = titleKeyOf(title)
    if (bare.isNotEmpty()) {
        val hit = table.get(bare)
        if (hit != null) return hit
    }
    val clustered = clusterTitleKeyOf(title)
    if (clustered.isNotEmpty() && clustered != bare) {
        val hit = table.get(clustered)
        if (hit != null) return hit
    }
    return null
}

fun lookupBakedFeatures(title: String?, artist: String?): BakedFeatures? =
    lookupBakedFeatures(FeatureLookupInput(title = title, artist = artist))

/** Baked hit → TrackFeatures at dataset confidence (source 'dataset'). */
fun bakedToTrackFeatures(baked: BakedFeatures): TrackFeatures = TrackFeatures(
    energy = baked.e,
    valence = baked.v,
    tempoClass = tempoFromClass(baked.e),
    confidence = Dataset.CONFIDENCE,
    source = FeatureSource.DATASET,
)
