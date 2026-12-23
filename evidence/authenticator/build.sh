#!/usr/bin/env bash
# Build only for the existing disposable Android evidence workflow.
set -euo pipefail
[[ ${GITHUB_ACTIONS:-} == true && ${GITHUB_EVENT_NAME:-} == workflow_dispatch && ${CI_HOST:-} == github-hosted ]]
dir=$(cd "$(dirname "$0")" && pwd)
pin=$(cat "$RUNNER_TEMP/signer.sha256")
[[ $pin =~ ^[0-9a-f]{64}$ ]] || { echo "Missing public debug signer hash" >&2; exit 1; }
"${GITHUB_WORKSPACE:?}/gradlew" --no-daemon --max-workers=3 -p "$dir" -PwalletCertificate="$pin" assembleDebug
find "$dir/build/outputs/apk/debug" -name '*.apk'
