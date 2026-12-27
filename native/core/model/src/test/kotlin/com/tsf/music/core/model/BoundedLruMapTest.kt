package com.tsf.music.core.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

class BoundedLruMapTest {
    @DisplayName("G7: BoundedLruMap evicts the oldest at cap (LRU-30)")
    @Test
    fun evictsOldest() {
        val m = BoundedLruMap<String, Int>(30)
        for (i in 0 until 31) m.set("k$i", i)
        assertEquals(30, m.size)
        assertFalse(m.has("k0"))
        assertTrue(m.has("k30"))
        assertNull(m.get("k0"))
    }

    @DisplayName("G7: get() refreshes recency (true LRU, not FIFO)")
    @Test
    fun getRefreshesRecency() {
        val m = BoundedLruMap<String, Int>(3)
        m.set("a", 1)
        m.set("b", 2)
        m.set("c", 3)
        assertEquals(1, m.get("a")) // a is hot now
        m.set("d", 4) // b (coldest) goes — NOT a
        assertTrue(m.has("a"))
        assertFalse(m.has("b"))
        assertEquals(3, m.size)
        assertEquals(listOf("c", "a", "d"), listOf("c", "a", "d").filter { m.has(it) })
    }

    @DisplayName("G7: re-set of an existing key refreshes recency and updates value")
    @Test
    fun resetRefreshesRecency() {
        val m = BoundedLruMap<String, Int>(3)
        m.set("a", 1)
        m.set("b", 2)
        m.set("c", 3)
        m.set("a", 10)
        m.set("d", 4)
        assertTrue(m.has("a"))
        assertFalse(m.has("b"))
        assertEquals(10, m.get("a"))
        assertEquals(3, m.size)
    }

    @DisplayName("G7: cap below 1 is a construction error (no silent unbounded map)")
    @Test
    fun capValidation() {
        assertThrows(IllegalArgumentException::class.java) { BoundedLruMap<String, Int>(0) }
        assertThrows(IllegalArgumentException::class.java) { BoundedLruMap<String, Int>(-5) }
    }

    @DisplayName("G7: delete/clear/has/size semantics")
    @Test
    fun deleteClearHasSize() {
        val m = BoundedLruMap<String, String>(2)
        m.set("a", "1")
        m.set("b", "2")
        assertTrue(m.has("b"))
        assertEquals("2", m.get("b"))
        m.delete("b")
        assertFalse(m.has("b"))
        assertNull(m.get("b"))
        assertEquals(1, m.size)
        m.clear()
        assertEquals(0, m.size)
        assertEquals(0, m.size)
        // after delete, new insert fits within cap
        m.set("c", "3")
        m.set("d", "4")
        assertEquals(2, m.size)
        assertTrue(m.has("c") && m.has("d"))
    }

    @DisplayName("G7: nullable stored value still refreshes recency")
    @Test
    fun nullableValueRecency() {
        val m = BoundedLruMap<String, Int?>(3)
        m.set("a", null)
        m.set("b", 2)
        m.set("c", 3)
        assertNull(m.get("a")) // present null value refreshes
        m.set("d", 4)
        assertTrue(m.has("a"))
        assertFalse(m.has("b"))
    }

    @DisplayName("G7: concurrent set/get/delete/has never throws or exceeds cap")
    @Test
    fun concurrentAccessIsThreadSafe() {
        val m = BoundedLruMap<Int, Int>(8)
        val failures = java.util.concurrent.ConcurrentLinkedQueue<Throwable>()
        val rounds = 8
        val workersPerRound = 4
        repeat(rounds) { round ->
            val start = java.util.concurrent.CountDownLatch(1)
            val done = java.util.concurrent.CountDownLatch(workersPerRound)
            val workers = (0 until workersPerRound).map { workerIndex ->
                Thread {
                    try {
                        start.await()
                        val random = java.util.Random(round * 31L + workerIndex)
                        repeat(5_000) { op ->
                            val key = random.nextInt(24)
                            when (op % 7) {
                                0 -> m.set(key, op)
                                1 -> m.get(key)
                                2 -> m.delete(key)
                                3 -> m.has(key)
                                4 -> assertTrue(m.size <= 8, "size ${m.size} exceeds cap 8")
                                5 -> m.set(key, op)
                                else -> m.get(key)
                            }
                        }
                    } catch (t: Throwable) {
                        failures.add(t)
                    } finally {
                        done.countDown()
                    }
                }
            }
            workers.forEach { it.start() }
            start.countDown()
            assertTrue(done.await(30, java.util.concurrent.TimeUnit.SECONDS))
            workers.forEach { it.join(5_000) }
            assertTrue(m.size <= 8, "size ${m.size} exceeds cap 8 after round $round")
        }
        assertTrue(failures.isEmpty(), "concurrent BoundedLruMap access failed: ${failures.peek()}")
    }
}
