package com.tsf.music.feature.core

/** Deterministic in-memory [PulseOverlayStorage] used by overlay lock tests. */
internal class MemoryOverlayStorage(
    initial: Map<String, String> = emptyMap(),
) : PulseOverlayStorage {
    private val values = initial.toMutableMap()

    override fun get(key: String): String? = synchronized(values) { values[key] }

    override fun set(key: String, value: String) {
        synchronized(values) { values[key] = value }
    }

    override fun remove(key: String) {
        synchronized(values) { values.remove(key) }
    }

    fun snapshot(): Map<String, String> = synchronized(values) { values.toMap() }
}
