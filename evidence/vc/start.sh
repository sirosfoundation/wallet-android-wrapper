#!/bin/bash
set -euo pipefail
test "${GITHUB_ACTIONS:-}" = true
test "${CI_HOST:-}" = github-hosted
test "${GITHUB_EVENT_NAME:-}" = workflow_dispatch
source_root=$PWD
out="$RUNNER_TEMP/siros-vc"
mkdir -p "$out"
(
  cd evidence/proofs
  PYTHONPATH=.build:.build/python python3 -c 'from issuer import iaca;from cryptography.hazmat.primitives import serialization;print(iaca.public_bytes(serialization.Encoding.PEM).decode())' adult > "$out/iaca.pem"
)
cd "$out"
bash "$source_root/evidence/vc/issuer-cert.sh"
openssl req -new -x509 -nodes -days 1 -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 -keyout rp.key -out rp.crt \
  -subj '/CN=localhost/O=SIROS Test Verifier/C=SE' -addext 'subjectAltName=DNS:localhost' \
  -addext 'keyUsage=critical,digitalSignature' -addext 'basicConstraints=critical,CA:FALSE'
sed -e "s|VC_SOURCE|$source_root/siros-vc|g;s|TEST_ROOT|$out|g;s/EPHEMERAL_SALT/$(openssl rand -hex 32)/" "$source_root/evidence/vc/config.yaml" > config.yaml
cat iaca.pem ca.pem > roots.pem
cat >pdp.yaml <<'YAML'
server:
  host: "0.0.0.0"
  port: "6001"
registries:
  etsi:
    enabled: true
    name: "test-issuers"
    cert_bundle: "/roots.pem"
YAML
chmod 644 roots.pem pdp.yaml
docker run -d --rm -p 127.0.0.1:27406:27017 mongo:7.0 --quiet >/dev/null
docker run -d --rm -p 127.0.0.1:16409:6001 -v "$out/roots.pem:/roots.pem:ro" -v "$out/pdp.yaml:/pdp.yaml:ro" \
  ghcr.io/sirosfoundation/go-trust@sha256:78255cc0c2da9c148346a6d2517dc27ed9ddee66bc797e3da32a7f179189ff64 --config /pdp.yaml >/dev/null
curl -fsS --retry 20 --retry-all-errors --retry-delay 1 --max-time 3 http://127.0.0.1:16409/healthz >/dev/null
cd "$source_root/siros-vc"
export VC_CONFIG_YAML="$out/config.yaml"
chmod +x bin/vc_verifier-nymv2
bin/vc_verifier-nymv2 >"$out/log" 2>&1 &
for n in {1..30}; do
  if curl -fs http://127.0.0.1:18410/ui/metadata >/dev/null; then echo 'SIROS VC ready'; exit 0; fi
  sleep 1
done
head -5 "$out/log" | cut -c1-170
exit 1
