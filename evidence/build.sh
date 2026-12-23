#!/bin/bash
set -euo pipefail
[ "$GITHUB_ACTIONS" = true ]
cd "$GITHUB_WORKSPACE"
source_dir=wrapper/src/debug
mkdir -p "$source_dir/java/org/siros/wwwallet" "$source_dir/res/values"
cat > "$source_dir/res/values/association.xml" <<'XML'
<resources>
  <string name="asset_statements" translatable="false">[{\"include\":\"https://localhost:17443/.well-known/assetlinks.json\"}]</string>
</resources>
XML
cp evidence/AndroidManifest.xml "$source_dir/"
cp evidence/RequestActivity.kt "$source_dir/java/org/siros/wwwallet/"
mkdir -p "$OUT" "$source_dir/res/raw" "$source_dir/res/xml"
# Trust only this job’s ephemeral TLS certificate for the loopback test app.
openssl req -x509 -nodes -days 1 -newkey rsa:2048 -subj /CN=localhost -addext "subjectAltName=DNS:localhost" -keyout "$RUNNER_TEMP/web.key" -out "$RUNNER_TEMP/web.pem" 2>/dev/null
cp "$RUNNER_TEMP/web.pem" "$source_dir/res/raw/local_dev_ca.pem"
cat > "$source_dir/res/xml/network_security_config.xml" <<'XML'
<network-security-config>
  <domain-config>
    <domain>localhost</domain>
    <trust-anchors><certificates src="@raw/local_dev_ca"/></trust-anchors>
  </domain-config>
</network-security-config>
XML
sed -i 's/^extra\["baseDomains"\] = .*/extra["baseDomains"] = listOf("localhost:17443")/' build.gradle.kts
export WWWALLET_ANDROID_KEY_PASSWORD="$(openssl rand -hex 20)"
export WWWALLET_ANDROID_STORE_PASSWORD="$WWWALLET_ANDROID_KEY_PASSWORD"
keytool -genkeypair -keystore "$RUNNER_TEMP/debug.jks" -alias androiddebugkey -storepass:env WWWALLET_ANDROID_STORE_PASSWORD -keypass:env WWWALLET_ANDROID_KEY_PASSWORD -dname CN=AndroidTest -keyalg RSA -validity 2
keytool -exportcert -alias androiddebugkey -keystore "$RUNNER_TEMP/debug.jks" -storepass:env WWWALLET_ANDROID_STORE_PASSWORD | sha256sum | cut -d' ' -f1 > "$RUNNER_TEMP/signer.sha256"
export WWWALLET_ANDROID_STORE_B64="$(base64 -w0 "$RUNNER_TEMP/debug.jks")"
opts=()
if [[ ${1:-} == true ]]; then opts+=(-x :wrapper:buildPicker); fi
./gradlew --no-daemon --max-workers=3 :wrapper:assembleDebug "${opts[@]}" >"$RUNNER_TEMP/gradle.log" 2>&1 || { tail -55 "$RUNNER_TEMP/gradle.log"; exit 1; }
find wrapper/build -name '*.apk'
test -s wrapper/build/outputs/apk/debug/wrapper-debug.apk
signer=$(find "$ANDROID_HOME/build-tools" -type f -name apksigner | sort -V | tail -1)
"$signer" verify --print-certs wrapper/build/outputs/apk/debug/wrapper-debug.apk > "$RUNNER_TEMP/debug-cert.info"
grep -Fiq "$(cat "$RUNNER_TEMP/signer.sha256")" "$RUNNER_TEMP/debug-cert.info" || { echo "Debug APK signer mismatch"; exit 1; }
