# Native Kotlin Port Plan — TSF Music v6.0.0

Wave 0 spec freeze. Companion docs: `WAVE0-REPORT.md` (findings, decisions, versions),
`INVARIANTS.md` (the acceptance-test checklist this plan is judged against).

---

## 1. Module graph

```
:app  ── Application, AppGraph (manual DI), MediaSessionService wiring, Navigation host, PULSE shell
│
├── :core:model          W1  Track/Collection/ArtistTypes, SourceSurface, ReasonCode, ResolveOutcome,
│                            safety types, GradeWeights — zero Android deps (pure Kotlin)
├── :core:designsystem   W1  PULSE tokens (exact theme.ts literals), Typography (Archivo/ArchivoBlack/
│                            SpaceMono), Brutal primitives, hard-shadow modifiers, windowing,
│                            palette engine (ported 4096-bucket math, Coil decode)
├── :core:testing        W1  Shared test fixtures: lock-test harness, corpus loaders,
│                            MockWebServer helpers, seeded-rng contract tests
├── :core:network        W2  saavn/itunes/lrclib/youtube clients, DES-ECB stream decrypt, cipher
│                            cache (FNV-1a tamper gate), PO-token WebView bridge, BoundedMap LRU,
│                            fetchWithTimeout (OkHttp), recording dedup, artist photo sanitizer
├── :core:database       W2  Room: mindbeat.db + appcontent.db (WAL), FTS5 notes index, atomic
│                            historical fold, DataStore 'tsf.*' keys, downloads registry
├── :core:search         W3  S0 plan/lexicon → S5 learn, SymSpell deletes-only, rescue ladder,
│                            seatbelt, single-flight pager (ytAppend), prefetch engine
├── :core:mindbeat      W4  Ledger/Profile/Session/Decision/Surfaces/Trust + bandit + features +
│                            baked assets loader — pure Kotlin JVM module (stores injected)
├── :core:audio          W5  MediaSessionService, dual-ExoPlayer crossfade, DSP gain chain +
│                            limiter, FFT AudioProcessor, ResolvingDataSource stale-URL, SimpleCache,
│                            downloads, queue engine + persistence, sleep/focus, haptics, prewarm
│
└── :feature:{home,search,library,player,collection,playlist,wire,stats,taste,premium,genreexplorer}
                         W6  One module per screen group; ViewModels only talk to facades
                            (mindbeat, player, catalog) — never to core internals (compiler-enforced)
```

Visibility law (Gradle-enforced): `:feature:*` may see `:core:model`, `:core:designsystem`, and the
*facades* of `:core:mindbeat`/`:core:audio`/`:core:network`. `:core:mindbeat` sees `:core:model`
+ injected store interfaces only (never network — the `deps.ts` `CatalogApi` injection law).
`:core:search` sees `:core:network` facade. Nothing sees `:core:database` internals except its
repository interfaces.

## 2. TS → Kotlin file map (port targets)

| TS source | Kotlin target | Notes |
|---|---|---|
| `src/types.ts`, `src/safety.ts` | `core/model/` | `TrackSource`, `SourceSurface`, `ReasonCode` (9), `GradeWeights`; `SafetyFilter` (word-boundary blocklist + compact-dodge stems, byte-identical regex semantics via Kotlin `Regex("(^|[^a-z])…", IGNORE_CASE)`) |
| `api/fetchWithTimeout.ts` | `core/network/FetchWithTimeout.kt` | OkHttp + per-call timeout; aborted-before-start; settle-once latch; 10s `PROVIDER_FETCH_TIMEOUT_MS` |
| `api/saavn.ts` | `core/network/SaavnClient.kt` | junk-prefix JSON recovery; DES-ECB `decryptMediaUrl` (javax.crypto, same key literal); 320-upgrade rule; `searchHasMore` ≥25% rule; 3-step album ladder; artist catalog + expand; trending ≥5 gate; autocomplete (`query=` param) |
| `api/itunes.ts` | `core/network/ItunesClient.kt` | 30s preview honesty (`duration=30, previewOnly=true`), 600x600bb upgrade |
| `api/lrclib.ts` | `core/network/LrcLibClient.kt` | LRU-100, TTL 30min/60s tombstone, 5s timeout, UA string, two-shot fetch, abort-never-caches, fragment gate ≥4 chars / 0.7 token membership / 8 rows |
| `api/youtube.ts` | `core/network/YtClient.kt` | innertube personas (VISIONOS 1.04 / WEB_REMIX 1.20260707.12.00 / ANDROID_VR 1.65.10), kill-switch (3 fails → 1h), per-client 10min cooldown, stream cache LRU-100 @5.5h, itag 140 chain, `musicCardShelfRenderer` skip, 0<d≤15min filter, continuation keep ≥18/≥min(limit,20), class-aware verdicts (walls/video/threw → B8 neutral rule) |
| `api/ytCipherCache.ts` | `core/network/CipherCache.kt` | FNV-1a key `tsf.ytCipher.<hash>`, 6h TTL, jsPath pinning, bodyHash tamper gate, best-effort save, RAM→KV→fetch order |
| `api/ytPoToken.tsx` | `core/network/PoTokenBridge.kt` + `app/PoTokenWebView.kt` | 1×1 WebView, origin allowlist exact 3, 20s/12s timeouts, 11h expiry, ≥16-char gate, single-flight mint, poison-reset |
| `api/artists.ts` | `core/network/ArtistPhotos.kt` | host allowlist `c.saavncdn.com` + `/artists/` + 500×500 upgrade, LRU-300 ×2, 48 seeds, deep-scan salvage |
| `api/feed.ts` | `core/network/EndlessFeedPager.kt` | 16-query ladder ×3 passes, retry rows (failures≥2, errors never burn budget), title-bucket ledger dedup, safety-filtered songs |
| `api/music.ts` | `core/network/MusicAggregator.kt` (+ search wiring) | searchMusicV2 orchestration, thin (<8) iTunes top-up, SIG gate, honest-zero `queryMatch ≥ 0.34`, relaxation ≤2 rungs/1500ms, `degraded` flag; legacy `searchMusic` ≥8 shortcut |
| `api/recording.ts`, `api/boundedMap.ts` | `core/network/RecordingDedup.kt`, `core/model/BoundedLruMap.kt` | `creditSetOf`/`sameCredits` singleton guard/countTwins ±1000 @≥100k/reconcileRecordings; LRU map exact semantics (get refreshes recency) |
| `search/*` (12 files) | `core/search/` one package per stage | plan (orthographic variants ≤2, windows ≤2 3-grams), lexicon (SymSpell deletes ≤2, cap 5000, snapshot <40ms), retrieve (≤4 probes, LRU-200 @10min, in-flight dedupe), verify (id dedup + version clustering + lyric V1/V2 ≥70% word-membership), rank (exact formula + disambiguation override + rescue +0.75), rescue (R0 yt→R1 itunes→R3 variant→R2 album, 3000ms, AUTHORITY_FLOOR 250k), recover (thin<3, ≤2 rungs, 1500ms), learn (21d decay 0.6/click cap 1.2), seatbelt, ytAppend (gen-keyed single-flight), prefetch (≥3 chars, learning disabled, <50ms cache hit) |
| `ai/core/constants.ts` | `core/mindbeat/MindbeatConstants.kt` | **ported first, verbatim**, every literal with its rationale comment — house law ④ |
| `ai/core/{ledger,profile,session,decision,features,priors,featureTable,bandit,lyricMood,similarity}.ts` | `core/mindbeat/` | grades + blame splits; 30-min gap sessions; 10s heartbeats; 90d/20k retention + atomic fold; half-lives (heart 180/artist 45/genre 60/language 90/era 120/cell 30/skip 180/edge 60/sourceTrust 21/banditArm 30); daypart blocks 5-11/11-16/16-20/20-24/0-5 + weekend +2h + ±90min calibration after day 14; session window 12/tiers [3,2,1]; vibe machine eval order SKIP_STORM→PEAK→WIND_DOWN→FLOW→EXPLORING→WARMUP; storm = 3 instant-rejects/6 tracks; score weights 1.0/1.2/0.8/0.6/0.4/0.4/0.5; ε clamp [0.1,0.5], explore 0.5→0.15; 9 reason codes with truth conditions; mulberry32 + hash32 seeding (no Random()); bandit Beta(1,1), veto rate>0.75 ∧ evidence≥6, armCap 2000, decay 0.5^(Δt/30d); E4M3 quantizer + grid law; VADER+romanized ±0.25 valence-only, <3 hits null |
| `ai/surfaces/*` + `ai/mindbeat.ts` | `core/mindbeat/surfaces/` + `Mindbeat.kt` facade | shuffle 1:3 ≥15 tracks + healing backoff 4 + 2-strike retreat; radio drift every 5th, dedup 100/7d, prefetch 2; mixes 3-6, 60/25/15, ≤30% yesterday, nightly+3rd-session rerank; daylist; ontherise <5→null; weekly ISO-week 35/40/25 + discovery lane, <8→null; AI playlist 5 stages (pool 60-120, 25/18, artist cap 5, no 3 consecutive, step ≤0.25); vibe search fuzzy ≤1 edit; surprise-me 4 constraints; `CatalogApi` injected |
| `player/PlayerProvider.tsx` + `service.ts` | `core/audio/PlayerController.kt` + `PlaybackService.kt` | RNTP → Media3; single-owner instrumentation law (`providerOwnsTransition`/`serviceOwnsTransition`); buildPlayable ladder (download → prewarm → row URL → fresh resolve; YT worker-pool 4; one by-id saavn rescue; wanted-row guard; 1200ms YT rebuild retry); Smart Shuffle insertion step +2; queue healing; progress outside Compose recomposition (StateFlow at 1Hz); remote/lock-screen controls; stale-URL recovery; endless radio on queue end (seed = last non-rec saavn row; STATION_ENDED payload); 1s ticks → 10s heartbeat amortization |
| `player/crossfade.ts` | `core/audio/CrossfadeEngine.kt` | **dual-ExoPlayer**, cosine `cos(p·π/2)`, choices [0,2,4,6,8,12], max 12, back-jump tolerance 0.25s, ramp reset on track change/queue end |
| `player/{replayGain,smartVolume,volumeBus}.ts` | `core/audio/Dsp.kt` (`GainProcessor` + `VolumeBus`) | real `BaseAudioProcessor` gain stage + limiter; −14 LUFS target, ±6 dB clamp, 10^(dB/20), missing→exactly 1.0; album mode (mean LUFS, ≥2 rows, names agree); smartVolume energy curve (>0.85→0.82 … <0.3→1.05, clamp [0.8,1.05]); bus precedence sleep>focus>crossfade, ceiling 1.05×10^(6/20), write-dedup |
| `player/{visualizer,PseudoVisualizer}.tsx` | `core/audio/VisualizerTap.kt` + `designsystem/VisualizerState.kt` | real PCM tap → 2048-pt real FFT → 24 bands → `StateFlow`; rendering contracts preserved (24 bars, phases i/24, amplitude/speed maps incl. calmest-wash fallback @6/0.6, reduce-motion frozen); pseudo path remains as honest fallback when no tap |
| `player/{queueOptimizer,spreadShuffle,queuePersistence,saavnRescue,prewarm,imagePrewarm,playbackRate,sleepTimer,focus,bookmarks,singalong,cinema,trackOwnership,miniModel,haptics,likeBatch}.ts(x)` | `core/audio/` 1:1 | all literals preserved (spreadShuffle seeded mulberry32 1024ms bucket, 0 same-artist adjacency bar; queue persist 50/24h/500ms-debounce/window 10-rewind/URL-strip ×2/never-empty; prewarm ahead 2/TTL 30s/LRU 5 + range warm 65,536B wifi-only LRU 8; image ahead 5/cap 60/TTL 10min + FNV queue fingerprint; rates [0.75,1,1.25,1.5,2]; sleep 8s linear fade owner 'sleep'; focus [15,25,45]/fade 8s/≤0.45 energy pool; bookmark 550ms hold/10px drift/`key:seconds`/cap 50+500; singalong LRC parse + char-weighted word split + binary search; cinema arm 600ms TTL/double-tap 320ms/decision table wait≤800ms/340ms; haptics decision table + genre patterns + hydration gate; likeBatch = pickUnfavorited filter) |
| `storage/{store,appTables,noteIndex,downloads,libraryOrder,memoryTags,metaOverrides,songStories}.ts` | `core/database/` | Room DAOs + DataStore; exact `tsf.*` keys, caps (favorites 500, recents 50, searches 12, playCounts 300), FTS5 `personal_notes_fts` + entry_key UNINDEXED + LIKE fallback, serialized writes, atomic fold, downloads dir `tsf-downloads/` + safeName + verify-prune |
| `theme.ts` + `theme/{dynamic,aura,DynamicThemeProvider}` | `core/designsystem/` | token table verbatim (incl. `ink40` alpha 0.60!), radius 0 + full 999, hard shadows n-px no blur, OutlineText 8-layer stroke, Kicker/MonoText/Ticker/PulseDot; palette engine math verbatim (4096 buckets, luminance fences 0.05/0.96, vibrant fence 0.14–0.9, dominant/vibrant scoring, HSL floors/clamps, gray→215°, 8 fallback pairs by FNV seed, LRU 64); aura motion (5200/2100ms, glow 0.14–0.34, data-saver calms, reduce-motion frozen) |
| `ui/windowing.ts` | `core/designsystem/Windowing.kt` | `browseColumnsFor`: ≤0→2, ≥720→4 else 2 (search caps 3); `playerArtSize` max(200, min(w−32, h·0.62)); WindowSizeClass wiring for phone/foldable/tablet (no letterboxing — resizeable, no aspect caps) |
| `screens/*` + `components/*` | `:feature:*` + `designsystem` | tab labels Front/Index/Crates/Wire, tab bar 2px ink top border + navdot 5×5; all testIDs preserved (`track-row`, `mini-player`, `player-queue-btn`, `shelf-card`, `tab-*`, `search-input`, …); lazy screens → navigation-compose lazy route loading + ScreenSkeleton; Player = full-screen modal; parallax clamp(scroll·0.15, ±20px) viewability-gated; per-screen contracts in INVARIANTS.md §F |

## 3. Media3 audio architecture (Wave 5 core)

```
PlaybackService : MediaSessionService
 ├─ MediaSession(sessionActivity=MainActivity, player=CrossfadePlayerFacade)
 ├─ CrossfadePlayerFacade : ForwardingPlayer  ← unified position/queue/state for the session
 │    ├─ playerA: ExoPlayer (RenderersFactory with DspChain: GainProcessor → FftTapProcessor)
 │    └─ playerB: ExoPlayer (same chain)          ← crossfade ramps volumes A→B
 ├─ DspChain (BaseAudioProcessor[])
 │    ├─ GainProcessor   ← replayGain/album-gain factor + brick-wall limiter
 │    └─ FftTapProcessor ← PCM tap: 2048-sample window → real FFT → 24 mel-ish bands → StateFlow
 ├─ ResolvingDataSource.Factory ← per-load stale-URL re-resolve (saavn refresh / YT ladder)
 ├─ SimpleCache(LruCacheEvictor(256MB)) ← progressive cache, app-private
 └─ VolumeBus (compose smartVolume × replayGain... via gain stage × active fade; sleep>focus>crossfade)
```

Behavior parity anchors: gapless on same-source queues; crossfade only in final N seconds (cosine);
`PlaybackError` → resolve → `load()` → `play()` else `skipToNext()`; queue-end → MINDBEAT radio v2
(background-service-owned); process death → `ContinuePlayback` semantics + persisted queue restore
(engine-first, quiet restore, one-shot activeId handoff).

## 4. Persistence architecture (Wave 2)

Two Room databases (separate files, WAL, `synchronous=NORMAL`):
- `mindbeat.db`: `events` (indexed trackId/type/session — the three Wave-A indexes), `listens`,
  `sessions`, `kv`, `historical_summary`; compaction fold = one Room `withTransaction`:
  upsert days → set kv watermark LAST → delete raws (the atomicity lock).
- `appcontent.db`: `song_stories`, `bookmarks`, `memory_tags`, `session_snapshots`,
  `personal_notes_fts` (FTS5, `UNINDEXED(entry_key)`, delete-then-insert upsert, `ORDER BY rank`,
  snippet radius 12, LIKE fallback, one-time backfill).
- DataStore (`tsf.*` keys verbatim) with a serialized mutation channel (mirrors `writeChain`).
- Downloads: OkHttp stream → `filesDir/tsf-downloads/<safeName>.m4a` + index; verify-200, delete-on-
  fail, prune-missing.

## 5. Test architecture

- **Lock-test porting rule**: every entry in `INVARIANTS.md` maps to a named JUnit test in the owning
  module; test names carry the source lock ID (`@DisplayName("waveb_b1: missing loudness ⇒ 0 dB")`).
- Fixtures reuse: `tests/ai/corpus.ts` prompts → `corpus.json` in `:core:testing` resources; the
  search fixtures (`tests/fixtures` where portable) are copied verbatim.
- JVM-first: `:core:mindbeat`, `:core:search`, `:core:model`, network math run as plain JUnit +
  Robolectric only where Android APIs are touched; Turbine for StateFlow; MockWebServer for the
  four providers; seeded-rng determinism tests everywhere `Random()` is banned.
- Perf budgets (JVM CI): decide() p95 <150ms (500→12), profile rebuild <3000ms, ledger amortized
  <10ms, S0 p95 <8ms, lexicon restore <40ms, cache-hit <15ms — the same bars as `perf.test.ts`,
  measured via repeated-run timing harness; on-device p95 measured at W6 with
  macrobenchmark (optional final wave per brief).
- CI = the only green that counts: `android-kotlin.yml` runs `testDebugUnitTest` + `assembleDebug`
  on every push; release + apksigner verify + artifact upload + (on `v6*` tags) GitHub Release.

## 6. Wave schedule & gates

| Wave | Scope | Definition of done (gate) | Critic audit focus |
|---|---|---|---|
| 1 | Root Gradle scaffold (settings, catalog, wrapper 9.9.4), `:app` shell (MainActivity + PULSE Theme + nav skeleton), `:core:model`, `:core:designsystem` (tokens/typography/Brutal/windowing), `:core:testing`, `android-kotlin.yml` | CI green: build + designsystem/model lock tests (windowing literals, token table, BoundedMap, safety regexes) | Are tokens byte-identical? Any invented API? CI actually ran? |
| 2 | `:core:database` (both schemas + FTS5 + DataStore + atomic fold) and `:core:network` (4 clients + cipher cache + PO bridge + kill-switch + safety + dedup) with MockWebServer tests | CI green: ledger-atomicity, sqlite-index, queue-persistence (schema half), cipher-cache, relabel, B1-B8 suites | Atomicity is real (transaction, watermark last)? Kill-switch isolation airtight? No fabricated JSON shapes? |
| 3 | `:core:search` full pipeline + lexicon assets + prefetch + pager | CI green: plan/lexicon/rank/rescue/paging/vibe/sig-e2e/youtube lock suites with original fixtures | Closed reason codes? Honest zero-states? Did-you-mean never auto-applied? |
| 4 | `:core:mindbeat` (constants first) + bandit + baked assets + surfaces + facade | CI green: ledger/profile/session/decision/bandit/gauntlet-r2/weekly/similarity/lyric-mood/perf suites | Doc-vs-code divergences honored (code wins)? Determinism (no Random())? Budgets measured, not asserted? |
| 5 | `:core:audio` complete Media3 stack + queue engine + persistence wiring + downloads | CI green: crossfade/gain/bus/visualizer/karaoke/haptics/prewarm/sleep/focus/spreadShuffle/bookmarks suites (Robolectric for service wiring); smoke APK install+launch in CI | Single-owner law? Stale-URL both layers? Bus precedence? Honest fallbacks? |
| 6 | All `:feature:*` screens + MiniPlayer + queue sheet + palette aura + adaptive layouts | CI green: Compose UI tests at 390/840/1280dp; palette/windowing/cinema/parallax/mock-surface locks; screenshot parity vs token contracts | testIDs all present? Reduce-motion + data-saver gates live? No Material-default leakage (radius/blur)? |
| 7 | Red-team audit → fixes at root → signed release | Every audit item in §7 executed with evidence; zero unresolved; `v6.0.0` tag → Release published with APK + verification report | Try to break: expired CDN, mid-stream loss, kill-switched sources, malformed JSON/HTML, rapid skips, process death, empty states, Hinglish typos, dup clustering, low-mem, tablet resize |

## 7. Wave 7 red-team checklist (from the brief, expanded with repo-specific failure classes)

1. Expired/rot CDN URLs (saavn 6h, googlevideo 6h→5.5h cache) — recovery at both layers.
2. Mid-stream network loss — player error path, prewarm gates, kill-switch cooldowns.
3. Supplemental source hard-down — SC4 force-disabled end-to-end green; zero YT calls after trip.
4. Malformed JSON (junk prefix, HTML instead of JSON, `null` bodies, corrupt KV entries).
5. Rapid track skips — debounce coalescing, single-owner grading, prewarm LRU pressure, haptic beat throttle.
6. Background process death → queue restore (engine-first, quiet, one-shot handoff, 24h TTL).
7. Empty search/honest zero-states + Hinglish typos (`arjit`, `fya`, `kyun nahi`, `dosanjaa`).
8. Duplicate clustering (Zalima ×6, count-twins ±1000, Bandhu ≠ Tum Hi Ho).
9. Low-memory + tablet/foldable resize (windowing remeasure, no letterbox, grid reflow).
10. Backward wall clock (caps rest at cap, bandit Δt≤0 no-op) + NaN/garbage gain (→1.0, no poison).

## 8. Conventions

- Kotlin style: explicit types on public APIs, `internal` by default, one file per TS source where
  practical (traceability), KDoc referencing the TS origin (`// port of src/player/crossfade.ts`).
- Every magic number lands in the owning constants object with the TS constant name — house law ④.
- Commits: conventional, one wave step per commit, pushed to `native-kotlin-compose` as the
  checkpoint; tags only at ship gates.
- The RN tree on `main` is never modified by this port; the native tree lives in `native/` root
  (Gradle project) added in Wave 1, keeping repo history single.
