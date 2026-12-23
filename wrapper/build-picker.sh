#!/usr/bin/env bash
# Until the first wallet-core release that ships the SIROS picker, build the
# bindings, encoder and CredMan WASM together from the same pinned revision.
set -euo pipefail
out="$1"
rev=73e6640bee41f8fdc1f3ef2aae1b6b70d48fbc2d
work="$PWD/build/wallet-core/$rev"
mkdir -p "$work" "$out/kotlin" "$out/assets/siros-picker"
cd "$work"
if [[ ! -f .extracted ]]; then
    curl -fsSL --retry 3 "https://codeload.github.com/sirosfoundation/siros-wallet-core/tar.gz/$rev" -o core.tar.gz
    echo "09ce68dbca9e54ad42187eb7eefc76a2358d5d6243e288face510fcc995fe0c8  core.tar.gz" | shasum -a 256 -c -
    tar -xzf core.tar.gz --strip-components=1
    touch .extracted
fi

export PATH="$work/bin:$PATH"
command -v cargo-ndk >/dev/null || cargo install cargo-ndk --locked --version 4.1.2 --root "$work"
make aar VERSION=picker
unzip -qo target/siros-wallet-core-picker.aar 'jni/*' 'assets/siros/*/zkp.mf2' -d "$out"
# The proximity SDK already contributes an unrelated assets/matcher.wasm.
unzip -p target/siros-wallet-core-picker.aar assets/matcher.wasm > "$out/assets/siros-picker/matcher.wasm"
cp bindings/kotlin/uniffi/engine_adapter_sdk/engine_adapter_sdk.kt "$out/kotlin/"
