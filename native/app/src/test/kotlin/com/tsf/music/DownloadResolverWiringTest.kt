package com.tsf.music

import com.tsf.music.core.database.DownloadHttp
import com.tsf.music.core.database.KeyValueStore
import com.tsf.music.core.database.TsfStore
import com.tsf.music.core.network.NetworkRuntime
import com.tsf.music.core.network.mapSaavnSong
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * #92 — the shipped DownloadManager resolves real JioSaavn catalog rows via
 * `resolveStreamUrl` (DES decrypt + 320 upgrade) instead of only reading
 * already-resolved streamUrl/previewUrl fields.
 */
class DownloadResolverWiringTest {

    @get:Rule
    val temp = TemporaryFolder()

    private class MemoryKV : KeyValueStore {
        private val map = HashMap<String, String>()
        override fun get(key: String): String? = map[key]
        override fun set(key: String, value: String) { map[key] = value }
        override fun remove(key: String) { map.remove(key) }
    }

    private fun encrypt(raw: String): String {
        val cipher = Cipher.getInstance("DES/ECB/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec("38346591".toByteArray(Charsets.UTF_8), "DES"))
        return Base64.getEncoder().encodeToString(cipher.doFinal(raw.toByteArray(Charsets.UTF_8)))
    }

    private fun saavnRow(enc: String) = Json.parseToJsonElement(
        """
        {
          "id": "saavn-123",
          "title": "Baarish Aaye",
          "image": "https://cdn.test/150x150.jpg",
          "duration": "241",
          "more_info": {
            "encrypted_media_url": "$enc",
            "artistMap": {"primary_artists": [{"name": "Noor Ali"}]},
            "album": "Monsoon Tapes",
            "language": "hindi"
          }
        }
        """.trimIndent(),
    ).jsonObject

    @Test
    fun shippedDownloadManagerResolvesEncryptedSaavnRowAndUpgradesTo320() {
        NetworkRuntime.dataSaverActive = false
        val enc = encrypt("https://aac.saavncdn.com/123/abc_96.mp4")
        val track = mapSaavnSong(saavnRow(enc))
        assertNotNull(track)
        assertNull(track!!.streamUrl)
        assertNull(track.previewUrl)
        assertEquals(enc, track.encryptedUrl)

        val store = TsfStore(MemoryKV())
        val requested = ArrayList<String>()
        val http = DownloadHttp { url, target, onProgress ->
            requested += url
            File(target).parentFile?.mkdirs()
            FileOutputStream(target).use { it.write(byteArrayOf(1, 2, 3, 4)) }
            onProgress(1f)
            200
        }
        val manager = createShippedDownloadManager(temp.root.absolutePath, store, http)

        val ok = manager.downloadTrack(track)
        assertTrue("shipped resolver must turn encryptedUrl into a downloadable URL", ok)
        assertEquals(listOf("https://aac.saavncdn.com/123/abc_320.mp4"), requested)
        val saved = store.getDownloadIndex().single()
        assertEquals(track.id, saved.id)
        assertTrue(File(saved.localUri!!).exists())
    }

    @Test
    fun shippedDownloadManagerHonorsHas320FalseAndDataSaver() {
        NetworkRuntime.dataSaverActive = false
        val enc = encrypt("https://aac.saavncdn.com/123/abc_96.mp4")
        val row = Json.parseToJsonElement(
            """
            {
              "id": "saavn-124",
              "title": "No Upgrade",
              "duration": "200",
              "more_info": {
                "encrypted_media_url": "$enc",
                "320kbps": "false",
                "artistMap": {"primary_artists": [{"name": "Noor Ali"}]}
              }
            }
            """.trimIndent(),
        ).jsonObject
        val track = mapSaavnSong(row)!!
        // TS parity: explicit "false" maps to undefined; the resolver still
        // honors an explicit has320 == false row without upgrading.
        assertNull(track.has320)

        val store = TsfStore(MemoryKV())
        val requested = ArrayList<String>()
        val http = DownloadHttp { url, target, _ ->
            requested += url
            FileOutputStream(target).use { it.write(byteArrayOf(1)) }
            200
        }
        val manager = createShippedDownloadManager(temp.root.absolutePath, store, http)
        assertTrue(manager.downloadTrack(track.copy(has320 = false)))
        assertEquals(listOf("https://aac.saavncdn.com/123/abc_96.mp4"), requested)

        NetworkRuntime.dataSaverActive = true
        assertTrue(manager.downloadTrack(track.copy(id = "saavn-125", has320 = true)))
        assertEquals(2, requested.size)
        assertEquals("https://aac.saavncdn.com/123/abc_96.mp4", requested.last())
    }
}
