package com.tsf.music.core.search

import kotlinx.coroutines.CancellationException

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull

/**
 * SEARCH V2 · S0 support — SymSpell-style spelling correction.
 *
 * Exact Kotlin port of `src/search/lexicon.ts` (invariants B7–B8).
 * Deletes-only precomputation with ≤2 edits, cap 5000 terms, curated
 * frequency 2, recent searches ≤12 at frequency 5.
 */

const val MAX_EDIT: Int = 2
const val MAX_TERMS: Int = 5000
const val SNAPSHOT_KEY: String = "searchLexicon"

data class Correction(val from: String, val to: String)

private val lock = Any()
private val index = LinkedHashMap<String, LinkedHashSet<String>>()
private val freq = LinkedHashMap<String, Int>()
@Volatile private var builtState: Boolean = false

private fun deletesFor(term: String, maxDist: Int): Set<String> {
    val out = LinkedHashSet<String>()
    out.add(term)
    var frontier = LinkedHashSet<String>()
    frontier.add(term)
    for (d in 0 until maxDist) {
        val next = LinkedHashSet<String>()
        for (s in frontier) {
            if (s.length <= 2) continue
            for (i in s.indices) {
                next.add(s.substring(0, i) + s.substring(i + 1))
            }
        }
        out.addAll(next)
        frontier = next
    }
    return out
}

private fun indexUnit(unit: String) {
    for (key in deletesFor(unit, MAX_EDIT)) {
        index.getOrPut(key) { LinkedHashSet() }.add(unit)
    }
}

/** Add one normalized term (whole phrase + words ≥3 chars). */
private fun addTermLocked(termRaw: String, frequency: Int) {
    val t = normalizeQuery(termRaw)
    if (t.isEmpty() || !Regex("[a-z0-9\\u0900-\\u097f]").containsMatchIn(t)) return
    val units = LinkedHashSet<String>()
    units.add(t)
    for (w in t.split(Regex("[\\s-]+"))) {
        if (w.length >= 3) units.add(w)
    }
    if (units.isEmpty()) return
    if (freq.size >= MAX_TERMS) {
        var anyNew = false
        for (u in units) if (!freq.containsKey(u)) anyNew = true
        if (anyNew) return
    }
    for (unit in units) {
        freq[unit] = (freq[unit] ?: 0) + frequency
        indexUnit(unit)
    }
}

/** Assemble + build the index from source lists. */
fun buildLexicon(sources: List<List<String>>, recentSearches: List<String> = emptyList()) {
    synchronized(lock) {
        index.clear()
        freq.clear()
        for (list in sources) {
            for (term in list) {
                if (term.isNotEmpty()) addTermLocked(term, 2)
            }
        }
        for (q in recentSearches.take(12)) {
            if (q.isNotEmpty()) addTermLocked(q, 5)
        }
        builtState = true
    }
}

/** Serialize compact JSON `{v:1,terms:[[term,freq],...]}`. */
fun snapshotLexicon(): String = synchronized(lock) {
    val pairs = JsonArray(
        freq.entries.map { (t, f) ->
            JsonArray(listOf(JsonPrimitive(t), JsonPrimitive(f)))
        },
    )
    JsonObject(mapOf("v" to JsonPrimitive(1), "terms" to pairs)).toString()
}

/** Rebuild from snapshot string. Returns false if unusable. */
fun restoreLexicon(json: String): Boolean {
    return try {
        val root = Json.parseToJsonElement(json) as? JsonObject ?: return false
        val version = (root["v"] as? JsonPrimitive)?.let { it.intOrNull ?: it.content.trim().toIntOrNull() }
        if (version != 1) return false
        val terms = root["terms"] as? JsonArray ?: return false
        synchronized(lock) {
            index.clear()
            freq.clear()
            for (el in terms.take(MAX_TERMS)) {
                val pair = el as? JsonArray ?: continue
                val tPrim = pair.getOrNull(0) as? JsonPrimitive ?: continue
                val t = tPrim.content
                if (t.isEmpty()) continue
                val fPrim = pair.getOrNull(1) as? JsonPrimitive
                val rawF = fPrim?.let { p -> p.doubleOrNull ?: p.content.trim().toDoubleOrNull() } ?: 0.0
                val f = maxOf(1, if (rawF == 0.0) 1 else rawF.toInt())
                freq[t] = f
                indexUnit(t)
            }
            builtState = true
        }
        true
    } catch (t: Throwable) {
        if (t is CancellationException) throw t
        false
    }
}

fun lexiconReady(): Boolean = builtState

fun lexiconSize(): Int = synchronized(lock) { freq.size }

/** Test-only cold-process reset; never called from production paths. */
internal fun resetLexiconForTests() {
    synchronized(lock) {
        index.clear()
        freq.clear()
        builtState = false
    }
}

/** Feed observed titles/artists into the lexicon (LRU feeder pattern). */
fun feedLexicon(terms: List<String?>) {
    synchronized(lock) {
        for (t in terms) if (!t.isNullOrEmpty()) addTermLocked(t, 1)
    }
}

private fun editDistanceWithin(a: String, b: String, max: Int): Int {
    if (kotlin.math.abs(a.length - b.length) > max) return max + 1
    val prev = IntArray(b.length + 1)
    val cur = IntArray(b.length + 1)
    for (j in 0..b.length) prev[j] = j
    for (i in 1..a.length) {
        cur[0] = i
        var rowMin = cur[0]
        for (j in 1..b.length) {
            val cost = if (a[i - 1] == b[j - 1]) 0 else 1
            cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + cost)
            if (cur[j] < rowMin) rowMin = cur[j]
        }
        if (rowMin > max) return max + 1
        for (j in 0..b.length) prev[j] = cur[j]
    }
    return prev[b.length]
}

/**
 * Correct one token. Returns null when the token is fine or no confident
 * candidate exists. Never fires on tokens <3 chars or exact hits.
 */
fun correctToken(token: String): String? {
    if (!builtState || token.length < 3) return null
    synchronized(lock) {
        if (freq.containsKey(token)) return null
        val candidates = LinkedHashMap<String, Int>()
        for (probe in deletesFor(token, MAX_EDIT)) {
            val bucket = index[probe] ?: continue
            for (term in bucket) {
                if (candidates.containsKey(term)) continue
                val d = editDistanceWithin(token, term, MAX_EDIT)
                if (d <= MAX_EDIT) candidates[term] = d
            }
        }
        if (candidates.isEmpty()) return null
        var best: String? = null
        var bestD = MAX_EDIT + 1
        var bestF = -1
        for ((term, d) in candidates) {
            val f = freq[term] ?: 0
            val bestLen = best?.length ?: 999
            if (d < bestD || (d == bestD && (f > bestF || (f == bestF && term.length < bestLen)))) {
                best = term
                bestD = d
                bestF = f
            }
        }
        return best
    }
}
