package com.tsf.music

import com.tsf.music.core.audio.CrossfadeEngine
import com.tsf.music.core.audio.FocusMode
import com.tsf.music.core.audio.FocusPhase
import com.tsf.music.core.audio.PlaybackController as AudioPlaybackController
import com.tsf.music.core.audio.PlaybackLibraryStore
import com.tsf.music.core.audio.PlaybackRateController
import com.tsf.music.core.audio.RepeatMode
import com.tsf.music.core.audio.SleepTimer
import com.tsf.music.core.audio.SmartVolumeController
import com.tsf.music.core.mindbeat.Mindbeat
import com.tsf.music.core.model.Track
import com.tsf.music.core.network.NetworkRuntime
import com.tsf.music.feature.core.PlayerController
import com.tsf.music.feature.core.PlayerFocusPhase
import com.tsf.music.feature.core.PlayerRepeatMode
import com.tsf.music.feature.core.PlayerUiState
import com.tsf.music.feature.core.PlayerVibe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Wave 7 (#17) integration adapter: exposes the real `:core:audio`
 * [AudioPlaybackController] to `:feature:core`'s `PlayerController` contract.
 *
 * Every UI action is forwarded to the real audio controller (no in-memory
 * fake), and the UI state is projected from the controller's audio state,
 * progress/duration streams, sleep timer, smart volume, rate and crossfade
 * controllers. Suspend audio calls run on the app integration scope; genuine
 * failures are reported through [NetworkRuntime.bestEffortFailure] while
 * coroutine cancellation always propagates.
 */
class TsfPlayerController(
    private val audio: AudioPlaybackController,
    private val sleep: SleepTimer,
    private val focus: FocusMode,
    private val smartVolume: SmartVolumeController,
    private val crossfade: CrossfadeEngine,
    private val rate: PlaybackRateController,
    private val library: PlaybackLibraryStore,
    private val scope: CoroutineScope,
    private val mindbeat: Mindbeat? = null,
    private val vibeActions: TsfVibeActions? = mindbeat?.let { TsfMindbeatVibeActions(it) },
) : PlayerController {

    private val mutable = MutableStateFlow(PlayerUiState())
    override val state: StateFlow<PlayerUiState> = mutable

    private var latestAudio = audio.state.value
    private var latestProgress = audio.progressMs.value
    private var latestDuration = audio.durationMs.value
    private var sleepState = sleep.getSleepTimerState()
    private var focusState = focus.getFocusState()
    private var surpriseBusy = false
    private var surpriseNotice: String? = null
    private var surpriseNoticeSeq = 0L
    private val autoplayOverride = MutableStateFlow<Boolean?>(null)
    private val unsubscribers = mutableListOf<() -> Unit>()
    private val focusArmLock = Any()
    private var focusArmJob: Job? = null
    private var focusArmGeneration = 0L

    init {
        unsubscribers += sleep.subscribeSleepTimer { next ->
            sleepState = next
            publish()
        }
        unsubscribers += focus.subscribeFocus { next ->
            focusState = next
            publish()
        }
        unsubscribers += smartVolume.subscribe { publish() }
        unsubscribers += rate.subscribe { publish() }
        scope.launch {
            combine(audio.state, audio.progressMs, audio.durationMs) { s, p, d -> Triple(s, p, d) }
                .collect { (s, p, d) ->
                    latestAudio = s
                    latestProgress = p
                    latestDuration = d
                    publish()
                }
        }
        scope.launch {
            autoplayOverride.collect { publish() }
        }
    }

    private fun publish() {
        val s = latestAudio
        mutable.value = PlayerUiState(
            queue = s.queue,
            active = s.active,
            optimistic = s.optimistic,
            isPlaying = s.isPlaying,
            loading = s.loading,
            positionMs = latestProgress,
            durationMs = latestDuration,
            shuffle = s.shuffle,
            repeatMode = when (s.repeat) {
                RepeatMode.OFF -> PlayerRepeatMode.OFF
                RepeatMode.QUEUE -> PlayerRepeatMode.QUEUE
                RepeatMode.TRACK -> PlayerRepeatMode.TRACK
            },
            smartShuffle = s.smartShuffle,
            autoplay = autoplayOverride.value ?: s.autoplay,
            smartVolume = smartVolume.isActive,
            favorites = s.favorites,
            sleepMinutes = sleepState.minutes?.toInt(),
            sleepEndAtMs = sleepState.endAt,
            focusPhase = when (focusState.phase) {
                FocusPhase.FOCUS -> PlayerFocusPhase.FOCUS
                FocusPhase.BREAK -> PlayerFocusPhase.BREAK
                null -> null
            },
            focusMinutes = focusState.minutes,
            focusEndAtMs = focusState.endAt,
            focusFading = focusState.fading,
            playbackRate = rate.currentRate,
            crossfadeSeconds = crossfade.seconds,
            surpriseBusy = surpriseBusy,
            surpriseNotice = surpriseNotice,
            surpriseNoticeSeq = surpriseNoticeSeq,
        )
    }

    private fun launchAudio(stage: String, block: suspend () -> Unit) {
        scope.launch {
            try {
                block()
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                NetworkRuntime.bestEffortFailure("app.player.$stage", t)
            }
        }
    }

    override fun playQueue(tracks: List<Track>, startIndex: Int) {
        if (tracks.isEmpty()) return
        launchAudio("playQueue") { audio.playQueue(tracks, startIndex.coerceIn(0, tracks.lastIndex)) }
    }

    /** Host-seam variant used by Stats/Wire/Genre to report the real resolved row count. */
    suspend fun playQueueResolved(tracks: List<Track>, startIndex: Int): Int {
        if (tracks.isEmpty()) return 0
        return audio.playQueue(tracks, startIndex.coerceIn(0, tracks.lastIndex))
    }

    override fun togglePlay() {
        launchAudio("togglePlay") { audio.togglePlay() }
    }

    override fun next() {
        launchAudio("next") { audio.next() }
    }

    override fun prev() {
        launchAudio("prev") { audio.prev() }
    }

    override fun seekTo(positionMs: Long) {
        launchAudio("seek") { audio.seek(positionMs) }
    }

    override fun toggleLike(track: Track) {
        launchAudio("toggleLike") { audio.toggleLike(track) }
    }

    override fun toggleShuffle() {
        launchAudio("shuffle") { audio.setShuffle(!audio.state.value.shuffle) }
    }

    override fun cycleRepeat() {
        launchAudio("repeat") { audio.cycleRepeat() }
    }

    override fun removeFromQueue(trackId: String) {
        launchAudio("removeFromQueue") { audio.removeFromQueue(trackId) }
    }

    override fun setSmartShuffle(enabled: Boolean) {
        launchAudio("smartShuffle") { audio.setSmartShuffle(enabled) }
    }

    override fun setAutoplay(enabled: Boolean) {
        autoplayOverride.value = enabled
        launchAudio("autoplay") { library.setAutoplay(enabled) }
    }

    override fun setSmartVolume(enabled: Boolean) {
        launchAudio("smartVolume") { smartVolume.setActive(enabled) }
    }

    override fun armSleepTimer(minutes: Int?) {
        if (minutes == null || minutes <= 0) {
            sleep.cancelSleepTimer()
        } else {
            sleep.armSleepTimer(minutes.toDouble())
        }
        sleepState = sleep.getSleepTimerState()
        publish()
    }

    private fun cancelPendingFocusArm() {
        synchronized(focusArmLock) {
            focusArmGeneration += 1
            focusArmJob?.cancel()
            focusArmJob = null
        }
    }

    private fun ensureFocusArmCurrent(generation: Long) {
        if (!synchronized(focusArmLock) { focusArmGeneration == generation }) {
            throw CancellationException("focus arm superseded")
        }
    }

    override fun armFocus(minutes: Int) {
        // TS PlayerScreen.armFocusSession (armingFocus ref): a second tap
        // while picks resolve must never double-queue.
        val active = audio.state.value.active
        val wasPlaying = audio.state.value.isPlaying
        synchronized(focusArmLock) {
            if (focusArmJob?.isActive == true) return
            val generation = ++focusArmGeneration
            val job = scope.launch {
                try {
                    // TS queues Mindbeat.focusPicks(active) (baked energy
                    // <= 0.45, 12 picks, affinity pool + catalog fallback)
                    // and plays them BEFORE arming the timer; failures still
                    // arm (honest, not blocking), cancellation does not.
                    val picks = try {
                        mindbeat?.focusPicks(active).orEmpty()
                    } catch (c: CancellationException) {
                        throw c
                    } catch (t: Throwable) {
                        NetworkRuntime.bestEffortFailure("app.player.focus.picks", t)
                        emptyList()
                    }
                    ensureActive()
                    ensureFocusArmCurrent(generation)
                    if (picks.isNotEmpty()) {
                        try {
                            audio.playQueue(picks, 0, surface = "ai_playlist")
                        } catch (c: CancellationException) {
                            throw c
                        } catch (t: Throwable) {
                            NetworkRuntime.bestEffortFailure("app.player.focus.queue", t)
                        }
                    }
                    ensureActive()
                    ensureFocusArmCurrent(generation)
                    focus.armFocus(minutes, wasPlaying = wasPlaying)
                    focusState = focus.getFocusState()
                    publish()
                } catch (c: CancellationException) {
                    throw c
                } catch (t: Throwable) {
                    NetworkRuntime.bestEffortFailure("app.player.focus.arm", t)
                } finally {
                    synchronized(focusArmLock) {
                        if (focusArmGeneration == generation) focusArmJob = null
                    }
                }
            }
            focusArmJob = job
        }
    }

    override fun cancelFocus() {
        // Cancelling/skipping while focus picks are still resolving must
        // never start the focus playlist or arm the timer afterward
        // (TS arms only after queueing; a cancel before that is final).
        cancelPendingFocusArm()
        // TS PlayerScreen cancelFocus(isPlaying): resume only when the player
        // is currently playing at cancel time; arm-time state is never used.
        val resumePlayback = audio.state.value.isPlaying
        launchAudio("focus.cancel") { focus.cancelFocus(resumePlayback = resumePlayback) }
    }

    override fun skipFocusPhase() {
        cancelPendingFocusArm()
        launchAudio("focus.skip") { focus.skipFocusPhase() }
    }

    override fun setPlaybackRate(rate: Double) {
        launchAudio("playbackRate") { this.rate.setPlaybackRate(rate) }
    }

    override fun setCrossfadeSeconds(seconds: Int) {
        launchAudio("crossfade") { crossfade.setSeconds(seconds) }
    }

    // ── #34 — real queue intelligence over the MINDBEAT facade ─────────

    /**
     * Vibe shift: resolve fresh picks around the live seed through the real
     * facade and insert them after the active row (`queueVibeShift`).
     */
    override fun vibeShiftQueue() {
        val actions = vibeActions ?: return
        launchAudio("vibeShift") {
            val s = audio.state.value
            val picks = actions.vibeShift(s.active, s.queue.map { it.id }.toSet())
            if (picks.isNotEmpty()) {
                audio.queueVibeShift(picks)
            }
        }
    }

    /** Vibe sort: re-order the upcoming rows by proxy-feature energy. */
    override fun optimizeQueueByVibe() {
        launchAudio("vibeSort") { audio.optimizeQueueByVibe() }
    }

    private fun emitSurpriseNotice(message: String) {
        surpriseNotice = message
        surpriseNoticeSeq += 1
        publish()
    }

    /**
     * #120 Surprise me: one exploration pick outside the top genres, queued
     * next and jumped to immediately. Mirrors TS `surpriseBusy` latch and the
     * exact null/error toast copy instead of silently doing nothing.
     */
    override fun surpriseMe() {
        if (surpriseBusy) return
        val actions = vibeActions
        if (actions == null) {
            emitSurpriseNotice("THE SURPRISE GOT AWAY — TRY AGAIN")
            return
        }
        surpriseBusy = true
        publish()
        scope.launch {
            try {
                val s = audio.state.value
                val pick = actions.surprisePick(s.queue.map { it.id })
                if (pick == null) {
                    emitSurpriseNotice("NO SURPRISE FOUND — PLAY MORE MUSIC FIRST")
                } else if (!audio.playNext(pick)) {
                    emitSurpriseNotice("THE SURPRISE GOT AWAY — TRY AGAIN")
                } else {
                    audio.next()
                    emitSurpriseNotice("Playing a surprise pick — see if it sticks")
                }
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                NetworkRuntime.bestEffortFailure("app.player.surprise", t)
                emitSurpriseNotice("THE SURPRISE GOT AWAY — TRY AGAIN")
            } finally {
                surpriseBusy = false
                publish()
            }
        }
    }

    /** Real tier 0..3 proxy-feature energy for the player meter. */
    override fun energyFor(track: Track): Double? = vibeActions?.energyFor(track)

    /** #107 — live MINDBEAT session readout for the player vibe strip. */
    override fun sessionReadout(): PlayerVibe {
        val readout = mindbeat?.sessionReadout() ?: return PlayerVibe()
        return PlayerVibe(
            vibe = readout.vibe,
            energy = readout.energy,
            listens = readout.listens,
        )
    }
}
