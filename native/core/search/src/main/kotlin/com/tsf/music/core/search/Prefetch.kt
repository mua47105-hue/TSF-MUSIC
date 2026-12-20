package com.tsf.music.core.search

import kotlinx.coroutines.CancellationException

import com.tsf.music.core.network.AbortController
import com.tsf.music.core.network.NetworkRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * SEARCH PREFETCH (MAGNUM OPUS F2) — at 3+ characters the typeahead
 * pipeline fires in parallel with the 700 ms debounce, warming the
 * retrieve LRU-200 cache.
 *
 * Exact Kotlin port of `src/search/prefetch.ts` contract (invariant B25):
 *   • fires ≥3 trimmed chars
 *   • learning hard-disabled, kv plumbing passed through
 *   • one fire per query while flying; newer aborts older
 *   • cancel on empty/clear/unmount; real search rides the shared job
 */

data class SearchPrefetchConfig(
    /** Below 3 characters provider results are noise (prefix flood). */
    val minLength: Int = 3,
    /** The cache-hit budget a prefetched query answers inside. */
    val hitBudgetMs: Int = 50,
)

val SEARCH_PREFETCH: SearchPrefetchConfig = SearchPrefetchConfig()

/** The prefetch gate: trimmed query length ≥ SEARCH_PREFETCH.minLength. */
fun shouldPrefetch(query: String): Boolean =
    query.trim().length >= SEARCH_PREFETCH.minLength

/**
 * The prefetch's deps: learning hard-disabled, kv plumbing REAL.
 * Fallbacks keep a deps-less prefetch a no-op rather than a landmine.
 */
fun prefetchDeps(real: EngineDeps? = null): EngineDeps =
    object : EngineDeps {
        override suspend fun <T> kvGet(key: String): T? = real?.kvGet<T>(key)
        override suspend fun kvSet(key: String, value: Any?) {
            real?.kvSet(key, value)
        }

        override suspend fun eventsSince(ts: Long): List<LearnEvent> =
            real?.eventsSince(ts) ?: emptyList()

        override fun disabled(): Boolean = true
        override fun artistAffinity(artist: String): Double =
            real?.artistAffinity(artist) ?: 0.0

        override fun mutedArtists(): Set<String> =
            real?.mutedArtists() ?: emptySet()

        override fun sessionVibe(): SessionVibe? = real?.sessionVibe()
        override fun trackEnergy(title: String, artist: String): Double? =
            real?.trackEnergy(title, artist)
    }

private val prefetchScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
private val prefetchLock = Any()
private var ctrl: AbortController? = null
private var job: Job? = null
private var lastQuery: String = ""
private var injectedEngine: SearchEngine? = null // tests only

/** Fire the prefetch for a query (no-op below the length gate). */
fun prefetchSearch(query: String, realDeps: EngineDeps? = null) {
    val q = query.trim()
    if (!shouldPrefetch(q)) return
    synchronized(prefetchLock) {
        if (q == lastQuery && ctrl != null) return // same query already flying
    }
    cancelPrefetch()
    val myCtrl = AbortController()
    val engine = injectedEngine ?: ::searchMusicV2
    val deps = prefetchDeps(realDeps)
    synchronized(prefetchLock) {
        lastQuery = q
        ctrl = myCtrl
        val myJob = prefetchScope.launch {
            try {
                engine(q, SearchV2Options(signal = myCtrl.signal, deps = deps))
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                NetworkRuntime.bestEffortFailure("search.prefetch", t)
            } finally {
                synchronized(prefetchLock) {
                    if (ctrl === myCtrl) {
                        ctrl = null
                        if (job === coroutineContext[Job]) job = null
                    }
                }
            }
        }
        job = myJob
    }
}

/** Cancel on empty/clear/unmount — the generation dies, nothing lands. */
fun cancelPrefetch() {
    val (oldCtrl, oldJob) = synchronized(prefetchLock) {
        val c = ctrl
        val j = job
        ctrl = null
        job = null
        lastQuery = ""
        c to j
    }
    oldCtrl?.abort()
    oldJob?.cancel()
}

/** Test hooks. */
fun setSearchEngineForTests(fn: SearchEngine?) {
    synchronized(prefetchLock) { injectedEngine = fn }
}

fun prefetchInFlight(): Boolean = synchronized(prefetchLock) { ctrl != null }
