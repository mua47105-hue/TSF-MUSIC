#!/usr/bin/env bash
# Unit tests for the TSF-MUSIC 3-lane parallel factory
# (.github/scripts/factory_common.sh + lanes_lookup.py).
# factory_common.sh defines ONLY functions, so sourcing it is side-effect free.
set -u
SCRIPTS="$(cd "$(dirname "$0")/.." && pwd)"
PASS=0; FAIL=0
ok()   { PASS=$((PASS+1)); echo "  PASS: $1"; }
fail() { FAIL=$((FAIL+1)); echo "  FAIL: $1"; }
assert_eq() { if [ "$2" = "$3" ]; then ok "$1"; else fail "$1 (expected [$2], got [$3])"; fi; }

# shellcheck source=/dev/null
source "${SCRIPTS}/factory_common.sh"

echo "== compute_wait_seconds (quota-aware, budget-capped backoff) =="
assert_eq "streak0 no-rl baseline cooldown"            "180"  "$(compute_wait_seconds 0 0 0 99999)"
assert_eq "streak1 escalation"                          "900"  "$(compute_wait_seconds 1 0 0 99999)"
assert_eq "streak2 escalation"                          "1500" "$(compute_wait_seconds 2 0 0 99999)"
assert_eq "streak beyond MAX still bounded (no hard stop)" "2100" "$(compute_wait_seconds 5 0 0 99999)"
assert_eq "rate_limited, retryAfter unknown -> 900s default" "900"  "$(compute_wait_seconds 0 1 0 99999)"
assert_eq "rate_limited honors retryAfterMs (4200000ms -> 4260s)" "4260" "$(compute_wait_seconds 0 1 4200000 99999)"
assert_eq "retryAfter never shortens streak escalation" "2100" "$(compute_wait_seconds 9 1 1000 99999)"
assert_eq "wait capped by remaining job budget"         "2000" "$(compute_wait_seconds 0 1 4200000 2000)"
assert_eq "immediate dispatch when <60s left"           "0"    "$(compute_wait_seconds 0 1 4200000 30)"
assert_eq "immediate dispatch when already over budget" "0"    "$(compute_wait_seconds 0 1 4200000 -5)"
assert_eq "base wait capped by small remaining"         "100"  "$(compute_wait_seconds 0 0 0 100)"
assert_eq "custom CHAIN_COOLDOWN_SECONDS env is honored" "70"   "$(CHAIN_COOLDOWN_SECONDS=70 compute_wait_seconds 0 0 0 99999)"

echo "== file_is_rate_limited (TIGHTENED: free-limit markers only) =="
T="$(mktemp -d)"
printf '{"type":"error","error":{"type":"provider.free-limit","status":429,"retryAfterMs":3848000}}\n' > "$T/ev.jsonl"
file_is_rate_limited "$T/ev.jsonl" && ok "detects provider.free-limit 429" || fail "detects provider.free-limit 429"
printf '{"type":"error","error":{"type":"FreeUsageLimitError"}}\n' > "$T/ev2.jsonl"
file_is_rate_limited "$T/ev2.jsonl" && ok "detects FreeUsageLimitError" || fail "detects FreeUsageLimitError"
printf 'error: Free usage limit reached, retry after 3848s\n' > "$T/ev3.log"
file_is_rate_limited "$T/ev3.log" && ok "detects 'Free usage limit reached' text" || fail "detects 'Free usage limit reached' text"
printf '{"type":"text","text":"all good"}\n' > "$T/clean.jsonl"
file_is_rate_limited "$T/clean.jsonl" && fail "false positive on clean file" || ok "no false positive on clean file"
# THE tightening regression: plain HTTP-429 test output must NOT trip the quota detector.
printf 'org.junit.ComparisonFailure: expected:<429> but was:<500>\n' > "$T/junit.log"
file_is_rate_limited "$T/junit.log" && fail "FALSE POSITIVE: JUnit 429 assertion must not be treated as quota death" || ok "JUnit 'expected 429' output ignored (tightened detector)"
printf '{"status": 429, "body": "upstream gateway timeout test fixture"}\n' > "$T/gw.jsonl"
file_is_rate_limited "$T/gw.jsonl" && fail "FALSE POSITIVE: generic status-429 JSON must not be quota death" || ok "generic status-429 JSON ignored (tightened detector)"
printf 'WARN  o.k.http  status.: 429 (retrying backoff test)\n' > "$T/http.log"
file_is_rate_limited "$T/http.log" && fail "FALSE POSITIVE: HTTP client 429 log line must not be quota death" || ok "HTTP client 429 log ignored (tightened detector)"
file_is_rate_limited "$T/nonexistent.jsonl" && fail "missing file must not be rate-limited" || ok "missing file not rate-limited"

echo "== quota_retry_ms_from_file =="
assert_eq "parses retryAfterMs" "3848000" "$(quota_retry_ms_from_file "$T/ev.jsonl")"
assert_eq "missing file -> 0" "0" "$(quota_retry_ms_from_file "$T/nope.jsonl")"
printf 'noise\n{"error":{"retryAfterMs":1000}}\n{"error":{"retryAfterMs":4235000}}\n' > "$T/ev4.jsonl"
assert_eq "takes LAST retryAfterMs" "4235000" "$(quota_retry_ms_from_file "$T/ev4.jsonl")"
assert_eq "no retryAfter -> 0" "0" "$(quota_retry_ms_from_file "$T/clean.jsonl")"

echo "== prune_handoff_blocks (unbounded growth guard) =="
{
  printf '# Builder Handoff\n\n- curated content\n'
  for i in 1 2 3 4 5 6; do
    printf '\n### Auto-Checkpoint Continuity (run %d, oc=1, rate_limited=1)\nUTC timestamp: x\n```text\nfile%d\n```\n' "$i" "$i"
  done
} > "$T/HANDOFF.md"
prune_handoff_blocks "$T/HANDOFF.md" 3
assert_eq "6 blocks pruned to 3" "3" "$(grep -c '^### Auto-Checkpoint Continuity' "$T/HANDOFF.md")"
grep -q 'file6' "$T/HANDOFF.md" && ok "keeps newest block" || fail "keeps newest block"
if grep -q 'file1' "$T/HANDOFF.md"; then fail "drops oldest block"; else ok "drops oldest block"; fi
grep -q 'curated content' "$T/HANDOFF.md" && ok "keeps curated head" || fail "keeps curated head"
grep -q 'history pruned' "$T/HANDOFF.md" && ok "writes prune marker" || fail "writes prune marker"
printf '# H\n\n### Auto-Checkpoint Continuity (r1)\n' > "$T/H2.md"
prune_handoff_blocks "$T/H2.md" 3
assert_eq "under limit untouched" "1" "$(grep -c '^### Auto-Checkpoint' "$T/H2.md")"
prune_handoff_blocks "$T/missing-handoff.md" 3 && ok "missing handoff file is a no-op" || fail "missing handoff file should be a no-op"

echo "== lane_git_add (atomic pathspec guard — live failure 50602805422) =="
GT="$T/repo"; mkdir -p "$GT"
( cd "$GT" && git init -q .
  git config user.email t@t.local; git config user.name t
  mkdir -p native/core/audio/src/main/kotlin
  printf 'fun a() {}\n' > native/core/audio/src/main/kotlin/A.kt
  printf '# H\n' > HANDOFF_LANE_AUDIO.md
  git add -A; git commit -qm base )
# 1. a missing pathspec must not abort staging of the existing ones
( cd "$GT" && printf 'fun b() {}\n' > native/core/audio/src/main/kotlin/B.kt )
( cd "$GT" && lane_git_add "native/core/audio/" "DOES_NOT_EXIST.md" ) && ok "lane_git_add tolerates missing pathspec" || fail "lane_git_add must not fail on missing pathspec"
( cd "$GT" && git diff --cached --name-only | grep -q 'B.kt' ) && ok "existing path staged despite missing sibling" || fail "existing path NOT staged (atomic abort regression)"
( cd "$GT" && git reset -q )
# 2. untracked new file gets staged
( cd "$GT" && printf '# updated handoff\n' > HANDOFF_LANE_AUDIO.md
  lane_git_add "native/core/audio/" "HANDOFF_LANE_AUDIO.md"
  git diff --cached --name-only | grep -q 'HANDOFF_LANE_AUDIO.md' ) && ok "handoff modification staged" || fail "handoff modification not staged"
( cd "$GT" && git reset -q )
# 3. tracked-file deletion stays staged
( cd "$GT" && rm native/core/audio/src/main/kotlin/A.kt
  lane_git_add "native/core/audio/"
  git diff --cached --name-only | grep -q 'A.kt' ) && ok "tracked deletion staged" || fail "tracked deletion not staged"
( cd "$GT" && git checkout -q -- . )
# 4. empty call is refused
( cd "$GT" && lane_git_add ) 2>/dev/null && fail "empty lane_git_add must fail" || ok "empty lane_git_add refused"

echo "== append_continuity_block (untracked-file, zero-context-loss fix) =="
( cd "$GT" && git reset -q --hard HEAD >/dev/null 2>&1
  BASE="$(git rev-parse HEAD)"
  rm -f /tmp/invariant-summary.md
  # simulate agent: brand-new untracked file + modification, then 429 cutoff (oc=1)
  printf 'fun c() {}\n' > native/core/audio/src/main/kotlin/NewUntracked.kt
  printf 'fun a2() {}\n' >> native/core/audio/src/main/kotlin/A.kt 2>/dev/null || true
  lane_git_add "native/core/audio/" "HANDOFF_LANE_AUDIO.md"
  append_continuity_block "HANDOFF_LANE_AUDIO.md" "$BASE" 12345 1 1
  lane_git_add "native/core/audio/" "HANDOFF_LANE_AUDIO.md" )
if grep -q 'NewUntracked.kt' "$GT/HANDOFF_LANE_AUDIO.md"; then
  ok "untracked file APPEARS in lane handoff diffstat (zero-context-loss)"
else
  fail "untracked file missing from lane handoff diffstat"
fi
grep -q 'Auto-Checkpoint Continuity (run 12345' "$GT/HANDOFF_LANE_AUDIO.md" && ok "continuity block written to LANE handoff" || fail "continuity block missing from lane handoff"

echo "== lanes_lookup.py (lane config parsing) =="
OUT="$(cd "${SCRIPTS}/../.." && python3 .github/scripts/lanes_lookup.py audio 2>/dev/null)"
if [ -n "$OUT" ]; then
  ok "lanes_lookup.py resolves audio lane from repo root"
else
  # fall back: run from a temp dir with a copied config tree
  mkdir -p "$T/cfg/.github/factory" "$T/cfg/.github/scripts"
  cp "${SCRIPTS}/../factory/lanes.json" "$T/cfg/.github/factory/lanes.json"
  cp "${SCRIPTS}/lanes_lookup.py" "$T/cfg/.github/scripts/lanes_lookup.py"
  OUT="$(cd "$T/cfg" && python3 .github/scripts/lanes_lookup.py audio 2>/dev/null)"
  [ -n "$OUT" ] && ok "lanes_lookup.py resolves audio lane from temp tree" || fail "lanes_lookup.py failed for audio lane"
fi
LINES="$(printf '%s\n' "$OUT" | wc -l)"
[ "$LINES" -ge 10 ] && ok "audio lane yields >= 10 config lines (8 scalars + >=2 paths)" || fail "audio lane config too short: $LINES lines"
FIRST="$(printf '%s\n' "$OUT" | head -n 1)"
assert_eq "integration branch resolved" "native-kotlin-compose" "$FIRST"
BRANCH_LINE="$(printf '%s\n' "$OUT" | sed -n 4p)"
assert_eq "audio lane branch" "lane/audio" "$BRANCH_LINE"
if (cd "$T/cfg" 2>/dev/null && python3 .github/scripts/lanes_lookup.py nope-lane >/dev/null 2>&1) || (cd "${SCRIPTS}/../.." && python3 .github/scripts/lanes_lookup.py nope-lane >/dev/null 2>&1); then
  fail "unknown lane must exit non-zero"
else
  ok "unknown lane exits non-zero with stderr message"
fi

echo "== package_logs (artifact packaging) =="
printf 'log data\n' > "$T/p1.log"
printf 'err data\n' > "$T/p2.log"
if package_logs "$T/bundle.tar.gz" "$T/p1.log" "$T/p2.log" "$T/missing.log"; then
  tar -tf "$T/bundle.tar.gz" | grep -q 'p1.log' && ok "package_logs tars existing files, skips missing" || fail "package_logs missing file in tar"
else
  fail "package_logs failed with existing files"
fi
if package_logs "$T/empty-bundle.tar.gz" "$T/definitely-missing.log" 2>/dev/null; then
  fail "package_logs must fail when no files exist"
else
  ok "package_logs fails when no files exist"
fi

echo "== append_step_summary (no GITHUB_STEP_SUMMARY -> silent no-op) =="
if append_step_summary "heading" "green" "branch" "detail" 2>/dev/null; then
  ok "append_step_summary no-ops without GITHUB_STEP_SUMMARY"
else
  fail "append_step_summary should not fail without GITHUB_STEP_SUMMARY"
fi

echo
echo "RESULT: $PASS passed, $FAIL failed"
[ "$FAIL" -eq 0 ] && exit 0 || exit 1
