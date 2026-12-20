# Lane Audio Handoff

**Timestamp:** 2026-12-20T18:05:00Z
**Branch:** `lane/audio` · **Scope:** Wave 5 `:core:audio` (D1–D44 + coordination on A33)

## Last Completed
1. **Recovered the P0 WIP branch** `wip/lane-audio-50650800562` (issue #21) by cherry-picking its two in-lane commits onto current `lane/audio`: `5026046` (D1–D44 lock tests + DSP/wanted-row gap fixes) and `f0188b0` (handoff). Deleted the WIP branch after recovery. Root cause of the gate failure was NOT audio code: the WIP base (`379ca65`) predated the A25 flaky-test race fix in `dd97d5c`; the runner's full gate hit `YtVerdictTest > A25` in `:core:network`. On the recovered base the full gate is green. Closed #21 with commit evidence.
2. **D1–D44 lock tests: 44/44.** Four deterministic JUnit suites under `native/core/audio/src/test/kotlin/com/tsf/music/core/audio/` (recovered in `5026046`): `ControllerServiceTest` (D1–D11, D16–D19), `QueuePrewarmLibraryTest` (D12–D15, D29–D34), `AudioDspVisualizerTest` (D20–D28), `AudioTimersKaraokeTest` (D35–D44), plus `TestSupport.kt` fakes. Shipped TS/`:core:audio` behavior is the source of truth.
3. **Cancellation propagation (P1 #19), commit `ff94b8a`.** All 140 blanket `catch (Throwable)` sites in `:core:audio` now call `rethrowCancellation(t)` first (new `AudioCancellation.kt`). Coroutine cancellation propagates out of controller/service/timer suspend paths instead of degrading to `Unit`/`Result.failure`/fallback. Genuine engine/store failures still take the honest D-locked fallback (D4/D18/D29 preserved deliberately — replacing them would break the shipped-behavior locks). New `AudioCancellationTest` (4 named locks): propagation through `controller.playQueue` (engine.setQueue) and `SleepTimer.fire` (pause), plus regression guards that non-cancellation failures are still absorbed. Closed #19 with commit evidence.
4. **Behavioral gap fixes** (in `5026046`): `Dsp.kt` `GainLimiterCore.processPcm16` now normalizes signed 16-bit PCM, applies gain+limiter, tracks peak, writes little-endian; `PlaybackController.startRows` wanted-row guard refuses to fall through to a different song when the engine drops the tapped row.

## Verified status (this run)
- `:core:audio:testDebugUnitTest` = **49 tests, 0 failures** (4 `AudioCancellationTest`, 4 `AudioDefensiveParseG8Test`, 10 `AudioDspVisualizerTest`, 10 `AudioTimersKaraokeTest`, 15 `ControllerServiceTest`, 10 `QueuePrewarmLibraryTest`).
- Full `./gradlew testDebugUnitTest assembleDebug --no-daemon --stacktrace` = **EXIT 0**, BUILD SUCCESSFUL, debug APK assembled (this base, after A25 fix).
- `python3 .github/scripts/verify_invariants.py` = **561/561 pass, D:44/44**, Anti-Cheat PASS (0 stubs, 0 forbidden RNG).
- Adversarial diff audit: 0 unguarded `catch (Throwable)`, 0 `TODO`/`FIXME`/`NotImplementedError`/empty catches in added lines.

## Unresolved blockers
- **A33 (issue #5, open):** the hidden WebView PO-token host/minter lives in `:core:network` (`YtPoToken.kt`), `:app` (MainActivity/TsfApp WebView mount) and `:core:network` tests — all outside my allowed paths (`native/core/audio/`, `HANDOFF_LANE_AUDIO.md`). There is no audio-side hook; implementing it would require editing other lanes' files, which the boundary rules forbid. A33 remains the sole reverted ID (A:46/47). Commented on #5 routing it to the network/integration lane. NOT claimed as verified.
- No open `lane:contract-request` issues for audio.

## Exact Next Task
None within lane ownership — the assigned scope (D1–D44 lock tests + behavioral gaps + cancellation) is implemented and green. Awaiting runner boundary enforcement/publication. If the runner extends allowed paths to `:core:network`/`:app`, implement A33 per `INVARIANTS.md:58` (1×1 hidden WebView, exact 3-origin allowlist, multiple windows OFF, single-flight mint, 20s/12s timeouts, token ≥16, failure⇒null, poisoned VM full reload) with a fake-`PoWebViewHost` JUnit suite.
