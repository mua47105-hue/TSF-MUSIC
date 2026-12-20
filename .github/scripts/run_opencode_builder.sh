#!/usr/bin/env bash
set -uo pipefail
# Industrial-grade 24/7 Self-Chaining OpenCode v2 Kotlin Builder & Critic
# Features:
#   - Cross-model self-healing on Strike 1 (DeepSeek V4.1 Flash -> HY4 Flash 1M)
#   - Deterministic anti-cheat & JUnit XML invariant verifier (verify_invariants.py)
#   - Auto-Critic QA mode every Nth chained run
#   - Gzip + auto-prune artifacts (latest 3 runs) + 6 hard safety brakes
# NOTE: Intentionally NO `set -e` so non-zero OpenCode exits NEVER skip gates or pushes.

BRANCH="native-kotlin-compose"
REQUESTED_MODEL="${OPENCODE_MODEL_INPUT:-opencode/deepseek-v4.1-flash-free#max}"
HEALING_MODEL="opencode/hy4-flash-free"
EXTRA_INSTRUCTION="${EXTRA_INSTRUCTION_INPUT:-}"
FORCE_RUN="${FORCE_RUN_INPUT:-false}"
BUDGET_MINUTES="${OPENCODE_BUDGET_MINUTES:-110}"
CHAIN_DEPTH="${CHAIN_DEPTH_INPUT:-0}"
ZERO_STREAK="${ZERO_STREAK_INPUT:-0}"
MAX_ZERO_STREAK=3
MAX_CHAIN="${MAX_CHAIN_VAR:-10}"
CRITIC_EVERY_N="${CRITIC_EVERY_N_VAR:-4}"
BUILDER_PAUSED="${BUILDER_PAUSED_VAR:-false}"
MODE_INPUT="${RUN_MODE_INPUT:-auto}"
COOLDOWN_SECONDS="${CHAIN_COOLDOWN_SECONDS:-180}"
RUN_ID="${GITHUB_RUN_ID:-local-$(date +%s)}"
REPO="${GITHUB_REPOSITORY:-mua47105-hue/TSF-MUSIC}"
REPO_URL="${GITHUB_SERVER_URL:-https://github.com}/${REPO}"
INITIAL_HEAD="$(git rev-parse HEAD 2>/dev/null || echo '')"

[[ "$CHAIN_DEPTH" =~ ^[0-9]+$ ]] || CHAIN_DEPTH=0
[[ "$ZERO_STREAK" =~ ^[0-9]+$ ]] || ZERO_STREAK=0
[[ "$MAX_CHAIN" =~ ^[0-9]+$ ]] || MAX_CHAIN=10
[[ "$CRITIC_EVERY_N" =~ ^[0-9]+$ ]] || CRITIC_EVERY_N=4
[[ "$BUDGET_MINUTES" =~ ^[0-9]+$ ]] || BUDGET_MINUTES=110
[[ "$COOLDOWN_SECONDS" =~ ^[0-9]+$ ]] || COOLDOWN_SECONDS=180

RUN_MODE="build"
if [ "$MODE_INPUT" = "critic" ]; then
  RUN_MODE="critic"
elif [ "$MODE_INPUT" = "auto" ] && [ "$CRITIC_EVERY_N" -gt 0 ] && [ "$CHAIN_DEPTH" -gt 0 ] && [ $((CHAIN_DEPTH % CRITIC_EVERY_N)) -eq 0 ]; then
  RUN_MODE="critic"
fi

echo "=== TSF-MUSIC 24/7 Autonomous Factory (run=${RUN_ID}) ==="
echo "Mode: ${RUN_MODE} | Chain: ${CHAIN_DEPTH}/${MAX_CHAIN} | Budget: ${BUDGET_MINUTES}m | Model: ${REQUESTED_MODEL} | Paused: ${BUILDER_PAUSED}"

# 0. Instant kill-switch
if [ "$BUILDER_PAUSED" = "true" ] && [ "$FORCE_RUN" != "true" ]; then
  echo "::notice::BUILDER_PAUSED=true — halting cleanly."
  exit 0
fi

# 1. Hard stop condition: all 7 waves complete
REMAINING_WAVES="$(grep -c '^- \[ \] \*\*Wave ' WHATS_NOT_BUILT.md 2>/dev/null || echo 1)"
if [ "$REMAINING_WAVES" -eq 0 ] && [ "$FORCE_RUN" != "true" ]; then
  echo "::notice::All waves in WHATS_NOT_BUILT.md are complete! Stopping 24/7 loop."
  exit 0
fi

# 2. Ensure GitHub Issue labels exist
gh label create "P0-blocker" --color "B60205" --description "Blocks wave completion or breaks build" --force >/dev/null 2>&1 || true
gh label create "P1-bug" --color "D93F0B" --description "Behavioral bug or invariant failure" --force >/dev/null 2>&1 || true
gh label create "P2-gap" --color "FBCA04" --description "Missing parity feature or edge case" --force >/dev/null 2>&1 || true
gh label create "opencode-builder" --color "0E8A16" --description "Managed by OpenCode autonomous factory" --force >/dev/null 2>&1 || true

# 3. 2-strike circuit breaker + Strike-1 Cross-Model Self-Healing
OPEN_BREAKERS="$(gh issue list --state open --label "P0-blocker" --label "opencode-builder" --json number,title --limit 20 2>/dev/null || echo '[]')"
BREAKER_COUNT="$(python3 -c 'import sys,json; print(len(json.loads(sys.stdin.read())))' <<< "$OPEN_BREAKERS" 2>/dev/null || echo 0)"
echo "Open P0-blocker builder issues: ${BREAKER_COUNT}"

if [ "$BREAKER_COUNT" -ge 2 ] && [ "$FORCE_RUN" != "true" ]; then
  echo "::warning::2-strike circuit breaker tripped (${BREAKER_COUNT} open P0-blocker issues). Halting until resolved or force_run=true."
  python3 -c 'import sys,json; [print(f"  #{i[\"number\"]}: {i[\"title\"]}") for i in json.loads(sys.stdin.read())]' <<< "$OPEN_BREAKERS" || true
  exit 0
fi

# 4. Resolve active free model (with Strike-1 cross-model rotation + catalog fallback)
MODELS_OUT="$(opencode models 2>/dev/null || true)"
echo "=== Free models snapshot ==="
echo "$MODELS_OUT" | grep -iE 'deepseek|hy4|free' | head -n 20 || true

ACTIVE_MODEL="$REQUESTED_MODEL"
HEALING_ACTIVE="false"
if [ "$BREAKER_COUNT" -eq 1 ] && [ -n "$MODELS_OUT" ] && echo "$MODELS_OUT" | grep -qF "$HEALING_MODEL"; then
  ACTIVE_MODEL="$HEALING_MODEL"
  HEALING_ACTIVE="true"
  echo "::notice::Cross-model self-healing active (Strike 1 -> ${HEALING_MODEL} to break blind spots)"
else
  BASE_ID="${REQUESTED_MODEL%%#*}"
  if [ -n "$MODELS_OUT" ] && ! echo "$MODELS_OUT" | grep -qF "$BASE_ID"; then
    if echo "$MODELS_OUT" | grep -qF "opencode/deepseek-v4.1-flash-free"; then
      ACTIVE_MODEL="opencode/deepseek-v4.1-flash-free#max"
    elif echo "$MODELS_OUT" | grep -qF "$HEALING_MODEL"; then
      ACTIVE_MODEL="$HEALING_MODEL"
    fi
  fi
fi
echo "Selected OpenCode model: ${ACTIVE_MODEL} (cross-model-healing=${HEALING_ACTIVE})"

# 5. Assemble prompt (builder vs critic)
PROMPT_FILE="/tmp/run-prompt.md"
if [ "$RUN_MODE" = "critic" ]; then
  cp .github/prompts/wave_critic.md "$PROMPT_FILE"
else
  cp .github/prompts/wave_builder.md "$PROMPT_FILE"
fi
if [ -n "$EXTRA_INSTRUCTION" ]; then
  printf '\n\n---\n### Run-Specific Override\n%s\n' "$EXTRA_INSTRUCTION" >> "$PROMPT_FILE"
fi

run_opencode_live() {
  local model_arg="$1"
  local budget_arg="$2"
  echo "=== Starting OpenCode [${RUN_MODE}] (${model_arg}, budget ${budget_arg}m) ==="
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
            print(f"[opencode:{et}] {s[:240]}", flush=True)
    except Exception:
        print(s[:400], flush=True)
'
  return "${PIPESTATUS[0]}"
}

: > /tmp/opencode-events.jsonl
: > /tmp/opencode-stderr.log

START_TS="$(date +%s)"
run_opencode_live "$ACTIVE_MODEL" "$BUDGET_MINUTES"
OC_RC=$?
ELAPSED=$(( $(date +%s) - START_TS ))

# Fast-fail (<60s) variant fallback
if [ "$OC_RC" -ne 0 ] && [ "$ELAPSED" -lt 60 ] && echo "$ACTIVE_MODEL" | grep -q '#'; then
  FALLBACK_MODEL="${ACTIVE_MODEL%%#*}"
  echo "Variant run failed quickly (${ELAPSED}s, exit ${OC_RC}); retrying with ${FALLBACK_MODEL}" >&2
  START_TS="$(date +%s)"
  run_opencode_live "$FALLBACK_MODEL" "$BUDGET_MINUTES"
  OC_RC=$?
  ELAPSED=$(( $(date +%s) - START_TS ))
fi
echo "=== OpenCode finished (mode=${RUN_MODE}, exit=${OC_RC}, elapsed=${ELAPSED}s) ==="

RATE_LIMITED=0
if grep -qiE 'provider\.free-limit|Free usage limit reached|"status":\s*429|status.: 429' /tmp/opencode-events.jsonl /tmp/opencode-stderr.log 2>/dev/null; then
  RATE_LIMITED=1
fi

# 6. Independent Gradle gate
GRC=0
: > /tmp/gradle-gate.log
if [ -f "native/gradlew" ]; then
  chmod +x native/gradlew
  echo "=== Running independent Gradle gate (testDebugUnitTest assembleDebug) ==="
  (cd native && ./gradlew testDebugUnitTest assembleDebug --no-daemon --stacktrace) 2>&1 | tee /tmp/gradle-gate.log
  GRC="${PIPESTATUS[0]}"
  echo "=== Gradle gate exit=${GRC} ==="
else
  echo "native/gradlew not yet present — skipping Gradle gate."
fi

# Check for source progress independently of telemetry dashboard edits.
git fetch origin "$BRANCH" || true
BASE_COMMIT="$(git merge-base HEAD "origin/${BRANCH}" 2>/dev/null || echo "$INITIAL_HEAD")"
AGENT_COMMITS="$(git rev-list --count "${BASE_COMMIT}..HEAD" 2>/dev/null || echo 0)"
AGENT_DIRTY="$(git status --porcelain)"
REAL_PROGRESS=0
if [ "$AGENT_COMMITS" -gt 0 ] || [ -n "$AGENT_DIRTY" ]; then
  REAL_PROGRESS=1
fi

# 6b. Deterministic Anti-Cheat & JUnit XML Invariant Telemetry Gate
VRC=0
if [ -f ".github/scripts/verify_invariants.py" ]; then
  echo "=== Running deterministic anti-cheat & invariant verifier ==="
  if [ "$REAL_PROGRESS" -eq 1 ]; then
    python3 .github/scripts/verify_invariants.py --update-dashboard 2>&1 | tee /tmp/verify-gate.log
  else
    python3 .github/scripts/verify_invariants.py 2>&1 | tee /tmp/verify-gate.log
  fi
  VRC="${PIPESTATUS[0]}"
  echo "=== Anti-cheat verifier exit=${VRC} ==="
fi

# 7. Auto-checkpoint uncommitted files (including updated telemetry dashboard)
if [ "$REAL_PROGRESS" -eq 1 ] && { [ -n "$(git status --porcelain)" ] || [ "$OC_RC" -ne 0 ]; }; then
  if [ "$OC_RC" -ne 0 ]; then
    {
      printf '\n### Auto-Checkpoint Continuity (run %s, oc=%s, rate_limited=%s)\n' "$RUN_ID" "$OC_RC" "$RATE_LIMITED"
      printf '\nUTC timestamp: %s\n\n' "$(date -u '+%Y-%m-%d %H:%M:%S UTC')"
      printf 'Files modified/created in this run (top 25 lines):\n```text\n'
      git diff --stat "$BASE_COMMIT" | head -n 25
      printf '```\n'
      if [ -f /tmp/invariant-summary.md ]; then
        printf '\nInvariant telemetry:\n'
        grep '^- ' /tmp/invariant-summary.md | head -n 4
      fi
      printf '\nNext run: inspect the files listed above and continue the active wave without redoing completed work.\n'
    } >> HANDOFF.md
  fi
  git add -A
  git commit -m "chore(opencode-${RUN_MODE}): auto-checkpoint run ${RUN_ID} (oc=${OC_RC}, gradle=${GRC}, cheat=${VRC}) [skip ci]" || true
fi

# 7b. Strip any accidental .github/workflows/* edits (GITHUB_TOKEN cannot push workflow files)
WF_TOUCHED="$(git diff --name-only "${BASE_COMMIT}..HEAD" -- .github/workflows/ 2>/dev/null || true)"
if [ -n "$WF_TOUCHED" ]; then
  echo "::warning::Stripping .github/workflows/* edits so GITHUB_TOKEN push succeeds: ${WF_TOUCHED}"
  git reset --soft "$BASE_COMMIT"
  git reset HEAD -- .github/workflows/ 2>/dev/null || true
  git checkout "$BASE_COMMIT" -- .github/workflows/ 2>/dev/null || true
  git clean -fd -- .github/workflows/ 2>/dev/null || true
  git add -A
  if ! git diff --cached --quiet; then
    git commit -m "feat(native-port): opencode ${RUN_MODE} run ${RUN_ID} (workflow files preserved)" || true
  fi
fi

# 8. Rebase-safe push
AHEAD="$(git rev-list --count "origin/${BRANCH}..HEAD" 2>/dev/null || echo 0)"
echo "Commits ahead of origin/${BRANCH}: ${AHEAD}"

PUSH_STATUS="no-changes"
APK_STATUS="skipped"
PUSH_WIP=0
WIP_REASON=""

if [ "$AHEAD" -gt 0 ]; then
  if [ "$GRC" -ne 0 ]; then
    PUSH_WIP=1
    WIP_REASON="Gradle gate failed (exit ${GRC})"
  elif [ "$VRC" -ne 0 ]; then
    PUSH_WIP=1
    WIP_REASON="Anti-cheat gate failed (stubs / forbidden RNG detected)"
  else
    if ! git rebase "origin/${BRANCH}"; then
      git rebase --abort || true
      PUSH_WIP=1
      WIP_REASON="Git rebase conflict onto origin/${BRANCH}"
    else
      if ! git push origin "HEAD:${BRANCH}"; then
        PUSH_WIP=1
        WIP_REASON="git push to ${BRANCH} rejected"
      else
        PUSH_STATUS="pushed-green"
        echo "=== Pushed green checkpoint cleanly to ${BRANCH} ==="
        APK_FILE="$(find native/app/build/outputs/apk/debug -maxdepth 2 -type f -name '*.apk' -print -quit 2>/dev/null || true)"
        if [ -z "$APK_FILE" ]; then
          APK_STATUS="no-apk-yet"
        elif cp "$APK_FILE" /tmp/tsf-music-kotlin-debug.apk; then
          APK_NOTES="Rolling debug APK built by the autonomous Kotlin factory for ${BRANCH}."
          if gh release view nightly-kotlin-debug >/dev/null 2>&1; then
            if gh release upload nightly-kotlin-debug /tmp/tsf-music-kotlin-debug.apk --clobber &&
              gh release edit nightly-kotlin-debug --target "$BRANCH" --notes "$APK_NOTES"; then
              APK_STATUS="updated"
            else
              APK_STATUS="failed"
              echo "::warning::Failed to update nightly-kotlin-debug release."
            fi
          elif gh release create nightly-kotlin-debug /tmp/tsf-music-kotlin-debug.apk \
            --prerelease --target "$BRANCH" \
            --title "TSF Music Native Kotlin (Nightly Debug APK)" \
            --notes "$APK_NOTES"; then
            APK_STATUS="created"
          else
            APK_STATUS="failed"
            echo "::warning::Failed to create nightly-kotlin-debug release."
          fi
        else
          APK_STATUS="failed"
          echo "::warning::Failed to stage debug APK for nightly-kotlin-debug release."
        fi
      fi
    fi
  fi
fi

if [ "$PUSH_WIP" -eq 1 ]; then
  WIP_BRANCH="wip/opencode-run-${RUN_ID}"
  git push origin "HEAD:refs/heads/${WIP_BRANCH}" || true
  PUSH_STATUS="pushed-wip (${WIP_BRANCH})"
  echo "=== Saved WIP to ${WIP_BRANCH} (${WIP_REASON}) ==="
  if [ "$VRC" -ne 0 ] && [ -s /tmp/verify-gate.log ]; then
    TAIL_ERR="$(tail -n 45 /tmp/verify-gate.log | sed 's/`/\\`/g')"
  else
    TAIL_ERR="$(tail -n 45 /tmp/gradle-gate.log | sed 's/`/\\`/g')"
  fi
  if [ -z "$TAIL_ERR" ]; then
    TAIL_ERR="$(tail -n 30 /tmp/opencode-stderr.log | sed 's/`/\\`/g')"
  fi
  gh issue create \
    --title "Builder WIP (${WIP_REASON}) — run ${RUN_ID}" \
    --label "P0-blocker,opencode-builder" \
    --body "$(printf 'Automated OpenCode `%s` run `%s` saved WIP to branch `%s` so `%s` stays green.\n\n- Reason: %s\n- Model: `%s` (cross-model-healing=%s)\n- OpenCode exit: `%s` | Gradle exit: `%s` | Anti-cheat exit: `%s`\n- Workflow run: %s/actions/runs/%s\n\n### Log Tail\n```text\n%s\n```\n\nNext builder run must inspect `origin/%s`, fix the root cause, pass Gradle + `verify_invariants.py`, close this issue, and delete `origin/%s`.' "$RUN_MODE" "$RUN_ID" "$WIP_BRANCH" "$BRANCH" "$WIP_REASON" "$ACTIVE_MODEL" "$HEALING_ACTIVE" "$OC_RC" "$GRC" "$VRC" "$REPO_URL" "$RUN_ID" "$TAIL_ERR" "$WIP_BRANCH" "$WIP_BRANCH")" || true
fi

# 9. Compress logs (~1-2 MB) + auto-prune old artifacts (keep latest 3)
mkdir -p /tmp/artifact-bundle
tar -czf "/tmp/artifact-bundle/logs-${RUN_ID}.tar.gz" \
  /tmp/opencode-events.jsonl /tmp/opencode-stderr.log /tmp/gradle-gate.log /tmp/verify-gate.log /tmp/invariant-report.json 2>/dev/null || true
cp HANDOFF.md WHATS_NOT_BUILT.md /tmp/artifact-bundle/ 2>/dev/null || true

echo "=== Auto-pruning old opencode-run-* artifacts (keeping latest 3) ==="
PRUNED=0
while read -r ART_ID; do
  [ -n "$ART_ID" ] || continue
  if gh api -X DELETE "repos/${REPO}/actions/artifacts/${ART_ID}" >/dev/null 2>&1; then
    PRUNED=$((PRUNED + 1))
  else
    echo "::warning::Failed to prune artifact ${ART_ID} (check actions:write permission)."
  fi
done < <(gh api --paginate "repos/${REPO}/actions/artifacts?per_page=100" \
  --jq '[.artifacts[] | select(.expired == false and (.name | startswith("opencode-run-")))] | sort_by(.created_at) | reverse | .[3:] | .[].id' \
  2>/dev/null)
echo "Pruned ${PRUNED} old artifact(s)."

# 10. Decide whether to immediately chain the next run (24/7 loop with all safety brakes)
NEXT_ACTION="waiting-for-hourly-cron"
REMAINING_WAVES_AFTER="$(grep -c '^- \[ \] \*\*Wave ' WHATS_NOT_BUILT.md 2>/dev/null || echo 1)"
NEXT_DEPTH=$((CHAIN_DEPTH + 1))
NEXT_ZERO_STREAK="$ZERO_STREAK"
DISPATCH_DEPTH="$NEXT_DEPTH"
WAIT_SECONDS="$COOLDOWN_SECONDS"

if [ -z "${CHAIN_DISPATCH_TOKEN:-}" ]; then
  NEXT_ACTION="no-chain-token (add CHAIN_DISPATCH_TOKEN secret; hourly cron active)"
elif [ "$BUILDER_PAUSED" = "true" ]; then
  NEXT_ACTION="halted (BUILDER_PAUSED=true)"
elif [ "$REMAINING_WAVES_AFTER" -eq 0 ]; then
  NEXT_ACTION="completed (all 7 waves done!)"
elif [ "$NEXT_DEPTH" -gt "$MAX_CHAIN" ]; then
  NEXT_ACTION="chain-cap-reached (${CHAIN_DEPTH}/${MAX_CHAIN}; resets on next hourly :17 cron)"
else
  OPEN_BREAKERS_AFTER="$(gh issue list --state open --label "P0-blocker" --label "opencode-builder" --json number --limit 20 2>/dev/null || echo '[]')"
  BREAKER_AFTER="$(python3 -c 'import sys,json; print(len(json.loads(sys.stdin.read())))' <<< "$OPEN_BREAKERS_AFTER" 2>/dev/null || echo 0)"
  if [ "$BREAKER_AFTER" -ge 2 ]; then
    NEXT_ACTION="circuit-breaker-tripped (${BREAKER_AFTER} open P0-blockers)"
  else
    if [ "$RUN_MODE" = "build" ] && { [ "$REAL_PROGRESS" -eq 0 ] || [ "$ELAPSED" -lt 180 ]; }; then
      NEXT_ZERO_STREAK=$((ZERO_STREAK + 1))
      if [ "$NEXT_ZERO_STREAK" -gt "$MAX_ZERO_STREAK" ]; then
        NEXT_ACTION="zero-progress-backoff-exhausted (${NEXT_ZERO_STREAK}/${MAX_ZERO_STREAK}; waiting for hourly :17 cron)"
      else
        DISPATCH_DEPTH="$CHAIN_DEPTH"
        case "$NEXT_ZERO_STREAK" in
          1) WAIT_SECONDS=900 ;;
          2) WAIT_SECONDS=1500 ;;
          *) WAIT_SECONDS=2100 ;;
        esac
      fi
    else
      NEXT_ZERO_STREAK=0
      DISPATCH_DEPTH="$NEXT_DEPTH"
      if [ "$RATE_LIMITED" -eq 1 ]; then
        WAIT_SECONDS=900
      fi
    fi

    if [ "$NEXT_ACTION" = "waiting-for-hourly-cron" ]; then
      echo "=== Cooldown (${WAIT_SECONDS}s) before dispatching chained run ${DISPATCH_DEPTH}/${MAX_CHAIN} (zero streak ${NEXT_ZERO_STREAK}/${MAX_ZERO_STREAK}) ==="
      sleep "$WAIT_SECONDS"
      DISPATCH_CODE="$(curl -s -o /tmp/chain-dispatch.out -w "%{http_code}" \
        -X POST \
        -H "Accept: application/vnd.github+json" \
        -H "Authorization: Bearer ${CHAIN_DISPATCH_TOKEN}" \
        "https://api.github.com/repos/${REPO}/actions/workflows/opencode-builder.yml/dispatches" \
        -d "{\"ref\":\"${BRANCH}\",\"inputs\":{\"model\":\"${REQUESTED_MODEL}\",\"budget_minutes\":\"${BUDGET_MINUTES}\",\"chain_depth\":\"${DISPATCH_DEPTH}\",\"zero_streak\":\"${NEXT_ZERO_STREAK}\",\"mode\":\"auto\"}}")"
      if [ "$DISPATCH_CODE" = "204" ]; then
        NEXT_ACTION="chained-run-${DISPATCH_DEPTH}-dispatched"
        echo "=== Dispatched next chained run (depth=${DISPATCH_DEPTH}/${MAX_CHAIN}, zero streak ${NEXT_ZERO_STREAK}/${MAX_ZERO_STREAK}) ==="
      else
        NEXT_ACTION="chain-dispatch-failed (HTTP ${DISPATCH_CODE}; hourly :17 cron fallback)"
        echo "::warning::Chain dispatch returned HTTP ${DISPATCH_CODE}: $(cat /tmp/chain-dispatch.out)"
      fi
    fi
  fi
fi

# 11. Write Mission Control Step Summary dashboard
if [ -n "${GITHUB_STEP_SUMMARY:-}" ]; then
  {
    echo "## TSF-MUSIC Autonomous Kotlin Factory — Run \`${RUN_ID}\`"
    echo "| Field | Value |"
    echo "|---|---|"
    echo "| Mode | \`${RUN_MODE}\` |"
    echo "| Model | \`${ACTIVE_MODEL}\` (cross-model-healing: \`${HEALING_ACTIVE}\`) |"
    echo "| Chain Depth | \`${CHAIN_DEPTH} / ${MAX_CHAIN}\` (Critic every ${CRITIC_EVERY_N}) |"
    echo "| Rate Limited | \`$([ "$RATE_LIMITED" -eq 1 ] && echo yes || echo no)\` |"
    echo "| Zero Streak | \`${ZERO_STREAK}/${MAX_ZERO_STREAK}\` |"
    echo "| Elapsed | \`${ELAPSED}s\` (OpenCode exit \`${OC_RC}\`) |"
    echo "| Gates | Gradle \`exit ${GRC}\` · Anti-Cheat \`exit ${VRC}\` |"
    echo "| Commits / Push | \`${AHEAD}\` commits → \`${PUSH_STATUS}\` |"
    echo "| Rolling APK | \`${APK_STATUS}\` |"
    echo "| Next Action | \`${NEXT_ACTION}\` |"
    echo ""
    if [ -f /tmp/invariant-summary.md ]; then
      cat /tmp/invariant-summary.md
    fi
  } >> "$GITHUB_STEP_SUMMARY"
fi

echo "=== Summary: mode=${RUN_MODE} model=${ACTIVE_MODEL} commits=${AHEAD} push=${PUSH_STATUS} next=${NEXT_ACTION} ==="
exit 0
