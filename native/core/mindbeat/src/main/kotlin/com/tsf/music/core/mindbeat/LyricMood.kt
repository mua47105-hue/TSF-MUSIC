package com.tsf.music.core.mindbeat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Locale

/**
 * LYRIC MOOD READER (Phase 5) — ported from `src/ai/core/lyricMood.ts`.
 *
 * A pure, tiny sentiment read over fetched lyrics: VADER (MIT) carries
 * English; the hand-curated romanized table carries the catalog's mother
 * tongue at weight 1.0; the lazy IITB expansion carries HSWN words at
 * weight 0.6. LRC timestamps + section tags are stripped, repeated lines
 * are deduped, only valence moves, and the delta is bounded at ±0.25.
 */

private val LRC_TIMESTAMP = Regex("""\[\d{1,2}:\d{1,2}(?:[.:]\d{1,3})?\]""")
private val SECTION_TAG = Regex("""\[[^\]]{0,40}\]""")
private val WORD_SYNC_TAG = Regex("""<\d{1,2}:\d{1,2}(?:[.:]\d{1,3})?>""")
private val CREDIT_LINE = Regex(
    """^\s*(作词|作曲|lyrics?\s*[:：]|composer\s*[:：])""",
    RegexOption.IGNORE_CASE,
)
private val LINE_BREAK = Regex("""\r?\n""")
private val TOKEN_SPLIT = Regex("""[^a-z0-9'\u0900-\u097f]+""")
private val WHITESPACE = Regex("""\s+""")

data class LyricMood(
    /** Mean lexicon valence in −1..1. */
    val score: Double,
    /** Tokens with a lexicon hit. */
    val hits: Int,
    /** Total word tokens read (post-dedup). */
    val words: Int,
    /** Lines that survived dedup. */
    val lines: Int,
)

/** Strip LRC timestamps and [bracketed] section tags; drop credit lines. */
fun stripLyricMarkup(raw: String?): List<String> {
    val out = mutableListOf<String>()
    for (rawLine in (raw ?: "").split(LINE_BREAK)) {
        var line = rawLine
        line = LRC_TIMESTAMP.replace(line, " ")
        line = SECTION_TAG.replace(line, " ")
        line = WORD_SYNC_TAG.replace(line, " ")
        line = line.trim()
        if (line.isNotEmpty() && !CREDIT_LINE.containsMatchIn(line)) out.add(line)
    }
    return out
}

private fun tokenize(line: String): List<String> {
    return line.lowercase(Locale.ROOT)
        .split(TOKEN_SPLIT)
        .filter { it.length > 1 }
}

/**
 * Lexicon score for one token in −1..1. Three tiers, most-trusted first:
 * hand-curated romanized (1.0) → IITB HSWN (0.6) → VADER English (/4).
 */
fun tokenScore(token: String): Double? {
    val rom = ROMANIZED_MOOD[token]
    if (rom != null) return rom
    val iitb = iitbScore(token)
    if (iitb != null) return clamp(iitb, -1.0, 1.0)
    val v = VaderLexicon.score(token)
    if (v != null) return clamp(v / 4.0, -1.0, 1.0)
    return null
}

/**
 * Score the lyrics. Chorus dedup: identical lines count once (first
 * occurrence keeps order; every repeat after is dropped).
 */
fun scoreLyrics(raw: String?): LyricMood? {
    val lines = stripLyricMarkup(raw)
    if (lines.isEmpty()) return null
    val seen = HashSet<String>()
    var scoreSum = 0.0
    var hits = 0
    var words = 0
    var uniqueLines = 0
    for (line in lines) {
        val key = WHITESPACE.replace(line.lowercase(Locale.ROOT), " ").trim()
        if (!seen.add(key)) continue
        uniqueLines += 1
        for (tok in tokenize(line)) {
            words += 1
            val s = tokenScore(tok)
            if (s != null) {
                hits += 1
                scoreSum += s
            }
        }
    }
    if (hits == 0 || words == 0) return LyricMood(0.0, 0, words, uniqueLines)
    val mean = clamp(scoreSum / hits, -1.0, 1.0)
    return LyricMood(mean, hits, words, uniqueLines)
}

/** Lyric read → bounded valence delta; below minHits the read is noise. */
fun moodToValenceDelta(mood: LyricMood?): Double? {
    if (mood == null || mood.hits < LyricMoodConfig.MIN_HITS) return null
    return clamp(mood.score, -1.0, 1.0) * LyricMoodConfig.MAX_DELTA
}

/**
 * Blend the lyric delta into a feature estimate. Only valence moves;
 * energy is byte-identical. Dataset rows keep their ground-truth-ish
 * carrier source; heuristic bases become 'lyric' at confidence ≥0.6.
 */
fun blendLyricValence(base: TrackFeatures, delta: Double): TrackFeatures {
    if (delta == 0.0) return base
    return TrackFeatures(
        energy = base.energy,
        valence = clamp(base.valence + delta, 0.0, 1.0),
        tempoClass = base.tempoClass,
        confidence = maxOf(base.confidence, LyricMoodConfig.CONFIDENCE),
        source = if (base.source == FeatureSource.DATASET) FeatureSource.DATASET else FeatureSource.LYRIC,
    )
}

interface LyricMoodKV {
    suspend fun get(key: String): Map<String, Double>?
    suspend fun set(key: String, value: Map<String, Double>)
}

class MemoryLyricMoodKV : LyricMoodKV {
    private val lock = Mutex()
    private val values = LinkedHashMap<String, Map<String, Double>>()

    override suspend fun get(key: String): Map<String, Double>? = lock.withLock {
        values[key]?.toMap()
    }

    override suspend fun set(key: String, value: Map<String, Double>) = lock.withLock {
        values[key] = value.toMap()
    }
}

private const val LYRIC_MOOD_KV_KEY = "lyricMoodCache"

/**
 * Per-recordingKey lyric-delta cache: LRU-1000 with touch-on-write
 * semantics (re-inserting moves a key to the tail; reads are plain gets
 * and do not refresh), persisted under kv 'lyricMoodCache' rounded to
 * three decimals.
 */
class LyricMoodCache(
    private val kv: LyricMoodKV? = null,
    private val capacity: Int = LyricMoodConfig.CACHE_CAP,
) {
    private val entries = LinkedHashMap<String, Double>()
    private val lock = Any()
    /** Serializes full-map snapshot + persist so a stale snapshot can never
     * overwrite a newer one when concurrent fetches finish out of order (C33). */
    private val persistMutex = Mutex()
    private var hydrated = false

    @Volatile
    private var loadError: Throwable? = null

    @Volatile
    private var persistError: Throwable? = null

    val size: Int get() = synchronized(lock) { entries.size }

    fun get(recordingKey: String): Double? = synchronized(lock) { entries[recordingKey] }

    fun snapshot(): Map<String, Double> = synchronized(lock) { LinkedHashMap(entries) }

    suspend fun hydrate() {
        val store = kv ?: return
        // Serialize with noteLyricsFetched's put+snapshot+persist so a note
        // written while the load is in flight is neither overwritten by a
        // stale stored value nor dropped from the next persisted snapshot.
        persistMutex.withLock {
            if (hydrated) return@withLock
            loadStoredLocked(store)
        }
    }

    /**
     * Load persisted entries once while [persistMutex] is held. Existing
     * in-memory entries win over stored values, so a note written before
     * hydration (or while hydrate waits for the lock) is never overwritten.
     */
    private suspend fun loadStoredLocked(store: LyricMoodKV) {
        try {
            val stored = store.get(LYRIC_MOOD_KV_KEY)
            if (stored != null) {
                synchronized(lock) {
                    for ((key, value) in stored) {
                        if (value.isFinite() && !entries.containsKey(key)) entries[key] = value
                    }
                    trimLocked()
                }
            }
            hydrated = true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            loadError = e
            hydrated = true
        }
    }

    /** Cache one delta; returns false when the key/delta is invalid. */
    fun put(recordingKey: String, delta: Double): Boolean {
        if (recordingKey.isEmpty() || !delta.isFinite()) return false
        synchronized(lock) {
            entries.remove(recordingKey)
            entries[recordingKey] = delta
            trimLocked()
        }
        return true
    }

    /**
     * Score fetched lyrics and cache the bounded valence delta. Returns
     * the delta (or null when below minHits / invalid input).
     */
    suspend fun noteLyricsFetched(
        title: String?,
        artist: String?,
        lyricsText: String?,
    ): Double? {
        if (title.isNullOrEmpty() || artist.isNullOrEmpty() || lyricsText.isNullOrEmpty()) return null
        val primaryArtist = artist.split(Regex(""",|&"""))[0].trim()
        val key = recordingKeyOf(title, primaryArtist)
        if (key.isEmpty()) return null
        val delta = moodToValenceDelta(scoreLyrics(lyricsText)) ?: return null
        put(key, delta)
        // Persist a full rewrite of the capped map (≤1000 floats), rounded.
        // Hydrate under the same lock first so a note that lands before the
        // warm pass cannot overwrite the stored map with a partial snapshot.
        val store = kv ?: return delta
        persistMutex.withLock {
            if (!hydrated) loadStoredLocked(store)
            val out = synchronized(lock) {
                val snapshot = LinkedHashMap<String, Double>(entries.size)
                for ((k, v) in entries) {
                    snapshot[k] = Math.round(v * 1000.0) / 1000.0
                }
                snapshot
            }
            try {
                store.set(LYRIC_MOOD_KV_KEY, out)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                persistError = e
            }
        }
        return delta
    }

    private fun trimLocked() {
        while (entries.size > capacity) {
            val oldest = entries.keys.iterator()
            if (!oldest.hasNext()) break
            oldest.next()
            oldest.remove()
        }
    }

    fun loadFailure(): Throwable? = loadError

    fun persistFailure(): Throwable? = persistError

    fun resetForTests() {
        synchronized(lock) {
            entries.clear()
            hydrated = false
            loadError = null
            persistError = null
        }
    }
}
