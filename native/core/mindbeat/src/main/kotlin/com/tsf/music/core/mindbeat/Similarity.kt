package com.tsf.music.core.mindbeat

import com.tsf.music.core.model.Track
import java.util.Locale
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * TAG-OVERLAP SIMILARITY (Phase 6) + BAR 5 E4M3 QUANTIZED FEATURE SPACE,
 * ported verbatim from `src/ai/core/similarity.ts`.
 *
 * Every track gets a lazy tag vector of five dimensions: artist (primary
 * normalized), genre, language, era, mood. A candidate must share ≥2
 * dimensions; artist is down-weighted 0.3×; one artist may contribute at
 * most 2 picks. The bounded v5.3.0 quantized vector adds a deterministic
 * E4M3 cosine tie-break only when ALL six columns are present.
 */

// ── V5.3.0 BAR 5 — FLOAT8-E4M3 QUANTIZATION ────────────────────────────

private const val E4M3_MAX_NORMAL = 480.0
private const val E4M3_MIN_SUBNORMAL = 1.0 / 512.0 // 2^-9
private const val E4M3_MIN_NORMAL = 1.0 / 64.0 // 2^-6

/**
 * Float8-E4M3 encode (1 sign · 4 exp bits, bias 7 · 3 mantissa bits).
 * This variant reserves no NaN code: the full grid is numeric and max
 * normal 0x7f = 480. Off-grid values round to the nearest grid point.
 */
fun quantizeE4M3(v: Double): Int {
    val x = minOf(E4M3_MAX_NORMAL, maxOf(-E4M3_MAX_NORMAL, v))
    // -0.0 must keep its sign bit (code 0x80 round-trips).
    val negativeZero = x == 0.0 && 1.0 / x < 0.0
    val sign = if (x < 0.0 || negativeZero) 0x80 else 0
    val a = abs(x)
    if (a < E4M3_MIN_SUBNORMAL) return sign
    if (a < E4M3_MIN_NORMAL) {
        // Subnormal binade: value = (m/8)·2^-6, step 2^-9.
        val m = Math.round(a / E4M3_MIN_SUBNORMAL).toInt()
        if (m > 7) return sign or (1 shl 3)
        return sign or m
    }
    // Normal values >= 2^-6 are all ordinary doubles: getExponent is exact floor(log2(a)).
    var e = Math.getExponent(a) + 7
    if (e > 15) return sign or 0x7f
    var m = Math.round((a / 2.0.pow(e - 7) - 1.0) * 8.0).toInt()
    if (m > 7) {
        e += 1
        m = 0
        if (e > 15) return sign or 0x7f
    }
    return sign or (e shl 3) or m
}

/** Float8-E4M3 decode — exact dyadic rational for every grid code. */
fun dequantizeE4M3(code: Int): Double {
    val sign = if (code and 0x80 != 0) -1.0 else 1.0
    val e = (code ushr 3) and 0x0f
    val m = code and 0x07
    if (e == 0) return sign * (m / 8.0) * 2.0.pow(-6) // subnormal (0 when m=0)
    return sign * 2.0.pow(e - 7) * (1.0 + m / 8.0)
}

/**
 * The quantized six-feature vector [e, v, d, a, s, i], one E4M3 byte per
 * dimension. Null when ANY column is absent or non-finite.
 */
fun quantizedFeatureVector(
    e: Double? = null,
    v: Double? = null,
    d: Double? = null,
    a: Double? = null,
    s: Double? = null,
    i: Double? = null,
): List<Int>? {
    if (e == null || v == null || d == null || a == null || s == null || i == null) return null
    if (!e.isFinite() || !v.isFinite() || !d.isFinite() || !a.isFinite() || !s.isFinite() || !i.isFinite()) {
        return null
    }
    return listOf(
        quantizeE4M3(e),
        quantizeE4M3(v),
        quantizeE4M3(d),
        quantizeE4M3(a),
        quantizeE4M3(s),
        quantizeE4M3(i),
    )
}

/** Baked row → quantized vector only when all six columns ride the row. */
fun quantizedFeatureVector(baked: BakedFeatures?): List<Int>? {
    if (baked == null) return null
    return quantizedFeatureVector(
        e = baked.e,
        v = baked.v,
        d = baked.d,
        a = baked.a,
        s = baked.s,
        i = baked.i,
    )
}

/** Cosine over two quantized vectors (dequantize-then-dot; 0 when norm is 0). */
fun quantizedCosine(a: List<Int>, b: List<Int>): Double {
    if (a.size != b.size || a.isEmpty()) return 0.0
    var dot = 0.0
    var na = 0.0
    var nb = 0.0
    for (idx in a.indices) {
        val x = dequantizeE4M3(a[idx])
        val y = dequantizeE4M3(b[idx])
        dot += x * y
        na += x * x
        nb += y * y
    }
    if (na <= 0.0 || nb <= 0.0) return 0.0
    return dot / sqrt(na * nb)
}

// ── TAG VECTORS ────────────────────────────────────────────────────────

enum class TagDim(val wire: String) {
    ARTIST("artist"),
    GENRE("genre"),
    LANGUAGE("language"),
    ERA("era"),
    MOOD("mood"),
}

data class TagVector(
    val artist: String,
    val genre: String? = null,
    val language: String? = null,
    val era: String? = null,
    val mood: String,
)

private val CREDIT_SPLIT = Regex(""",|&""")
private val WHITESPACE = Regex("""\s+""")

/** The primary artist of a possibly comma/ampersand-joined credit string. */
fun primaryArtistOf(artist: String?): String {
    val first = (artist ?: "").split(CREDIT_SPLIT)[0].trim()
    return WHITESPACE.replace(first.lowercase(Locale.ROOT), " ")
}

/** The lazy tag vector for one track (all lookups local + instant). */
fun tagVectorOf(track: Track): TagVector {
    val feats = estimateFeatures(artist = track.artist, title = track.title, album = track.album)
    val year = track.year
    return TagVector(
        artist = primaryArtistOf(track.artist),
        genre = track.genre?.lowercase(Locale.ROOT)?.trim()?.takeIf { it.isNotEmpty() },
        language = track.language?.lowercase(Locale.ROOT)?.trim()?.takeIf { it.isNotEmpty() },
        era = if (year != null && year != 0) eraOf(year) else null,
        mood = moodLabel(feats.energy, feats.valence),
    )
}

private fun dimWeight(dim: TagDim): Double =
    if (dim == TagDim.ARTIST) SimilarityConfig.ARTIST_TAG_WEIGHT else 1.0

private fun dimValue(dim: TagDim, tags: TagVector): String? = when (dim) {
    TagDim.ARTIST -> tags.artist
    TagDim.GENRE -> tags.genre
    TagDim.LANGUAGE -> tags.language
    TagDim.ERA -> tags.era
    TagDim.MOOD -> tags.mood
}

/** Count + list the shared dimensions between two vectors. */
fun sharedDims(a: TagVector, b: TagVector): List<TagDim> {
    val out = mutableListOf<TagDim>()
    if (a.artist.isNotEmpty() && b.artist.isNotEmpty() && a.artist == b.artist) out.add(TagDim.ARTIST)
    if (!a.genre.isNullOrEmpty() && !b.genre.isNullOrEmpty() && a.genre == b.genre) out.add(TagDim.GENRE)
    if (!a.language.isNullOrEmpty() && !b.language.isNullOrEmpty() && a.language == b.language) {
        out.add(TagDim.LANGUAGE)
    }
    if (!a.era.isNullOrEmpty() && !b.era.isNullOrEmpty() && a.era == b.era) out.add(TagDim.ERA)
    if (a.mood.isNotEmpty() && b.mood.isNotEmpty() && a.mood == b.mood) out.add(TagDim.MOOD)
    return out
}

data class SoundAlikeCandidate(
    val track: Track,
    val tags: TagVector,
    val qvec: List<Int>? = null,
)

data class SoundAlikePick(
    val track: Track,
    val score: Double,
    val dims: List<TagDim>,
)

private class ScoredEntry(
    val poolIndex: Int,
    val track: Track,
    val score: Double,
    val dims: List<TagDim>,
)

/**
 * Rank a bounded candidate pool against the seed. Deterministic: score
 * desc → E4M3 quantized cosine desc when both sides carry a qvec → track
 * id asc. Per-artist cap 2, and rows must share ≥2 dimensions.
 */
fun rankSoundAlike(
    seedTags: TagVector,
    pool: List<SoundAlikeCandidate>,
    count: Int,
    seedQvec: List<Int>? = null,
): List<SoundAlikePick> {
    if (pool.isEmpty() || count <= 0) return emptyList()
    val dims = listOf(TagDim.ARTIST, TagDim.GENRE, TagDim.LANGUAGE, TagDim.ERA, TagDim.MOOD)

    // Inverted index over THIS pool only — tag → candidate indices.
    val index = HashMap<String, MutableList<Int>>()
    pool.forEachIndexed { i, candidate ->
        for (dim in dims) {
            val value = dimValue(dim, candidate.tags)?.takeIf { it.isNotEmpty() } ?: continue
            index.getOrPut("${dim.wire}=$value") { mutableListOf() }.add(i)
        }
    }

    // Seed's posting lists → candidate → shared dims.
    val shared = LinkedHashMap<Int, MutableList<TagDim>>()
    for (dim in dims) {
        val value = dimValue(dim, seedTags)?.takeIf { it.isNotEmpty() } ?: continue
        val postings = index["${dim.wire}=$value"] ?: continue
        for (i in postings) {
            shared.getOrPut(i) { mutableListOf() }.add(dim)
        }
    }

    val scored = mutableListOf<ScoredEntry>()
    for ((i, sharedList) in shared) {
        if (sharedList.size < SimilarityConfig.MIN_SHARED_TAGS) continue
        val score = sharedList.sumOf { dimWeight(it) }
        scored.add(ScoredEntry(i, pool[i].track, score, sharedList.toList()))
    }

    // BAR 5 — quantized-cosine tie-break map (only when both sides carry qvec).
    val cos = HashMap<Int, Double>()
    if (seedQvec != null) {
        pool.forEachIndexed { i, candidate ->
            val q = candidate.qvec
            if (q != null && q.size == seedQvec.size) {
                cos[i] = quantizedCosine(seedQvec, q)
            }
        }
    }
    val firstIndexByTrackId = HashMap<String, Int>()
    pool.forEachIndexed { i, candidate -> firstIndexByTrackId.putIfAbsent(candidate.track.id, i) }

    val sorted = scored.sortedWith { a, b ->
        if (a.score != b.score) return@sortedWith b.score.compareTo(a.score)
        val ia = firstIndexByTrackId[a.track.id] ?: a.poolIndex
        val ib = firstIndexByTrackId[b.track.id] ?: b.poolIndex
        val ca = cos[ia]
        val cb = cos[ib]
        if (ca != null && cb != null && ca != cb) return@sortedWith cb.compareTo(ca)
        a.track.id.compareTo(b.track.id)
    }

    val perArtist = HashMap<String, Int>()
    val out = mutableListOf<SoundAlikePick>()
    for (entry in sorted) {
        if (out.size >= count) break
        val artist = primaryArtistOf(entry.track.artist)
        val n = perArtist[artist] ?: 0
        if (n >= SimilarityConfig.PER_ARTIST_CAP) continue
        perArtist[artist] = n + 1
        out.add(SoundAlikePick(track = entry.track, score = entry.score, dims = entry.dims))
    }
    return out
}

/** Bounded sound-alike cache (7-day TTL, one seed key at a time). */
data class SoundAlikeCacheEntry(
    val seedKey: String,
    val at: Long,
    val tracks: List<Track>,
)

class SoundAlikeCache(private val clock: () -> Long = { System.currentTimeMillis() }) {
    private var entry: SoundAlikeCacheEntry? = null

    fun get(seedKey: String, count: Int): List<Track>? {
        val current = entry ?: return null
        if (current.seedKey != seedKey) return null
        if (clock() - current.at > SimilarityConfig.CACHE_DAYS * 86_400_000L) return null
        if (count <= 0) return emptyList()
        return current.tracks.take(count)
    }

    fun put(seedKey: String, tracks: List<Track>) {
        if (tracks.isEmpty()) return
        entry = SoundAlikeCacheEntry(seedKey, clock(), tracks.toList())
    }

    fun clear() {
        entry = null
    }

    fun peek(): SoundAlikeCacheEntry? = entry
}
