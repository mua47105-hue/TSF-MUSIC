package com.tsf.music.feature.ai

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import java.math.BigDecimal
import java.util.TimeZone

/**
 * TASTE DNA BLEND — exact Kotlin port of `src/ai/tasteDna.ts` (F22).
 *
 * A DNA code is a base64url (standard table, padding-free) encoding of a
 * CLOSED aggregate payload: version, top artists, top genres, the
 * energy/valence preference centre and a day-precision build stamp.
 * Never raw ledger events, never track ids, never listening timestamps.
 *
 * Decoding is deliberately tolerant of copy/paste whitespace and drops
 * malformed entries; wrong versions and corrupt payloads return null so
 * the UI can show an honest failure instead of inventing a blend.
 */
object TasteDnaSpec {
    const val VERSION = 1
    const val ARTIST_COUNT = 20
    const val GENRE_COUNT = 8
    const val BRIDGE_PER_SIDE = 5
    const val BLEND_TRACKS = 25
    const val MIN_ARTISTS_FOR_SHARE = 3

    /** The closed key set every encoded payload carries, in JSON order. */
    val PAYLOAD_KEYS: List<String> = listOf("v", "artists", "genres", "energy", "valence", "at")
}

/** One named weight in the DNA (artist or genre). */
data class DnaWeight(val name: String, val weight: Double)

/** The bounded, privacy-safe taste aggregate that travels between phones. */
data class TasteDna(
    val version: Int = TasteDnaSpec.VERSION,
    val artists: List<DnaWeight>,
    val genres: List<DnaWeight>,
    val energy: Double,
    val valence: Double,
    val at: Long,
)

/** One side's bridge artist: `from` is exactly "mine" or "theirs". */
data class BlendBridge(val name: String, val weight: Double, val from: String)

data class TasteBlend(
    val shared: List<DnaWeight>,
    val bridge: List<BlendBridge>,
    val energy: Double,
    val valence: Double,
)

/**
 * The local profile aggregate the DNA is built from. `artists` / `genres`
 * are name → weight tables; absent proxy means default to 0.5 (the
 * documented neutral centre).
 */
data class TasteProfileAggregate(
    val artists: Map<String, Double>,
    val genres: Map<String, Double>,
    val energyPrefMean: Double? = null,
    val valencePrefMean: Double? = null,
)

/** Build the DNA from local aggregates. Pure except for the supplied clock. */
fun buildTasteDna(
    profile: TasteProfileAggregate,
    nowMillis: Long = System.currentTimeMillis(),
    timeZone: TimeZone = TimeZone.getDefault(),
): TasteDna {
    val artists = profile.artists.entries
        .sortedWith(compareByDescending<Map.Entry<String, Double>> { it.value }.thenBy { it.key })
        .take(TasteDnaSpec.ARTIST_COUNT)
        .map { DnaWeight(it.key, round2(it.value)) }
    val genres = profile.genres.entries
        .filter { !it.key.startsWith("__") }
        .sortedWith(compareByDescending<Map.Entry<String, Double>> { it.value }.thenBy { it.key })
        .take(TasteDnaSpec.GENRE_COUNT)
        .map { DnaWeight(it.key, round2(it.value)) }
    return TasteDna(
        version = TasteDnaSpec.VERSION,
        artists = artists,
        genres = genres,
        energy = round2(profile.energyPrefMean ?: 0.5),
        valence = round2(profile.valencePrefMean ?: 0.5),
        at = localDayStart(nowMillis, timeZone),
    )
}

/** `new Date().setHours(0,0,0,0)` in the supplied zone. */
fun localDayStart(nowMillis: Long, timeZone: TimeZone = TimeZone.getDefault()): Long {
    val cal = java.util.Calendar.getInstance(timeZone)
    cal.timeInMillis = nowMillis
    cal.set(java.util.Calendar.HOUR_OF_DAY, 0)
    cal.set(java.util.Calendar.MINUTE, 0)
    cal.set(java.util.Calendar.SECOND, 0)
    cal.set(java.util.Calendar.MILLISECOND, 0)
    return cal.timeInMillis
}

private fun round2(value: Double): Double {
    if (!value.isFinite()) return 0.0
    return Math.round(value * 100.0) / 100.0
}

// ── base64url over the manual UTF-8 codec (Hermes parity) ───────────────

private const val B64 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

fun utf8Bytes(s: String): IntArray {
    val out = ArrayList<Int>(s.length)
    var i = 0
    while (i < s.length) {
        var c = s[i].code
        if (c in 0xD800..0xDBFF && i + 1 < s.length) {
            val lo = s[i + 1].code
            if (lo in 0xDC00..0xDFFF) {
                c = 0x10000 + ((c - 0xD800) shl 10) + (lo - 0xDC00)
                i += 1
            }
        }
        when {
            c < 0x80 -> out.add(c)
            c < 0x800 -> {
                out.add(0xC0 or (c shr 6))
                out.add(0x80 or (c and 63))
            }
            c < 0x10000 -> {
                out.add(0xE0 or (c shr 12))
                out.add(0x80 or ((c shr 6) and 63))
                out.add(0x80 or (c and 63))
            }
            else -> {
                out.add(0xF0 or (c shr 18))
                out.add(0x80 or ((c shr 12) and 63))
                out.add(0x80 or ((c shr 6) and 63))
                out.add(0x80 or (c and 63))
            }
        }
        i += 1
    }
    return out.toIntArray()
}

fun bytesToUtf8(bytes: IntArray): String {
    val out = StringBuilder(bytes.size)
    var i = 0
    while (i < bytes.size) {
        val b = bytes[i]
        when {
            b < 0x80 -> {
                out.append(b.toChar())
                i += 1
            }
            b < 0xE0 -> {
                out.append((((b and 0x1F) shl 6) or (bytes[i + 1] and 63)).toChar())
                i += 2
            }
            b < 0xF0 -> {
                out.append(
                    (((b and 0x0F) shl 12) or ((bytes[i + 1] and 63) shl 6) or (bytes[i + 2] and 63)).toChar(),
                )
                i += 3
            }
            else -> {
                val cp = ((b and 0x07) shl 18) or
                    ((bytes[i + 1] and 63) shl 12) or
                    ((bytes[i + 2] and 63) shl 6) or
                    (bytes[i + 3] and 63)
                val hi = 0xD800 + ((cp - 0x10000) shr 10)
                val lo = 0xDC00 + ((cp - 0x10000) and 0x3FF)
                out.append(hi.toChar()).append(lo.toChar())
                i += 4
            }
        }
    }
    return out.toString()
}

fun bytesToB64url(bytes: IntArray): String {
    val out = StringBuilder((bytes.size * 4 + 2) / 3)
    var i = 0
    while (i < bytes.size) {
        val b0 = bytes[i]
        val b1 = if (i + 1 < bytes.size) bytes[i + 1] else null
        val b2 = if (i + 2 < bytes.size) bytes[i + 2] else null
        out.append(B64[b0 shr 2])
        out.append(B64[((b0 and 3) shl 4) or ((b1 ?: 0) shr 4)])
        if (b1 == null) break
        out.append(B64[((b1 and 15) shl 2) or ((b2 ?: 0) shr 6)])
        if (b2 == null) break
        out.append(B64[b2 and 63])
        i += 3
    }
    return out.toString()
}

fun b64urlToBytes(s: String): IntArray {
    // Strip whitespace ONLY — '-' is a live base64url digit, not noise.
    val clean = s.filterNot { it.isWhitespace() }
    val out = ArrayList<Int>((clean.length * 3) / 4)
    var i = 0
    while (i < clean.length) {
        val chunk = clean.substring(i, minOf(i + 4, clean.length))
        val cs = chunk.map { B64.indexOf(it) }
        if (cs.any { it < 0 }) throw IllegalArgumentException("bad base64")
        val b0 = (cs[0] shl 2) or (cs[1] shr 4)
        out.add(b0)
        if (cs.size < 3) break
        out.add(((cs[1] and 15) shl 4) or (cs[2] shr 2))
        if (cs.size < 4) break
        out.add(((cs[2] and 3) shl 6) or cs[3])
        i += 4
    }
    return out.toIntArray()
}

// ── encode / decode ─────────────────────────────────────────────────────

/** Encode to the clipboard/share-safe standard base64url string. */
fun encodeTasteDna(dna: TasteDna): String = bytesToB64url(utf8Bytes(encodeTasteDnaJson(dna)))

/**
 * Deterministic JSON with the exact key order and JS number spelling.
 * Public so the F22 key-set lock can pin the payload without base64.
 */
fun encodeTasteDnaJson(dna: TasteDna): String {
    val sb = StringBuilder(256)
    sb.append('{')
    sb.append("\"v\":").append(dna.version)
    sb.append(",\"artists\":")
    appendWeights(sb, dna.artists)
    sb.append(",\"genres\":")
    appendWeights(sb, dna.genres)
    sb.append(",\"energy\":").append(jsNumber(dna.energy))
    sb.append(",\"valence\":").append(jsNumber(dna.valence))
    sb.append(",\"at\":").append(dna.at)
    sb.append('}')
    return sb.toString()
}

private fun appendWeights(sb: StringBuilder, weights: List<DnaWeight>) {
    sb.append('[')
    weights.forEachIndexed { index, entry ->
        if (index > 0) sb.append(',')
        sb.append("{\"n\":").append(jsonString(entry.name))
        sb.append(",\"w\":").append(jsNumber(entry.weight))
        sb.append('}')
    }
    sb.append(']')
}

/** JSON.stringify-compatible spelling for the finite numbers we emit. */
internal fun jsNumber(value: Double): String {
    if (!value.isFinite()) return "null"
    if (value == 0.0) return "0"
    val asLong = value.toLong()
    if (asLong.toDouble() == value && kotlin.math.abs(value) < 1e21) return asLong.toString()
    return BigDecimal.valueOf(value).stripTrailingZeros().toPlainString()
}

/** Minimal JSON.stringify string escaping (non-ASCII passes through). */
internal fun jsonString(value: String): String {
    val sb = StringBuilder(value.length + 2)
    sb.append('"')
    for (ch in value) {
        when (ch) {
            '"' -> sb.append("\\\"")
            '\\' -> sb.append("\\\\")
            '\b' -> sb.append("\\b")
            '\u000C' -> sb.append("\\f")
            '\n' -> sb.append("\\n")
            '\r' -> sb.append("\\r")
            '\t' -> sb.append("\\t")
            else -> if (ch < ' ') sb.append("\\u").append(ch.code.toString(16).padStart(4, '0')) else sb.append(ch)
        }
    }
    sb.append('"')
    return sb.toString()
}

/**
 * Decode a shared code. Whitespace noise is tolerated; wrong versions,
 * corrupt bytes and non-object payloads return null (never a crash).
 */
fun decodeTasteDna(code: String): TasteDna? {
    if (code.isBlank()) return null
    return try {
        val text = bytesToUtf8(b64urlToBytes(code))
        val root = Json.parseToJsonElement(text)
        decodeTasteDnaElement(root)
    } catch (_: Exception) {
        // Honest failure: a malformed code is not a blend. The caller
        // renders a specific toast; nothing is fabricated here.
        null
    }
}

private fun JsonElement.strictNumberOrNull(): Double? {
    val primitive = this as? JsonPrimitive ?: return null
    if (primitive.isString) return null
    return primitive.doubleOrNull?.takeIf { it.isFinite() }
}

private fun decodeTasteDnaElement(root: JsonElement): TasteDna? {
    val obj = root as? JsonObject ?: return null
    val version = obj["v"]?.strictNumberOrNull() ?: return null
    if (version != TasteDnaSpec.VERSION.toDouble()) return null
    val artistsRaw = obj["artists"] as? JsonArray ?: return null
    val genresRaw = obj["genres"] as? JsonArray ?: return null
    val artists = cleanWeights(artistsRaw, TasteDnaSpec.ARTIST_COUNT, excludeMood = false)
    val genres = cleanWeights(genresRaw, TasteDnaSpec.GENRE_COUNT, excludeMood = true)
    val energy = clamp01OrHalf(obj["energy"]?.strictNumberOrNull())
    val valence = clamp01OrHalf(obj["valence"]?.strictNumberOrNull())
    val at = obj["at"]?.strictNumberOrNull()?.toLong() ?: 0L
    return TasteDna(
        version = TasteDnaSpec.VERSION,
        artists = artists,
        genres = genres,
        energy = energy,
        valence = valence,
        at = at,
    )
}

private fun cleanWeights(entries: JsonArray, cap: Int, excludeMood: Boolean): List<DnaWeight> {
    val out = ArrayList<DnaWeight>(cap)
    for (element in entries) {
        if (out.size >= cap) break
        val obj = element as? JsonObject ?: continue
        val name = (obj["n"] as? JsonPrimitive)?.contentOrNullSafe() ?: continue
        if (name.isEmpty() || name.length > 80) continue
        if (excludeMood && name.startsWith("__")) continue
        val weight = obj["w"]?.strictNumberOrNull() ?: continue
        if (weight < 0.0) continue
        out.add(DnaWeight(name, weight))
    }
    return out
}

private fun JsonPrimitive.contentOrNullSafe(): String? = if (isString) content else null

private fun clamp01OrHalf(value: Double?): Double {
    if (value == null || !value.isFinite()) return 0.5
    return value.coerceIn(0.0, 1.0)
}

// ── blend ───────────────────────────────────────────────────────────────

private fun keyOf(name: String): String = name.trim().lowercase()

/**
 * Pure + deterministic: same two DNAs always produce the same blend.
 * Shared = case-insensitive artist intersection (mean weight); bridge =
 * each side's strongest artists the other lacks, interleaved by weight
 * desc then name asc, with "mine" winning an exact tie.
 */
fun computeBlend(mine: TasteDna, theirs: TasteDna): TasteBlend {
    val mineByKey = LinkedHashMap<String, DnaWeight>()
    mine.artists.forEach { mineByKey.putIfAbsent(keyOf(it.name), it) }
    val theirsByKey = LinkedHashMap<String, DnaWeight>()
    theirs.artists.forEach { theirsByKey.putIfAbsent(keyOf(it.name), it) }

    val shared = ArrayList<DnaWeight>()
    for ((key, a) in mineByKey) {
        val b = theirsByKey[key] ?: continue
        shared.add(DnaWeight(a.name, round2((a.weight + b.weight) / 2.0)))
    }
    shared.sortWith(compareByDescending<DnaWeight> { it.weight }.thenBy { it.name })

    val bridgeMine = mine.artists
        .filter { !theirsByKey.containsKey(keyOf(it.name)) }
        .sortedWith(compareByDescending<DnaWeight> { it.weight }.thenBy { it.name })
        .take(TasteDnaSpec.BRIDGE_PER_SIDE)
        .map { BlendBridge(it.name, it.weight, "mine") }
    val bridgeTheirs = theirs.artists
        .filter { !mineByKey.containsKey(keyOf(it.name)) }
        .sortedWith(compareByDescending<DnaWeight> { it.weight }.thenBy { it.name })
        .take(TasteDnaSpec.BRIDGE_PER_SIDE)
        .map { BlendBridge(it.name, it.weight, "theirs") }
    val bridge = (bridgeMine + bridgeTheirs).sortedWith(
        compareByDescending<BlendBridge> { it.weight }
            .thenBy { it.name }
            .thenBy { if (it.from == "mine") 0 else 1 },
    )

    return TasteBlend(
        shared = shared,
        bridge = bridge,
        energy = round2((mine.energy + theirs.energy) / 2.0),
        valence = round2((mine.valence + theirs.valence) / 2.0),
    )
}

// ── screen actions (honest per-status outcomes) ─────────────────────────

sealed interface DnaShareResult {
    data class Code(val code: String) : DnaShareResult
    data object TooYoung : DnaShareResult
}

sealed interface DnaBlendResult {
    data class Ready(val blend: TasteBlend) : DnaBlendResult
    data object TooYoung : DnaBlendResult
    data object BadCode : DnaBlendResult
}

/** The full TS blend status ladder (host maps resolve/save outcomes here). */
enum class DnaBlendStatus { OK, BAD_CODE, NOTHING_RESOLVED, FAILED, CAUGHT }

/**
 * Outcome of the host-side async blend save/resolve step, mirroring
 * `TasteScreen.tsx` `mindbeat.buildBlendPlaylist`: saved with resolved counts,
 * nothing resolved, failed to save, or a caught/unexpected failure.
 */
sealed interface TasteBlendOutcome {
    data class Saved(val added: Int, val shared: Int, val partial: Boolean) : TasteBlendOutcome
    data object NothingResolved : TasteBlendOutcome
    data object Failed : TasteBlendOutcome
    data object Caught : TasteBlendOutcome
}

/**
 * Host-side async surface for the F22 blend creation flow. The screen parses
 * the pasted code, owns the busy guard/BLENDING label, clears the pasted code
 * only on [TasteBlendOutcome.Saved], and emits the exact per-status toast.
 */
fun interface TasteBlendHost {
    suspend fun saveBlend(blend: TasteBlend): TasteBlendOutcome
}

/**
 * Exact F22 blend-save lifecycle: host outcomes map to the TS status ladder;
 * any thrown non-cancellation failure maps to the caught toast while
 * [CancellationException] propagates so composition-scoped cancellation is
 * never swallowed.
 */
suspend fun resolveTasteBlendOutcome(
    blend: TasteBlend,
    host: TasteBlendHost,
): TasteBlendOutcome = try {
    host.saveBlend(blend)
} catch (c: CancellationException) {
    throw c
} catch (_: Throwable) {
    TasteBlendOutcome.Caught
}

/** Exact per-outcome toast copy from `TasteScreen.tsx` `createBlend`. */
fun tasteBlendToast(outcome: TasteBlendOutcome): String = when (outcome) {
    is TasteBlendOutcome.Saved ->
        TasteDnaActions.blendCreatedMessage(outcome.added, outcome.shared, outcome.partial)
    TasteBlendOutcome.NothingResolved -> TasteDnaActions.NOTHING_RESOLVED
    TasteBlendOutcome.Failed -> TasteDnaActions.SAVE_FAILED
    TasteBlendOutcome.Caught -> TasteDnaActions.BLEND_FAILED
}

/**
 * Outcome of the legacy `onBlendCreated` boolean callback seam: either the
 * host completed and told the screen whether to clear the pasted code, or it
 * threw a non-cancellation failure which maps to the exact TS caught toast.
 */
sealed interface TasteBlendSaveResult {
    data class Completed(val clearCode: Boolean) : TasteBlendSaveResult
    data object Caught : TasteBlendSaveResult
}

/**
 * Wraps the legacy `onBlendCreated` callback with the TS `createBlend`
 * catch-all: any non-cancellation failure becomes [TasteBlendSaveResult.Caught]
 * (exact `BLEND FAILED — TRY AGAIN` toast, code retained), while
 * [CancellationException] propagates to keep composition-scoped cancellation
 * honest.
 */
suspend fun resolveTasteBlendSave(
    blend: TasteBlend,
    save: suspend (TasteBlend) -> Boolean,
): TasteBlendSaveResult = try {
    TasteBlendSaveResult.Completed(save(blend))
} catch (c: CancellationException) {
    throw c
} catch (_: Throwable) {
    TasteBlendSaveResult.Caught
}

object TasteDnaActions {
    const val TOO_YOUNG_SHARE = "YOUR DNA IS TOO YOUNG TO SHARE — LISTEN A LITTLE FIRST"
    const val TOO_YOUNG_BLEND = "YOUR DNA IS TOO YOUNG TO BLEND — LISTEN A LITTLE FIRST"
    const val SHARE_FAILED = "COULD NOT READ YOUR DNA — TRY AGAIN"
    const val BAD_CODE = "COULDN'T READ THAT CODE — ASK FOR A FRESH ONE"
    const val NOTHING_RESOLVED = "NOTHING RESOLVED — CHECK YOUR CONNECTION AND RETRY"
    const val SAVE_FAILED = "COULD NOT SAVE THE BLEND — TRY AGAIN"
    const val BLEND_FAILED = "BLEND FAILED — TRY AGAIN"

    fun blendCreatedMessage(added: Int, shared: Int, partial: Boolean): String {
        val suffix = if (partial) " · PARTIAL (TIME)" else ""
        return "BLEND CREATED · $added SONGS · $shared SHARED$suffix"
    }

    /** Exact per-status toast copy from `TasteScreen.tsx`. */
    fun blendToastMessage(
        status: DnaBlendStatus,
        added: Int = 0,
        shared: Int = 0,
        partial: Boolean = false,
    ): String = when (status) {
        DnaBlendStatus.OK -> blendCreatedMessage(added, shared, partial)
        DnaBlendStatus.BAD_CODE -> BAD_CODE
        DnaBlendStatus.NOTHING_RESOLVED -> NOTHING_RESOLVED
        DnaBlendStatus.FAILED -> SAVE_FAILED
        DnaBlendStatus.CAUGHT -> BLEND_FAILED
    }

    fun shareCode(dna: TasteDna?): DnaShareResult {
        if (dna == null || dna.artists.size < TasteDnaSpec.MIN_ARTISTS_FOR_SHARE) {
            return DnaShareResult.TooYoung
        }
        return DnaShareResult.Code(encodeTasteDna(dna))
    }

    fun createBlend(mine: TasteDna?, code: String): DnaBlendResult {
        // SYMMETRIC FLOOR: never label a one-sided payload a "blend".
        if (mine == null || mine.artists.size < TasteDnaSpec.MIN_ARTISTS_FOR_SHARE) {
            return DnaBlendResult.TooYoung
        }
        val theirs = decodeTasteDna(code) ?: return DnaBlendResult.BadCode
        return DnaBlendResult.Ready(computeBlend(mine, theirs))
    }
}
