package com.tsf.music.core.database

import com.tsf.music.core.model.Track
import java.io.File

/** E9 — download file naming + honest index verification (real filesystem). */
object Downloads {
    const val DIR_NAME: String = "tsf-downloads"
    const val EXT: String = ".m4a"

    /** Non `[a-zA-Z0-9_-]` becomes `_` — no path traversal, no surprises. */
    fun safeName(id: String): String = id.replace(Regex("[^a-zA-Z0-9_-]"), "_")

    fun localPathFor(appPrivateDir: String, trackId: String): String =
        "$appPrivateDir/$DIR_NAME/${safeName(trackId)}$EXT"

    fun isDownloaded(appPrivateDir: String, trackId: String): Boolean =
        File(localPathFor(appPrivateDir, trackId)).exists()

    /** Prune rows whose file is missing; keep the rest in order (E9). */
    fun verifyIndex(appPrivateDir: String, index: List<Track>): List<Track> =
        index.filter { !it.localUri.isNullOrEmpty() && isDownloaded(appPrivateDir, it.id) }
}
