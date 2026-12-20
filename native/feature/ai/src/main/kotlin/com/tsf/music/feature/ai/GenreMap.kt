package com.tsf.music.feature.ai

import com.tsf.music.core.model.Track
import kotlinx.coroutines.CancellationException
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * GENRE EXPLORER CORE — exact Kotlin port of `src/ai/genreExplorer.ts`
 * and the GENRE_EXPLORER constants (F26).
 *
 * The map is deterministic: same genres + same seed ⇒ the same bubbles
 * on every device, every run. mulberry32 is a literal 32-bit port; the
 * layout is stratified scatter followed by fixed relaxation passes.
 * Zero image assets and zero extra gesture dependencies.
 */
object GenreExplorerSpec {
    const val SPACE = 1000.0
    const val VIEWPORT = 340.0
    const val MAP_SEED = 1994
    const val MIN_ZOOM = 0.6
    const val MAX_ZOOM = 3.0
    const val PAN_DAMPING = 0.15
    const val PAN_CLAMP_PX = 260.0
    const val TAP_SLOP_PX = 6.0
    const val TAP_MAX_MS = 500L
    const val MIN_RADIUS = 48.0
    const val MAX_RADIUS = 100.0
    const val RELAX_PASSES = 40
    const val RELAX_GAP = 12.0
    const val ROWS_PER_GENRE = 16
    const val ART_MIN_SIZE = 44.0
    const val ART_PROBE_SEED = 7919
    const val ART_PROBE_ROWS_MIN = 3
    const val ART_PROBE_ROWS_JITTER = 2
    const val BUBBLE_OPACITY_BASE = 0.55
    const val BUBBLE_OPACITY_SPAN = 0.4

    const val MAP_HEADER = "Genre Explorer"
    const val MAP_HINT = "DRAG TO PAN · PINCH TO ZOOM · TAP A BUBBLE TO PLAY"
    const val MAP_FOOT = "SAME SEED, SAME MAP — THE TAXONOMY IS THE APP\u2019S GENRE TRUTH (GENRE PRIORS)"

    const val MAP_QUIET = "THE MAP IS QUIET RIGHT NOW — TRY AGAIN"

    fun upper(genre: String): String = genre.uppercase(java.util.Locale.ROOT)
    fun noRowsMessage(genre: String): String = "NO ${upper(genre)} ROWS IN THE CATALOG YET"
    fun queueFailedMessage(genre: String): String = "COULD NOT START ${upper(genre)} — NOTHING RESOLVED"
    fun queuedMessage(genre: String, queued: Int): String = "${upper(genre)} · $queued SONGS"
}

/** Honest per-outcome copy for a genre tap (pure, shared by host + tests). */
sealed interface GenrePlayOutcome {
    data class Queued(val genre: String, val queued: Int) : GenrePlayOutcome
    data class NoRows(val genre: String) : GenrePlayOutcome
    data class QueueFailed(val genre: String) : GenrePlayOutcome
    data object Caught : GenrePlayOutcome
}

fun genrePlayToast(outcome: GenrePlayOutcome): String = when (outcome) {
    is GenrePlayOutcome.Queued -> GenreExplorerSpec.queuedMessage(outcome.genre, outcome.queued)
    is GenrePlayOutcome.NoRows -> GenreExplorerSpec.noRowsMessage(outcome.genre)
    is GenrePlayOutcome.QueueFailed -> GenreExplorerSpec.queueFailedMessage(outcome.genre)
    GenrePlayOutcome.Caught -> GenreExplorerSpec.MAP_QUIET
}

/**
 * Host-side async surface for a genre tap, mirroring the shipped
 * `src/screens/GenreExplorer.tsx` `playGenre` call graph:
 * `searchSaavnClean("${genre} songs", rowsPerGenre)` then `playQueue(rows, 0)`
 * returning the RESOLVED row count. The screen owns the busy guard and the
 * exact per-outcome toast; the host owns the catalog search and queue.
 */
interface GenrePlaybackHost {
    suspend fun searchRows(query: String, limit: Int): List<Track>
    suspend fun playQueue(tracks: List<Track>, startIndex: Int): Int
}

/**
 * Exact genre-tap lifecycle (F26): clean search → empty rows = [GenrePlayOutcome.NoRows];
 * zero resolved queue entries = [GenrePlayOutcome.QueueFailed]; positive resolved count =
 * [GenrePlayOutcome.Queued]; any other failure = [GenrePlayOutcome.Caught].
 * [CancellationException] is never swallowed.
 */
suspend fun playGenreOutcome(
    genre: String,
    host: GenrePlaybackHost,
): GenrePlayOutcome {
    return try {
        val rows = host.searchRows("$genre songs", GenreExplorerSpec.ROWS_PER_GENRE)
        if (rows.isEmpty()) {
            GenrePlayOutcome.NoRows(genre)
        } else {
            val queued = host.playQueue(rows, 0)
            if (queued <= 0) GenrePlayOutcome.QueueFailed(genre) else GenrePlayOutcome.Queued(genre, queued)
        }
    } catch (c: CancellationException) {
        throw c
    } catch (_: Throwable) {
        GenrePlayOutcome.Caught
    }
}

data class GenrePrior(val energy: Double, val valence: Double)

data class GenreBubble(
    val genre: String,
    var x: Double,
    var y: Double,
    val radius: Double,
    val energy: Double,
    val valence: Double,
)

data class ScreenPoint(val left: Double, val top: Double, val size: Double)

data class GenreArt(val uri: String, val needsProbe: Boolean)

/** The 26-genre taxonomy, in the exact insertion order of GENRE_PRIORS. */
val GENRE_PRIORS: Map<String, GenrePrior> = linkedMapOf(
    "bollywood" to GenrePrior(0.55, 0.55),
    "punjabi" to GenrePrior(0.7, 0.65),
    "pop" to GenrePrior(0.6, 0.6),
    "rap" to GenrePrior(0.75, 0.45),
    "hip-hop" to GenrePrior(0.75, 0.45),
    "lofi" to GenrePrior(0.25, 0.5),
    "edm" to GenrePrior(0.85, 0.6),
    "electronic" to GenrePrior(0.8, 0.55),
    "rock" to GenrePrior(0.75, 0.5),
    "metal" to GenrePrior(0.9, 0.3),
    "sufi" to GenrePrior(0.5, 0.5),
    "qawwali" to GenrePrior(0.6, 0.55),
    "ghazal" to GenrePrior(0.25, 0.35),
    "classical" to GenrePrior(0.25, 0.5),
    "instrumental" to GenrePrior(0.3, 0.5),
    "retro" to GenrePrior(0.5, 0.6),
    "indie" to GenrePrior(0.45, 0.5),
    "kpop" to GenrePrior(0.75, 0.65),
    "devotional" to GenrePrior(0.3, 0.6),
    "bhajan" to GenrePrior(0.3, 0.6),
    "romantic" to GenrePrior(0.4, 0.6),
    "sad" to GenrePrior(0.3, 0.25),
    "party" to GenrePrior(0.85, 0.7),
    "workout" to GenrePrior(0.85, 0.55),
    "sleep" to GenrePrior(0.12, 0.4),
    "focus" to GenrePrior(0.35, 0.45),
)

private val NEUTRAL_PRIOR = GenrePrior(0.5, 0.5)

/** mulberry32 — deterministic seeded PRNG, bit-exact with the TS port. */
fun mulberry32(seed: Int): () -> Double {
    var a = seed
    return {
        a = a or 0
        a += 0x6D2B79F5
        var t = (a xor (a ushr 15)) * (1 or a) // Math.imul(a ^ (a >>> 15), 1 | a)
        t = (t + (t xor (t ushr 7)) * (61 or t)) xor t // Math.imul(t ^ (t >>> 7), 61 | t)
        ((t xor (t ushr 14)).toLong() and 0xFFFFFFFFL) / 4294967296.0
    }
}

private fun clamp01(v: Double): Double =
    if (v.isFinite()) max(0.0, min(1.0, v)) else 0.0

/**
 * The map (pure). `genres == null` or empty ⇒ the full 26-genre taxonomy.
 * Unknown keys get the neutral prior. Returned map preserves key order.
 */
fun genreMapLayout(genres: List<String>?, seed: Int): LinkedHashMap<String, GenreBubble> {
    val keys = (if (!genres.isNullOrEmpty()) genres else GENRE_PRIORS.keys.toList()).filter { it.isNotEmpty() }
    val rand = mulberry32(seed)
    val space = GenreExplorerSpec.SPACE
    val cols = ceil(sqrt(keys.size.toDouble())).toInt()
    val cell = space / cols
    val bubbles = keys.mapIndexed { i, genre ->
        val prior = GENRE_PRIORS[genre] ?: NEUTRAL_PRIOR
        val cx = (i % cols) * cell + cell / 2.0
        val cy = floor(i.toDouble() / cols) * cell + cell / 2.0
        val radius = GenreExplorerSpec.MIN_RADIUS +
            (GenreExplorerSpec.MAX_RADIUS - GenreExplorerSpec.MIN_RADIUS) * clamp01(prior.energy)
        GenreBubble(
            genre = genre,
            x = min(space - radius, max(radius, cx + (rand() - 0.5) * cell * 0.6)),
            y = min(space - radius, max(radius, cy + (rand() - 0.5) * cell * 0.6)),
            radius = radius,
            energy = prior.energy,
            valence = prior.valence,
        )
    }

    for (pass in 0 until GenreExplorerSpec.RELAX_PASSES) {
        for (i in bubbles.indices) {
            for (j in i + 1 until bubbles.size) {
                val a = bubbles[i]
                val b = bubbles[j]
                val dx = b.x - a.x
                val dy = b.y - a.y
                val rawDist = sqrt(dx * dx + dy * dy)
                val dist = if (rawDist == 0.0) 0.001 else rawDist
                val overlap = a.radius + b.radius + GenreExplorerSpec.RELAX_GAP - dist
                if (overlap > 0) {
                    val push = overlap / 2.0
                    val ux = dx / dist
                    val uy = dy / dist
                    a.x = max(a.radius, min(space - a.radius, a.x - ux * push))
                    a.y = max(a.radius, min(space - a.radius, a.y - uy * push))
                    b.x = max(b.radius, min(space - b.radius, b.x + ux * push))
                    b.y = max(b.radius, min(space - b.radius, b.y + uy * push))
                }
            }
        }
    }

    val out = LinkedHashMap<String, GenreBubble>(bubbles.size)
    bubbles.forEach { out[it.genre] = it }
    return out
}

/** Pan/zoom view transform (pure): the same math for render and hit-test. */
fun mapToScreen(
    bubble: GenreBubble,
    zoom: Double,
    panX: Double,
    panY: Double,
    viewport: Double = GenreExplorerSpec.VIEWPORT,
): ScreenPoint {
    val scale = zoom * (viewport / GenreExplorerSpec.SPACE)
    return ScreenPoint(
        left = (bubble.x - bubble.radius) * scale + panX,
        top = (bubble.y - bubble.radius) * scale + panY,
        size = bubble.radius * 2.0 * scale,
    )
}

fun mapToScreen(
    bubble: GenreBubble,
    zoom: Float,
    panX: Float,
    panY: Float,
    viewport: Float = GenreExplorerSpec.VIEWPORT.toFloat(),
): ScreenPoint = mapToScreen(bubble, zoom.toDouble(), panX.toDouble(), panY.toDouble(), viewport.toDouble())

fun clampPan(x: Double, y: Double): Pair<Double, Double> {
    val clamp = GenreExplorerSpec.PAN_CLAMP_PX
    return x.coerceIn(-clamp, clamp) to y.coerceIn(-clamp, clamp)
}

/** A release is a tap only when travel ≤ 6px AND duration ≤ 500ms. */
fun isTap(travelPx: Double, elapsedMs: Long): Boolean =
    travelPx <= GenreExplorerSpec.TAP_SLOP_PX && elapsedMs <= GenreExplorerSpec.TAP_MAX_MS

/**
 * Hit-test in screen space: nearest bubble center inside its own circle
 * wins. Uses the exact same mapToScreen transform as the renderer.
 */
fun hitTestGenreBubble(
    map: Map<String, GenreBubble>,
    localX: Double,
    localY: Double,
    zoom: Double,
    panX: Double,
    panY: Double,
    viewport: Double = GenreExplorerSpec.VIEWPORT,
): GenreBubble? {
    var best: GenreBubble? = null
    var bestDist = Double.MAX_VALUE
    for (bubble in map.values) {
        val screen = mapToScreen(bubble, zoom, panX, panY, viewport)
        val cx = screen.left + screen.size / 2.0
        val cy = screen.top + screen.size / 2.0
        val dist = sqrt((localX - cx) * (localX - cx) + (localY - cy) * (localY - cy))
        if (dist <= screen.size / 2.0 && dist < bestDist) {
            best = bubble
            bestDist = dist
        }
    }
    return best
}

/** FIX-D3: a miss is cached as '' just like a hit — never re-probed. */
fun cachedGenreArt(cache: MutableMap<String, String>, genre: String): GenreArt {
    if (!cache.containsKey(genre)) return GenreArt("", needsProbe = true)
    return GenreArt(cache[genre] ?: "", needsProbe = false)
}

fun storeGenreArt(cache: MutableMap<String, String>, genre: String, probe: String?) {
    cache[genre] = probe ?: ""
}

/** Deterministic probe seed per genre (used to choose the probe row count). */
fun genreProbeSeed(genre: String): Int = genre.length * GenreExplorerSpec.ART_PROBE_SEED

fun genreProbeRowCount(genre: String): Int {
    val rand = mulberry32(genreProbeSeed(genre))
    return GenreExplorerSpec.ART_PROBE_ROWS_MIN +
        floor(rand() * GenreExplorerSpec.ART_PROBE_ROWS_JITTER).toInt()
}

/** The shipped map viewport is a fixed 340 square (never width-clamped). */
fun genreViewportFor(widthDp: Double): Double {
    if (!widthDp.isFinite()) return GenreExplorerSpec.VIEWPORT
    return GenreExplorerSpec.VIEWPORT
}

fun genreBubbleOpacity(energy: Double): Float =
    (GenreExplorerSpec.BUBBLE_OPACITY_BASE +
        energy.coerceIn(0.0, 1.0) * GenreExplorerSpec.BUBBLE_OPACITY_SPAN).toFloat()

/** Re-exported for tests that pin the F12 720dp boundary from this lane. */
fun browseColumnsFor(widthDp: Double): Int = com.tsf.music.core.designsystem.Windowing.browseColumnsFor(widthDp)
