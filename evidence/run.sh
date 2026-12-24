#!/bin/bash
set -euo pipefail
test "${GITHUB_ACTIONS:-}" = true
for n in {1..25}; do
  if [[ $(adb -e shell getprop ro.hardware 2>/dev/null | tr -d '\r') == ranchu ]] &&
     adb -e shell 'test "$(getprop sys.boot_completed)" = 1 && cmd package path android >/dev/null'; then break; fi
  sleep 2
done
test "$(adb -e shell getprop ro.hardware | tr -d '\r')" = ranchu
sleep 6
for setting in window_animation_scale transition_animation_scale animator_duration_scale; do
  adb -e shell settings put global "$setting" 0.0
done
adb -e reverse tcp:17443 tcp:17443
adb -e shell svc power stayon true
adb -e shell settings put system screen_off_timeout 1800000
apk=wrapper/build/outputs/apk/debug/wrapper-debug.apk
adb -e install -t -r "$apk"
export SIGNER_DIGEST=$(cat "$RUNNER_TEMP/signer.sha256")
bash evidence/backend.sh start "$apk"
cleanup() {
  touch "$OUT/stop-prompts"
  adb -e logcat -d -s LoopbackPasskey:I | cut -c1-155 | tail -60 || true
  adb -e logcat -d | grep -Ei 'CredentialChooser|Confirm:|CredentialProvider|android.credentials|CredentialManager|CredentialSelector' | grep -Ei 'fail|error|exception|cancel|result' | grep -Eo '(android[.a-zA-Z]+[.]|[a-zA-Z]+)(Exception|Error)|[a-zA-Z]+[rR]esult[a-zA-Z]*|resultCode[= ]+[-0-9]+|[a-zA-Z]*[cC]ancel[a-zA-Z]*|[a-zA-Z]+[fF]ail[a-zA-Z]*' |sort|uniq -c|head -25 || true
  adb -e logcat -d -s DcApiRegistry:I | grep -oE 'DC API registration (succeeded|failed)' | tail -8 || true
  adb -e shell 'dumpsys -t 5 window displays | grep -E "mCurrentFocus=|mFocusedApp="' | cut -c1-120 || true
  adb -e shell 'dumpsys activity exit-info com.android.chrome |grep -Eo "reason=[0-9]+ .[A-Z_ ]+." |head -5' || true
  adb -e shell 'dumpsys activity exit-info org.siros.wwwallet.debug |grep -Eo "reason=[0-9]+ .[A-Z_ ]+." |head -5' || true
  bash evidence/backend.sh stop
}
trap cleanup EXIT
source evidence/device.sh
if enroll_device; then
  if [[ ${SUITE:-} == site* ]]; then
    bash evidence/site-tls.sh
    source evidence/chrome-test/chrome.sh
    chrome_setup <<<"$_device_lock"
  fi
  drive_prompts &
else
  echo 'Device enrollment incomplete. Recording only the locked-wallet handoff.'
  if _device_focus | grep -q 'fingerprint.ui.view.FingerprintEnrollmentActivity'; then
    mkdir -p "$OUT/en/setup"
    _device_adb exec-out screencap -p > "$OUT/en/setup/fingerprint-settings.png"
  fi
  _device_target || exit 1
  _device_adb shell input keyevent KEYCODE_HOME
  export DIAGNOSTIC=1
fi
bash evidence/vc/start.sh
node evidence/probe.mjs "$apk"
