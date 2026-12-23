#!/usr/bin/env bash
# Until the first wallet-core release that ships the SIROS picker, build the
# bindings, encoder and CredMan WASM together from the same pinned revision.
set -euo pipefail
out="$1"
rev=a89eeeedd903ab973c3ce57bbf161ac785098c90
work="$PWD/build/wallet-core/$rev"
mkdir -p "$work" "$out/kotlin" "$out/assets/siros-picker"
cd "$work"
if [[ ! -f .extracted ]]; then
    curl -fsSL --retry 3 "https://codeload.github.com/sirosfoundation/siros-wallet-core/tar.gz/$rev" -o core.tar.gz
    echo "d508e80a3addd53d33bd2482b5540238629d1f1973ba463f1a879e26268762a2  core.tar.gz" | shasum -a 256 -c -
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
