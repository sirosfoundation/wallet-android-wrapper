#!/usr/bin/env bash
# Run only on a fresh Play emulator in the manual CI job.
set -eu
test "${GITHUB_ACTIONS:-}" = true
test "$(adb -e shell getprop ro.hardware | tr -d '\r')" = ranchu
mkdir -p "$RUNNER_TEMP/dc-picker"
adb -e shell svc power stayon true
adb -e shell settings put system screen_off_timeout 1800000
failed=0
for locale in en-US el-GR pt-PT sv-SE fi-FI; do
  echo "Testing Credential Manager in $locale"
  adb -e shell input keyevent KEYCODE_WAKEUP
  adb -e shell cmd locale set-device-locale "$locale"
  sleep 8
  adb -e shell cmd locale get-device-locale
  if ! ./gradlew :wrapper:connectedDebugAndroidTest -Pandroid.enableAdditionalTestOutput=true \
      -Pandroid.testInstrumentationRunnerArguments.disposablePlay="${locale%-*}" \
      -Pandroid.testInstrumentationRunnerArguments.class=org.siros.wwwallet.DigitalPickerTest; then
    adb -e logcat -d -s TestRunner:E DigitalPicker:I MainActivity:E | tail -95
    failed=1
  fi
  for file in wrapper/build/outputs/connected_android_test_additional_output/*/*/*/*.{png,txt}; do
    test -f "$file" || continue
    case "$file" in
      *.png) cp "$file" "$RUNNER_TEMP/dc-picker/$locale-$(basename "$file")" ;;
      *.txt) test -f "${file%.txt}.png" || echo "$locale $(basename "$file") returned without a picker: $(cat "$file")" ;;
    esac
  done
done
exit "$failed"
