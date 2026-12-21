#!/usr/bin/env bash
set -uo pipefail
# run_orchestrator.sh — the sole integration writer for native-kotlin-compose.
#
# Adopted from the lane-factory blueprint with the mandated fixes:
#   1. NO bot co-author trailer on merge/checkpoint commits.
#   2. Quota-aware engine merged in: pre-flight PROBE_OK provider probe (the
#      agent session is skipped, never burned, when both free models are
#      free-limit throttled on this runner IP) and retryAfterMs-aware,
#      job-budget-capped chain backoff.
#   3. Merging green lane/* branches always re-runs the FULL Gradle +
#      anti-cheat invariant gates on the merged tree before any publish.
#   4. Rejected non-fast-forward pushes rebase onto the new tip and re-verify
#      before publishing (never force-push, never skip verification).
#
# The orchestrator also chains the read-only tester (opencode-tester.yml) after
# every green publication via CHAIN_DISPATCH_TOKEN.

ROOT="$(git rev-parse --show-toplevel)" || exit 2
cd "$ROOT" || exit 2
source .github/scripts/factory_common.sh

INTEGRATION_BRANCH="native-kotlin-compose"
RUN_ID="${GITHUB_RUN_ID:-local-$(date +%s)}"
REQUESTED_MODEL="${OPENCODE_MODEL_INPUT:-opencode/deepseek-v4.1-flash-free#max}"
HEALING_MODEL="opencode/hy4-flash-free"
BUDGET_MINUTES="${OPENCODE_BUDGET_MINUTES:-110}"
CHAIN_DISPATCH_TOKEN="${CHAIN_DISPATCH_TOKEN:-}"
FORCE_RUN="${FORCE_RUN_INPUT:-false}"
BUILDER_PAUSED="${BUILDER_PAUSED_VAR:-${BUILDER_PAUSED:-false}}"
CHAIN_DEPTH="${CHAIN_DEPTH_INPUT:-0}"
ZERO_STREAK="${ZERO_STREAK_INPUT:-0}"
MAX_CHAIN="${MAX_CHAIN_VAR:-8}"
COOLDOWN_SECONDS="${CHAIN_COOLDOWN_SECONDS:-180}"
JOB_BUDGET_MINUTES="${JOB_BUDGET_MINUTES:-150}"
MAX_ZERO_STREAK=3
SECONDS=0
[[ "$BUDGET_MINUTES" =~ ^[0-9]+$ ]] || BUDGET_MINUTES=110
if [ "$BUDGET_MINUTES" -lt 1 ] || [ "$BUDGET_MINUTES" -gt 110 ]; then
  BUDGET_MINUTES=110
fi
[[ "$CHAIN_DEPTH" =~ ^[0-9]+$ ]] || CHAIN_DEPTH=0
[[ "$ZERO_STREAK" =~ ^[0-9]+$ ]] || ZERO_STREAK=0
[[ "$MAX_CHAIN" =~ ^[0-9]+$ ]] || MAX_CHAIN=8
[[ "$COOLDOWN_SECONDS" =~ ^[0-9]+$ ]] || COOLDOWN_SECONDS=180
if [ "$COOLDOWN_SECONDS" -lt 60 ]; then
  COOLDOWN_SECONDS=60
fi
[[ "$JOB_BUDGET_MINUTES" =~ ^[0-9]+$ ]] || JOB_BUDGET_MINUTES=150
RUN_STARTED="$(date +%s)"
LANES=(audio ui-core ui-ai)
MERGED_LANES=()
EVENT_LOG="/tmp/opencode-orchestrator-${RUN_ID}.jsonl"
ERROR_LOG="/tmp/opencode-orchestrator-${RUN_ID}.stderr.log"
: > "$EVENT_LOG"
: > "$ERROR_LOG"

echo "=== OpenCode orchestrator (${RUN_ID}) ==="
if [ "$BUILDER_PAUSED" = "true" ] && [ "$FORCE_RUN" != "true" ]; then
  echo "::notice::BUILDER_PAUSED=true; orchestrator skipped."
  exit 0
fi

for label in "P0-blocker:B60205" "P1-bug:D93F0B" "lane:integration:5319E7" "lane:audio:0E8A16" "lane:ui-core:0E8A16" "lane:ui-ai:0E8A16" "opencode-builder:0E8A16"; do
  gh label create "${label%%:*}" --color "${label##*:}" --force >/dev/null 2>&1 || true
done

git fetch origin "+refs/heads/${INTEGRATION_BRANCH}:refs/remotes/origin/${INTEGRATION_BRANCH}" || exit 2
git checkout -B "$INTEGRATION_BRANCH" "origin/${INTEGRATION_BRANCH}" || exit 2
INITIAL_HEAD="$(git rev-parse HEAD)"
for lane in "${LANES[@]}"; do
  lane_branch="lane/${lane}"
  if ! git ls-remote --exit-code --heads origin "$lane_branch" >/dev/null 2>&1; then
    echo "No remote lane branch yet: ${lane_branch}"
    continue
  fi
  if ! git fetch origin "+refs/heads/${lane_branch}:refs/remotes/origin/${lane_branch}"; then
    echo "Unable to fetch ${lane_branch}; continuing with remaining lanes." >&2
    continue
  fi
  AHEAD="$(git rev-list --count "origin/${INTEGRATION_BRANCH}..origin/${lane_branch}")"
  if [ "$AHEAD" -eq 0 ]; then
    continue
  fi
  # Patch-equivalence guard (#47/#48/#49/#50): a lane whose every commit's
  # patch is already upstream (e.g. integrated via a different commit SHA)
  # must be skipped, not textually merged — the textual merge of identical
  # content that landed through another commit produces spurious conflicts
  # and false P0s. git cherry lists '+' for commits NOT upstream by patch-id.
  UNMERGED_PATCHES="$(git cherry "origin/${INTEGRATION_BRANCH}" "origin/${lane_branch}" | grep -c '^+' || true)"
  if [ "$UNMERGED_PATCHES" -eq 0 ]; then
    echo "${lane_branch} is ${AHEAD} commit(s) ahead but every patch is already integrated upstream; skipping textual merge."
    continue
  fi
  echo "=== Testing ${lane_branch} (${AHEAD} commit(s) ahead, ${UNMERGED_PATCHES} unmerged patch(es)) ==="
  if ! git merge --no-ff --no-commit "origin/${lane_branch}"; then
    MERGE_ERROR="$(git status --short; git diff --name-only --diff-filter=U)"
    git merge --abort
    printf -v ISSUE_BODY 'Unable to merge `%s` into `%s`.\n\nConflict details:\n```text\n%s\n```' "$lane_branch" "$INTEGRATION_BRANCH" "$MERGE_ERROR"
    gh issue create \
      --title "P0: ${lane_branch} merge conflict" \
      --body "$ISSUE_BODY" \
      --label "P0-blocker" --label "lane:${lane}" || echo "::warning::Unable to report merge conflict for ${lane_branch}."
    continue
  fi
  (cd native && ./gradlew testDebugUnitTest assembleDebug --no-daemon --stacktrace) > "/tmp/opencode-orchestrator-${RUN_ID}-${lane}.gradle.log" 2>&1
  GRC=$?
  python3 .github/scripts/verify_invariants.py > "/tmp/opencode-orchestrator-${RUN_ID}-${lane}.invariants.log" 2>&1
  VRC=$?
  if [ "$GRC" -eq 0 ] && [ "$VRC" -eq 0 ]; then
    if git commit -m "merge(${lane}): integrate verified lane"; then
      MERGED_LANES+=("$lane")
      echo "Integrated green lane ${lane}."
    else
      git merge --abort
      echo "Unable to create merge commit for ${lane_branch}." >&2
    fi
  else
    ERROR_TAIL="$(tail -n 100 "/tmp/opencode-orchestrator-${RUN_ID}-${lane}.gradle.log")"
    ERROR_TAIL="${ERROR_TAIL}"$'\n'"$(tail -n 100 "/tmp/opencode-orchestrator-${RUN_ID}-${lane}.invariants.log")"
    git merge --abort
    printf -v ISSUE_BODY 'Candidate `%s` failed integration verification (Gradle=%s, invariants=%s).\n\n```text\n%s\n```' "$lane_branch" "$GRC" "$VRC" "$ERROR_TAIL"
    gh issue create \
      --title "P0: ${lane} lane fails integration gate" \
      --body "$ISSUE_BODY" \
      --label "P0-blocker" --label "lane:${lane}" || echo "::warning::Unable to report failed lane ${lane}."
  fi
done

ALL_LANES_INTEGRATED=1
for lane in "${LANES[@]}"; do
  lane_branch="lane/${lane}"
  if ! git show-ref --verify --quiet "refs/remotes/origin/${lane_branch}" || \
      ! git merge-base --is-ancestor "origin/${lane_branch}" "HEAD"; then
    ALL_LANES_INTEGRATED=0
  fi
done
C_INVARIANTS_PENDING="$(python3 - <<'PY'
import importlib.util
from pathlib import Path

spec = importlib.util.spec_from_file_location("verify_invariants", ".github/scripts/verify_invariants.py")
module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(module)
canonical = {item for item in module.load_canonical_invariants(Path("docs/native-port/INVARIANTS.md")) if item.startswith("C")}
junit = module.parse_junit_results(Path("native"), canonical)
verified = set(junit["verified_ids"])
print(int(bool(canonical - verified)))
PY
)" || C_INVARIANTS_PENDING=1

RUN_AGENT=0
if [ "${#MERGED_LANES[@]}" -eq 0 ] || [ "$C_INVARIANTS_PENDING" -eq 1 ] || [ "$ALL_LANES_INTEGRATED" -eq 1 ]; then
  RUN_AGENT=1
fi

# --- Agent session with the ef7a591 quota-aware probe ----------------------
OC_RC=0
SESSION_SKIPPED=0
QUOTA_RETRY_MS=0
PROBE_STATUS="not-needed (no agent session this run)"
ACTIVE_MODEL="$REQUESTED_MODEL"
if [ "$RUN_AGENT" -eq 1 ] && command -v opencode >/dev/null 2>&1; then
  echo "=== Pre-flight model probe (primary: ${ACTIVE_MODEL}) ==="
  PROBE_STATUS="not-run (opencode unavailable)"
  PROBE_EVENTS="/tmp/probe-orchestrator-events.jsonl"
  PROBE_HEAL_EVENTS="${PROBE_EVENTS%.jsonl}-heal.jsonl"
  probe_model "$ACTIVE_MODEL" "$PROBE_EVENTS" 90
  PROBE_RC=$?
  if [ "$PROBE_RC" -eq 4 ]; then
    QUOTA_RETRY_MS="$(quota_retry_ms_from_file "$PROBE_EVENTS")"
    PROBE_STATUS="rate-limited (429, retryAfterMs=${QUOTA_RETRY_MS})"
    probe_model "$HEALING_MODEL" "$PROBE_HEAL_EVENTS" 90
    HEAL_RC=$?
    if [ "$HEAL_RC" -eq 0 ]; then
      ACTIVE_MODEL="$HEALING_MODEL"
      PROBE_STATUS="failed-over to ${HEALING_MODEL} (primary 429, healing healthy on this IP)"
    else
      HEAL_QUOTA_MS="$(quota_retry_ms_from_file "$PROBE_HEAL_EVENTS")"
      [ "$HEAL_QUOTA_MS" -gt "$QUOTA_RETRY_MS" ] && QUOTA_RETRY_MS="$HEAL_QUOTA_MS"
      SESSION_SKIPPED=1
      PROBE_STATUS="session-skipped (primary + healing both throttled; retryAfterMs=${QUOTA_RETRY_MS})"
      echo "::notice::Both free models are throttled on this runner IP. Skipping the orchestrator agent session; lanes are still merged and verified."
    fi
  elif [ "$PROBE_RC" -eq 0 ]; then
    PROBE_STATUS="healthy"
  else
    PROBE_STATUS="unknown (probe rc=${PROBE_RC}); proceeding with agent session"
  fi
fi

if [ "$RUN_AGENT" -eq 1 ] && [ "$SESSION_SKIPPED" -eq 0 ]; then
  PROMPT_FILE="/tmp/opencode-orchestrator-${RUN_ID}.md"
  cp .github/prompts/orchestrator.md "$PROMPT_FILE"
  OPENCODE_STARTED="$(date +%s)"
  run_opencode_live "$ACTIVE_MODEL" "$BUDGET_MINUTES" "$PROMPT_FILE" "$EVENT_LOG" "$ERROR_LOG"
  OC_RC=$?
  OPENCODE_ELAPSED=$(( $(date +%s) - OPENCODE_STARTED ))
  if [ "$OC_RC" -ne 0 ] && [ "$OPENCODE_ELAPSED" -lt 60 ] && [[ "$ACTIVE_MODEL" == *"#"* ]]; then
    FALLBACK_MODEL="${ACTIVE_MODEL%%#*}"
    echo "::warning::OpenCode failed quickly; retrying ${FALLBACK_MODEL}."
    run_opencode_live "$FALLBACK_MODEL" "$BUDGET_MINUTES" "$PROMPT_FILE" "$EVENT_LOG" "$ERROR_LOG"
    OC_RC=$?
  fi
else
  if [ "$RUN_AGENT" -eq 0 ]; then
    echo "Green lanes merged; nothing else pending. Skipping orchestrator agent run."
  else
    echo "Orchestrator agent session SKIPPED (dead quota on this runner IP)."
  fi
fi

RATE_LIMITED=0
for _rlf in "$EVENT_LOG" "$ERROR_LOG" "/tmp/probe-orchestrator-events.jsonl" "/tmp/probe-orchestrator-events-heal.jsonl"; do
  if file_is_rate_limited "$_rlf"; then RATE_LIMITED=1; break; fi
done
if [ "$RATE_LIMITED" -eq 1 ]; then
  _qm="$(quota_retry_ms_from_file "$EVENT_LOG")"
  [ "$_qm" -gt "$QUOTA_RETRY_MS" ] && QUOTA_RETRY_MS="$_qm"
fi

BASE_COMMIT="$(git merge-base HEAD "origin/${INTEGRATION_BRANCH}" 2>/dev/null || git rev-parse HEAD)"
WORKFLOW_PATHS_FILE="$(mktemp)"
trap 'rm -f -- "$WORKFLOW_PATHS_FILE"' EXIT
git diff --name-only -z "$BASE_COMMIT" HEAD -- .github/workflows/ >> "$WORKFLOW_PATHS_FILE" || exit 2
git diff --name-only -z HEAD -- .github/workflows/ >> "$WORKFLOW_PATHS_FILE" || exit 2
git ls-files --others --exclude-standard -z -- .github/workflows/ >> "$WORKFLOW_PATHS_FILE" || exit 2
sort -zu -o "$WORKFLOW_PATHS_FILE" "$WORKFLOW_PATHS_FILE" || exit 2
while IFS= read -r -d '' path; do
  [ -n "$path" ] || continue
  echo "Restoring prohibited workflow change: $path"
  if git cat-file -e "${BASE_COMMIT}:${path}" 2>/dev/null; then
    git restore --source="$BASE_COMMIT" --staged --worktree -- "$path" || exit 1
  elif git ls-files --error-unmatch -- "$path" >/dev/null 2>&1; then
    git rm --force -- "$path" || exit 1
  else
    rm -f -- "$path" || exit 1
  fi
done < "$WORKFLOW_PATHS_FILE"

REAL_PROGRESS=0
if [ "$(git rev-parse HEAD)" != "$INITIAL_HEAD" ] || ! git diff --quiet "$INITIAL_HEAD" -- || [ -n "$(git ls-files --others --exclude-standard)" ]; then
  REAL_PROGRESS=1
fi
GRC=0
VRC=0
(cd native && ./gradlew testDebugUnitTest assembleDebug --no-daemon --stacktrace) > "/tmp/opencode-orchestrator-${RUN_ID}.gradle.log" 2>&1
GRC=$?
tail -n 200 "/tmp/opencode-orchestrator-${RUN_ID}.gradle.log"
python3 .github/scripts/verify_invariants.py > "/tmp/opencode-orchestrator-${RUN_ID}.invariants.log" 2>&1
VRC=$?
tail -n 40 "/tmp/opencode-orchestrator-${RUN_ID}.invariants.log"

if [ "$REAL_PROGRESS" -eq 1 ] && [ -n "$(git status --porcelain)" ]; then
  git add -A
  if ! git diff --cached --quiet; then
    git commit -m "chore(orchestrator): checkpoint verified integration (oc=${OC_RC}, gradle=${GRC}, invariants=${VRC})" || GRC=1
  fi
fi
if [ "$GRC" -eq 0 ] && [ "$VRC" -eq 0 ] && [ "$REAL_PROGRESS" -eq 1 ]; then
  python3 .github/scripts/verify_invariants.py --update-dashboard
  DASHBOARD_RC=$?
  if [ "$DASHBOARD_RC" -eq 0 ] && [ -n "$(git status --porcelain)" ]; then
    git add WHATS_NOT_BUILT.md
    git commit -m "docs: refresh verified invariant telemetry" || GRC=1
  elif [ "$DASHBOARD_RC" -ne 0 ]; then
    GRC=1
  fi
fi

FINAL_RESULT="green"
if [ "$GRC" -ne 0 ] || [ "$VRC" -ne 0 ]; then
  FINAL_RESULT="red"
fi
NEW_HEAD="$(git rev-parse HEAD)"
if [ "$FINAL_RESULT" = "green" ] && [ "$NEW_HEAD" != "$INITIAL_HEAD" ]; then
  # A rejected non-fast-forward push (e.g. a concurrent runner push to the
  # integration branch during the session — live failure 50603081308) must
  # rebase onto the new tip and RE-RUN both gates before publishing — never
  # force-push and never skip verification.
  PUBLISHED=0
  for push_attempt in 1 2; do
    if git push origin "HEAD:refs/heads/${INTEGRATION_BRANCH}"; then
      PUBLISHED=1
      break
    fi
    echo "::warning::Integration push attempt ${push_attempt} rejected; rebasing onto the new tip and re-verifying."
    if ! git fetch origin "+refs/heads/${INTEGRATION_BRANCH}:refs/remotes/origin/${INTEGRATION_BRANCH}"; then
      break
    fi
    if ! git rebase "origin/${INTEGRATION_BRANCH}"; then
      git rebase --abort
      echo "Unable to rebase onto the updated integration branch." >&2
      break
    fi
    (cd native && ./gradlew testDebugUnitTest assembleDebug --no-daemon --stacktrace) > "/tmp/opencode-orchestrator-${RUN_ID}.republish.gradle.log" 2>&1
    GRC_REPUBLISH=$?
    python3 .github/scripts/verify_invariants.py > "/tmp/opencode-orchestrator-${RUN_ID}.republish.invariants.log" 2>&1
    VRC_REPUBLISH=$?
    if [ "$GRC_REPUBLISH" -ne 0 ] || [ "$VRC_REPUBLISH" -ne 0 ]; then
      echo "Re-verification after rebase failed (Gradle=${GRC_REPUBLISH}, invariants=${VRC_REPUBLISH}); refusing to publish." >&2
      break
    fi
  done
  if [ "$PUBLISHED" -ne 1 ]; then
    FINAL_RESULT="red"
  else
    APK="$(find native/app/build/outputs/apk/debug -maxdepth 1 -type f -name '*.apk' -print -quit 2>/dev/null || true)"
    if [ -n "$APK" ]; then
      # Standardized asset name (matches android-kotlin.yml): the rolling
      # release always exposes exactly one `tsf-music-kotlin-debug.apk`.
      STAGED_APK="/tmp/tsf-music-kotlin-debug.apk"
      if cp "$APK" "$STAGED_APK"; then
        APK="$STAGED_APK"
      fi
      if gh release view nightly-kotlin-debug >/dev/null 2>&1; then
        if gh release upload nightly-kotlin-debug "$APK" --clobber &&
           gh release edit nightly-kotlin-debug --target "$INTEGRATION_BRANCH" --notes "Rolling debug APK from verified integration ${NEW_HEAD:0:8} (run ${RUN_ID})."; then
          echo "Rolling nightly-kotlin-debug release updated."
        else
          echo "::error::Failed to update rolling nightly-kotlin-debug release."
          FINAL_RESULT="red"
        fi
      else
        if gh release create nightly-kotlin-debug "$APK" --prerelease --target "$INTEGRATION_BRANCH" \
          --title "TSF Music Native Kotlin (Nightly Debug APK)" \
          --notes "Rolling debug APK from verified integration ${NEW_HEAD:0:8} (run ${RUN_ID})."; then
          echo "Rolling nightly-kotlin-debug release created."
        else
          echo "::error::Failed to create rolling nightly-kotlin-debug release."
          FINAL_RESULT="red"
        fi
      fi
    else
      echo "::warning::No debug APK was produced; release upload skipped."
    fi
    if [ -n "$CHAIN_DISPATCH_TOKEN" ]; then
      if GH_TOKEN="$CHAIN_DISPATCH_TOKEN" gh workflow run opencode-tester.yml --ref "$INTEGRATION_BRANCH"; then
        echo "Read-only tester dispatched."
      else
        echo "::warning::Unable to dispatch the read-only tester."
      fi
    fi
  fi
fi
if [ "$GRC" -ne 0 ] || [ "$VRC" -ne 0 ]; then
  # Surface the log that actually failed (same rule as the worker): when
  # Gradle passed but the Anti-Cheat gate failed, the Gradle tail is green
  # noise — live failure 50621844145 filed issue #13 with a BUILD SUCCESSFUL
  # tail while the real violations were NO_SILENT_CATCH lines.
  if [ "$VRC" -ne 0 ]; then
    ERROR_TAIL="$(tail -n 100 "/tmp/opencode-orchestrator-${RUN_ID}.invariants.log" 2>/dev/null)"
    if [ "$GRC" -ne 0 ]; then
      ERROR_TAIL="${ERROR_TAIL}"$'\n'"$(tail -n 100 "/tmp/opencode-orchestrator-${RUN_ID}.gradle.log" 2>/dev/null)"
    fi
    [ -n "$ERROR_TAIL" ] || ERROR_TAIL="$(tail -n 100 "$ERROR_LOG" 2>/dev/null)"
  else
    ERROR_TAIL="$(tail -n 100 "/tmp/opencode-orchestrator-${RUN_ID}.gradle.log" 2>/dev/null)"
    [ -n "$ERROR_TAIL" ] || ERROR_TAIL="$(tail -n 100 "$ERROR_LOG" 2>/dev/null)"
  fi
  printf -v ISSUE_BODY 'Integration verification failed (Gradle=%s, invariants=%s). OpenCode exit=%s (session_skipped=%s).\n\n```text\n%s\n```' "$GRC" "$VRC" "$OC_RC" "$SESSION_SKIPPED" "$ERROR_TAIL"
  if ! gh issue create \
    --title "P0: native integration gate failed (${RUN_ID})" \
    --body "$ISSUE_BODY" \
    --label "P0-blocker" --label "lane:integration" --label "opencode-builder"; then
    echo "Unable to create an integration blocker issue." >&2
  fi
fi

ARTIFACT="/tmp/artifact-bundle/opencode-orchestrator-${RUN_ID}.tar.gz"
package_logs "$ARTIFACT" "/tmp/opencode-orchestrator-${RUN_ID}.gradle.log" \
  "/tmp/opencode-orchestrator-${RUN_ID}.invariants.log" \
  "$ERROR_LOG" "$EVENT_LOG" || true
prune_artifacts "opencode-orchestrator-" 2
append_step_summary "Native Kotlin Orchestrator" "$FINAL_RESULT" "$INTEGRATION_BRANCH" \
  "OpenCode=${OC_RC} (session_skipped=${SESSION_SKIPPED}); Gradle=${GRC}; invariants=${VRC}; merged=${MERGED_LANES[*]:-none}; progress=${REAL_PROGRESS}; probe=${PROBE_STATUS}"

# --- Bounded self-chain with quota-aware, job-budget-capped backoff --------
RUN_ELAPSED=$(( $(date +%s) - RUN_STARTED ))
NEXT_ZERO_STREAK="$ZERO_STREAK"
DISPATCH_DEPTH=$((CHAIN_DEPTH + 1))
if [ "${#MERGED_LANES[@]}" -eq 0 ] && [ "$REAL_PROGRESS" -eq 0 ]; then
  NEXT_ZERO_STREAK=$((ZERO_STREAK + 1))
  DISPATCH_DEPTH="$CHAIN_DEPTH"
else
  NEXT_ZERO_STREAK=0
fi
STREAK_OUT="$NEXT_ZERO_STREAK"
[ "$STREAK_OUT" -gt 99 ] && STREAK_OUT=99

NEXT_ACTION="waiting-for-cron"
if [ -z "$CHAIN_DISPATCH_TOKEN" ]; then
  NEXT_ACTION="no-chain-token (add CHAIN_DISPATCH_TOKEN secret; 2h cron fallback)"
elif [ "$BUILDER_PAUSED" = "true" ] && [ "$FORCE_RUN" != "true" ]; then
  NEXT_ACTION="halted (BUILDER_PAUSED=true)"
elif [ "$RUN_ELAPSED" -lt 180 ]; then
  NEXT_ACTION="fast-exit-brake (${RUN_ELAPSED}s < 180s; waiting for 2h cron)"
elif [ "$CHAIN_DEPTH" -ge "$MAX_CHAIN" ]; then
  NEXT_ACTION="chain-cap-reached (${CHAIN_DEPTH}/${MAX_CHAIN}; resets on next 2h cron)"
else
  OPEN_WAVES_CHAIN="$(python3 - <<'PY'
from pathlib import Path

tracker = Path("WHATS_NOT_BUILT.md")
print(sum(1 for line in tracker.read_text(encoding="utf-8").splitlines() if line.startswith("- [ ] **Wave ")) if tracker.is_file() else 1)
PY
)" || OPEN_WAVES_CHAIN=1
  if [ "$OPEN_WAVES_CHAIN" = "0" ] && [ "$FORCE_RUN" != "true" ]; then
    NEXT_ACTION="completed (all waves done)"
  else
    OPEN_INTEGRATION_BLOCKERS="$(gh issue list --state open --label "P0-blocker" --label "lane:integration" --json number --limit 100 2>/dev/null || echo '[]')"
    INTEGRATION_BREAKER="$(python3 -c 'import json,sys; print(len(json.load(sys.stdin)))' <<< "$OPEN_INTEGRATION_BLOCKERS" 2>/dev/null || echo 2)"
    if [ "$INTEGRATION_BREAKER" -ge 2 ]; then
      NEXT_ACTION="circuit-breaker-tripped (${INTEGRATION_BREAKER} open lane:integration P0-blockers; halt for triage)"
    else
      REMAINING_JOB_S=$(( JOB_BUDGET_MINUTES * 60 - SECONDS ))
      WAIT_SECONDS="$(compute_wait_seconds "$NEXT_ZERO_STREAK" "$RATE_LIMITED" "$QUOTA_RETRY_MS" "$REMAINING_JOB_S")"
      if [ "$WAIT_SECONDS" -gt 0 ]; then
        echo "=== Quota-aware cooldown (${WAIT_SECONDS}s) before dispatching orchestrator run ${DISPATCH_DEPTH}/${MAX_CHAIN} (streak ${NEXT_ZERO_STREAK}/${MAX_ZERO_STREAK}, rate_limited=${RATE_LIMITED}, retryAfterMs=${QUOTA_RETRY_MS}, job-remaining ${REMAINING_JOB_S}s) ==="
        sleep "$WAIT_SECONDS"
      else
        echo "=== Job budget nearly exhausted (${REMAINING_JOB_S}s left) — dispatching orchestrator run ${DISPATCH_DEPTH}/${MAX_CHAIN} immediately ==="
      fi
      if GH_TOKEN="$CHAIN_DISPATCH_TOKEN" gh workflow run opencode-orchestrator.yml \
        --ref "$INTEGRATION_BRANCH" \
        -f model="$REQUESTED_MODEL" -f budget_minutes="$BUDGET_MINUTES" \
        -f chain_depth="$DISPATCH_DEPTH" -f zero_streak="$STREAK_OUT" -f force_run=false; then
        NEXT_ACTION="chained-run-${DISPATCH_DEPTH}-dispatched (waited ${WAIT_SECONDS}s, streak ${NEXT_ZERO_STREAK}/${MAX_ZERO_STREAK})"
      else
        NEXT_ACTION="chain-dispatch-failed (HTTP error; 2h cron fallback)"
        echo "::warning::Unable to chain the next orchestrator run."
      fi
    fi
  fi
fi
echo "Orchestrator self-chain: ${NEXT_ACTION}"

[ "$FINAL_RESULT" = "green" ]
