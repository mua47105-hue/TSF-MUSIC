package com.tsf.music.core.mindbeat

import kotlinx.coroutines.CancellationException

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Lexicon asset loaders — VADER (English) + the IITB Hindi Sentiment
 * WordNet expansion (`src/ai/core/hindiLexicon.ts`).
 *
 * The IITB lexicon is LAZY + POST-PAINT: nothing loads at module import;
 * `iitbScore` returns null until `loadHindiLexicon()` runs after first
 * frame. Hand-curated romanized words keep weight 1.0; IITB words score
 * at 0.6 × their baked valence.
 */

internal fun parseNumberLexiconResource(name: String): Map<String, Double> {
    val root = Json.parseToJsonElement(readClasspathResource(name)) as? JsonObject
        ?: throw IllegalStateException("lexicon $name is not a JSON object")
    val out = LinkedHashMap<String, Double>(root.size)
    for ((word, element) in root) {
        val v = (element as? JsonPrimitive)?.content?.toDoubleOrNull()
        if (v != null) out[word] = v
    }
    return out
}

object VaderLexicon {
    @Volatile
    private var table: Map<String, Double>? = null

    @Volatile
    private var attempted: Boolean = false

    @Volatile
    private var loadError: Throwable? = null

    private val lock = Any()

    fun load(): Boolean {
        table?.let { return true }
        synchronized(lock) {
            if (attempted) return table != null
            attempted = true
            table = try {
                parseNumberLexiconResource("vader_lexicon.json")
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                loadError = e
                null
            }
            return table != null
        }
    }

    fun score(token: String): Double? {
        if (!load()) return null
        return table?.get(token)
    }

    fun size(): Int = table?.size ?: 0

    fun loadFailure(): Throwable? = loadError

    fun resetForTests() {
        synchronized(lock) {
            table = null
            attempted = false
            loadError = null
        }
    }
}

const val IITB_WEIGHT: Double = 0.6

object HindiLexicon {
    @Volatile
    private var table: Map<String, Double>? = null

    @Volatile
    private var loadAttempted: Boolean = false

    @Volatile
    private var loadError: Throwable? = null

    private val lock = Any()

    /** Load the baked HSWN table (idempotent; safe to call anywhere). */
    fun load(): Boolean {
        table?.let { return true }
        synchronized(lock) {
            if (loadAttempted) return table != null
            loadAttempted = true
            table = try {
                parseNumberLexiconResource("hindi_lexicon_iitb.json")
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                loadError = e
                null
            }
            return table != null
        }
    }

    /** O(1) read: baked HSWN valence × IITB_WEIGHT, or null when unknown/unloaded. */
    fun score(token: String): Double? {
        val current = table ?: return null
        val v = current[token] ?: return null
        return v * IITB_WEIGHT
    }

    fun size(): Int = table?.size ?: 0

    fun loadFailure(): Throwable? = loadError

    fun resetForTests() {
        synchronized(lock) {
            table = null
            loadAttempted = false
            loadError = null
        }
    }
}

fun loadHindiLexicon(): Boolean = HindiLexicon.load()

fun iitbScore(token: String): Double? = HindiLexicon.score(token)

fun hindiLexiconSize(): Int = HindiLexicon.size()

fun resetHindiLexiconForTests() {
    HindiLexicon.resetForTests()
}
