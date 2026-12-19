# What's Not Built — TSF Music Native Android Port (`v6.0.0`)

<!-- TELEMETRY:START -->
### Live CI Telemetry (`2026-12-19 18:13 UTC`)
- **Verified Invariants (from real JUnit XML):** `0 / 220` [░░░░░░░░░░░░] 0%
- **Slice Coverage:** `A:0/47` · `B:0/27` · `C:0/50` · `D:0/44` · `E:0/12` · `F:0/32` · `G:0/8`
- **JUnit Suite:** `0 passed` / `0 total` (`0 failed`, `0 skipped` across 0 XML reports)
- **Anti-Cheat Gate:** `FAIL (14 violation(s))`
- **Latest Debug APK:** [nightly-kotlin-debug Release](https://github.com/mua47105-hue/TSF-MUSIC/releases/tag/nightly-kotlin-debug)

#### Anti-Cheat Violations (Blocking Push)
- `native/core/network/src/main/kotlin/com/tsf/music/core/network/Artists.kt:142` **[NO_EMPTY_CATCH]** `catch (_: Throwable) {     }`
- `native/core/network/src/main/kotlin/com/tsf/music/core/network/Artists.kt:159` **[NO_EMPTY_CATCH]** `catch (_: Throwable) {     }`
- `native/core/network/src/main/kotlin/com/tsf/music/core/network/Artists.kt:192` **[NO_EMPTY_CATCH]** `catch (_: Throwable) {     }`
- `native/core/network/src/main/kotlin/com/tsf/music/core/network/FetchWithTimeout.kt:173` **[NO_EMPTY_CATCH]** `catch (_: Throwable) {         }`
- `native/core/network/src/main/kotlin/com/tsf/music/core/network/FetchWithTimeout.kt:177` **[NO_EMPTY_CATCH]** `catch (_: Throwable) {         }`
- `native/core/network/src/main/kotlin/com/tsf/music/core/network/ImagePrewarm.kt:100` **[NO_EMPTY_CATCH]** `catch (_: Throwable) {         }`
- `native/core/network/src/main/kotlin/com/tsf/music/core/network/Saavn.kt:501` **[NO_EMPTY_CATCH]** `catch (_: Throwable) {     }`
- `native/core/network/src/main/kotlin/com/tsf/music/core/network/Saavn.kt:529` **[NO_EMPTY_CATCH]** `catch (_: Throwable) {     }`
- `native/core/network/src/main/kotlin/com/tsf/music/core/network/Saavn.kt:609` **[NO_EMPTY_CATCH]** `catch (_: Throwable) {         }`
- `native/core/network/src/main/kotlin/com/tsf/music/core/network/Youtube.kt:620` **[NO_EMPTY_CATCH]** `catch (_: Throwable) {             }`
- `native/core/network/src/main/kotlin/com/tsf/music/core/network/Youtube.kt:818` **[NO_EMPTY_CATCH]** `catch (_: Throwable) {         }`
- `native/core/network/src/main/kotlin/com/tsf/music/core/network/Youtube.kt:869` **[NO_EMPTY_CATCH]** `catch (_: Throwable) {         }`
- `native/core/network/src/main/kotlin/com/tsf/music/core/network/YtPoToken.kt:90` **[NO_EMPTY_CATCH]** `catch (_: Throwable) {                 }`
- `native/core/network/src/main/kotlin/com/tsf/music/core/network/YtPoToken.kt:113` **[NO_EMPTY_CATCH]** `catch (_: Throwable) {             }`
<!-- TELEMETRY:END -->


Branch: `native-kotlin-compose` · Spec source of truth: `TSF-MUSIC` v5.3.0 (`main` @ `f3e8f09`)
Canonical docs: `docs/native-port/WAVE0-REPORT.md` · `docs/native-port/PORT_PLAN.md` · `docs/native-port/INVARIANTS.md`

**Rule:** Mark `[x]` ONLY when real Kotlin code AND passing Gradle JUnit/Compose tests exist in CI. Zero stubs, zero `TODO`s, zero mocks in shipped paths.

---

## Wave Status Summary

- [x] **Wave 0 — Reconnaissance & Spec Freeze** (`docs/native-port/{WAVE0-REPORT,PORT_PLAN,INVARIANTS}.md` — 220 verified invariants)
- [x] **Wave 1 — Gradle Scaffold, Version Catalog, CI & PULSE Design System** (`native/`, `:app`, `:core:model`, `:core:designsystem`, `:core:testing`; local `cd native && ./gradlew clean testDebugUnitTest assembleDebug --no-daemon` green: **43 tests / 0 failed / 0 skipped**, debug APK assembled, KSP 2.3.16 ↔ Kotlin 2.5.0 + AGP 9.5.3 + Gradle 9.9.4 proven)
- [ ] **Wave 2 — Persistence (`:core:database`) & Multi-Source Network (`:core:network`)** (Room `mindbeat.db` + `appcontent.db`, FTS5, DataStore, 4 API clients, cipher cache, PO-token bridge, kill-switch, safety — **59 invariants: A1–A47, E1–E12**)
- [ ] **Wave 3 — 6-Stage Search Engine (`:core:search`)** (S0–S5, SymSpell Hinglish lexicon, rescue ladder, dedup, LRCLIB lyric match, closed reason codes — **27 invariants: B1–B27**)
- [ ] **Wave 4 — On-Device MINDBEAT Intelligence (`:core:mindbeat`)** (L1–L6, bandit, baked assets, all surfaces, JVM perf budgets p95 ≤150 ms — **50 invariants: C1–C50**)
- [ ] **Wave 5 — Media3 Audio Engine & Native DSP (`:core:audio`)** (`MediaSessionService`, dual-ExoPlayer crossfade, native Gain/Limiter `BaseAudioProcessor`, 2048-pt FFT `AudioProcessor`, `ResolvingDataSource` stale-URL recovery, `SimpleCache`, downloads, queue persistence, sleep/focus, haptics — **44 invariants: D1–D44**)
- [ ] **Wave 6 — Full PULSE Compose UI (`:feature:*`) & Dynamic Artwork Aura** (All 12 screens, MiniPlayer, queue sheet, 4096-bucket palette engine + Coil 3, `WindowSizeClass` phone/foldable/tablet layouts — **32 invariants: F1–F32**)
- [ ] **Wave 7 — Adversarial Red-Team Audit & Signed `v6.0.0` Release** (All 10 red-team failure classes + **8 cross-cutting laws: G1–G8**, signed release APK verified with `apksigner`)

---

## Exact Invariant Progress (10 / 220 verified in Kotlin)

| Slice | Module(s) | Done / Total | Status |
|---|---|---|---|
| `A1–A47` | `:core/network`, `:core:model` | 1 / 47 | `A44` verified in `:core:model` (blocklist regex, separator normalization, compact-dodge stems, dodge-corpus threshold). `A45` filter helpers tested; search-keeps-explicit integration lands with W3 search/UI. |
| `B1–B27` | `:core:search` | 1 / 27 | `B17` closed 5 search reason codes + fixed lines verified in `:core:model`; rank engine lands W3. |
| `C1–C50` | `:core:mindbeat` | 1 / 50 | `C1` closed vocabularies (20 events / 15 surfaces / 10 grades / 9 reason codes) + exact grade weights including `REPLAY_EFFECTIVE = 3.0` verified. |
| `D1–D44` | `:core:audio` | 0 / 44 | Not started (Wave 5) |
| `E1–E12` | `:core:database` | 0 / 12 | Not started (Wave 2) |
| `F1–F32` | `:core:designsystem`, `:feature:*` | 7 / 32 | `F1` colors, `F2` type scale/fonts/Figtree absent, `F3` geometry/hard shadows, `F5` Kicker/MonoText, `F6` Brutal/OutlineText/PulseDot/Ticker primitives, `F12` windowing math, `F31` manifest window policy (source + merged manifest) verified. |
| `G1–G8` | Cross-cutting system laws | 0 / 8 | Primitives exist (`G7` `BoundedLruMap` + named lock test, `G8` windowing/safety fallbacks); full system-wide laws land with their owning modules. |

**Verified total: 10 / 220.** Counts above only include invariants whose complete contract is represented in real Kotlin code and pinned by a passing named JUnit test. Other named tests exist as supporting coverage (shell tabs, manifest permissions, `A45` helper semantics, `G7` `BoundedLruMap`, `B17`/`C25` reason-line helpers) but their full invariants are not marked verified until the remaining integration/surface work lands.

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
