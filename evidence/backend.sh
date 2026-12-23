#!/usr/bin/env bash
# Disposable Android CI services. Start after signing the APK. Stop in an always() step.
set -euo pipefail
umask 077

# Public multi-arch releases, go-wallet-backend 0.26.0 and go-trust 0.32.0.
backend_image=ghcr.io/sirosfoundation/go-wallet-backend@sha256:4b5d563fcc4115645621b73e3dd186e9f067947c30c66d211d598f7c947b1df0
trust_image=ghcr.io/sirosfoundation/go-trust@sha256:78255cc0c2da9c148346a6d2517dc27ed9ddee66bc797e3da32a7f179189ff64
port=${BACKEND_PORT:-3101}
[[ $port =~ ^[1-9][0-9]{3,4}$ && $port -lt 65535 ]] || exit 2
backend="wallet-android-ci-${GITHUB_RUN_ID:-local}-${GITHUB_RUN_ATTEMPT:-1}-$port"
trust="$backend-trust"

stop_services() {
  for service in "$trust" "$backend"; do
    if [[ $(docker inspect --format '{{index .Config.Labels "org.siros.wallet.android-e2e"}}' "$service" 2>/dev/null || true) == "$backend" ]]; then
      docker stop --time 3 "$service" >/dev/null
    fi
  done
}

case ${1:-} in
  stop) stop_services; exit ;;
  start) [[ -f ${2:-} ]] || { echo "Provide the signed debug APK" >&2; exit 2; } ;;
  *) echo "Usage: $0 start path/to/debug.apk | stop" >&2; exit 2 ;;
esac
for service in "$backend" "$trust"; do
  if docker inspect "$service" >/dev/null 2>&1; then
    echo "An Android CI service is already running on this port" >&2
    exit 1
  fi
done

# Android WebAuthn uses the base64url SHA-256 digest of the installed signing
# certificate. It changes whenever a runner generates its debug keystore.
sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:?Android SDK required}}
signer=$(find "$sdk/build-tools" -type f -name apksigner | sort -V | tail -1)
digest=$("$signer" verify --print-certs "$2" | awk '/^Signer #1 certificate SHA-256 digest:/ {print $NF}')
[[ $digest =~ ^[0-9a-fA-F]{64}$ ]] || { echo "APK signer unavailable" >&2; exit 1; }
apk_hash=$(python3 -c 'import base64,sys; print(base64.urlsafe_b64encode(bytes.fromhex(sys.argv[1])).decode().rstrip("="))' "$digest")

tmp=$(mktemp -d "${RUNNER_TEMP:-${TMPDIR:-/tmp}}/wallet-ci.XXXXXXXX")
ready=false
cleanup() {
  if [[ $ready != true ]]; then stop_services; fi
  # The running container keeps read-only file mounts until it stops.
  for file in "$tmp/signing.pem" "$tmp/config.yaml"; do
    if [[ -f $file ]]; then unlink "$file"; fi
  done
  rmdir "$tmp"
}
trap cleanup EXIT
openssl genpkey -algorithm EC -pkeyopt ec_paramgen_curve:prime256v1 -out "$tmp/signing.pem"
cat > "$tmp/config.yaml" <<YAML
server:
  host: "0.0.0.0"
  port: $port
  base_url: "http://localhost:$port"
  rp_id: "localhost"
  rp_name: "Wallet Android CI"
  rp_origin: "https://localhost:17443"
  rp_origins: ["android:apk-key-hash:$apk_hash"]
  cors:
    allowed_origins: ["https://localhost:17443"]
    allowed_methods: [GET, POST, PUT, DELETE, OPTIONS]
    allowed_headers: [Content-Type, X-Token-Mode, X-Tenant-ID, Authorization, If-None-Match, X-Private-Data-If-Match, X-Private-Data-If-None-Match]
    exposed_headers: [X-Private-Data-ETag]
    allow_credentials: true
storage:
  type: memory
jwt:
  secret: "$(openssl rand -hex 32)"
as:
  enabled: true
  external_url: "http://localhost:$port"
  signing_key_path: "/app/signing.pem"
  rules_dir: "/app/rules"
authzen_proxy:
  enabled: true
  pdp_url: "http://127.0.0.1:6001"
YAML

# The registry is test-only. Its listener stays inside the backend namespace.
options=(--rm --detach --log-driver none --label "org.siros.wallet.android-e2e=$backend")
docker run "${options[@]}" --name "$backend" --user "$(id -u):$(id -g)" \
  -p "127.0.0.1:$port:$port" -p "127.0.0.1:$((port+1)):8082" \
  -v "$tmp/config.yaml:/app/configs/config.yaml:ro" -v "$tmp/signing.pem:/app/signing.pem:ro" \
  "$backend_image" --mode=backend,engine >/dev/null
docker run "${options[@]}" --name "$trust" --network "container:$backend" \
  "$trust_image" --host 127.0.0.1 --registry always-trusted >/dev/null

url="http://127.0.0.1:$port"
for attempt in {1..45}; do
  if curl --max-time 2 -fs "$url/health" >/dev/null &&
     curl --max-time 2 -fs "$url/auth/.well-known/jwks.json" >/dev/null &&
     docker exec "$trust" wget -q -T 2 -O /dev/null http://127.0.0.1:6001/healthz; then
    ready=true
    echo "Disposable wallet backend and test registry ready on loopback ($port)"
    exit 0
  fi
  docker inspect "$backend" "$trust" >/dev/null 2>&1 || break
  sleep 1
done
echo "Wallet backend or test registry did not become ready" >&2
exit 1
