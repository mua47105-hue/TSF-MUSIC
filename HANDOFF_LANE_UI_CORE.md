# Handoff — lane/ui-core (Wave 6a UI Core)

- **UTC Timestamp:** 2026-12-20 22:03 UTC
- **Branch:** `lane/ui-core` (base/integration: `native-kotlin-compose`)
- **Scope:** `native/feature/core/**` and this handoff file only. No changes to `native/settings.gradle.kts`, `native/gradle/libs.versions.toml`, `WHATS_NOT_BUILT.md`, `.github/workflows/*`, `:core:model`, or any other lane's files.

## Last Completed

- **Prior Wave 6a baseline (`4eeb04d`)**: real PULSE brutalist Compose UI core (screens, components, palette engine, aura, player logic, 52 JUnit 5 lock tests); claimed/credited `F13–F20`, `F24`, `F25`, `F28`, `F29`.
- **WIP recovery**: cherry-picked `c5cf628` (`wip/lane-ui-core-50655112546`) in-lane files only — never rewrote verified work:
  - `Adaptive.kt` bridges measured Compose box constraints to Material3 `WindowSizeClass.calculateFromSize(DpSize)` with a deterministic 360×640 dp fallback for zero/negative/NaN/unbounded boxes, `isCompactWidth()` / `isWideLayout()` helpers, and constants (`NAV_RAIL_WIDTH_DP = 84`, `WIDE_PLAYER_MAX_WIDTH_DP = 720`, `WIDE_BOTTOM_OFFSET_DP = 18`).
  - `PulseApp.kt` measures the live window via `BoxWithConstraints` and switches compact bottom `PulseTabBar` vs wide `PulseNavRail` (stable `pulse-tab-bar` / `pulse-nav-rail` / `tab-*` tags); MiniPlayer offsets account for the rail. `PlayerScreen.kt` derives window-driven artwork size, caps wide content at 720 dp (`player-content`), stable `sheet-close` tag.
  - 21 real Compose/Robolectric locks (JUnit 5 `AdaptiveSpecTest` 3; JUnit 4 Robolectric `PulseComposeAdaptiveTest` 6, `PulseComposeScreensTest` 12) against real `:core:model` types and deterministic `InMemoryPlayerController`. `build.gradle.kts` adds BOM-managed window-size-class/ui-test deps, JUnit 4 + vintage engine + Robolectric, `unitTests.isIncludeAndroidResources = true`.
- **P0 #20 root cause + resolution**: unrelated flaky `:core:network` `YtVerdictTest > A25` assertion fixed on integration by `dd97d5c`; both full builds pass on the current base. No in-lane change needed.
- **#15 (P1-bug, F15) fixed — `PaletteExtractor` cancellation**: `extract()` catches `CancellationException` before the generic `Throwable` fallback, removes the in-flight entry, cancels the shared `CompletableDeferred` so waiters are released, and rethrows, so cancellation propagates and the LRU cache is never poisoned. Named lock `F15_extractPropagatesCancellationAndDoesNotCacheFallback`; non-cancellation failures still resolve to the never-reject seeded fallback.
- **#18 (P2-gap, F13) fixed — no-survivor fallback parity**: `PaletteEngine.quantize` mirrors `src/theme/dynamic.ts` — ascending scan, first non-empty bucket dominant, last non-empty vibrant, null only when every bucket is empty. Updated `F13_luminanceFencesSkipBlackAndWhiteWithFirstLastBucketFallback`.
- **F27 (Wave D · D1 parallax) implemented this run (`Parallax.kt` + wiring)**:
  - `ParallaxSpec` exact source literals: `FACTOR = 0.15`, `CAP_DP = 20.0`, `EDGE_SCROLL_DP = cap/factor`, `ITEM_VISIBLE_PERCENT_THRESHOLD = 15`, `parallaxMode(reduceMotion, dataSaver, visible) = visible && !reduceMotion && !dataSaver`, `parallaxOffset(scrollYDp) = clamp(scroll × 0.15, ±20)`.
  - `ParallaxScrollState` accumulates `LazyColumn` nested-scroll consumption synchronously on the UI thread (`consumed.y` negated to match RN `contentOffset.y`); `visibleParallaxKeys()` applies the 15% viewport overlap threshold; `ParallaxArtwork` renders an inner art oversized by `2×cap` clipped by the frame (`clipToBounds`, `graphicsLayer` translation) and falls back to plain `ArtworkTile` whenever any gate is closed or no scroll source is handed in.
  - Wiring limited to the two TS importers: Home shelves (`HomeScreen.kt`, including shelves/live `reduceMotion`/`dataSaver` flags threaded from `PulseApp`) and Library grid cells (`LibraryScreen.kt`); list rows and every other consumer remain plain. Viewability is per LazyColumn item; no coroutine frame loop, timer, or RNG.
  - Fixed `ArtworkTile` silently dropping its `modifier` parameter (`PulseComponents.kt`), so test tags/placement wrappers propagate; verified by the plain-fallback Compose locks without regressing existing tests.
  - 13 new named locks: `F27_LockTest` 7 (drift at rest/slope, ±20 cap, monotone, all gate combinations, literals + shared screen thresholds, mount isolation = only HomeScreen/LibraryScreen, no frame loops/driver source laws) and `ParallaxComposeTest` 6 (2×cap oversize/clip, cap clamp, live gate flips, downward-scroll tracker sign, Home shelf wiring/live gate, Library grid wiring/live gate).
- **Hardware back + focus timer lifecycle parity (`85c2349`)**:
  - Added `libs.activity.compose` to `:feature:core` (`build.gradle.kts`).
  - `PulseApp` installs a conditional `BackHandler`: closes the top overlay first (Player/Collection/Playlist/Premium), then returns any non-home tab to `PulseTab.HOME`, matching React Navigation's default back behavior.
  - `PlayerScreen` installs a conditional `BackHandler` for its three modal sheets: system back closes the topmost sheet (focus/sleep/queue, including sleep opened over queue) without leaving the player; the player overlay itself is popped by the shell handler.
  - Fixed focus timer root cause: the old `LaunchedEffect(focusEndAtMs)` only evaluated `end <= now` once when armed and never fired at expiry. The 1-second clock ticker now checks `now >= focusEnd` each tick, clears `focusEndAtMs`, and invokes `onCancelFocus()` exactly once. Added injectable `nowProvider: () -> Long = System::currentTimeMillis` test seam to `PlayerScreen`.
  - 3 new Robolectric/Compose locks in `BackNavigationTest`: `playerSheetsCloseTopmostFirstWithoutLeavingPlayer`, `pulseAppBackClosesPlayerOverlayThenReturnsToHomeTab`, `focusSheetTimerExpiresAndCancelsModeExactlyOnce`.

## Tests / Build Status

- `cd native && ./gradlew :feature:core:testDebugUnitTest --no-daemon` → **BUILD SUCCESSFUL**; `:feature:core` = **99 tests, 0 failures / 0 errors / 0 skipped** across 20 suites (was 96; +3 `BackNavigationTest` locks).
- `cd native && ./gradlew testDebugUnitTest assembleDebug --no-daemon` → **BUILD SUCCESSFUL in 50s** on the final run (341 tasks); debug APK assembled at `native/app/build/outputs/apk/debug/app-debug.apk`. The immediately preceding attempt failed only on the pre-existing flaky `:core:search:testDebugUnitTest` `SearchPerfTest > C49: S3 rank 60 cands p50 < 10 ms, p95 < 40 ms` (open lane:integration #36, outside allowed paths); `:feature:core:testDebugUnitTest` passed in both runs.
- `python3 .github/scripts/verify_invariants.py` → exit 0, **PASS (0 stubs, 0 forbidden RNG)**; JUnit telemetry **649 passed / 649 total** (`0 failed`, `0 skipped`, 114 XML reports); invariant telemetry **207 / 220** (`A:47/47` · `B:27/27` · `C:50/50` · `D:44/44` · `E:12/12` · `F:25/32` · `G:2/8`). F18 remains excluded by verifier-owned `REVERTED_IDS` pending #28.
- Adversarial audit: `git diff --check` clean; no new `TODO`/`FIXME`/`NotImplementedError`/empty catches/`Random`; no `:core:model` contract change; only allowed paths touched. Both `BackHandler`s are conditionally enabled; focus expiry fires once and the ticker is scoped to the composable.
- Changes committed locally on `lane/ui-core` (`85c2349`; no push). Prior commits were not amended.

## Blockers

- None for `lane:ui-core`. No open `lane:ui-core` issues and no shared `:core:model` change was needed, so no `lane:contract-request` issue was opened. The known #36 C49 perf flake is lane:integration-owned and outside allowed paths; F18 credit restoration remains verifier/integration-owned (`REVERTED_IDS` in `.github/scripts/verify_invariants.py` is outside allowed paths). The in-lane search seam (`PulseSearchBackend` + `SearchWiringBehaviorTest`) is present from `81df43f`.

## Exact Next Task

No remaining known in-lane Wave 6a implementation gaps: real PULSE Compose screens (Home/Search/Library/Player/Playlist/Collection/Premium), MiniPlayer, queue/sleep/focus sheets, 4096-bucket palette/aura, WindowSizeClass adaptive layouts, hardware-back/focus lifecycle, and Compose/Robolectric locks are in place and green (`:feature:core` 99 tests; full gate 649 tests). Remaining open items are integration-owned and outside allowed paths: `:app` wiring #34 (real catalog/playlists/downloads/bookmarks/palettes), #28 F18 end-to-end search + verifier credit restoration, #37 `:app` MediaSession/foreground service wiring, and #36 flaky search perf gate. Next `ui-core` run: re-run `cd native && ./gradlew testDebugUnitTest assembleDebug --no-daemon` (retry once if #36 C49 flakes) and `python3 .github/scripts/verify_invariants.py`; do not rewrite completed slices or edit out-of-lane files.
