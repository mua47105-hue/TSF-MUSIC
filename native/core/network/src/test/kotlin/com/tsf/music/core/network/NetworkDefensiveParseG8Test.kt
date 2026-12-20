package com.tsf.music.core.network

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * G8 defensive-parse lock tests (#11): junk-prefixed provider JSON recovery
 * and corrupt-payload null fallbacks exercise the real Kotlin production
 * paths and never throw into callers.
 */
class NetworkDefensiveParseG8Test {

    @AfterEach
    fun tearDown() {
        NetworkRuntime.resetForTests()
    }

    @Test
    @DisplayName("G8: junk-prefixed provider JSON recovers from the first { or [ and never throws")
    fun g8JunkPrefixRecovery() = runBlocking {
        NetworkRuntime.fetchImpl = FetchFn { _, _, _ ->
            FetchResponse(200, "PHP Notice: junk prefix\n{\"results\":[],\"total\":0}")
        }
        val parsed = saavnGet(mapOf("__call" to "search.getResults"))
        assertTrue(parsed is JsonObject)
        assertEquals("{\"results\":[],\"total\":0}", parsed.toString())

        NetworkRuntime.fetchImpl = FetchFn { _, _, _ ->
            FetchResponse(200, "noise before [ {\"id\":\"1\"} ]")
        }
        val arrayPrefixed = saavnGet(mapOf("__call" to "search.getResults"))
        assertTrue(arrayPrefixed is kotlinx.serialization.json.JsonArray)
    }

    @Test
    @DisplayName("G8: corrupt cipher-cache payload resolves null, never throws")
    fun g8CorruptCipherPayloadIsNull() = runBlocking {
        val deps = object : CipherCacheDeps {
            override suspend fun getRaw(key: String): String = "{not-json"
            override suspend fun setRaw(key: String, value: String) {
                throw AssertionError("corrupt read must not trigger a write")
            }
            override fun now(): Long = 1_000L
        }
        assertNull(loadCipherCache(deps, "https://www.youtube.com/s/player/abc/base.js"))
    }

    @Test
    @DisplayName("G8: garbage media URL/base64 returns null, never throws")
    fun g8CorruptMediaUrlIsNull() {
        assertNull(decryptMediaUrl(null))
        assertNull(decryptMediaUrl(""))
        assertNull(decryptMediaUrl("!!!not-base64!!!"))
        assertNull(decryptMediaUrl("aGVsbG8=")) // valid base64 but not an http URL
    }
}
