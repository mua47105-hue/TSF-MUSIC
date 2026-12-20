# Handoff — lane/ui-core (Wave 6a UI Core)

- **UTC Timestamp:** 2026-12-20 17:45 UTC
- **Branch:** `lane/ui-core` (base/integration: `native-kotlin-compose`)
- **Scope:** `native/feature/core/**` and this handoff file only. No changes to `native/settings.gradle.kts`, `native/gradle/libs.versions.toml`, `WHATS_NOT_BUILT.md`, `.github/workflows/*`, `:core:model`, or any other lane's files.

## Last Completed

- **Prior Wave 6a baseline (`4eeb04d`)**: real PULSE brutalist Compose UI core (screens, components, palette engine, aura, player logic, 52 JUnit 5 lock tests); claimed/credited `F13–F20`, `F24`, `F25`, `F28`, `F29`.
- **WIP recovery (this run)**: cherry-picked `c5cf628` (`wip/lane-ui-core-50655112546`) in-lane files only — never rewrote verified work:
  - `Adaptive.kt` bridges measured Compose box constraints to Material3 `WindowSizeClass.calculateFromSize(DpSize)` with a deterministic 360×640 dp fallback for zero/negative/NaN/unbounded boxes, `isCompactWidth()` / `isWideLayout()` helpers, and constants (`NAV_RAIL_WIDTH_DP = 84`, `WIDE_PLAYER_MAX_WIDTH_DP = 720`, `WIDE_BOTTOM_OFFSET_DP = 18`).
  - `PulseApp.kt` measures the live window via `BoxWithConstraints` and switches compact bottom `PulseTabBar` vs wide `PulseNavRail` (stable `pulse-tab-bar` / `pulse-nav-rail` / `tab-*` tags); MiniPlayer offsets account for the rail. `PlayerScreen.kt` derives window-driven artwork size, caps wide content at 720 dp (`player-content`), stable `sheet-close` tag.
  - 21 new real Compose/Robolectric locks (JUnit 5 `AdaptiveSpecTest` 3; JUnit 4 Robolectric `PulseComposeAdaptiveTest` 6, `PulseComposeScreensTest` 12) against real `:core:model` types and deterministic `InMemoryPlayerController`. `build.gradle.kts` adds BOM-managed window-size-class/ui-test deps, JUnit 4 + vintage engine + Robolectric, `unitTests.isIncludeAndroidResources = true`.
- **P0 #20 root cause + resolution**: the gate failure was NOT a ui-core defect — the truncated stack was an unrelated flaky `:core:network` `YtVerdictTest > A25: parallel probes...` assertion at `YtVerdictTest.kt:420` (1 failed / 510). On the current `native-kotlin-compose` base (which includes the #16 network fix) that A25 test is green (11/11), and both full builds this run passed. No in-lane change was needed for #20 beyond recovery.
- **#15 (P1-bug, F15) fixed — `PaletteExtractor` cancellation**: `extract()` now catches `CancellationException` before the generic `Throwable` fallback, removes the in-flight entry, cancels the shared `CompletableDeferred` so waiters are released, and rethrows — so cancellation propagates and the LRU cache is never poisoned with a fallback. Added named lock `F15_extractPropagatesCancellationAndDoesNotCacheFallback` (cache empty after cancel; next uncancelled caller performs a real load and caches the real palette). Non-cancellation failures still resolve to the never-reject seeded fallback (existing `F15_extractorNeverRejects...` test preserved).
- **#18 (P2-gap, F13) fixed — no-survivor fallback parity**: `PaletteEngine.quantize` now mirrors `src/theme/dynamic.ts` exactly — ascending scan, first non-empty bucket becomes dominant, last non-empty becomes vibrant (never highest-frequency); returns `null` only when every bucket is empty. Updated `F13_luminanceFencesSkipBlackAndWhiteWithFirstLastBucketFallback` to assert black dominant (`#000000`, bucket `0x000`) / white vibrant (`#ffffff`, bucket `0xFFF`) for the 5-black+10-white fixture, plus the all-empty→null case.

## Tests / Build Status

- `cd native && ./gradlew :feature:core:testDebugUnitTest --no-daemon` → **BUILD SUCCESSFUL**; `:feature:core` = **74 tests, 0 failures / 0 errors / 0 skipped** (was 73 after WIP recovery, +1 new F15 cancellation lock).
- `cd native && ./gradlew testDebugUnitTest assembleDebug --no-daemon` → **BUILD SUCCESSFUL** twice (pre-fix recovery + post-fix final); debug APK assembled; `YtVerdictTest` A25 11/11 green.
- `python3 .github/scripts/verify_invariants.py` → exit 0, **PASS (0 stubs, 0 forbidden RNG)**; full JUnit telemetry **512 passed / 512 total** (`0 failed`, `0 skipped`, 95 XML reports); invariant telemetry **161 / 220** (`A:46/47` · `B:27/27` · `C:50/50` · `D:0/44` · `E:12/12` · `F:24/32` · `G:2/8`) with all 12 lane IDs credited.
- Adversarial audit: no `TODO`/`FIXME`/`NotImplementedError`/empty catches/`Random`/`AmbientBackdrop`/`FeatureCoreScaffold` in main sources; `HttpArtworkPixelSource.fetchBytes` is a non-suspend blocking helper (no coroutine cancellation can be raised inside it), so its `catch (Exception)` is not a swallowed cancellation.
- Changes committed locally on `lane/ui-core` (no push). Baseline commit `4eeb04d` and WIP commit `c5cf628` were not amended.

## Blockers

- None for `lane/ui-core`. No shared `:core:model` change was needed, so no `lane:contract-request` issue was opened. Integration wiring into `:app`/`:core:audio`/settings (outside allowed lane paths) is intentionally left to the integration worker.

## Exact Next Task

On the integration branch (`native-kotlin-compose`), wire `com.tsf.music.feature.core.PulseApp` + `PlayerController` to the real `:core:audio` `PlaybackController`/Media3 engine and `:core:designsystem` host shell in `:app`/`TsfContainer`, replacing `InMemoryPlayerController`/`DemoCatalog`, and add an `:app` Compose smoke lock for the wired shell. Leave `:feature:core` build/settings untouched unless a follow-up UI slice owns it. Remaining unclaimed F invariants are owned by other lanes; this lane's Wave 6a scope, adaptive layouts, real Compose/Robolectric locks, and the #15/#18 palette fixes are complete locally (no push).
