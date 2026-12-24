"""Fresh hosted Play emulator only. Use Settings and Chrome's ordinary UI."""
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import time
from urllib.request import build_opener, ProxyHandler
import xml.etree.ElementTree as ET

ORIGIN = "https://localhost:17444"
CHROME = "com.android.chrome"
SETTINGS = {"com.android.settings", "com.android.certinstaller", "com.google.android.certinstaller"}
DOCUMENTS = {"com.android.documentsui", "com.google.android.documentsui"}


def require(ok, message):
    if not ok:
        raise RuntimeError(message)


def log(*args):
    print(*args, file=sys.stderr, flush=True)


def run(*args, stdin=b""):
    result = subprocess.run(args, input=stdin, capture_output=True, timeout=20)
    require(not result.returncode, "Command failed: " + args[0])
    return result.stdout.decode("utf-8", "replace").strip()


def adb(*args, **kwargs):
    return run("adb", "-s", serial, *args, **kwargs)


def shell(command):
    return adb("shell", command)


def target():
    global serial
    require(os.getenv("GITHUB_ACTIONS") == "true" and os.getenv("CI_HOST") == "github-hosted"
            and os.getenv("GITHUB_EVENT_NAME") == "workflow_dispatch", "Manual hosted CI only")
    serial = run("adb", "-e", "get-serialno")
    require(re.fullmatch(r"emulator-\d+", serial), "Expected one emulator")
    shell('test "$(getprop ro.hardware)" = ranchu && test "$(getprop ro.build.version.sdk)" = 37 && '
          'test "$(getprop ro.product.cpu.abi)" = x86_64 && test "$(getprop sys.boot_completed)" = 1 && '
          'getprop ro.product.name | grep -q "^sdk_gphone"')
    require(shell("pm path com.android.chrome").startswith("package:"), "Stock Chrome missing")


def focus():
    return shell('dumpsys -t 5 window displays | grep -E "mCurrentFocus=|mFocusedApp=" || true')


def owner(window):
    match = re.search(r"mCurrentFocus=Window\{[^}]* u0 ([\w.]+)/", window)
    return match[1] if match else ""


def nodes():
    # Only for Settings navigation, file selection and Chrome first run.
    # Never inspect the credential input screen or wallet.
    xml = shell("uiautomator dump /data/local/tmp/siros-setup.xml >/dev/null 2>&1 && "
                "cat /data/local/tmp/siros-setup.xml || true")
    if "<hierarchy" not in xml:
        return []
    return [n.attrib for n in ET.fromstring(xml).iter("node") if n.get("enabled") == "true"]


def tap(items, package, *labels):
    for label in labels:
        for item in items:
            if item.get("package") != package:
                continue
            if label.casefold() not in [item.get(k, "").strip().casefold() for k in ("text", "content-desc")]:
                continue
            x, y, right, bottom = map(int, re.findall(r"-?\d+", item["bounds"]))
            if right > x >= 0 and bottom > y >= 0 and owner(focus()) == package:
                log("Android setup selected", label)
                shell(f"input tap {(x+right)//2} {(y+bottom)//2}")
                return True
    return False


def install_ca(code):
    ca = Path(os.environ["RUNNER_TEMP"]) / "verify-ca.crt"
    info = run("openssl", "x509", "-in", str(ca), "-text", "-noout")
    require("CA:TRUE" in info and "DNS:localhost" in info and "SIROS disposable emulator localhost" in info,
            "Expected the dedicated loopback test CA")
    run("openssl", "verify", "-purpose", "sslserver", "-verify_hostname", "localhost",
        "-CAfile", str(ca), str(ca.with_name("verify.pem")))
    name = "siros-ca.crt"
    dest = "/sdcard/Download/" + name
    adb("push", str(ca), dest)
    require(shell("sha256sum " + dest).split()[0] == hashlib.sha256(ca.read_bytes()).hexdigest(),
            "CA transfer mismatch")
    shell("am start -a com.android.settings.MORE_SECURITY_PRIVACY_SETTINGS -p com.android.settings")
    deadline, seen, selected, submitted, scans = time.monotonic()+120, False, False, False, 0
    scroll = menu = 0
    previous = None
    while time.monotonic() < deadline:
        time.sleep(0.65)
        window = focus()
        package = owner(window)
        if package and package != previous:
            log("CA setup foreground:", package)
            previous = package
        lock = re.search(r"mCurrentFocus=.*com.android.settings/.*password.ConfirmLockPassword", window)
        prompt = "u0 BiometricPrompt}" in window and any(p + "/" in window for p in SETTINGS)
        if lock or prompt:
            require(seen and not selected, "Unexpected credential prompt")
            if prompt and "State: 3," in shell("dumpsys -t 5 biometric | grep CurrentSession: || true"):
                if scans < 3:
                    scans += 1
                    adb("emu", "finger", "touch", "1")
                    time.sleep(0.45)
                    adb("emu", "finger", "remove")
                continue
            if prompt and "State: 9," not in shell("dumpsys -t 5 biometric | grep CurrentSession: || true"):
                continue
            if not submitted:
                time.sleep(0.6)
                reply=adb("shell", "-T", '''
                    focus=$(dumpsys -t 5 window displays | grep mCurrentFocus=)
                    case "$focus" in
                        *com.android.settings/*password.ConfirmLockPassword*) ;;
                        *"u0 BiometricPrompt}"*)
                            dumpsys biometric | grep -q 'CurrentSession: State: 9,.*CredentialRequested: true' || exit 0
                            dumpsys -t 5 window displays | grep mFocusedApp= | grep -q 'com.android.settings/' || exit 0 ;;
                        *) exit 0 ;;
                    esac
                    read -r code && input text "$code" && input keyevent KEYCODE_ENTER && echo done
                ''', stdin=code + b"\n")
                submitted = reply == "done"
            continue
        if package in DOCUMENTS and seen and not selected:
            items = nodes()
            if tap(items, package, name, "siros-ca"):
                selected = True
                continue
            if tap(items, package, "Downloads", "Download"):
                continue
            if menu < 2 and tap(items, package, "Show roots", "Open navigation drawer", "Navigate up"):
                menu += 1
            continue
        if package not in SETTINGS:
            continue
        if selected and package == "com.android.settings":
            log("CA selected in Settings. Chrome will check the verifier's TLS certificate.")
            return
        items = nodes()
        if seen:
            tap(items, package, "Install anyway", "Install", "OK")
        elif not items:
            continue
        elif tap(items, package, "CA certificate"):
            seen = True
        elif tap(items, package, "Install a certificate", "Encryption & credentials",
                 "Encryption and credentials"):
            scroll = 0
        else:
            if scroll < 3 and not seen:
                log("Settings list", [x.get("text") for x in items if x.get("text") and x.get("resource-id") == "android:id/title"][:12])
            scroll += 1
            if scroll == 5:
                shell("am start -a com.android.settings.security.SECURITY_ADVANCED_SETTINGS -p com.android.settings")
            else:
                shell("input swipe 530 1820 530 680 400")
    raise RuntimeError(f"CA installation timed out (chose CA={seen}, selected file={selected}, package={package})")


def launch():
    adb("reverse", "tcp:17444", "tcp:17444")
    shell("am start -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -p com.android.chrome")
    port = adb("forward", "tcp:0", "localabstract:chrome_devtools_remote")
    require(port.isdigit(), "Chrome debugger unavailable")
    local = build_opener(ProxyHandler({}))
    deadline = time.monotonic() + 85
    previous = None
    while time.monotonic() < deadline:
        time.sleep(0.9)
        window = focus()
        package = owner(window)
        if package and package != previous:
            log("Chrome setup foreground:", package)
            previous = package
        if package in {"com.google.android.permissioncontroller", "com.android.permissioncontroller"}:
            tap(nodes(), package, "Don't allow", "Don’t allow")
            continue
        if package != CHROME:
            continue
        items = nodes()
        if "FirstRun" in window:
            log("Chrome setup controls", [x.get("text") for x in items if x.get("text") and x.get("clickable")=="true"][:6])
        if tap(items, CHROME, "Use without an account", "Continue without an account", "Stay signed out",
               "Continue without signing in", "No thanks", "Not now", "Skip", "Maybe later", "Got it"):
            continue
        if "FirstRun" in window or not any(item.get("resource-id", "").split("/")[-1] in
                {"url_bar", "location_bar", "search_box_text", "tab_switcher_button", "toolbar"} for item in items):
            continue
        try:
            with local.open("http://127.0.0.1:" + port + "/json/version", timeout=2) as response:
                version = json.load(response)
        except (OSError, ValueError):
            continue
        require(version.get("Android-Package", CHROME) == CHROME and version["Browser"].startswith("Chrome/"),
                "Expected stock Chrome")
        log("Chrome ready", version["Browser"])
        print(port)
        return
    raise RuntimeError(f"Chrome first run did not finish (package={package})")


def main():
    target()
    if sys.argv[1:] == ["setup"]:
        code = sys.stdin.buffer.readline().strip()
        require(re.fullmatch(rb"[0-9]{6}", code), "Missing disposable lock")
        install_ca(code)
        launch()
    elif sys.argv[1:] == ["confirm"]:
        if owner(focus()) == CHROME:
            items = nodes()
            if owner(focus()) == CHROME and tap(items, CHROME, "Continue", "Allow", "Continue to wallet"):
                log("Confirmed Chrome disclosure prompt")
    elif sys.argv[1:] == ["request"]:
        require(owner(focus()) == CHROME, "Expected the verifier in Chrome")
        if tap(nodes(), CHROME, "Request credentials"):
            print("tapped")
    else:
        require(len(sys.argv) == 3 and sys.argv[1] == "open" and
                re.fullmatch(re.escape(ORIGIN) + r"/(?:check/[0-9a-f-]{36})?", sys.argv[2]),
                "Expected the loopback verifier")
        # No page-load wait. The Node process launching this command also serves the page.
        shell("am start -a android.intent.action.VIEW -d " + sys.argv[2] + " -p com.android.chrome")


if __name__ == "__main__":
    try:
        main()
    except RuntimeError as err:
        sys.exit(str(err))
