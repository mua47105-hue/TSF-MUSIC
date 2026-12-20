#!/usr/bin/env bash
set -uo pipefail
# factory_common.sh — shared library for the TSF-MUSIC 3-lane parallel factory.
#
# Sourced by run_worker.sh, run_orchestrator.sh, run_tester.sh and the unit
# test harness (.github/scripts/tests/test_factory_logic.sh). It defines ONLY
# functions and constants: no top-level side effects, so sourcing it in tests
# is safe.
#
# The quota-aware engine below is merged verbatim-in-spirit from the proven
# single-lane builder engine (commit ef7a591, runs #13-#22 forensics):
#   - pre-flight provider probe + empirical same-IP failover to the healing model
#   - tightened free-limit 429 detector (no false positives on HTTP-429 test output)
#   - quota-aware, job-budget-capped chain backoff driven by provider retryAfterMs
#   - zero-context-loss handoff continuity (git add BEFORE the diffstat)

# ---------------------------------------------------------------------------
# Quota-aware engine helpers (from ef7a591).
# ---------------------------------------------------------------------------

file_is_rate_limited() {
  # true (0) if an events/stderr file shows an OpenCode provider free-limit hit.
  # TIGHTENED ON PURPOSE: only the provider's own free-limit markers match.
  # A generic HTTP-429 string (for example a JUnit test fixture or Gradle log
  # line like `expected 429 but was 500`) is NOT a provider quota hit and must
  # never trip this detector (live false-positive observed on test output).
  local f="$1"
  [ -f "$f" ] || return 1
  grep -qiE 'provider\.free-limit|FreeUsageLimitError|Free usage limit reached' "$f" 2>/dev/null
}

quota_retry_ms_from_file() {
  # Last retryAfterMs (ms) advertised by the provider in an events/stderr file.
  local f="$1" v
  [ -f "$f" ] || { echo 0; return; }
  v="$(grep -oE '"retryAfterMs"[[:space:]]*:[[:space:]]*[0-9]+' "$f" 2>/dev/null | tail -n 1 | grep -oE '[0-9]+' || true)"
  echo "${v:-0}"
}

compute_wait_seconds() {
  # Pure quota-aware backoff. Args: zero_streak rate_limited quota_retry_ms remaining_job_seconds
  # NEVER waits inside the provider retryAfter window; NEVER exceeds the job budget.
  local streak="$1" rate_limited="$2" quota_ms="$3" remaining="$4"
  local wait="${CHAIN_COOLDOWN_SECONDS:-180}"
  # Already at/over the job budget: dispatch immediately, never sleep.
  if [ "$remaining" -le 0 ]; then
    echo 0
    return
  fi
  case "$streak" in
    0) wait="${CHAIN_COOLDOWN_SECONDS:-180}" ;;
    1) wait=900 ;;
    2) wait=1500 ;;
    *) wait=2100 ;;
  esac
  if [ "$rate_limited" = "1" ]; then
    local quota_wait
    if [ "$quota_ms" -gt 0 ]; then
      quota_wait=$(( quota_ms / 1000 + 60 ))
    else
      quota_wait=900
    fi
    [ "$quota_wait" -gt "$wait" ] && wait="$quota_wait"
  fi
  if [ "$remaining" -gt 0 ] && [ "$wait" -gt "$remaining" ]; then
    wait="$remaining"
  fi
  # Too little room left to sleep safely: dispatch immediately instead.
  [ "$wait" -lt 60 ] && wait=0
  echo "$wait"
}

probe_model() {
  # 1-turn health probe of a free model on THIS runner IP.
  # Returns: 0 healthy | 4 rate-limited (free-limit 429) | 5 slow/timeout | 3 other error
  local model="$1" out_events="$2" timeout_s="${3:-90}"
  : > "$out_events"; : > "${out_events%.jsonl}-stderr.log" 2>/dev/null || true
  timeout --signal=TERM --kill-after=15s "${timeout_s}s" \
    opencode run --standalone --auto --archived --format json --model "$model" \
    'Reply with exactly PROBE_OK and nothing else.' \
    > "$out_events" 2> "${out_events%.jsonl}-stderr.log"
  local rc=$?
  if file_is_rate_limited "$out_events" || file_is_rate_limited "${out_events%.jsonl}-stderr.log"; then
    return 4
  fi
  [ "$rc" -eq 0 ] && return 0
  [ "$rc" -eq 124 ] || [ "$rc" -eq 137 ] && return 5
  return 3
}

prune_handoff_blocks() {
  # Keep handoff files bounded: retain at most the last N "Auto-Checkpoint Continuity" blocks.
  local file="$1" keep="${2:-3}"
  [ -f "$file" ] || return 0
  local blocks
  blocks="$(grep -c '^### Auto-Checkpoint Continuity' "$file" 2>/dev/null || echo 0)"
  [ "$blocks" -le "$keep" ] && return 0
  python3 - "$file" "$keep" <<'PYEOF'
import sys
path, keep = sys.argv[1], int(sys.argv[2])
marker = '### Auto-Checkpoint Continuity'
text = open(path, encoding='utf-8').read()
chunks = text.split(marker)
if len(chunks) <= keep:
    sys.exit(0)
head = chunks[0]
blocks = [marker + c for c in chunks[1:]]
pruned = len(blocks) - keep
new = head + ''.join(blocks[-keep:])
new += f"\n_(history pruned: removed {pruned} older auto-checkpoint block(s) to keep this handoff bounded)_\n"
open(path, 'w', encoding='utf-8').write(new)
PYEOF
}

append_continuity_block() {
  # Zero-context-loss handoff append. REQUIRES `git add` (lane_git_add / git add -A)
  # to have ALREADY run so brand-new untracked files appear in the --cached
  # diffstat (the 429 mid-run cutoff fix from ef7a591).
  # Args: handoff_file base_commit run_id oc_rc rate_limited
  local file="$1" base="$2" run_id="$3" oc_rc="$4" rate_limited="$5"
  {
    printf '\n### Auto-Checkpoint Continuity (run %s, oc=%s, rate_limited=%s)\n' "$run_id" "$oc_rc" "$rate_limited"
    printf '\nUTC timestamp: %s\n\n' "$(date -u '+%Y-%m-%d %H:%M:%S UTC')"
    printf 'Files modified/created in this run (top 25 lines):\n```text\n'
    git diff --cached --stat "$base" | head -n 25
    printf '```\n'
    if [ -f /tmp/invariant-summary.md ]; then
      printf '\nInvariant telemetry:\n'
      grep '^- ' /tmp/invariant-summary.md | head -n 4
    fi
    printf '\nNext run: inspect the files listed above and continue the lane scope without redoing completed work.\n'
  } >> "$file"
  prune_handoff_blocks "$file" 3
}

# ---------------------------------------------------------------------------
# Lane staging / publication helpers.
# ---------------------------------------------------------------------------

lane_git_add() {
  # Stage lane-owned changes WITHOUT the atomic `git add -A -- a/ missing.md`
  # failure mode: when ANY pathspec matches nothing on disk, plain `git add`
  # stages NOTHING ("fatal: pathspec ... did not match any files") and the
  # checkpoint commit is silently skipped — live failure run 50602805422 lost
  # a full green lane session that way. Stage each pathspec only when it
  # exists on disk or is still tracked (so deletions stay staged).
  # Args: allowed pathspecs...
  local path rc=0
  if [ "$#" -eq 0 ]; then
    echo "lane_git_add requires at least one pathspec." >&2
    return 1
  fi
  for path in "$@"; do
    if [ -e "$path" ] || git ls-files --error-unmatch -- "$path" >/dev/null 2>&1; then
      git add -A -- "$path" || rc=1
    fi
  done
  return $rc
}

# ---------------------------------------------------------------------------
# OpenCode session runner + artifact plumbing (from the lane factory).
# ---------------------------------------------------------------------------

run_opencode_live() {
  # Args: model budget_minutes prompt_file event_log error_log
  local model="$1"
  local budget_minutes="$2"
  local prompt_file="$3"
  local event_log="$4"
  local error_log="$5"

  timeout --signal=TERM --kill-after=60s "${budget_minutes}m" \
    opencode run --standalone --auto --archived --format json \
    --model "$model" \
    "$(cat "$prompt_file")" \
    2> >(tee -a "$error_log" >&2) \
    | tee -a "$event_log" \
    | python3 -u -c '
import json
import sys

for line in sys.stdin:
    value = line.strip()
    if not value:
        continue
    try:
        event = json.loads(value)
    except json.JSONDecodeError:
        print(value[:400], flush=True)
        continue
    kind = event.get("type") or event.get("event") or "event"
    if kind in {"tool_use", "tool_call", "tool", "step_start", "step_finish", "error"}:
        name = event.get("name") or event.get("tool") or ""
        message = event.get("message") or event.get("error") or ""
        print(f"[opencode:{kind}] {name} {str(message)[:200]}".strip(), flush=True)
    elif kind in {"text", "message", "assistant"}:
        text = event.get("text") or event.get("content") or ""
        if text:
            print(str(text)[:400], flush=True)
    else:
        print(f"[opencode:{kind}] {value[:240]}", flush=True)
'
  local -a pipeline_status=("${PIPESTATUS[@]}")
  return "${pipeline_status[0]}"
}

prune_artifacts() {
  # Delete all but the newest KEEP artifacts whose name starts with PREFIX.
  # Args: prefix [keep=2]
  local prefix="$1"
  local keep_existing="${2:-2}"
  local repository="${GITHUB_REPOSITORY:-}"
  if [ -z "$repository" ] || ! command -v gh >/dev/null 2>&1; then
    echo "::warning::Cannot prune artifacts: repository context or gh CLI is unavailable."
    return 0
  fi
  local artifact_data
  if ! artifact_data="$(gh api "repos/${repository}/actions/artifacts?per_page=100")"; then
    echo "::warning::Unable to list workflow artifacts for pruning."
    return 0
  fi
  local stale_ids
  stale_ids="$(python3 -c '
import json
import sys

prefix = sys.argv[1]
keep = int(sys.argv[2])
items = json.load(sys.stdin).get("artifacts", [])
items = sorted(
    (item for item in items if item.get("name", "").startswith(prefix)),
    key=lambda item: item.get("created_at", ""),
    reverse=True,
)
for item in items[keep:]:
    print(item["id"])
' "$prefix" "$keep_existing" <<< "$artifact_data")" || {
    echo "::warning::Unable to parse workflow artifact inventory."
    return 0
  }
  while IFS= read -r artifact_id; do
    [ -n "$artifact_id" ] || continue
    if ! gh api --method DELETE "repos/${repository}/actions/artifacts/${artifact_id}" >/dev/null; then
      echo "::warning::Could not delete old artifact ${artifact_id}."
    fi
  done <<< "$stale_ids"
}

package_logs() {
  # Args: artifact_path file...
  local artifact_path="$1"
  shift
  local -a existing_files=()
  local path
  mkdir -p "$(dirname "$artifact_path")"
  for path in "$@"; do
    if [ -f "$path" ]; then
      existing_files+=("$path")
    fi
  done
  if [ "${#existing_files[@]}" -eq 0 ]; then
    echo "No run logs exist to package at ${artifact_path}." >&2
    return 1
  fi
  tar -czf "$artifact_path" -- "${existing_files[@]}"
}

append_step_summary() {
  # Args: heading result branch detail
  local heading="$1"
  local result="$2"
  local branch="$3"
  local detail="$4"
  if [ -n "${GITHUB_STEP_SUMMARY:-}" ]; then
    {
      printf '## %s\n\n' "$heading"
      printf '| Result | Branch | Detail |\n|---|---|---|\n'
      printf '| %s | `%s` | %s |\n' "$result" "$branch" "$detail"
    } >> "$GITHUB_STEP_SUMMARY"
  fi
}
