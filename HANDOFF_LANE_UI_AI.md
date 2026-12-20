# HANDOFF — lane/ui-ai (Wave 6b)

- **UTC timestamp:** 2026-12-20 17:03 UTC
- **Branch:** `lane/ui-ai`
- **Allowed paths touched:** `native/feature/ai/`, `HANDOFF_LANE_UI_AI.md` only.
- **No shared contracts changed.** `:core:model`, `:core:designsystem`, Gradle catalogs, settings, `WHATS_NOT_BUILT.md`, and workflows were not edited.

## Last Completed

Replaced the Part A `FeatureAiScaffold` anchor with real PULSE brutalist Compose screens and lock tests for `:feature:ai`.

### Shipped code (`native/feature/ai/src/main/kotlin/com/tsf/music/feature/ai/`)

- `AiModels.kt` — state-hoisted UI models and pure specs:
  - `WireSpec` (5 exact pipeline stages + `PHASE_TO_STAGE`, hero/kicker copy, idea chips, concert/mood-journey copy, journey success messages, Your Sound audit strings, `fmtMinutes`).
  - `StatsSpec` (audit/formatting, `RewindUiState` tri-state, exact 5-card `rewindCards`, `rewindShareText`, radar key/share text, 24-bar clock with late-night flag, streak line).
  - `TasteSpec` + `TasteExport` (blend copy, 7-code reason vocabulary, daypart keys, aggregate-only deterministic JSON export).
  - `PremiumSpec` (honest copy, 5 features, CTA/toast, fine print, SEE YOUR SOUND).
  - `AiSpec` (thin AI deep-link constants) and adaptive layout math (`windowWidthClass`, `adaptiveColumns`, `adaptiveFeatureColumns`, `chunkRows`).
- `TasteDna.kt` — pure port of `src/ai/tasteDna.ts`: closed aggregate payload, UTF-8 standard base64url, `buildTasteDna`, encode/decode JSON, tolerant decode with honest null on corrupt/wrong-version, bounded lists (20 artists / 8 genres), deterministic key-order-invariant `computeBlend`, symmetric share/blend floor, exact status messages.
- `GenreMap.kt` — pure port of `src/ai/genreExplorer.ts`: 26 energy priors, exact `mulberry32`, deterministic seeded layout (space 1000, seed 1994), wall clamp + relaxation clearance, affine `mapToScreen`, `clampPan`, `isTap`, `hitTestGenreBubble`, art probe cache contract (including negative cache), viewport/opacity helpers.
- `AiComponents.kt` — PULSE paper surface, 38dp brutal back square, section labels, zero-radius text field/button/card, artwork slot, rule/spacers using `:core:designsystem` primitives.
- `MindbeatWireScreen.kt` — hero + `PulseDot` + ON DEVICE kicker, vibe input, 5 idea chips, 5-stage ink pipeline (acid active, orange index, done check), dispatch card (76dp artwork, 19sp display name, GENERATED ON DEVICE, SHUFFLE/SAVE, track rows), concert import card with ±500ms drift disclosure, canned mood journeys with kill switch checked at press, Your Sound audit box.
- `AiScreen.kt` — thin F9 deep-link wrapper delegating to `MindbeatWireScreen` with back header (single body, no duplicate generator).
- `TasteScreen.kt` — Taste DNA blend card (share/paste/create with honest toasts), belief glance with ε bar, artist weight bars + boost/mute + MUTED tags, genre/language pills, adaptive 5-card daypart matrix, 7 reason-code lines via `ReasonLines`, kill switch, JSON export callback, data saver, reset confirm flow.
- `StatsScreen.kt` — tri-state Monthly Rewind (unavailable ≠ empty ≠ summary), horizontal 5-card rewind share, 30-day/30-second audit box + streak/skip/sessions line, six-axis Canvas taste radar with deterministic share + honest cold/unavailable captions, session memory resume callbacks, Time Machine + decade radio trigger, Taste DNA entry, top artists with trophy #1, 24-bar listening clock (h≥22 || h<5 orange, labels every 6h), top songs.
- `GenreExplorerScreen.kt` — 340dp seeded bubble map with 2px ink circles, size from radius, energy opacity, pan/zoom gesture clamping via ported helpers, clickable `genre-<name>` bubbles, loading marker, honest hint/foot copy.
- `PremiumScreen.kt` — display masthead, honest free copy, 5 acid-check feature rows, ink CTA confirming free unlock, fine print, SEE YOUR SOUND entry.
- Deleted `FeatureAiScaffold.kt` and `FeatureAiScaffoldTest.kt`.
- `native/feature/ai/build.gradle.kts`: added `kotlinx.serialization.json`, Compose test artifacts (`ui-test-junit4`, `ui-test-manifest`), Robolectric/JUnit4/vintage, and `unitTests.isIncludeAndroidResources = true`.

### Tests added (`native/feature/ai/src/test/kotlin/com/tsf/music/feature/ai/`)

41 tests, all passing:
- `TasteDnaTest.kt` (11) — F22: exact base64url vectors, Hindi round-trip, closed keys, bounds, corrupt/wrong-version null, tolerant decode, deterministic/tie-rule blend, symmetric floor actions, JSON export.
- `GenreMapTest.kt` (10) — F26: determinism, seed sensitivity, subset/neutral prior, walls/clearance, literal radii, mulberry32 sequence, affine transform, tap/hit-test/clamp, negative art cache, literal constants.
- `ScreenSpecsTest.kt` (13) — F9/F12/F21/F22/F23/F26/F28 literals and pure specs, plus F12 `browseColumnsFor` 720dp boundary and WindowSizeClass adaptive columns.
- `AiScreensRobolectricTest.kt` (7, Robolectric + Compose UI, JUnit4 vintage) — drives real composables: Premium copy/CTA/stats entry, Wire pipeline/kill-switch-at-press/idea chip/empty prompt, Taste blend/share/bad-code/boost/mute/export, Stats rewind/radar/clock/streak/share/top-track/DNA entry and tri-state rewind, GenreExplorer bubbles, AI deep-link back.

### Invariants claimed (only with named passing tests)

- **F9** — `AiScreen` is a thin deep-link to the single `MindbeatWireScreen` surface with back chrome.
- **F12** — `browseColumnsFor` exact 720 boundary and Material3 width-class adaptive columns (`<600` compact / `<840` medium / else expanded).
- **F21** — Rewind tri-state, share capture callback, 30-day/30-second audit box, streak/skip/sessions line, taste radar key/share/cold-unavailable captions, session resume callback, time-machine/decade trigger, top artists + trophy #1, 24-bar clock, top songs.
- **F22** — DNA blend card with honest statuses, belief glance, artist bars/boost/mute/MUTED, genre/language pills, 5-card daypart matrix, 7-code reason vocabulary, kill switch, JSON export UI/callback, data saver, reset flow.
- **F23** — hero + pulse dot + kicker, vibe input + 5 idea chips, exact 5-stage pipeline, dispatch card (76dp artwork, 19sp display name, SHUFFLE/SAVE), concert import card + drift disclosure, mood journeys with kill-switch checked at press, Your Sound audit box.
- **F26** — seeded 1994 map, 26 priors, pan/zoom clamping, radius/opacity/border rendering, clickable bubbles, tap classification + hit-test pure port, one-per-run art probe cache incl. misses.
- **F28** — exact honest copy, 5 acid-check rows, ink CTA + exact toast, fine print, SEE YOUR SOUND.

### Honest sub-behavior gaps / host integration notes

- **F9:** navigation-stack lazy module wiring lives in the host app; this module provides the single delegated body + back.
- **F12:** `playerArtSize(w,h)`, live resize/remount plumbing, and Player layout belong to `:feature:core`; this lane owns the width-class/column math and `browseColumnsFor` boundary lock.
- **F21:** Rewind share sheet, session resume resolution/toasts, decade-radio resolution/brain-off toasts, and live artist photos are host callbacks (artwork slots are honest placeholders; no image loader bundled in `:feature:ai`). Legacy "never emptier than before" fallback is not implemented in this lane.
- **F22:** reset invokes `onReset` (host must set `onboardingDone=false`); JSON export returns the JSON string to `onExportJson` for the host file/share writer. Pills are single-row, not wrapping.
- **F23:** concert code decode/scheduled starts and mood-journey resolution/queued-count toasts are host-side callbacks; the screen checks the kill switch fresh at press and exposes exact copy/messages.
- **F26:** the UI uses clickable Compose bubbles (better semantics) while the exact `isTap`/`hitTestGenreBubble` classifier is ported and unit-locked; artwork probing is a host-supplied cache contract, and clean-search + resolved-count toast are host-side.
- **F28:** complete for this surface.

## Build / Test Status

- `cd native && ./gradlew testDebugUnitTest assembleDebug --no-daemon` — **BUILD SUCCESSFUL** (313 tasks, 1m 36s).
- Full JUnit suite: **425 passed / 425 total, 0 failed, 0 skipped** across 76 XML reports.
- `:feature:ai:testDebugUnitTest`: **41 passed / 41 total, 0 failed, 0 skipped**.
- `python3 .github/scripts/verify_invariants.py` — **PASS**: 149/220 verified, F slice 13/32 (includes this lane's F9, F12, F21, F22, F23, F26, F28), anti-cheat gate PASS (0 stubs, 0 forbidden RNG).

## Blockers

- None.

## Exact Next Task

- Orchestrator: review `lane/ui-ai` diff against allowed paths, merge into `native-kotlin-compose`, then wire host navigation/callbacks (`onResumeSession`, `onMoodJourney`, `onJoinConcert`, `onExportJson`, `onReset`, `onPlayGenre`, `onDecadeRadio`) in the integration lane. Optional follow-ups: wrapping pill layout for long genre/language lists, host artwork loader for top artists/genre bubbles, and legacy Stats maturity fallback if required by integration.
