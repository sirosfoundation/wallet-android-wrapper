import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { X509Certificate, createHash, createPrivateKey, randomBytes } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { compactDecrypt, exportJWK, generateKeyPair, importJWK, jwtVerify, SignJWT } from 'jose';

const json = file => JSON.parse(readFileSync(file, 'utf8'));
const { entries, requests } = json(process.env.PICKER_JSON);
const values = { given_name: 'Erika', iban: 'NL91ABNA0417164300', user_id: 'erika-01' };
const hash = text => createHash('sha256').update(text).digest('base64url');
const fresh = () => randomBytes(24).toString('base64url');
const display = labels => Object.entries(labels).map(([locale, name]) => ({ locale, name }));
const dir = process.env.RUNNER_TEMP + '/siros-vc/';
const issuer = process.env.SUITE?.startsWith('site') ? {privateKey:createPrivateKey(readFileSync(dir+'sd.key')), x5c:[new X509Certificate(readFileSync(dir+'sd.pem')).raw.toString('base64')]} : await generateKeyPair('ES256');
const issuerURL = field => field === 'given_name' ? 'https://issuer.example' : 'https://issuer.bank.example';
// An SCA attestation is reserved for transactions. Issue a separate account for ordinary disclosure.
const account = { ...entries[1], id: '9', verifiableCredentialType: 'https://issuer.bank.example/credentials/account/1.0' };
const fixtures = [entries[0], account, entries[2], entries[1], entries[3], entries[4]];

// Disposable verifier identity and signing key. Neither leaves the test process.
const pem = execFileSync('openssl', ['req', '-x509', '-newkey', 'ec', '-pkeyopt', 'ec_paramgen_curve:prime256v1',
  '-keyout', '-', '-out', '-', '-nodes', '-days', '2', '-subj', '/CN=localhost',
  '-addext', 'subjectAltName=DNS:localhost', '-addext', 'basicConstraints=critical,CA:FALSE',
  '-addext', 'keyUsage=critical,digitalSignature'], { encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'] });
const signingKey = createPrivateKey(pem);
const x5c = [pem.split('-----BEGIN CERTIFICATE-----')[1].split('-----END')[0].replace(/\s/g, '')];

export async function issue(keys, teen = false) {
  assert.ok(keys.length >= 1 && keys.length <= fixtures.length);
  return Promise.all(keys.map(async ({ kid, publicKey }, i) => {
    assert.ok(kid && publicKey.x && publicKey.y && !publicKey.d);
    const { id, display: card, verifiableCredentialType: vct, docType } = fixtures[i];
    if (id === '44') return (await import('./proofs/proofs.mjs')).issueProof({ kid, publicKey }, teen);
    const claims = Object.entries(card.claimLabels).map(([path, names]) => ({ path: JSON.parse(path), display: display(names) }));
    const field = claims[0].path.at(-1);
    const { category, transaction_data_types } = id === '7' || id === '8'
      ? json(process.env.CORE + '/crates/siros-ts12/tests/data/cs12-sca-' + (id === '7' ? 'iban' : 'user') + '.json') : {};
    const metadata = [
      { type: 'org.siros.issuance.configuration', value: JSON.stringify({ display: display(card.titles), claims, category, transaction_data_types }) },
      { type: 'org.siros.issuance.issuer_display', value: JSON.stringify(display({ en: card.subtitle })) }
    ];
    const row = { credentialId: +id, batchId: +id, instanceId: 0, kid, metadata };
    if (docType) return { ...row, format: 'mso_mdoc', credentialConfigurationId: docType,
      credentialIssuerIdentifier: 'https://issuer.example/tenant',
      data: await (await import('./lib/mdoc.mjs')).ageCredential(publicKey, teen) };
    const disclosure = Buffer.from(JSON.stringify([fresh(), field, values[field]])).toString('base64url');
    const jwt = await new SignJWT({ vct, cnf: { jwk: publicKey }, _sd: [hash(disclosure)], _sd_alg: 'sha-256' })
      .setProtectedHeader({ alg: 'ES256', typ: 'dc+sd-jwt', x5c:issuer.x5c }).setIssuer(issuerURL(field))
      .setIssuedAt().setExpirationTime('1h').sign(issuer.privateKey);
    return { ...row, format: 'dc+sd-jwt',
      data: jwt + '~' + disclosure + '~', credentialIssuerIdentifier: issuerURL(field), credentialConfigurationId: vct };
  }));
}

async function verifySD(query, token, auth, origin) {
  const [jwt, disclosure, kb, ...extra] = token.split('~');
  assert.ok(kb && !extra.length);
  const field = query.claims[0].path[0], algorithms = ['ES256'];
  const { payload } = await jwtVerify(jwt, issuer.publicKey, { algorithms, issuer: issuerURL(field) });
  assert.ok(query.meta.vct_values.includes(payload.vct) && payload._sd.includes(hash(disclosure)));
  assert.deepEqual(JSON.parse(Buffer.from(disclosure, 'base64url')).slice(1), [field, values[field]]);
  const binding = await jwtVerify(kb, await importJWK(payload.cnf.jwk, 'ES256'), {
    algorithms, audience: 'origin:' + origin, maxTokenAge: '120s', typ: 'kb+jwt'
  });
  const proof = binding.payload;
  assert.equal(proof.nonce, auth.nonce);
  assert.equal(proof.sd_hash, hash(jwt + '~' + disclosure + '~'));
  if (query.id === 'sca') {
    assert.deepEqual(proof.transaction_data_hashes, auth.transaction_data.map(hash));
    assert.equal(proof.transaction_data_hashes_alg, 'sha-256');
    assert.equal(proof.response_mode, auth.response_mode);
    assert.deepEqual(proof.amr, [{ knowledge: 'other' }, { inherence: 'other' }]);
  }
  return field;
}

export async function createRequest(scenario, origin) {
  if (origin !== 'https://localhost:17444') assert.match(origin, /^android:apk-key-hash:[A-Za-z0-9+/_-]{43}$/);
  const denied = scenario === 'zkp-age-refused' || scenario === 'zkp-both-refused';
  const sample = structuredClone(requests[denied ? scenario.replace(/-refused$/, '') : scenario]);
  assert.ok(sample, 'Unknown picker scenario');
  for (const q of sample.dcql_query.credentials) {
    if (q.id === 'account') q.meta.vct_values = [account.verifiableCredentialType];
  }
  const recipient = await generateKeyPair('ECDH-ES', { crv: 'P-256' });
  const enc = { ...await exportJWK(recipient.publicKey), alg: 'ECDH-ES', use: 'enc', kid: '1' };
  const auth = { ...sample, client_id: 'x509_san_dns:localhost', expected_origins: [origin],
    nonce: fresh(), response_type: 'vp_token', response_mode: 'dc_api.jwt',
    client_metadata: { ...sample.client_metadata, jwks: { keys: [enc] }, encrypted_response_enc_values_supported: ['A128GCM'] } };
  const jar = await new SignJWT(auth).setProtectedHeader({ alg: 'ES256', typ: 'oauth-authz-req+jwt', x5c })
    .setAudience('https://self-issued.me/v2').setIssuedAt().setExpirationTime('10m').sign(signingKey);
  const protocol = 'openid4vp-v1-signed';
  const request = { requests: [{ protocol, data: { request: jar } }] };
  let used = false;
  async function verify(credentialJson) {
    assert.ok(!used, 'Response already consumed');
    const reply = typeof credentialJson === 'string' ? JSON.parse(credentialJson) : credentialJson;
    assert.equal(reply.protocol, protocol);
    let data = reply.data;
    if (data.response) {
      assert.deepEqual(Object.keys(data), ['response']);
      const { plaintext } = await compactDecrypt(data.response, recipient.privateKey, {
        keyManagementAlgorithms: ['ECDH-ES'], contentEncryptionAlgorithms: ['A128GCM']
      });
      data = JSON.parse(new TextDecoder().decode(plaintext));
    } else assert.ok(denied, 'Missing encrypted response');
    if (denied) {
      assert.ok(data.error === 'access_denied' && Object.keys(data).every(k => ['error', 'error_description'].includes(k)));
      used = true;
      return { scenario, error: 'access_denied' };
    }
    const { vp_token: tokens, error } = data;
    const queries = auth.dcql_query.credentials;
    assert.ok(!error && tokens);
    assert.deepEqual(Object.keys(tokens).sort(), queries.map(q => q.id).sort());
    const fields = [], result = { verified: true, scenario, fields };
    for (const q of queries) {
      assert.ok(Array.isArray(tokens[q.id]) && tokens[q.id].length === 1);
      const token = tokens[q.id][0];
      if (q.format === 'zkp_req') {
        const { verifyProof } = await import('./proofs/proofs.mjs');
        const proof = await verifyProof({ auth, origin, enc, vpToken: tokens, id: q.id });
        assert.ok(proof.verified && proof.hasPseudonym === q._req.some(f => f.fn_id === 'pseudonym'));
        result.hasPseudonym = proof.hasPseudonym;
      } else if (q.format === 'mso_mdoc') {
        await (await import('./lib/mdoc.mjs')).verifyAge(token, origin, auth.nonce, enc);
        fields.push('age_over_18');
      } else {
        fields.push(await verifySD(q, token, auth, origin));
        if (q.id === 'sca') Object.assign(result, { strongVerified: true, transactionBound: true });
      }
    }
    used = true;
    return result;
  }
  return { request, verify };
}
