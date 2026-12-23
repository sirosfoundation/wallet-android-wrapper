#!/usr/bin/env bash
# On the fresh emulator only, source this file after device.sh, then
# chrome_setup <<<"$_device_lock" with xtrace disabled.
chrome_setup() {
    set +x
    local port
    port=$(python3 "$(dirname "${BASH_SOURCE[0]}")/chrome.py" setup) || return 1
    [[ $port =~ ^[0-9]+$ ]] || return 1
    export CHROME_PORT=$port
}

chrome_open() {
    python3 "$(dirname "${BASH_SOURCE[0]}")/chrome.py" open "$1"
}

if [[ ${BASH_SOURCE[0]} == "$0" ]]; then
    [[ $# == 2 && $1 == open ]] || exit 2
    chrome_open "$2"
fi
