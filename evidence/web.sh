#!/usr/bin/env bash
# Build the isolated Android test wallet from the downloaded browser SDK.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
cd "${FRONTEND:?Set FRONTEND to the wallet-frontend checkout}"
test -f vendor/siros-wallet-core/package.json
corepack pnpm install --frozen-lockfile
# The mdoc verifier must share @auth0/mdl's CBOR tag registry.
if [[ ! -e node_modules/cbor-x ]]; then
  cbor=$(node -p "require('node:path').dirname(require('node:module').createRequire(require.resolve('@auth0/mdl')).resolve('cbor-x/package.json'))")
  ln -s "$cbor" node_modules/cbor-x
fi
if [[ ! -e $here/node_modules ]]; then ln -s "$PWD/node_modules" "$here/node_modules"; fi

cp .env.template .env
export STATIC_PUBLIC_URL=https://localhost:17443
export OPENID4VCI_REDIRECT_URI=$STATIC_PUBLIC_URL/
export WALLET_BACKEND_URL=$STATIC_PUBLIC_URL/backend
export WS_URL=wss://localhost:17443/api/v2/wallet
export WEBAUTHN_RPID=localhost WALLET_ENGINE_MODE=local ALLOWED_TRANSPORTS=direct,websocket
export MULTI_LANGUAGE_DISPLAY=true WALLET_COMPANION_INTEGRATION=false LOG_LEVEL=warn
export npm_package_version=$(node -p "require('./package.json').version")
node <<'JS'
import { build } from 'vite';
import { resolve } from 'node:path';
import assert from 'node:assert/strict';

// Only the CI bundle opened at /signup can issue examples. The wallet owns
// key generation, signing, encrypted storage, and the authenticated API.
const target = resolve('src/context/WscdManagerClientContextProvider.tsx');
const marker = 'const value = useMemo(() => ({ wscdManagerClient: client }), [client]);';
let inserted = false;
await build({
  mode: 'development',
  build: { minify: 'esbuild', sourcemap: false },
  plugins: [{
    name: 'android-test-issuance', enforce: 'pre',
    transform(source, id) {
      if (id !== target) return;
      assert.ok(source.includes(marker), 'Wallet WSCD provider changed');
      inserted = true;
      return `
        let signup = location.origin === 'https://localhost:17443' && location.pathname === '/signup';
        let issued = false;
      ` + source.replace(marker, marker + `
        useEffect(() => {
          if (!signup || issued || !client || epoch === null) return;
          const fresh = () => {
            if (issued || epoch !== keystore.getWalletSession() ||
                keystore.getCalculatedWalletState()?.credentials.length !== 0) {
              throw Error('A fresh test wallet is required');
            }
          };
          const apiForTest = Object.freeze({
            async generate(count) {
              fresh();
              return client.generateKeypairs(count);
            },
            async store(rows) {
              fresh();
              issued = true;
              delete window.provisionExample;
              const [, encrypted, commit] = await keystore.addCredentials(rows, []);
              await api.updatePrivateData(encrypted);
              await commit();
              return keystore.getCalculatedWalletState().credentials.length;
            }
          });
          window.provisionExample = apiForTest;
          return () => {
            if (window.provisionExample === apiForTest) delete window.provisionExample;
          };
        }, [api, keystore, client, epoch]);
      `);
    },
  }],
});
assert.ok(inserted, 'Wallet WSCD provider was not bundled');
JS
