package com.tsf.music.core.database

import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/** E9 — app-private download naming + honest index pruning (real filesystem). */
class DownloadsTest {
    @TempDir lateinit var dir: Path

    private fun track(id: String) = Track(
        id = id, title = id, artist = "a", artwork = "", duration = 100.0,
        source = TrackSource.SAAVN, localUri = "set",
    )

    @Test
    @DisplayName("E9: safeName sanitizes to [a-zA-Z0-9_-]; path is <private>/tsf-downloads/<name>.m4a")
    fun e9SafePath() {
        assertEquals("abc_123_x", Downloads.safeName("abc/123 x"))
        assertEquals("___evil", Downloads.safeName("../evil")) // no traversal survives
        assertFalse(Downloads.safeName("../evil").contains("/"))
        val path = Downloads.localPathFor("/data/user/0/com.tsf.music", "song?1")
        assertEquals("/data/user/0/com.tsf.music/tsf-downloads/song_1.m4a", path)
    }

    @Test
    @DisplayName("E9: verifyDownloads keeps only rows whose file exists, pruning missing ones")
    fun e9VerifyIndex() {
        val base = dir.toString()
        val present = track("keep")
        val missing = track("gone")
        Files.createDirectories(dir.resolve(Downloads.DIR_NAME))
        Files.write(dir.resolve(Downloads.DIR_NAME).resolve("keep.m4a"), byteArrayOf(1, 2, 3))
        assertTrue(Downloads.isDownloaded(base, "keep"))
        assertFalse(Downloads.isDownloaded(base, "gone"))
        assertEquals(listOf("keep"), Downloads.verifyIndex(base, listOf(present, missing)).map { it.id })
    }
}
