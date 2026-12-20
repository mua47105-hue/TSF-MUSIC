package com.tsf.music.core.search

import com.tsf.music.core.model.Track
import com.tsf.music.core.network.AbortSignal
import com.tsf.music.core.network.NetworkRuntime
import com.tsf.music.core.network.mergeUniqueTracks
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async

/**
 * YT APPEND CONTROLLER — the single-flighted continuation walk behind
 * YouTube search pagination (R8-P3).
 *
 * Exact Kotlin port of `src/search/ytAppend.ts` (invariant B26):
 *   • single-flight keyed by generation
 *   • transport failure keeps the token + retry note
 *   • honest end note when the continuation is exhausted
 *   • stale generations swallow every write
 *   • productive append clears a stale error note
 */

const val YT_END_NOTE: String = "That's everything YouTube found"
const val YT_RETRY_NOTE: String = "Couldn't load more — check your connection"

data class YtAppendPage(
    val tracks: List<Track>,
    val continuation: String? = null,
    val error: Boolean = false,
)

data class YtAppendState(
    val hasMore: Boolean,
    val endNote: String? = null,
)

interface YtAppendPorts {
    /** fetch page 2+ (ytSearchMusicMore wrapper) */
    suspend fun fetchMore(cont: String, signal: AbortSignal?): YtAppendPage
    /** current continuation token (null = catalog exhausted) */
    fun getCont(): String?
    fun setCont(c: String?)
    /** live rows mirror (the merge base — NOT the state, the ref) */
    fun getRows(): List<Track>
    /** publish merged rows */
    fun publishRows(rows: List<Track>)
    /** publish pagination state */
    fun publishState(s: YtAppendState)
    /** is this search generation still the current one? */
    fun isCurrentGen(gen: Int): Boolean
    /** abort signal of the generation that started this append */
    fun getSignal(): AbortSignal?
    /** footer spinner (silent top-ups pass nothing) */
    var setBusy: ((Boolean) -> Unit)?
}

/**
 * Single-flight slot — KEYED BY GENERATION: a walk for a live query
 * shares with same-gen callers, but a NEW generation never queues behind
 * a doomed one.
 */
class YtAppendController(
    private val ports: YtAppendPorts,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) {
    private var inFlight: Pair<Int, Deferred<Unit>>? = null

    /** Walk one continuation page. `silent` suppresses the busy spinner. */
    fun append(gen: Int, silent: Boolean = false): Deferred<Unit> {
        val existing = inFlight
        if (existing != null && existing.first == gen) return existing.second // same-gen single-flight
        val cont = ports.getCont() ?: return completedUnit()
        if (!silent) ports.setBusy?.invoke(true)
        var slot: Deferred<Unit>? = null
        val deferred = scope.async(start = CoroutineStart.LAZY) {
            try {
                val page = ports.fetchMore(cont, ports.getSignal())
                if (!ports.isCurrentGen(gen)) return@async // stale — no writes
                if (page.error) {
                    // transport failure — keep the token, stay retryable
                    ports.publishState(YtAppendState(hasMore = true, endNote = YT_RETRY_NOTE))
                    return@async
                }
                if (page.tracks.isNotEmpty()) {
                    val merged = mergeUniqueTracks(ports.getRows(), page.tracks)
                    ports.publishRows(merged)
                }
                ports.setCont(page.continuation)
                ports.publishState(
                    if (page.continuation != null) {
                        YtAppendState(hasMore = true, endNote = null) // clears a stale retry note
                    } else {
                        YtAppendState(hasMore = false, endNote = YT_END_NOTE)
                    },
                )
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                // fetchMore resolves (never rejects) — a throw here is ours
                // and is treated exactly like a transport failure
                if (ports.isCurrentGen(gen)) {
                    ports.publishState(YtAppendState(hasMore = true, endNote = YT_RETRY_NOTE))
                }
                NetworkRuntime.bestEffortFailure("search.ytAppend.append", t)
            } finally {
                if (inFlight?.second === slot) inFlight = null // a newer gen took the slot
                if (!silent && ports.isCurrentGen(gen)) {
                    ports.setBusy?.invoke(false)
                }
            }
        }
        slot = deferred
        inFlight = gen to deferred
        deferred.start()
        return deferred
    }

    private fun completedUnit(): Deferred<Unit> =
        CompletableDeferred<Unit>().apply { complete(Unit) }
}
