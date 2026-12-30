package com.tsf.music.core.network

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * P1 #166: API-24-safe pure-Kotlin base64 decoder used by Saavn decryption.
 */
class Base64CodecTest {

    private fun text(bytes: ByteArray): String = String(bytes, Charsets.UTF_8)

    @Test
    @DisplayName("#166: decodeBase64 matches RFC 4648 vectors with and without padding")
    fun rfc4648Vectors() {
        assertArrayEquals(ByteArray(0), decodeBase64(""))
        assertEquals("f", text(decodeBase64("Zg==")))
        assertEquals("f", text(decodeBase64("Zg")))
        assertEquals("fo", text(decodeBase64("Zm8=")))
        assertEquals("fo", text(decodeBase64("Zm8")))
        assertEquals("foo", text(decodeBase64("Zm9v")))
        assertEquals("foob", text(decodeBase64("Zm9vYg==")))
        assertEquals("foob", text(decodeBase64("Zm9vYg")))
        assertEquals("fooba", text(decodeBase64("Zm9vYmE=")))
        assertEquals("fooba", text(decodeBase64("Zm9vYmE")))
        assertEquals("foobar", text(decodeBase64("Zm9vYmFy")))
        // All 64 alphabet chars plus '+' and '/' high-bit input.
        assertArrayEquals(
            byteArrayOf(0xFB.toByte(), 0xFF.toByte(), 0xFE.toByte()),
            decodeBase64("+//+"),
        )
    }

    @Test
    @DisplayName("#166: decodeBase64 rejects malformed input with IllegalArgumentException")
    fun rejectsMalformedInput() {
        for (bad in listOf(
            "!!!!",
            "Zg=",
            "Zg===",
            "Z===",
            "====",
            "Zm9v!",
            "Zm9v\n",
            "Z",
            "Zm9vYmFy=",
            "Zg==Zg==",
        )) {
            assertThrows(IllegalArgumentException::class.java, { decodeBase64(bad) }, bad)
        }
    }
}
