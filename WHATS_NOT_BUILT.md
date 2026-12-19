# What's Not Built — TSF Music Native Android Port (`v6.0.0`)

<!-- TELEMETRY:START -->
### Live CI Telemetry (`2026-12-19 19:31 UTC`)
- **Verified Invariants (from real JUnit XML):** `71 / 220` [████░░░░░░░░] 32%
- **Slice Coverage:** `A:47/47` · `B:1/27` · `C:2/50` · `D:0/44` · `E:12/12` · `F:7/32` · `G:2/8`
- **JUnit Suite:** `149 passed` / `149 total` (`0 failed`, `0 skipped` across 28 XML reports)
- **Anti-Cheat Gate:** `PASS (0 stubs, 0 forbidden RNG)`
- **Latest Debug APK:** [nightly-kotlin-debug Release](https://github.com/mua47105-hue/TSF-MUSIC/releases/tag/nightly-kotlin-debug)
<!-- TELEMETRY:END -->


Branch: `native-kotlin-compose` · Spec source of truth: `TSF-MUSIC` v5.3.0 (`main` @ `f3e8f09`)
Canonical docs: `docs/native-port/WAVE0-REPORT.md` · `docs/native-port/PORT_PLAN.md` · `docs/native-port/INVARIANTS.md`

**Rule:** Mark `[x]` ONLY when real Kotlin code AND passing Gradle JUnit/Compose tests exist in CI. Zero stubs, zero `TODO`s, zero mocks in shipped paths.

---

## Wave Status Summary

- [x] **Wave 0 — Reconnaissance & Spec Freeze** (`docs/native-port/{WAVE0-REPORT,PORT_PLAN,INVARIANTS}.md` — 220 verified invariants)
- [x] **Wave 1 — Gradle Scaffold, Version Catalog, CI & PULSE Design System** (`native/`, `:app`, `:core:model`, `:core:designsystem`, `:core:testing`; local `cd native && ./gradlew clean testDebugUnitTest assembleDebug --no-daemon` green: **43 tests / 0 failed / 0 skipped**, debug APK assembled, KSP 2.3.16 ↔ Kotlin 2.5.0 + AGP 9.5.3 + Gradle 9.9.4 proven)
- [x] **Wave 2 — Persistence (`:core:database`) & Multi-Source Network (`:core:network`)** (Room `mindbeat.db` + `appcontent.db`, FTS5, DataStore, 4 API clients, cipher cache, PO-token bridge, kill-switch, safety — **59 invariants: A1–A47, E1–E12**) — **COMPLETE:** `:core:database` persistence **12/12 E invariants** (19 real-SQLite JUnit tests); `:core:network` **47/47 A invariants** (87 JUnit tests across 14 classes, injected `FetchFn` seam); all 59 Wave-2 invariants have passing named lock tests and gauntlet-found production fixes landed.
- [ ] **Wave 3 — 6-Stage Search Engine (`:core:search`)** (S0–S5, SymSpell Hinglish lexicon, rescue ladder, dedup, LRCLIB lyric match, closed reason codes — **27 invariants: B1–B27**)
- [ ] **Wave 4 — On-Device MINDBEAT Intelligence (`:core:mindbeat`)** (L1–L6, bandit, baked assets, all surfaces, JVM perf budgets p95 ≤150 ms — **50 invariants: C1–C50**)
- [ ] **Wave 5 — Media3 Audio Engine & Native DSP (`:core:audio`)** (`MediaSessionService`, dual-ExoPlayer crossfade, native Gain/Limiter `BaseAudioProcessor`, 2048-pt FFT `AudioProcessor`, `ResolvingDataSource` stale-URL recovery, `SimpleCache`, downloads, queue persistence, sleep/focus, haptics — **44 invariants: D1–D44**)
- [ ] **Wave 6 — Full PULSE Compose UI (`:feature:*`) & Dynamic Artwork Aura** (All 12 screens, MiniPlayer, queue sheet, 4096-bucket palette engine + Coil 3, `WindowSizeClass` phone/foldable/tablet layouts — **32 invariants: F1–F32**)
- [ ] **Wave 7 — Adversarial Red-Team Audit & Signed `v6.0.0` Release** (All 10 red-team failure classes + **8 cross-cutting laws: G1–G8**, signed release APK verified with `apksigner`)

---

## Exact Invariant Progress (71 / 220 verified in Kotlin)

| Slice | Module(s) | Done / Total | Status |
|---|---|---|---|
| `A1–A47` | `:core:network`, `:core:model` | 47 / 47 | All 47 A invariants have named lock tests across 14 `:core:network` JUnit classes (87 tests, including 9 provider contracts in `ProviderContractsTest`, the A6/A13/A14 catalog locks in `SaavnCatalogTest`, A18–A19 in `LrclibCacheTest`, A22–A25/A28 in `YtVerdictTest`, A35 in `EndlessFeedPagerTest`, and A36–A39 in `SearchGateTest`); `A44`/`A45` from `:core:model`. |
| `B1–B27` | `:core:search` | 1 / 27 | `B17` closed 5 search reason codes + fixed lines verified in `:core:model`; rank engine lands W3. |
| `C1–C50` | `:core:mindbeat` | 1 / 50 | `C1` closed vocabularies (20 events / 15 surfaces / 10 grades / 9 reason codes) + exact grade weights including `REPLAY_EFFECTIVE = 3.0` verified. |
| `D1–D44` | `:core:audio` | 0 / 44 | Not started (Wave 5) |
| `E1–E12` | `:core:database` | 12 / 12 | **Wave 2 persistence complete:** two real WAL SQLite files (`mindbeat.db`/`appcontent.db`, flag-gated exact indexes), byte-exact appcontent schema + FTS5 (with LIKE fallback + backfill), verbatim `tsf.*` keys/defaults, serialized mutations with counted LRU eviction, stories/tags/bookmarks/snapshots/meta-overrides/library-order/downloads — 19 named JUnit tests over real sqlite-jdbc. |
| `F1–F32` | `:core:designsystem`, `:feature:*` | 7 / 32 | `F1` colors, `F2` type scale/fonts/Figtree absent, `F3` geometry/hard shadows, `F5` Kicker/MonoText, `F6` Brutal/OutlineText/PulseDot/Ticker primitives, `F12` windowing math, `F31` manifest window policy (source + merged manifest) verified. |
| `G1–G8` | Cross-cutting system laws | 2 / 8 | `G7` `BoundedLruMap` (:core:model) and `G8` observable best-effort failure reporting (`BestEffortFailureTest`, the WIP NO_EMPTY_CATCH fix) have named lock tests; remaining system-wide laws land with owning modules. |

**Verified total: 71 / 220** (exact CI telemetry from real JUnit XML, `verify_invariants.py`: A:47 · B:1 · C:2 · D:0 · E:12 · F:7 · G:2). Counts include invariants whose contract is pinned by a passing named JUnit test; remaining invariants land with Waves 3–7 (`B2–B27`, `C2–C50`, `D1–D44`, remaining `F*`, and cross-system `G1`/`G3–G6`).

### Wave 2 network lock-test inventory (87 tests, 0 failed, 0 skipped)

- `:core:network` — **32 baseline tests** in 8 classes: `NetworkConstantsTest` (5: A2 timeout literal, A29 TTL, A33 PO-token config, A46 honest copy, shared tuning literals), `SaavnProviderTest` (5: A4 DES-ECB fixed-key decrypt, A5 stream ladder/320 gate, A9 pagination, A10 merge dedup, A15 artist name), `RecordingIdentityTest` (4: A40–A43), `YtCipherCacheTest` (4: A29–A32), `YoutubeNetworkTest` (3: A21 kill switch, A26 counts, A27 audio chain), `NetworkKindAndCopyTest` (4: A46 fresh-share cap, A47 mapping/injection/throttle), `FetchWithTimeoutTest` (4: A1 pre-abort/outer-abort, A2 timeout/success), `BestEffortFailureTest` (3: G8 observable non-fatal failures).
- `:core:network` — **+9 tests** in `ProviderContractsTest`: A3 (junk-prefix JSON recovery, no-json error), A7 (row mapping/explicit/art upgrade), A8 (dedupe keeps explicit), A11 (charts non-array + slice 6), A12 (homepage memo), A16 (`query=` + 6/4/4/4 slices), A17 (honest 30s iTunes preview), A20 (fragment ≥4 chars/≥0.7 membership/negative cache), A34 (artist-image sanitizer). All use the injected `FetchFn` seam — no live-network dependence in tests.
- `:core:network` — **+46 tests** in 5 classes closing Wave 2: `SaavnCatalogTest` (5: A6 stream refresh/decrypt, A13 three-step album ladder, A14 artist catalog/expand + `.find` semantics), `LrclibCacheTest` (8: A18 5s timeout literal + two-shot/LRU/tombstone cache, A19 abort-never-caches/in-flight hygiene), `YtVerdictTest` (11: A22 class-aware verdicts, A23 stream cache TTL, A24 cipher RAM→KV→fetch order/tamper, A25 parallel probes/merge/continuation/rotation, A28 kill-switch/cooldown), `EndlessFeedPagerTest` (5: A35 alternating songs/album batches, ledger dedupe/filter, page-2 walk, 3-pass budget, throwing-fetch retry), `SearchGateTest` (17: A36 legacy saavn-first/dedupe/degraded, A37 cache-first/TTL/corrected probes/parallel lyric/origin boost/fragment memory/SIG rescue + cluster re-inject/partial chips, A38 artist-axis/honest zero/degraded, A39 rescue-never-relaxed/thin relaxation/deadline/2-rung cap/abort-never-caches). All use the injected `FetchFn` seam — no network.
- **Wave 2 closing production fixes:** `SearchPlan.correctedQuery` + corrected-probe wiring in `retrieve`/`searchMusicV2` (never auto-applied, hard cap 4 probes); fragment-memory promotion now copies the hit with `poolRank = 0` + `score + 1.5` + `YOUR_PAST_CLICK`; `Saavn.getArtistCatalog` restored TS `.find` semantics (first name match only; id-less hit falls through to the next pool); `Lrclib` exported the literal `LRCLIB_TIMEOUT_MS = 5000` and test cache reset. No test was weakened and no mock ships in production paths.
- **W2 production fixes found by the gauntlet:** (1) restored `:core:testing` test dep dropped by the recovered WIP commit; (2) replaced all 14 `NO_EMPTY_CATCH` violations with `NetworkRuntime.bestEffortFailure(stage, cause)` (G8); (3) fixed an A46 floating-point drift (`7 * 0.3/0.7 == 2.9999…`) by using exact integer `seeds * 3 / 7`; (4) the TS FTS5 sketch `UNINDEXED(entry_key)` is invalid SQLite — the Kotlin port uses the semantically identical, actually-valid `entry_key UNINDEXED` (verified against sqlite-jdbc 3.50.3); (5) `fetchWithTimeout` bypassed the documented `NetworkRuntime.fetchImpl` seam and hit live endpoints — now routes through `effectiveFetch()`, making provider tests deterministic and the seam real; (6) a settle-once ordering race let an in-flight fetch's abort error win over the caller's contract message — the caller is now settled before cancellation propagates (3 consecutive clean builds green).

### Wave 2 persistence lock-test inventory (19 tests, 0 failed, 0 skipped)

- `:core:database` — **19 tests** in 5 classes: `MindbeatSchemaTest` (3: E1 two WAL DBs / exactly-gated indexes / observable degradation), `AppContentSchemaTest` (5: E2 exact tables/columns/indexes, E3 pure FTS helpers + index discipline + one-time backfill + LIKE fallback), `StoreKeysTest` (4: E4 verbatim keys/defaults, E10 four-field whitelist + identity passthrough, E11 pinned-first stable order), `ContentServicesTest` (5: E5 counted eviction under backwards clock, E6 stories, E7 tags, E8 bookmarks, E12 snapshots), `DownloadsTest` (2: E9 safe path + honest index pruning).
- Persistence runs on **real SQLite** via `sqlite-jdbc` in temp files — no mocked store in any shipped path; degraded optional upgrades (FTS5, migrations) are reported through `DatabaseRuntime.onDegraded` (G8).

### Wave 1 verified test inventory (43 tests, 0 failed, 0 skipped)

- `:core:model` — **20 tests**: `SafetyFilterTest` (7: A44/A45 + dodge corpus), `BoundedLruMapTest` (6: G7 LRU semantics/eviction/cap guard), `MindbeatVocabularyTest` (7: C1/B17 vocabularies, grade weights, fixed lines, domain defaults).
- `:core:designsystem` — **14 tests**: `PulseTokensTest` (6: F1/F2/F3/F5/F6 literals, CSS parser, compiled composables/modifiers), `WindowingTest` (6: F12 boundaries/fallbacks), `FontResourcesTest` (2: exactly the 7 bundled TTF resources, byte-identical to `assets/fonts`, zero Figtree resources).
- `:app` — **8 tests**: `ManifestWindowPolicyTest` (6: F31 source + AGP-merged manifest lock, compat flags, no orientation lock, supports-screens, permissions), `TsfShellTest` (2: PULSE tab shell labels/testIDs and compiled `MainActivity`/`TsfApp`).
- `:core:testing` — **1 test**: `DodgeCorpusTest` (12-variant deterministic safety corpus).

### Wave 1 build notes & adaptations (honest caveats)

- **compileSdk 37.2, targetSdk 36, minSdk 24:** The pinned AndroidX artifacts (`compose.ui:ui-android:1.13.1`, `navigation-compose:2.10.2`, `lifecycle-runtime-compose:2.11.1`, etc.) declare `minCompileSdk` 37.1 in AAR metadata, so Gradle's `checkDebugAarMetadata` fails at compileSdk 36. Wave 1 uses `compileSdk = 37` + `compileSdkMinor = 2` (the locally installed `platforms;android-37.2`), leaving `targetSdk = 36`, `minSdk = 24`, and every manifest window-policy value unchanged. `.github/workflows/android-kotlin.yml` was not edited (per task rule); it installs API 36, so CI must rely on a preinstalled/auto-downloaded android-37.2 platform (AGP SDK download) or the maintainer must update the workflow package list.
- **F31 test harness:** Robolectric 4.18.1 is not in the local Gradle cache, so the lock is implemented as a JDK DOM JUnit test over both `app/src/main/AndroidManifest.xml` and the AGP-merged manifest (`build/intermediates/merged_manifest/debug/processDebugMainManifest/AndroidManifest.xml`). The assembled debug APK manifest was additionally inspected with `aapt2 dump xmltree` (resizeableActivity true, maxAspectRatio 2.6, all four compat properties false, supports-screens true, no screenOrientation); a Robolectric `PackageManager` property read can replace the XML parse in Wave 5/6 when the dependency is available.
- **Fonts / APK:** Only the 7 allowed TTFs (`Archivo-400/500/600/700`, `ArchivoBlack-400`, `SpaceMono-400/700`) are in `res/font` and inside the APK; Figtree files remain untouched in root `assets/fonts/` and are never bundled.
- **Partial Wave 1 work intentionally not counted as verified invariants:** F4 motion (Brutal 100/120ms press + 26s ticker implemented; PressableScale/sheets/EQ/MINDBEAT pipeline pending), F8 shell tab bar (bar chrome/testIDs implemented; floating MiniPlayer contract pending), F7/F9/F10/F11/F13+ pending later waves, G7 system-wide caps pending owning modules, G8 system-wide defensive parse pending modules, C25 reason truth conditions pending W4.
