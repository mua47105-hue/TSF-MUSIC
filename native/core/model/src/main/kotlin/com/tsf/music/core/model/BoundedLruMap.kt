package com.tsf.music.core.model

/**
 * Bounded LRU map — port of `src/api/boundedMap.ts` (v5.2.1 FIX-C2 + FIX-C3).
 *
 * `cap` is a hard ceiling; `set()` beyond it evicts the least-recently-used
 * entry, and `get()` refreshes recency by removing + re-inserting the key.
 * Pure Kotlin — no Android dependencies (G7 bounded-everything law).
 */
class BoundedLruMap<K, V>(private val cap: Int) {
    private val map = LinkedHashMap<K, V>()

    init {
        require(cap >= 1) { "BoundedMap cap must be a positive integer, got $cap" }
    }

    val size: Int
        get() = map.size

    fun get(key: K): V? {
        if (!map.containsKey(key)) return null
        val value = map[key] as V
        map.remove(key)
        map[key] = value
        return value
    }

    fun has(key: K): Boolean = map.containsKey(key)

    fun set(key: K, value: V) {
        map.remove(key) // re-set = newest recency
        map[key] = value
        while (map.size > cap) {
            val oldest = map.keys.iterator().next()
            map.remove(oldest)
        }
    }

    fun delete(key: K) {
        map.remove(key)
    }

    fun clear() {
        map.clear()
    }
}

/** Alias matching the TypeScript API name (`BoundedMap`). */
typealias BoundedMap<K, V> = BoundedLruMap<K, V>
