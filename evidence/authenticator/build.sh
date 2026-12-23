#!/usr/bin/env bash
# Build only for the existing disposable Android evidence workflow.
set -euo pipefail
[[ ${GITHUB_ACTIONS:-} == true && ${GITHUB_EVENT_NAME:-} == workflow_dispatch && ${RUNNER_ENVIRONMENT:-} == github-hosted ]]
dir=$(cd "$(dirname "$0")" && pwd)
signer=$(find "${ANDROID_HOME:?}/build-tools" -type f -name apksigner | sort -V | tail -1)
pin=$("$signer" verify --print-certs "${1:?debug wallet APK}" | awk '/^Signer #1 certificate SHA-256 digest:/ {print tolower($NF)}')
[[ $pin =~ ^[0-9a-f]{64}$ ]]
"${GITHUB_WORKSPACE:?}/gradlew" --no-daemon --max-workers=3 -p "$dir" -PwalletCertificate="$pin" assembleDebug
find "$dir/build/outputs/apk/debug" -name '*.apk'
