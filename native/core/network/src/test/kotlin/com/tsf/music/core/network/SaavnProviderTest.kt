package com.tsf.music.core.network

import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import java.util.Base64

/**
 * Pure-JVM locks for JioSaavn provider contracts (A4, A5, A9, A10, A15).
 */
class SaavnProviderTest {

    private fun track(
        id: String,
        title: String,
        artist: String,
        encryptedUrl: String? = null,
        previewUrl: String? = null,
        localUri: String? = null,
        has320: Boolean? = null,
    ) = Track(
        id = id,
        title = title,
        artist = artist,
        artwork = "",
        duration = 0.0,
        source = TrackSource.SAAVN,
        encryptedUrl = encryptedUrl,
        previewUrl = previewUrl,
        localUri = localUri,
        has320 = has320,
    )

    private fun encrypt(url: String): String {
        val cipher = Cipher.getInstance("DES/ECB/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec("38346591".toByteArray(Charsets.UTF_8), "DES"))
        return Base64.getEncoder().encodeToString(cipher.doFinal(url.toByteArray(Charsets.UTF_8)))
    }

    @AfterEach
    fun tearDown() = NetworkRuntime.resetForTests()

    @Test
    @DisplayName("A4: decryptMediaUrl DES-ECB PKCS7 — fixed key 38346591, base64, http-only")
    fun a4DecryptMediaUrl() {
        // Fixture produced with DES/ECB/PKCS5Padding (PKCS7 for 8-byte DES block),
        // key literal "38346591" — byte-identical to src/api/saavn.ts.
        val fixture = "ID2ieOjCrwdZ1xQ7dJUnHIRTnJ7wtrF84nWBwalU1hKD8xWi/2ivew=="
        assertEquals("https://cdn.example.com/song_96.mp4", decryptMediaUrl(fixture))
        assertNull(decryptMediaUrl(null))
        assertNull(decryptMediaUrl(""))
        assertNull(decryptMediaUrl("!!not-base64!!"))
        // Non-http plaintext must never escape as a playable URL.
        assertNull(decryptMediaUrl(encrypt("javascript:alert(1)")))
    }

    @Test
    @DisplayName("#166: decryptMediaUrl round-trips padded/unpadded ciphertext without java.util.Base64")
    fun p166DecryptMediaUrlApi24SafeBase64() {
        val urls = listOf(
            "http://", // 7 bytes -> 8-byte cipher block -> one '=' padding
            "http://a", // 8 bytes -> 16-byte cipher block -> two '=' padding
            "http://abcdefghijklmno", // 22 bytes -> 24-byte cipher block -> no padding
            "https://cdn.example.com/song_96.mp4",
        )
        val paddingCounts = urls.map { url ->
            val encoded = encrypt(url)
            assertEquals(url, decryptMediaUrl(encoded))
            // Unpadded ciphertext is accepted just like java.util.Base64's decoder.
            assertEquals(url, decryptMediaUrl(encoded.trimEnd('=')))
            encoded.takeLastWhile { it == '=' }.length
        }.toSet()
        assertEquals(setOf(0, 1, 2), paddingCounts)
        assertNull(decryptMediaUrl("Zg="))
    }

    @Test
    @DisplayName("A5: stream URL ladder localUri -> decrypted -> previewUrl with 320 upgrade gate")
    fun a5StreamUrlLadder() {
        val enc96 = encrypt("https://cdn.example.com/song_96.mp4")
        // Local file always wins.
        assertEquals("file:///local.m4a", track("1", "t", "a", enc96, "https://p", "file:///local.m4a").let(::resolveStreamUrl))
        // Decrypted 96 -> 320 upgrade when has320 !== false and data-saver OFF.
        assertEquals("https://cdn.example.com/song_320.mp4", track("2", "t", "a", enc96).let(::resolveStreamUrl))
        // has320 == false keeps native bitrate.
        assertEquals("https://cdn.example.com/song_96.mp4", track("3", "t", "a", enc96, has320 = false).let(::resolveStreamUrl))
        // Data-saver keeps native bitrate even when 320 is available.
        NetworkRuntime.dataSaverActive = true
        assertEquals("https://cdn.example.com/song_96.mp4", track("4", "t", "a", enc96).let(::resolveStreamUrl))
        // Preview fallback when nothing decrypts.
        assertEquals("https://p", track("5", "t", "a", null, "https://p").let(::resolveStreamUrl))
        assertNull(track("6", "t", "a").let(::resolveStreamUrl))
    }

    @Test
    @DisplayName("A9: searchHasMore stops on <=0 received, continues only at >=25% fresh")
    fun a9SearchHasMore() {
        assertFalse(searchHasMore(0, 10))
        assertFalse(searchHasMore(-1, 10))
        assertTrue(searchHasMore(40, 10)) // ceil(40/4) = 10
        assertFalse(searchHasMore(40, 9))
        assertTrue(searchHasMore(1, 1))
        assertTrue(searchHasMore(7, 2)) // ceil(7/4) = 2
    }

    @Test
    @DisplayName("A10: mergeUniqueTracks is order-preserving, drops seen ids + recording keys, idempotent")
    fun a10MergeUniqueTracks() {
        val a = track("id1", "Song One", "Artist A")
        val b = track("id2", "Song Two", "Artist B")
        val sameRecording = track("id3", "Song One", "Artist A") // same recordingKey as a
        val c = track("id4", "Song Three", "Artist C")

        val merged = mergeUniqueTracks(listOf(a, b), listOf(sameRecording, c))
        assertEquals(listOf("id1", "id2", "id4"), merged.map { it.id })
        val again = mergeUniqueTracks(merged, listOf(c, sameRecording, b))
        assertEquals(merged.map { it.id }, again.map { it.id })
    }

    @Test
    @DisplayName("A15: primaryArtistName decodes entities, splits feat/ft./comma and trims")
    fun a15PrimaryArtistName() {
        assertEquals("Artist", primaryArtistName("Artist feat. Guest"))
        assertEquals("Artist", primaryArtistName("Artist ft. Guest"))
        assertEquals("Artist", primaryArtistName("Artist, Other"))
        assertEquals("Artist & Guest", primaryArtistName("Artist &amp; Guest feat. X"))
        assertEquals("  Artist  ".trim(), primaryArtistName("  Artist  "))
    }
}
