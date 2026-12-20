package com.tsf.music.core.mindbeat

import kotlinx.coroutines.CancellationException

/**
 * P1 #22 — `runCatching` that never swallows coroutine cancellation.
 *
 * Non-cancellation failures still become [Result.failure] so surface
 * fallbacks keep their existing degraded behaviour, while cancellation
 * always propagates to the caller's scope.
 */
internal inline fun <T> runCatchingCancellable(block: () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (c: CancellationException) {
        throw c
    } catch (t: Throwable) {
        Result.failure(t)
    }
