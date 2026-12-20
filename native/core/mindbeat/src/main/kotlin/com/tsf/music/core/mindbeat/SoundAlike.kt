package com.tsf.music.core.mindbeat

import com.tsf.music.core.model.ReasonCode
import com.tsf.music.core.model.SafetyFilter
import com.tsf.music.core.model.Track
import kotlinx.coroutines.CancellationException
import java.text.Normalizer
import java.util.Locale
import kotlin.math.abs

/**
 * PHASE 6 — THE SOUND-ALIKE FACADE (pool assembly + reconcile-before-rank
 * + 7-day cache), ported from `buildSoundAlike` / `soundAlike` in
 * `src/ai/mindbeat.ts`.
 *
 * The pure ranker lives in `Similarity.kt`. This file owns the bounded
 * candidate pool (30 seed-artist + 4×16 neighborhood + 40 genre, hard cap
 * 120), the pre-rank hygiene pipeline (`filterClean(reconcile(pool))`),
 * and the one-seed seven-day cache.
 */

private val SOUND_ALIKE_CREDIT_SPLIT = Regex(",|&")
private val RECONCILE_CREDIT_SPLIT = Regex(",|&|\\bfeat\\.?\\b|\\bft\\.?\\b", RegexOption.IGNORE_CASE)
private val RECONCILE_ATTRIBUTION_NOISE = Regex(
    "\\s*[(\\[]\\s*(?:from\\s+[\"'][^)\"']{0,60}[\"']|feat\\.?\\s|ft\\.?\\s|with\\s|original motion picture[^)\\]]{0,40}|ost\\s)[^)\\]]*[)\\]]",
    RegexOption.IGNORE_CASE,
)
private val RECONCILE_DIACRITICS = Regex("[\\u0300-\\u036f]")
private val RECONCILE_NON_ALNUM = Regex("[^a-z0-9]+")

private fun splitPrimaryCredit(artist: String?): String =
    (artist ?: "").split(SOUND_ALIKE_CREDIT_SPLIT).firstOrNull()?.trim() ?: ""

private fun reconcileNfkdStrip(s: String): String =
    Normalizer.normalize(s, Normalizer.Form.NFKD).replace(RECONCILE_DIACRITICS, "")

private fun reconcileNormTitle(s: String): String =
    reconcileNfkdStrip(s.replace(RECONCILE_ATTRIBUTION_NOISE, " "))
        .lowercase(Locale.ROOT)
        .replace(RECONCILE_NON_ALNUM, "")
        .take(80)

private fun reconcileNormSeg(s: String): String =
    reconcileNfkdStrip(s)
        .lowercase(Locale.ROOT)
        .replace(RECONCILE_NON_ALNUM, "")
        .take(80)

private fun recordingPrimaryArtistOf(track: Track): String {
    val full = track.artistsFull
    val src = if (!full.isNullOrEmpty()) full[0] else track.artist
    return (src.split(RECONCILE_CREDIT_SPLIT).firstOrNull() ?: "").trim()
}

private fun recordingTitleKeyOf(track: Track): String = reconcileNormTitle(track.title)

private fun creditSetOf(track: Track): Set<String> {
    val full = track.artistsFull
    val src: List<String> = when {
        !full.isNullOrEmpty() -> full
        track.artist.isNotBlank() -> listOf(track.artist)
        else -> emptyList()
    }
    val out = linkedSetOf<String>()
    for (raw in src) {
        for (seg in raw.split(RECONCILE_CREDIT_SPLIT)) {
            val n = reconcileNormSeg(seg.trim())
            if (n.isNotEmpty()) out.add(n)
        }
    }
    return out
}

private fun nestedCredits(a: Set<String>, b: Set<String>): Boolean {
    if (a.isEmpty() || b.isEmpty()) return false
    val (small, big) = if (a.size <= b.size) a to b else b to a
    return small.all { big.contains(it) }
}

private fun sameCredits(
    a: Set<String>,
    b: Set<String>,
    primaryA: String,
    primaryB: String,
): Boolean {
    if (!nestedCredits(a, b)) return false
    if (a.size != b.size) {
        val aSmaller = a.size <= b.size
        val small = if (aSmaller) a else b
        if (small.size == 1) {
            val lone = small.first()
            val primaryBig = if (aSmaller) primaryB else primaryA
            if (primaryBig.isNotEmpty() && reconcileNormSeg(primaryBig) != lone) return false
        }
    }
    return true
}

private fun countTwins(a: Long?, b: Long?): Boolean {
    if (a == null || b == null) return false
    return a >= 100_000L && b >= 100_000L && abs(a - b) <= 1000L
}

/**
 * Order-preserving recording reconciliation for the sound-alike pool
 * (house law ⑨ / BAR 1.4 — same algorithm as `src/api/recording.ts`'s
 * `reconcileRecordings`, self-contained inside the pure mindbeat module).
 */
fun reconcileSoundAlikeRecordings(tracks: List<Track>): List<Track> {
    data class Kept(val credits: Set<String>, val primary: String, val plays: Long?)
    val buckets = HashMap<String, MutableList<Kept>>()
    val out = ArrayList<Track>(tracks.size)
    for (t in tracks) {
        val title = recordingTitleKeyOf(t)
        if (title.isEmpty()) {
            out.add(t)
            continue
        }
        val credits = creditSetOf(t)
        val primary = recordingPrimaryArtistOf(t)
        var drop = false
        for (kept in buckets[title] ?: emptyList()) {
            if (!nestedCredits(kept.credits, credits)) continue
            if (sameCredits(kept.credits, credits, kept.primary, primary)) {
                drop = true
                break
            }
            if (countTwins(kept.plays, t.playCount)) {
                drop = true
                break
            }
        }
        if (drop) continue
        buckets.getOrPut(title) { mutableListOf() }.add(Kept(credits, primary, t.playCount))
        out.add(t)
    }
    return out
}

/** The catalog seams the pool builder needs (injected in tests, wired in the facade later). */
data class SoundAlikeCatalog(
    val artistTracks: suspend (artist: String, limit: Int) -> List<Track>,
    val search: suspend (query: String, limit: Int) -> List<Track>,
)

/** The seed's cache/identity key: recording key of title + primary artist, else track id. */
fun soundAlikeSeedKey(seed: Track): String {
    val key = recordingKeyOf(seed.title, seed.artist.split(SOUND_ALIKE_CREDIT_SPLIT)[0].trim())
    return key.ifEmpty { seed.id }
}

/**
 * Assemble the bounded raw candidate pool exactly as the facade does:
 * seed artist (30) → profile top artists (up to four × 16, stopping once
 * the pool reaches poolMin 60) → genre search (40), with id/seed dedupe
 * and a hard poolMax 120 backstop.
 */
suspend fun buildSoundAlikePool(
    seed: Track,
    catalog: SoundAlikeCatalog,
    topArtistNames: List<String> = emptyList(),
    onPoolError: (stage: String, error: Throwable) -> Unit = { _, _ -> },
): List<Track> {
    val pool = ArrayList<Track>(SimilarityConfig.POOL_MAX)
    fun push(t: Track) {
        if (pool.size >= SimilarityConfig.POOL_MAX) return
        if (t.id == seed.id || t.id == "saavn-${seed.saavnId ?: ""}") return
        if (pool.any { it.id == t.id }) return
        pool.add(t)
    }
    try {
        val seedArtist = splitPrimaryCredit(seed.artist)
        if (seedArtist.isNotEmpty()) {
            catalog.artistTracks(seedArtist, 30).forEach(::push)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        onPoolError("seedArtist", e)
    }
    try {
        for (artist in topArtistNames.take(4)) {
            if (pool.size >= SimilarityConfig.POOL_MIN) break
            catalog.artistTracks(artist, 16).forEach(::push)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        onPoolError("neighborhood", e)
    }
    try {
        val genre = seed.genre
        if (!genre.isNullOrEmpty() && pool.size < SimilarityConfig.POOL_MAX) {
            catalog.search("$genre songs", 40).forEach(::push)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        onPoolError("genre", e)
    }
    return pool
}

/**
 * Build the full "sounds like" list: pool → `filterClean(reconcile(pool))`
 * BEFORE ranking (BAR 1.4) → seed-key filter → tag/quantized candidates →
 * rankSoundAlike → reason decoration.
 */
suspend fun buildSoundAlike(
    seed: Track,
    count: Int = 8,
    catalog: SoundAlikeCatalog,
    topArtistNames: List<String> = emptyList(),
    seedKey: String = soundAlikeSeedKey(seed),
    onPoolError: (stage: String, error: Throwable) -> Unit = { _, _ -> },
    filterClean: (List<Track>) -> List<Track> = { SafetyFilter.filterClean(it) },
    reconcile: (List<Track>) -> List<Track> = { reconcileSoundAlikeRecordings(it) },
    disabled: Boolean = false,
): List<Track> {
    if (disabled) return emptyList()
    val pool = buildSoundAlikePool(seed, catalog, topArtistNames, onPoolError)
    if (pool.isEmpty()) return emptyList()

    // Law ⑨ — safety + one row per recording BEFORE ranking (BAR 1.4).
    val clean = filterClean(reconcile(pool))
    val seedTags = tagVectorOf(seed)
    val seedQvec = quantizedFeatureVector(lookupBakedFeatures(seed.title, seed.artist))
    val candidates = clean
        .filter { t ->
            val key = recordingKeyOf(t.title, t.artist.split(SOUND_ALIKE_CREDIT_SPLIT)[0].trim())
            key.ifEmpty { t.id } != seedKey
        }
        .map { t ->
            SoundAlikeCandidate(
                track = t,
                tags = tagVectorOf(t),
                qvec = quantizedFeatureVector(lookupBakedFeatures(t.title, t.artist)),
            )
        }
    val picks = rankSoundAlike(seedTags, candidates, count, seedQvec)
    val seedArtist = splitPrimaryCredit(seed.artist)
    return picks.map { pick ->
        pick.track.copy(
            isRecommended = true,
            reasonCode = ReasonCode.SOUND_ALIKE.wire,
            reason = reasonLine(ReasonCode.SOUND_ALIKE, seedArtist),
        )
    }
}

/**
 * Stateful sound-alike service: one-seed cache with a 7-day TTL, plus the
 * kill-switch seam. Mirrors the facade's `soundAlike(seed, count)`.
 */
class SoundAlikeEngine(
    private val catalog: SoundAlikeCatalog,
    private val topArtists: () -> List<String> = { emptyList() },
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val enabled: () -> Boolean = { true },
    private val onPoolError: (stage: String, error: Throwable) -> Unit = { _, _ -> },
    private val filterClean: (List<Track>) -> List<Track> = { SafetyFilter.filterClean(it) },
    private val reconcile: (List<Track>) -> List<Track> = { reconcileSoundAlikeRecordings(it) },
) {
    private val cache = SoundAlikeCache(clock)

    suspend fun soundAlike(seed: Track, count: Int = 8): List<Track> {
        if (!enabled()) return emptyList()
        val seedKey = soundAlikeSeedKey(seed)
        cache.get(seedKey, count)?.let { return it }
        val tracks = buildSoundAlike(
            seed = seed,
            count = count,
            catalog = catalog,
            topArtistNames = topArtists(),
            seedKey = seedKey,
            onPoolError = onPoolError,
            filterClean = filterClean,
            reconcile = reconcile,
        )
        if (tracks.isNotEmpty()) cache.put(seedKey, tracks)
        return tracks
    }

    fun clearCache() {
        cache.clear()
    }

    fun cacheEntry(): SoundAlikeCacheEntry? = cache.peek()
}
