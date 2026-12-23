#!/usr/bin/env bash
# Run only on a fresh Play emulator in the manual CI job.
set -eu
test "${GITHUB_ACTIONS:-}" = true
test "$(adb -e shell getprop ro.hardware | tr -d '\r')" = ranchu
mkdir -p "$RUNNER_TEMP/dc-picker"
for locale in en-US sv-SE fi-FI el-GR pt-PT; do
  echo "Testing Credential Manager in $locale"
  adb -e shell cmd locale set-device-locale "$locale"
  sleep 5
  ./gradlew :wrapper:connectedDebugAndroidTest -Pandroid.enableAdditionalTestOutput=true \
    -Pandroid.testInstrumentationRunnerArguments.disposablePlay="${locale%-*}" \
    -Pandroid.testInstrumentationRunnerArguments.class=org.siros.wwwallet.DigitalPickerTest || {
      grep -rh -m1 --include='TEST-*.xml' '<failure ' wrapper/build/outputs/androidTest-results/connected | cut -c1-400
      exit 1
    }
  cp wrapper/build/outputs/connected_android_test_additional_output/*/*/*/digital-picker.png "$RUNNER_TEMP/dc-picker/$locale.png"
done
