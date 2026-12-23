"""Produce a test IssuerSigned for the wallet's public device key."""
import base64
import json
import sys
from issuer import NS, build, ec, enc, psc_real, secret_seed

key = json.load(sys.stdin)

def coordinate(name):
    return int.from_bytes(base64.urlsafe_b64decode(key[name] + '=='), 'big')

def encode(value):
    return base64.urlsafe_b64encode(value).decode().rstrip('=')

holder = ec.EllipticCurvePublicNumbers(coordinate('x'), coordinate('y'), ec.SECP256R1()).public_key()
signed = build('', psc_real, True, holder)
aux = dict(type='commitment', alg='aes-128', opening=encode(secret_seed),
           value_digest=dict(namespace=NS, digest_id=0))
print(json.dumps(dict(data=encode(enc(signed)), metadata=[dict(type='auxiliary_data', value=[aux])])))
