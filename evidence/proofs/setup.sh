#!/usr/bin/env bash
# Build the proof verifier with the wallet's pinned core checkout and lockfile.
set -euo pipefail
core=$(realpath "${CORE:?Set CORE to the pinned siros-wallet-core checkout}")
cd "$(dirname "$0")"
mkdir -p .build
git -C "$core" archive HEAD | tar -x -C .build
mkdir -p .build/proving/e2e/examples
cp android_verifier.rs .build/proving/e2e/examples/
(
  cd .build/proving
  GIT_CONFIG_COUNT=1 GIT_CONFIG_KEY_0=url.https://github.com/.insteadOf GIT_CONFIG_VALUE_0=git@github.com: python3 v2/stage.py
  CARGO_PROFILE_RELEASE_LTO=off CARGO_PROFILE_RELEASE_CODEGEN_UNITS=16 \
    cargo build --release --locked --target-dir target -p siros-zkp-proving-e2e --example android_verifier --features v2
)

# Public synthetic issuer used by the verifier's testing::v07 trust anchor.
rev=8fafd9c1c3002af15bc211468693db0ed0680174
file=test-vectors/nym_auth_v0.7/gen_nym_auth_v07.py
if [[ -n ${RULEBOOK:-} ]]; then
  git -C "$RULEBOOK" show "$rev:$file" > .build/generator.py
else
  curl -fsSL "https://raw.githubusercontent.com/sirosfoundation/nym_auth_rulebook/$rev/$file" -o .build/generator.py
fi
echo '21318da5892d5a2e93bf267a4846074797fedd6b11170094eeab6ab6e0115d39  .build/generator.py' | sha256sum --check
# Use only the issuance part. Bind the real WSCD public key, emit no key files
# and supply a fresh test opening for each wallet instead of a fixed vector.
sed -e '/^OUT/d' -e '/^(OUT /d' -e '/^    issuer_signed =/q' \
    -e 's/xy(dev.public_key())/xy(dev)/' \
    -e 's/^secret_seed  = .*/secret_seed = __import__("secrets").token_bytes(16)/' \
    -e 's/^birth_date   = .*/birth_date = "2010-05-17" if sys.argv[1] == "teen" else "1990-05-17"/' \
    .build/generator.py > .build/issuer.py
echo '    return issuer_signed' >> .build/issuer.py
python3 -m pip install --quiet --upgrade --target .build/python cryptography==46.0.5 cbor2==6.1.2
