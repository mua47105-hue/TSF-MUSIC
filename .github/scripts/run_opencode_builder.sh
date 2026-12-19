#!/usr/bin/env bash
set -uo pipefail

# Autonomous OpenCode v2 Kotlin Wave Builder + Self-Checkpointing Gate
# Lives on `native-kotlin-compose` so workflow logic evolves without touching `main`.

BRANCH="native-kotlin-compose"
REQUESTED_MODEL="${OPENCODE_MODEL_INPUT:-opencode/deepseek-v4.1-flash-free#max}"
EXTRA_INSTRUCTION="${EXTRA_INSTRUCTION_INPUT:-}"
FORCE_RUN="${FORCE_RUN_INPUT:-false}"
BUDGET_MINUTES="${OPENCODE_BUDGET_MINUTES:-110}"
RUN_ID="${GITHUB_RUN_ID:-local-$(date +%s)}"
REPO_URL="${GITHUB_SERVER_URL:-https://github.com}/${GITHUB_REPOSITORY:-mua47105-hue/TSF-MUSIC}"

echo "=== TSF-MUSIC OpenCode Autonomous Builder (run=${RUN_ID}) ==="
echo "Branch: ${BRANCH} | Budget: ${BUDGET_MINUTES}m | Requested model: ${REQUESTED_MODEL} | Force: ${FORCE_RUN}"

# 1. Ensure standard GitHub Issue labels exist
gh label create "P0-blocker" --color "B60205" --description "Blocks wave completion or breaks build" --force >/dev/null 2>&1 || true
gh label create "P1-bug" --color "D93F0B" --description "Behavioral bug or invariant failure" --force >/dev/null 2>&1 || true
gh label create "P2-gap" --color "FBCA04" --description "Missing parity feature or edge case" --force >/dev/null 2>&1 || true
gh label create "opencode-builder" --color "0E8A16" --description "Managed by OpenCode autonomous builder" --force >/dev/null 2>&1 || true

# 2. 2-strike circuit breaker: halt if >=2 unresolved builder P0-blocker issues exist
OPEN_BREAKERS="$(gh issue list --state open --label "P0-blocker" --label "opencode-builder" --json number,title --limit 20 2>/dev/null || echo '[]')"
BREAKER_COUNT="$(python3 -c 'import sys,json; print(len(json.loads(sys.stdin.read())))' <<< "$OPEN_BREAKERS")"
echo "Open builder P0-blocker issues: ${BREAKER_COUNT}"

if [ "$BREAKER_COUNT" -ge 2 ] && [ "$FORCE_RUN" != "true" ]; then
  echo "::warning::2-strike circuit breaker tripped (${BREAKER_COUNT} open P0-blocker builder issues). Halting to avoid runaway retries. Re-run with force_run=true after reviewing."
  python3 -c 'import sys,json; [print(f"  #{i[\"number\"]}: {i[\"title\"]}") for i in json.loads(sys.stdin.read())]' <<< "$OPEN_BREAKERS"
  exit 0
fi

# 3. Resolve active free model (with safe fallback if catalog rotates)
MODELS_OUT="$(opencode models 2>/dev/null || true)"
echo "=== Free models snapshot ==="
echo "$MODELS_OUT" | grep -iE 'deepseek|free' | head -n 20 || true

ACTIVE_MODEL="$REQUESTED_MODEL"
BASE_ID="${REQUESTED_MODEL%%#*}"
if [ -n "$MODELS_OUT" ] && ! echo "$MODELS_OUT" | grep -qF "$BASE_ID"; then
  if echo "$MODELS_OUT" | grep -qF "opencode/deepseek-v4.1-flash-free"; then
    ACTIVE_MODEL="opencode/deepseek-v4.1-flash-free#max"
  elif echo "$MODELS_OUT" | grep -qF "opencode/hy4-flash-free"; then
    ACTIVE_MODEL="opencode/hy4-flash-free"
  fi
fi
echo "Selected OpenCode model: ${ACTIVE_MODEL}"

# 4. Build prompt file
PROMPT_FILE="/tmp/run-prompt.md"
cp .github/prompts/wave_builder.md "$PROMPT_FILE"
if [ -n "$EXTRA_INSTRUCTION" ]; then
  printf '\n\n---\n### Run-Specific Override\n%s\n' "$EXTRA_INSTRUCTION" >> "$PROMPT_FILE"
fi

# Helper: run OpenCode with live streaming to stdout AND full JSONL capture
run_opencode_live() {
  local model_arg="$1"
  local budget_arg="$2"
  echo "=== Starting OpenCode (${model_arg}, budget ${budget_arg}m) ==="
  set +e
  timeout --signal=TERM --kill-after=60s "${budget_arg}m" \
    opencode run --standalone --auto --archived --format json \
    --model "$model_arg" \
    "$(cat "$PROMPT_FILE")" \
    2> >(tee -a /tmp/opencode-stderr.log >&2) \
    | tee -a /tmp/opencode-events.jsonl \
    | python3 -u -c '
import sys, json
for line in sys.stdin:
    s = line.strip()
    if not s:
        continue
    try:
        ev = json.loads(s)
        et = ev.get("type") or ev.get("event") or "event"
        if et in ("tool_use", "tool_call", "tool", "step_start", "step_finish", "error"):
            name = ev.get("name") or ev.get("tool") or ev.get("part", {}).get("tool", "")
            msg = ev.get("message") or ev.get("error") or ""
            print(f"[opencode:{et}] {name} {str(msg)[:200]}".strip(), flush=True)
        elif et in ("text", "message", "assistant"):
            txt = ev.get("text") or ev.get("part", {}).get("text") or ev.get("content") or ""
            if txt:
                print(str(txt)[:400], flush=True)
        else:
            # Print compact heartbeat for unknown event shapes
            print(f"[opencode:{et}] {s[:240]}", flush=True)
    except Exception:
        print(s[:400], flush=True)
'
  local rc="${PIPESTATUS[0]}"
  set -e
  return "$rc"
}

: > /tmp/opencode-events.jsonl
: > /tmp/opencode-stderr.log

set +e
run_opencode_live "$ACTIVE_MODEL" "$BUDGET_MINUTES"
OC_RC=$?
# If `#variant` is rejected by a rotated catalog entry (fast non-timeout exit), retry without `#variant`
if [ "$OC_RC" -ne 0 ] && [ "$OC_RC" -ne 124 ] && [ "$OC_RC" -ne 143 ] && echo "$ACTIVE_MODEL" | grep -q '#'; then
  FALLBACK_MODEL="${ACTIVE_MODEL%%#*}"
  echo "Variant run exited ${OC_RC}; retrying with ${FALLBACK_MODEL}" >&2
  run_opencode_live "$FALLBACK_MODEL" "$((BUDGET_MINUTES > 10 ? BUDGET_MINUTES - 10 : BUDGET_MINUTES))"
  OC_RC=$?
fi
set -e
echo "=== OpenCode finished (exit=${OC_RC}) ==="

# 5. Independent Gradle verification gate
GRC=0
GRAN="false"
: > /tmp/gradle-gate.log
if [ -f "native/gradlew" ]; then
  GRAN="true"
  chmod +x native/gradlew
  echo "=== Running independent Gradle gate (testDebugUnitTest assembleDebug) ==="
  set +e
  (cd native && ./gradlew testDebugUnitTest assembleDebug --no-daemon --stacktrace) 2>&1 | tee /tmp/gradle-gate.log
  GRC="${PIPESTATUS[0]}"
  set -e
  echo "=== Gradle gate exit=${GRC} ==="
else
  echo "native/gradlew not yet present — skipping Gradle gate."
fi

# 6. Auto-checkpoint any uncommitted changes left on exit/timeout
if [ -n "$(git status --porcelain)" ]; then
  git add -A
  git commit -m "chore(opencode): auto-checkpoint run ${RUN_ID} (oc=${OC_RC}, gradle=${GRC}) [skip ci]" || true
fi

# 7. Rebase-safe push: green -> native-kotlin-compose, red/conflict -> wip/opencode-run-<id> + Issue
git fetch origin "$BRANCH"
AHEAD="$(git rev-list --count "origin/${BRANCH}..HEAD")"
echo "Commits ahead of origin/${BRANCH}: ${AHEAD}"

if [ "$AHEAD" -eq 0 ]; then
  echo "No new commits produced in this run."
  exit 0
fi

PUSH_WIP=0
WIP_REASON=""

if [ "$GRC" -ne 0 ]; then
  PUSH_WIP=1
  WIP_REASON="Gradle gate failed (exit ${GRC})"
else
  set +e
  git rebase "origin/${BRANCH}"
  REBASE_RC=$?
  set -e
  if [ "$REBASE_RC" -ne 0 ]; then
    git rebase --abort || true
    PUSH_WIP=1
    WIP_REASON="Git rebase conflict onto origin/${BRANCH}"
  else
    set +e
    git push origin "HEAD:${BRANCH}"
    PUSH_RC=$?
    set -e
    if [ "$PUSH_RC" -ne 0 ]; then
      PUSH_WIP=1
      WIP_REASON="git push to ${BRANCH} rejected (exit ${PUSH_RC})"
    else
      echo "Pushed green checkpoint cleanly to ${BRANCH}."
    fi
  fi
fi

if [ "$PUSH_WIP" -eq 1 ]; then
  WIP_BRANCH="wip/opencode-run-${RUN_ID}"
  git push origin "HEAD:refs/heads/${WIP_BRANCH}" || true
  echo "Saved WIP to ${WIP_BRANCH} (${WIP_REASON})."
  TAIL_ERR="$(tail -n 45 /tmp/gradle-gate.log | sed 's/`/\\`/g')"
  if [ -z "$TAIL_ERR" ]; then
    TAIL_ERR="$(tail -n 30 /tmp/opencode-stderr.log | sed 's/`/\\`/g')"
  fi
  gh issue create \
    --title "Builder WIP (${WIP_REASON}) — run ${RUN_ID}" \
    --label "P0-blocker,opencode-builder" \
    --body "$(printf 'Automated OpenCode builder run `%s` saved WIP to branch `%s` so `%s` stays green.\n\n- Reason: %s\n- OpenCode exit code: `%s`\n- Gradle exit code: `%s`\n- Workflow run: %s/actions/runs/%s\n\n### Log Tail\n```text\n%s\n```\n\nNext builder run must inspect `origin/%s`, fix the root cause, pass `./gradlew testDebugUnitTest assembleDebug`, close this issue, and delete the remote `%s` branch.' "$RUN_ID" "$WIP_BRANCH" "$BRANCH" "$WIP_REASON" "$OC_RC" "$GRC" "$REPO_URL" "$RUN_ID" "$TAIL_ERR" "$WIP_BRANCH" "$WIP_BRANCH")" || true
fi
