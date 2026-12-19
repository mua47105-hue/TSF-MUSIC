package com.tsf.music.core.network

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * YT decipher-cache locks (A29–A32) ported from `src/api/ytCipherCache.ts`.
 */
class YtCipherCacheTest {

    private class MemDeps(var now: Long = 1_000L) : CipherCacheDeps {
        val kv = HashMap<String, String>()
        var failReads = false
        override suspend fun getRaw(key: String): String? = if (failReads) throw IllegalStateException("io") else kv[key]
        override suspend fun setRaw(key: String, value: String) { kv[key] = value }
        override fun now(): Long = now
    }

    @AfterEach
    fun tearDown() {
        NetworkRuntime.resetForTests()
        NetworkRuntime.cipherCacheDeps = null
    }

    @Test
    @DisplayName("A29: key is tsf.ytCipher.<FNV-1a(jsPath)> — deterministic 32-bit FNV-1a")
    fun a29DeterministicKey() {
        assertEquals("811c9dc5", fnv1a(""))
        assertEquals(fnv1a("/s/player/base.js"), fnv1a("/s/player/base.js"))
        assertTrue(cipherCacheKey("/s/player/base.js").startsWith("tsf.ytCipher."))
        assertEquals("tsf.ytCipher.${fnv1a("/s/player/base.js")}", cipherCacheKey("/s/player/base.js"))
        assertEquals("e40c292c", fnv1a("a"))
    }

    @Test
    @DisplayName("A30: tamper gate — bodyHash mismatch means a tampered body never loads")
    fun a30TamperGate() = runBlocking {
        val deps = MemDeps()
        saveCipherCache(deps, "/s/player/base.js", "var deciphervalid=function(s){return s}")
        val key = cipherCacheKey("/s/player/base.js")
        val raw = deps.kv[key]!!
        val obj = Json.parseToJsonElement(raw) as JsonObject
        val tampered = buildJsonObject {
            put("jsPath", obj.getValue("jsPath"))
            put("body", "var decipher=function(s){return evil(s)}")
            put("expiresAt", obj.getValue("expiresAt"))
            put("bodyHash", obj.getValue("bodyHash")) // hash of ORIGINAL body
        }
        deps.kv[key] = tampered.toString()
        assertNull(loadCipherCache(deps, "/s/player/base.js"))
    }

    @Test
    @DisplayName("A31: corrupt JSON / 'null' / expired / wrong jsPath all return null, never throw")
    fun a31DefensiveLoad() = runBlocking {
        val deps = MemDeps(now = 1_000L)
        val key = cipherCacheKey("/s/player/base.js")
        deps.kv[key] = "{not json"
        assertNull(loadCipherCache(deps, "/s/player/base.js"))
        deps.kv[key] = "null"
        assertNull(loadCipherCache(deps, "/s/player/base.js"))

        saveCipherCache(deps, "/s/player/base.js", "body")
        val entry = loadCipherCache(deps, "/s/player/base.js")
        assertNotNull(entry)
        assertEquals(1_000L + CIPHER_CACHE_TTL_MS, entry!!.expiresAt)
        // Expired at exactly TTL boundary (≥6h).
        deps.now = 1_000L + CIPHER_CACHE_TTL_MS
        assertNull(loadCipherCache(deps, "/s/player/base.js"))
        // Pinned to its own build.
        deps.now = 1_000L
        assertNull(loadCipherCache(deps, "/s/player/other.js"))
        // Defensive against storage throwing.
        deps.failReads = true
        assertNull(loadCipherCache(deps, "/s/player/base.js"))
    }

    @Test
    @DisplayName("A32: save writes the namespaced KV entry; clearYtCaches drains RAM, KV survives")
    fun a32ClearKeepsKv() = runBlocking {
        val deps = MemDeps()
        NetworkRuntime.cipherCacheDeps = deps
        saveCipherCache(deps, "/s/player/base.js", "var x=1")
        assertTrue(deps.kv.containsKey(cipherCacheKey("/s/player/base.js")))

        clearYtCaches()
        assertNotNull(loadCipherCache(deps, "/s/player/base.js"))
        // Empty jsPath/body is a no-op (never writes garbage keys).
        val before = deps.kv.size
        saveCipherCache(deps, "", "body")
        saveCipherCache(deps, "/s/player/base.js", "")
        assertEquals(before, deps.kv.size)
    }
}
