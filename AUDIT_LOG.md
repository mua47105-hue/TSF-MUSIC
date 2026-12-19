# Audit Log — TSF Music Native Android Port

## 2026-12-19 — Adversarial Critic Audit (`native-kotlin-compose` @ `2f31996`)

**Auditor posture:** brutal adversarial Android QA / architecture critic. Audit-only pass — no production/test code changed; only `WHATS_NOT_BUILT.md`, `HANDOFF.md`, and this log are committed. Existing open issues before this pass: none (closed #1/#2 were Builder WIP blockers and remain closed). No issue was closed by this audit; no listed defect was fixed yet.

### Commands run

- `cd native && ./gradlew testDebugUnitTest assembleDebug --no-daemon --stacktrace` → **BUILD SUCCESSFUL** (exit 0, 97 tasks). One compiler warning:
  `native/core/network/src/main/kotlin/com/tsf/music/core/network/FetchWithTimeout.kt:135:35 Unnecessary safe call on a receiver of non-null type 'ResponseBody'`
- JUnit XML: **149 passed / 149 total**, 0 failed, 0 skipped across 28 XML reports (`:core:network` 87, `:core:database` 19, `:core:model` 20, `:core:designsystem` 14, `:app` 8, `:core:testing` 1).
- `python3 .github/scripts/verify_invariants.py` → exit 0, `PASS (0 stubs, 0 forbidden RNG)`, script telemetry `71 / 220` (`A:47/47 · B:1/27 · C:2/50 · D:0/44 · E:12/12 · F:7/32 · G:2/8`).
- Verified the green build does not validate Wave 2 as an Android product: `:core:network` and `:core:database` are `kotlin.jvm` modules, and `native/app/build.gradle.kts:47-49` depends only on `:core:model` + `:core:designsystem`. No network/database code is in the APK; `:core:database` uses desktop `sqlite-jdbc` (`SqliteSupport.kt:30`), not Room/Android SQLite. Room/DataStore catalog entries are unused.

### Truthful invariant reconciliation (manual audit correction)

`verify_invariants.py:128-132` credits any passing test whose classname/display name matches `[A-G]\d+`. It therefore still reports `71 / 220` after manual reverts because test display names still contain the IDs. It also falsely credits **C3** from `MindbeatVocabularyTest.kt:86` (`@DisplayName("C3/C1 support: reasonLine() fixed lines for all 9 decision codes")`): C3 requires blame splits (`src/ai/core/constants.ts:25-33`), and `grep -rni "blame" native --include=*.kt` returns zero hits. The script's own verified ID list contains `C3` despite no blame-split Kotlin code.

**Manual corrected telemetry: `60 / 220` (`A:45/47 · B:1/27 · C:1/50 · D:0/44 · E:5/12 · F:7/32 · G:1/8`).**

| Reverted / uncounted ID | Reason (evidence) | Issue |
|---|---|---|
| `A33` | No WebView host or BotGuard minter JS in `native/` (`YtPoToken.kt:14` claims it lives in `:app`; none exists). `NetworkConstantsTest.kt:28-53` only asserts constants/config; no bridge tests. `YtPoToken.kt:85-94,110-118` catch `Throwable` swallowing cancellation. | #5 |
| `A47` | Boot refresh not wired (no player exists; no main caller of `refreshNetworkKind(force=true)`). `ImagePrewarm.kt:75` `nativePrefetch = false` stub; `:142-144` comment-only silent catch; `NetworkKindAndCopyTest.kt:71` vacuous state assertion. | #9 |
| `E1` | `MindbeatSchemaTest.kt:38-63` never runs `EXPLAIN`/asserts `USING INDEX`, never asserts kv-flag-before-`sqlite_master` probe order; `e1DegradedIsObservable` lines 65-77 calls `DatabaseRuntime.degraded` directly instead of inducing migration failure. | #10 |
| `E3` | `AppContentSchemaTest.kt:89-107` drops FTS table after open and executes hardcoded LIKE SQL, never calling `noteSearch` degraded path; 1000-note `<10ms` budget and index sync on eviction untested. | #10 |
| `E4` | `StoreKeys.kt:8-54` only key/default literals; no favorites/recents/playlists/caches/settings store operations. Also real parity bug: `StoreDefaults.hapticGenreMode` accepts `"on"` instead of TS `"uniform"` (`StoreKeys.kt:47`, TS `src/storage/store.ts:433-436`; test locks wrong `"on"` at `StoreKeysTest.kt:67`). | #4, #7 |
| `E5` | `ContentServicesTest.kt:84-96` is sequential only; no concurrency/rapid-tap serialization test; only stories eviction covered. | #10 |
| `E8` | `ContentServicesTest.kt:78-80` `assertTrue(svc.count() <= 500)` after ~51 rows is tautological; global 500 FIFO cap and note-120 cap untested. | #10 |
| `E9` | `Downloads.kt:6-23` lacks `downloadTrack` resumable/status-200/delete-on-failure/index-only-on-success and `deleteDownload`; `DownloadsTest.kt:23-44` only naming/pruning. | #6 |
| `E12` | `StoreKeys.kt` has no `SEEN_KEY` (`src/components/WhatsNewDialog.tsx:19-20` requires `tsf.whatsNew.v5_3_0`); no app-facing content facade (`AppContentDb` public raw access; `:app` references no database); `ContentServicesTest.kt:98-114` only snapshot caps/row shape. | #8 |
| `G8` | Named tests only cover best-effort observer reporting, one test ends `assertTrue(true)` (`BestEffortFailureTest.kt:65`); no defensive-parse clauses. Anti-cheat gate misses comment-only catches (`ImagePrewarm.kt:142-144`, `FetchWithTimeout.kt:60-65`) and `nativePrefetch = false` stub; gate's `PASS (0 stubs)` is overstated. | #11 |

**Kept but caveated:**
- `A21` stays counted: kill-switch latch/reset is tested (`YoutubeNetworkTest.kt:29-49`), `ytResolveStream` disabled gate is tested (`YtVerdictTest.kt:165-174`), and disabled YouTube search calls are checked (`SearchGateTest.kt:445-458`). However the explicit `ytSearchMusicMore ⇒ {tracks:[], error:true}` gate (`Youtube.kt:666`) has no direct test — tracked in #11.
- `F31` stays counted: manifest policy assertions are real; `ManifestWindowPolicyTest.kt:80` `assertEquals(2.6, "2.6".toDouble())` is a tautology — tracked in #11.
- `E2`/`E6`/`E7`/`E10`/`E11` stay counted, but E2 schema test does not assert `session_snapshots` columns nor FTS/index column definitions — tracked in #11.

### Audit issues filed (deduplicated; all labeled `opencode-builder` + severity)

| # | Severity | Title |
|---|---|---|
| 3 | `P0-blocker` | Wave 2 network/database are pure-JVM, unwired from `:app`, and `sqlite-jdbc` cannot ship on Android (`Room`/`DataStore` claims false) |
| 4 | `P1-bug` | E4 haptic genre parser accepts `"on"` instead of TS `"uniform"` and test locks wrong value |
| 5 | `P1-bug` | A33 PO-token bridge lacks WebView host/minter, test only pins constants, `catch(Throwable)` swallows cancellation |
| 6 | `P1-bug` | E9 download lifecycle missing (`downloadTrack`/`deleteDownload`/resumable/status-200/index-on-success) |
| 7 | `P1-bug` | E4 store operations missing — only key/default literals exist |
| 8 | `P1-bug` | E12 missing `SEEN_KEY v5_3_0` and content-table facade isolation |
| 9 | `P1-bug` | A47 player boot refresh not wired; `nativePrefetch` false stub; failures silently swallowed |
| 10 | `P1-bug` | E1/E3/E5/E8 lock tests weak/fake and do not exercise claimed clauses |
| 11 | `P1-bug` | G8/anti-cheat claims false: vacuous assertions, comment-only catch/stub bypass, C3 ID inflation + A21/E2/F31 test gaps |
| 12 | `P2-gap` | `FetchWithTimeout` warning + detached `CoroutineScope` launch + comment-only catch |
| 13 | `P2-gap` | Layering inversion: `:core:database` depends on `:core:network` for caps and `recordingKey` |

### Additional quality findings

- **Persistence/runtime blocker:** at audited commit `2f31996`, `WHATS_NOT_BUILT.md:24` claimed "Room `mindbeat.db` + `appcontent.db`, FTS5, DataStore" and Wave 2 COMPLETE. Reality: pure-JVM `kotlin.jvm` modules, desktop `sqlite-jdbc`, unused `datastore-preferences-core`/`okhttp` in `:core:database`, unused Room catalog entries, and `:app` depends only on `:core:model` + `:core:designsystem`. The previous `HANDOFF.md:13` admitted `sqlite-jdbc` not Room. This is the top blocker (#3).
- **Layering:** `:core:database` depends on `:core:network` (`native/core/database/build.gradle.kts:11`) for storage/UI caps in `NetworkConstants.kt:22-54` and `recordingKey` (`AppContentDb.kt:146`); `NetworkRuntime.kt:31-33` expects app DataStore cipher persistence, risking a cycle (#13).
- **Anti-cheat gate weakness:** `.github/scripts/verify_invariants.py:97` only matches `catch (...) { }` with no comment; comment-only catch and trivial `= false` stubs pass. Gate scans only `native/**/src/main/**/*.kt`; `TODO(` regex misses `TODO:`/`FIXME`. Dashboard auto-update by test-name IDs will overwrite the manual 60/220 telemetry back to 71/220 until tests/gate/counting are fixed — documented in `WHATS_NOT_BUILT.md` and `HANDOFF.md`.
- **Test hygiene:** vacuous/tautological assertions at `BestEffortFailureTest.kt:65`, `ManifestWindowPolicyTest.kt:80`, `ContentServicesTest.kt:80`, `NetworkKindAndCopyTest.kt:71`; weak/fake clauses as listed above (#10, #11).
- **Build warning:** `FetchWithTimeout.kt:135:35` unnecessary safe call; detached `CoroutineScope(Dispatchers.IO).launch` at `:229` and comment-only catch at `:60-65` (#12).
