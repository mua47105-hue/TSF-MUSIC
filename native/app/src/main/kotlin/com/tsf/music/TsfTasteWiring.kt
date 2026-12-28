package com.tsf.music

import com.tsf.music.core.database.TsfStore
import com.tsf.music.core.mindbeat.AffinitySource
import com.tsf.music.core.mindbeat.HalfLife
import com.tsf.music.core.mindbeat.ListenRecord
import com.tsf.music.core.mindbeat.SessionRecord
import com.tsf.music.core.mindbeat.TasteDna as MindbeatTasteDna
import com.tsf.music.core.mindbeat.TasteProfile
import com.tsf.music.core.mindbeat.decay
import com.tsf.music.core.mindbeat.normalizeArtist
import com.tsf.music.core.mindbeat.reconcileRecordings
import com.tsf.music.core.mindbeat.recordingKeyOf
import com.tsf.music.core.model.Playlist
import com.tsf.music.core.model.SafetyFilter
import com.tsf.music.core.model.Track
import com.tsf.music.core.network.NetworkRuntime
import com.tsf.music.core.network.searchSaavn
import com.tsf.music.feature.ai.ArtistWeightUi
import com.tsf.music.feature.ai.DaypartCellUi
import com.tsf.music.feature.ai.TasteBlend
import com.tsf.music.feature.ai.TasteProfileAggregate
import com.tsf.music.feature.ai.TasteProfileUi
import com.tsf.music.feature.ai.TasteUiState
import com.tsf.music.feature.ai.WeightPillUi
import com.tsf.music.feature.ai.buildTasteDna
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.pow
import kotlin.math.sqrt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * #33 production Taste hydration: builds the screen's UI model strictly from
 * the real MINDBEAT profile + TrustKV state + 180-day SQLite ledger slice.
 * Nothing here invents a profile; an empty profile is a real empty profile.
 */
internal fun buildTasteUiState(
    coreProfile: TasteProfile,
    listens: List<ListenRecord>,
    sessions: List<SessionRecord>,
    recsOff: Boolean,
    dataSaver: Boolean,
    now: Long = System.currentTimeMillis(),
): TasteUiState {
    val artists = coreProfile.artists.entries.map { (name, entry) ->
        val halfLife = if (entry.source == AffinitySource.HEART || entry.source == AffinitySource.ONBOARDING) {
            HalfLife.HEART
        } else {
            HalfLife.ARTIST
        }
        val ageDays = (now - entry.lastEventTs) / 86_400_000.0
        val decayed = decay(entry.w, ageDays, halfLife)
        val boost = coreProfile.corrections.boosts[name] ?: 1.0
        ArtistWeightUi(name, sqrt(maxOf(0.0, decayed)) * boost)
    }.sortedByDescending { it.weight }

    val genres = coreProfile.genres.entries
        .map { (name, entry) -> WeightPillUi(name, entry.w) }
        .sortedByDescending { it.weight }
    val languages = coreProfile.languages.entries
        .map { (name, entry) -> WeightPillUi(name, entry.w) }
        .sortedByDescending { it.weight }

    val daypart = coreProfile.daypart.mapValues { (_, cell) ->
        DaypartCellUi(
            topArtists = cell.artistWeights.entries
                .sortedByDescending { it.value }
                .take(2)
                .map { it.key },
            energyMean = cell.energyMean,
            sessionCount = cell.sessionCount,
        )
    }

    val profileUi = TasteProfileUi(
        sessionCount = coreProfile.sessionCount,
        artistCount = coreProfile.artists.size,
        epsilon = coreProfile.exploration.epsilon,
        artists = artists,
        genres = genres,
        languages = languages,
        daypart = daypart,
        mutedArtists = coreProfile.corrections.mutedArtists
            .map { normalizeArtist(it) }
            .filter { it.isNotEmpty() }
            .toSet(),
    )

    val dna = buildTasteDna(
        profile = TasteProfileAggregate(
            artists = coreProfile.artists.mapValues { it.value.w },
            genres = coreProfile.genres.mapValues { it.value.w },
            energyPrefMean = coreProfile.proxy.energyPref.mean,
            valencePrefMean = coreProfile.proxy.valencePref.mean,
        ),
        nowMillis = now,
    )

    return TasteUiState(
        profile = profileUi,
        recsOff = recsOff,
        dataSaver = dataSaver,
        myDna = dna,
        coreProfile = coreProfile,
        listens = listens,
        sessions = sessions,
    )
}

internal suspend fun loadTasteUiState(
    runtime: TsfContainer.Runtime,
    dataSaver: Boolean,
    now: Long = System.currentTimeMillis(),
): TasteUiState = withContext(Dispatchers.IO) {
    val mindbeat = runtime.mindbeat.mindbeat
    mindbeat.ready()
    val ledger = mindbeat.ledger
    val listens = ledger?.getListens(180) ?: emptyList()
    val sessions = ledger?.getSessions(180) ?: emptyList()
    buildTasteUiState(
        coreProfile = mindbeat.profile,
        listens = listens,
        sessions = sessions,
        recsOff = mindbeat.isDisabled(),
        dataSaver = dataSaver,
        now = now,
    )
}

internal sealed interface TasteBlendSaveOutcome {
    data class Saved(val added: Int, val shared: Int, val partial: Boolean) : TasteBlendSaveOutcome
    data object NothingResolved : TasteBlendSaveOutcome
    data object Failed : TasteBlendSaveOutcome
}

/**
 * Resolves the shared + bridge artists of a computed [TasteBlend] through the
 * real catalog, safety-filters/reconciles rows, and saves a dated playlist in
 * `TsfStore` (mirrors `mindbeat.buildBlendPlaylist`).
 */
internal suspend fun saveTasteBlendPlaylist(
    blend: TasteBlend,
    store: TsfStore,
    searchArtist: suspend (String, Int) -> List<Track> = { name, limit ->
        searchSaavn("$name songs", limit = limit)
    },
    onPlaylistPersisted: ((Playlist) -> Unit)? = null,
    now: () -> Long = { System.currentTimeMillis() },
): TasteBlendSaveOutcome = withContext(Dispatchers.IO) {
    val artists = (blend.shared.map { it.name } + blend.bridge.map { it.name }).distinct()
    val out = ArrayList<Track>()
    val seen = HashSet<String>()
    val deadline = now() + MindbeatTasteDna.RESOLVE_BUDGET_MS
    var partial = false
    for (artist in artists) {
        if (out.size >= MindbeatTasteDna.BLEND_TRACKS) break
        if (out.isNotEmpty() && now() > deadline) {
            partial = true
            break
        }
        val name = artist.split(',', '&').firstOrNull()?.trim().orEmpty()
        if (name.isEmpty()) continue
        val rows = try {
            searchArtist(name, 6)
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            NetworkRuntime.bestEffortFailure("app.taste.blend.artist", t)
            emptyList()
        }
        for (track in SafetyFilter.filterClean(reconcileRecordings(rows))) {
            val key = recordingKeyOf(track.title, track.artist)
            if (seen.contains(key) || out.any { it.id == track.id }) continue
            seen.add(key)
            out.add(track)
            if (out.size >= MindbeatTasteDna.BLEND_TRACKS) break
        }
    }
    if (out.isEmpty()) return@withContext TasteBlendSaveOutcome.NothingResolved
    return@withContext try {
        val edition = SimpleDateFormat("MMM d", Locale.US).format(Date(now()))
        // #158: the direct TsfStore playlist write and the warmed-cache
        // publication are one non-cancellable unit; caller cancellation
        // cannot land between persistence and cache coherence.
        withContext(NonCancellable) {
            val saved = store.createPlaylist("Taste DNA Blend · $edition", out)
            onPlaylistPersisted?.invoke(saved)
        }
        TasteBlendSaveOutcome.Saved(added = out.size, shared = blend.shared.size, partial = partial)
    } catch (c: CancellationException) {
        throw c
    } catch (t: Throwable) {
        NetworkRuntime.bestEffortFailure("app.taste.blend.save", t)
        TasteBlendSaveOutcome.Failed
    }
}
