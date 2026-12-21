#!/usr/bin/env bash
set -uo pipefail
# run_worker.sh — isolated 3-lane worker engine (audio | ui-core | ui-ai).
#
# Adopted from the lane-factory blueprint in
# ranigain2-web/experiment-workthrough-kotlinm--tsf-music with the four
# mandated fixes applied:
#   1. NO bot co-author trailer on any commit (real factory identity only).
#   2. The ef7a591 quota-aware engine merged in: pre-flight PROBE_OK provider
#      probe with empirical same-IP failover to the healing model, tightened
#      free-limit-only 429 detection, and retryAfterMs-aware chain backoff
#      capped by JOB_BUDGET_MINUTES.
#   3. Zero-context-loss lane handoff: on a failed/killed OpenCode session the
#      runner appends an Auto-Checkpoint Continuity block (with the FULL
#      staged diffstat, untracked files included) to the lane handoff file.
#   4. Rebase-safe green publication: gates re-run after the final rebase,
#      force-with-lease only, WIP branch + P0 issue on any red gate.

ROOT="$(git rev-parse --show-toplevel)" || exit 2
cd "$ROOT" || exit 2
source .github/scripts/factory_common.sh

LANE_ID="${LANE_ID:-}"
if [ -z "$LANE_ID" ]; then
  echo "LANE_ID must be audio, ui-core, or ui-ai." >&2
  exit 2
fi

mapfile -t LANE_CONFIG < <(python3 .github/scripts/lanes_lookup.py "$LANE_ID") || exit 2
if [ "${#LANE_CONFIG[@]}" -lt 9 ] || [ -z "${LANE_CONFIG[0]:-}" ]; then
  echo "Unable to load valid lane configuration for ${LANE_ID}." >&2
  exit 2
fi
INTEGRATION_BRANCH="${LANE_CONFIG[0]}"
DEFAULT_MODEL="${LANE_CONFIG[1]}"
HEALING_MODEL="${LANE_CONFIG[2]}"
LANE_BRANCH="${LANE_CONFIG[3]}"
HANDOFF_FILE="${LANE_CONFIG[4]}"
ARTIFACT_PREFIX="${LANE_CONFIG[5]}"
ISSUE_LABEL="${LANE_CONFIG[6]}"
LANE_SCOPE="${LANE_CONFIG[7]}"
ALLOWED_PATHS=("${LANE_CONFIG[@]:8}")

RUN_ID="${GITHUB_RUN_ID:-local-$(date +%s)}"
RUN_STARTED="$(date +%s)"
SECONDS=0
FORCE_RUN="${FORCE_RUN_INPUT:-false}"
BUILDER_PAUSED="${BUILDER_PAUSED_VAR:-${BUILDER_PAUSED:-false}}"
CHAIN_DEPTH="${CHAIN_DEPTH_INPUT:-0}"
ZERO_STREAK="${ZERO_STREAK_INPUT:-0}"
MAX_CHAIN="${MAX_CHAIN_VAR:-8}"
BUDGET_MINUTES="${OPENCODE_BUDGET_MINUTES:-110}"
REQUESTED_MODEL="${OPENCODE_MODEL_INPUT:-$DEFAULT_MODEL}"
COOLDOWN_SECONDS="${CHAIN_COOLDOWN_SECONDS:-180}"
# Total wall-clock this job may use (workflow timeout-minutes 165 minus
# setup/post margin). Caps chain backoff sleeps so the job is never killed
# mid-sleep before the dispatch fires.
JOB_BUDGET_MINUTES="${JOB_BUDGET_MINUTES:-150}"
MAX_ZERO_STREAK=3
[[ "$CHAIN_DEPTH" =~ ^[0-9]+$ ]] || CHAIN_DEPTH=0
[[ "$ZERO_STREAK" =~ ^[0-9]+$ ]] || ZERO_STREAK=0
[[ "$MAX_CHAIN" =~ ^[0-9]+$ ]] || MAX_CHAIN=8
[[ "$BUDGET_MINUTES" =~ ^[0-9]+$ ]] || BUDGET_MINUTES=110
if [ "$BUDGET_MINUTES" -lt 1 ] || [ "$BUDGET_MINUTES" -gt 110 ]; then
  BUDGET_MINUTES=110
fi
[[ "$COOLDOWN_SECONDS" =~ ^[0-9]+$ ]] || COOLDOWN_SECONDS=180
if [ "$COOLDOWN_SECONDS" -lt 60 ]; then
  COOLDOWN_SECONDS=60
fi
[[ "$JOB_BUDGET_MINUTES" =~ ^[0-9]+$ ]] || JOB_BUDGET_MINUTES=150

REPO_URL="${GITHUB_SERVER_URL:-https://github.com}/${GITHUB_REPOSITORY:-mua47105-hue/TSF-MUSIC}"

echo "=== OpenCode lane ${LANE_ID} (${RUN_ID}) ==="
if [ "$BUILDER_PAUSED" = "true" ] && [ "$FORCE_RUN" != "true" ]; then
  echo "::notice::BUILDER_PAUSED=true; worker skipped."
  exit 0
fi

OPEN_WAVES="$(python3 - <<'PY'
from pathlib import Path

tracker = Path("WHATS_NOT_BUILT.md")
count = sum(
    1 for line in tracker.read_text(encoding="utf-8").splitlines()
    if line.startswith("- [ ] **Wave ")
) if tracker.is_file() else 1
print(count)
PY
)" || exit 2
if [ "$OPEN_WAVES" = "0" ] && [ "$FORCE_RUN" != "true" ]; then
  echo "::notice::All waves are complete; worker skipped."
  exit 0
fi

for label in "P0-blocker:B60205" "P1-bug:D93F0B" "${ISSUE_LABEL}:0E8A16" "opencode-builder:0E8A16"; do
  gh label create "${label%%:*}" --color "${label##*:}" --force >/dev/null 2>&1 || true
done
OPEN_BLOCKERS="$(gh issue list --state open --label "P0-blocker" --label "$ISSUE_LABEL" --json number,title --limit 100 2>/dev/null)" || {
  echo "Unable to query lane blocker issues; refusing to bypass the strike breaker." >&2
  exit 2
}
BREAKER_COUNT="$(python3 -c 'import json,sys; print(len(json.load(sys.stdin)))' <<< "$OPEN_BLOCKERS")" || exit 2
if [ "$BREAKER_COUNT" -ge 2 ] && [ "$FORCE_RUN" != "true" ]; then
  echo "::warning::Lane ${LANE_ID} 2-strike P0 breaker is open; worker skipped."
  exit 0
fi

git fetch origin "+refs/heads/${INTEGRATION_BRANCH}:refs/remotes/origin/${INTEGRATION_BRANCH}" || {
  echo "Unable to fetch integration branch ${INTEGRATION_BRANCH}." >&2
  exit 2
}
REMOTE_LANE_SHA=""
if git ls-remote --exit-code --heads origin "$LANE_BRANCH" >/dev/null 2>&1; then
  git fetch origin "+refs/heads/${LANE_BRANCH}:refs/remotes/origin/${LANE_BRANCH}" || exit 2
  REMOTE_LANE_SHA="$(git rev-parse "origin/${LANE_BRANCH}")"
  # Patch-equivalence guard (#80): a lane whose every commit's patch is
  # already upstream (e.g. integrated via a different SHA) must be reset
  # onto the integration branch instead of textually rebased — replaying
  # already-integrated patches produces spurious conflicts and false P0s.
  UNMERGED_PATCHES="$(git cherry "origin/${INTEGRATION_BRANCH}" "origin/${LANE_BRANCH}" | grep -c '^+' || true)"
  if [ "${UNMERGED_PATCHES:-1}" -eq 0 ]; then
    echo "${LANE_BRANCH} is fully integrated upstream by patch-id; resetting it onto ${INTEGRATION_BRANCH}."
    git checkout -B "$LANE_BRANCH" "origin/${INTEGRATION_BRANCH}" || exit 2
  else
  git checkout -B "$LANE_BRANCH" "origin/${LANE_BRANCH}" || exit 2
  if ! git rebase "origin/${INTEGRATION_BRANCH}"; then
    # Capture the conflict evidence BEFORE aborting — after `git rebase
    # --abort` the tree is clean and the unmerged-file list is always
    # empty (#80: the P0 issue body shipped with blank conflicts).
    CONFLICT_FILES="$(git diff --name-only --diff-filter=U 2>/dev/null)"
    CONFLICT_STATUS="$(git status --short 2>/dev/null)"
    git rebase --abort || true
    # Rebase conflict: never lose the lane's work. Publish a WIP branch + P0
    # issue so the next run recovers it instead of dying silently.
    WIP_BRANCH="wip/lane-${LANE_ID}-${RUN_ID}"
    git push origin "HEAD:refs/heads/${WIP_BRANCH}" || true
    printf -v ISSUE_BODY 'Unable to rebase `%s` onto `%s` (conflict).\n\nWIP branch: `%s`\n\nConflicts:\n```text\n%s\n%s\n```' "$LANE_BRANCH" "$INTEGRATION_BRANCH" "$WIP_BRANCH" "${CONFLICT_FILES}" "${CONFLICT_STATUS}"
    gh issue create \
      --title "P0: ${LANE_ID} lane rebase conflict (${RUN_ID})" \
      --body "$ISSUE_BODY" \
      --label "P0-blocker" --label "$ISSUE_LABEL" --label "opencode-builder" || true
    exit 1
  fi
  fi
else
  git checkout -B "$LANE_BRANCH" "origin/${INTEGRATION_BRANCH}" || exit 2
fi

INITIAL_HEAD="$(git rev-parse HEAD)"
BASE_COMMIT="$(git merge-base HEAD "origin/${LANE_BRANCH}" 2>/dev/null || git merge-base HEAD "origin/${INTEGRATION_BRANCH}")"
echo "INITIAL_HEAD=${INITIAL_HEAD}"
echo "BASE_COMMIT=${BASE_COMMIT}"

# --- Resolve the active free model (Strike-1 rotation + catalog fallback) ---
ACTIVE_MODEL="$REQUESTED_MODEL"
HEALING_ACTIVE="false"
MODELS_OUT="$(opencode models 2>/dev/null || true)"
if [ "$BREAKER_COUNT" -eq 1 ] && [ -n "$MODELS_OUT" ] && echo "$MODELS_OUT" | grep -qF "$HEALING_MODEL"; then
  ACTIVE_MODEL="$HEALING_MODEL"
  HEALING_ACTIVE="true"
  echo "::notice::Strike 1 active; rotating to ${ACTIVE_MODEL}."
else
  BASE_ID="${REQUESTED_MODEL%%#*}"
  if [ -n "$MODELS_OUT" ] && ! echo "$MODELS_OUT" | grep -qF "$BASE_ID"; then
    if echo "$MODELS_OUT" | grep -qF "opencode/deepseek-v4.1-flash-free"; then
      ACTIVE_MODEL="opencode/deepseek-v4.1-flash-free#max"
    elif echo "$MODELS_OUT" | grep -qF "$HEALING_MODEL"; then
      ACTIVE_MODEL="$HEALING_MODEL"
      HEALING_ACTIVE="true"
    fi
  fi
fi
echo "Selected OpenCode model: ${ACTIVE_MODEL} (cross-model-healing=${HEALING_ACTIVE})"

# --- Pre-flight quota probe on THIS runner IP (ef7a591 engine fix #2) -------
# Failover to the healing model only when it is EMPIRICALLY healthy here and
# now; skip the whole session (and go quota-aware-backoff) only when BOTH free
# models are provider.free-limit throttled on this IP.
SESSION_SKIPPED=0
QUOTA_RETRY_MS=0
PROBE_EVENTS=""
PROBE_HEAL_EVENTS=""
PROBE_STATUS="not-run (opencode unavailable)"
if command -v opencode >/dev/null 2>&1; then
  echo "=== Pre-flight model probe (primary: ${ACTIVE_MODEL}) ==="
  PROBE_EVENTS="/tmp/probe-${LANE_ID}-events.jsonl"
  PROBE_HEAL_EVENTS="${PROBE_EVENTS%.jsonl}-heal.jsonl"
  probe_model "$ACTIVE_MODEL" "$PROBE_EVENTS" 90
  PROBE_RC=$?
  if [ "$PROBE_RC" -eq 4 ]; then
    QUOTA_RETRY_MS="$(quota_retry_ms_from_file "$PROBE_EVENTS")"
    PROBE_STATUS="rate-limited (429, retryAfterMs=${QUOTA_RETRY_MS})"
    echo "::warning::Primary model is free-limit throttled on this runner IP. Probing healing model ${HEALING_MODEL}..."
    probe_model "$HEALING_MODEL" "$PROBE_HEAL_EVENTS" 90
    HEAL_RC=$?
    if [ "$HEAL_RC" -eq 0 ]; then
      ACTIVE_MODEL="$HEALING_MODEL"
      HEALING_ACTIVE="true"
      PROBE_STATUS="failed-over to ${HEALING_MODEL} (primary 429, healing healthy on this IP)"
      echo "::notice::Empirical failover proven on this runner IP: using ${HEALING_MODEL} for this run."
    else
      HEAL_QUOTA_MS="$(quota_retry_ms_from_file "$PROBE_HEAL_EVENTS")"
      [ "$HEAL_QUOTA_MS" -gt "$QUOTA_RETRY_MS" ] && QUOTA_RETRY_MS="$HEAL_QUOTA_MS"
      SESSION_SKIPPED=1
      PROBE_STATUS="session-skipped (primary + healing both throttled; retryAfterMs=${QUOTA_RETRY_MS})"
      echo "::notice::Both free models are throttled on this runner IP. Skipping OpenCode session; chaining with quota-aware backoff."
    fi
  elif [ "$PROBE_RC" -eq 0 ]; then
    PROBE_STATUS="healthy"
  else
    PROBE_STATUS="unknown (probe rc=${PROBE_RC}); proceeding with main session"
  fi
fi
echo "Probe result: ${PROBE_STATUS}"

PROMPT_FILE="/tmp/opencode-worker-${RUN_ID}.md"
# A prompt-build failure must be FATAL: a missing/empty prompt burned three
# live lane runs (16:22Z 2026-12-20, "You must provide a message").
python3 .github/scripts/build_worker_prompt.py \
  .github/prompts/worker_gauntlet.md \
  "$LANE_ID" "$LANE_BRANCH" "$LANE_SCOPE" "${ALLOWED_PATHS[*]}" \
  "$HANDOFF_FILE" "$PROMPT_FILE" || exit 2
[ -s "$PROMPT_FILE" ] || { echo "Worker prompt was not built for lane ${LANE_ID}." >&2; exit 2; }
if [ -n "${EXTRA_INSTRUCTION_INPUT:-}" ]; then
  printf '\n\n## Run-specific focus\n\n%s\n' "$EXTRA_INSTRUCTION_INPUT" >> "$PROMPT_FILE"
fi

EVENT_LOG="/tmp/opencode-lane-${LANE_ID}-${RUN_ID}.jsonl"
ERROR_LOG="/tmp/opencode-lane-${LANE_ID}-${RUN_ID}.stderr.log"
: > "$EVENT_LOG"
: > "$ERROR_LOG"
OC_RC=0
OPENCODE_ELAPSED=0
if [ "$SESSION_SKIPPED" -eq 1 ]; then
  echo "=== OpenCode session SKIPPED (dead quota on this runner IP) ==="
else
  OPENCODE_STARTED="$(date +%s)"
  run_opencode_live "$ACTIVE_MODEL" "$BUDGET_MINUTES" "$PROMPT_FILE" "$EVENT_LOG" "$ERROR_LOG"
  OC_RC=$?
  OPENCODE_ELAPSED=$(( $(date +%s) - OPENCODE_STARTED ))
  if [ "$OC_RC" -ne 0 ] && [ "$OPENCODE_ELAPSED" -lt 60 ] && [[ "$ACTIVE_MODEL" == *"#"* ]]; then
    ACTIVE_MODEL="${ACTIVE_MODEL%%#*}"
    echo "::warning::OpenCode exited in under 60 seconds; retrying model variant fallback ${ACTIVE_MODEL}."
    run_opencode_live "$ACTIVE_MODEL" "$BUDGET_MINUTES" "$PROMPT_FILE" "$EVENT_LOG" "$ERROR_LOG"
    OC_RC=$?
    OPENCODE_ELAPSED=$(( $(date +%s) - OPENCODE_STARTED ))
  fi
  echo "=== OpenCode finished (lane=${LANE_ID}, exit=${OC_RC}, elapsed=${OPENCODE_ELAPSED}s) ==="
fi

RATE_LIMITED=0
for _rlf in "$EVENT_LOG" "$ERROR_LOG" "$PROBE_EVENTS" "$PROBE_HEAL_EVENTS"; do
  [ -n "$_rlf" ] || continue
  if file_is_rate_limited "$_rlf"; then RATE_LIMITED=1; break; fi
done
if [ "$RATE_LIMITED" -eq 1 ]; then
  _qm="$(quota_retry_ms_from_file "$EVENT_LOG")"
  [ "$_qm" -gt "$QUOTA_RETRY_MS" ] && QUOTA_RETRY_MS="$_qm"
fi

if ! bash .github/scripts/enforce_lane_boundary.sh "$BASE_COMMIT" "origin/${INTEGRATION_BRANCH}" "${ALLOWED_PATHS[@]}"; then
  echo "Lane boundary enforcement failed." >&2
  exit 1
fi

LANE_TEST_TASK=""
case "$LANE_ID" in
  audio) LANE_TEST_TASK=":core:audio:testDebugUnitTest" ;;
  ui-core) LANE_TEST_TASK=":feature:core:testDebugUnitTest" ;;
  ui-ai) LANE_TEST_TASK=":feature:ai:testDebugUnitTest" ;;
esac
GRADLE_LOG="/tmp/opencode-lane-${LANE_ID}-${RUN_ID}.gradle.log"
INVARIANTS_LOG="/tmp/opencode-lane-${LANE_ID}-${RUN_ID}.invariants.log"
if [ "$SESSION_SKIPPED" -eq 1 ]; then
  echo "=== Gradle + invariant gates skipped (session skipped by dead quota) ==="
  GRC=0
  VRC=0
else
  if [ -f "native/gradlew" ]; then
    chmod +x native/gradlew
    (cd native && ./gradlew $LANE_TEST_TASK testDebugUnitTest assembleDebug --no-daemon --stacktrace) > "$GRADLE_LOG" 2>&1
    GRC=$?
    tail -n 200 "$GRADLE_LOG"
  else
    GRC=0
    echo "native/gradlew not present; Gradle gate skipped."
  fi
  python3 .github/scripts/verify_invariants.py > "$INVARIANTS_LOG" 2>&1
  VRC=$?
  tail -n 40 "$INVARIANTS_LOG"
fi

REAL_PROGRESS=0
if [ "$(git rev-parse HEAD)" != "$INITIAL_HEAD" ] || ! git diff --quiet "$INITIAL_HEAD" -- || [ -n "$(git ls-files --others --exclude-standard)" ]; then
  REAL_PROGRESS=1
fi

if [ "$REAL_PROGRESS" -eq 1 ] && [ -n "$(git status --porcelain)" ]; then
  if ! lane_git_add "${ALLOWED_PATHS[@]}"; then
    echo "Unable to stage lane-owned changes for the checkpoint commit." >&2
    GRC=1
  fi
  # Zero-context-loss fix: when the session died (e.g. mid-run 429 cutoff),
  # append the continuity block AFTER staging so untracked files appear.
  if [ "$OC_RC" -ne 0 ]; then
    append_continuity_block "$HANDOFF_FILE" "$BASE_COMMIT" "$RUN_ID" "$OC_RC" "$RATE_LIMITED"
    lane_git_add "${ALLOWED_PATHS[@]}" || true
  fi
  if ! git diff --cached --quiet; then
    if ! git commit -m "feat(${LANE_ID}): checkpoint verified lane work (oc=${OC_RC}, gradle=${GRC}, invariants=${VRC})"; then
      GRC=1
    fi
  fi
fi

if [ "$GRC" -eq 0 ] && [ "$VRC" -eq 0 ] && [ "$REAL_PROGRESS" -eq 1 ]; then
  if ! git fetch origin "+refs/heads/${INTEGRATION_BRANCH}:refs/remotes/origin/${INTEGRATION_BRANCH}"; then
    GRC=1
  elif ! git rebase "origin/${INTEGRATION_BRANCH}"; then
    git rebase --abort
    GRC=1
    echo "Latest integration rebase failed; lane will be retained as WIP." >&2
  else
    BASE_COMMIT="$(git merge-base HEAD "origin/${LANE_BRANCH}" 2>/dev/null || git merge-base HEAD "origin/${INTEGRATION_BRANCH}")"
    if ! bash .github/scripts/enforce_lane_boundary.sh "$BASE_COMMIT" "origin/${INTEGRATION_BRANCH}" "${ALLOWED_PATHS[@]}"; then
      GRC=1
    else
      (cd native && ./gradlew testDebugUnitTest assembleDebug --no-daemon --stacktrace) > "$GRADLE_LOG" 2>&1
      GRC=$?
      tail -n 200 "$GRADLE_LOG"
      python3 .github/scripts/verify_invariants.py > "$INVARIANTS_LOG" 2>&1
      VRC=$?
      tail -n 40 "$INVARIANTS_LOG"
      if [ -n "$(git status --porcelain)" ]; then
        lane_git_add "${ALLOWED_PATHS[@]}" || true
        if ! git diff --cached --quiet; then
          git commit -m "chore(${LANE_ID}): checkpoint integration sync" || GRC=1
        fi
      fi
    fi
  fi
fi

FINAL_RESULT="green"
if [ "$GRC" -ne 0 ] || [ "$VRC" -ne 0 ]; then
  FINAL_RESULT="red"
fi
if [ "$REAL_PROGRESS" -eq 1 ] && [ "$FINAL_RESULT" = "green" ]; then
  if [ -n "$REMOTE_LANE_SHA" ]; then
    if ! git push --force-with-lease="refs/heads/${LANE_BRANCH}:${REMOTE_LANE_SHA}" origin "HEAD:refs/heads/${LANE_BRANCH}"; then
      FINAL_RESULT="red"
    fi
  elif ! git push origin "HEAD:refs/heads/${LANE_BRANCH}"; then
    FINAL_RESULT="red"
  fi
fi
if [ "$FINAL_RESULT" = "red" ]; then
  WIP_BRANCH="wip/lane-${LANE_ID}-${RUN_ID}"
  git push origin "HEAD:refs/heads/${WIP_BRANCH}"
  WIP_PUSH_RC=$?
  if [ "$WIP_PUSH_RC" -eq 0 ]; then
    echo "WIP branch published: ${WIP_BRANCH}"
  else
    echo "Unable to publish WIP branch ${WIP_BRANCH} (exit ${WIP_PUSH_RC})." >&2
  fi
  # Surface the log that actually failed the gate: when Gradle passed but the
  # Anti-Cheat invariant gate failed, the Gradle log is green noise and hides
  # the real violation (live failure: issue #3 was filed with a green
  # assembleDebug tail while the true error was a NO_SILENT_CATCH line).
  if [ "$VRC" -ne 0 ]; then
    ERROR_TAIL="$(tail -n 100 "$INVARIANTS_LOG" 2>/dev/null)"
    [ -n "$ERROR_TAIL" ] || ERROR_TAIL="$(tail -n 100 "$ERROR_LOG" 2>/dev/null)"
  elif [ "$GRC" -ne 0 ]; then
    ERROR_TAIL="$(tail -n 100 "$GRADLE_LOG" 2>/dev/null)"
    [ -n "$ERROR_TAIL" ] || ERROR_TAIL="$(tail -n 100 "$ERROR_LOG" 2>/dev/null)"
  else
    ERROR_TAIL="$(tail -n 100 "$ERROR_LOG" 2>/dev/null)"
  fi
  printf -v ISSUE_BODY 'Lane %s failed a required verification gate. WIP branch: `%s` (push exit %s).\n\n- Model: `%s` (cross-model-healing=%s)\n- Probe: %s\n- OpenCode exit: `%s` | Gradle exit: `%s` | invariants exit: `%s`\n- Workflow run: %s/actions/runs/%s\n\n```text\n%s\n```\n\nNext run: recover `%s`, fix the root cause, pass Gradle + `verify_invariants.py`, close this issue, and delete `%s`.' "$LANE_ID" "$WIP_BRANCH" "$WIP_PUSH_RC" "$ACTIVE_MODEL" "$HEALING_ACTIVE" "$PROBE_STATUS" "$OC_RC" "$GRC" "$VRC" "$REPO_URL" "$RUN_ID" "$ERROR_TAIL" "$WIP_BRANCH" "$WIP_BRANCH"
  if ! gh issue create \
    --title "P0: ${LANE_ID} worker gate failed (${RUN_ID})" \
    --body "$ISSUE_BODY" \
    --label "P0-blocker" --label "$ISSUE_LABEL" --label "opencode-builder"; then
    echo "Unable to create the required blocker issue for ${LANE_ID}." >&2
  fi
fi

# Recount open lane blockers AFTER this run's own P0 (if any) was filed, so a
# single legitimate gate catch (Strike 1) can still self-heal through the chain
# while Strike 2 (>= 2 open P0-blockers for this lane) halts the lane cleanly
# via the 2-strike breaker on the next start. Fail-closed: if the recount
# itself fails we assume the breaker is tripped and do not chain red.
OPEN_P0_AFTER="$BREAKER_COUNT"
if [ "$FINAL_RESULT" = "red" ]; then
  if OPEN_P0_LIST="$(gh issue list --state open --label "P0-blocker" --label "$ISSUE_LABEL" --json number --limit 100 2>/dev/null)"; then
    OPEN_P0_AFTER="$(python3 -c 'import json,sys; print(len(json.load(sys.stdin)))' <<< "$OPEN_P0_LIST")"
    [[ "$OPEN_P0_AFTER" =~ ^[0-9]+$ ]] || OPEN_P0_AFTER=2
  else
    OPEN_P0_AFTER=2
  fi
fi
echo "Open lane P0-blockers after run: ${OPEN_P0_AFTER} (pre-run: ${BREAKER_COUNT})"

ARTIFACT="/tmp/artifact-bundle/${ARTIFACT_PREFIX}${RUN_ID}.tar.gz"
package_logs "$ARTIFACT" "$EVENT_LOG" "$ERROR_LOG" "$GRADLE_LOG" "$INVARIANTS_LOG" "$PROBE_EVENTS" "$PROBE_HEAL_EVENTS" || true
prune_artifacts "$ARTIFACT_PREFIX" 2
append_step_summary "OpenCode lane ${LANE_ID}" "$FINAL_RESULT" "$LANE_BRANCH" "OpenCode=${OC_RC} (session_skipped=${SESSION_SKIPPED}); Gradle=${GRC}; invariants=${VRC}; progress=${REAL_PROGRESS}; probe=${PROBE_STATUS}; rate_limited=${RATE_LIMITED} (retryAfterMs=${QUOTA_RETRY_MS})"

# --- Bounded self-chain with quota-aware, job-budget-capped backoff --------
RUN_ELAPSED=$(( $(date +%s) - RUN_STARTED ))
NEXT_ZERO_STREAK="$ZERO_STREAK"
DISPATCH_DEPTH=$((CHAIN_DEPTH + 1))
if [ "$REAL_PROGRESS" -eq 0 ] || [ "$RUN_ELAPSED" -lt 180 ]; then
  NEXT_ZERO_STREAK=$((ZERO_STREAK + 1))
  DISPATCH_DEPTH="$CHAIN_DEPTH"
else
  NEXT_ZERO_STREAK=0
fi
STREAK_OUT="$NEXT_ZERO_STREAK"
[ "$STREAK_OUT" -gt 99 ] && STREAK_OUT=99

NEXT_ACTION="waiting-for-cron"
if [ -z "${CHAIN_DISPATCH_TOKEN:-}" ]; then
  NEXT_ACTION="no-chain-token (add CHAIN_DISPATCH_TOKEN secret; 3-hour lane cron fallback)"
elif [ "$BUILDER_PAUSED" = "true" ] && [ "$FORCE_RUN" != "true" ]; then
  NEXT_ACTION="halted (BUILDER_PAUSED=true)"
elif [ "$RUN_ELAPSED" -lt 180 ]; then
  NEXT_ACTION="fast-exit-brake (${RUN_ELAPSED}s < 180s; waiting for lane cron)"
elif [ "$REAL_PROGRESS" -eq 0 ] && [ "$SESSION_SKIPPED" -eq 0 ]; then
  NEXT_ACTION="zero-progress-brake (streak ${NEXT_ZERO_STREAK}; quota-aware cadence continues)"
elif [ "$CHAIN_DEPTH" -ge "$MAX_CHAIN" ]; then
  NEXT_ACTION="chain-cap-reached (${CHAIN_DEPTH}/${MAX_CHAIN}; resets on next lane cron)"
elif [ "$FINAL_RESULT" != "green" ] && [ "$OPEN_P0_AFTER" -ge 2 ]; then
  NEXT_ACTION="circuit-breaker-tripped (${OPEN_P0_AFTER} open P0-blockers; lane halted for triage)"
else
  REMAINING_JOB_S=$(( JOB_BUDGET_MINUTES * 60 - SECONDS ))
  WAIT_SECONDS="$(compute_wait_seconds "$NEXT_ZERO_STREAK" "$RATE_LIMITED" "$QUOTA_RETRY_MS" "$REMAINING_JOB_S")"
  CHAIN_NOTE="green"
  if [ "$FINAL_RESULT" != "green" ]; then
    CHAIN_NOTE="strike-1 self-heal (next run rotates to ${HEALING_MODEL} and recovers the WIP branch)"
  fi
  if [ "$WAIT_SECONDS" -gt 0 ]; then
    echo "=== Quota-aware cooldown (${WAIT_SECONDS}s) before dispatching chained lane run ${DISPATCH_DEPTH}/${MAX_CHAIN} (streak ${NEXT_ZERO_STREAK}/${MAX_ZERO_STREAK}, rate_limited=${RATE_LIMITED}, retryAfterMs=${QUOTA_RETRY_MS}, job-remaining ${REMAINING_JOB_S}s) ==="
    sleep "$WAIT_SECONDS"
  else
    echo "=== Job budget nearly exhausted (${REMAINING_JOB_S}s left) — dispatching chained lane run ${DISPATCH_DEPTH}/${MAX_CHAIN} immediately ==="
  fi
  if GH_TOKEN="$CHAIN_DISPATCH_TOKEN" gh workflow run opencode-worker.yml \
    --ref "$INTEGRATION_BRANCH" \
    -f lane="$LANE_ID" -f model="$REQUESTED_MODEL" -f budget_minutes="$BUDGET_MINUTES" \
    -f chain_depth="$DISPATCH_DEPTH" -f zero_streak="$STREAK_OUT" -f force_run=false; then
    NEXT_ACTION="chained-run-${DISPATCH_DEPTH}-dispatched (waited ${WAIT_SECONDS}s, streak ${NEXT_ZERO_STREAK}/${MAX_ZERO_STREAK}; ${CHAIN_NOTE})"
  else
    NEXT_ACTION="chain-dispatch-failed (HTTP error; lane cron fallback)"
    echo "::warning::Unable to chain the next worker run."
  fi
fi
echo "Lane ${LANE_ID} self-chain: ${NEXT_ACTION}"

[ "$FINAL_RESULT" = "green" ]
