package com.tsf.music.core.audio

import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import com.tsf.music.core.network.PerfMarks
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.max

/** UI-facing controller state; progress lives in its own flow (D2). */
data class PlayerUiState(
    val queue: List<Track> = emptyList(),
    val active: Track? = null,
    val optimistic: Track? = null,
    val isPlaying: Boolean = false,
    val loading: Boolean = false,
    val shuffle: Boolean = false,
    val smartShuffle: Boolean = false,
    val autoplay: Boolean = true,
    val repeat: RepeatMode = RepeatMode.OFF,
    val favorites: Set<String> = emptySet(),
)

data class PlaybackCapabilityConfig(
    val capabilities: List<PlaybackCapability> = listOf(
        PlaybackCapability.PLAY,
        PlaybackCapability.PAUSE,
        PlaybackCapability.SKIP_TO_NEXT,
        PlaybackCapability.SKIP_TO_PREVIOUS,
        PlaybackCapability.SEEK_TO,
    ),
    val notificationCapabilities: List<PlaybackCapability> = capabilities,
    val compactCapabilities: List<PlaybackCapability> = listOf(
        PlaybackCapability.PLAY,
        PlaybackCapability.PAUSE,
        PlaybackCapability.SKIP_TO_NEXT,
    ),
)

class ControllerPlatform(
    val apiLevel: Int = 34,
    val requestNotificationPermission: suspend () -> Unit = {},
    val toast: (String) -> Unit = {},
    val waitMs: suspend (Long) -> Unit = { millis ->
        if (millis > 0) delay(millis)
    },
)

data class LikeBatchResult(
    val attempted: Int,
    val liked: Int,
)

/** D15 pure law: a session snapshot requires at least 3 tracks. */
fun shouldSnapshotSession(queueSize: Int): Boolean = queueSize >= 3

const val SESSION_SEED_CAP: Int = 25

private data class SpreadTrackRef(
    override val id: String,
    override val artist: String,
    val track: Track,
) : SpreadTrack

/**
 * Playback controller — port of `src/player/PlayerProvider.tsx` (D1–D15,
 * D40/D41, D11/D12). All engine interaction goes through [PlaybackEngine]
 * so the exact Media3 stack is replaceable in tests.
 */
class PlaybackController(
    private val engine: PlaybackEngine,
    private val builder: PlayableBuilder,
    private val prewarm: PrewarmManager,
    private val imagePrewarm: ImagePrewarmManager,
    private val library: PlaybackLibraryStore,
    private val mindbeat: PlaybackMindbeat,
    private val queueSaver: QueueSaver,
    private val queueDeps: QueuePersistenceDeps,
    private val bus: VolumeBus,
    private val smartVolume: SmartVolumeController,
    private val crossfade: CrossfadeEngine,
    private val rate: PlaybackRateController,
    private val replayGainDsp: ReplayGainDsp? = null,
    private val appState: () -> String = { "active" },
    private val platform: ControllerPlatform = ControllerPlatform(),
    private val now: () -> Long = { System.currentTimeMillis() },
    private val scope: CoroutineScope? = null,
) {
    private val _state = MutableStateFlow(PlayerUiState())
    val state: StateFlow<PlayerUiState> = _state

    private val _progressMs = MutableStateFlow(0L)
    val progressMs: StateFlow<Long> = _progressMs

    private val _durationMs = MutableStateFlow(0L)
    val durationMs: StateFlow<Long> = _durationMs

    val capabilityConfig: PlaybackCapabilityConfig = PlaybackCapabilityConfig()

    /** Installed intelligence port (real MINDBEAT in the shipped app, #32). */
    val mindbeatPort: PlaybackMindbeat get() = mindbeat

    /**
     * #82 — the live app state this controller's transition-ownership gate
     * (`providerOwnsTransition`) actually consults. Exposed so the shipped
     * graph can be proven to read the shared process-wide state (G5
     * single-owner) instead of a stale "active" default.
     */
    fun currentAppState(): String = appState()

    private val setupMutex = Mutex()
    private var setupDone: Boolean = false
    var setupAttempts: Int = 0
        private set
    var notificationAsked: Boolean = false
        private set
    var notificationPermissionRequests: Int = 0
        private set

    private var surfaceRef: String = "user_queue"
    private var originalQueue: List<Track> = emptyList()
    private val pinnedIds = LinkedHashSet<String>()
    private var sessionStartAt: Long? = null
    private var recentPushed: String = ""
    private var pendingSkip: Boolean = false
    private var prevTrackId: String = ""
    private var restoredActiveId: String? = null

    val pendingRestoredActiveId: String? get() = restoredActiveId

    // ── Setup / capabilities (D1) ───────────────────────────────────────
    private suspend fun askNotificationPermissionOnce() {
        if (notificationAsked) return
        notificationAsked = true
        if (platform.apiLevel >= 33) {
            notificationPermissionRequests += 1
            try {
                platform.requestNotificationPermission()
            } catch (t: Throwable) {
                rethrowCancellation(t)
                Unit
            }
        }
    }

    suspend fun ensureSetup(): Boolean {
        if (setupDone) return true
        return setupMutex.withLock {
            if (setupDone) return@withLock true
            setupAttempts += 1
            val result = try {
                engine.setup()
            } catch (t: Throwable) {
                rethrowCancellation(t)
                Result.failure(t)
            }
            if (result.isSuccess) {
                setupDone = true
                true
            } else {
                false
            }
        }
    }

    // ── Boot / restore (D3) ─────────────────────────────────────────────
    suspend fun boot() {
        if (!ensureSetup()) return
        try {
            val engineQueue = engine.getQueue()
            if (engineQueue.isNotEmpty()) {
                val active = engine.getActiveTrack()
                // #168: D3 engine-first boot must preserve the surviving
                // queue as the canonical shuffle-OFF order.
                originalQueue = engineQueue.filter { !it.isRecommended }
                _state.value = _state.value.copy(
                    queue = engineQueue,
                    active = active,
                    isPlaying = engine.state.value.isPlaying,
                    repeat = engine.state.value.repeatMode,
                )
                if (active != null) handleActiveTrack(active, engineQueue)
            } else {
                val saved = loadQueue(queueDeps)
                if (saved != null) {
                    restoredActiveId = saved.activeId
                    _state.value = _state.value.copy(
                        queue = saved.tracks,
                        active = null,
                        isPlaying = false,
                    )
                } else {
                    _state.value = _state.value.copy(queue = emptyList(), active = null, isPlaying = false)
                }
            }
            val favs = try {
                library.favorites()
            } catch (t: Throwable) {
                rethrowCancellation(t)
                emptyList()
            }
            _state.value = _state.value.copy(
                favorites = favs.map { it.id }.toSet(),
                smartShuffle = try { library.getSmartShuffle() } catch (t: Throwable) { rethrowCancellation(t); false },
                autoplay = try { library.getAutoplay() } catch (t: Throwable) { rethrowCancellation(t); true },
            )
            try {
                smartVolume.init()
            } catch (t: Throwable) {
                rethrowCancellation(t)
                Unit
            }
            try {
                rate.initPlaybackRate()
            } catch (t: Throwable) {
                rethrowCancellation(t)
                Unit
            }
            try {
                mindbeat.init()
                mindbeat.warmHeavyTables()
            } catch (t: Throwable) {
                rethrowCancellation(t)
                Unit
            }
        } catch (t: Throwable) {
            rethrowCancellation(t)
            Unit
        }
    }

    // ── Progress / queue mirror (D2) ────────────────────────────────────
    fun updateProgress(positionMs: Long, durationMsMs: Long) {
        _progressMs.value = max(0L, positionMs)
        _durationMs.value = max(0L, durationMsMs)
    }

    suspend fun refreshQueue(instrument: Boolean = false) {
        try {
            val q = engine.getQueue()
            val active = engine.getActiveTrack()
            val es = engine.state.value
            val next = _state.value.copy(
                queue = q,
                active = active,
                isPlaying = es.isPlaying,
                repeat = es.repeatMode,
                optimistic = if (active != null) _state.value.optimistic?.takeIf { it.id != active.id } else _state.value.optimistic,
            )
            _state.value = next
            if (instrument) {
                if (active != null) handleActiveTrack(active, q) else finalizeActiveListen()
            }
            maybeSaveQueue()
        } catch (t: Throwable) {
            rethrowCancellation(t)
            Unit
        }
    }

    fun updateEngineState(es: EngineState) {
        _progressMs.value = max(0L, es.positionMs)
        _durationMs.value = max(0L, es.durationMs)
        _state.value = _state.value.copy(
            queue = es.queue,
            active = es.queue.getOrNull(es.activeIndex) ?: _state.value.active,
            isPlaying = es.isPlaying,
            repeat = es.repeatMode,
        )
    }

    private fun maybeSaveQueue() {
        val s = _state.value
        if (s.queue.isEmpty()) return
        try {
            queueSaver.save(s.queue, s.active?.id)
        } catch (t: Throwable) {
            rethrowCancellation(t)
            Unit
        }
    }

    // ── PlayQueue (D4/D6) ───────────────────────────────────────────────
    suspend fun playQueue(
        tracks: List<Track>,
        startIndex: Int = 0,
        surface: String = "user_playlist",
    ): Int {
        surfaceRef = surface
        resetPrewarmStores()
        // F32/[TSF-PERF]: the lab pairs this with the next audio-playing
        // mark to measure time-to-audio (port of PlayerProvider.tsx:571).
        PerfMarks.mark("play-request", tracks.getOrNull(startIndex)?.id.orEmpty())
        val planted = tracks.getOrNull(startIndex)
        if (planted != null) {
            _state.value = _state.value.copy(optimistic = planted)
        }
        if (!ensureSetup()) {
            _state.value = _state.value.copy(optimistic = null)
            return 0
        }
        // #84/RN parity (PlayerProvider.tsx:568-569): the POST_NOTIFICATIONS
        // ask rides the FIRST PLAY — when the media notification is actually
        // imminent — never cold launch. Asking from ensureSetup/boot put a
        // system permission dialog over the fresh shell at every launch,
        // blocking onboarding/navigation (E2E lab run 50860672016).
        askNotificationPermissionOnce()
        return try {
            val wanted = tracks.getOrNull(startIndex)
            val wantedId = wanted?.id
            val first = builder.build(tracks)
            if (first.rows.isEmpty() || wantedId == null) {
                if (wanted?.source == TrackSource.YOUTUBE) {
                    platform.toast("YouTube stream unavailable right now — retrying via secure resolver in a moment")
                    platform.waitMs(1200L)
                    val retry = builder.build(tracks, invalidateYoutubeCacheFirst = true)
                    val retryStart = retry.rows.indexOfFirst { it.track.id == wantedId }
                    if (retry.rows.isNotEmpty() && wantedId != null && retryStart >= 0) {
                        val inserted = startRows(retry.rows, retryStart, tracks)
                        if (inserted > 0) return inserted
                    }
                    platform.toast("That YouTube track is unavailable right now")
                }
                _state.value = _state.value.copy(optimistic = null)
                return 0
            }
            val startAt = first.rows.indexOfFirst { it.track.id == wantedId }
            if (startAt < 0) {
                platform.toast(
                    if (wanted?.source == TrackSource.YOUTUBE) {
                        "That YouTube track is unavailable right now"
                    } else {
                        "Could not queue that song"
                    },
                )
                _state.value = _state.value.copy(optimistic = null)
                return 0
            }
            startRows(first.rows, startAt, tracks)
        } catch (t: Throwable) {
            rethrowCancellation(t)
            _state.value = _state.value.copy(optimistic = null)
            0
        }
    }

    private suspend fun startRows(rows: List<PlayableRow>, startAt: Int, sourceTracks: List<Track>): Int {
        val mapped = rows.map { it.track }
        val wantedId = rows.getOrNull(startAt)?.track?.id
        val inserted = engine.setQueue(mapped, startAt)
        if (inserted <= 0) {
            _state.value = _state.value.copy(optimistic = null)
            return 0
        }
        // Wanted-row guard: if the engine itself dropped the tapped row,
        // never fall through and start a different song.
        val activeId = try { engine.getActiveTrack()?.id } catch (t: Throwable) { rethrowCancellation(t); null }
        val wantedPresent = wantedId == null || try {
            engine.getQueue().any { it.id == wantedId }
        } catch (t: Throwable) {
            rethrowCancellation(t)
            false
        }
        if (wantedId != null && (!wantedPresent || activeId != wantedId)) {
            try {
                engine.setQueue(emptyList(), 0)
            } catch (t: Throwable) {
                rethrowCancellation(t)
                Unit
            }
            _state.value = _state.value.copy(optimistic = null)
            return 0
        }
        // #168: canonical shuffle-OFF order contains only non-recommended
        // base rows; injected smart-shuffle picks are layered on top.
        originalQueue = sourceTracks.filter { t -> !t.isRecommended && mapped.any { it.id == t.id } }
        engine.play()
        try {
            rate.reapplyPlaybackRate()
        } catch (t: Throwable) {
            rethrowCancellation(t)
            Unit
        }
        crossfade.resetRamp()
        _state.value = _state.value.copy(
            queue = engine.getQueue().ifEmpty { mapped },
            active = engine.getActiveTrack() ?: mapped.getOrNull(startAt),
            optimistic = null,
            isPlaying = engine.state.value.isPlaying || inserted > 0,
        )
        refreshQueue(instrument = true)
        maybeSaveQueue()
        if (_state.value.smartShuffle) {
            try {
                injectRecommendations(startAt)
            } catch (t: Throwable) {
                rethrowCancellation(t)
                Unit
            }
        }
        return inserted
    }

    private fun resetPrewarmStores() {
        try {
            prewarm.resetPrewarm()
        } catch (t: Throwable) {
            rethrowCancellation(t)
            Unit
        }
    }

    // ── Toggle / next / prev / seek (D3/D8/D9/D14) ──────────────────────
    suspend fun togglePlay() {
        if (!ensureSetup()) return
        val idx = try {
            engine.getActiveIndex()
        } catch (t: Throwable) {
            rethrowCancellation(t)
            null
        }
        if (idx == null) {
            val q = _state.value.queue.ifEmpty { try { engine.getQueue() } catch (t: Throwable) { rethrowCancellation(t); emptyList() } }
            if (q.isNotEmpty()) {
                val handoff = restoredActiveId
                restoredActiveId = null
                val start = if (handoff != null) q.indexOfFirst { it.id == handoff }.let { if (it >= 0) it else 0 } else 0
                playQueue(q, start)
            }
            return
        }
        if (engine.state.value.isPlaying) engine.pause() else engine.play()
        refreshQueue()
    }

    suspend fun next() {
        // F32/[TSF-PERF]: skip latency = skip-request → next audio-playing
        // (port of PlayerProvider.tsx:719, the Spotify-grade bar).
        PerfMarks.mark("skip-request")
        try {
            val idx = engine.getActiveIndex()
            if (idx != null) {
                val current = engine.getActiveTrack()
                mindbeat.markPendingSkip()
                pendingSkip = true
                if (current?.isRecommended == true && _state.value.smartShuffle) {
                    try {
                        mindbeat.trackFinished(true, "skip")
                    } catch (t: Throwable) {
                        rethrowCancellation(t)
                        Unit
                    }
                    injectRecommendations(idx, current)
                    try {
                        engine.skipToNext()
                    } catch (t: Throwable) {
                        rethrowCancellation(t)
                        Unit
                    }
                    return
                }
            }
        } catch (t: Throwable) {
            rethrowCancellation(t)
            Unit
        }
        try {
            engine.skipToNext()
        } catch (t: Throwable) {
            rethrowCancellation(t)
            Unit
        }
        refreshQueue(instrument = true)
    }

    suspend fun prev() {
        try {
            val pos = engine.getPositionMs()
            if (pos > 3000L) {
                engine.seekTo(0L)
                return
            }
            engine.skipToPrevious()
        } catch (t: Throwable) {
            rethrowCancellation(t)
            try {
                engine.seekTo(0L)
            } catch (t: Throwable) {
                rethrowCancellation(t)
                Unit
            }
        }
        refreshQueue(instrument = true)
    }

    suspend fun seek(positionMs: Long) {
        try {
            val from = engine.getPositionMs()
            mindbeat.seek(from, max(0L, positionMs))
        } catch (t: Throwable) {
            rethrowCancellation(t)
            Unit
        }
        try {
            engine.seekTo(max(0L, positionMs))
        } catch (t: Throwable) {
            rethrowCancellation(t)
            Unit
        }
        _progressMs.value = max(0L, positionMs)
    }

    // ── Shuffle / smart shuffle (D7/D8/D44) ─────────────────────────────
    suspend fun setShuffle(on: Boolean) {
        _state.value = _state.value.copy(shuffle = on)
        try {
            if (!ensureSetup()) return
            val q = engine.getQueue()
            val currentIdx = engine.getActiveIndex() ?: return
            if (q.isEmpty()) return
            val currentId = q.getOrNull(currentIdx)?.id
            val upcoming = q.filterIndexed { i, _ -> i != currentIdx }
            val reordered: List<Track> = if (on) {
                val seed = shuffleSeedFor(upcoming.map { it.id }, now(), ::hash32)
                val refs = upcoming.map { SpreadTrackRef(it.id, it.artist, it) }
                spreadShuffle(refs, seededRandom(seed)).map { it.track }
            } else {
                // #168: defensive fallback if no canonical snapshot exists yet.
                originalQueue.ifEmpty { q.filter { !it.isRecommended } }
                    .filter { it.id != currentId }
            }
            prewarm.resetPrewarm()
            val removeIndices = q.indices.filter { it != currentIdx }.sortedDescending()
            for (i in removeIndices) {
                engine.removeAt(i)
            }
            if (reordered.isNotEmpty()) {
                val playable = builder.build(reordered)
                for (row in playable.rows) {
                    engine.addToQueue(row.track, -1)
                }
            }
            refreshQueue()
            _state.value = _state.value.copy(shuffle = on)
        } catch (t: Throwable) {
            rethrowCancellation(t)
            _state.value = _state.value.copy(shuffle = on)
        }
    }

    suspend fun setSmartShuffle(on: Boolean) {
        _state.value = _state.value.copy(smartShuffle = on)
        try {
            library.setSmartShuffle(on)
        } catch (t: Throwable) {
            rethrowCancellation(t)
            Unit
        }
        platform.toast(if (on) "Smart Shuffle on — TSF AI is mixing in picks" else "Smart Shuffle off")
        try {
            if (!ensureSetup()) return
            if (!on) {
                val q = engine.getQueue()
                val removeIndices = q.mapIndexedNotNull { i, t -> if (t.isRecommended) i else null }.sortedDescending()
                for (i in removeIndices) engine.removeAt(i)
                refreshQueue()
                return
            }
            val currentIdx = engine.getActiveIndex() ?: 0
            injectRecommendations(currentIdx)
        } catch (t: Throwable) {
            rethrowCancellation(t)
            Unit
        }
    }

    suspend fun injectRecommendations(currentIdx: Int, healFrom: Track? = null) {
        if (!ensureSetup()) return
        val q = engine.getQueue()
        val base = q.filter { !it.isRecommended }
        if (base.size < 2 && healFrom == null) return
        val upcoming = q.drop(currentIdx + 1)
        var recs = try {
            mindbeat.shuffleRecs(upcoming, healFrom)
        } catch (t: Throwable) {
            rethrowCancellation(t)
            emptyList()
        }
        if (recs.isEmpty()) {
            recs = try {
                mindbeat.recommendations(base.drop(currentIdx).take(10), 6)
            } catch (t: Throwable) {
                rethrowCancellation(t)
                emptyList()
            }
        }
        if (recs.isEmpty()) return
        if (healFrom != null) {
            val removeIdx = q.mapIndexedNotNull { i, t -> if (t.isRecommended && i > currentIdx) i else null }
                .sortedDescending()
            for (i in removeIdx) engine.removeAt(i)
        }
        // #176: healing must never insert a recommendation ahead of rows the
        // user pinned with playNext() (D10). Compute the insertion point on
        // the post-removal queue and skip the pinned next rows so skipToNext
        // lands on the pinned row, with fresh recs interleaved after it.
        val currentQueue = if (healFrom != null) engine.getQueue() else q
        var insertAt = currentIdx + 1
        while (insertAt < currentQueue.size && currentQueue[insertAt].id in pinnedIds) {
            insertAt += 1
        }
        for (rec in recs.take(6)) {
            val playable = try {
                builder.build(listOf(rec.copy(isRecommended = true)))
            } catch (t: Throwable) {
                rethrowCancellation(t)
                BuildPlayableResult(emptyList(), BuildStats())
            }
            if (playable.rows.isNotEmpty()) {
                val row = playable.rows[0]
                if (engine.addToQueue(row.track.copy(isRecommended = true), insertAt)) {
                    insertAt += 2
                }
            }
        }
        // #168: injected recommendations are not canonical base rows, so
        // originalQueue stays untouched (shuffle OFF must not resurrect them).
        refreshQueue()
    }

    // ── Repeat / likes / queue mutations (D9–D12) ───────────────────────
    suspend fun cycleRepeat() {
        val nextMode = _state.value.repeat.next()
        _state.value = _state.value.copy(repeat = nextMode)
        try {
            engine.setRepeatMode(nextMode)
        } catch (t: Throwable) {
            rethrowCancellation(t)
            Unit
        }
    }

    suspend fun toggleLike(track: Track): Boolean {
        val meta = track.copy(streamUrl = null, localUri = null, encryptedUrl = null)
        val nowFav = try {
            library.toggleFavorite(meta)
        } catch (t: Throwable) {
            rethrowCancellation(t)
            return false
        }
        val favs = _state.value.favorites.toMutableSet()
        if (nowFav) favs.add(track.id) else favs.remove(track.id)
        _state.value = _state.value.copy(favorites = favs)
        try {
            if (nowFav) mindbeat.liked(track, surfaceRef) else mindbeat.unliked(track)
        } catch (t: Throwable) {
            rethrowCancellation(t)
            Unit
        }
        platform.toast(if (nowFav) "Added to Liked Songs" else "Removed from Liked Songs")
        return nowFav
    }

    /**
     * D12 batch: pure `pickUnfavorited` filter, serialized writes, and ONE
     * summary toast emitted only after every write resolved.
     */
    suspend fun likeBatch(tracks: List<Track>): LikeBatchResult {
        val favorites = _state.value.favorites
        val fresh = pickUnfavorited(tracks, favorites)
        var liked = 0
        for (t in fresh) {
            val meta = t.copy(streamUrl = null, localUri = null, encryptedUrl = null)
            val nowFav = try {
                library.toggleFavorite(meta)
            } catch (t: Throwable) {
                rethrowCancellation(t)
                false
            }
            if (nowFav) {
                liked += 1
                val favs = _state.value.favorites.toMutableSet()
                favs.add(t.id)
                _state.value = _state.value.copy(favorites = favs)
                try {
                    mindbeat.liked(t, surfaceRef)
                } catch (t: Throwable) {
                    rethrowCancellation(t)
                    Unit
                }
            }
        }
        platform.toast(if (liked == 1) "Added 1 song to Liked Songs" else "Added $liked songs to Liked Songs")
        return LikeBatchResult(fresh.size, liked)
    }

    suspend fun playNext(track: Track): Boolean {
        if (!ensureSetup()) return false
        val playable = try {
            builder.build(listOf(track))
        } catch (t: Throwable) {
            rethrowCancellation(t)
            BuildPlayableResult(emptyList(), BuildStats())
        }
        if (playable.rows.isEmpty()) {
            platform.toast(
                if (track.source == TrackSource.YOUTUBE) "That YouTube track is unavailable right now" else "Could not queue that song",
            )
            return false
        }
        val currentIdx = engine.getActiveIndex()
        val added = engine.addToQueue(playable.rows[0].track, (currentIdx ?: -1) + 1)
        if (!added) {
            platform.toast("Could not queue that song")
            return false
        }
        pinnedIds.add(track.id)
        // #168: keep the canonical queue in sync with the pinned insert.
        insertBaseAfterActive(listOf(playable.rows[0].track))
        refreshQueue()
        try {
            mindbeat.queueAdded(track, surfaceRef)
        } catch (t: Throwable) {
            rethrowCancellation(t)
            Unit
        }
        platform.toast("Playing next: ${track.title}")
        return true
    }

    suspend fun addToQueue(track: Track): Boolean {
        if (!ensureSetup()) return false
        val playable = try {
            builder.build(listOf(track))
        } catch (t: Throwable) {
            rethrowCancellation(t)
            BuildPlayableResult(emptyList(), BuildStats())
        }
        if (playable.rows.isEmpty()) {
            platform.toast(
                if (track.source == TrackSource.YOUTUBE) "That YouTube track is unavailable right now" else "Could not queue that song",
            )
            return false
        }
        val added = engine.addToQueue(playable.rows[0].track, -1)
        if (!added) return false
        // #168: append non-recommended base rows to the canonical order too.
        val row = playable.rows[0].track
        if (!row.isRecommended) originalQueue = originalQueue + row
        refreshQueue()
        platform.toast("Added to queue: ${track.title}")
        return true
    }

    suspend fun removeFromQueue(trackId: String) {
        pinnedIds.remove(trackId)
        try {
            val q = engine.getQueue()
            val idx = q.indexOfFirst { it.id == trackId }
            if (idx >= 0) {
                val wasRec = q[idx].isRecommended
                val wasActive = engine.getActiveTrack()?.id == trackId
                engine.removeAt(idx)
                // #168: a manually removed row must not be resurrected by a
                // later shuffle OFF.
                originalQueue = originalQueue.filter { it.id != trackId }
                // #152: removing the active row is an active-track
                // transition (or final listen when the queue empties).
                refreshQueue(instrument = wasActive)
                try {
                    mindbeat.queueRemoved(trackId, wasRec)
                } catch (t: Throwable) {
                    rethrowCancellation(t)
                    Unit
                }
                platform.toast("Removed from queue")
            }
        } catch (t: Throwable) {
            rethrowCancellation(t)
            Unit
        }
    }

    suspend fun queueVibeShift(tracks: List<Track>): Int {
        if (tracks.isEmpty() || !ensureSetup()) return 0
        val playable = try {
            builder.build(tracks)
        } catch (t: Throwable) {
            rethrowCancellation(t)
            BuildPlayableResult(emptyList(), BuildStats())
        }
        if (playable.rows.isEmpty()) return 0
        val currentIdx = engine.getActiveIndex()
        var insertAt = (currentIdx ?: -1) + 1
        var added = 0
        val insertedBase = mutableListOf<Track>()
        for (row in playable.rows) {
            if (engine.addToQueue(row.track, insertAt)) {
                insertAt += 1
                added += 1
                if (!row.track.isRecommended) insertedBase.add(row.track)
                try {
                    mindbeat.queueAdded(row.track, surfaceRef)
                } catch (t: Throwable) {
                    rethrowCancellation(t)
                    Unit
                }
            }
        }
        // #168: mirror the inserted base rows into the canonical order.
        insertBaseAfterActive(insertedBase)
        refreshQueue()
        return added
    }

    // ── Vibe sort (D11) ─────────────────────────────────────────────────
    data class VibeSortOutcome(val count: Int, val largestStep: Double, val honest: Boolean)

    suspend fun optimizeQueueByVibe(): VibeSortOutcome {
        try {
            if (!ensureSetup()) return VibeSortOutcome(0, 0.0, true)
            val q = engine.getQueue()
            val currentIdx = engine.getActiveIndex() ?: return VibeSortOutcome(0, 0.0, true)
            if (q.isEmpty()) return VibeSortOutcome(0, 0.0, true)
            val current = q.getOrNull(currentIdx)
            val upcoming = q.filterIndexed { i, _ -> i != currentIdx }
            if (upcoming.size < QueueVibeTuning.MIN_TRACKS) return VibeSortOutcome(0, 0.0, true)
            val features = HashMap<String, Double>()
            for (t in upcoming) {
                features[t.id] = mindbeat.featuresEnergy(t)
            }
            val seed = if (current != null) mindbeat.featuresEnergy(current) else null
            val pinned = upcoming.filter { pinnedIds.contains(it.id) }.map { it.id }
            val result = optimizeQueueByVibe(upcoming, features, pinned, seed)
            pinnedIds.clear()
            prewarm.resetPrewarm()
            val removeIndices = q.indices.filter { it != currentIdx }.sortedDescending()
            for (i in removeIndices) engine.removeAt(i)
            val playable = builder.build(result.order)
            for (row in playable.rows) engine.addToQueue(row.track, -1)
            // #168: vibe sort establishes a new canonical base order.
            originalQueue = engine.getQueue().filter { !it.isRecommended }
            refreshQueue()
            return VibeSortOutcome(
                count = playable.rows.size,
                largestStep = result.largestStep,
                honest = stepWithinBound(result.largestStep),
            )
        } catch (t: Throwable) {
            rethrowCancellation(t)
            return VibeSortOutcome(0, 0.0, true)
        }
    }

    /**
     * #168: inserts base rows into the canonical shuffle-OFF order directly
     * after the active base row (or before the next base row when the active
     * row is a smart-shuffle recommendation), matching the live engine queue
     * so shuffle OFF restores every added/pinned row in order.
     */
    private suspend fun insertBaseAfterActive(rows: List<Track>) {
        val base = rows.filter { !it.isRecommended }
        if (base.isEmpty()) return
        val activeId = engine.getActiveTrack()?.id ?: _state.value.active?.id
        val activeIdx = originalQueue.indexOfFirst { it.id == activeId }
        val insertAt = if (activeIdx >= 0) {
            activeIdx + 1
        } else {
            val q = engine.getQueue()
            val liveActiveIdx = q.indexOfFirst { it.id == activeId }
            val nextBaseId = if (liveActiveIdx >= 0) {
                q.drop(liveActiveIdx + 1)
                    .firstOrNull { !it.isRecommended && base.none { b -> b.id == it.id } }
                    ?.id
            } else {
                null
            }
            val idx = if (nextBaseId != null) originalQueue.indexOfFirst { it.id == nextBaseId } else -1
            if (idx >= 0) idx else originalQueue.size
        }
        val mutable = originalQueue.toMutableList()
        mutable.addAll(insertAt, base)
        originalQueue = mutable
    }

    // ── Track transition instrumentation (D14/D40) ──────────────────────
    private suspend fun finalizeActiveListen() {
        if (prevTrackId.isEmpty()) return
        try {
            mindbeat.trackFinished(pendingSkip, if (pendingSkip) "skip" else "jump")
        } catch (t: Throwable) {
            rethrowCancellation(t)
        }
        pendingSkip = false
        prevTrackId = ""
        recentPushed = ""
    }

    suspend fun handleActiveTrack(active: Track?, queue: List<Track>? = null) {
        if (active == null || active.id.isEmpty() || active.id == prevTrackId) return
        val q = queue ?: try { engine.getQueue() } catch (t: Throwable) { rethrowCancellation(t); emptyList() }

        // Smart Volume + ReplayGain run before the ownership gate so
        // background transitions still get the DSP treatment.
        try {
            val energy = mindbeat.bakedEnergy(active)
            smartVolume.applyForTrack(energy)
        } catch (t: Throwable) {
            rethrowCancellation(t)
            Unit
        }
        try {
            if (isSingleAlbumQueue(active, q)) {
                val loudnesses = q.map { mindbeat.bakedLoudness(it) }
                val factor = gainToLinear(computeAlbumGain(loudnesses))
                applyReplayGainFactor(factor)
            } else {
                val factor = replayGainFactor(mindbeat.bakedLoudness(active))
                applyReplayGainFactor(factor)
            }
        } catch (t: Throwable) {
            rethrowCancellation(t)
            Unit
        }

        if (!providerOwnsTransition(appState(), active.id, prevTrackId)) {
            prevTrackId = active.id
            return
        }
        val prevId = prevTrackId
        prevTrackId = active.id
        if (prevId.isNotEmpty()) {
            try {
                mindbeat.trackFinished(pendingSkip, if (pendingSkip) "skip" else "jump")
            } catch (t: Throwable) {
                rethrowCancellation(t)
                Unit
            }
            pendingSkip = false
        }
        if (active.id != recentPushed) {
            recentPushed = active.id
            val meta = stripForPersistence(active)
            try {
                library.pushRecent(meta)
                library.incrementPlayCount(meta)
            } catch (t: Throwable) {
                rethrowCancellation(t)
                Unit
            }
        }
        try {
            mindbeat.trackStarted(active, surfaceRef)
        } catch (t: Throwable) {
            rethrowCancellation(t)
            Unit
        }
        if (prevId.isNotEmpty()) primeWave1(active.id)
        _state.value = _state.value.copy(active = active, queue = if (q.isNotEmpty()) q else _state.value.queue)
    }

    private fun applyReplayGainFactor(factor: Double) {
        val dsp = replayGainDsp
        if (dsp != null) dsp.setReplayGainFactor(factor) else bus.setReplayGainFactor(factor)
    }

    suspend fun primeWave1(activeId: String) {
        try {
            val q = engine.getQueue()
            val idx = q.indexOfFirst { it.id == activeId }
            if (idx >= 0) {
                prewarm.primePrewarm(q, idx)
                imagePrewarm.primeImagePrewarm(q, idx)
            }
        } catch (t: Throwable) {
            rethrowCancellation(t)
            Unit
        }
    }

    // ── Session lifecycle / snapshot (D15) ──────────────────────────────
    suspend fun onAppStateChanged(newState: String) {
        if (newState == "active") {
            if (sessionStartAt == null) sessionStartAt = now()
            refreshQueue()
            try {
                mindbeat.appActive()
            } catch (t: Throwable) {
                rethrowCancellation(t)
                Unit
            }
        } else if (newState == "background") {
            try {
                mindbeat.appBackground()
            } catch (t: Throwable) {
                rethrowCancellation(t)
                Unit
            }
            try {
                queueSaver.flush()
            } catch (t: Throwable) {
                rethrowCancellation(t)
                Unit
            }
            try {
                val q = _state.value.queue
                if (shouldSnapshotSession(q.size)) {
                    val t = now()
                    val started = sessionStartAt ?: t
                    mindbeat.saveSession(
                        vibe = mindbeat.sessionVibe(),
                        seedIds = q.take(SESSION_SEED_CAP).map { it.id },
                        startedAt = started,
                        endedAt = t,
                    )
                }
                sessionStartAt = null
            } catch (t: Throwable) {
                rethrowCancellation(t)
                sessionStartAt = null
            }
        }
    }

    fun currentMiniDisplay(): MiniDisplay =
        com.tsf.music.core.audio.miniDisplay(_state.value.active, _state.value.optimistic)
}
