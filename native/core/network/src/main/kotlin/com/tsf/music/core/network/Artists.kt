package com.tsf.music.core.network

import kotlinx.coroutines.CancellationException

import com.tsf.music.core.model.BoundedLruMap
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/**
 * Artist domain — exact port of `src/api/artists.ts` (A34).
 */

const val ARTIST_PHOTO_CACHE_CAP = 300

data class ArtistInfo(
    val name: String,
    val id: String? = null,
    val image: String? = null,
)

private val HOST_RE = Regex("^https://([^/]+)/")

fun sanitizeArtistImage(url: String?): String {
    if (url.isNullOrEmpty()) return ""
    val m = HOST_RE.find(url) ?: return ""
    if (m.groupValues[1] != "c.saavncdn.com") return ""
    if (!url.contains("/artists/")) return ""
    if (url.contains("artist-default") || url.contains("share-image")) return ""
    return url.replace("150x150", "500x500").replace("50x50", "500x500")
}

private data class SeedRow(val name: String, val id: String, val image: String)

private val SEED_ROWS = listOf(
    SeedRow("Arijit Singh", "459320", "https://c.saavncdn.com/artists/Arijit_Singh_004_20241118063717_500x500.jpg"),
    SeedRow("Diljit Dosanjh", "468245", "https://c.saavncdn.com/artists/Diljit_Dosanjh_005_20231025073054_500x500.jpg"),
    SeedRow("AP Dhillon", "681966", "https://c.saavncdn.com/artists/AP_Dhillon_004_20251023102150_500x500.jpg"),
    SeedRow("Shreya Ghoshal", "455130", "https://c.saavncdn.com/artists/Shreya_Ghoshal_007_20241101074144_500x500.jpg"),
    SeedRow("Pritam", "456323", "https://c.saavncdn.com/artists/Pritam_Chakraborty-20170711073326_500x500.jpg"),
    SeedRow("Badshah", "456863", "https://c.saavncdn.com/artists/Badshah_006_20241118064015_500x500.jpg"),
    SeedRow("A.R. Rahman", "456269", "https://c.saavncdn.com/artists/AR_Rahman_002_20210120084455_500x500.jpg"),
    SeedRow("Karan Aujla", "697691", "https://c.saavncdn.com/artists/Karan_Aujla_004_20260810121947_500x500.jpg"),
    SeedRow("Sonu Nigam", "455125", "https://c.saavncdn.com/artists/Sonu_Nigam_003_20260813182013_500x500.jpg"),
    SeedRow("Neha Kakkar", "464932", "https://c.saavncdn.com/artists/Neha_Kakkar_007_20241212115832_500x500.jpg"),
    SeedRow("Shubh", "14087974", "https://c.saavncdn.com/artists/Shubh_000_20220921112507_500x500.jpg"),
    SeedRow("DIVINE", "653605", "https://c.saavncdn.com/artists/DIVINE_006_20250911071442_500x500.jpg"),
    SeedRow("Tanishk Bagchi", "1595701", "https://c.saavncdn.com/artists/Tanishk_Bagchi_003_20260106115039_500x500.jpg"),
    SeedRow("Jubin Nautiyal", "881158", "https://c.saavncdn.com/artists/Jubin_Nautiyal_003_20231130204020_500x500.jpg"),
    SeedRow("KK", "455782", "https://c.saavncdn.com/artists/KK_500x500.jpg"),
    SeedRow("Sidhu Moose Wala", "3319750", "https://c.saavncdn.com/artists/Sidhu_Moose_Wala_004_20250617183705_500x500.jpg"),
    SeedRow("Guru Randhawa", "712878", "https://c.saavncdn.com/artists/Guru_Randhawa_004_20250701125845_500x500.jpg"),
    SeedRow("Yo Yo Honey Singh", "485956", "https://c.saavncdn.com/artists/Yo_Yo_Honey_Singh_004_20260811095253_500x500.jpg"),
    SeedRow("Raftaar", "458918", "https://c.saavncdn.com/artists/Raftaar_009_20230223100912_500x500.jpg"),
    SeedRow("Mohit Chauhan", "455124", "https://c.saavncdn.com/artists/Mohit_Chauhan_500x500.jpg"),
    SeedRow("Armaan Malik", "464656", "https://c.saavncdn.com/artists/Armaan_Malik_006_20260813132832_500x500.jpg"),
    SeedRow("Darshan Raval", "888127", "https://c.saavncdn.com/artists/Darshan_Raval_006_20250807060352_500x500.jpg"),
    SeedRow("Amit Trivedi", "457422", "https://c.saavncdn.com/artists/Amit_Trivedi_007_20241118063149_500x500.jpg"),
    SeedRow("Anuv Jain", "4878402", "https://c.saavncdn.com/artists/Anuv_Jain_001_20231206073013_500x500.jpg"),
    SeedRow("Prateek Kuhad", "1546334", "https://c.saavncdn.com/artists/Prateek_Kuhad_006_20260515064251_500x500.jpg"),
    SeedRow("Ritviz", "1970745", "https://c.saavncdn.com/artists/Ritviz_500x500.jpg"),
    SeedRow("Jasleen Royal", "742789", "https://c.saavncdn.com/artists/Jasleen_Royal_002_20230615091108_500x500.jpg"),
    SeedRow("B Praak", "788130", "https://c.saavncdn.com/artists/B_Praak_001_20191118112005_500x500.jpg"),
    SeedRow("Sachet-Parampara", "3623112", "https://c.saavncdn.com/artists/Sachet-Parampara_20190221095720_500x500.jpg"),
    SeedRow("Vishal & Shekhar", "459880", "https://c.saavncdn.com/artists/Vishal-Shekhar_20191130071357_500x500.jpg"),
    SeedRow("Shankar Mahadevan", "455275", "https://c.saavncdn.com/artists/Shankar_Mahadevan_500x500.jpg"),
    SeedRow("Udit Narayan", "455127", "https://c.saavncdn.com/artists/Udit_Narayan_004_20241029065120_500x500.jpg"),
    SeedRow("Kishore Kumar", "455144", "https://c.saavncdn.com/artists/Kishore_Kumar_500x500.jpg"),
    SeedRow("Lata Mangeshkar", "455109", "https://c.saavncdn.com/artists/Lata_Mangeshkar_004_20230623105323_500x500.jpg"),
    SeedRow("Asha Bhosle", "455166", "https://c.saavncdn.com/artists/Asha_Bhosle_002_20200212082318_500x500.jpg"),
    SeedRow("Alka Yagnik", "455120", "https://c.saavncdn.com/artists/Alka_Yagnik_002_20220314192930_500x500.jpg"),
    SeedRow("Kumar Sanu", "455142", "https://c.saavncdn.com/artists/Kumar_Sanu_500x500.jpg"),
    SeedRow("Hariharan", "455162", "https://c.saavncdn.com/artists/Hariharan_500x500.jpg"),
    SeedRow("Sunidhi Chauhan", "455129", "https://c.saavncdn.com/artists/Sunidhi_Chauhan_005_20250515061617_500x500.jpg"),
    SeedRow("Mithoon", "702592", "https://c.saavncdn.com/artists/Mithoon_002_20200908073735_500x500.jpg"),
    SeedRow("Pawan Singh", "456857", "https://c.saavncdn.com/artists/Pawan_Singh_003_20241119074737_500x500.jpg"),
    SeedRow("Neeti Mohan", "531639", "https://c.saavncdn.com/artists/Neeti_Mohan_009_20260821092757_500x500.jpg"),
    SeedRow("Shankar-Ehsaan-Loy", "455280", "https://c.saavncdn.com/artists/Shankar_Ehsaan_Loy_002_20231107064353_500x500.jpg"),
    SeedRow("Anu Malik", "456338", "https://c.saavncdn.com/artists/Anu_Malik_500x500.jpg"),
    SeedRow("Amaal Mallik", "743637", "https://c.saavncdn.com/artists/Amaal_Mallik_004_20260224065851_500x500.jpg"),
    SeedRow("Ravi Basrur", "697634", "https://c.saavncdn.com/artists/Ravi_Basrur_002_20221011072518_500x500.jpg"),
    SeedRow("Shreyas Puranik", "820935", "https://c.saavncdn.com/artists/Shreyas_Puranik_000_20211202121951_500x500.jpg"),
)

val ARTIST_SEEDS: List<ArtistInfo> = SEED_ROWS
    .map { ArtistInfo(name = it.name, id = it.id, image = it.image) }
    .filter { sanitizeArtistImage(it.image).isNotEmpty() }

data class ArtistCategory(val key: String, val label: String, val query: String)

val ARTIST_CATEGORIES: List<ArtistCategory> = listOf(
    ArtistCategory("bollywood", "Bollywood", "top hindi hits"),
    ArtistCategory("punjabi", "Punjabi", "punjabi hits"),
    ArtistCategory("hiphop", "Hip-Hop", "hindi rap gana"),
    ArtistCategory("romance", "Romance", "romantic hindi songs"),
    ArtistCategory("indie", "Indie", "indie india songs"),
    ArtistCategory("sufi", "Sufi", "sufi songs"),
    ArtistCategory("retro", "Retro", "old hindi songs"),
    ArtistCategory("pop", "Pop", "indian pop hits"),
)

fun cleanArtistName(raw: String): String {
    val a = decodeEntities(raw)
        .split(" feat")[0]
        .split(" ft.")[0]
        .split(",")[0]
        .trim()
    if (a.isEmpty() || a == "Unknown artist" || a.length > 26) return ""
    return a
}

private fun norm(s: String): String = s.lowercase().replace(Regex("[^a-z0-9]"), "")

suspend fun searchSaavnArtists(query: String, limit: Int = 24): List<ArtistInfo> {
    val out = ArrayList<ArtistInfo>()
    val seen = HashSet<String>()
    try {
        val data = saavnGet(
            mapOf(
                "__call" to "search.getResults",
                "q" to query,
                "p" to "1",
                "n" to maxOf(limit * 3, 40).toString(),
            ),
        )
        val results = ((data as? JsonObject)?.get("results") as? JsonArray)?.mapNotNull { it as? JsonObject }
            ?: emptyList()
        for (raw in results) {
            val am = raw.obj("more_info")?.obj("artistMap") ?: raw.obj("artistMap")
            val pa = (am?.get("primary_artists") as? JsonArray)?.firstOrNull() as? JsonObject
            val name = if (pa != null) cleanArtistName(pa.str("name") ?: "")
            else cleanArtistName(raw.str("subtitle") ?: "")
            if (name.isEmpty()) continue
            val k = norm(name)
            if (!seen.add(k)) continue
            out.add(
                ArtistInfo(
                    name = name,
                    id = pa?.get("id")?.strOrNull()?.takeIf { it.isNotEmpty() },
                    image = sanitizeArtistImage(pa?.str("image")).takeIf { it.isNotEmpty() },
                ),
            )
            if (out.size >= limit) break
        }
    } catch (t: Throwable) {
        if (t is CancellationException) throw t
        NetworkRuntime.bestEffortFailure("artist.searchAutocomplete", t)
    }
    return out
}

private val photoCache = BoundedLruMap<String, String>(ARTIST_PHOTO_CACHE_CAP)

suspend fun getArtistPhoto(artistId: String?): String {
    if (artistId.isNullOrEmpty()) return ""
    val cached = photoCache.get(artistId)
    if (cached != null) return cached
    var url = ""
    try {
        val data = saavnGet(
            mapOf("__call" to "artist.getArtistPageDetails", "artistId" to artistId, "n_song" to "1"),
        ) as? JsonObject
        url = sanitizeArtistImage(data?.str("image"))
    } catch (t: Throwable) {
        if (t is CancellationException) throw t
        NetworkRuntime.bestEffortFailure("artist.photo", t)
    }
    photoCache.set(artistId, url)
    return url
}

private val nameToSeed = ARTIST_SEEDS.associateBy { norm(it.name) }

private data class DeepScan(val image: String, val id: String? = null)

private suspend fun deepScanArtist(name: String): DeepScan {
    var image = ""
    var id: String? = null
    try {
        val data = saavnGet(
            mapOf("__call" to "search.getResults", "q" to name, "p" to "1", "n" to "40"),
        )
        val results = ((data as? JsonObject)?.get("results") as? JsonArray)?.mapNotNull { it as? JsonObject }
            ?: emptyList()
        for (raw in results) {
            val am = raw.obj("more_info")?.obj("artistMap") ?: raw.obj("artistMap") ?: continue
            val pools = listOf(am["primary_artists"], am["featured_artists"])
            for (pool in pools) {
                val arr = pool as? JsonArray ?: continue
                for (e in arr) {
                    val a = e as? JsonObject ?: continue
                    if (norm(a.str("name") ?: "") != norm(name)) continue
                    if (image.isEmpty()) image = sanitizeArtistImage(a.str("image"))
                    if (id == null && !a["id"]?.strOrNull().isNullOrEmpty()) id = a["id"]?.strOrNull()
                    if (image.isNotEmpty() && id != null) return DeepScan(image, id)
                }
            }
        }
    } catch (t: Throwable) {
        if (t is CancellationException) throw t
        NetworkRuntime.bestEffortFailure("artist.deepScan", t)
    }
    return DeepScan(image, id)
}

private suspend fun autocompleteArtistImage(name: String): String {
    return try {
        val data = saavnGet(mapOf("__call" to "autocomplete.get", "query" to name)) as? JsonObject
        val list = (data?.obj("artists")?.get("data") as? JsonArray)?.mapNotNull { it as? JsonObject } ?: emptyList()
        val hit = list.firstOrNull { norm(it.str("title") ?: "") == norm(name) }
        if (hit != null) sanitizeArtistImage(hit.str("image")) else ""
    } catch (caught: Throwable) {
        if (caught is CancellationException) throw caught
        ""
    }
}

private val namePhotoCache = BoundedLruMap<String, String>(ARTIST_PHOTO_CACHE_CAP)

suspend fun lookupArtistPhoto(name: String): String {
    if (name.trim().isEmpty()) return ""
    val primary = name.split(",")[0].trim()
    val cacheKey = norm(primary)
    val memo = namePhotoCache.get(cacheKey)
    if (memo != null) return memo
    val seed = nameToSeed[cacheKey]
    if (seed?.image != null && seed.image.isNotEmpty()) {
        namePhotoCache.set(cacheKey, seed.image)
        return seed.image
    }
    val scan = deepScanArtist(primary)
    var photo = scan.image
    if (photo.isEmpty() && !scan.id.isNullOrEmpty()) photo = getArtistPhoto(scan.id)
    if (photo.isEmpty()) photo = autocompleteArtistImage(primary)
    namePhotoCache.set(cacheKey, photo)
    return photo
}

fun clearArtistCachesForTests() {
    photoCache.clear()
    namePhotoCache.clear()
}
