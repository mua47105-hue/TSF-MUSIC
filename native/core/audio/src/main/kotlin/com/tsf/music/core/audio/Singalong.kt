package com.tsf.music.core.audio

import kotlin.math.floor
import kotlin.math.min

/**
 * Sing-along core — port of `src/player/singalong.ts` (Task 29 + F8/F12).
 * LRC parse with offset, multi-stamp expansion, fraction truncation,
 * sorted output, metadata rejection; active line binary search; kinetic
 * line spec; character-weighted integer word allocation with 1ms floor;
 * graceful line-level degradation; memoized once per song.
 */

data class LrcLine(val tMs: Long, val text: String)

data class WordSpan(val word: String, val startMs: Long, val endMs: Long)

data class WordLine(
    val tMs: Long,
    val text: String,
    val endMs: Long,
    val words: List<WordSpan>,
)

private val LRC_STAMP = Regex("""\[(\d{1,3}):(\d{1,2})(?:[.:](\d{1,}))?]""")
private val LRC_OFFSET = Regex("""^\[offset:\s*([+-]?\d+)\s*]$""", RegexOption.IGNORE_CASE)

fun parseLrc(raw: String?): List<LrcLine> {
    if (raw.isNullOrEmpty()) return emptyList()
    val out = ArrayList<LrcLine>()
    var shiftMs = 0L
    val rawLines = raw.split(Regex("\\r?\\n"))
    for (rawLine in rawLines) {
        val off = LRC_OFFSET.matchEntire(rawLine.trim())
        if (off != null) {
            shiftMs = off.groupValues[1].toLongOrNull() ?: 0L
        }
    }
    for (rawLine in rawLines) {
        val line = rawLine.trim()
        if (line.isEmpty() || LRC_OFFSET.matches(line)) continue
        val stamps = ArrayList<Long>()
        for (m in LRC_STAMP.findAll(line)) {
            val min = m.groupValues[1].toInt()
            val sec = m.groupValues[2].toInt()
            val fracRaw = m.groupValues[3].take(3)
            val frac = if (fracRaw.isNotEmpty()) {
                fracRaw.toInt().toDouble() / Math.pow(10.0, fracRaw.length.toDouble())
            } else {
                0.0
            }
            stamps.add(jsRound((min * 60 + sec + frac) * 1000.0) + shiftMs)
        }
        if (stamps.isEmpty()) continue
        val text = line.replace(LRC_STAMP, "").trim()
        if (text.isEmpty()) continue
        for (t in stamps) out.add(LrcLine(t, text))
    }
    out.sortBy { it.tMs }
    return out
}

/** Index of the line active at `positionMs` (-1 before the first stamp). */
fun activeLrcIndex(lines: List<LrcLine>, positionMs: Long): Int {
    if (lines.isEmpty()) return -1
    var lo = 0
    var hi = lines.size - 1
    var ans = -1
    while (lo <= hi) {
        val mid = (lo + hi) ushr 1
        if (lines[mid].tMs <= positionMs) {
            ans = mid
            lo = mid + 1
        } else {
            hi = mid - 1
        }
    }
    return ans
}

data class KineticSpec(
    val fontSize: Int,
    val lineHeight: Int,
    val opacity: Double,
    val activeTint: String?,
)

fun kineticLineSpec(active: Boolean, tint: String?): KineticSpec = KineticSpec(
    fontSize = if (active) KineticTuning.ACTIVE_FONT_SIZE else KineticTuning.INACTIVE_FONT_SIZE,
    lineHeight = KineticTuning.LINE_HEIGHT,
    opacity = if (active) 1.0 else KineticTuning.INACTIVE_OPACITY,
    activeTint = if (active) tint else null,
)

/** Auto-scroll target: activeIdx × lineHeight + lineHeight/2 − viewH/2, floor 0. */
fun kineticScrollTarget(activeIdx: Int, viewH: Int): Double =
    maxOf(0.0, activeIdx.toDouble() * KineticTuning.LINE_HEIGHT + KineticTuning.LINE_HEIGHT / 2.0 - viewH / 2.0)

/** Attach interpolated spans + word timelines to each line. */
fun withWordSpans(lines: List<LrcLine>, durationMs: Long? = null): List<WordLine> {
    return lines.mapIndexed { i, line ->
        val next = lines.getOrNull(i + 1)
        val tail = if (durationMs != null && durationMs > 0) {
            min(durationMs - line.tMs, KaraokeTuning.TAIL_MS)
        } else {
            KaraokeTuning.TAIL_MS
        }
        val endMs = if (next != null) next.tMs else line.tMs + maxOf(0L, tail)
        WordLine(
            tMs = line.tMs,
            text = line.text,
            endMs = endMs,
            words = wordSpansOf(line.text, line.tMs, endMs),
        )
    }
}

private fun wordSpansOf(text: String, startMs: Long, endMs: Long): List<WordSpan> {
    val words = text.split(Regex("\\s+")).filter { it.isNotEmpty() }
    val span = endMs - startMs
    if (words.size < 2 || !(span > 0)) return emptyList()
    if (span < words.size) return emptyList()
    val totalChars = words.sumOf { it.length }
    val durs = LongArray(words.size) { i ->
        maxOf(1L, floor((words[i].length.toDouble() / totalChars) * span).toLong())
    }
    var diff = span - durs.sum()
    val order = MutableList(words.size) { it }
    if (diff > 0) {
        order.sortWith(Comparator { a, b ->
            val cmp = (words[b].length.toDouble() / totalChars)
                .compareTo(words[a].length.toDouble() / totalChars)
            if (cmp != 0) cmp else a.compareTo(b)
        })
        var k = 0
        while (diff > 0) {
            durs[order[k % order.size]] += 1
            k += 1
            diff -= 1
        }
    } else if (diff < 0) {
        order.sortWith(Comparator { a, b ->
            val cmp = durs[b].compareTo(durs[a])
            if (cmp != 0) cmp else a.compareTo(b)
        })
        var k = 0
        var guard = 0
        while (diff < 0 && guard < words.size * 4) {
            val idx = order[k % order.size]
            if (durs[idx] > 1) {
                durs[idx] -= 1
                diff += 1
            }
            k += 1
            guard += 1
        }
    }
    val out = ArrayList<WordSpan>(words.size)
    var cursor = startMs
    for (i in words.indices) {
        out.add(WordSpan(words[i], cursor, cursor + durs[i]))
        cursor += durs[i]
    }
    return out
}

/** Index of the word being sung at `positionMs`, or -1 outside/degraded. */
fun activeWord(line: WordLine, positionMs: Long): Int {
    if (line.words.isEmpty()) return -1
    if (positionMs < line.tMs || positionMs >= line.endMs) return -1
    var lo = 0
    var hi = line.words.size - 1
    var ans = -1
    while (lo <= hi) {
        val mid = (lo + hi) ushr 1
        val w = line.words[mid]
        if (w.endMs <= positionMs) {
            lo = mid + 1
        } else if (w.startMs > positionMs) {
            hi = mid - 1
        } else {
            ans = mid
            break
        }
    }
    if (ans == -1) {
        var best = -1
        for (i in line.words.indices) {
            if (line.words[i].startMs <= positionMs) best = i else break
        }
        return best
    }
    return ans
}

/**
 * Memoized per-song timeline: parseLrc + withWordSpans runs once per
 * raw payload, never per tick. Bounded to a small LRU window of songs.
 */
class SingalongMemo(
    private val durationMs: Long? = null,
    private val maxSongs: Int = 8,
) {
    private val cache = LinkedHashMap<String, List<WordLine>>()
    var parseCount: Int = 0
        private set

    fun linesFor(raw: String?): List<WordLine> {
        if (raw.isNullOrEmpty()) return emptyList()
        cache[raw]?.let { return it }
        parseCount += 1
        val computed = withWordSpans(parseLrc(raw), durationMs)
        cache[raw] = computed
        while (cache.size > maxSongs) {
            cache.remove(cache.keys.first())
        }
        return computed
    }

    fun reset() {
        cache.clear()
        parseCount = 0
    }
}
