package com.tsf.music.core.audio

import kotlinx.coroutines.CancellationException

/**
 * Re-throws coroutine cancellation out of a defensive `catch (Throwable)`.
 *
 * Cancellation is not a failure to absorb: swallowing it prevents structured
 * concurrency from tearing down cancelled work (service teardown, scope cancel,
 * test cancellation). Every blanket `catch (Throwable)` in this module calls
 * this first, so only genuine engine/store failures degrade to the honest
 * fallback (D4/D18/D29 etc.) while cancellation always propagates to the caller.
 */
internal fun rethrowCancellation(thrown: Throwable) {
    if (thrown is CancellationException) throw thrown
}
