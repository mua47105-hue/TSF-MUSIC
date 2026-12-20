package com.tsf.music.core.mindbeat

import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * TASTE RADAR (MAGNUM OPUS · F8) — exact port of `src/ai/radar.ts`.
 * Six axes in [0,1] documented in Constants.Radar: energy, valence,
 * diversity, discovery, loyalty, era spread; plus deterministic text
 * key/share helpers and the pure hexagon geometry for the Compose canvas.
 */

enum class RadarAxis(val wire: String) {
    ENERGY("energy"),
    VALENCE("valence"),
    DIVERSITY("diversity"),
    DISCOVERY("discovery"),
    LOYALTY("loyalty"),
    ERA_SPREAD("eraSpread"),
}

val RADAR_AXIS_ORDER: List<RadarAxis> = listOf(
    RadarAxis.ENERGY,
    RadarAxis.VALENCE,
    RadarAxis.DIVERSITY,
    RadarAxis.DISCOVERY,
    RadarAxis.LOYALTY,
    RadarAxis.ERA_SPREAD,
)

data class RadarAxes(
    val energy: Double,
    val valence: Double,
    val diversity: Double,
    val discovery: Double,
    val loyalty: Double,
    val eraSpread: Double,
) {
    fun valueOf(axis: RadarAxis): Double = when (axis) {
        RadarAxis.ENERGY -> energy
        RadarAxis.VALENCE -> valence
        RadarAxis.DIVERSITY -> diversity
        RadarAxis.DISCOVERY -> discovery
        RadarAxis.LOYALTY -> loyalty
        RadarAxis.ERA_SPREAD -> eraSpread
    }

    fun orderedValues(): List<Double> = RADAR_AXIS_ORDER.map { valueOf(it) }
}

private fun radarClamp01(v: Double): Double =
    if (v.isFinite()) max(0.0, min(1.0, v)) else 0.0

fun computeRadarAxes(profile: TasteProfile, listens: List<ListenRecord>, now: Long): RadarAxes {
    @Suppress("UNUSED_VARIABLE")
    val unused = now to profile
    val counted = listens.filter { it.listenedMs >= Radar.MIN_STREAM_MS }
    if (counted.isEmpty()) {
        return RadarAxes(0.0, 0.0, 0.0, 0.0, 0.0, 0.0)
    }

    val energy = counted.sumOf { it.energy } / counted.size
    val valence = counted.sumOf { it.valence } / counted.size

    val artistSet = counted.map { it.artist.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()
    val diversity = artistSet.size / Radar.ARTIST_SATURATION

    val trackPlays = HashMap<String, Int>()
    for (l in counted) trackPlays[l.trackId] = (trackPlays[l.trackId] ?: 0) + 1
    val distinct = trackPlays.size
    val singlePlay = trackPlays.values.count { it == 1 }
    val discovery = if (distinct > 0) singlePlay.toDouble() / distinct else 0.0

    val artistPlays = HashMap<String, Int>()
    for (l in counted) {
        val key = l.artist.trim().lowercase()
        if (key.isNotEmpty()) artistPlays[key] = (artistPlays[key] ?: 0) + 1
    }
    var topShare = 0.0
    for (plays in artistPlays.values) topShare = max(topShare, plays.toDouble() / counted.size)
    val loyalty = topShare / Radar.LOYALTY_SATURATION

    val decades = HashSet<String>()
    for (l in counted) {
        val y = l.year
        if (y != null && y > 1900) decades.add("${(y / 10) * 10}")
    }
    val eraSpread = decades.size / Radar.ERA_SATURATION

    return RadarAxes(
        energy = radarClamp01(energy),
        valence = radarClamp01(valence),
        diversity = radarClamp01(diversity),
        discovery = radarClamp01(discovery),
        loyalty = radarClamp01(loyalty),
        eraSpread = radarClamp01(eraSpread),
    )
}

fun computeRadarAxesKey(axes: RadarAxes): String =
    RADAR_AXIS_ORDER.joinToString("|") { axes.valueOf(it).toString() }

fun radarShareText(axes: RadarAxes): String {
    fun pct(v: Double): String = "${Math.round(v * 100)}%"
    return listOf(
        "MY TASTE RADAR — TSF MUSIC",
        "Energy ${pct(axes.energy)} · Vibe ${pct(axes.valence)} · Range ${pct(axes.diversity)}",
        "Finds ${pct(axes.discovery)} · Loyalty ${pct(axes.loyalty)} · Eras ${pct(axes.eraSpread)}",
    ).joinToString("\n")
}

data class RadarPoint(val x: Double, val y: Double)

data class RadarEdge(
    val left: Double,
    val top: Double,
    val width: Double,
    val rotate: Double,
)

data class RadarGeometry(
    val frame: List<RadarPoint>,
    val data: List<RadarPoint>,
    val frameEdges: List<RadarEdge>,
    val dataEdges: List<RadarEdge>,
    val center: RadarPoint,
    val spokes: List<RadarEdge>,
    val spokeLengths: List<Double>,
)

private fun edgeBetween(a: RadarPoint, b: RadarPoint): RadarEdge {
    val dx = b.x - a.x
    val dy = b.y - a.y
    val width = sqrt(dx * dx + dy * dy)
    val rotate = atan2(dy, dx) * 180.0 / PI
    val mx = (a.x + b.x) / 2.0
    val my = (a.y + b.y) / 2.0
    return RadarEdge(left = mx - width / 2.0, top = my - 1.0, width = width, rotate = rotate)
}

fun radarGeometry(values: List<Double>, size: Double): RadarGeometry {
    val cx = size / 2.0
    val cy = size / 2.0
    val maxRadius = size / 2.0 - 2.0
    val n = RADAR_AXIS_ORDER.size

    fun vertexAt(i: Int, radius: Double): RadarPoint {
        val angleDeg = -90.0 + (360.0 / n) * i
        val rad = angleDeg * PI / 180.0
        return RadarPoint(cx + cos(rad) * radius, cy + sinRad(rad) * radius)
    }

    val frame = ArrayList<RadarPoint>(n)
    val data = ArrayList<RadarPoint>(n)
    for (i in 0 until n) {
        frame.add(vertexAt(i, maxRadius))
        val v = max(0.04, min(1.0, values.getOrElse(i) { 0.0 }))
        data.add(vertexAt(i, maxRadius * v))
    }

    val frameEdges = ArrayList<RadarEdge>(n)
    val dataEdges = ArrayList<RadarEdge>(n)
    for (i in 0 until n) {
        val j = (i + 1) % n
        frameEdges.add(edgeBetween(frame[i], frame[j]))
        dataEdges.add(edgeBetween(data[i], data[j]))
    }
    val center = RadarPoint(cx, cy)
    val spokes = frame.map { edgeBetween(center, it) }
    val spokeLengths = frame.map { sqrt((it.x - cx) * (it.x - cx) + (it.y - cy) * (it.y - cy)) }
    return RadarGeometry(
        frame = frame,
        data = data,
        frameEdges = frameEdges,
        dataEdges = dataEdges,
        center = center,
        spokes = spokes,
        spokeLengths = spokeLengths,
    )
}

private fun sinRad(x: Double): Double = kotlin.math.sin(x)
