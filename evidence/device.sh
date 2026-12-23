#!/usr/bin/env bash
# Source in the manual GitHub-hosted Play 37.2 job. Run enroll_device once,
# then drive_prompts & in the same shell. Stop it with kill "$!" or OUT/stop-prompts.

_device_adb() { adb -s "$_device_serial" "$@"; }

_device_target() {
    [[ ${GITHUB_ACTIONS:-} == true && ${GITHUB_EVENT_NAME:-} == workflow_dispatch &&
       ${CI_HOST:-} == github-hosted ]] || return 1
    local serial
    serial=$(adb -e get-serialno) || return 1
    [[ $serial =~ ^emulator-[0-9]+$ && $serial == "${_device_serial:-$serial}" ]] || return 1
    _device_serial=$serial
    _device_adb shell '
        test "$(getprop ro.hardware)" = ranchu &&
        test "$(getprop ro.build.version.sdk)" = 37 &&
        test "$(getprop ro.product.cpu.abi)" = x86_64 &&
        test "$(getprop sys.boot_completed)" = 1 &&
        getprop ro.product.name | grep -q "^sdk_gphone"'
}

_device_touch() {
    _device_adb emu finger touch 1 >/dev/null || return 1
    sleep 0.4
    _device_adb emu finger remove >/dev/null
}

_device_focus() {
    _device_adb shell 'dumpsys -t 5 window displays | grep -E "mCurrentFocus=|mFocusedApp="' | tr -d '\r'
}

# Keep the disposable credential in this shell only. Check the recipient again
# on the emulator immediately before input. Never send text into the WebView.
_device_confirm() {
    [[ $1 == setup || $1 == wallet ]] || return 1
    _device_adb shell -T "purpose=$1;"'
        focus=$(dumpsys -t 5 window displays | grep mCurrentFocus=)
        case "$purpose:$focus" in
            setup:*com.android.settings/*password.ConfirmLockPassword*) ;;
            wallet:*"u0 BiometricPrompt}"*)
                dumpsys -t 5 biometric | grep -q "CurrentSession: State: 9,.*CredentialRequested: true" || exit 1 ;;
            *) exit 1 ;;
        esac
        read -r code && input text "$code" && input keyevent KEYCODE_ENTER
    ' <<<"$_device_lock" >/dev/null 2>&1
}

enroll_device() {
    set +x
    _device_target || { echo "Expected a single disposable Android 17 Play emulator in manual CI" >&2; return 1; }
    _device_adb shell 'dumpsys lock_settings | grep -m1 CredentialType:' | grep -q 'CredentialType: NONE' ||
        { echo "Expected a fresh emulator with no device credential" >&2; return 1; }
    local size width height focus intro=0 confirmed=no deadline=$((SECONDS + 120))
    size=$(_device_adb shell wm size | tr -d '\r' | awk '/size:/ {s=$NF} END {print s}')
    [[ $size =~ ^([0-9]+)x([0-9]+)$ ]] || return 1
    width=${BASH_REMATCH[1]} height=${BASH_REMATCH[2]}
    _device_lock=$(python3 -c 'import secrets; print(100000 + secrets.randbelow(900000))') || return 1
    _device_adb shell -T 'read -r code && locksettings set-pin "$code" >/dev/null 2>&1' <<<"$_device_lock" || return 1
    _device_adb shell input keyevent KEYCODE_WAKEUP || return 1
    _device_adb shell am start -a android.settings.BIOMETRIC_ENROLL \
        --ei android.provider.extra.BIOMETRIC_AUTHENTICATORS_ALLOWED 15 || return 1
    while ((SECONDS < deadline)); do
        sleep 1
        focus=$(_device_focus | grep mCurrentFocus= || true)
        if [[ $confirmed == yes ]] && _device_adb shell 'dumpsys fingerprint | grep -q "\"id\":0,\"count\":1"'; then
            echo "Disposable device credential and fingerprint enrolled"
            _device_adb shell input keyevent KEYCODE_HOME
            return 0
        fi
        case $focus in
            *com.android.settings/*password.ConfirmLockPassword*)
                if [[ $confirmed == no ]]; then
                    _device_confirm setup || return 1
                    confirmed=yes
                fi ;;
            *com.android.settings/*FingerprintEnrollmentActivity*)
                # Newer Play images use the same activity for finding the sensor and enrolling.
                if (( intro < 4 )); then
                    sleep 1
                    # Pixel Imprint puts More and I agree on the same enrollment activity.
                    _device_adb shell input tap "$((width * 84 / 100))" "$((height * 94 / 100))" || return 1
                    intro=$((intro + 1))
                else
                    _device_touch || return 1
                    _device_touch || return 1
                fi ;;
            *com.android.settings/*FingerprintEnrollIntroduction*)
                # Pixel 7 Settings places More, then I agree, in this footer.
                _device_adb shell input tap "$((width * 84 / 100))" "$((height * 96 / 100))" || return 1 ;;
            *com.android.settings/*FingerprintEnrollFindSensor*|*com.android.settings/*FingerprintEnrollEnrolling*)
                _device_touch || return 1 ;;
            *com.android.settings/*FingerprintEnrollFinish*)
                _device_adb shell 'dumpsys fingerprint | grep -q "\"id\":0,\"count\":1"' || return 1
                _device_adb shell input tap "$((width * 84 / 100))" "$((height * 96 / 100))" || return 1
                echo "Disposable device credential and fingerprint enrolled"
                return 0 ;;
        esac
    done
    echo "Fingerprint enrollment timed out at $focus" >&2
    return 1
}

drive_prompts() {
    set +x
    [[ -n ${OUT:-} && -n ${_device_lock:-} ]] && _device_target || return 1
    local current focus session request last= kind dir stamp
    while [[ ! -e $OUT/stop-prompts ]]; do
        sleep 0.5
        [[ -s $OUT/current ]] || continue
        current=$(<"$OUT/current")
        [[ $current =~ ^[a-zA-Z-]+/[a-zA-Z0-9_-]+$ ]] || continue
        focus=$(_device_focus || true)
        [[ $focus == *'u0 BiometricPrompt}'* &&
           ( $focus == *'/org.siros.wwwallet.MainActivity '* || $focus == *' org.siros.wwwallet/.MainActivity '* ||
             $focus == *' org.siros.test.authenticator/.Confirm '* || $focus == *'/org.siros.test.authenticator.Confirm '* ) ]] || continue
        session=$(_device_adb shell 'dumpsys -t 5 biometric | grep CurrentSession:' || true)
        [[ $session =~ requestId:\ ([0-9]+) ]] || continue
        request=${BASH_REMATCH[1]}
        [[ $request != "$last" ]] || continue
        case $session in
            *'State: 9,'*'CredentialRequested: true'*) kind=screen-lock
                [[ $focus == *org.siros.wwwallet* ]] || continue ;;
            *'State: 3,'*'BiometricRequested: true'*) kind=biometric ;;
            *) continue ;;
        esac
        sleep 0.6
        [[ -s $OUT/current && $(<"$OUT/current") == "$current" && $(_device_focus) == "$focus" ]] || continue
        dir="$OUT/$current"
        mkdir -p "$dir" || return 1
        stamp=$(date +%s%3N)
        # FLAG_SECURE can produce a black frame. Preserve Android's output as-is.
        _device_adb exec-out screencap -p >"$dir/$stamp-android-$kind.png" || return 1
        printf '%s %s prompt observed\n' "$stamp" "$kind" >>"$dir/android-prompts.log"
        echo "Android $kind prompt observed in $current"
        last=$request
        if [[ $kind == screen-lock ]]; then
            _device_confirm wallet || return 1
        else
            _device_touch || return 1
        fi
    done
}
