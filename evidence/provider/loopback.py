"""Select the isolated test passkey through Credential Manager on hosted Play."""
import json
from pathlib import Path
import re
import sys
import time
from keepass import Phone, require, respond, SYSTEM, WALLET, by_text, words

TEST = 'org.siros.test.authenticator'
SERVICE = TEST + '/' + TEST + '.Provider'
UI = r'Create( passkey)?|Save|Continue|Sign in|Use passkey|Confirm'
phone = Phone(Path(sys.argv[1]))


def prepare():
    # The hosted, disposable profile has no user data or accounts. Preserve the
    # built-in providers so Android's normal digital-credential chooser participates.
    require(not phone.shell('pm list packages ' + TEST), 'Already installed')
    apk = Path('evidence/authenticator/build/outputs/apk/debug/LoopbackAuthenticator-debug.apk')
    require('Success' in phone.adb('install','-t',str(apk)), 'Provider installation')
    current = phone.shell('settings get secure credential_service')
    services = [] if current in ('null','') else current.split(':')
    require(all(re.fullmatch(r'[\w.]+/[\w.]+', x) for x in services), 'Unknown profile')
    phone.shell('settings put secure credential_service ' + ':'.join(services + [SERVICE]))
    phone.shell('settings put secure credential_service_primary ' + SERVICE)
    phone.shell('cmd package compile -m speed -f ' + TEST,timeout=60)
    time.sleep(4)
    require(SERVICE in phone.shell('settings get secure credential_service'), 'Provider not enabled')
    phone.shell('input keyevent KEYCODE_HOME')


def act(stage):
    phone.target()
    require(phone.focus()[0] == WALLET, 'Test wallet must be active')
    respond(stage,'armed')
    end = time.monotonic() + 85
    shown = False
    other_device = None
    seen = set()
    saved = set()
    while time.monotonic() < end:
        time.sleep(.45)
        package, name = phone.focus()
        if (package, name) not in seen:
            print("Provider window",package,name, file=sys.stderr,flush=True)
            seen.add((package, name))
            if package in SYSTEM and WALLET + '/' in phone.stack():
                import os, subprocess
                base=Path(os.environ['OUT'])
                if (base/'current').read_text().strip()=='en/setup':
                    with (base/'en/setup'/(str(time.time_ns()//1000000)+'-provider.png')).open('wb') as stream:
                        subprocess.run(['adb','-s',phone.serial,'exec-out','screencap','-p'],stdout=stream,check=True)
        if stage == 'authenticate' and shown and package == 'com.android.chrome': return
        if package == WALLET:
            if shown or any(package in SYSTEM for package,_ in seen):
                time.sleep(.7)
                if phone.focus()[0] == WALLET:
                    return
            continue
        if not package or package == TEST:  # BiometricPrompt runs separately.
            if package == TEST: shown = True
            continue
        require(package in SYSTEM and WALLET + '/' in phone.stack(), 'Other activity')
        if phone.focus()[0] != package:
            continue
        if not saved: time.sleep(2.4)
        if phone.focus() != (package,name): continue
        nodes = phone.screen(package)
        if not nodes:
            print('No provider UI nodes',file=sys.stderr,flush=True)
            continue
        text = words(nodes)
        entry = by_text(nodes, 'SIROS loopback test|SIROS CI passkey')
        if not entry and 'SIROS loopback test' not in text and 'SIROS CI passkey' not in text:
            if stage=='register' and 'another device' in text.lower() and phone.focus() == (package,name):
                # The Play services sheet can show a cross-device option
                # while the local provider is still starting.
                if other_device is None:
                    other_device = time.monotonic()
                elif time.monotonic()-other_device>16:
                    phone.shell('input keyevent KEYCODE_BACK')
                    return
            continue
        button = by_text(nodes,UI)
        print("Provider choice",len(nodes),bool(button),bool(entry),file=sys.stderr,flush=True)
        target = button or entry
        if target and phone.focus()[0] == package:
            key = (name, target['bounds'])
            if key not in saved:
                import os
                out = Path(os.environ['OUT'])
                current = (out/'current').read_text().strip()
                require(re.fullmatch(r'[a-z-]+/[a-z0-9_-]+', current), 'Unexpected output path')
                frame = out/current/(str(time.time_ns()//1000000)+'-passkey.png')
                import subprocess
                with frame.open('wb') as stream:
                    subprocess.run(['adb','-s',phone.serial,'exec-out','screencap','-p'],stdout=stream,check=True)
                saved.add(key)
            phone.click(package,target)
            shown = True
            time.sleep(6)
    if stage=='register' and phone.focus()[0]==WALLET: return
    raise RuntimeError('No confirmed provider return')


try:
    for line in sys.stdin:
        step = line.strip()
        if step == 'quit':
            break
        if step == 'prepare':
            prepare()
            respond(step,'ready')
        else:
            require(step in ('register','authenticate'), 'Unexpected operation')
            act(step)
            respond(step,'returned')
except Exception as error:
    respond('stop', str(error) if isinstance(error,RuntimeError) else type(error).__name__)
    sys.exit(1)
