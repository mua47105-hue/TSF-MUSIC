#!/usr/bin/env bash
# run_lab.sh — the Android E2E lab, executed INSIDE the booted emulator
# (by reactivecircus/android-emulator-runner). Collects maximum evidence
# per run: required flows must pass; stretch flows are recorded only.
# Latency metrics come from [TSF-PERF] logcat marks; hard hygiene breaches
# (crash/ANR/hard-ceiling) fail the lab.
#
# APK selection (#84): TSF_APK overrides the default RN release APK so the
# SAME lab (flows, [TSF-PERF] parsing, gating) runs against the native
# Compose build — .github/workflows/android-kotlin-e2e.yml exports
# TSF_APK=native/app/build/outputs/apk/release/app-release.apk.
set -uo pipefail

ART="${GITHUB_WORKSPACE:-/tmp}/lab-artifacts"
mkdir -p "$ART"
APK="${TSF_APK:-android/app/build/outputs/apk/release/app-release.apk}"
PKG="com.tsf.music"
ACT="${PKG}/.MainActivity"

test -f "$APK" || { echo "APK missing at $APK"; exit 1; }

# ── capture everything the app says ────────────────────────────────────
adb logcat -c
adb logcat -v time > /tmp/logcat.txt 2>&1 &
LOGCAT_PID=$!
trap 'kill $LOGCAT_PID 2>/dev/null || true' EXIT

# ── cold start: first launch of the freshly installed app ─────────────
adb install -r "$APK"
# #84: pre-grant POST_NOTIFICATIONS (API 33+) so the app's first-play ask
# (RN parity: the ask rides playQueue, never cold launch) never blocks a
# flow; a clearState inside flow 01 may revoke it, and the playing flows
# handle the dialog conditionally. Harmless on API < 33.
adb shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS 2>/dev/null || true
sleep 2
adb shell am start -W -n "$ACT" | tee "$ART/am-start.txt"
sleep 4 # let the fresh boot settle before flow 01 restarts it clean

# ── boot diagnostics (v5.2.0 — the lab that caught the Android
#    VirtualizedList invariant): if the app dies at boot, the crash
#    buffer and the on-screen hierarchy ride the CI LOG, not just the
#    artifacts, so the next boot crash is a 2-minute read, not a
#    4-round CI archaeology.
adb shell am force-stop "$PKG" || true
adb shell am start -W -n "$ACT" >/dev/null 2>&1 || true
sleep 12
echo "===== DIAGNOSTIC: uiautomator dump at T+12s ====="
adb shell uiautomator dump /sdcard/lab-window.xml >/dev/null 2>&1 || true
adb shell cat /sdcard/lab-window.xml 2>/dev/null | head -c 14000 || true
echo
echo "===== DIAGNOSTIC: crash buffer HEAD (the exception) ====="
adb logcat -b crash -d 2>/dev/null | grep -a -A 40 "FATAL EXCEPTION" | head -60 || true
if [ -n "${TSF_APK:-}" ]; then
  echo "===== DIAGNOSTIC: TSFPerf marks so far (native Compose build) ====="
  grep -a "TSFPerf" /tmp/logcat.txt | head -25 || true
else
  echo "===== DIAGNOSTIC: ReactNativeJS HEAD (the JS error message) ====="
  grep -a "ReactNativeJS" /tmp/logcat.txt | head -25 || true
fi
echo "===== END DIAGNOSTIC ====="
adb shell am force-stop "$PKG" || true

# ── required flows (any failure fails the lab; each flow gets ONE retry —
#    the CI network flakes (round-11: the popular-artists fetch) and one
#    honest retry separates flake from regression ────────────────────────
REQUIRED=(01-fresh-boot 02-search 03-playback 04-skip 05-artist 06-tour)
STRETCH=(07-wire-vibe 08-download 09-share)
FAIL=0
for f in "${REQUIRED[@]}"; do
  echo "===== FLOW $f ====="
  if timeout 480 maestro test "$PWD/.maestro/$f.yaml" 2>&1 | tee "$ART/$f.log"; then
    echo "===== $f PASS ====="
  elif timeout 480 maestro test "$PWD/.maestro/$f.yaml" 2>&1 | tee "$ART/$f-retry.log"; then
    echo "===== $f PASS (on retry) ====="
  else
    echo "===== $f FAIL (2 attempts) ====="
    FAIL=1
  fi
done

# ── stretch flows (evidence only) ──────────────────────────────────────
for f in "${STRETCH[@]}"; do
  echo "===== STRETCH $f ====="
  timeout 300 maestro test "$PWD/.maestro/$f.yaml" 2>&1 | tee "$ART/$f.log" \
    || echo "===== $f STRETCH-FAIL (recorded, not gating) ====="
done

kill $LOGCAT_PID 2>/dev/null || true
sleep 1

# ── harvest maestro screenshots (flow 09's share-sheet evidence) ──────
mkdir -p "$ART/maestro-shots"
cp -r "$HOME/.maestro/tests"/. "$ART/maestro-shots/" 2>/dev/null || true

# ── metrics + hygiene verdict ──────────────────────────────────────────
set +e
python3 scripts/e2e/parse_perf.py /tmp/logcat.txt \
  --amstart "$ART/am-start.txt" --out "$ART/perf-report.json"
PARSE=$?
set -e
cp /tmp/logcat.txt "$ART/logcat.txt" 2>/dev/null || true

# maestro leaves failure screenshots/ui-dumps in the CWD — hoard them all
cp -a ./*.png "$ART/" 2>/dev/null || true
cp -a ./*.xml "$ART/" 2>/dev/null || true
# maestro's per-run debug dirs (failure screenshot + UI hierarchy dump)
cp -a "$HOME/.maestro/tests" "$ART/maestro-tests" 2>/dev/null || true
# strip paths the artifact uploader rejects (flow names once carried ':')
find "$ART/maestro-tests" -name '*:*' -exec rm -rf {} + 2>/dev/null || true

echo "PERF_PARSE_EXIT=$PARSE FAIL=$FAIL"
if [ "$FAIL" -ne 0 ] || [ "$PARSE" -eq 2 ] || [ "$PARSE" -eq 3 ]; then
  exit 1
fi
exit 0
