"""Drive a fresh KeePassDX provider through Android's UI on one hosted test emulator."""
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import subprocess as sp
import sys
import tempfile
import time
from xml.etree import ElementTree

RELEASE = 'https://github.com/Kunzisoft/KeePassDX/releases/download/4.6.2/KeePassDX-4.6.2-libre.apk'
DIGEST = 'cd63cd41cb9aabc35099bdfa19b1f89c54839227e037e7251ef32609513fa4af'
SIGNER = '7d55b8af210381aabf960f07e17cf7857b6d2a642ca2da6bf0bdf1b200362f04'
PROVIDER = 'com.kunzisoft.keepass.libre'
SERVICE = PROVIDER + '/com.kunzisoft.keepass.credentialprovider.passkey.PasskeyProviderService'
WALLET = 'org.siros.wwwallet.debug'
SYSTEM = {'com.android.credentialmanager', 'com.google.android.credentialmanager',
          'com.android.systemui', 'com.google.android.gms'}
DOCUMENTS = {'com.google.android.documentsui', 'com.android.documentsui'}
SETTINGS = 'com.android.settings'


def require(ok, reason):
    if not ok:
        raise RuntimeError(reason)


def run(*args, data='', timeout=25):
    result = sp.run(args, input=data, text=True, capture_output=True, timeout=timeout)
    require(result.returncode == 0, Path(args[0]).name + ' failed')
    return result.stdout.strip()


def release(apk):
    run('curl', '-fsSL', '--proto', '=https', '--proto-redir', '=https',
        '--max-time', '80', '--retry', '2', '-o', apk, RELEASE, timeout=250)
    require(hashlib.sha256(apk.read_bytes()).hexdigest() == DIGEST, 'KeePassDX checksum mismatch')
    sdk = Path(os.environ.get('ANDROID_HOME') or os.environ['ANDROID_SDK_ROOT'])
    signer = sorted(sdk.glob('build-tools/*/apksigner'))[-1]
    require(re.findall(r'^Signer #\d+ certificate SHA-256 digest: (\w+)$',
                       run(signer, 'verify', '--print-certs', apk), re.M) == [SIGNER],
            'KeePassDX signer mismatch')
    manifest = run(signer.with_name('aapt2'), 'dump', 'badging', apk)
    require(f"package: name='{PROVIDER}' versionCode='46200'" in manifest and
            re.search(r"^native-code: .*'x86_64'", manifest, re.M), 'Wrong release package or ABI')


def respond(step, status):
    print(json.dumps({'step': step, 'status': status}), flush=True)


class Phone:
    def __init__(self, wallet_apk):
        require(os.getenv('GITHUB_ACTIONS') == 'true' and
                os.getenv('GITHUB_EVENT_NAME') == 'workflow_dispatch' and
                os.getenv('CI_HOST') == 'github-hosted' and
                os.getenv('WWWALLET_ANDROID_APPLICATION_ID') == WALLET,
                'Only the manually dispatched hosted SIROS test job is supported')
        self.serial = run('adb', '-e', 'get-serialno')
        require(re.fullmatch(r'emulator-\d+', self.serial), 'Expected an emulator')
        self.wallet_sha = hashlib.sha256(wallet_apk.read_bytes()).hexdigest()
        self.target()
        require(self.shell("dumpsys account | grep -m1 'Accounts:'").strip() == 'Accounts: 0',
                'Expected a fresh profile without accounts')
        require(not self.shell('pm list packages ' + PROVIDER), 'Provider already installed')
        self.password = secrets.token_hex(18)
        self.ready = False

    def adb(self, *args, **kw):
        return run('adb', '-s', self.serial, *args, **kw)

    def shell(self, command, **kw):
        return self.adb('shell', '-T', command, **kw)

    def installed(self, package, sha):
        paths = self.shell('pm path ' + package).splitlines()
        require(len(paths) == 1 and re.fullmatch(r'package:/data/app/(?:~~[\w+=-]+/)?[\w.+=-]+/base\.apk', paths[0]),
                'Expected a single installed test APK')
        require(self.shell('sha256sum ' + paths[0][8:]).split()[0] == sha, 'Installed APK changed')

    def target(self):
        require(run('adb', 'devices').splitlines()[1:] == [self.serial + '\tdevice'],
                'Expected a single online emulator')
        state = self.shell('getprop ro.hardware; getprop ro.build.version.sdk; getprop ro.product.cpu.abi; '
                           'getprop ro.product.name; getprop sys.boot_completed; am get-current-user')
        require(re.fullmatch(r'ranchu\n37\nx86_64\nsdk_gphone[^\n]*\n1\n0', state),
                'Unexpected emulator or Android profile')
        self.installed(WALLET, self.wallet_sha)

    def focus(self):
        line = self.shell('dumpsys -t 5 window displays | grep -m1 mCurrentFocus= || true')
        match = re.search(r'u0 ([\w.]+)/([\w.$]+)', line)
        return match.groups() if match else ('', '')

    def stack(self):
        return self.shell('dumpsys -t 5 activity activities | grep -E "Hist +#|topResumedActivity" '
                          '| head -n 10 || true')

    def screen(self, package):
        # Never save XML, credentials or UI text in artifacts, files or diagnostics.
        require(self.focus()[0] == package, 'Focus changed before reading the prompt')
        raw = self.adb('shell', '-tt', 'uiautomator dump /dev/tty')
        start, end = raw.find('<hierarchy'), raw.rfind('</hierarchy>')
        if start < 0 or end < 0:
            return []
        tree = ElementTree.fromstring(raw[start:end + len('</hierarchy>')])
        return [n.attrib for n in tree.iter('node') if n.get('package') == package]

    def click(self, package, node):
        x1, y1, x2, y2 = map(int, re.findall(r'\d+', node['bounds']))
        require(x2 > x1 and y2 > y1 and node['enabled'] == 'true', 'Control is unavailable')
        require(self.focus()[0] == package, 'Changed prompt recipient')
        self.shell(f'input tap {(x1+x2)//2} {(y1+y2)//2}')

    def fill(self, activity, field):
        require(field.get('password') == 'true' and field.get('class') == 'android.widget.EditText',
                'Expected a protected vault field')
        self.click(PROVIDER, field)
        fields = self.screen(PROVIDER)
        require(any(f.get('resource-id') == field['resource-id'] and f.get('focused') == 'true'
                    and f.get('password') == 'true' for f in fields), 'Protected vault field lost focus')
        # Recheck the focused activity on the device. Never enter text into the wallet or a system sheet.
        require(activity.endswith(('FileDatabaseSelectActivity', 'MainCredentialActivity')),
                'Unexpected vault activity')
        self.shell("dumpsys -t 5 window displays | grep -m1 mCurrentFocus= | grep -Fq 'u0 " +
                   PROVIDER + "/" + activity + "' || exit 1; read -r value && input text \"$value\"",
                   data=self.password + '\n')
        time.sleep(.3)

    def enabled(self):
        return SERVICE in self.shell('settings get secure credential_service').split(':')

    def prepare(self):
        require(not self.ready, 'Provider was already initialized')
        with tempfile.TemporaryDirectory(dir=os.environ['RUNNER_TEMP']) as root:
            apk = Path(root) / 'provider.apk'
            release(apk)
            require('Success' in self.adb('install', str(apk), timeout=80), 'Provider install failed')
        self.installed(PROVIDER, DIGEST)
        self.shell('am start -W -a android.settings.CREDENTIAL_PROVIDER -d package:' + PROVIDER)
        for _ in range(12):
            if self.enabled():
                break
            if self.focus()[0] == SETTINGS:
                nodes = self.screen(SETTINGS)
                if 'KeePassDX' in words(nodes):
                    prompt = by_id(nodes, 'button1')
                    if prompt and prompt.get('text','').lower() in {'allow','ok','turn on','enable','use'}:
                        self.click(SETTINGS, prompt)
                    else:
                        label = by_text(nodes, r'KeePassDX( Credential Provider)?')
                        if label:
                            self.click(SETTINGS, label)
            time.sleep(.7)
        require(self.enabled(), 'Enablement not confirmed by Android Settings')
        self.shell('am start -W -n ' + PROVIDER + '/com.kunzisoft.keepass.activities.FileDatabaseSelectActivity')
        self.drive('prepare')
        self.ready = True
        self.shell('input keyevent KEYCODE_HOME')

    def prompt(self, command):
        self.target()
        self.installed(PROVIDER, DIGEST)
        require(self.ready and self.enabled(), 'Test provider is not ready')
        require(self.focus()[0] == WALLET, 'Arm only while the test wallet is foreground')
        respond(command, 'armed')
        self.drive(command)

    def drive(self, command):
        creating = command == 'prepare'
        launched = accepted = filled = saved = False
        end = time.monotonic() + 115
        while time.monotonic() < end:
            time.sleep(.45)
            package, activity = self.focus()
            if package == WALLET:
                if not creating and launched:
                    return
                continue
            if not package:
                continue  # Android's biometric UI is handled separately by the device fixture.
            if not creating:
                stack = self.stack()
                names = re.findall(r'\bu0 ([\w.]+)/', stack)
                caller = next((name for name in names if name not in SYSTEM and name != PROVIDER), None)
                require(caller == WALLET, 'The wallet is no longer the caller')
                if package in SYSTEM:
                    nodes = self.screen(package)
                    text = words(nodes)
                    if not text.strip():
                        continue
                    require('KeePassDX' in text and re.search(r'\bSIROS ID\b|\blocalhost\b', text, re.I),
                            'Unrecognized caller, relying party or provider on system sheet')
                    require(not re.search(r'\b(?!localhost\b)[A-Za-z0-9-]+\.(?:com|org|net|io|dev)\b', text),
                            'Unexpected relying party on system sheet')
                    action = by_text(nodes, r'Create( passkey)?|Save|Continue|Sign in|Use passkey')
                    choice = by_text(nodes, r'KeePassDX( Credential Provider| Database)?')
                    if action or choice:
                        require('Google Password Manager' not in text or choice,
                                'Multiple providers without an exact KeePassDX option')
                        self.click(package, choice if 'Google Password Manager' in text else action or choice)
                        accepted = True
                    continue
                require(package == PROVIDER and accepted, 'Unexpected credential prompt')
                launched = True
            if creating and package in DOCUMENTS:
                nodes = self.screen(package)
                require('keepass.kdbx' in words(nodes).lower() and 'replace' not in words(nodes).lower(),
                        'Expected a new local KeePass database')
                button = by_id(nodes,'button1') or by_text(nodes,'Save')
                if button:
                    self.click(package, button)
                continue
            require(package == PROVIDER, 'Unexpected application in the foreground')
            nodes = self.screen(package)
            text = words(nodes)
            require(not re.search(r'wrong signature|signature missing|privileged apps|invalid password|overwrite', text, re.I),
                    'Provider refused caller, signature, or vault')
            if creating:
                if saved and activity.endswith('GroupActivity'):
                    return
                first = by_id(nodes, 'password_edit_text')
                second = by_id(nodes, 'password_confirmation')
                if first and second and not saved:
                    self.fill(activity, first)
                    second = by_id(self.screen(PROVIDER), 'password_confirmation')
                    require(second, 'Missing protected password repeat field')
                    self.fill(activity, second)
                    ok = by_id(self.screen(PROVIDER), 'button1')
                    require(ok and ok['text'].lower() == 'ok', 'Missing create-vault confirmation')
                    self.click(PROVIDER, ok)
                    saved = True
                elif not saved and (button := by_id(nodes,'create_database_button')):
                    self.click(PROVIDER, button)
            elif activity.endswith('MainCredentialActivity') and not filled:
                password = by_id(nodes,'password_text_view')
                if password and 'keepass' in text.lower():
                    self.fill(activity, password)
                    unlock = by_id(self.screen(PROVIDER),'activity_password_open_button')
                    require(unlock, 'Missing vault unlock control')
                    self.click(PROVIDER, unlock)
                    filled = True
            elif activity.endswith('FileDatabaseSelectActivity'):
                if item := by_text(nodes,r'keepass(?:\.kdbx)?'):
                    self.click(PROVIDER,item)
            elif command == 'register' and activity.endswith('GroupActivity'):
                button = by_id(nodes,'fab_add_entry') or by_id(nodes,'add_button')
                if button:
                    self.click(PROVIDER,button)
            elif command == 'register' and activity.endswith('EntryEditActivity') and not saved:
                require('localhost' in text.lower() or WALLET in text, 'Missing test RP on passkey entry')
                if button := by_id(nodes,'entry_edit_validate'):
                    self.click(PROVIDER,button)
                    saved = True
            elif command == 'authenticate' and activity.endswith('GroupActivity'):
                if item := by_text(nodes,r'localhost|SIROS ID|'+re.escape(WALLET)):
                    self.click(PROVIDER,item)
        raise RuntimeError('No confirmed transition before deadline')


def words(nodes):
    return ' '.join(n.get('text','') + ' ' + n.get('content-desc','') for n in nodes)


def by_id(nodes, name):
    return next((n for n in nodes if n.get('resource-id','').endswith('/'+name)
                 and n.get('enabled') == 'true'), None)


def by_text(nodes, pattern):
    return next((n for n in nodes if n.get('enabled') == 'true'
                 and re.fullmatch(pattern, n.get('text',''), re.I)), None)


if __name__ == '__main__':
    try:
        if len(sys.argv) == 2 and sys.argv[1] == '--verify-release':
            with tempfile.TemporaryDirectory() as root:
                release(Path(root)/'provider.apk')
            respond('release','verified')
        else:
            require(len(sys.argv)==2, 'Expected one test APK argument')
            phone = Phone(Path(sys.argv[1]))
            for line in sys.stdin:
                stage = line.strip()
                if stage == 'quit':
                    break
                require(stage in ('prepare','register','authenticate'), 'Unknown test command')
                if stage == 'prepare':
                    phone.prepare()
                else:
                    phone.prompt(stage)
                respond(stage, 'ready' if stage == 'prepare' else 'returned')
    except Exception as error:
        # Never write subprocess output, hierarchy content or secrets to logs.
        respond('stop', str(error) if isinstance(error,RuntimeError) else type(error).__name__)
        sys.exit(1)
