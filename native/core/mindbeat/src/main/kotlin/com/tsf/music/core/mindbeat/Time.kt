package com.tsf.music.core.mindbeat

import java.util.Calendar

/**
 * Daypart / day-kind math (§6.3) — shared by ledger, profile and surfaces.
 * Pure functions; local time (the listener's clock is the truth).
 * Ported verbatim from `src/ai/core/time.ts` + the local-day helpers in
 * `src/ai/core/historical.ts`.
 */

fun clamp(v: Double, lo: Double, hi: Double): Double = minOf(hi, maxOf(lo, v))

/** Learned boundary offsets in minutes (weekday/weekend). */
data class BoundaryOffsets(
    val weekday: Map<BlockName, Int> = emptyMap(),
    val weekend: Map<BlockName, Int> = emptyMap(),
) {
    fun forDay(dayKind: DayKind): Map<BlockName, Int> = when (dayKind) {
        DayKind.WEEKDAY -> weekday
        DayKind.WEEKEND -> weekend
    }
}

fun dayKindOf(ts: Long): DayKind {
    val cal = Calendar.getInstance().apply { timeInMillis = ts }
    val day = cal.get(Calendar.DAY_OF_WEEK)
    return if (day == Calendar.SUNDAY || day == Calendar.SATURDAY) DayKind.WEEKEND else DayKind.WEEKDAY
}

/** Span (hours) of a weekday block definition. */
private fun spanOf(block: BlockName): Int {
    val row = Blocks.WEEKDAY.firstOrNull { it.block == block } ?: return 4
    return if (row.to > row.from) row.to - row.from else row.to + 24 - row.from
}

/**
 * Which of the five blocks does `ts` fall into?
 *
 * Weekend boundaries shift +2h (morning starts 07:00, not 05:00 — Heggli's
 * diurnal structure). Optional learned per-user boundary offsets (minutes)
 * refine the edges after day 14 (§6.3 personal calibration, ±90 min cap).
 */
fun blockOf(
    ts: Long,
    dayKind: DayKind = dayKindOf(ts),
    offsets: BoundaryOffsets? = null,
): BlockName {
    val cal = Calendar.getInstance().apply { timeInMillis = ts }
    val h = cal.get(Calendar.HOUR_OF_DAY) + cal.get(Calendar.MINUTE) / 60.0
    val shift = if (dayKind == DayKind.WEEKEND) WEEKEND_SHIFT_HOURS.toDouble() else 0.0
    val table = offsets?.forDay(dayKind) ?: emptyMap()

    // Effective windows on a 0..24 circle (may wrap past midnight).
    val windows = Blocks.WEEKDAY.map { row ->
        val offset = clamp(
            (table[row.block] ?: 0).toDouble(),
            -BOUNDARY_CALIBRATION_MAX_MIN.toDouble(),
            BOUNDARY_CALIBRATION_MAX_MIN.toDouble(),
        ) / 60.0
        val start = row.from + shift + offset
        Triple(row.block, start, start + spanOf(row.block))
    }

    for ((block, start, end) in windows) {
        if (h >= start && h < end) return block // start∈[0,24): no wrap for h<24
        if (end > 24 && h + 24 >= start && h + 24 < end) return block // wrapped tail
    }
    // Sliver fallback (offsets can open gaps): nearest window start wins.
    var nearest: BlockName = BlockName.MORNING
    var bestDist = Double.POSITIVE_INFINITY
    for ((block, start, _) in windows) {
        val d0 = kotlin.math.abs(h - start)
        val d1 = kotlin.math.abs(h + 24 - start)
        val d2 = kotlin.math.abs(h - 24 - start)
        val dist = minOf(d0, d1, d2)
        if (dist < bestDist) {
            bestDist = dist
            nearest = block
        }
    }
    return nearest
}

/** Era bucket from a release year (JioSaavn year fields are spotty — best effort). */
fun eraOf(year: Int?): String {
    if (year == null || year == 0 || year < 1980) return "pre80s"
    if (year < 1990) return "80s"
    if (year < 2000) return "90s"
    if (year < 2010) return "2000s"
    if (year < 2020) return "2010s"
    return "current"
}

/** Deterministic 32-bit hash — stable ids and seeded randomness. */
fun hash32(input: String): Int {
    var h = 2166136261.toInt()
    for (i in input.indices) {
        h = h xor input[i].code
        h *= 16777619
    }
    return h
}

/** Unsigned view of [hash32] (`>>> 0` in JS). */
fun hash32Unsigned(input: String): Long = hash32(input).toLong() and 0xFFFFFFFFL

/** mulberry32 seeded PRNG — deterministic engine decisions for replay tests. */
fun seededRandom(seed: Long): () -> Double {
    var a = seed.toInt()
    return {
        a = (a + 0x6d2b79f5).toInt()
        var t = (a xor (a ushr 15)) * (a or 1)
        t = (t + ((t xor (t ushr 7)) * (61 or t))) xor t
        val u = (t xor (t ushr 14)).toLong() and 0xFFFFFFFFL
        u / 4294967296.0
    }
}

fun seededRandom(seed: Int): () -> Double = seededRandom(seed.toLong() and 0xFFFFFFFFL)

// ── Local calendar helpers (historical.ts) ──────────────────────────────

/** Local calendar day key 'YYYY-MM-DD'. Deterministic (no UTC drift). */
fun dayKeyOf(ts: Long): String {
    val cal = Calendar.getInstance().apply { timeInMillis = ts }
    val y = cal.get(Calendar.YEAR)
    val m = (cal.get(Calendar.MONTH) + 1).toString().padStart(2, '0')
    val d = cal.get(Calendar.DAY_OF_MONTH).toString().padStart(2, '0')
    return "$y-$m-$d"
}

/** Local midnight of the day containing ts. */
fun dayStartOf(ts: Long): Long {
    val cal = Calendar.getInstance().apply {
        timeInMillis = ts
        set(Calendar.HOUR_OF_DAY, 0)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }
    return cal.timeInMillis
}

/** Month-day key ('MM-DD') for the "this day" match across years. */
fun monthDayOf(ts: Long): String = dayKeyOf(ts).substring(5)

fun localYearOf(ts: Long): Int {
    val cal = Calendar.getInstance().apply { timeInMillis = ts }
    return cal.get(Calendar.YEAR)
}

fun localHourOf(ts: Long): Int {
    val cal = Calendar.getInstance().apply { timeInMillis = ts }
    return cal.get(Calendar.HOUR_OF_DAY)
}

/** Local clock hours as a decimal (hour + minute/60) for calibration math. */
fun localClockHours(ts: Long): Double {
    val cal = Calendar.getInstance().apply { timeInMillis = ts }
    return cal.get(Calendar.HOUR_OF_DAY) + cal.get(Calendar.MINUTE) / 60.0
}

fun localDayOfMonthOf(ts: Long): Int {
    val cal = Calendar.getInstance().apply { timeInMillis = ts }
    return cal.get(Calendar.DAY_OF_MONTH)
}

/** Builds a local-time timestamp from calendar fields (test/fixture helper). */
fun localTime(
    year: Int,
    month: Int,
    day: Int,
    hour: Int = 0,
    minute: Int = 0,
    second: Int = 0,
    millisecond: Int = 0,
): Long {
    val cal = Calendar.getInstance()
    cal.clear()
    cal.set(year, month, day, hour, minute, second)
    cal.set(Calendar.MILLISECOND, millisecond)
    return cal.timeInMillis
}
