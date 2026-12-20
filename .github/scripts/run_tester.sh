#!/usr/bin/env bash
set -uo pipefail
# run_tester.sh — read-only QA + headless-emulator audit lane.
#
# Adopted from the lane-factory blueprint with the mandated fixes:
#   1. No co-author trailers (read-only: the tester never commits anyway).
#   2. Quota-aware engine merged in: pre-flight PROBE_OK provider probe; the
#      model audit is SKIPPED (and reported honestly as skipped) when both
#      free models are free-limit throttled on this runner IP — the Gradle,
#      anti-cheat invariant and factory unit-test gates still run in full.
#   3. Read-only enforcement in depth: isolated detached worktree,
#      chmod -R a-w, remote.origin.pushurl=/dev/null, and post-run dirty checks
#      that fail the audit if the tester touched anything.
#
# The Compose UI emulator step (reactivecircus/android-emulator-runner@v2,
# API 36) lives in opencode-tester.yml and only runs when androidTest sources
# exist in the checkout.

ROOT="$(git rev-parse --show-toplevel)" || exit 2
cd "$ROOT" || exit 2
source .github/scripts/factory_common.sh

INTEGRATION_BRANCH="native-kotlin-compose"
RUN_ID="${GITHUB_RUN_ID:-local-$(date +%s)}"
REQUESTED_MODEL="${OPENCODE_MODEL_INPUT:-opencode/deepseek-v4.1-flash-free#max}"
HEALING_MODEL="opencode/hy4-flash-free"
BUDGET_MINUTES="${OPENCODE_BUDGET_MINUTES:-45}"
[[ "$BUDGET_MINUTES" =~ ^[0-9]+$ ]] || BUDGET_MINUTES=45
if [ "$BUDGET_MINUTES" -lt 1 ] || [ "$BUDGET_MINUTES" -gt 45 ]; then
  BUDGET_MINUTES=45
fi

git fetch origin "+refs/heads/${INTEGRATION_BRANCH}:refs/remotes/origin/${INTEGRATION_BRANCH}" || exit 2
git checkout -B "$INTEGRATION_BRANCH" "origin/${INTEGRATION_BRANCH}" || exit 2
INITIAL_HEAD="$(git rev-parse HEAD)"

GRADLE_LOG="/tmp/opencode-tester-${RUN_ID}.gradle.log"
VERIFY_LOG="/tmp/opencode-tester-${RUN_ID}.invariants.log"
(cd native && ./gradlew testDebugUnitTest assembleDebug --no-daemon --stacktrace) > "$GRADLE_LOG" 2>&1
GRC=$?
tail -n 200 "$GRADLE_LOG"
python3 .github/scripts/verify_invariants.py > "$VERIFY_LOG" 2>&1
VRC=$?
tail -n 40 "$VERIFY_LOG"

# --- Quota probe before the read-only model audit ---------------------------
AUDIT_SKIPPED=0
PROBE_STATUS="not-run (opencode unavailable)"
ACTIVE_MODEL="$REQUESTED_MODEL"
PROBE_EVENTS="/tmp/probe-tester-events.jsonl"
PROBE_HEAL_EVENTS="${PROBE_EVENTS%.jsonl}-heal.jsonl"
if command -v opencode >/dev/null 2>&1; then
  echo "=== Pre-flight model probe (primary: ${ACTIVE_MODEL}) ==="
  probe_model "$ACTIVE_MODEL" "$PROBE_EVENTS" 90
  PROBE_RC=$?
  if [ "$PROBE_RC" -eq 4 ]; then
    PROBE_STATUS="rate-limited (429)"
    probe_model "$HEALING_MODEL" "$PROBE_HEAL_EVENTS" 90
    HEAL_RC=$?
    if [ "$HEAL_RC" -eq 0 ]; then
      ACTIVE_MODEL="$HEALING_MODEL"
      PROBE_STATUS="failed-over to ${HEALING_MODEL} (primary 429, healing healthy on this IP)"
    else
      AUDIT_SKIPPED=1
      PROBE_STATUS="audit-skipped (primary + healing both throttled on this IP)"
      echo "::notice::Both free models are throttled on this runner IP. Skipping the model audit; Gradle + invariants + emulator gates still ran."
    fi
  elif [ "$PROBE_RC" -eq 0 ]; then
    PROBE_STATUS="healthy"
  else
    PROBE_STATUS="unknown (probe rc=${PROBE_RC}); proceeding with audit"
  fi
fi
echo "Probe result: ${PROBE_STATUS}"

AUDIT_DIR="/tmp/opencode-tester-worktree-${RUN_ID}"
if [ -e "$AUDIT_DIR" ]; then
  echo "Refusing to overwrite existing audit worktree path: ${AUDIT_DIR}" >&2
  exit 2
fi
if ! git worktree add --detach "$AUDIT_DIR" "$INITIAL_HEAD"; then
  echo "Unable to create isolated tester worktree." >&2
  exit 2
fi
chmod -R a-w "$AUDIT_DIR" || {
  chmod -R u+w "$AUDIT_DIR"
  git worktree remove --force "$AUDIT_DIR"
  exit 2
}
AUDIT_PROMPT="/tmp/opencode-tester-${RUN_ID}.md"
cp .github/prompts/tester_qa.md "$AUDIT_PROMPT"
EVENT_LOG="/tmp/opencode-tester-${RUN_ID}.jsonl"
ERROR_LOG="/tmp/opencode-tester-${RUN_ID}.stderr.log"
: > "$EVENT_LOG"
: > "$ERROR_LOG"
OC_RC=0
if [ "$AUDIT_SKIPPED" -eq 0 ]; then
  (
    cd "$AUDIT_DIR" || exit 2
    GIT_CONFIG_COUNT=1 \
    GIT_CONFIG_KEY_0=remote.origin.pushurl \
    GIT_CONFIG_VALUE_0=/dev/null \
      run_opencode_live "$ACTIVE_MODEL" "$BUDGET_MINUTES" "$AUDIT_PROMPT" "$EVENT_LOG" "$ERROR_LOG"
  )
  OC_RC=$?
  if [ "$OC_RC" -ne 0 ] && [ ! -s "$EVENT_LOG" ] && [[ "$ACTIVE_MODEL" == *"#"* ]]; then
    FALLBACK_MODEL="${ACTIVE_MODEL%%#*}"
    echo "::warning::Tester model failed before emitting events; retrying ${FALLBACK_MODEL}."
    (
      cd "$AUDIT_DIR" || exit 2
      GIT_CONFIG_COUNT=1 GIT_CONFIG_KEY_0=remote.origin.pushurl GIT_CONFIG_VALUE_0=/dev/null \
        run_opencode_live "$FALLBACK_MODEL" "$BUDGET_MINUTES" "$AUDIT_PROMPT" "$EVENT_LOG" "$ERROR_LOG"
    )
    OC_RC=$?
  fi
else
  echo "=== Read-only model audit SKIPPED (dead quota on this runner IP) ==="
fi
WORKTREE_DIRTY="$(git -C "$AUDIT_DIR" status --porcelain)"
if [ -n "$WORKTREE_DIRTY" ] || [ "$(git -C "$AUDIT_DIR" rev-parse HEAD)" != "$INITIAL_HEAD" ]; then
  echo "Read-only tester changed its isolated checkout; audit is invalid." >&2
  printf '%s\n' "$WORKTREE_DIRTY" >&2
  OC_RC=1
fi
chmod -R u+w "$AUDIT_DIR"
git worktree remove --force "$AUDIT_DIR"
if [ "$?" -ne 0 ]; then
  echo "Unable to remove the isolated tester worktree ${AUDIT_DIR}." >&2
  OC_RC=1
fi
if [ "$(git rev-parse HEAD)" != "$INITIAL_HEAD" ] || [ -n "$(git status --porcelain)" ]; then
  echo "Tester changed the integration checkout; refusing all publication." >&2
  OC_RC=1
fi

ARTIFACT="/tmp/artifact-bundle/opencode-tester-${RUN_ID}.tar.gz"
package_logs "$ARTIFACT" "$GRADLE_LOG" "$VERIFY_LOG" "$EVENT_LOG" "$ERROR_LOG" "$PROBE_EVENTS" "$PROBE_HEAL_EVENTS" || true
prune_artifacts "opencode-tester-" 2
AUDIT_SUMMARY="audit=${OC_RC}"
[ "$AUDIT_SKIPPED" -eq 1 ] && AUDIT_SUMMARY="audit=skipped (quota dead on this runner IP)"
append_step_summary "Read-only Native QA" "$([ "$GRC" -eq 0 ] && [ "$VRC" -eq 0 ] && [ "$OC_RC" -eq 0 ] && echo green || echo red)" "$INTEGRATION_BRANCH" \
  "Gradle=${GRC}; invariants=${VRC}; ${AUDIT_SUMMARY}; probe=${PROBE_STATUS}; source publication=disabled"

# A quota-dead skip is not a QA failure: the deterministic gates (Gradle,
# anti-cheat invariants, unit tests, emulator) are the pass/fail evidence.
[ "$GRC" -eq 0 ] && [ "$VRC" -eq 0 ] && { [ "$OC_RC" -eq 0 ] || [ "$AUDIT_SKIPPED" -eq 1 ]; }
