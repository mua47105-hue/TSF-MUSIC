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
import com.tsf.music.core.audio.focusPlaylistPicks
import com.tsf.music.core.mindbeat.lookupBakedFeatures
import com.tsf.music.core.model.Track
import com.tsf.music.core.network.NetworkRuntime
import com.tsf.music.feature.core.PlayerController
import com.tsf.music.feature.core.PlayerFocusPhase
import com.tsf.music.feature.core.PlayerUiState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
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
) : PlayerController {

    private val mutable = MutableStateFlow(PlayerUiState())
    override val state: StateFlow<PlayerUiState> = mutable

    private var latestAudio = audio.state.value
    private var latestProgress = audio.progressMs.value
    private var latestDuration = audio.durationMs.value
    private var sleepState = sleep.getSleepTimerState()
    private var focusState = focus.getFocusState()
    private var focusArmedWhilePlaying = false
    private val autoplayOverride = MutableStateFlow<Boolean?>(null)
    private val unsubscribers = mutableListOf<() -> Unit>()

    init {
        unsubscribers += sleep.subscribeSleepTimer { next ->
            sleepState = next
            publish()
        }
        unsubscribers += focus.subscribeFocus { next ->
            focusState = next
            if (next.phase == null) focusArmedWhilePlaying = false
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
            repeatOne = s.repeat == RepeatMode.TRACK,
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

    override fun toggleRepeatOne() {
        launchAudio("repeat") {
            val target = if (audio.state.value.repeat == RepeatMode.TRACK) RepeatMode.OFF else RepeatMode.TRACK
            var guard = 0
            while (audio.state.value.repeat != target && guard < 3) {
                audio.cycleRepeat()
                guard += 1
            }
        }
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

    override fun armFocus(minutes: Int) {
        val wasPlaying = audio.state.value.isPlaying
        focusArmedWhilePlaying = wasPlaying
        focus.armFocus(minutes, wasPlaying = wasPlaying)
        focusState = focus.getFocusState()
        // TS PlayerScreen.armFocusSession: queue the calm focus playlist first
        // (baked energy <= 0.45, 12 picks); the timer still arms if none match.
        val queue = audio.state.value.queue
        val picks = if (queue.isEmpty()) {
            emptyList()
        } else {
            focusPlaylistPicks(queue.map { track ->
                track to lookupBakedFeatures(track.title, track.artist)?.e
            })
        }
        if (picks.isNotEmpty() && picks.map { it.id } != queue.map { it.id }) {
            launchAudio("focus.playlist") { audio.playQueue(picks, 0, surface = "ai_playlist") }
        }
        publish()
    }

    override fun cancelFocus() {
        // Cancel restores the volume immediately and resumes playback only
        // when the player was playing at arm time (#41 / D36).
        val resumePlayback = focusArmedWhilePlaying
        focusArmedWhilePlaying = false
        launchAudio("focus.cancel") { focus.cancelFocus(resumePlayback = resumePlayback) }
    }

    override fun skipFocusPhase() {
        launchAudio("focus.skip") { focus.skipFocusPhase() }
    }

    override fun setPlaybackRate(rate: Double) {
        launchAudio("playbackRate") { this.rate.setPlaybackRate(rate) }
    }

    override fun setCrossfadeSeconds(seconds: Int) {
        launchAudio("crossfade") { crossfade.setSeconds(seconds) }
    }
}
