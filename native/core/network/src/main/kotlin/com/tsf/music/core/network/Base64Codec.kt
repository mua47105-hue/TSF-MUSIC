package com.tsf.music.core.network

/**
 * Pure-Kotlin RFC 4648 base64 decoder (#166).
 *
 * `java.util.Base64` is API 26+ and the app targets minSdk 24 without
 * core-library desugaring. Saavn ciphertexts are standard-alphabet base64;
 * invalid input throws IllegalArgumentException, which callers map onto the
 * A4 null-on-decrypt-error contract.
 */
internal fun decodeBase64(input: String): ByteArray {
    if (input.isEmpty()) return ByteArray(0)
    val padding = when {
        input.endsWith("==") -> 2
        input.endsWith("=") -> 1
        else -> 0
    }
    if (padding > 0 && input.length % 4 != 0) {
        throw IllegalArgumentException("invalid base64 padding")
    }
    val dataLength = input.length - padding
    for (index in dataLength until input.length) {
        if (input[index] != '=') throw IllegalArgumentException("invalid base64 padding")
    }
    val tailBytes = when (dataLength % 4) {
        0 -> 0
        2 -> 1
        3 -> 2
        else -> throw IllegalArgumentException("invalid base64 length")
    }
    val output = ByteArray((dataLength / 4) * 3 + tailBytes)
    var outIndex = 0
    var buffer = 0
    var bits = 0
    for (index in 0 until dataLength) {
        val value = base64Value(input[index])
        if (value < 0) throw IllegalArgumentException("invalid base64 character")
        buffer = (buffer shl 6) or value
        bits += 6
        if (bits >= 8) {
            bits -= 8
            output[outIndex++] = ((buffer shr bits) and 0xFF).toByte()
        }
        buffer = buffer and ((1 shl bits) - 1)
    }
    return output
}

private fun base64Value(c: Char): Int = when (c) {
    in 'A'..'Z' -> c - 'A'
    in 'a'..'z' -> c - 'a' + 26
    in '0'..'9' -> c - '0' + 52
    '+' -> 62
    '/' -> 63
    else -> -1
}
