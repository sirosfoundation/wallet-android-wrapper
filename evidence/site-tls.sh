#!/bin/bash
set -euo pipefail
test "${GITHUB_ACTIONS:-}" = true
test "${CI_HOST:-}" = github-hosted
test "${GITHUB_EVENT_NAME:-}" = workflow_dispatch
cd "${RUNNER_TEMP:?}"
umask 077
openssl req -x509 -newkey rsa:2048 -nodes -days 1 -sha256 -subj '/CN=SIROS disposable emulator localhost' \
  -addext 'basicConstraints=critical,CA:true,pathlen:0' -addext 'keyUsage=critical,keyCertSign,cRLSign' \
  -addext 'nameConstraints=critical,permitted;DNS:localhost' \
  -keyout verify-ca.key -out verify-ca.crt 2>/dev/null
openssl req -new -newkey rsa:2048 -nodes -sha256 -subj '/CN=localhost' -keyout verify.key -out verify.csr 2>/dev/null
cat > verify.ext <<'END'
basicConstraints=critical,CA:false
keyUsage=critical,digitalSignature,keyEncipherment
subjectAltName=DNS:localhost
extendedKeyUsage=serverAuth
END
openssl x509 -req -in verify.csr -CA verify-ca.crt -CAkey verify-ca.key -CAcreateserial -out verify.pem -days 1 -sha256 -extfile verify.ext
openssl verify -verify_hostname localhost -purpose sslserver -CAfile verify-ca.crt verify.pem
