package com.tsf.music.core.network

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Minimal AbortController/AbortSignal pair matching the provider-layer
 * contract (`init.signal` + click-time cancellation).
 */
class AbortSignal {
    private val lock = Any()
    private var abortedFlag = false
    private val listeners = mutableListOf<() -> Unit>()

    val aborted: Boolean
        get() = synchronized(lock) { abortedFlag }

    val isAborted: Boolean
        get() = aborted

    /** Register a one-shot abort callback; returns a remover. */
    fun onAbort(listener: () -> Unit): () -> Unit {
        val fireNow = synchronized(lock) {
            if (abortedFlag) true
            else {
                listeners.add(listener)
                false
            }
        }
        if (fireNow) listener()
        return {
            synchronized(lock) { listeners.remove(listener) }
        }
    }

    fun addEventListener(listener: () -> Unit): () -> Unit = onAbort(listener)

    internal fun abort() {
        val toFire = synchronized(lock) {
            if (abortedFlag) return
            abortedFlag = true
            val copy = listeners.toList()
            listeners.clear()
            copy
        }
        for (fn in toFire) {
            try {
                fn()
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                // Abort listeners are best-effort, but never silently swallowed (G8).
                NetworkRuntime.bestEffortFailure("fetch.abortListener", t)
            }
        }
    }
}

class AbortController {
    val signal: AbortSignal = AbortSignal()
    fun abort() = signal.abort()
}

class FetchException(message: String) : Exception(message)

/** Request shape for the bounded fetch seam. */
data class FetchInit(
    val method: String = "GET",
    val headers: Map<String, String> = emptyMap(),
    val body: String? = null,
    /** Caller-supplied cancellation signal (honored end-to-end). */
    val signal: AbortSignal? = null,
)

/** Minimal response wrapper over the OkHttp response. */
data class FetchResponse(
    val status: Int,
    val body: String,
) {
    val ok: Boolean get() = status in 200..299
    fun json(): JsonElement = Json.parseToJsonElement(body)
}

/** Injectable fetch seam — youtube/others thread their stub through this. */
fun interface FetchFn {
    suspend fun fetch(url: String, init: FetchInit, signal: AbortSignal?): FetchResponse
}

data class FetchWithTimeoutOptions(
    val timeoutMs: Int = PROVIDER_FETCH_TIMEOUT_MS,
    val fetchImpl: FetchFn? = null,
)

private val sharedHttpClient: OkHttpClient by lazy {
    OkHttpClient.Builder().build()
}

private val timerExecutor = Executors.newSingleThreadScheduledExecutor { r ->
    Thread(r, "tsf-fetch-timeout").apply { isDaemon = true }
}

/** Real OkHttp-backed fetch honoring the combined abort signal. */
val defaultFetch: FetchFn = FetchFn { url, init, signal ->
    val requestBuilder = Request.Builder().url(url)
    for ((k, v) in init.headers) requestBuilder.header(k, v)
    val method = init.method.uppercase()
    if (method == "GET" || method == "HEAD") {
        if (method == "HEAD") requestBuilder.head() else requestBuilder.get()
    } else {
        val mediaType = init.headers.entries
            .firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }
            ?.value
            ?.toMediaTypeOrNull()
        requestBuilder.method(method, (init.body ?: "").toRequestBody(mediaType))
    }
    val call = sharedHttpClient.newCall(requestBuilder.build())
    val remover = signal?.onAbort { call.cancel() }
    try {
        if (signal?.aborted == true) throw FetchException("aborted")
        val response = kotlinx.coroutines.withContext(Dispatchers.IO) {
            call.execute()
        }
        val text = kotlinx.coroutines.withContext(Dispatchers.IO) {
            response.use { it.body.string() }
        }
        FetchResponse(response.code, text)
    } finally {
        remover?.invoke()
    }
}

/**
 * A1/A2 — fetchWithTimeout.
 *
 * - pre-aborted outer signal rejects `aborted before start` without opening
 *   a request;
 * - timeout rejects exactly `provider fetch timeout after ${timeoutMs}ms`;
 * - outer abort aborts the request and rejects `aborted` instantly;
 * - settle-once latch guarantees the caller settles within budget even when
 *   an injected fetch ignores the abort signal.
 */
suspend fun fetchWithTimeout(
    url: String,
    init: FetchInit = FetchInit(),
    options: FetchWithTimeoutOptions = FetchWithTimeoutOptions(),
): FetchResponse = suspendCancellableCoroutine { cont ->
    val outer = init.signal
    if (outer?.aborted == true) {
        cont.resumeWithException(FetchException("aborted before start"))
        return@suspendCancellableCoroutine
    }
    val timeoutMs = options.timeoutMs
    // Route through effectiveFetch() so the documented NetworkRuntime.fetchImpl
    // seam actually works (tests inject a bounded local fetch; production uses
    // the real OkHttp default). Wiring the seam here is what keeps provider
    // tests deterministic instead of silently hitting live endpoints.
    val doFetch = options.fetchImpl ?: effectiveFetch()
    val ctrl = AbortController()
    val settled = AtomicBoolean(false)
    // Tie the fetch job to the caller's structured concurrency: cancelling
    // the caller, aborting, or timing out cancels this child scope, so the
    // in-flight fetch can never outlive the call.
    val fetchScope = CoroutineScope(SupervisorJob(cont.context[Job]) + Dispatchers.IO)
    var timer: ScheduledFuture<*>? = null
    var removeOuter: (() -> Unit)? = null

    fun cleanup() {
        try {
            timer?.cancel(false)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            NetworkRuntime.bestEffortFailure("fetch.cleanup.timerCancel", t)
        }
        try {
            fetchScope.cancel()
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            NetworkRuntime.bestEffortFailure("fetch.cleanup.scopeCancel", t)
        }
        try {
            removeOuter?.invoke()
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            NetworkRuntime.bestEffortFailure("fetch.cleanup.abortHandler", t)
        }
    }

    fun fail(error: Throwable, onSettle: (() -> Unit)? = null) {
        if (settled.compareAndSet(false, true)) {
            cleanup()
            try {
                onSettle?.invoke()
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                NetworkRuntime.bestEffortFailure("fetch.settle.onSettle", t)
            }
            if (cont.isActive) cont.resumeWithException(error)
        }
    }

    fun succeed(response: FetchResponse) {
        if (settled.compareAndSet(false, true)) {
            cleanup()
            if (cont.isActive) cont.resume(response)
        }
    }

    removeOuter = outer?.onAbort {
        // Settle the caller FIRST, then propagate cancellation to the in-flight
        // fetch. Reversing this order let the fetch's own abort error win the
        // settle-once latch (a real race: callers saw 'injected-abort' instead
        // of the contract's 'aborted'). The latch still guards late completions.
        // Abort before resuming the continuation so observers see the abort
        // deterministically the moment the call returns.
        fail(FetchException("aborted")) { ctrl.abort() }
    }
    if (settled.get()) return@suspendCancellableCoroutine

    timer = timerExecutor.schedule(
        {
            // Same settle-first ordering as outer abort: the timeout message is
            // the contract, so the caller must be settled before the in-flight
            // fetch is cancelled and can report its own error. The abort runs
            // before the continuation resumes so the hung fetch observes it.
            fail(FetchException("provider fetch timeout after ${timeoutMs}ms")) { ctrl.abort() }
        },
        timeoutMs.toLong(),
        TimeUnit.MILLISECONDS,
    )

    cont.invokeOnCancellation {
        settled.set(true)
        cleanup()
        ctrl.abort()
    }

    fetchScope.launch {
        try {
            val response = doFetch.fetch(url, init.copy(signal = null), ctrl.signal)
            succeed(response)
        } catch (ce: CancellationException) {
            // Cancellation is control flow, never an injected fetch error.
            // If the child was cancelled independently while the caller is
            // still suspended, settle it honestly instead of hanging.
            if (!settled.get() && cont.isActive) {
                fail(FetchException("fetch cancelled"))
            }
            throw ce
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            fail(t)
        }
    }
}
