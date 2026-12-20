package com.tsf.music.core.mindbeat

import com.tsf.music.core.model.SafetyFilter
import com.tsf.music.core.model.Track
import kotlinx.coroutines.CancellationException
import java.util.Locale

/**
 * THE TEN · FEATURE 10 — FOCUS PICKS. Pure decision helpers ported
 * verbatim from `src/ai/focusPicks.ts` plus the facade focusPicks()
 * pipeline from `src/ai/mindbeat.ts`:
 *
 *   • the artist pool is seed-first, profile-second, and muted artists are
 *     never pooled;
 *   • row eligibility: a track by a muted artist is out; the baked-energy
 *     ceiling applies separately;
 *   • baked-gated pool (e ≤ 0.45) → "lofi focus study instrumental" search
 *     fallback (`requireBaked=false`); rows with no baked evidence are
 *     never smuggled into the pool pass.
 */

data class FocusArtistInput(
    val seedArtist: String? = null,
    /** Profile top artists, strongest first. */
    val topArtists: List<String> = emptyList(),
    /** The user's muted artists (stored lowercase in corrections). */
    val mutedArtists: List<String> = emptyList(),
)

fun primaryArtistOfRow(artist: String): String =
    artist.split(Regex(",|&")).firstOrNull()?.trim() ?: ""

/** The pool: seed first, then profile artists — deduped, MUTES REMOVED. */
fun buildFocusArtistPool(input: FocusArtistInput): List<String> {
    val muted = input.mutedArtists.map { it.trim().lowercase(Locale.ROOT) }.filter { it.isNotEmpty() }.toSet()
    val out = mutableListOf<String>()

    fun push(name: String?) {
        val n = (name ?: "").trim()
        if (n.isEmpty()) return
        if (muted.contains(n.lowercase(Locale.ROOT))) return
        if (out.any { it.lowercase(Locale.ROOT) == n.lowercase(Locale.ROOT) }) return
        out.add(n)
    }

    push(input.seedArtist)
    for (a in input.topArtists) push(a)
    return out
}

/** A row is out when its primary artist is muted (case-insensitive). */
fun isMutedRow(artist: String, mutedArtists: List<String>): Boolean {
    val muted = mutedArtists.map { it.trim().lowercase(Locale.ROOT) }.filter { it.isNotEmpty() }.toSet()
    return muted.contains(primaryArtistOfRow(artist).lowercase(Locale.ROOT))
}

/**
 * Focus playlist picks: low-energy picks sourced ONLY from the listener's
 * affinity pool (seed artist + profile top artists) and gated by the baked
 * energy ceiling. Returns empty on kill switch / unavailable ledger.
 */
suspend fun focusPicks(
    api: CatalogApi,
    profile: TasteProfile,
    now: Long,
    seed: Track?,
    disabled: Boolean = false,
    ledgerAvailable: Boolean = true,
    onPoolError: (String, Throwable) -> Unit = { _, _ -> },
    filterClean: (List<Track>) -> List<Track> = { SafetyFilter.filterClean(it) },
    reconcile: (List<Track>) -> List<Track> = { reconcileSoundAlikeRecordings(it) },
    bakedLookup: (String?, String?) -> BakedFeatures? = { title, artist -> lookupBakedFeatures(title, artist) },
): List<Track> {
    if (disabled || !ledgerAvailable) return emptyList()

    val topNames = topArtists(profile, now, 6).map { it.artist }
    val muted = profile.corrections.mutedArtists
    val artists = buildFocusArtistPool(
        FocusArtistInput(
            seedArtist = seed?.artist,
            topArtists = topNames,
            mutedArtists = muted,
        ),
    )

    val out = mutableListOf<Track>()
    val seen = HashSet<String>()

    fun pushCalm(rows: List<Track>, requireBaked: Boolean) {
        for (t in filterClean(reconcile(rows))) {
            if (out.size >= Focus.PICKS_COUNT) break
            if (isMutedRow(t.artist, muted)) continue // a muted artist's rows never queue
            val key = recordingKeyOf(t.title, primaryArtistOfRow(t.artist)).ifEmpty { t.id }
            if (seen.contains(key) || out.any { it.id == t.id }) continue
            val f = bakedLookup(t.title, t.artist)
            if (f != null) {
                if (f.e > Focus.MAX_ENERGY) continue // a banger is never focus music
            } else if (requireBaked) {
                continue // no baked evidence — never smuggled into the pool pass
            }
            seen.add(key)
            out.add(t)
        }
    }

    for (a in artists) {
        if (out.size >= Focus.PICKS_COUNT) break
        val rows = try {
            api.artistTracks(a, 10)
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            onPoolError("focus.artist", t)
            emptyList()
        }
        pushCalm(rows, requireBaked = true)
    }

    // Vibe-search ladder: the affinity pool was too narrow for a session.
    if (out.isEmpty()) {
        val rows = try {
            api.search("lofi focus study instrumental", Focus.PICKS_COUNT)
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            onPoolError("focus.search", t)
            emptyList()
        }
        pushCalm(rows, requireBaked = false)
    }
    return out.take(Focus.PICKS_COUNT)
}
