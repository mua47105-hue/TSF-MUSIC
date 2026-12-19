# Wave 0 — Reconnaissance & Spec Freeze Report

Date: 2026-12-19 · Branch: `native-kotlin-compose` · Source of truth: TSF-MUSIC v5.3.0 (commit `f3e8f09`)

Mission: rebuild TSF Music as a native Android app — Kotlin + Jetpack Compose + AndroidX Media3 —
with full behavioral parity to the shipped v5.3.0 TypeScript app, verified by real Gradle builds,
ported lock tests, and adversarial audits, checkpointed to git before every long step.

---

## 1. Source inventory (measured, not estimated)

| Area | Files | LOC | Port target |
|---|---|---|---|
| `src/api/` | 12 | 4,078 | `:core:network` |
| `src/search/` | 12 | 2,121 | `:core:search` |
| `src/ai/` (+core, surfaces) | 16+ | 3,839 | `:core:mindbeat` |
| `src/player/` | 25 | 4,558 | `:core:audio` |
| `src/storage/` | 8 | 1,657 | `:core:database` |
| `src/screens/` | 13 | 9,807 | `:feature:*` |
| `src/components/` | 18 | 4,111 | `:core:designsystem` + features |
| `src/theme/` + `theme.ts` | 4 | 502+ | `:core:designsystem` |
| `src/webmocks/`, `hooks/`, `ui/`, `share/`, `perf/` | 17 | 2,421 | test harness / partial port |
| `src/safety.ts`, `src/types.ts`, `App.tsx` | 3 | — | `:core:model` / `:app` |

Test corpus: **55 root lock-test files + 47 `tests/ai/` files** (~1,230 tests / 5,756 assertions per
README's own honest badge). Every lock test is a port acceptance test (see `INVARIANTS.md`).

Assets that ship as-is into the native app: `assets/baked_features.json` (>50k rows, gzip ≤ 2,621,440 B),
`assets/hindi_lexicon_iitb.json`, `assets/vader_lexicon.json`, fonts `Archivo-400/500/600/700`,
`ArchivoBlack-400`, `SpaceMono-400/700` (Figtree stays on disk, never loaded — locked by FIX-D2).
Bake scripts (`scripts/bake_features.py`, `gen_vader_json.py`, `gen_romanized_mood.py`) are offline
data-refresh steps and stay unchanged.

Docs: `ARCHITECTURE.md`, `MINDBEAT.md`, `PULSE-REDESIGN.md`, `SEARCH-INTENT-RESCUE-PLAN.md`,
`SUPPLEMENTAL-CATALOG-RFC.md`, `DEVELOPMENT.md`, `CHANGELOG.md`, plus 5 gauntlet bar files
(`gauntlet/V53-SPOTIFY-RE-BARS.md` …). **Finding: `prototype-2-pulse.html` (the PULSE blind visual
bar) is referenced but no longer present in the repo** — the visual bar for this port is the shipped
v5.3.0 APK itself (kept under `download/`) plus the token/component parity locks.

## 2. Build environment findings (honest limits, measured)

| Fact | Consequence |
|---|---|
| Sandbox: OpenJDK 21.0.13, git 2.47.3, Node 24, 2 cores / 4 GB RAM, 8 GB disk | Local *full* Android builds are not currently possible: no Android SDK/Gradle installed. A full SDK + dependency cache (~3–4 GB) would exceed comfortable disk/memory here. |
| GitHub MCP token authenticated as `mua47105-hue` (the repo owner) | We can push branches/commits, read check runs, manage PRs and issues on this repo directly. |
| Existing repo secrets: `ANDROID_KEYSTORE_BASE64/PASSWORD/ALIAS/KEY_PASSWORD` are wired into `native-android.yml` | The **same signing identity** is reused by the new Kotlin workflow → the native app upgrades in place on devices. |
| No emulator in sandbox | Instrumentation/UI tests run in CI (GitHub-hosted runner has KVM); visual A/B on-device is an owner-assisted step at ship gates. |

**Verification oracle = GitHub Actions.** Every claim of "compiles / passes" is backed by
`.github/workflows/android-kotlin.yml` (Wave 1): real Gradle builds + the full ported JUnit suite on
every push to `native-kotlin-compose`, results read back through the GitHub API (commit check runs)
before any wave is declared green. Local sandbox is used for authoring, fast reasoning, and
pure-JVM test logic review; CI is the build of record.

## 3. Verified version matrix (every pin checked against repository metadata on 2026-12-19)

| Component | Pin | Verified at |
|---|---|---|
| AGP | **9.5.3** (stable; 9.6.0-rc01 exists, not used) | dl.google.com `com.android.application` plugin metadata |
| Gradle (wrapper) | **9.9.4** (current release, SHA-256 `b2e94884…`) | services.gradle.org/versions/current |
| AGP↔Gradle↔JDK | AGP 9.5.x ⇒ Gradle ≥ 9.6.0, JDK 17, Build-Tools 36, max API 37 | developer.android.com/build/releases/gradle-plugin |
| Kotlin | **2.5.0** | repo1 `org.jetbrains.kotlin:kotlin-stdlib` |
| KSP (Room codegen) | **2.3.16** (KSP2 line) | repo1 `com.google.devtools.ksp` plugin metadata — *pair proven by first CI build; fallback rule documented in catalog header* |
| Compose BOM | **2026.12.00** | dl.google.com `androidx.compose:compose-bom` |
| Media3 (exo/session/datasource) | **1.11.1** (stable; 1.12.0-rc01 avoided) | dl.google.com `androidx.media3:*` |
| Room | **2.8.5** | dl.google.com `androidx.room:room-runtime` |
| activity-compose 1.13.1 · navigation-compose 2.10.2 · lifecycle 2.11.1 · core-ktx 1.20.0 · palette-ktx 1.1.0 · datastore-preferences 1.3.0 · androidx.window 1.5.1 · androidx.test.ext:junit 1.3.0 · espresso 3.7.0 | dl.google.com per-artifact metadata |
| OkHttp | **5.5.1** | repo1 |
| kotlinx-serialization-json 1.13.0 · kotlinx-coroutines 1.11.0 | | repo1 |
| Coil (image decode/cache) | **3.7.0** (`io.coil-kt.coil3:coil-compose`) | repo1 directory + metadata |
| JUnit Jupiter | **5.14.5** (latest 5.x; JUnit 6.1.3 exists — upgrade deferred until Robolectric compat is proven) | repo1 |
| Turbine 1.2.1 · Robolectric 4.18.1 · kotlin-test 2.5.0 | | repo1 |

SDK: **compileSdk 36, targetSdk 36, minSdk 24** (matches RN 0.76 minSdk floor → in-place upgrade
parity; java.time via core library desugaring).

Versioning: `versionName 6.0.0` for the native rebuild; `versionCode = 50000 + run_number`
(guaranteed above the old `100 + run_number` RN pipeline, monotonic).

## 4. Architecture decision log (decide → log; reversible choices noted)

| # | Decision | Rationale |
|---|---|---|
| D1 | **Multi-module Gradle build, introduced incrementally per wave** (W1: `:app` + `:core:model` + `:core:designsystem` + `:core:testing`; W2 adds network/database; W3 search; W4 mindbeat; W5 audio; W6 features) | The owner's brief recommends it; module visibility rules *compiler-enforce* the repo's layering laws (screens never touch ledger internals; surfaces never import network; single facade `mindbeat`). Incremental introduction keeps the first CI build small and debuggable. |
| D2 | **Manual DI graph** (one `AppGraph` + constructor injection), not Hilt | Zero codegen overhead on every build while KSP is already in play for Room; the domain is already behind interfaces (`CatalogApi`, store seams, `setYtFetch`) so test seams are free. Reversible: Hilt can be introduced later without touching call sites (constructors already own deps). |
| D3 | **OkHttp + kotlinx.serialization only, no Retrofit** | None of the four providers is a clean-schema REST API: saavn junk-prefixes JSON, YT innertube is bespoke, LRCLIB is two-shot free-form. Custom junk-prefix-tolerant parser (slice from first `{`/`[`) + hand-rolled DTOs is the parity path. Retrofit would add an adapter layer nothing needs. |
| D4 | **Two Room databases** (`mindbeat.db`, `appcontent.db`) exactly mirroring today's split (WAL, `synchronous=NORMAL`), **FTS5** for the notes index, **DataStore-Preferences** replacing AsyncStorage keys verbatim (`tsf.*` keys keep names) | Parity with `storeSqlite.ts`/`appTables.ts` schema + the atomicity locks; DataStore gives the same serialized-write guarantees the `writeChain` provides today. |
| D5 | **Manual kill-switch parity first** (auto 3-failure/1h soft-disable), no extra settings toggle in the first pass | The shipped code has no manual supplemental-source toggle (RFC mentions one; code doesn't implement it). Parity = shipped behavior. A manual toggle is a documented post-parity option. |
| D6 | **PO-token minter stays a hidden WebView** (`YtPoTokenBridge` → 1×1 `WebView`, BotGuard interpreter, `GenerateIT` on `jnn-pa.googleapis.com`, 11h session / per-video player tokens, same origin allowlist) | BotGuard attestation genuinely requires the web engine; porting the bridge to a native `WebView` keeps the persona ladder intact. All bridge contracts (timeouts 20s/12s, token ≥16 chars, single-flight, poison-reset) port as locks. |
| D7 | **Crossfade becomes real dual-ExoPlayer** (playerA/playerB, cosine equal-power ramp, same `CROSSFADE.choicesSeconds [0,2,4,6,8,12]`), **ReplayGain/smartVolume become a real DSP chain** (custom `BaseAudioProcessor` gain stage + limiter; same ±6 dB clamp, −14 LUFS target, 10^(dB/20) factors), **visualizer taps real PCM/FFT** (2048-sample windows → 24 bands → `StateFlow<VisualizerFrame>`) — replacing the three JS simulations per the brief | The *math and constants* are already locked by tests (cosine curve anchors, bus precedence sleep>focus>crossfade, ceiling 1.05×10^(6/20)); the port keeps every numeric contract and changes only the actuation layer. Pseudo-visualizer survives as the honest fallback when no PCM tap is available (remote stream not passing the processor). |
| D8 | **Stale-URL recovery via Media3 `ResolvingDataSource.Factory`** (per-load re-resolve: saavn `song.getDetails`→decrypt→320-upgrade; YT ladder cache-invalidate-first), plus the existing `PlaybackError`→reload-or-skip flow | Keeps the service-level recovery + adds the data-source layer so mid-buffer 403s self-heal. |
| D9 | **Palette engine: port the exact 4096-bucket scorer + HSL art-direction math to Kotlin** (Coil 3 for decode/memory cache); AndroidX Palette is a cross-check, not the primary | The scoring formulas (dominant `count×(0.45+sat·0.8)×(1−|l−0.45|·0.8)`, vibrant `√count×(0.15+sat·3.4)`, luminance fences, gray→steel-blue 215° rule, L clamps) ARE the product behavior; swapping in Palette's quantizer would silently change every player wash. |
| D10 | **Parity is to shipped code, not docs.** Known doc/code divergences resolved in favor of code (all listed in §5) | The lock tests pin shipped behavior; "fixing" a divergence would break replay parity. |

## 5. Doc↔code divergences found during recon (port follows the code)

1. REPLAY effective grade weight is **+3.0** (= COMPLETED 2.0 + REPLAY_BONUS 1.0), docs table
   shows "+1.0" as if standalone. (`profile.ts:115`, `bandit.ts:86`)
2. Reason codes: code has **9** (`+FLOW_NEXT`, `+SOUND_ALIKE`); `MINDBEAT.md` lists 8.
3. Decision score includes **bandit 0.5** and **flowNext 0.4** terms; the doc formula omits them.
4. `decide()` hygiene does **not** read per-track skip profiles (docs claim it does); hygiene =
   excludes/mutes/storm-artists/serve-recency. (`decision.ts:115`)
5. `SESSION.maxMinutes = 45·60` exists but is **never read** — only the 30-min gap rule is enforced.
6. `contextId` (named in ARCHITECTURE.md) does not exist in code; the real mechanism is
   `SourceSurface` (`user_playlist|user_queue|search|chart|…`, `ai/core/types.ts:34-46`).
7. RFC §3.6's manual kill-switch toggle is not implemented (auto soft-disable only) → D5.
8. Rescue deadline is 3000 ms (`rescue.ts`); the recover relaxation budget is 1500 ms / ≤2 rungs
   (`music.ts:467-498`) — both exist and both port.
9. `PULSE-REDESIGN.md` mono letterSpacing is given in em (0.08–0.22) while `theme.ts` uses px
   (0.4–2.4); port `theme.ts` literals (they are the tested values).

## 6. Gauntlet discipline for this build

- **Bar**: behavioral parity with the v5.3.0 shipped code, enforced by the ported lock-test corpus
  (green in CI) + the numeric budgets (decide() p95 < 150 ms target ≤ 4 ms on-device, cold-start
  < 80 ms, ledger write amortized ≤ 10 ms). Visual bar: PULSE token/component lock tests + the
  v5.3.0 APK as side-by-side reference on the owner's device at ship gates.
- **Critic gate per wave**: before a wave advances, a fresh-context critic pass receives the wave
  diff + its invariant slice from `INVARIANTS.md` and tries to prove a violation (missing lock,
  fabricated behavior, untested claim). The wave passes only when CI is green AND the critic finds
  nothing it can prove. Findings get fixed at the root, then re-audited.
- **No wave skipping. No TODO stubs. No mocked real behavior in shipped paths** (mocks live in
  test fixtures only, as they do today in `tests/helpers`).

## 7. Backup protocol (zero-progress-loss rule)

1. Every wave (and any sub-milestone with >30 min of work) → commit to `native-kotlin-compose` and
   push to `mua47105-hue/TSF-MUSIC` (owner-authenticated MCP) **before** long-running steps.
2. CI keeps APK + test-report artifacts per run; tags `v6.x` publish GitHub Releases via the same
   `softprops/action-gh-release` pattern the repo already uses (same keystore secrets).
3. The RN app, its tests, and its workflows remain untouched on `main` until the native port
   reaches W7 ship parity — no destructive changes to the working v5.3.0.

## 8. Risk register

| Risk | Mitigation |
|---|---|
| KSP 2.3.16 ↔ Kotlin 2.5.0 pairing unproven until first build | First CI build in W1 proves it in minutes; fallback = align to newest pair the toolchain accepts (catalog header documents the rule); worst case pin Kotlin 2.4.21 (verified present). |
| Media3 dual-player crossfade interacts with `MediaSession` state reporting | W5 has a dedicated wiring test matrix (session position/queue projection through the forwarding player) before any screen work. |
| FFT `AudioProcessor` tap costs CPU on low-end devices | Budget: 2048-point real FFT at ≤ 30 fps; falls back to the pseudo-visualizer if the tap is unavailable (honest-flag contract preserved). |
| YT PO-token bridge behavior drift (BotGuard changes) | The persona ladder + neutral-verdict rules port exactly; failures degrade tokenless (never block primary catalog) — kill-switch isolation is the safety net. |
| Emulator-less sandbox delays visual verification | Token/component lock tests carry the visual contract until W6; owner device lab at W6/W7 gates (same `docs/DEVELOPMENT.md` discipline). |

## 9. Wave gate definitions (summary — full plan in `PORT_PLAN.md`)

| Wave | Ships | Gate (all must hold) |
|---|---|---|
| 0 | This report, `PORT_PLAN.md`, `INVARIANTS.md` | Pushed to branch; reviewed against source; no invariant unsourced |
| 1 | Gradle scaffold, version catalog, `android-kotlin.yml`, `:core:designsystem` tokens + windowing | CI green: `assembleDebug` + design-system lock tests |
| 2 | `:core:database` (Room+FTS5+DataStore), `:core:network` (4 clients, cipher cache, kill-switch, safety) | CI green: atomicity/cipher/kill-switch/safety lock suites ported & passing |
| 3 | `:core:search` S0–S5 + SymSpell lexicon + rescue ladder | Fixture replay parity suite green (same corpus files) |
| 4 | `:core:mindbeat` all 6 layers + surfaces + assets | MINDBEAT replay suite green incl. JVM perf budgets |
| 5 | `:core:audio`: MediaSessionService, dual-player crossfade, DSP gain chain, FFT tap, stale-URL resolver, downloads, queue persistence, timers, haptics | Audio lock suites green; service wiring under Robolectric; CI smoke test |
| 6 | All 12 screens + mini-player + queue sheet + Palette aura + adaptive layouts | Compose UI tests at 3 width classes; palette engine locks; windowing locks |
| 7 | Red-team audit + signed release | Audit list executed with fixes at root; zero unresolved findings; release APK + verification report published |

— End of Wave 0 report. Next: Wave 1 scaffold.
