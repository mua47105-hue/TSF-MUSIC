package com.tsf.music.core.mindbeat

import com.tsf.music.core.model.Track
import kotlinx.coroutines.CancellationException
import java.util.Locale

/**
 * VIBE SHIFT (Task 28 · the felt-intelligence surface), ported verbatim
 * from `mindbeat.vibeShift()` in `src/ai/mindbeat.ts`.
 *
 * The session brain tracks where the listener's energy is heading; this
 * queues 3 tracks that pull the mood the other way (up when the session is
 * low/flat, down when it's peaking or winding down). Picks come ONLY from
 * the user's own affinity pools (seed artist + top profile artists);
 * fallback ladder: affinity pool → seed-artist deep cuts (flagged +
 * explained) → sound-alike from seed. Empty array = not enough evidence.
 */

private fun primaryArtistName(artist: String?): String =
    (artist ?: "").split(Regex(",|&")).firstOrNull()?.trim() ?: ""

suspend fun vibeShift(
    api: CatalogApi,
    profile: TasteProfile,
    session: SessionState,
    now: Long,
    seed: Track?,
    excludeIds: Set<String>,
    disabled: Boolean = false,
    ledgerAvailable: Boolean = true,
    soundAlike: suspend (Track, Int) -> List<Track> = { _, _ -> emptyList() },
    onPoolError: (String, Throwable) -> Unit = { _, _ -> },
): List<Track> {
    if (disabled || !ledgerAvailable) return emptyList()
    val energy = sessionEnergyOf(session)
    val up = energy < 0.5 // low session → inject energy; high session → calm it
    val lo: Double
    val hi: Double
    if (up) {
        lo = 0.6
        hi = 0.98
    } else {
        lo = 0.08
        hi = 0.45
    }

    val artists = mutableListOf<String>()
    fun pushArtist(a: String?) {
        val name = primaryArtistName(a)
        if (name.isNotEmpty() && artists.none { it.lowercase(Locale.ROOT) == name.lowercase(Locale.ROOT) }) {
            artists.add(name)
        }
    }
    pushArtist(seed?.artist)
    for (entry in topArtists(profile, now, 4)) pushArtist(entry.artist)

    val out = mutableListOf<Track>()
    for (a in artists) {
        if (out.size >= 3) break
        val rows = try {
            api.artistTracks(a, 14)
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            onPoolError("vibeShift.artist", t)
            emptyList()
        }
        for (t in rows) {
            if (out.size >= 3) break
            if (excludeIds.contains(t.id) || out.any { it.id == t.id }) continue
            val f = estimateFeatures(artist = t.artist, title = t.title, album = t.album)
            if (f.energy < lo || f.energy > hi) continue
            out.add(t.copy(isRecommended = true))
        }
    }

    // Fallback ladder: affinity pool too narrow → seed-artist deep cuts
    // only, still flagged + explained.
    if (out.isEmpty() && seed?.artist != null) {
        val seedArtist = primaryArtistName(seed.artist)
        if (seedArtist.isNotEmpty()) {
            val rows = try {
                api.artistTracks(seedArtist, 6)
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                onPoolError("vibeShift.deepCuts", t)
                emptyList()
            }
            for (t in rows) {
                if (excludeIds.contains(t.id) || out.any { it.id == t.id }) continue
                out.add(t.copy(isRecommended = true))
                if (out.size >= 3) break
            }
        }
    }

    // Phase 6 — bottom rung: sound-alike from the seed.
    if (out.isEmpty() && seed != null) {
        val rows = try {
            soundAlike(seed, 3)
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            onPoolError("vibeShift.soundAlike", t)
            emptyList()
        }
        for (t in rows) {
            if (excludeIds.contains(t.id) || out.any { it.id == t.id }) continue
            out.add(t)
            if (out.size >= 3) break
        }
    }
    return out
}
