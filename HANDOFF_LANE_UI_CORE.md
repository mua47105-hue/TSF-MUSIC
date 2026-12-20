# Handoff — lane/ui-core (Wave 6a UI Core)

- **UTC Timestamp:** 2026-12-20 17:32 UTC
- **Branch:** `lane/ui-core` (base/integration: `native-kotlin-compose`)
- **Scope:** `native/feature/core/**` and this handoff file only. No changes to `native/settings.gradle.kts`, `native/gradle/libs.versions.toml`, `WHATS_NOT_BUILT.md`, `.github/workflows/*`, `:core:model`, or any other lane's files.

## Last Completed

- **Prior Wave 6a baseline (`4eeb04d`)**: real PULSE brutalist Compose UI core (screens, components, palette engine, aura, player logic, 52 JUnit 5 lock tests); claimed/credited `F13–F20`, `F24`, `F25`, `F28`, `F29`.
- **Adaptive WindowSizeClass layouts**:
  - `Adaptive.kt` bridges measured Compose box constraints to the official Material3 `WindowSizeClass.calculateFromSize(DpSize)`, with a deterministic 360×640 dp fallback for zero, negative, NaN/unbounded boxes, `isCompactWidth()` / `isWideLayout()` width-class helpers, and layout constants (`NAV_RAIL_WIDTH_DP = 84`, `WIDE_PLAYER_MAX_WIDTH_DP = 720`, `WIDE_BOTTOM_OFFSET_DP = 18`).
  - `PulseApp.kt` measures the live window with `BoxWithConstraints` and switches between the compact bottom `PulseTabBar` (`pulse-tab-bar`) and a wide `PulseNavRail` (`pulse-nav-rail`, preserving `tab-home` / `tab-search` / `tab-library` tags). MiniPlayer offsets account for the rail and wide bottom spacing; navigation and overlays survive resize without letterboxing.
  - `PlayerScreen.kt` measures the live window, derives artwork edge from `Windowing.playerArtSize(maxWidth, maxHeight)` and focus artwork from `PlayerSpec.focusArtSize(artEdge)`, preserves exact window-driven art size even inside the 24 dp content padding via `requiredSize`, and caps wide player content at 720 dp (`player-content`). Queue/focus sheet close control has a stable `sheet-close` tag.
- **Real Compose/Robolectric screen locks** (21 new tests, all against real `:core:model` types and deterministic `InMemoryPlayerController`):
  - `AdaptiveSpecTest.kt` (3 JUnit 5 tests): compact/medium/expanded width classification, degenerate-size fallback, wide-layout boundary and constants.
  - `PulseComposeAdaptiveTest.kt` (6 JUnit 4 Robolectric tests, fixed containers): compact bottom bar vs wide nav rail, live compact→wide resize remeasure, tab switching, collection overlay return, wide player 720 dp cap + scaled artwork, compact player full-width + window artwork.
  - `PulseComposeScreensTest.kt` (12 JUnit 4 Robolectric tests, fixed containers): Home feed/avatar/endless edition/loading skeleton; Search input/clear/source toggle/results/zero-state actions; Library chips/hero/banner/genre map/crates/downloads empty; Collection back/like-all/download-crate; Playlist back/pin persist/remove; Premium back/CTA/audit; MiniPlayer open/like/toggle/next; Player compact artwork, queue sheet, smart volume, focus arm/cancel and playback controls. `reduceMotion = true` is passed to silence infinite Aura animations.
  - `build.gradle.kts` adds BOM-managed `material3-window-size-class`, `ui-test-junit4`, `ui-test-manifest`, JUnit 4 + vintage engine and Robolectric, with `unitTests.isIncludeAndroidResources = true` for real Android resources/manifest.
- **Named lock tests / invariants:** baseline 52 JUnit 5 lock tests remain untouched and passing. New Compose tests deliberately do not claim new canonical invariant IDs (F12 remains credited by `:core:designsystem` `WindowingTest`); no new F IDs are claimed here.

## Tests / Build Status

- `cd native && ./gradlew testDebugUnitTest assembleDebug --no-daemon --stacktrace` → **BUILD SUCCESSFUL** (313 actionable tasks; debug APK assembled). `:feature:core` = **73 tests across 15 XML suites, 0 failures / 0 errors / 0 skipped**.
- `python3 .github/scripts/verify_invariants.py` → exit 0, **PASS (0 stubs, 0 forbidden RNG)**; full JUnit telemetry **457 passed / 457 total** (`0 failed`, `0 skipped` across 87 XML reports, deduped across `test`/`testDebugUnitTest`); invariant telemetry **155 / 220** (`A:46/47` · `B:27/27` · `C:50/50` · `D:0/44` · `E:12/12` · `F:19/32` · `G:1/8`) with all 12 baseline lane IDs still credited.
- Anti-cheat audit of changed scope: no `TODO`, `FIXME`, `NotImplementedError`, empty catches, `Random`, `AmbientBackdrop`, or `FeatureCoreScaffold` in main sources.
- Changes committed locally on `lane/ui-core` (no push). Baseline commit `4eeb04d` was not amended.

## Blockers

- None for `lane/ui-core`. No shared `:core:model` change was needed, so no `lane:contract-request` issue was opened. Integration wiring into `:app`/`:core:audio`/settings (outside allowed lane paths) is intentionally left to the integration worker.

## Exact Next Task

On the integration branch (`native-kotlin-compose`), wire `com.tsf.music.feature.core.PulseApp` + `PlayerController` to the real `:core:audio` `PlaybackController`/Media3 engine and `:core:designsystem` host shell in `:app`/`TsfContainer`, replacing `InMemoryPlayerController`/`DemoCatalog`, and add an `:app` Compose smoke lock for the wired shell. Leave `:feature:core` build/settings untouched unless a follow-up UI slice owns it. Remaining unclaimed F invariants are owned by other lanes; this lane's Wave 6a scope, adaptive layouts, and real Compose/Robolectric locks are complete locally (no push).
