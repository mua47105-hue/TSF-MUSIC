package com.tsf.music.core.network

import kotlinx.coroutines.CancellationException

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull

/**
 * YT cipher cache — exact port of `src/api/ytCipherCache.ts`.
 *
 * A29 deterministic key `tsf.ytCipher.<FNV-1a(jsPath)>` + 6h TTL + pin to
 * its build. A30 tamper gate bodyHash FNV-1a(body). A31 corrupt/expired
 * null never throws. A32 save best-effort, lazy deps.
 */

data class CipherCacheEntry(
    val jsPath: String,
    val body: String,
    val expiresAt: Long,
    val bodyHash: String,
)

interface CipherCacheDeps {
    suspend fun getRaw(key: String): String?
    suspend fun setRaw(key: String, value: String)
    fun now(): Long
}

/** 32-bit FNV-1a over UTF-16 code units, lowercase hex. */
fun fnv1a(s: String): String {
    var h = -2128831035 // 2166136261 as signed 32-bit
    for (ch in s) {
        h = h xor ch.code
        h *= 16777619
    }
    return h.toUInt().toString(16)
}

fun cipherCacheKey(jsPath: String): String = "tsf.ytCipher.${fnv1a(jsPath)}"

suspend fun saveCipherCache(
    deps: CipherCacheDeps,
    jsPath: String,
    body: String,
) {
    if (jsPath.isEmpty() || body.isEmpty()) return
    val entry = CipherCacheEntry(
        jsPath = jsPath,
        body = body,
        expiresAt = deps.now() + CIPHER_CACHE_TTL_MS,
        bodyHash = fnv1a(body),
    )
    val obj = buildJsonObject {
        put("jsPath", JsonPrimitive(entry.jsPath))
        put("body", JsonPrimitive(entry.body))
        put("expiresAt", JsonPrimitive(entry.expiresAt))
        put("bodyHash", JsonPrimitive(entry.bodyHash))
    }
    deps.setRaw(cipherCacheKey(jsPath), obj.toString())
}

suspend fun loadCipherCache(
    deps: CipherCacheDeps,
    jsPath: String,
): CipherCacheEntry? {
    val raw = try {
        deps.getRaw(cipherCacheKey(jsPath))
    } catch (caught: Throwable) {
        if (caught is CancellationException) throw caught
        return null
    }
    if (raw.isNullOrEmpty()) return null
    val parsed = try {
        Json.parseToJsonElement(raw) as? JsonObject
    } catch (caught: Throwable) {
        if (caught is CancellationException) throw caught
        return null
    } ?: return null
    val bodyEl = parsed["body"] as? JsonPrimitive ?: return null
    if (!bodyEl.isString || bodyEl.content.isEmpty()) return null
    val body = bodyEl.content
    val pathEl = parsed["jsPath"] as? JsonPrimitive ?: return null
    if (!pathEl.isString || pathEl.content != jsPath) return null
    val expiresEl = parsed["expiresAt"] as? JsonPrimitive ?: return null
    if (expiresEl.isString) return null
    val expiresAt = expiresEl.longOrNull ?: return null
    if (deps.now() >= expiresAt) return null
    val hashEl = parsed["bodyHash"] as? JsonPrimitive ?: return null
    if (!hashEl.isString || hashEl.content != fnv1a(body)) return null
    return CipherCacheEntry(jsPath = jsPath, body = body, expiresAt = expiresAt, bodyHash = hashEl.content)
}
