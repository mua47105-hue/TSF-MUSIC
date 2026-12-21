package com.tsf.music.core.mindbeat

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
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Reverse of the export encoder's `profileJson` shape so the Android app can
 * persist `MindbeatTrust`'s profile snapshot in `TsfStore` KV across restarts
 * without a second profile format.
 */
fun tasteProfileFromJson(raw: String): TasteProfile =
    tasteProfileFromObject(Json.parseToJsonElement(raw).jsonObject)

fun tasteProfileFromObject(obj: JsonObject): TasteProfile {
    val proxy = obj.objOrNull("proxy")
    val energyPref = proxy?.objOrNull("energyPref")
    val valencePref = proxy?.objOrNull("valencePref")
    val tempo = proxy?.objOrNull("tempoDist")
    return TasteProfile(
        builtAt = obj.long("builtAt"),
        sessionCount = obj.int("sessionCount"),
        artists = obj.affinityMap("artists"),
        genres = obj.affinityMap("genres"),
        languages = obj.affinityMap("languages"),
        eras = obj.affinityMap("eras"),
        proxy = ProxyStats(
            energyPref = PreferenceMoment(energyPref?.dbl("mean") ?: 0.0, energyPref?.dbl("std") ?: 0.0),
            valencePref = PreferenceMoment(valencePref?.dbl("mean") ?: 0.0, valencePref?.dbl("std") ?: 0.0),
            tempoDist = TempoDist(tempo?.dbl("slow") ?: 0.0, tempo?.dbl("mid") ?: 0.0, tempo?.dbl("fast") ?: 0.0),
        ),
        daypart = LinkedHashMap<String, BlockCell>().apply {
            obj.objOrNull("daypart")?.forEach { (key, value) ->
                val cell = value as? JsonObject ?: return@forEach
                put(
                    key,
                    BlockCell(
                        artistWeights = cell.numberMap("artistWeights").toMutableMap(),
                        genreWeights = cell.numberMap("genreWeights").toMutableMap(),
                        energyMean = cell.dbl("energyMean"),
                        energyStd = cell.dbl("energyStd"),
                        valenceMean = cell.dbl("valenceMean"),
                        valenceStd = cell.dbl("valenceStd"),
                        sessionCount = cell.int("sessionCount"),
                    ),
                )
            }
        },
        activities = activityMap(obj.objOrNull("activities")),
        skipProfiles = LinkedHashMap<String, SkipProfileEntry>().apply {
            obj.objOrNull("skipProfiles")?.forEach { (key, value) ->
                val row = value as? JsonObject ?: return@forEach
                put(
                    key,
                    SkipProfileEntry(
                        buckets = (row["buckets"] as? JsonArray)
                            ?.mapNotNull { (it as? JsonPrimitive)?.intOrNull }
                            ?.toMutableList()
                            ?: mutableListOf(),
                        listens = row.int("listens"),
                    ),
                )
            }
        },
        coplayTracks = obj.nestedNumberMap("coplayTracks"),
        coplayArtists = obj.nestedNumberMap("coplayArtists"),
        flowTracks = obj.nestedNumberMap("flowTracks"),
        clusters = Clusters(
            artistClusters = ((obj.objOrNull("clusters")?.get("artistClusters") as? JsonArray) ?: JsonArray(emptyList()))
                .mapNotNull { element ->
                    val c = element as? JsonObject ?: return@mapNotNull null
                    ArtistCluster(
                        id = c.str("id"),
                        label = c.str("label"),
                        artistIds = (c["artistIds"] as? JsonArray)
                            ?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
                            ?: emptyList(),
                    )
                }
                .toMutableList(),
            moodCells = ((obj.objOrNull("clusters")?.get("moodCells") as? JsonArray) ?: JsonArray(emptyList()))
                .mapNotNull { element ->
                    val c = element as? JsonObject ?: return@mapNotNull null
                    MoodCell(
                        id = c.str("id"),
                        label = c.str("label"),
                        energyCenter = c.dbl("energyCenter"),
                        valenceCenter = c.dbl("valenceCenter"),
                        trackIds = (c["trackIds"] as? JsonArray)
                            ?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
                            ?: emptyList(),
                    )
                }
                .toMutableList(),
        ),
        exploration = obj.objOrNull("exploration")?.let { e ->
            ExplorationState(
                epsilon = e.dbl("epsilon"),
                noveltyServed = e.int("noveltyServed"),
                noveltyConverted = e.int("noveltyConverted"),
                lastScheduleTs = e.long("lastScheduleTs"),
                crossLanguageStreak = e.int("crossLanguageStreak"),
            )
        } ?: emptyProfile(0).exploration,
        corrections = obj.objOrNull("corrections")?.let(::correctionsFromObject) ?: Corrections(),
        boundaries = obj.objOrNull("boundaries")?.let { b ->
            Boundaries(
                weekday = boundaryMap(b.objOrNull("weekday")),
                weekend = boundaryMap(b.objOrNull("weekend")),
            )
        } ?: Boundaries(),
    )
}

fun correctionsToJsonString(corrections: Corrections): String =
    Json.encodeToString(JsonObject.serializer(), correctionsToObject(corrections))

fun correctionsToObject(corrections: Corrections): JsonObject = buildJsonObject {
    putJsonArray("mutedArtists") { for (a in corrections.mutedArtists) add(JsonPrimitive(a)) }
    putJsonArray("mutedTracks") { for (t in corrections.mutedTracks) add(JsonPrimitive(t)) }
    putJsonObject("boosts") { for ((k, v) in corrections.boosts) put(k, v) }
    putJsonArray("wrongLabels") { for (w in corrections.wrongLabels) add(JsonPrimitive(w)) }
}

fun correctionsFromJsonString(raw: String): Corrections =
    correctionsFromObject(Json.parseToJsonElement(raw).jsonObject)

fun correctionsFromObject(obj: JsonObject): Corrections = Corrections(
    mutedArtists = stringList(obj["mutedArtists"]).toMutableList(),
    mutedTracks = stringList(obj["mutedTracks"]).toMutableList(),
    boosts = obj.numberMap("boosts").toMutableMap(),
    wrongLabels = stringList(obj["wrongLabels"]).toMutableList(),
)

private fun stringList(element: JsonElement?): List<String> =
    (element as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content } ?: emptyList()

private fun JsonObject.affinityMap(key: String): MutableMap<String, AffinityEntry> {
    val out = LinkedHashMap<String, AffinityEntry>()
    objOrNull(key)?.forEach { (name, value) ->
        val entry = value as? JsonObject ?: return@forEach
        out[name] = AffinityEntry(
            w = entry.dbl("w"),
            lastEventTs = entry.long("lastEventTs"),
            evidenceCount = entry.int("evidenceCount"),
            source = AffinitySource.entries.firstOrNull { it.wire == entry.str("source") }
                ?: AffinitySource.ORGANIC,
        )
    }
    return out
}

private fun JsonObject.numberMap(key: String): Map<String, Double> {
    val out = LinkedHashMap<String, Double>()
    objOrNull(key)?.forEach { (name, value) ->
        val d = (value as? JsonPrimitive)?.doubleOrNull
        if (d != null) out[name] = d
    }
    return out
}

private fun JsonObject.nestedNumberMap(key: String): MutableMap<String, MutableMap<String, Double>> {
    val out = LinkedHashMap<String, MutableMap<String, Double>>()
    objOrNull(key)?.forEach { (name, value) ->
        val inner = value as? JsonObject ?: return@forEach
        val map = LinkedHashMap<String, Double>()
        inner.forEach { (k, v) ->
            val d = (v as? JsonPrimitive)?.doubleOrNull
            if (d != null) map[k] = d
        }
        out[name] = map
    }
    return out
}

private fun activityMap(obj: JsonObject?): MutableMap<String, Map<String, Any?>> {
    val out = LinkedHashMap<String, Map<String, Any?>>()
    obj?.forEach { (key, value) ->
        val nested = jsonToAny(value) as? Map<*, *> ?: emptyMap<Any?, Any?>()
        out[key] = nested.entries.associate { it.key.toString() to it.value }
    }
    return out
}

private fun boundaryMap(obj: JsonObject?): MutableMap<BlockName, Int> {
    val out = LinkedHashMap<BlockName, Int>()
    obj?.forEach { (name, value) ->
        val block = BlockName.fromWire(name) ?: return@forEach
        out[block] = (value as? JsonPrimitive)?.intOrNull ?: 0
    }
    return out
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
    is JsonObject -> element.mapValues { (_, v) -> jsonToAny(v) }
    is JsonArray -> element.map(::jsonToAny)
}

private fun JsonObject.objOrNull(key: String): JsonObject? = this[key] as? JsonObject
private fun JsonObject.str(key: String): String =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: ""
private fun JsonObject.long(key: String): Long = (this[key] as? JsonPrimitive)?.longOrNull ?: 0L
private fun JsonObject.int(key: String): Int = (this[key] as? JsonPrimitive)?.intOrNull ?: 0
private fun JsonObject.dbl(key: String): Double = (this[key] as? JsonPrimitive)?.doubleOrNull ?: 0.0
