# What's Not Built — TSF Music Native Android Port (`v6.0.0`)

Branch: `native-kotlin-compose` · Spec source of truth: `TSF-MUSIC` v5.3.0 (`main` @ `f3e8f09`)
Canonical docs: `docs/native-port/WAVE0-REPORT.md` · `docs/native-port/PORT_PLAN.md` · `docs/native-port/INVARIANTS.md`

**Rule:** Mark `[x]` ONLY when real Kotlin code AND passing Gradle JUnit/Compose tests exist in CI. Zero stubs, zero `TODO`s, zero mocks in shipped paths.

---

## Wave Status Summary

- [x] **Wave 0 — Reconnaissance & Spec Freeze** (`docs/native-port/{WAVE0-REPORT,PORT_PLAN,INVARIANTS}.md` — 220 verified invariants)
- [ ] **Wave 1 — Gradle Scaffold, Version Catalog, CI & PULSE Design System** (`native/`, `:app`, `:core:model`, `:core:designsystem`, `:core:testing`, `android-kotlin.yml` green, KSP 2.3.16 ↔ Kotlin 2.5.0 verified)
- [ ] **Wave 2 — Persistence (`:core:database`) & Multi-Source Network (`:core:network`)** (Room `mindbeat.db` + `appcontent.db`, FTS5, DataStore, 4 API clients, cipher cache, PO-token bridge, kill-switch, safety — **59 invariants: A1–A47, E1–E12**)
- [ ] **Wave 3 — 6-Stage Search Engine (`:core:search`)** (S0–S5, SymSpell Hinglish lexicon, rescue ladder, dedup, LRCLIB lyric match, closed reason codes — **27 invariants: B1–B27**)
- [ ] **Wave 4 — On-Device MINDBEAT Intelligence (`:core:mindbeat`)** (L1–L6, bandit, baked assets, all surfaces, JVM perf budgets p95 ≤150 ms — **50 invariants: C1–C50**)
- [ ] **Wave 5 — Media3 Audio Engine & Native DSP (`:core:audio`)** (`MediaSessionService`, dual-ExoPlayer crossfade, native Gain/Limiter `BaseAudioProcessor`, 2048-pt FFT `AudioProcessor`, `ResolvingDataSource` stale-URL recovery, `SimpleCache`, downloads, queue persistence, sleep/focus, haptics — **44 invariants: D1–D44**)
- [ ] **Wave 6 — Full PULSE Compose UI (`:feature:*`) & Dynamic Artwork Aura** (All 12 screens, MiniPlayer, queue sheet, 4096-bucket palette engine + Coil 3, `WindowSizeClass` phone/foldable/tablet layouts — **32 invariants: F1–F32**)
- [ ] **Wave 7 — Adversarial Red-Team Audit & Signed `v6.0.0` Release** (All 10 red-team failure classes + **8 cross-cutting laws: G1–G8**, signed release APK verified with `apksigner`)

---

## Exact Invariant Progress (0 / 220 verified in Kotlin)

| Slice | Module(s) | Done / Total | Status |
|---|---|---|---|
| `A1–A47` | `:core:network`, `:core:model` | 0 / 47 | Not started |
| `B1–B27` | `:core:search` | 0 / 27 | Not started |
| `C1–C50` | `:core:mindbeat` | 0 / 50 | Not started |
| `D1–D44` | `:core:audio` | 0 / 44 | Not started |
| `E1–E12` | `:core:database` | 0 / 12 | Not started |
| `F1–F32` | `:core:designsystem`, `:feature:*` | 0 / 32 | Not started |
| `G1–G8` | Cross-cutting system laws | 0 / 8 | Not started |
