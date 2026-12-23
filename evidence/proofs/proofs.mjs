import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

const cwd = fileURLToPath(new URL('.', import.meta.url));

function invoke(command, args, data) {
  try {
    return JSON.parse(execFileSync(command, args, {
      cwd, input: JSON.stringify(data), encoding: 'utf8', stdio: 'pipe',
      env: { PATH: process.env.PATH, PYTHONPATH: '.build:.build/python', PYTHONDONTWRITEBYTECODE: '1' },
    }));
  } catch {
    throw new Error('DC API proof fixture or verification failed');
  }
}

export async function issueProof({ kid, publicKey }, teen = false) {
  const { kty, crv, x, y } = publicKey;
  assert.ok(kid && kty === 'EC' && crv === 'P-256' && x && y && !('d' in publicKey));
  const issued = invoke('python3', ['issue.py', teen ? 'teen' : 'adult'], { x, y });
  return { ...issued, credentialId: 44, batchId: 44, instanceId: 0, kid, format: 'mso_mdoc',
    credentialIssuerIdentifier: 'https://issuer.example', credentialConfigurationId: 'eu.europa.ec.eudi.nym_auth.1' };
}

export async function verifyProof({ auth, origin, enc, vpToken, id }) {
  if (origin !== 'https://localhost:17444') assert.match(origin, /^android:apk-key-hash:[A-Za-z0-9+/_-]{43}$/);
  assert.deepEqual(auth.expected_origins, [origin]);
  assert.equal(auth.response_mode, 'dc_api.jwt');
  assert.ok(enc.alg === 'ECDH-ES' && !('d' in enc));
  assert.deepEqual(auth.client_metadata.jwks.keys, [enc]);
  const query = auth.dcql_query.credentials.find(q => q.id === id);
  assert.ok(query?.format === 'zkp_req' && Array.isArray(vpToken[id]) && vpToken[id].length === 1);
  return invoke('.build/proving/target/release/examples/android_verifier', [],
    { auth, origin, query, proof: vpToken[id][0] });
}
