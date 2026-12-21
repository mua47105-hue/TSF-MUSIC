package com.tsf.music

import com.google.common.util.concurrent.ListenableFuture
import java.util.concurrent.CancellationException

/**
 * #88 — lifecycle-safe owner for an asynchronously built handle.
 *
 * A `MediaController` bind completes on a binder thread and may land after
 * the activity is destroyed. Completion and teardown share one lock: a
 * handle that completes after [close] is released immediately instead of
 * being stored on a dead owner, and [close] releases an already completed
 * handle exactly once.
 */
internal class DeferredHandle<T>(
    private val build: () -> ListenableFuture<T>,
    private val release: (T) -> Unit,
    private val onFailure: (Throwable) -> Unit,
) {
    private val lock = Any()
    private var closed = false
    private var future: ListenableFuture<T>? = null
    private var value: T? = null

    fun start() {
        val pending = try {
            build()
        } catch (t: Throwable) {
            onFailure(t)
            return
        }
        synchronized(lock) {
            if (closed) {
                pending.cancel(true)
                return
            }
            future = pending
        }
        pending.addListener(
            {
                val built = try {
                    pending.get()
                } catch (c: CancellationException) {
                    return@addListener
                } catch (t: Throwable) {
                    onFailure(t)
                    return@addListener
                }
                val releaseNow = synchronized(lock) {
                    if (closed) {
                        true
                    } else {
                        value = built
                        false
                    }
                }
                if (releaseNow) release(built)
            },
            { runnable -> runnable.run() },
        )
    }

    fun current(): T? = synchronized(lock) { value }

    fun close() {
        val toRelease: T?
        val pending: ListenableFuture<T>?
        synchronized(lock) {
            closed = true
            toRelease = value
            value = null
            pending = future
            future = null
        }
        pending?.cancel(true)
        toRelease?.let(release)
    }
}
