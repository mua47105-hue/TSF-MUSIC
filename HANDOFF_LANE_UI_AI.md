# HANDOFF — lane/ui-ai (Wave 6b)

- **UTC timestamp:** 2026-12-20 22:08 UTC
- **Branch:** `lane/ui-ai`
- **Allowed paths touched:** `native/feature/ai/`, `HANDOFF_LANE_UI_AI.md` only.
- **No shared contracts changed.** `:core:model`, `:core:designsystem`, Gradle catalogs, settings, `WHATS_NOT_BUILT.md`, and workflows were not edited.

## Last Completed

Completed the Wave 6b PULSE brutalist Compose surfaces in `:feature:ai`, then closed parity gaps against the shipped TypeScript screens/specs with pure ports, honest UI states, and real Robolectric/JUnit locks.

Continuation hardening (2026-12-20 18:29 UTC): added two Compose/Robolectric locks driving the real `TasteScreen` daypart matrix and `PremiumScreen` feature grid at 1000dp/360dp (expanded 3/2 columns, compact 1 column, remeasure without remount) to back F12 with UI behavior rather than only pure math; removed unnecessary `!!` assertions in `StatsMerge.merge` (same-tested semantics, compiled warning-free) and redundant `toInt()` conversions in `ConcertTest`. All existing behavior retained; no stub/placeholder introduced.

Stats/Taste parity hardening (2026-12-20 19:01 UTC): restored the TS Stats loading branch with an honest `StatsUiState.loading` state rendering `StatsSpec.LOADING` ("CRUNCHING YOUR LISTENING DATA…") instead of fabricated zeros, and restored the radar share in-flight branch (`StatsUiState.radarSharing`: `SHARING…` label, disabled repeat taps) matching `src/screens/StatsScreen.tsx`. Fixed the Taste artist weight-bar fill to the TS acid color (`PulseColors.acid`, always, muted or not). Added two `@DisplayName("F21: ...")` Compose/Robolectric locks for the loading and radar-sharing states (67 lane tests total). Re-audited Wire/Taste/Genre/Premium surfaces; no other behavioral gaps found in allowed paths.

Export parity fix (2026-12-20 18:43 UTC): removed the lane-invented aggregate-only `{v:1,...}` Taste export and wired `TasteScreen` to the shipped `:core:mindbeat` L6 `exportProfileJson` encoder (C48), restoring the exact `mindbeat.exportJSON()` payload `{profile, listens, sessions, exportedAt}` used by `src/screens/TasteScreen.tsx`. `TasteUiState` now carries host-supplied `coreProfile: TasteProfile?`, `listens: List<ListenRecord>`, `sessions: List<SessionRecord>`; missing core data refuses to fabricate a partial export (honest `Export failed` toast, callback not called), and synchronous callback failures still toast the exact failure copy while rethrowing `CancellationException`. Added `api(project(":core:mindbeat"))` to the lane's own `build.gradle.kts` (no shared contract or catalog edit) because the lane's public state model exposes those core types. Updated/added lock tests: F22 export schema + ISO timestamp + deterministic/privacy scan, Robolectric export-callback schema and missing-profile refusal (65 lane tests total).

Gate re-verification (2026-12-20 19:27 UTC): re-ran the full shared gate on the exact source tree at lane tip `96332a5` (fast-forwardable onto `native-kotlin-compose` at `8fd1d8c`, clean working tree, allowed paths only). No behavior changed this pass; all claims below re-confirmed from fresh JUnit XML (637/637 shared tests, 67/67 lane tests).

Final audit + gate re-verification (2026-12-20 22:08 UTC): re-audited the remaining observations against the TS sources and invariant text (Taste host-projected `artistCount`/ordered `topArtists`, fixed 340dp GenreExplorer viewport vs TS stretch wireframe, GenreExplorer loading indicator glyph, Wire concert timer cancellation/code callback and rerun callback signature). None is a lane-owned behavioral parity bug; state projections and host callbacks stay as documented below, and no source behavior was changed (avoided inventing behavior). F11 remains cross-lane (`testIDs survive` spans non-AI modules) and is not claimed here. Re-ran the full gate on the exact current lane tip `bd03c37` with a clean tree: `./gradlew testDebugUnitTest assembleDebug --no-daemon --stacktrace` **BUILD SUCCESSFUL** in 1m 53s; `verify_invariants.py` **PASS** 207/220 with 646/646 shared JUnit tests and 67/67 `:feature:ai` tests; only allowed path changed is this handoff.

### Shipped code (`native/feature/ai/src/main/kotlin/com/tsf/music/feature/ai/`)

- `AiModels.kt` — state-hoisted UI models and pure specs:
  - `WireSpec` (5 exact pipeline stages + `PHASE_TO_STAGE`, hero/kicker/idea-chip/concert/mood-journey copy, journey success messages, Your Sound audit strings, `fmtMinutes`, exact Wire toast builders).
  - `StatsSpec` (`RewindUiState` tri-state, exact 5-card `rewindCards`, `rewindShareText`, radar key/share/cold-unavailable copy, 24-bar late-night clock, streak/skip/sessions formatting, `RESUMING…` / `DIALING THE DECADE…` busy labels, session-resume/decade-radio pure outcome mapping), plus `StatsMerge.merge` porting the explicit legacy maturity check (`ledger != null && ledger.streams > 0`).
  - `TasteSpec` + `TasteExport` (blend copy, 7-code reason vocabulary, daypart keys, visible-limit helpers, title-case boost/mute helpers, reset copy; export delegates to the shipped `:core:mindbeat` C48 encoder for the exact `{profile, listens, sessions, exportedAt}` JSON).
  - `PremiumSpec` (honest copy, 5 features, CTA/toast, fine print, SEE YOUR SOUND).
  - `AiSpec` (thin AI deep-link constants) and adaptive layout math (`windowWidthClass`, `adaptiveColumns`, `adaptiveFeatureColumns`, `chunkRows`, `browseColumnsFor`).
- `Concert.kt` — pure port of `src/ai/concert.ts`: `ConcertSpec`, `ConcertInput.fromTrack`, `ConcertPayload`, strict-number-tolerant decode that rejects handle keys (`streamUrl`/`encryptedUrl`/`previewUrl`), wrong/null sources, forged over-cap fields, bad artwork/saavnId and finished codes over 65,536 chars; encoder rejects >50 rows, strips handles, rounds numeric durations (including `0.4 -> 0`), strict `±500ms` start plan, `concertRowToTrack(s)`, and exact concert messages.
- `TasteDna.kt` — pure port of `src/ai/tasteDna.ts`: closed aggregate payload, UTF-8 standard base64url, `buildTasteDna`, strict-number JSON-number decode, tolerant whitespace/malformed-entry handling, null on corrupt/wrong-version, bounded lists (20 artists / 8 genres), deterministic key-order-invariant `computeBlend`, symmetric share/blend floor, `Ready(blend)`, exact statuses and exact export/reset copy.
- `GenreMap.kt` — pure port of `src/ai/genreExplorer.ts`: 26 energy priors, exact `mulberry32`, deterministic seeded layout (space 1000, seed 1994), wall clamp + relaxation clearance, affine `mapToScreen`, `clampPan`, `isTap`, `hitTestGenreBubble`, one-per-run art-probe cache contract (including misses), fixed 340 viewport, `0.55 + energy * 0.4` opacity, deterministic probe seed/rows and exact genre tap toast builders.
- `AiComponents.kt` — PULSE paper surface, 38dp brutal back square, section labels, zero-radius text field/button/card, artwork slot, rule/spacers using `:core:designsystem` primitives.
- `MindbeatWireScreen.kt` — hero + `PulseDot` + ON DEVICE kicker, vibe input, 5 idea chips, 5-stage ink pipeline, dispatch card (76dp artwork, 19sp display name, GENERATED ON DEVICE, SHUFFLE/SAVE, track rows), concert import card with ±500ms drift disclosure and exact `NO SERVER · CODE IS THE ROOM` once, concert decode/parse-failed toast, prior timer cancellation, immediate or scheduled `onJoinConcert` via `concertStartPlan` + starts-in toast, busy/input disabled state, canned mood journeys with kill switch checked at press, Your Sound audit box.
- `AiScreen.kt` — thin F9 deep-link wrapper delegating to `MindbeatWireScreen` with back header (single body, no duplicate generator).
- `TasteScreen.kt` — Taste DNA blend card (share/paste/create with honest toasts, clears paste input only on successful ready blend), belief glance, artist weight bars + boost/mute with exact toasts and MUTED tags, wrapping `FlowRow` genre/language pills capped to visible limits (8 artists / 5 non-internal genres / 4 languages), adaptive 5-card daypart matrix with top artists capped at 2, 7 reason-code lines, kill switch, JSON export callback with synchronous-failure catch and exact success/failure toasts, reset confirmation panel (`reset-confirm-panel`, `reset-cancel`, `reset-confirm`) invoking `onReset` + exact reset toast.
- `StatsScreen.kt` — honest loading state (`StatsSpec.LOADING`), tri-state Monthly Rewind (unavailable ≠ empty ≠ summary), horizontal 5-card rewind share, 30-day/30-second audit box + streak/skip/sessions line, six-axis Canvas taste radar with deterministic share, `SHARING…` busy state + disabled repeat taps, and honest cold/unavailable captions, sessions capped at 3, `RESUMING…` per-row busy with all resume rows disabled, `DIALING THE DECADE…` busy/disabled decade radio, Taste DNA entry, top artists with trophy #1, 24-bar listening clock, top songs.
- `GenreExplorerScreen.kt` — fixed 340dp seeded bubble map with 2px ink circles/border, raw radius with no minimum clamp, energy opacity, pan/pinch gesture with dp-to-map conversion and ±260 clamp, tap iff travel ≤6dp and elapsed ≤500ms, nearest-center hit test, loading guard, clickable/semantics `genre-<name>` bubbles, honest hint/foot/no-rows/queue-failed/quiet copy.
- `PremiumScreen.kt` — display masthead, honest free copy, 5 acid-check feature rows, ink CTA confirming free unlock, fine print, SEE YOUR SOUND entry.
- Deleted `FeatureAiScaffold.kt` and `FeatureAiScaffoldTest.kt`.
- `native/feature/ai/build.gradle.kts`: added `kotlinx.serialization.json`, Compose test artifacts (`ui-test-junit4`, `ui-test-manifest`), Robolectric/JUnit4/vintage, and `unitTests.isIncludeAndroidResources = true`.

### Tests (`native/feature/ai/src/test/kotlin/com/tsf/music/feature/ai/`)

67 tests, all passing:
- `ConcertTest.kt` (9) — F18/F23: lossless round-trip, handle rejection/stripping, tolerant decode/version/type errors, strict numbers and `0.4 -> 0`, 50-row and 65,536-char caps, ±500ms start-plan boundary, rescue-only track mapping, exact concert toast/footer copy.
- `GenreMapTest.kt` (14) — F26: determinism, seed sensitivity, subset/neutral prior, walls/clearance, radii, mulberry32, affine transform, tap/hit-test/clamp, negative art cache, literal constants, fixed 340 viewport, `0.55 + energy * 0.4` opacity, deterministic probe seed/rows, genre tap toast copy.
- `TasteDnaTest.kt` (11) — F22: closed key set, bounds, base64url vectors, Devanagari round-trip, strict/tolerant corrupt decode, deterministic/tie-rule blend, symmetric floor actions, exact C48 export schema `{profile, listens, sessions, exportedAt}` with ISO timestamp, deterministic/per-call privacy scan.
- `ScreenSpecsTest.kt` (16) — F9/F12/F21/F22/F23/F28 literals and pure specs: pipeline/phase map, Wire/Taste/Concert/Stats copy, Premium CTA/features, tri-state Rewind, radar formulas/share, legacy `StatsMerge` maturity, session/decade outcome toasts, clock, DNA reason vocabulary, deep-link, 720dp boundary, WindowSizeClass columns.
- `AiScreensRobolectricTest.kt` (17, Robolectric + Compose UI, JUnit4 vintage) — real composables for Premium, Wire pipeline/kill-switch/concert malformed-immediate-scheduled joins/foot copy, Taste blend/share/bad-code/boost-mute/export schema success and failure/missing-core-profile refusal/reset confirmation, Stats loading state, rewind/radar/clock/share/top-track/DNA + tri-state + radar `SHARING…` busy state + session cap/busy states, GenreExplorer bubbles, AI deep-link back, plus two F12 adaptive-window locks (`F12TasteDaypartMatrixUsesWindowWidthAdaptiveColumns`, `F12PremiumFeatureRowsUseWindowWidthAdaptiveColumns`) measuring real composable row positions at 1000dp and 360dp.

### Invariants claimed (only with named passing tests)

- **F9** — `AiScreen` is a thin deep-link to the single `MindbeatWireScreen` surface with back chrome.
- **F12** — `browseColumnsFor` exact 720 boundary, width-class breakpoints (`<600` compact / `<840` medium / else expanded), and real Compose adaptive layouts for Taste daypart matrix and Premium feature grid measured at 1000dp/360dp.
- **F18** — concert codec rejects handles/forged payloads, enforces caps, maps only rescue fields, and honors the exact ±500ms start plan.
- **F21** — honest loading state, Rewind tri-state, share text/callback, audit box, streak/skip/sessions, radar math/key/share/busy `SHARING…` state/cold copy, legacy maturity merge helper, session/decade outcome mapping + busy/disabled UI, top artists + trophy #1, 24-bar clock, top songs.
- **F22** — DNA codec/blend with strict/tolerant decode, honest statuses, belief glance, artist bars/boost/mute/MUTED, wrapping bounded pills, 5-card daypart matrix, 7-code reason vocabulary, kill switch, JSON export UI/callback/failure toast using the exact C48 `mindbeat.exportJSON()` payload, data saver, reset confirmation.
- **F23** — Wire hero/pulse/kicker/input/idea chips/5-stage pipeline/dispatch card, concert card copy + import/schedule/join toasts, mood journeys with kill-switch checked fresh at press, Your Sound audit.
- **F26** — seeded 1994 map, 26 priors, fixed 340 viewport, exact radius/opacity/2px border, pan/zoom clamping, tap classification + hit-test pure port, one-per-run art probe cache including misses, deterministic probe rows, exact tap outcomes.
- **F28** — exact honest copy, 5 acid-check rows, ink CTA + exact toast, fine print, SEE YOUR SOUND.

### Honest sub-behavior gaps / host integration notes

- **F9:** navigation-stack lazy module wiring lives in the host app; this module provides the single delegated body + back.
- **F12:** `playerArtSize(w,h)`, live resize/remount plumbing, and Player layout belong to `:feature:core`; this lane owns the width-class/column math and `browseColumnsFor` boundary lock.
- **F21:** Rewind share-sheet presentation, actual session resume resolution, decade-radio resolution/brain-off toasts, and live artist photos remain host callbacks; `StatsMerge.merge` is ported and tested, and the host must feed the merged `ListeningStats` into `StatsScreen`.
- **F22:** reset invokes `onReset` (host must set `onboardingDone=false`); JSON export requires the host to fill `TasteUiState.coreProfile` (full `TasteProfile`) plus the 180-day `listens`/`sessions` slices; the screen calls the shipped C48 `exportProfileJson` and hands the exact JSON string to `onExportJson` for the host file/share writer. Missing core data shows the exact failure toast without invoking the callback, and synchronous host-callback failures are caught with the exact failure toast (cancellation rethrown). Pills wrap via `FlowRow`.
- **F23:** the screen decodes concert codes, schedules/dispatches `onJoinConcert(roomCode)` at the planned time, and emits exact toasts; actual playback/queue resolution and mood-journey resolution remain host callbacks.
- **F26:** gesture, pan/pinch/tap/hit-test/loading guard and copy are in-screen; the one-per-run art cache/probe pure contract is ported and tested in `GenreMap.kt`, while real image loading/probe callbacks and genre row playback remain host-side integration, as is clean-search/resolved-count toast ownership.
- **F28:** complete for this surface.

## Build / Test Status

- `cd native && ./gradlew testDebugUnitTest assembleDebug --no-daemon --stacktrace` — **BUILD SUCCESSFUL** in 1m 53s (341 tasks: 287 executed, 54 up-to-date) on the exact source tree at `bd03c37`; `:feature:ai:bundleDebugAar` and debug APK assembled.
- `:feature:ai:testDebugUnitTest`: **67 passed / 67 total, 0 failed, 0 skipped** across 5 XML reports (`AiScreensRobolectricTest` 17, `ConcertTest` 9, `GenreMapTest` 14, `ScreenSpecsTest` 16, `TasteDnaTest` 11).
- `python3 .github/scripts/verify_invariants.py` — **PASS** (exit 0): 207/220 verified, slices `A:47/47 · B:27/27 · C:50/50 · D:44/44 · E:12/12 · F:25/32 · G:2/8` (this lane tests F9, F12, F18, F21, F22, F23, F26, F28; F18 remains excluded by `REVERTED_IDS` pending #28), anti-cheat gate PASS (0 stubs, 0 forbidden RNG); script reports JUnit suite 646/646 passed across 113 XML reports, 0 failed/skipped.
- No compile warnings introduced in lane main sources (only pre-existing `BasicTextField`/`createComposeRule` deprecations remain in `:feature:ai`); working tree clean at checkpoint commit.

## Blockers

- None.

## Exact Next Task

- Orchestrator: review `lane/ui-ai` diff against allowed paths, merge into `native-kotlin-compose`, then wire host navigation and callbacks (`onResumeSession`, `onDecadeRadio`, `onMoodJourney`, `onJoinConcert`, `onExportJson`, `onReset`, `onPlayGenre`) in the integration lane, feeding `StatsMerge.merge` output into Stats and supplying `TasteUiState.coreProfile`/`listens`/`sessions` (180-day slices) from `:core:mindbeat` for Taste export, and setting `StatsUiState.loading` during initial load and `StatsUiState.radarSharing` during share handoff.
