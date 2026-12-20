#!/usr/bin/env bash
set -uo pipefail

if [ "$#" -lt 3 ]; then
  echo "Usage: $0 BASE_COMMIT INTEGRATION_REF ALLOWED_PATH..." >&2
  exit 2
fi

BASE_COMMIT="$1"
INTEGRATION_REF="$2"
shift 2
ALLOWED_PATHS=("$@")

if ! git rev-parse --verify "${BASE_COMMIT}^{commit}" >/dev/null 2>&1; then
  echo "Boundary guard received invalid base commit: ${BASE_COMMIT}" >&2
  exit 2
fi
if ! git rev-parse --verify "${INTEGRATION_REF}^{commit}" >/dev/null 2>&1; then
  echo "Boundary guard received invalid integration ref: ${INTEGRATION_REF}" >&2
  exit 2
fi

PATHS_FILE="$(mktemp)"
trap 'rm -f -- "$PATHS_FILE"' EXIT
git diff --name-only -z "$BASE_COMMIT" HEAD -- >> "$PATHS_FILE" || exit 2
git diff --name-only -z HEAD -- >> "$PATHS_FILE" || exit 2
git ls-files --others --exclude-standard -z >> "$PATHS_FILE" || exit 2
sort -zu -o "$PATHS_FILE" "$PATHS_FILE" || exit 2

is_allowed() {
  local candidate="$1"
  local prefix
  for prefix in "${ALLOWED_PATHS[@]}"; do
    if [[ "$prefix" == */ ]]; then
      case "$candidate" in
        "$prefix"*) return 0 ;;
      esac
    elif [ "$candidate" = "$prefix" ]; then
      return 0
    fi
  done
  return 1
}

restore_from_integration() {
  local path="$1"
  if git cat-file -e "${INTEGRATION_REF}:${path}" 2>/dev/null; then
    if git ls-files --error-unmatch -- "$path" >/dev/null 2>&1; then
      git restore --source="$INTEGRATION_REF" --staged --worktree -- "$path"
    else
      git checkout "$INTEGRATION_REF" -- "$path"
    fi
  elif git ls-files --error-unmatch -- "$path" >/dev/null 2>&1; then
    git rm --force -- "$path"
  elif [ -e "$path" ] || [ -L "$path" ]; then
    rm -f -- "$path"
  fi
}

STRIPPED=0
while IFS= read -r -d '' path; do
  if is_allowed "$path"; then
    continue
  fi
  echo "Removing out-of-lane change: $path"
  if ! restore_from_integration "$path"; then
    echo "Failed to restore out-of-lane path: $path" >&2
    exit 1
  fi
  STRIPPED=$((STRIPPED + 1))
done < "$PATHS_FILE"

echo "Lane boundary guard complete: stripped ${STRIPPED} out-of-lane path(s)."
