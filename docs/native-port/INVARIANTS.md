# Native Port Invariant Checklist (Wave 0 spec freeze)

The acceptance-test corpus for the Kotlin port. Every line is a locked behavior extracted from the
v5.3.0 source and its lock tests; each becomes a named JUnit test in the owning module. Where docs
and code disagree, **code is truth** (divergence list in `WAVE0-REPORT.md` §5).

Naming: `A*=network/safety · B*=search · C*=MINDBEAT · D*=player/audio · E*=storage · F*=UI/design · G*=system laws`.

---

## A · Network & content safety (`:core:network`, `:core:model`)

**Fetch discipline (src/api/fetchWithTimeout.ts; fix_v521_waveA FIX-A4/A5)**
- A1 · Already-aborted signal ⇒ reject `'aborted before start'` **without opening a request**; outer abort settles the caller instantly; a hung fetch ignoring abort still settles within budget (settle-once latch).
- A2 · Timeout rejects `provider fetch timeout after 10000ms` (`PROVIDER_FETCH_TIMEOUT_MS = 10_000`, constants.ts:1158). No bare `await fetch` in any provider — all through FetchWithTimeout.

**JioSaavn client (src/api/saavn.ts)**
- A3 · Junk-prefixed JSON recovery: slice response from earlier of first `{` or `[`; neither ⇒ throw `'saavn: no json'` (never a parse crash).
- A4 · `decryptMediaUrl`: DES-ECB, PKCS7, fixed 8-char key literal, base64 ciphertext; null on error or non-`http` result.
- A5 · Stream URL ladder: `localUri` → decrypted → `previewUrl`; **320-upgrade only when `has320 !== false` AND data-saver OFF** (`_96/_160.mp4 → _320.mp4`); data-saver keeps native bitrate.
- A6 · `refreshStreamUrl`: `song.getDetails` by saavnId → re-decrypt → re-upgrade; catch ⇒ null.
- A7 · Row mapping: requires id + `encrypted_media_url` else row dropped; artist = joined `primary_artists` (fallback chain primary[0] → subtitle → `'Unknown artist'`); explicit flag truthy set `'1',1,true,'true'`; `previewOnly=false`; artwork 150/50→500 + `http:`→`https:`.
- A8 · `searchSaavn` maps, drops nulls, `dedupeRecordings`; search results KEEP explicit rows ("E" badge = user intent).
- A9 · `searchHasMore`: stop when received ≤0; continue only if `fresh ≥ ceil(received/4)` (≥25% new).
- A10 · `mergeUniqueTracks`: order-preserving merge; drops seen ids, then same recording-key rows (intra-page ~7% overlap); idempotent no-op if nothing fresh.
- A11 · Charts: non-array ⇒ `[]`; slice 6; trending = first chart with **≥5 post-dedup rows**, catch falls to next chart, all-fail ⇒ `[]`.
- A12 · Homepage feed memoized **forever** after first success (module memo).
- A13 · `getAlbumTracks` 3-step never-throw ladder (album details → ≤3 title-search candidates → rows matching album_id/normalized title); `/sample trailer/i` rows filtered; every step deduped.
- A14 · Artist catalog: search n=40, matched pool if ≥3, top albums ≤12, playlists ≤3; expand() one-shot, returns only if LONGER than quick list (never shrinks); no artistId ⇒ honest fallback (clean matched/seed, empty albums).
- A15 · `primaryArtistName`: decode entities → split `' feat'`/`' ft.'`/`,` → first → trim.
- A16 · Autocomplete uses `query=` param (not `q`); sections sliced 6/4/4/4; rows need id+title+type.

**iTunes (src/api/itunes.ts)**
- A17 · Only rows with `previewUrl`; id `itunes-<trackId>`; artwork `100x100bb`→`600x600bb`; **`duration:30, previewOnly:true` (honest 30-second preview)**; `genre = primaryGenreName`; `!res.ok` ⇒ `[]`; abort honored end-to-end.

**LRCLIB (src/api/lrclib.ts)**
- A18 · LRU-100; hit TTL 30min / null-tombstone 60s; 5s timeout; custom UA `TSF-Music/3.3 (…)`; two-shot fetch (`track_name+artist_name` then free-form `q`), first row only, plain+synced from same row; `!res.ok` ⇒ next shot.
- A19 · Aborted calls **never write the cache**; in-flight slot always cleared (guard chain).
- A20 · Fragment search: <4 chars ⇒ null; top-8 rows; token membership ≥0.7 (tokens ≥3 chars); negative results cached; origin cache LRU-30; never throws.

**YouTube supplemental (src/api/youtube.ts; fix_v521_waveB FIX-B7/B8, r8_locks)**
- A21 · Kill switch: 3 consecutive systemic failures ⇒ soft-disable 1h, counter resets (fresh 3-strike window after cooldown); gated BEFORE any request (`ytSearchMusicMore` ⇒ `{tracks:[], error:true}`, `ytResolveStream` ⇒ `{ok:false, reason:'disabled'}`).
- A22 · Verdict classes: LOGIN_REQUIRED = wall (counts); UNPLAYABLE/OK-no-audio = video verdict (**never counts toward the switch**); transport throw = network failure. **B8: mixed wall+video verdict is NEUTRAL** — success must not fire after an observed wall. Walls-only ⇒ failure+`bot-walled`; all-threw ⇒ failure+`network`; video-only ⇒ success+`no-audio`.
- A23 · Per-client cooldown 10min latched on LOGIN_REQUIRED/UNPLAYABLE; skipped rungs recorded in the diagnostics trail.
- A24 · Stream cache: LRU-100, expiry = save+5.5h; `ytRefreshStream` deletes entry first; RAM cipher cache → KV cache → bounded fetch `https://www.youtube.com<jsPath>`.
- A25 · Search: songs-filter + general probes in parallel; one params-rotation retry; merge order songs → general-songs → videos (only `0 < duration ≤ 15min`); dedupe by youtubeId then recordingKey + reconcile; continuation kept only if `songsParsed ≥ 18 || merged ≥ min(limit,20)`; `musicCardShelfRenderer` (lo-fi pollutant card) never collected.
- A26 · `parseHumanCount`: `6.2M→6.2e6`, `93K→93000`, `lakh→1e5`, `crore→1e7`.
- A27 · `pickAudio` chain: itag 140 (AAC m4a) → highest-bitrate `audio/mp4` → `audio/webm` → any; no audio ⇒ next rung.
- A28 · Continuation transport failure ⇒ `error:true`, caller **keeps the token** (blip ≠ end-of-catalog); page-2 flipped-credit rows deduped, never render.

**Cipher cache (src/api/ytCipherCache.ts; waveA_a2)**
- A29 · Key = `tsf.ytCipher.<FNV-1a(jsPath)>` (32-bit FNV-1a, deterministic); TTL 6h; entry pinned to ITS build (`entry.jsPath !== jsPath` ⇒ null).
- A30 · Tamper gate: `bodyHash = FNV-1a(body)`; mismatch ⇒ null — **a tampered body never reaches eval** (FIX-D6).
- A31 · Corrupt JSON/`'null'`/empty ⇒ null, never throws; expired (≥6h) ⇒ null ⇒ fresh fetch; RAM-drained second boot with KV alive ⇒ **zero** new base.js fetches, byte-identical URL.
- A32 · Save is best-effort (wrapped, never blocks resolution); lazy storage require (nothing on cold import graph); `clearYtCaches` drains RAM + streams + client health, **KV cipher cache survives by design**; TTL literal lives in constants (law ④).

**PO-token bridge (src/api/ytPoToken.tsx; fix_v521_waveD FIX-D7)**
- A33 · WebView 1×1 hidden, origin allowlist exactly `['https://www.youtube.com','https://youtube.com','https://jnn-pa.googleapis.com']`, multiple windows OFF; session pair 11h; mint single-flight; session request 20s / player pot 12s timeouts; token ≥16 chars; any failure ⇒ null provider (requests go tokenless); poisoned VM ⇒ full reload.

**Artist photos (src/api/artists.ts; fix_v521_waveB FIX-B2)**
- A34 · Sanitizer: host must be exactly `https://c.saavncdn.com/` AND contain `/artists/` AND not contain `artist-default`/`share-image`; 150/50 → 500×500 upgrade; else `''` (initials fallback in UI). Photo caches both LRU-300; negative results cached as real.

**Endless feed (src/api/feed.ts)**
- A35 · Alternating songs(14)/albums(12) batches; ladder ×3 passes max; **a throwing fetch = `'retry'` row, never advances cursor, never burns budget**; `failures ≥ 2` ⇒ retry row; songs deduped id + recordingKey + title-bucket ledger; albums id-only; songs always `filterClean`d; page size 30.

**Aggregation & SIG gate (src/api/music.ts)**
- A36 · `searchMusic` legacy: saavn first; **≥8 rows ⇒ return them**; else merge iTunes deduped `title|artist`; `degraded = saavn empty && itunes non-empty`.
- A37 · `searchMusicV2`: S1 cache-first <15ms; lyric plans fire LRCLIB fragment probe in parallel; SIG gate for `artist_title`/`entity_title` (rescued row re-injected at rank 1 if clustering dropped it); fragment memory `YOUR_PAST_CLICK +1.5`; origin boost `LYRIC_MATCH +2.5`.
- A38 · Honest-zero: `tracks=[]` unless `queryMatch ≥ 0.34` OR artist-axis hit (credit starts with the ≥3-char normalized query); `degraded = non-empty && all iTunes`.
- A39 · S4 relaxation only when thin (<3 rows), never after rescue, ≤2 rungs, 1500ms deadline; aborted generations never poison the 10-min results cache.

**Recording dedup (src/api/recording.ts; r8_locks)**
- A40 · `recordingKey = normTitle|normSeg(primaryArtist)`; attribution noise (`(From "…")`, feat/ft/with/ost) stripped but Lofi/Remix/Live/Slowed/Cover words KEPT (so versions stay distinct); cap 80 chars.
- A41 · `sameCredits`: nested-set both directions; **singleton guard** (smaller {X} must equal the larger row's PRIMARY credit — featured-artist re-lists stay separate).
- A42 · `countTwins`: both playCounts ≥100,000 AND |Δ| ≤ 1000 ⇒ same platform-wide counter ⇒ collapse.
- A43 · `reconcileRecordings`: order-preserving, idempotent, runs at EVERY merge point (saavn search/albums/artist/trending, YT search + pages, feed bucket ledger); Zalima ×6 ids → 1 row; page-2 flipped-credit rows never render.

**Safety (src/safety.ts)**
- A44 · Two layers: provider explicit flag + blocklist; entries ≥3 chars, left-boundary regex `(^|[^a-z])term`, prefix-matching right side; compact-dodge second pass (strip non a-z, substring stems `fuck/bhosdi/madarchod/behenchod/chutiy/randi/gandu`).
- A45 · **Search keeps explicit rows (badge)**; every algorithmic surface (shelves, mixes, radio, shuffle, AI playlists, feed songs) MUST pass `isClean`/`filterClean`; collections gate via `collectionIsClean`.

**Honesty & relabel (fix_a_relabel_locks)**
- A46 · Never claim `≤30% unheard`; the true claim is `≤30% freshly added rows`; resume toast says `MOSTLY YOUR SESSION`; `freshShare = 0.3` literal; short-spine cap `floor(seeds×3/7)` keeps ≤30% fresh at every size.

**Network mapping (fix_b3_network_mapping_locks)**
- A47 · WIFI→wifi; CELLULAR and MOBILE alias→cellular; NONE→none; unknown→`'unknown'` (**never fabricated wifi**); transient state failure keeps last-known kind; throttle pinned `30_000ms`; boot refresh wired in the player.

## B · Search engine S0–S5 (`:core:search`)

**Normalization & plan (normalize.ts, plan.ts; search_plan.test, search_rescue.test, search_rank.test)**
- B1 · Fold chain NFC→lower→NFD diacritic strip→NFC→punctuation strip (keeps in-word `'` and `-`)→whitespace collapse; Devanagari `\u0900-\u097f` passes untouched.
- B2 · Hinglish folds (locked): `kyun nahi → kyu nahi`; hai/hain/hein→hai; hoon/hun→hu; nahi/naheen/nahin/nai→nahi; tum/thum/tho→tum; faya/faaya→faya; pyar→pyaar; gaane/gane→gaana; songs→song.
- B3 · TYPE_WORDS / CONNECTOR_WORDS sets as shipped; connectors stripped from title side and all probes, kept in raw.
- B4 · Intent classifier ordered rules → kinds `browse|vibe|lyric_fragment|artist_title|entity_artist|entity_title`; **a single real word is `entity_title`, never browse**; artist match is word-boundary guarded (`badshah` ≠ `badshaholic`).
- B5 · Orthographic variants ≤2, only for title kinds with ≤4 title tokens, known-correct titles produce none (`chaiye↔chahiye` symmetric, `kesariya` → none).
- B6 · Lyric windows: ≤2 non-overlapping 3-grams; idfish scoring (`TYPE 0.1 / ≤2ch 0.4 / 3ch 1.0 / ≤5ch 1.6 / else 2.2+min(1.2,(len−5)·0.2)`); `kyun nahi` window contains `bin` (mid-phrase bias 0.35).

**Lexicon (lexicon.ts; search_lexicon.test)**
- B7 · SymSpell deletes-only ≤2 edits, ≤5000 terms; deletes precomputed (≤2-char strings not shrunk); whole phrase + words ≥3 chars indexed; curated freq 2, recent searches (≤12) freq 5.
- B8 · Corrections: `arjit→arijit`, `fya→faya`, `dosanjaa→dosanjh`; distance-3 garbage ⇒ null; known terms never corrected; <3 chars skipped; recents outrank curated; tie = min distance → max freq → shortest; LRU feeder learns (`kesariyaa→kesariya`); snapshot restore <40ms, corrupt snapshot rejected; <1ms/lookup.

**Retrieve (retrieve.ts)**
- B9 · Probe composition per kind; hard cap 4 unique probes (≤3 lyric); corrected string rides as an extra probe, **never auto-applied**; LRU-200 result cache @10min; in-flight dedupe by cacheKey; one abort per generation; autocomplete + topQuery concurrent (wall = max, not sum); iTunes top-up only if merged <8; top-10 rows feed the lexicon.

**Verify (verify.ts; search_rank.test S5, R-S5)**
- B10 · Cross-pool id-dedupe keeps best poolRank; dual-pool membership recorded.
- B11 · `reconcileRecordings` organic-first, rescue-aware (**a rescued row never evicts its playable organic twin — FIX-B5**); original order restored.
- B12 · Version clustering: `clusterKey` strips version/feat/cover words; union-find over artist surname overlap; best = poolRank → playCount → year asc; `versionCount` attached; `Tum Hi Ho` ≠ `Tum Hi Ho Bandhu` (Bandhu token survives); 3 duplicate releases collapse to 1.
- B13 · Lyric V1 snippetEcho = fraction of fragment tokens (≥3 chars) in snippet+title; V2: LRCLIB top-3 clusters, **≥70% of distinctive tokens present as WORDS** (`ram` ≠ `dramatic`); matched line = max token line; non-throwing, after-paint; V2 verdict ⇒ rank 1 + `LYRIC_MATCH`.

**Rank (rank.ts)**
- B14 · Exact formula: `score = 3.0·providerRank(0.91^poolRank, floor 0.15) + 2.5·queryMatch·(0.55+0.45·titlePrecision) + 2.0·artistMatch + 1.0·personalization + 1.2·engagement + 0.5·quality + lyricBonus(2.0·V2+1.0·V1) + vibeBonus`.
- B15 · `artistMatch` prefix-only word-boundary (honorifics OK, suffix junk rejects: `Atif Aslam BD` ✗); `titlePrecision` punishes title-stuffing; muted artist ⇒ personalization −0.5.
- B16 · Disambiguation override: artist-token rows set a cap; `am=0` rows capped below; artist-matching-but-title-zero rows below every title-matching row; rescue promotion `+0.75` when `rescued && qm ≥ 0.5`; sort score desc → trackId asc (deterministic).
- B17 · Reason codes (closed, 5): `MATCHES_SEARCH` (both axes when artist named), `LYRIC_MATCH`, `YOU_LISTEN`, `YOUR_PAST_CLICK`, `PROVIDER_TOP` — fixed lines, no invention.
- B18 · Vibe bonus ≤0.5·(1−|energy−target|) organic rows only, never on lyric plans; targets PEAK 0.85/FLOW 0.7/WIND_DOWN 0.2; PEAK bonus flips high-energy twin (>0.3 gap), WIND_DOWN flips calm.

**Rescue / recover / learn / seatbelt / prefetch / pager**
- B19 · Rescue ladder R0 youtube → R1 itunes → R3 variant → R2 album; first rung with ≥1 verified row wins; 3000ms deadline; never throws; rescueRung labels rows.
- B20 · `AUTHORITY_FLOOR = 250_000` for title-only rescue rows (iTunes exempt; known-small playCount = hard reject); `bestFirst` demotes edit-class titles (slowed/reverb/lofi/remix/nightcore/8d/sped up/unplugged/cover/karaoke/instrumental/tribute/reaction), song-kind before video.
- B21 · SIG-UNMET = artist_title with no row `am≥1 && qm≥0.5`; verifyRescueRow title ≥0.5 + artist containment; `O'Meri Laila` rejected; `madhuri dixit` ≠ mad (word-boundary).
- B22 · Recover rungs (thin <3): dropRarest → stripTypeWords → bestFragment; ≤2 rungs ≤1500ms; else honest zero-state with did-you-mean chips.
- B23 · Learn: `SEARCH_CLICK` same normalizedQuery within 21d, `0.6·exp(−ln2·age/21d)` per click, cap 1.2; credible needs ≥30% listen ratio; kill switch ⇒ zero S5 writes; kv resolves cap 500 evict-oldest.
- B24 · Seatbelt: `late empty && prev non-empty ⇒ keep prev` (a late zero can't unsee rows); every other combination ⇒ late wins.
- B25 · Prefetch: fires ≥3 trimmed chars, parallel to 700ms debounce; runs with learning disabled + kv passthrough; one fire per query; newer aborts older; cancel on clear; cache-hit <50ms.
- B26 · ytAppend: single-flight keyed by generation; transport failure keeps token + retry note `Couldn't load more — check your connection`; honest end `That's everything YouTube found`; stale generations swallow writes.
- B27 · entity_artist never zero-wipes its own rows (artist axis IS relevance — entity_artist_zero_lock); genuine junk still ends honest-zero; `browse` cacheKey `q:|k:browse`.

## C · MINDBEAT (`:core:mindbeat`)

**Ledger L1 (ledger.ts, constants; ledger.test, gauntlet-r2 R1/R2)**
- C1 · 20 event types; surfaces closed 15-value enum; grade weights: INSTANT_REJECT −3.0, EARLY_SKIP −1.5, MID_SKIP −0.5, LATE_SKIP +0.5, COMPLETED +2.0, REPLAY_BONUS +1.0 (**effective REPLAY = 3.0**), HEART +4.0, HEART_CONTRADICT +1.0 (compensating −3 net), DOWNLOAD +2.5, NOT_FOR_ME track −4.0 / artist −1.0.
- C2 · Grading purely time/ratio: <5s INSTANT, <30s EARLY, ratio <0.75 MID, ≥0.95 COMPLETED; skipBucket decile 1..10.
- C3 · Blame splits locked: INSTANT {.4 artist,.2 track,.2 mood,.2 session}; COMPLETED {.6,.3,.1,0}; HEART {.7,.3,0,0} — numeric anchors −3.0×0.4 and +2.0×0.6 tested.
- C4 · Sessions: new after ≥30min gap; **45-min cap constant exists but is NOT enforced (parity)**; APP_BACKGROUND checkpoints, never finalizes live listen.
- C5 · Crash safety: 10s heartbeats; boot recovery rebuilds from last heartbeat, appends listen + synthetic `<id>-rc` TRACK_END **exactly once across N boots** (idempotent, R2).
- C6 · Single-owner: re-start <15s ⇒ no-op; duplicate start within 2s ⇒ skipped; dual instrumentation grades exactly ONE listen (R1); 90s/210s backgrounded transitions ⇒ exactly one MID_SKIP.
- C7 · IDs `${ts36}-${counter36 padStart 4}` string-monotonic past counter 35 (R-LOCK-1); retention 90d / ≤20,000 raw (compaction keeps newest 18,000), sessions 180d; compaction first-open-of-day.
- C8 · Fold atomicity (FIX-A1): upserts → **watermark LAST** → delete; failed upsert ⇒ raw events retained + watermark unset; success ⇒ watermark = cutoff−1 then delete; recovery commits next compaction; pre-F9 stores byte-identical.
- C9 · Fold semantics: 30-second rule (30,000ms inclusive) with MAX-not-sum heartbeats; disjoint weekly batches fold == single-pass; day split merges by SUM; no meta join ⇒ `'Unknown'` never fabricated; top-5 cap deterministic; summaries 3·365+1d.

**Profile L2 (profile.ts; profile.test, genre_capture, flow_locks)**
- C10 · Half-lives: heart 180d, artist 45d, genre 60d, language 90d, era 120d, daypartCell 30d, skipProfile 180d, coplayEdge 60d, sourceTrust 21d, banditArm 30d; `decay = w·0.5^(age/hl)` lazy at read.
- C11 · Daypart blocks 5-11/11-16/16-20/20-24/0-5; weekend +2h; after day 14 with ≥60 listens median-hour calibration ±90min clamp (applied only if ≥15min).
- C12 · Genre evidence: `w·0.3` blame + captured weight **1.1** (= 2.2×0.5) positive-only; language `w·0.4+0.2`; era `w·0.3`; mood pseudo-genres `__high_energy`(e≥.65)/`__low_energy`(e≤.35) at ×0.5·moodShare, `__positive/__melancholy` ×0.6; proxy stats only from w>0.5 listens.
- C13 · Co-play undirected `a|b` weight `decay(1,age,60)/(1+log2(playsA+playsB))`, floor 0.02, cap 5000/2000; FLOW directed same damping → cap 3000 → per-node top-8; daypart bonus ×1.25 for ≥2× repeats in one cell; self-transitions never create edges (A→B exists, B→A may not).
- C14 · Clusters: label propagation 3 iterations (groups ≥2); mood k-means k=4(<40pts)/6, 8 iterations, deterministic seeding, ≥12 listens, cells ≥3; 7 mood labels with exact energy/valence bounds.
- C15 · Corrections: Boost ×2 inside artistAffinity; Mute blocks decide+shuffle+focus; NOT_FOR_ME −1.0 artist bump + mutedTracks immediate block.
- C16 · Seeds: artist 3.0 heart-tier 180d decay anchored at first-seen (re-seeding never immortalizes); genre 2.2; `firstSessionsExplore 5`.
- C17 · Binge-then-abstain ratio ∈ (0.3, 0.5); fresh artist leads by >1.2×; daypart cells distinct (Jaccard <0.5); 4 planted communities recovered.

**Session L3 (session.ts; session.test, gauntlet-r2 R3/R4)**
- C18 · Window 12, recency tiers [3,2,1]; dedup ~100 freshest serves, **7-day block** (6.9d dup, 7.1d free).
- C19 · Vibe machine eval order SKIP_STORM→PEAK→WIND_DOWN→FLOW→EXPLORING→WARMUP; PEAK = last-3 energies ≥0.8; WIND_DOWN = 3 declines with ≥0.15 drop (or lateNight mean drop); FLOW = ≥70% completions (ratio ≥0.95) over last 4; WARMUP = window <4 or completion <0.5.
- C20 · Storm = ≥3 instant-rejects in last 6; avoidArtists hard-excluded from pools; energy direction down if stormEnergy ≥0.6, up if ≤0.35; engine obeys for first 2 slots; first 2 picks energy <0.75; 6 completions heal the storm.
- C21 · Same-artist ≤2 per 6-slot window.

**Decision L4 (decision.ts; decision.test, gauntlet-r2 R8/R10-12)**
- C22 · Score = `1.0·clamp(affinity,0,2.5) + 1.2·sessionFit(−(max(0,|ΔE|−0.2))²·4) + 0.8·daypartFit(0.6 in ±1σ, else max(−0.4,0.6−2·excess), +clamp(√cellW·0.3,0,0.5)) + 0.6·freshness(1 or clamp(1−d/7)·0.4) + 0.4·sourceTrust + 0.4·flowNorm + 0.5·theta`.
- C23 · Hygiene = excludeTrackIds + mutedTracks + mutedArtists + storm artists + 7-day serve recency (**skipProfiles NOT read — divergence honored**).
- C24 · ε clamped [0.1,0.5]; cold ≥0.45 with ≥3 explore slots of 12; mature ∈ [0.10,0.16]; corrupted 0.95 clamps to ≤5 of 10; explore pool = 35th–80th percentile; cross-language ≤ floor(slots/5); picks interleave every max(2, exploit/explore); same-artist cap re-enforced on final order + backfill; **vetoed tracks excluded from EVERY pool (outranks flow+affinity)**.
- C25 · Reason codes (9, closed): FLOW_NEXT (edge > median), NEIGHBOR (edge > median undirected), BECAUSE_HEARTED, BACK_FOR_MORE (served 7–14d; 7d is the hard block), BECAUSE_PLAYED (top-10 artist AND ≥3 evidence), SOUND_ALIKE (≥2 shared tag dims), FITS_BLOCK (|e−cell| ≤ max(0.15, std)), SESSION_CONTINUITY (|e−session| ≤ 0.2), FRESH_FIND (fallback). Truth conditions testable; reason lines non-empty, social-proof banned.
- C26 · Determinism: mulberry32 seeded `hash32("surface:seedIds:builtAt")`, separate bandit stream; **no Random() anywhere in engine modules**; same inputs ⇒ same order (score desc → trackId asc).
- C27 · Vibe governance: FLOW/PEAK consecutive |ΔE| ≤ 0.25; WIND_DOWN no upward jumps > 0.2; storm slots steer ≥0.1 away.

**Bandit / features / lift (bandit.ts, featureTable.ts, lyricMood.ts, similarity.ts; bandit_veto_locks, wave_v530 BAR3/5, baked_features_locks, lyric_mood_locks, similarity_locks)**
- C28 · Beta(1,1); positive grade α+=w, negative β+=|w|; arms `t:` (veto) + `a:` (rank); **veto = rate > 0.75 AND (α+β−2) ≥ 6** (one accidental tap forgiven; 2 straight rejects 0.875 veto; 3+2 mixed 0.667 not vetoed); armCap 2000 evict lowest evidence; seeds α=3 β=1; deterministic Marsaglia-Tsang sampling.
- C29 · Arm decay `α′ = 1+(α−1)·0.5^(Δt/30d)`; Δt≤0 no-op; 30d halves, 60d quarters, 15d √½; sequential decays compound; flush persists ts.
- C30 · Shelf arms `s:<shelf>:<block>` bump with ts; cold ⇒ input order, warm deterministic + engaged shelf first; IPS ring cap 200.
- C31 · Baked table: meta version '1.1.0', >50,000 rows, every row `e,v,d,l,t,a,s,i`; gzip ≤ 2,621,440 B; lazy after first frame; memoized reload <5ms; key parity with normalizer (diacritics/case/punct collapse; cluster rung `Tum Hi Ho (From "Aashiqui 2") → tum hi ho`); miss ⇒ prior-tier byte-identical.
- C32 · Priority chain dataset 0.8 → artist priors 0.7 → genre priors 0.5 → default 0.25 (+TITLE_RULES ≤0.95); behavioral calibration cap **±0.05** vs dataset/lyric; calibrated sources re-labeled.
- C33 · Lyric mood: VADER + romanized (~300 hand words weight 1.0, IITB 1,816 words |s|≥0.3 weight ×0.6, VADER ÷4); LRC markup stripped; chorus repeats deduped; <3 hits ⇒ null; **valence only, bound ±0.25, energy byte-identical**; cache LRU-1000.
- C34 · Sound-alike: ≥2 shared dims, artist dim weight 0.3, per-artist cap 2, pool 30+4×16+40 cap 120, cache 7d, reconcile BEFORE ranking; v5.3: E4M3-quantized `[e,v,d,a,s,i]` vector with grid law (`quantize(dequantize(c))===c` ∀256 codes; 0.8→0x35→0.8125 nearest), cosine breaks ties toward seed, missing column ⇒ null ⇒ v5.2.1 tag order byte-identical.

**Surfaces L5 (surfaces/*; surfaces.test, gauntlet-r2 R5/R6/R7/R9/R17, weekly_locks, wave_v530, feed_query_locks, search_vibe_locks, fix_v521_waveB FIX-B6/C1, fix_c_locks F17)**
- C35 · All 15 recommendation surfaces honor the kill switch (empty/null, never throw); factual surfaces (stats, wrapped, radar, stories, bookmarks, smartFolders, thisDayLastYear, session snapshots) never gated.
- C36 · Smart Shuffle: ratio 1:3 for queues ≥15 (`smartShuffleMinTracks`), else `max(1, floor(n/4))`; save-tighten 1:2; healing backoff 4 slots away from blamed artist/mood; skip rec ⇒ re-seed; 2-strike retreat: ≥2 consecutive early-skipped recs ⇒ tolerance ×0.5 (=0.125), cadence ÷2 floor 1; queue hygiene: queue ids, <24h plays, 7d dedup; vibe-lock ±0.25 FLOW/PEAK.
- C37 · Radio v2: pools seed-artist(14) + top-3 session(8) + top-2 daypart(8) + title-word(10); dedup 7d/100; drift every 5th slot ≥0.2 energy away relabeled FITS_BLOCK; prefetch 2; STATION_ENDED payload (count, avgRatio); v2.1 fallback when disabled (never emptier).
- C38 · Daily mixes: 3–6 artist-cluster × mood-cell; 60/25/15 core/bridge/fresh; ≤30% yesterday repeat; ≥4 tracks/mix, ≥6 pool rows; nightly + every-3rd-session rerank; every track `isRecommended` with non-empty reason; cached day served byte-identical.
- C39 · Daylist (Now Sound): current block cell top-3 artists (+top-2 profile fallback), 8 rows/artist, decide 12, null when no artists, hour-invalidated cache; microgenre naming bank.
- C40 · On the Rise: seed-of-seed (top-4 artists × top-3 neighbors, w>0.02, ≤6 rings, 8 rows each); never-played only; honest `viaArtist` chains; <5 picks ⇒ null; 7-day cache; forceExploration.
- C41 · Weekly crate: ISO week key (Monday-based, year-edge W53 locked), 35/40/25 core/bridge/fresh + RESERVED discovery lane; ≤30% previous edition; size 30, **min 8 or null (no filler)**; unheard = absent from 90-day listens; unknown artists first in discovery; `filterClean` at the end.
- C42 · AI playlist 5 stages: UNDERSTAND (negations first-class regex `no|without|bina|non|exclude|except` + scoped 1–3 tokens + morphology (`no remixes` blocks `Remix`); artist ≤4, moods ≤3, genres ≤3, languages ≤2, eras ≤1, activities ≤2, energyTarget 0.05–0.95); HUNT ≥5 ≤8 queries pool 60–120; CURATE ID-in/ID-out deterministic; POLISH safety→dedupe→artist cap 5→no 3 consecutive same-artist→energy arc step ≤0.25; NARRATE name bank; output 25/floor 18; ≥16/20 corpus prompts reach floor; regenerate rotates pool head 3·variant; negated token surviving = P0.
- C43 · Vibe search: intent parser reuse; fuzzy mood ≤1 edit ≥3 chars (`sahd→sad`); `songs like X` shortcut; ≤4 queries; "no bollywood" blocks hindi via synonym; ≤4 moods, "sad but hopeful" = 2 moods.
- C44 · Surprise Me: energy within ±0.1 of session, artistAffinity <0.1, genre not in top-5, safety-gated; seeded `session.id:now`; honest null.
- C45 · Feed song queries: vibe×genre×language ladder cap 12, `__mood` buckets excluded, dedup; kill switch ⇒ legacy ladder ("top songs"); empty yield falls back byte-identically.
- C46 · Focus picks: baked-gated pool (e≤0.45) → "lofi focus study instrumental" search fallback (`requireBaked=false`); baked-required rows never smuggled.
- C47 · Vibe shift ladder: affinity pool → seed-artist deep cuts (flagged+explained) → sound-alike from seed.

**Trust L6**
- C48 · Export JSON = profile + 180d listens + sessions (aggregates only; **no raw events, no URLs, no device ids** — verifier-tested); kill switch persists across restarts; resetProfile wipes events/listens/sessions/caches/corrections.
- C49 · Perf budgets (JVM + device): decide p95 <150ms (measured ~3.9ms legacy), profile read <50ms, coplay lookup <20ms, ledger write amortized <10ms (300 heartbeats), rebuild <3000ms (~57ms legacy), cold-start delta <80ms (snapshot + deferred rebuild), AI playlist end-to-end <10s; S0 p50<3/p95<8ms, cache-hit retrieve <15ms, verify 60c p50<25/p95<80ms, rank 60c p50<10/p95<40ms.
- C50 · Search prefetch learning-off (single-writer: only the user-visible search writes ledger/lexicon).

---

## D · Player & audio (`:core:audio`)

**Controller core (PlayerProvider.tsx; wave1_playback_locks, instant_tap_locks, fix_b4_b5)**
- D1 · Setup failures never cached — next interaction retries cleanly; capability set Play/Pause/SkipToNext/SkipToPrevious/SeekTo, compact Play/Pause/SkipToNext; POST_NOTIFICATIONS asked once (API 33+).
- D2 · Progress outside Compose recomposition (no per-frame recompose of rows); queue mirrored from engine (single source of truth).
- D3 · Boot: engine-first queue restore (engine wins if service survived); persisted queue only when engine empty; quiet restore (no fake playing state); one-shot activeId handoff consumed at first togglePlay.
- D4 · `playQueue` returns rows that actually entered the engine; **0 on every honest-failure path**; wanted-row guard: if the tapped row itself was dropped, NEVER play a different song (returns 0 for all sources).
- D5 · buildPlayable ladder: download index (localUri wins) → prewarmed URL → row `streamUrl` → fresh resolve; YT batch worker-pool 4 over shared cursor; saavn URL-less rows get ONE by-id rescue before being dropped; failures never stall the queue.
- D6 · YT second chance: zero rows resolved + wanted row is YouTube ⇒ toast + 1200ms wait + ONE rebuild retry; success plays, else final honest toast.
- D7 · Shuffle reorders only UPCOMING tracks (never restarts current); ON = artist-spread shuffle seeded `shuffleSeedFor(ids, now)` (mulberry32 via hash32; seed stable within 1024ms bucket); OFF = original order minus current.
- D8 · Smart Shuffle: recs between each pair of upcoming tracks (insertAt steps +2 from currentIdx+1); `isRecommended` rows sparkle-badged; needs ≥2 non-rec base rows; OFF removes all rec rows descending; skipping a rec ⇒ re-seed with healing.
- D9 · Repeat cycle off→queue→track→off. Prev: position >3s ⇒ seekTo(0), else skipToPrevious. Seek records ledger event then `seekTo(max(0,ms))`.
- D10 · playNext inserts after current AND pins the id (pinned survive vibe-sort); removeFromQueue unpins + emits negative ledger event.
- D11 · Vibe sort (`optimizeQueueByVibe`): greedy nearest-neighbor energy walk, step bound 0.25 enforced DURING selection, seed step included in honest `largestStep`, missing energy = 0.5, tie → original index, output is a permutation, pinned keep exact slots; needs ≥4 upcoming; user-initiated only (sole call site testID `vibe-sort-btn`); auditor counterexample [0,0.4,0.8,1] impossible ⇒ honest flag.
- D12 · Likes: strip URL/localUri before persist; serialized write; hearted ⇒ ledger HEART +4.0, unliked ⇒ UNLIKE; `pickUnfavorited` keeps only unfavorited rows deduped in order (no batch window — likeBatch.ts is the pure filter; batch like toasts only after ALL writes complete, reporting resolved counts).
- D13 · Recents cap 50 dedupe-unshift sanitized; playCounts cap 300 by oldest lastAt; `recentPushed` guard single push per track.
- D14 · MINDBEAT single-owner: provider instruments ONLY foreground transitions (`providerOwnsTransition`), service only headless; pendingSkip distinguishes skip vs jump; same-id transitions instrument nothing (phantom-skip prevention); primeWave1 (prewarm+image) only on real transitions, never first-boot.
- D15 · Session memory: background flushes queue saver; ≥3 tracks ⇒ snapshot {vibeLabel, seedTrackIds ≤25, startedAt, endedAt}; <3 never snapshots; resume <30% fresh at every size (`floor(seeds×3/7)` short-spine cap); FIFO ≤3; fires ONLY on background.

**Service (service.ts)**
- D16 · Remote: play/pause/next (marked as user skip)/previous/seek; RemoteDuck paused ⇒ pause (headphone unplug); headless context honors persisted smart-volume/crossfade/rate (lazy, idempotent).
- D17 · 1s tick: headless transition instrumentation; listen ratio pushed when position/duration <1.05 (cap 400 entries); crossfade tick feed; heartbeat every 10s accumulated.
- D18 · Stale-URL recovery: PlaybackError (single-flight) — skip iTunes rows; YT ⇒ ladder with cache invalidated first, else saavn refresh+decrypt+320-upgrade; fresh URL ⇒ load+play SAME track; dead ⇒ skipToNext; never stalls.
- D19 · Queue end + autoplay (default ON): seed = last NON-RECOMMENDED saavn row from tail, else last row; STATION_ENDED {count, avgRatio} when a radio session closes; radio 10 with v2.1 fallback; dedup vs queue ids; survivors `isRecommended` + resolved + added + play; offline ⇒ silent stop.

**Crossfade — becomes real dual-ExoPlayer (crossfade.ts; wave_v530 BAR6)**
- D20 · Choices [0,2,4,6,8,12]s, max 12, default 0 (off); curve cosine `cos(p·π/2)` (`p=0.5 → 0.7071067811865476`; linear legacy = `1−p`); 0s ⇒ factor exactly 1.0 (off no-op); cos²+sin²=1 across ramp; back-jump seek tolerance 0.25s; trigger only in final fadeSeconds; ramp resets on track change/queue end/setting→0; tracks shorter than window spend whole life in ramp.
- D21 · Dual-player upgrade contract: ramp A down + B up (equal-power), gapless handoff, MediaSession state projected through the facade; **numeric locks above unchanged**.

**ReplayGain / smartVolume / volumeBus (replayGain.ts, smartVolume.ts, volumeBus.ts; waveb_b1, wave_v530 BAR1)**
- D22 · `gain = −14 LUFS − loudness`, clamp ±6dB; missing/NaN/∞ ⇒ 0dB exactly (factor 1.0, honest no-op); `10^(4/20) = 1.5848931924611136`, `10^(−4/20) = 0.6309573444801932` literals.
- D23 · Album mode: no evidence ⇒ 0dB; single-row album == per-track; mean LUFS −18 ⇒ +4dB for EVERY row (intra-dynamics preserved); needs ≥2 rows AND all non-empty album names agree (case/space-insensitive); missing rows contribute nothing.
- D24 · smartVolume energy curve: e>0.85 → linear to 0.82 @1.0; e<0.3 → linear to 1.05 @0.0; else 1.0; clamp [0.8,1.05]; default ON; OFF re-applies exactly 1.0 instantly; never touches device volume.
- D25 · Bus: single writer of player volume; `effective = smartVolume × replayGain × activeFade`; ONE fade owner max, precedence `sleep > focus > crossfade`, lower-priority factors stored and resume; fade clamped [0,1]; ceiling `1.05×10^(6/20)`; write-dedup (unchanged product ⇒ no write); NaN/rogue factor ⇒ 1.0 (next write un-poisoned); negative ⇒ 0; legacy `composeVolume(0.85, 0.5) = 0.425`.
- D26 · Port actuation change: replayGain factor applied in the DSP gain stage (with limiter) instead of `setVolume` — math/literals identical.

**Visualizer — real FFT tap (visualizer.ts; wave3_visualizer)**
- D27 · 24 bars; amplitude lerp 14→46px over energy; breathing wave `0.5+0.5·sin(t/wavePeriod)` depth 0.2; speed 0.8→1.6 (+0.15 if tempoClass fast); no features ⇒ calmest wash (6, 0.6) — honesty flag wins; reduce-motion ⇒ frozen frame; valence bias clamps [0,1]; barTransform scaleY ∈[0.35,1], translateY keeps base on floor; durations `1100/speed` split 42%/58%; phases i/24; energy 0.9 anchors amplitude 43.12 & speed 1.67.
- D28 · Port change: data source becomes real PCM→2048-pt FFT→24 bands `StateFlow` (~30fps); rendering contracts and calmest-wash fallback preserved; pseudo path remains only when no tap is available.

**Queue persistence (queuePersistence.ts; waveA_a4)**
- D29 · Key `tsf.queue.v1` payload {savedAt, activeId, tracks}; **house rule 14: streamUrl/url/localUri/encryptedUrl stripped on write AND on load**; cap 50 windowed (10 rows rewind context + active + upcoming); 24h TTL ⇒ null; corrupt/malformed ⇒ null; activeId null if absent from tracks.
- D30 · Empty queue NEVER persisted (boot restore can't be clobbered); 500ms debounced writes coalesce bursts to ONE write carrying the latest; `flush()` writes pending immediately (fuse cleared, not burned); background flush before OS kill.
- D31 · 120-row queue near tail stores exactly 30 (t90..t119); mid-queue stores exactly 50.

**Prewarm (prewarm.ts, imagePrewarm.ts; wave1_prewarm, wave1_image_prewarm, wave_v530 BAR4)**
- D32 · Stream prewarm: ahead 2, single-use promise store, TTL 30s, LRU cap 5 (headroom for overlapping primes during fast skips); downloaded never, YouTube always, saavn only when not synchronously resolvable; `dataSaver && !wifi` ⇒ never ('unknown' = not-wifi, conservative); seek never re-primes; same active id never re-resolves; reset on queue change.
- D33 · Range warm: ONE `Range: bytes=0-65535` (body discarded) per parked URL per 30s, **wifi AND no data-saver only**; LRU cap 8; garbage URLs never warmed; fires after resolve.
- D34 · Image prewarm: next 5 rows' artwork, done-set cap 60, TTL 10min (past TTL re-issues, inside never), missing prefetch API ⇒ no-op; prime key = (active id, FNV-1a queue fingerprint) — queue change under same track invalidates warmed set.

**Timers / rate / karaoke / cinema / haptics / misc**
- D35 · Sleep timer: session-scoped (never persisted); 500ms ticks; final 8s linear fade owner 'sleep'; fire ⇒ pause + clear fade; cancel keeps playback; re-arm resets mid-fade ramp.
- D36 · Focus: [15,25,45] default 25; fade 8s owner 'focus' (outranked by sleep, resumes after); break 5min; playlist = energy ≤0.45, 12 picks; phase end haptic + pause + break offer; skip-phase guarded; `cancelFocus(resume)` only if caller says playing.
- D37 · Playback rate: allowed [0.75,1.0,1.25,1.5,2.0], nearest snap (3.0→2.0, 0.1→0.75, NaN→1.0), persists `tsf.playbackRate.v1`, re-applied after queue reset.
- D38 · Singalong (singalong.ts; wave3_karaoke): LRC parse (`[mm:ss.xx]`, `[offset:±N]`, multi-stamp expansion, >3-digit fractions truncated, stamp-only dropped, sorted, metadata never parsed); activeLrcIndex binary search (−1 before first); line spans chain to next line (last = min(dur−start, 6000ms)); word split = char-weighted integer allocation (Σ=span, 1ms floor, remainder by largest share, tie by index); span<wordCount ⇒ degrade to line-level (−1); activeWord binary search, 14000 → −1 outside line; memoized once per song.
- D39 · Cinema (cinema.ts; wave1_cinema): arm on row tap after measureInWindow; double-tap window 320ms; arm TTL 600ms (stale ⇒ consumed null, never replayed); consume once + one 150ms retry; decision table: unloaded+unfailed+unexpired ⇒ **wait** (≤800ms, never self-skip); failed/expired/reducedMotion ⇒ skip; loaded ⇒ start; 340ms, transform+opacity only, native driver.
- D40 · Track ownership: `providerOwnsTransition = activeId≠prevId ∧ appState=='active'`; `serviceOwnsTransition = appState≠'active'`; exactly one owner per transition.
- D41 · miniDisplay: real active wins over optimistic plant (tuning flag); double-tap 320ms window.
- D42 · Haptics (haptics.ts; wave3_haptics, waveb_b2): hydration gate (silent until boot read settles); reducedHaptics nulls ALL; heart-tap medium; crate-generate/bookmark-save success; beat-tick intervals slow 857 / mid 667 / fast 500ms (floor 500, first fire AT interval, one fire per beat index); genre modes: EDM [0] heavy, classical/jazz all soft, bollywood [0,2] medium, lofi/ambient disabled, rock/pop all medium, unknown ⇒ uniform; 'off' silences, 'uniform' forces legacy, corrupted ⇒ 'auto'; service NEVER fires haptics (battery law).
- D43 · saavnRescue: strips `saavn-` prefix; ONE provider fetch; failures negative-cached session cap 200 (FIFO); YT/itunes rows never rescue.
- D44 · SpreadShuffle (spreadShuffle.ts; wave_v530 BAR2): group by primary artist; Fisher-Yates within group; weighted interleave `turnsSince × remaining × jitter(0.5+rand)`; strict permutation; same seed byte-identical; **0 same-artist adjacencies over 300 runs** (Fisher-Yates baseline 13.89%); mean artist gap ≥75% of ideal; dominant-artist demand law (not first/last >20%); seeded mulberry32, 1024ms bucket.

## E · Storage (`:core:database`)

- E1 · Two separate DBs (mindbeat / appcontent) never sharing a write path; both WAL + synchronous NORMAL; index migration: exactly `idx_events_track_ts/type_ts/session` (EXPLAIN shows `USING INDEX`, never SCAN), kv flag probed before sqlite_master, raised only after creates, failure never blocks open.
- E2 · appcontent tables exact: song_stories(recordingKey PK, text, createdAt, updatedAt); bookmarks(id PK, recordingKey, positionMs, note, createdAt) + idx; memory_tags(id PK, recordingKey, lat, lng, at, photoUri, note) + idx (LITE: lat/lng/photoUri always null); session_snapshots(id, vibeLabel, seedTrackIds JSON, startedAt, endedAt); personal_notes_fts (FTS5: recording_key, note_text, source, UNINDEXED(entry_key)).
- E3 · FTS discipline: ≥3-char gate; upsert = delete-then-insert by entry_key (`story:<key>`/`tag:<id>`); `MATCH` quoted prefix terms AND-joined, operators neutralized; `ORDER BY rank`; snippet radius 12; **LIKE fallback when FTS5 unavailable**; one-time backfill when index empty + sources populated; decorators keep index in sync on EVERY write path incl. LRU eviction; blank notes never indexed; 1000 notes search <10ms; delete removes index rows (no stale hits).
- E4 · store.ts keys verbatim: `tsf.favorites.v1` (cap 500, URL-stripped), `tsf.recents.v1` (cap 50), `tsf.recentSearches.v1` (cap 12), `tsf.downloads.v1`, `tsf.chartsCache.v1` + `tsf.homeFeedCache.v1` (6h TTL), `tsf.playlists.v1` (+pinnedAt), `tsf.playCounts.v1` (cap 300 oldest-lastAt), `tsf.dailyMixes.v1`, `tsf.weeklyCrate.v1`, `tsf.autoplay.v1` (default ON: `v !== false`), `tsf.smartShuffle.v1` (default false), `tsf.dataSaver.v1`, `tsf.reducedHaptics.v1`, `tsf.hapticGenreMode.v1` (corrupt ⇒ 'auto'), `tsf.smartVolume.v1` (null ⇒ true), `tsf.crossfade.v1` (null ⇒ 0), `tsf.playbackRate.v1` (null ⇒ 1.0), `tsf.metaOverrides.v1` (cap 500 LRU by updatedAt, whitelist title/artist/album/artwork, writeSeq anti-clobber).
- E5 · All mutations serialized (promise chain per store) — rapid taps never clobber; counted-deletion evictions survive backward clocks (rest at cap, never cap+1; just-saved row survives).
- E6 · Song stories: recordingKey-keyed (survive re-listings), text ≤500 chars sanitized (control chars stripped, 3+ newlines → 2), LRU 1000 by updatedAt, createdAt preserved on update, blank ⇒ null, remove-absent ⇒ false.
- E7 · Memory tags: id `recordingKey:floor(at/1000)` (re-tag same second keeps ORIGINAL `at`), note ≤240 sanitized, LRU 500 by at.
- E8 · Bookmarks: scrub vs bookmark = hold ≥550ms AND ≤10px drift (549ms = scrub; 11px = scrub); id `key:seconds` (one per second, re-save updates note keeps createdAt); snap whole seconds (halves round up, clamp 0); per-track cap 50 (51st evicts oldest), global cap 500 cross-recording FIFO; note ≤120; jump = existing seek (no double); five honest display columns, **no streamUrl representable**.
- E9 · Downloads: `<app-private>/tsf-downloads/<safeName>.m4a` (non `[a-zA-Z0-9_-]` → `_`); resumable download; verify status 200; delete file on failure; index upserted only on success; `verifyDownloads` prunes missing-file rows; removal deletes file + row.
- E10 · Meta overrides: `contentKeyOf` delegates to canonical recordingKey; 4-field whitelist exactly; no override ⇒ identity passthrough.
- E11 · Library order: pinned first (newest pinnedAt top), unpinned keep caller order (stable, no mutation).
- E12 · Session snapshots row = {vibeLabel, seedTrackIds ≤25, startedAt, endedAt}; App never touches content tables directly (facade only); SEEN_KEY `v5_3_0`.

## F · UI / PULSE design system (`:core:designsystem`, `:feature:*`)

**Tokens & typography (theme.ts; theme locks)**
- F1 · Colors verbatim: paper `#F4F1EA`, paper2 `#ECEADF`, paperDeep `#DCD9D0`, ink `#161513`, ink60 `rgba(22,21,19,.62)`, **ink40 `rgba(22,21,19,.60)`** (literal alpha 60, not 40), ink16 `.16` (=ruleSoft), ink78 `.78` (=shadow), acid `#D9FF3D`, orange `#FF4D00`, orangeDeep `#C23A00`, onInk family; legacy re-points (bg→paper, accent→orange, accentBright→acid, elevated→ink…) so unmigrated surfaces land on-brand.
- F2 · Type scale literal: hero 34 / title 17 / headline 18 / subhead 15 / body 13.5 / caption 12 / micro 10 / monoXs 8.5 / monoSm 9.5 / monoMd 10.5 / monoLg 11.5; fonts: Archivo 400-700, ArchivoBlack (display), SpaceMono 400/700 (monoBold); **Figtree never loaded** (FIX-D2, files stay on disk).
- F3 · Geometry: radius 0 everywhere (chips, cards, sheets, buttons); `full:999` only for avatars (GenreExplorer bubbles size/2 + RadarChart dots 4 + skeleton 2 are the known exceptions); borders hair 1 / soft 1.5 / hard 2; hard shadows `n px offset, NO blur, ink78` (orange shadow when sitting on ink); spacing xs 4 sm 8 md 12 lg 16 xl 24 xxl 32.
- F4 · Motion: micro-press translate(2,2) + shadow collapse 100ms out/120ms in (Easing.out(quad)); press-in never scale (Brutal); PressableScale (scale 0.965, spring speed 22 bounciness 6) legacy secondary feel; sheets 400–500ms `cubic-bezier(.3,.9,.3,1)`; ticker 26s linear loop (never pauses); EQ bars 3-bar ~900ms staggered; MINDBEAT pipeline 5 stages × 540ms acid highlight; **no blur views anywhere** (static gradient views, opacity-only animation).
- F5 · Kicker: monoBold 9.5, ls 2.2, uppercase, orangeDeep, optional 7×7 dot; MonoText: size 9.5 default, ls 0.6, uppercase, ink40.

**Primitives (Brutal.tsx)**
- F6 · Brutal press-in contract (offset 2, shadow collapse, optional light haptic); OutlineText = 8-layer stroke emulation (±outline 4 axes + ±0.71 diagonal), layers accessibility-hidden; PulseDot 600/600 blink; Ticker ink strip, 2px borders, acid `✦` separators, restarts on items change.

**Navigation & shell (App.tsx, navigation.ts; mock-surface locks)**
- F7 · Provider stack order SafeArea → Toast → Player → DynamicTheme → Navigation; app renders nothing until fonts load (fonts-ready mark); StatusBar dark on paper.
- F8 · Tabs: Front/Index/Crates/Wire labels; tab bar paper + 2px ink top border, height 66+insets, SpaceMono 9.5 ls1.2, active ink / inactive ink40, 5×5 orange navdot; testIDs `tab-home|tab-search|tab-library|tab-wire`; MiniPlayer floats above tab bar (bottom 66+insets+6).
- F9 · Stack: Collection/Playlist/Stats/Taste/AI/Premium/GenreExplorer slide-from-right + LAZY behind ScreenSkeleton; Player eager full-screen modal slide-from-bottom; AIScreen = thin deep-link to lazy Wire (no top-level import — FIX-D3).
- F10 · Overlays: WhatsNewDialog once (key `tsf.whatsNew.v5_3_0`, close writes `tsf.whatsNewDismissed`); Onboarding gated: mindbeat ready (raced 4s) → onboardingDone kv/AsyncStorage dual-write → progress checkpoint resume → poll dismissed 600ms×50 so modals never stack; steps name → artists (min 3 max 12) → genres.
- F11 · All testIDs survive: track-row, mini-player, mini-like, mini-toggle, mini-next, player-queue-btn, player-artwork, player-toggle, progress-bar, shelf-card, search-input, search-clear, search-suggest-rail/row/topquery, source-toggle-*, stack-chip, chart-chip, liked-hero, premium-banner, endless-feed-*, home-avatar, home-artist, genre-map-btn, crate-pin, collection-like-all, collection-download-crate, vibe-sort-btn, surprise-me-btn, concert-share-btn, memory-chip/list, song-story-line, wire-vibe-input, mood-journey-card, resume-session-*, decade-radio-btn, taste-radar, artist-timeline, timeline-{decade}, genre-{genre}, whatsnew-continue, aura-visualizer.

**Windowing & adaptive (windowing.ts; windowing_locks)**
- F12 · `browseColumnsFor(w)`: invalid/≤0 ⇒ 2; `w ≥ 720 ⇒ 4 else 2` (search UI caps at 3); `playerArtSize(w,h) = round(max(200, min(w−32, h·0.62)))`; 720 boundary exact; height-cap 62%; floor 200. Resizeable activity, no aspect caps, no letterboxing (FEED-WINDOW bar); live re-measure on resize (quickTileWidth recompute, grid cell recompute, list key remount on column change).

**Dynamic palette (dynamic.ts, aura.ts, DynamicThemeProvider; v5.2.1 FIX-D4)**
- F13 · Fetch 50×50 (500x500→50x50; 100x100bb→60x60bb; http→https), decode (Coil), 4 bits/channel → 4096 buckets, alpha<128 skipped; luminance fences <0.05 and >0.96 skipped (vibrant extra fences l<0.14/l>0.9); dominant score `count×(0.45+sat·0.8)×(1−|l−0.45|·0.8)`; vibrant score `√count×(0.15+sat·3.4)`; nothing survives ⇒ frequency fallback; never rejects (8 curated fallback pairs by FNV-1a seed: indigo/ember/rose/teal/amber/steel-blue/violet/forest).
- F14 · HSL art direction: gray (both sats <0.08) ⇒ hue 215 steel-blue, glow sat 0.32; glow L clamp [0.58,0.72], sat floor max(vS,0.48); deep L 0.085, sat clamp [0.24,0.55]; wash L clamp [0.42,0.54], sat clamp [0.42,0.68]; player boost sat floor 0.55, L [0.42,0.6].
- F15 · Cache LRU-64 with recency refresh + in-flight dedupe + never-reject; `useTrackPalette` fallback-first + cancel-guarded refine; PULSE subordination: player wash ≤8% tint over grayscale 14%-opacity art; AmbientBackdrop does NOT exist (FIX-D4).
- F16 · Aura: pulse 5200ms slow → 2100ms fast by energy; glow 0.14–0.34 (max scaled by 0.4+0.6e); reduce-motion ⇒ frozen static opacities; data-saver ⇒ calm (2× period); exactly 3 gradient layers, opacity-only, phase-offset pulseMs/3.

**Screen contracts (screens; component locks)**
- F17 · Home: Animated list (native onScroll, throttle 16), viewability gate 15%, initialNumToRender 12, windowSize 9, onEndReachedThreshold 1, memo'd FeedSongRow/FeedAlbumShelf/HomeHeader; masthead edition+VOL+greeting+OutlineText name+avatar; Now Sound daypart hero; ticker; numbered tiles `floor((w−36−9)/2)`; AI shelf anchors ranked by shelf bandit when warm (shelfOrder===null ⇒ byte-exact legacy layout); endless feed wired to EndlessFeedPager, epoch-guarded refresh reset, honest retry/exhausted rows.
- F18 · Search: uncontrolled field (stable field), debounce 700ms + suggestions 120ms; typeahead rail; KEYWORD/VIBE chips; source toggle; 18-category Browse grid (aspect 1.45, numbered); recents chips; results with `N VERIFIED` tag, top-result card, reason chips, index rows; bottom probe 480px; honest END OF RESULTS; partial-sig artist chips; rescue notes; dashed zero-state + did-you-mean + TRY YOUTUBE/FILE THE VIBE; FTS notes section (`note-hit-row`); seatbelt final paint; page-2 appends composed back; LRCLIB verification floats matched rows after paint; prefetch from 3rd char.
- F19 · Library: chips + RECENT/A-Z + list/grid toggle; Animated list with grid `floor((frame−36−10)/2)`; parallax viewability-gated cells; rows mono-index + kind tiles; Liked orange hero; Premium banner + colophon; create/rename/delete crate modals; smart crates live queries with honest empties.
- F20 · Collection/Playlist: palette wash hero (0.5→paper @0.8; liked orange 0.22; ai acid 0.35); 180px art 6px shadow; `${n} SONGS · 320 KBPS` meta; like-all (real pickUnfavorited batch, toast after all, honest counts); download-crate real per-track downloads with honest partial toast; acid shuffle 48 + ink play FAB 56; artist top-albums rail + timeline chips; Playlist: pin REAL (persist before toast), per-row remove, empty honest; lazy track loading by kind (chart/album ladder/artist expand/search retry).
- F21 · Stats ("The Audit"): RewindCards tri-state (unavailable ≠ empty), share capture; 30-day window + 30-second rule audit box; streak/skip-rate/sessions; taste radar (axis literals, 30s gate inclusive, clamps, deterministic share text); session memory resume with resolved-count toast; time machine decade radio with honest thin/brain-off/undated toasts; top artists with live photos + trophy #1; listening clock 24 bars (h≥22||h<5 orange else acid, labels every 6h); "never emptier than before" legacy fallback by explicit maturity check.
- F22 · Taste: PressableScale surfaces; DNA blend card (share/paste/create — serverless, honest per-status toasts); belief glance (sessions/artists/ε bar); artist weight bars + boost/mute + MUTED tags; mood/genre/language grids; 5-card daypart matrix; 7-code reason vocabulary; kill switch; export JSON; data saver; reset (sets onboardingDone=false).
- F23 · Wire: hero + pulse dot + ON DEVICE · NEVER UPLOADED; uncontrolled vibe input + idea chips; 5-stage pipeline (exact stage strings, acid active, orange index); dispatch card (artwork 76, GENERATED ON DEVICE, display 19, SHUFFLE/SAVE); concert import (decode + scheduled starts, drift disclosed); mood journey canned rows (kill-switch checked at press, resolved-count toasts); Your Sound audit box.
- F24 · Player: artwork 14% grayscale wash + palette gradient [paper, wash 0.55, paper @0.45,1] + aura behind; dismiss chevron + kicker + queue btn; double-tap like (320ms, 640ms heart burst); stamped 320 badge (58×58 rotate 8deg; 96/SAVER under data-saver); title 28 + like 40; striped progress (14px track, 2px border, orange fill + 90 ink stripes, bookmark dots); gesture classify (tap-seek / near-dot jump / drag-scrub / hold-save 550ms / hold-on-dot delete); controls shuffle/repeat 42 acid-on, prev, **play 66×66 ink + orange shadow 4**, next, repeatOne dot 7; vibe strip (label + E% + SHIFT); lyrics card (SingAlong tinted palette.glow, tap-to-seek, 24/14px rows 40px, view 190) or 3-line excerpt or honest miss with retry; story line; memories chip/list/editor; CAST/SHARE/SAVE/FOCUS foot (share = capture after 2s settle + text fallback); focus layout (clock 64, art 0.72×, SKIP BREAK/CANCEL); queue sheet 78% + 3px ink top border + pills (8px switches, orange on) + vibe-sort + surprise (hidden when kill switch) + concert-share + speed chips + crossfade chips + NOW/NEXT UP with `✦` markers; sleep sheet 15/30/45/60/off.
- F25 · MiniPlayer: ink bar + orange shadow 4, 38px art + EQ scrim while playing, title 12.5 uppercase, `TUNING IN…` acid optimistic plant, onInk controls, orange heart when fav, 4px acid progress, `useProgress(500)`, instant-tap answers; Toast sits above mini (bottom 148+insets).
- F26 · Genre explorer: seeded bubble map (space 1000, viewport 340, seed 1994), pan/zoom/tap classification (tapSlop/tapMax), bubbles 2px border + radius size/2 + opacity by energy, one-per-run art probe cached incl. misses, tap ⇒ clean search + resolved-count toast.
- F27 · Parallax (ParallaxArtwork; waved_d1): drift = clamp(scroll×0.15, ±20); gates visible ∧ ¬reduceMotion ∧ ¬dataSaver; inner art oversized 2×cap clipped; native driver + Animated-wrapped list + throttle 16; plain art when gate closed; mount isolation (only Shelf + Library import it); no JS frame loops anywhere.
- F28 · Premium: honest copy `EVERYTHING UNLOCKED. NOTHING TO PAY — TSF MUSIC IS FREE.`; 5 acid-check rows; ink CTA; SEE YOUR SOUND.
- F29 · Skeletons: ScreenSkeleton 44px head + 4 shimmer rows 850ms (lazy screens); ShelfSkeleton 2×3 bordered blocks 700ms; WhatsNew banner copy honest (never `≤30% unheard`).
- F30 · Web-mock isolation is a web-lab-only concern and does not port; but its *law* does: **no test mock may leak into the shipped path** — Kotlin equivalent: no test double registered in any DI graph of release builds (enforced by a release-build unit test).
- F31 · Window-policy manifest lock (plugins/withWindowPolicy.js; window_policy_locks): `resizeableActivity=true`; `maxAspectRatio 2.6` + legacy `<meta-data android.max_aspect 2.6>`; the four compat opt-out `<property>` flags all `false` (`PROPERTY_COMPAT_ALLOW_USER_ASPECT_RATIO_OVERRIDE` / `_MIN_ASPECT_RATIO_OVERRIDE` / `_ORIENTATION_OVERRIDE` / `_RESIZEABLE_ACTIVITY_OVERRIDES`); **no `screenOrientation` on any activity**; supports-screens all true + anyDensity; transform idempotent (double-application stable). Port as the merged manifest + a Robolectric lock reading PackageManager properties.
- F32 · E2E flow gates (android-e2e.yml + .maestro/): the nine flows — fresh-boot, search, playback, skip, artist, tour, wire-vibe, download, share — gate the lab run; `[TSF-PERF]` marks become latency metrics (cold start · play→audio · skip→audio · search); crash/ANR/hard-latency breaches fail the lab. The native port ships the same flow set as its W5 CI smoke + W7 lab bar.

## G · Cross-cutting system laws (every module)

- G1 · **Law ④ (single tuning table)**: every weight/threshold/half-life/budget lives in the owning constants object with rationale; lock tests pin the literals (e.g. `freshShare === 0.3`, TTL 6h, intervals 857/667/500, caps 8/200/500/1000/50000).
- G2 · **Determinism**: seeded PRNG only (mulberry32/hash32); `Math.random`/`kotlin.random.Random` banned in engine, shuffle, visualizer, queue, palette-fallback paths; same inputs ⇒ same outputs everywhere (replayable).
- G3 · **Honesty**: truthful reason lines from closed vocabularies; honest zero-states (never fabricated rows); preview rows labeled `30s preview`; `degraded`/`rescued`/`rescueRung` provenance; toasts report RESOLVED counts, never candidate counts; stats use the 30-second rule; badge/test claims must match measured reality.
- G4 · **Isolation**: supplemental-source failure can never degrade the primary catalog (kill-switch gates before any request; per-item failures never trip it); a failed fold never loses raw events; fetch errors never burn feed budget; aborted calls never poison caches.
- G5 · **Single-owner**: one instrumentation owner per playback transition; one volume writer (the bus); one ledger writer per user action (prefetch never writes); serialized storage writes.
- G6 · **Privacy**: zero backend, zero telemetry, zero LLM API calls; ledger stores no URLs/device ids; exports contain aggregates; kill switch persists and gates all 15 recommendation surfaces; PO-token WebView restricted to 3 origins.
- G7 · **Bounded everything**: LRU caps on lyrics (100), origins (30), photos (300×2), streams (100), results (200), palette (64), prewarm (5), range (8), images (60), bandit arms (2000), kv resolves (500), recents (50), favorites (500), stories (1000), tags (500), queue persist (50); retention 90d/20k events, sessions 180d, summaries 3y+1d.
- G8 · **Defensive parse**: junk-prefix recovery, corrupt-payload ⇒ null (never throw), NaN/garbage gain ⇒ 1.0, backward wall clock ⇒ rest at cap, missing features ⇒ neutral 0.5, missing loudness ⇒ 0dB — every fallback is the honest no-op, byte-identical to pre-feature behavior.

---

**Port test traceability**: each ID above maps to ≥1 named JUnit test in the owning module
(`A22 → YtVerdictTest.mixed_wall_video_verdict_is_neutral`, etc.). A wave cannot pass its gate
while any ID in its slice has no corresponding green test.
