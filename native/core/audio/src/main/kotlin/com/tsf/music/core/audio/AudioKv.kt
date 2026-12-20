package com.tsf.music.core.audio

/** Minimal raw key-value seam used by the audio preference controllers. */
interface RawKeyValueStore {
    suspend fun getRaw(key: String): String?
    suspend fun setRaw(key: String, value: String)
}

/** In-memory implementation for wiring + unit tests. */
class MemoryRawKeyValueStore : RawKeyValueStore {
    private val map = LinkedHashMap<String, String>()

    override suspend fun getRaw(key: String): String? = map[key]

    override suspend fun setRaw(key: String, value: String) {
        map[key] = value
    }

    fun clear() = map.clear()
    fun rawMap(): Map<String, String> = map
}
