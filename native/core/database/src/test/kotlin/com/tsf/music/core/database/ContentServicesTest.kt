package com.tsf.music.core.database

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** E5–E8/E12 — real SQLite CRUD with counted LRU eviction and serialized writes. */
class ContentServicesTest {
    init { TestSqlite.install() }
    @TempDir lateinit var dir: Path

    private fun db(name: String) = AppContentDb(dir.resolve(name).toString())

    @Test
    @DisplayName("E6: story sanitizer is exact; blank is no-op; createdAt survives update; remove-absent false")
    fun e6Stories() {
        assertEquals("a\n\nb", ContentSanitizer.storyText("a\n\n\n\nb\u0001"))
        assertEquals(500, ContentSanitizer.storyText("x".repeat(900)).length)
        db("stories.db").use { d ->
            val svc = StoriesService(d)
            assertNull(svc.setStory("k", "   ", 1L))
            val first = svc.setStory("k", "first", 100L)!!
            val second = svc.setStory("k", "second", 200L)!!
            assertEquals(first.createdAt, second.createdAt)
            assertEquals(200L, second.updatedAt)
            assertEquals("second", svc.getStory("k")?.text)
            assertEquals(listOf("k"), svc.listStories().map { it.recordingKey })
            assertTrue(svc.removeStory("k"))
            assertFalse(svc.removeStory("k"))
        }
    }

    @Test
    @DisplayName("E7: memory tag id is per-second; re-tag keeps original at; note cap 240; LRU 500")
    fun e7MemoryTags() {
        assertEquals("k:5", memoryTagId("k", 5_500L))
        assertEquals("k:0", memoryTagId("k", -100L))
        assertEquals(240, ContentSanitizer.memoryNote("y".repeat(400)).length)
        db("tags.db").use { d ->
            val svc = MemoryTagsService(d)
            val first = svc.attach("k", 5_100L, "first note")!!
            val again = svc.attach("k", 5_900L, "updated note")!!
            assertEquals(first.id, again.id)
            assertEquals(5_100L, again.at) // original moment preserved
            assertEquals("updated note", svc.list("k").first().note)
            for (i in 0 until 500) svc.attach("bulk$i", (i + 10) * 1000L, "note $i")
            assertEquals(500, svc.count()) // never cap+1
            assertEquals("bulk499", svc.list().first().recordingKey) // newest survives
        }
    }

    @Test
    @DisplayName("E8: bookmark id/snap/label/gesture are exact; re-save keeps createdAt; caps 50/500")
    fun e8Bookmarks() {
        assertEquals("k:1", bookmarkIdOf("k", 1_234L))
        assertEquals(1_000L, snapBookmarkPosition(1_499L))
        assertEquals(2_000L, snapBookmarkPosition(1_500L))
        assertEquals(0L, snapBookmarkPosition(-5L))
        assertEquals("1:05", bookmarkTimeLabel(65_432L))
        assertEquals("1:00", bookmarkTimeLabel(59_500L))
        assertEquals("0:00", bookmarkTimeLabel(-1L))
        assertEquals("bookmark", classifyPress(550L, 10f))
        assertEquals("scrub", classifyPress(549L, 10f))
        assertEquals("scrub", classifyPress(550L, 11f))

        db("marks.db").use { d ->
            val svc = BookmarksService(d)
            val first = svc.add("k", 1_200L, "one", 100L)!!
            val again = svc.add("k", 1_400L, "two", 200L)!! // same second (rounds to 1)
            assertEquals(first.id, again.id)
            assertEquals(first.createdAt, again.createdAt)
            assertEquals("two", svc.list("k").first().note)
            for (i in 0 until 50) svc.add("bulk", (i + 10) * 1000L, "n$i", (i + 10) * 1000L)
            assertEquals(50, svc.list("bulk").size)
            assertTrue(svc.count() <= 500)
        }
    }

    @Test
    @DisplayName("E5: counted eviction under a backwards clock rests at cap, never cap+1")
    fun e5CountedEviction() {
        db("evict.db").use { d ->
            val svc = StoriesService(d)
            for (i in 1..1000) svc.setStory("s$i", "text $i", i.toLong())
            assertEquals(1000, svc.count())
            // Fresh row has the OLDEST updatedAt; the skip must not consume an eviction.
            svc.setStory("fresh", "brand new", 0L)
            assertEquals(1000, svc.count())
            assertNotNull(svc.getStory("fresh"))
        }
    }

    @Test
    @DisplayName("E5: concurrent rapid taps serialize — no lost updates, cap never exceeded")
    fun e5ConcurrentMutations() {
        db("concurrent.db").use { d ->
            val svc = StoriesService(d)
            val pool = Executors.newFixedThreadPool(8)
            val start = CountDownLatch(1)
            val tasks = ArrayList<java.util.concurrent.Future<*>>()
            for (i in 1..200) {
                tasks += pool.submit {
                    start.await()
                    svc.setStory("c$i", "text $i", i.toLong())
                }
            }
            // 50 taps on ONE key: @Synchronized serialization keeps exactly one row.
            for (i in 1..50) {
                tasks += pool.submit {
                    start.await()
                    svc.setStory("same", "tap $i", i.toLong())
                }
            }
            start.countDown()
            tasks.forEach { it.get(60, TimeUnit.SECONDS) }
            pool.shutdown()
            assertTrue(pool.awaitTermination(60, TimeUnit.SECONDS))
            assertEquals(201, svc.count())
            assertEquals(1, svc.listStories().count { it.recordingKey == "same" })
            for (i in 1..200) assertNotNull(svc.getStory("c$i"))
        }
    }

    @Test
    @DisplayName("E8: global cap 500 evicts oldest across recordings FIFO; note cap 120; no streamUrl field")
    fun e8GlobalCap() {
        db("global.db").use { d ->
            val svc = BookmarksService(d)
            for (i in 0 until 600) svc.add("r$i", (i + 1) * 1000L, "n$i", (i + 1) * 1000L)
            assertEquals(500, svc.count())
            val evicted = d.allBookmarks().count { b ->
                b.recordingKey.removePrefix("r").toIntOrNull()?.let { it < 100 } == true
            }
            assertEquals(0, evicted, "oldest 100 must be evicted across recordings")
            assertTrue(svc.list("r599").isNotEmpty(), "the just-saved row must survive")
        }
        assertEquals(120, ContentSanitizer.bookmarkNote("x".repeat(400)).length)
        assertFalse(BookmarkRow::class.java.declaredFields.any {
            it.name.contains("streamUrl", ignoreCase = true)
        })
    }

    @Test
    @DisplayName("E12: session snapshots cap seeds at 25, FIFO max 3, exact row shape")
    fun e12Snapshots() {
        db("sessions.db").use { d ->
            val svc = SessionSnapshotsService(d)
            val seeds = (0 until 30).map { "t$it" }
            val row = svc.save("vibe", seeds, 1_000L, 2_000L)
            assertEquals("2000", row.id)
            assertEquals(25, row.seedTrackIds.size)
            svc.save("v2", listOf("a"), 2_000L, 3_000L)
            svc.save("v3", listOf("b"), 3_000L, 4_000L)
            svc.save("v4", listOf("c"), 4_000L, 5_000L)
            assertEquals(3, svc.all().size)
            assertNull(svc.all().firstOrNull { it.id == "2000" })
            assertEquals(listOf("c"), svc.all().last().seedTrackIds)
        }
    }
}
