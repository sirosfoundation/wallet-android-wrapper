import 'reflect-metadata';
import { readFileSync } from 'node:fs';
import { createPrivateKey } from 'node:crypto';
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import * as x509 from '@peculiar/x509';
import { Document, Verifier } from '@auth0/mdl';
import { DataItem, cborEncode, getCborEncodeDecodeOptions, setCborEncodeDecodeOptions } from '@auth0/mdl/lib/cbor/index.js';
import { SessionTranscript } from '@owf/mdoc';
import { Decoder } from 'cbor-x';
import { calculateJwkThumbprint } from 'jose';

const keys = () => crypto.subtle.generateKey({ name: 'ECDSA', namedCurve: 'P-256' }, true, ['sign', 'verify']);
const authority = await keys(), signer = await keys();
const issuer = 'C=SE,CN=Test issuer', docType = 'eu.europa.ec.eudi.pid.1';
async function certificate(ca) {
  const { publicKey } = ca ? authority : signer;
  const usage = x509.KeyUsageFlags;
  const cert = await x509.X509CertificateGenerator.create({
    subject: ca ? issuer : 'C=SE,CN=Test PID', issuer, signingKey: authority.privateKey, publicKey,
    signingAlgorithm: { name: 'ECDSA', hash: 'SHA-256' },
    extensions: [
      new x509.BasicConstraintsExtension(ca, undefined, true),
      new x509.KeyUsagesExtension(ca ? usage.keyCertSign | usage.cRLSign : usage.digitalSignature, true),
      await x509.SubjectKeyIdentifierExtension.create(publicKey),
      await x509.AuthorityKeyIdentifierExtension.create(authority.publicKey),
      ...ca ? [] : [new x509.ExtendedKeyUsageExtension(['1.0.18013.5.1.2']),
        new x509.SubjectAlternativeNameExtension([{ type: 'url', value: 'https://issuer.example/tenant' }])]
    ]
  });
  return cert.toString('pem');
}
const root = await certificate(true), leaf = await certificate(false);

export async function ageCredential(publicKey, teen) {
  const old = getCborEncodeDecodeOptions();
  try {
    setCborEncodeDecodeOptions({ ...old, variableMapSize: true });
    const dir=process.env.RUNNER_TEMP+'/siros-vc/';
    const test=process.env.SUITE?.startsWith('site');
    const issuerPrivateKey = test ? createPrivateKey(readFileSync(dir+'pid.key')).export({format:'jwk'})
      : await crypto.subtle.exportKey('jwk', signer.privateKey);
    const issuerCertificate = test ? ['pid.pem','ca.pem'].map(file=>readFileSync(dir+file,'utf8')) : [leaf,root];
    const doc = await new Document(docType)
      .addIssuerNameSpace(docType, { age_over_18: !teen, issuing_country: 'SE' })
      .useDigestAlgorithm('SHA-256')
      .addValidityInfo({ validUntil: new Date(Date.now() + 86400000) })
      .addDeviceKeyInfo({ deviceKey: { ...publicKey, alg: 'ES256' } })
      .sign({ issuerPrivateKey, issuerCertificate, kid: 'pid', alg: 'ES256' });
    return Buffer.from(cborEncode(doc.prepare().get('issuerSigned'))).toString('base64url');
  } finally { setCborEncodeDecodeOptions(old); }
}

export async function verifyAge(token, origin, nonce, enc) {
  const transcript = await SessionTranscript.forOid4VpDcApi({
    origin, nonce, jwkThumbprint: Buffer.from(await calculateJwkThumbprint(enc), 'base64url')
  }, { crypto: { digest: ({ digestAlgorithm, bytes }) => createHash(digestAlgorithm).update(bytes).digest() } });
  const transcriptData = new Decoder({ mapsAsObjects: false }).decode(Buffer.from(transcript.encode()));
  const { documents } = await new Verifier([root]).verify(Buffer.from(token, 'base64url'), {
    encodedSessionTranscript: cborEncode(DataItem.fromData(transcriptData))
  });
  assert.equal(documents.length, 1);
  assert.equal(documents[0].docType, docType);
  assert.deepEqual(documents[0].issuerSignedNameSpaces, [docType]);
  assert.deepEqual(documents[0].getIssuerNameSpace(docType), { age_over_18: true });
  assert.deepEqual(Object.keys(documents[0].deviceSigned.nameSpaces), []);
}
