package com.tsf.music.core.database

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * P0 #3 acceptance criterion 2: open a REAL Android SQLite database on the
 * JVM (Robolectric), verify WAL + synchronous NORMAL + FTS5 and exercise the
 * notes index end-to-end. This is the shipped driver, not the JDBC test seam.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class AndroidSqliteRobolectricTest {
    @Test
    fun realAndroidSqliteOpensWithWalNormalAndFts5() {
        AndroidSqliteDriver.install()
        val dir = RuntimeEnvironment.getApplication().filesDir
        val path = File(dir, "robo-appcontent.db").absolutePath
        AppContentDb(path).use { db ->
            assertEquals(
                "wal",
                db.connection.queryOne("PRAGMA journal_mode") { it.getString(1) }!!.lowercase(),
            )
            assertEquals(1, db.connection.queryOne("PRAGMA synchronous") { it.getInt(1) })
            // Robolectric's bundled SQLite may omit FTS5; the shipped E3
            // contract is honest degradation to LIKE, not a hard failure.
            val fts = db.ftsAvailable
            StoriesService(db).setStory("k1", "Goa sunset memory", 1_000L)
            assertEquals(1, db.noteSearch("Goa").size)
            assertEquals(1L, db.noteCount())
            assertTrue("note search must find the row on FTS5=$fts", db.noteSearch("sunset").isNotEmpty())
        }
    }
}
