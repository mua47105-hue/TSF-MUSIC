# Handoff — lane/ui-core (Wave 6a UI Core)

- **UTC Timestamp:** 2026-12-20 17:08 UTC
- **Branch:** `lane/ui-core` (base/integration: `native-kotlin-compose`)
- **Scope:** `native/feature/core/**` and this handoff file only. No changes to `native/settings.gradle.kts`, `native/gradle/libs.versions.toml`, `WHATS_NOT_BUILT.md`, `.github/workflows/*`, `:core:model`, or any other lane's files.

## Last Completed

Replaced the Part A `FeatureCoreScaffold` placeholder (deleted `FeatureCoreScaffold.kt` and `FeatureCoreScaffoldTest.kt`; not restored) with the real PULSE brutalist Compose UI core for Wave 6a under `native/feature/core/src/main/kotlin/com/tsf/music/feature/core/`:

- **Palette engine & art direction** (`PaletteEngine.kt`): 4096-bucket 4-bit-per-channel quantization with alpha `<128` skip, luminance fences, dominant/vibrant scoring, frequency fallback, FNV-1a curated fallback pairs, HSL gray-steel-blue art direction + player boost, LRU-64 cache with recency refresh, in-flight dedupe, never-reject extraction, fallback-first/cancel-guarded load state, exact collection/playlist wash and player wash stops.
- **Aura** (`Aura.kt`): energy-mapped 5200ms→2100ms pulse, 0.14–0.34 glow opacity, reduce-motion frozen opacities, data-saver 2× calm period, exactly 3 palette-derived gradient layers, opacity-only phase-offset animation, frozen visualizer branch before infinite transition creation.
- **Player contract & logic** (`PlayerContract.kt`, `PlayerLogic.kt`): `PlayerUiState`/`PlayerController` UI contract plus `InMemoryPlayerController`, exact progress ratio/snap/bookmark IDs/time labels/note sanitization, gesture classification, release resolution, queue/vibe/focus/sleep/player/mini specs; `PlayerScreen` with artwork wash, aura, double-tap like, striped progress/bookmarks, controls, vibe strip, lyrics, memories, CAST/SHARE/SAVE/FOCUS foot, focus layout, queue/sleep/focus sheets.
- **Screens & shared components**: `HomeScreen.kt` (masthead/ticker/Now Sound/daypart hero/numbered tiles/AI shelf/endless feed states, skeletons), `SearchScreen.kt` (debounced uncontrolled field, typeahead, KEYWORD/VIBE, source toggle, 18-category grid, suggestions/did-you-mean, results/top card, empty state), `LibraryScreen.kt` (chips, RECENT/A-Z, list/grid, crates/playlists/artists/albums/downloads crates, modals, honest empties), `CollectionScreen.kt` and `PlaylistScreen.kt` (wash hero, meta/like-all/download-crate, timeline/genre chips, playlist pin persist-before-toast, per-row remove, honest empty), `PremiumScreen.kt` (honest free copy, 5 acid-check rows, ink CTA), `PulseComponents.kt` (`MiniPlayer`, `ScreenSkeleton`, `ShelfSkeleton`, shared tags), and `PulseApp.kt` (`InMemoryPlayerController` demo wiring, MiniPlayer, overlays/sheets/toasts).
- **Named lock tests** (52 tests, all named with their invariant ID): `PaletteLockTest.kt` (F13 4, F14 3, F15 4), `AuraLockTest.kt` (F16 5), `PlayerLogicLockTest.kt` (F24 8, F25 3), `ScreenLogicLockTest.kt` (F17 3, F18 4, F19 6, F20 6, F28 2, F29 3), with shared `TestFixtures.kt`.
- **Claimed/credited invariants:** `F13`, `F14`, `F15`, `F16`, `F17`, `F18`, `F19`, `F20`, `F24`, `F25`, `F28`, `F29` — each backed by passing named JUnit 5 tests and credited by `verify_invariants.py` from real XML.

## Tests / Build Status

- `cd native && ./gradlew :feature:core:testDebugUnitTest --no-daemon` → all 52 `:feature:core` tests passing (12 XML suites, 0 failures/errors/skips).
- `cd native && ./gradlew testDebugUnitTest assembleDebug --no-daemon` → **BUILD SUCCESSFUL** (301 tasks; debug APK assembled; full JUnit suite **436 passed / 436 total**, 0 failed, 0 skipped, 84 XML reports).
- `python3 .github/scripts/verify_invariants.py` → exit 0, **PASS (0 stubs, 0 forbidden RNG)**; telemetry **155 / 220** (`A:46/47` · `B:27/27` · `C:50/50` · `D:0/44` · `E:12/12` · `F:19/32` · `G:1/8`), with all 12 lane IDs credited.
- Anti-cheat audit: no `TODO(`, `TODO:`, `FIXME`, `NotImplementedError`, empty catches, `Random`, `AmbientBackdrop`, or `FeatureCoreScaffold` in main sources.

## Blockers

- None for `lane/ui-core`. No shared `:core:model` change was needed, so no `lane:contract-request` issue was opened. Integration wiring into `:app`/`:core:audio`/settings (outside allowed lane paths) is intentionally left to the integration worker.

## Exact Next Task

On the integration branch (`native-kotlin-compose`), wire `com.tsf.music.feature.core.PulseApp` + `PlayerController` to the real `:core:audio` `PlaybackController`/Media3 engine and `:core:designsystem` host shell in `:app`/`TsfContainer`, replacing `InMemoryPlayerController`/`DemoCatalog`; leave `:feature:core` build/settings untouched unless a follow-up UI slice owns it. Next UI-contract gaps (if assigned) are the remaining unclaimed F invariants owned by other lanes; this lane's target set `F13–F20`, `F24`, `F25`, `F28`, `F29` is complete and committed locally (no push).
