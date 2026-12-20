#!/usr/bin/env bash
# Unit tests for TSF-MUSIC factory logic (run_opencode_builder.sh helper library).
# Sources the builder with BUILDER_LIB_ONLY=1 so no CI side effects run.
set -u
BUILDER="$(cd "$(dirname "$0")/.." && pwd)/run_opencode_builder.sh"
PASS=0; FAIL=0
ok()   { PASS=$((PASS+1)); echo "  PASS: $1"; }
fail() { FAIL=$((FAIL+1)); echo "  FAIL: $1"; }
assert_eq() { if [ "$2" = "$3" ]; then ok "$1"; else fail "$1 (expected [$2], got [$3])"; fi; }

export BUILDER_LIB_ONLY=1
# shellcheck source=/dev/null
source "$BUILDER"
export BUILDER_LIB_ONLY=0

echo "== compute_wait_seconds (quota-aware, budget-capped backoff) =="
assert_eq "streak0 no-rl baseline cooldown"            "180"  "$(compute_wait_seconds 0 0 0 99999)"
assert_eq "streak1 escalation"                          "900"  "$(compute_wait_seconds 1 0 0 99999)"
assert_eq "streak2 escalation"                          "1500" "$(compute_wait_seconds 2 0 0 99999)"
assert_eq "streak beyond MAX still bounded (no hard stop)" "2100" "$(compute_wait_seconds 5 0 0 99999)"
assert_eq "rate_limited, retryAfter unknown -> 900s default" "900" "$(compute_wait_seconds 0 1 0 99999)"
assert_eq "rate_limited honors retryAfterMs (4200000ms -> 4260s)" "4260" "$(compute_wait_seconds 0 1 4200000 99999)"
assert_eq "retryAfter never shortens streak escalation" "2100" "$(compute_wait_seconds 9 1 1000 99999)"
assert_eq "wait capped by remaining job budget"         "2000" "$(compute_wait_seconds 0 1 4200000 2000)"
assert_eq "immediate dispatch when <60s left"           "0"    "$(compute_wait_seconds 0 1 4200000 30)"
assert_eq "immediate dispatch when already over budget" "0"    "$(compute_wait_seconds 0 1 4200000 -5)"
assert_eq "base wait capped by small remaining"         "100"  "$(compute_wait_seconds 0 0 0 100)"

echo "== file_is_rate_limited / quota_retry_ms_from_file =="
T="$(mktemp -d)"
printf '{"type":"error","error":{"type":"provider.free-limit","status":429,"retryAfterMs":3848000}}\n' > "$T/ev.jsonl"
file_is_rate_limited "$T/ev.jsonl" && ok "detects provider.free-limit 429" || fail "detects provider.free-limit 429"
assert_eq "parses retryAfterMs" "3848000" "$(quota_retry_ms_from_file "$T/ev.jsonl")"
printf '{"type":"text","text":"all good"}\n' > "$T/clean.jsonl"
file_is_rate_limited "$T/clean.jsonl" && fail "false positive on clean file" || ok "no false positive on clean file"
assert_eq "missing file -> 0" "0" "$(quota_retry_ms_from_file "$T/nope.jsonl")"
printf 'noise\n{"error":{"retryAfterMs":1000}}\n{"error":{"retryAfterMs":4235000}}\n' > "$T/ev2.jsonl"
assert_eq "takes LAST retryAfterMs" "4235000" "$(quota_retry_ms_from_file "$T/ev2.jsonl")"
assert_eq "no retryAfter -> 0" "0" "$(quota_retry_ms_from_file "$T/clean.jsonl")"
if [ -f /home/z/my-project/scripts/forensics/run_17/unpacked/tmp/opencode-events.jsonl ]; then
  if file_is_rate_limited /home/z/my-project/scripts/forensics/run_17/unpacked/tmp/opencode-events.jsonl; then
    ok "flags REAL run-17 events.jsonl (429 death evidence)"
  else
    fail "should flag real run-17 events.jsonl"
  fi
  assert_eq "real run-17 retryAfterMs" "3848000" "$(quota_retry_ms_from_file /home/z/my-project/scripts/forensics/run_17/unpacked/tmp/opencode-events.jsonl)"
fi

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

echo "== append_continuity_block (untracked-file, zero-context-loss fix) =="
GT="$T/repo"; mkdir -p "$GT"; ( cd "$GT" && git init -q .
  git config user.email t@t.local; git config user.name t
  mkdir -p .github/workflows native/core/foo/src/main/kotlin
  printf 'workflow v1\n' > .github/workflows/opencode-builder.yml
  printf 'fun a() {}\n' > native/core/foo/src/main/kotlin/A.kt
  printf '# H\n' > HANDOFF.md
  git add -A; git commit -qm base )
BASE="$(git -C "$GT" rev-parse HEAD)"
rm -f /tmp/invariant-summary.md
# simulate agent: brand-new untracked file + modification, then 429 cutoff (oc=1)
printf 'fun b() {}\n' > "$GT/native/core/foo/src/main/kotlin/NewUntracked.kt"
printf 'fun a2() {}\n' >> "$GT/native/core/foo/src/main/kotlin/A.kt"
( cd "$GT" && git add -A && RUN_ID=12345 RUN_MODE=build append_continuity_block "$BASE" 12345 1 1 )
if grep -q 'NewUntracked.kt' "$GT/HANDOFF.md"; then
  ok "untracked file APPEARS in handoff diffstat (edge case #2 fixed)"
else
  fail "untracked file missing from handoff diffstat (edge case #2 NOT fixed)"
fi
grep -q 'Auto-Checkpoint Continuity (run 12345' "$GT/HANDOFF.md" && ok "continuity block written" || fail "continuity block missing"
# regression check: old code path (diff without add) would NOT show it — prove the fix matters:
( cd "$GT" && printf 'fun z() {}\n' > native/core/foo/src/main/kotlin/ZUntracked.kt
  OLD_OUT="$(git diff --stat "$BASE" | head -5)"
  if echo "$OLD_OUT" | grep -q 'ZUntracked.kt'; then fail "control: old diff should NOT show untracked"; else ok "control: old git diff --stat misses untracked (fix is meaningful)"; fi
  rm -f native/core/foo/src/main/kotlin/ZUntracked.kt )

echo "== strip_workflow_edits (BASE_COMMIT workflow strip guard) =="
( cd "$GT" && printf 'workflow v2 EVIL\n' > .github/workflows/opencode-builder.yml
  printf 'fun c() {}\n' > native/core/foo/src/main/kotlin/C.kt
  git add -A; git commit -qm "agent work (workflow touched)" )
strip_output="$( cd "$GT" && RUN_ID=12345 RUN_MODE=build strip_workflow_edits "$BASE" )"
assert_eq "workflow content restored to base" "workflow v1" "$(cat "$GT/.github/workflows/opencode-builder.yml")"
git -C "$GT" log --format=%s -1 HEAD | grep -q "workflow files preserved" && ok "guard recommit message" || fail "guard recommit message"
git -C "$GT" ls-tree -r HEAD --name-only | grep -q 'C.kt' && ok "normal agent code preserved" || fail "normal agent code lost"
git -C "$GT" ls-tree -r HEAD --name-only | grep -q 'NewUntracked.kt' && ok "earlier untracked work preserved" || fail "earlier untracked work lost"
# no-op when workflows untouched
noop="$( cd "$GT" && strip_workflow_edits "$BASE" )"
assert_eq "no-op returns empty when workflows untouched" "" "$noop"

echo
echo "RESULT: $PASS passed, $FAIL failed"
[ "$FAIL" -eq 0 ] && exit 0 || exit 1
