package com.tsf.music

import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

/**
 * #88 — a MediaController bind that lands after `onDestroy` must be released,
 * never stored on the destroyed activity; an already stored handle is
 * released exactly once.
 */
class DeferredHandleTest {

    @Test
    fun completedHandleIsStoredAndReleasedExactlyOnceOnClose() {
        val future = SettableFuture.create<String>()
        val released = mutableListOf<String>()
        val handle = DeferredHandle({ future }, { released += it }, { throw it })

        handle.start()
        future.set("controller")
        assertEquals("controller", handle.current())

        handle.close()
        assertNull(handle.current())
        assertEquals(listOf("controller"), released)
        handle.close()
        assertEquals("second close must not double-release", listOf("controller"), released)
    }

    @Test
    fun handleCompletingAfterCloseIsReleasedImmediatelyAndNotStored() {
        val future = ManualFuture<String>()
        val released = mutableListOf<String>()
        val handle = DeferredHandle({ future }, { released += it }, { throw it })

        handle.start()
        handle.close()
        future.complete("late-controller")

        assertNull("a late completion must not be stored", handle.current())
        assertEquals(listOf("late-controller"), released)
    }

    @Test
    fun failedBindIsReportedAndNothingIsStored() {
        val future = SettableFuture.create<String>()
        val failures = mutableListOf<Throwable>()
        val handle = DeferredHandle({ future }, {}, { failures += it })

        handle.start()
        future.setException(IllegalStateException("bind failed"))

        assertNull(handle.current())
        assertEquals(1, failures.size)
        val reported = failures.single()
        val rootCause = (reported as? java.util.concurrent.ExecutionException)?.cause ?: reported
        assertTrue(rootCause is IllegalStateException)
    }

    @Test
    fun buildFailureIsReportedAndCloseStaysSafe() {
        val failures = mutableListOf<Throwable>()
        val handle = DeferredHandle<String>({ throw IllegalStateException("builder failed") }, {}, { failures += it })

        handle.start()
        handle.close()

        assertNull(handle.current())
        assertEquals(1, failures.size)
    }

    /** A future whose completion can land even after a (non-effective) cancel. */
    private class ManualFuture<T> : ListenableFuture<T> {
        private val listeners = mutableListOf<Runnable>()
        private var done = false
        private var cancelled = false
        private var result: T? = null
        private var failure: Throwable? = null

        fun complete(value: T) {
            synchronized(this) {
                if (done) return
                result = value
                done = true
            }
            listeners.forEach { it.run() }
        }

        override fun addListener(listener: Runnable, executor: Executor) {
            synchronized(this) { listeners += Runnable { executor.execute(listener) } }
        }

        override fun cancel(mayInterruptIfRunning: Boolean): Boolean {
            // Deliberately non-conforming: reports cancel but still delivers
            // a completion, the exact race the closed check must absorb.
            synchronized(this) { cancelled = true }
            return true
        }

        override fun isCancelled(): Boolean = synchronized(this) { cancelled }

        override fun isDone(): Boolean = synchronized(this) { done }

        override fun get(): T {
            synchronized(this) {
                failure?.let { throw it }
                if (!done) throw IllegalStateException("not done")
                @Suppress("UNCHECKED_CAST")
                return result as T
            }
        }

        override fun get(timeout: Long, unit: TimeUnit): T = get()
    }
}
