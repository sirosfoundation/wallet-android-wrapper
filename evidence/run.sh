#!/bin/bash
set -euo pipefail
test "${GITHUB_ACTIONS:-}" = true
test "$(adb -e shell getprop ro.hardware | tr -d '\r')" = ranchu
adb -e reverse tcp:17443 tcp:17443
adb -e shell svc power stayon true
adb -e shell settings put system screen_off_timeout 1800000
apk=wrapper/build/outputs/apk/debug/wrapper-debug.apk
adb -e install -t -r "$apk"
signer=$(find "$ANDROID_HOME/build-tools" -type f -name apksigner | sort -V | tail -1)
export SIGNER_DIGEST=$("$signer" verify --print-certs "$apk" | awk '/^Signer #1 certificate SHA-256 digest:/ {print $NF}')
bash evidence/backend.sh start "$apk"
cleanup() {
  touch "$OUT/stop-prompts"
  adb -e logcat -d -s LoopbackPasskey:I | cut -c1-155 | tail -60 || true
  adb -e logcat -d -s DcApiRegistry:I | grep -oE 'DC API registration (succeeded|failed)' | tail -8 || true
  adb -e shell 'dumpsys -t 5 window displays | grep -E "mCurrentFocus=|mFocusedApp="' | cut -c1-120 || true
  bash evidence/backend.sh stop
}
trap cleanup EXIT
source evidence/device.sh
enroll_device
drive_prompts &
node evidence/probe.mjs "$apk"
