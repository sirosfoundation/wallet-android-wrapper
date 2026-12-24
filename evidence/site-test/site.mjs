import { randomUUID } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { createServer } from 'node:https';
import { join } from 'node:path';
import { createRequest } from '../vc/request.mjs';

const origin = 'https://localhost';
const tls = name => readFileSync(join(process.env.RUNNER_TEMP, 'verify.' + name));

function documentHTML({ title, request, documentId }) {
  const values = JSON.stringify({ title, request, origin }).replaceAll('<', '\\u003c');
  return `<!doctype html>
<html lang="en"><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
<title>Test verifier</title>
<style nonce="${documentId}">
*{box-sizing:border-box}body{margin:0;background:#f1f5fb;color:#142642;font:17px/1.45 system-ui,sans-serif}
main{width:min(92%,28rem);margin:auto}header{font-weight:600;display:flex;align-items:center;justify-content:space-between}
article{margin-top:max(12px,calc(46svh - 245px));background:white;padding:22px;border:1px solid #dfe6ef;border-radius:20px}
h1{font-size:26px;line-height:1.13;margin:0 0 12px;letter-spacing:-.03em}
header{margin-bottom:20px}small{font-size:12px;color:#2457a5;background:#ebf3ff;padding:4px 8px;border-radius:7px}
section{height:142px}p,footer{margin:0;color:#465b74}footer{margin-top:18px;text-align:center;font-size:14px}
button,output{width:100%;min-height:68px;border:0;border-radius:12px;font:inherit;font-weight:600}
button{color:white;background:#235bc2}button:disabled{background:#465b74}
output:not([hidden]){display:grid;place-items:center;background:#ffede8;color:#8f2f12;text-align:center;padding:8px}
output[data-status=verified]{color:#065636;background:#dff7ec}
</style>
<main><article><header>localhost <small>SIROS VC</small></header>
<section><h1></h1><p>Review the requested information before sharing.</p></section>
<button id="request" disabled>Request credentials</button><output hidden role="status"></output></article>
<footer>OpenID4VP · Digital Credentials API</footer></main>
<script nonce="${documentId}">
const { title, request, origin: expectedOrigin } = ${values};
const doc = document.currentScript.nonce;
const button = document.querySelector('button'), output = document.querySelector('output');
document.querySelector('h1').textContent = title;
async function post(action, payload = {}) {
  const response = await fetch(location.pathname + '/' + action, {
    method: 'POST', mode: 'same-origin', redirect: 'error', credentials: 'omit',
    headers: { 'Content-Type': 'application/json', 'X-Test-Document': doc }, body: JSON.stringify(payload)
  });
  if (!response.ok) throw new Error('Verifier unavailable');
  return response.json();
}
async function painted() {
  while (document.visibilityState !== 'visible') await new Promise(resolve =>
    document.addEventListener('visibilitychange', resolve, { once: true }));
  await new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve)));
}
function display(status, text) {
  button.hidden = true;
  output.hidden = false;
  output.dataset.status = status;
  output.textContent = text;
}
async function finish(action, data) {
  try {
    const { status, text } = await post(action, data);
    display(status, text);
    await painted();
    await post('shown', { status });
  } catch { display('error', 'Could not reach the verifier'); }
}
button.onclick = async () => {
  button.disabled = true;
  button.textContent = 'Waiting for your wallet…';
  let credential;
  try {
    if (location.origin !== expectedOrigin || !window.isSecureContext) throw new DOMException('', 'SecurityError');
    credential = await navigator.credentials.get({ digital: request });
    if (!(credential instanceof DigitalCredential)) throw new TypeError();
  } catch (error) {
    return finish('error', { code: error.name });
  }
  button.textContent = 'Verifying…';
  return finish('response', { protocol: credential.protocol, data: credential.data });
};
painted().then(() => {
  button.disabled = false;
  return post('ready', { secure: window.isSecureContext, digital: typeof DigitalCredential === 'function' });
}).catch(() => display('error', 'Could not reach the verifier'));
</script></html>`;
}

export async function startSite() {
  let active;
  const server = createServer({ key: tls('key'), cert: tls('pem') }, async (req, res) => {
    res.setHeader('Cache-Control', 'no-store');
    res.setHeader('Referrer-Policy', 'no-referrer');
    res.setHeader('X-Content-Type-Options', 'nosniff');
    function send(code, body = {}) {
      res.writeHead(code, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify(body));
    }
    console.log('Test verifier',req.method,req.headers.host==='localhost');
    const a = active;
    if (!a || req.headers.host !== 'localhost') return send(404);
    const { page } = a;
    if (req.method === 'GET' && req.url === a.path && !page.ready) {
      a.documentId = randomUUID();
      const nonce = "'nonce-" + a.documentId + "'";
      res.writeHead(200, {
        'Content-Type': 'text/html; charset=utf-8',
        'Content-Security-Policy': "default-src 'none'; script-src " + nonce + "; style-src " + nonce +
          "; connect-src 'self'; base-uri 'none'; frame-ancestors 'none'"
      });
      return res.end(documentHTML(a));
    }
    if (req.method !== 'POST' || req.headers.origin !== origin || !a.documentId ||
        req.headers['x-test-document'] !== a.documentId || req.headers['content-type'] !== 'application/json' ||
        !req.url.startsWith(a.path + '/')) return send(403);
    const action = req.url.slice(a.path.length + 1);
    let payload;
    try {
      let body = '';
      for await (const part of req) {
        body += part;
        if (body.length > 4_000_000) return send(413);
      }
      payload = JSON.parse(body);
    } catch { return send(400); }
    if (a !== active || !payload || typeof payload !== 'object') return send(409);
    if (action === 'ready' && !page.ready && payload.secure === true) {
      page.ready = true;
      page.digital = payload.digital === true;
      return send(200);
    }
    if (action === 'shown' && page.result && payload.status === page.result.status && !page.shown) {
      page.shown = true;
      return send(200);
    }
    if (!page.ready || a.consumed || !['response', 'error'].includes(action)) return send(409);
    a.consumed = true;
    function finish(result, text) {
      page.result = result;
      send(200, { status: result.status, text });
    }
    if (action === 'error') {
      const code = typeof payload.code === 'string' && /^[A-Za-z]{2,100}$/.test(payload.code) ? payload.code : 'Error';
      return finish({ status: 'requester-error', code }, 'Request ended · ' + code);
    }
    try {
      const verdict = await a.verify(payload);
      if (verdict.verified === true) return finish({ ...verdict, status: 'verified' }, 'Presentation verified');
      if (verdict.error === 'access_denied') return finish({ ...verdict, status: 'refused' }, 'Request declined');
    } catch (error) { console.log('VC rejected', error.code ?? error.message.slice(0,55),error.stack.split('request.mjs:')[1]?.split(')')[0]); }
    finish({ status: 'verification-failed' }, 'Verification failed');
  });
  await new Promise((resolve, reject) => {
    server.once('error', reject);
    server.listen(17444, '127.0.0.1', resolve);
  });
  return {
    async open(scenario, title) {
      const { request, verify } = await createRequest(scenario, origin);
      const path = '/check/' + randomUUID();
      const page = { url: origin + path, ready: false, shown: false, result: null };
      active = { page, path, title, request, verify };
      return page;
    },
    close: () => new Promise(resolve => server.close(resolve))
  };
}
