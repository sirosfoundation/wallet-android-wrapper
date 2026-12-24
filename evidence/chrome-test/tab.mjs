// Attach to the visible Chrome tab only. The site owns the credentials request and response.
import assert from 'node:assert/strict';
import { once } from 'node:events';
import { setTimeout as wait } from 'node:timers/promises';
import { execFileSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

async function inTab(url, action) {
  const { CHROME_PORT: port, GITHUB_ACTIONS, GITHUB_EVENT_NAME, CI_HOST } = process.env;
  assert.ok(GITHUB_ACTIONS === 'true' && GITHUB_EVENT_NAME === 'workflow_dispatch' && CI_HOST === 'github-hosted');
  assert.match(url, /^https:\/\/localhost:17444\/check\/[a-f0-9-]{36}$/);
  assert.match(port, /^\d+$/);
  let page;
  for (let i=0; i<20; ++i) {
    const targets = await (await fetch('http://127.0.0.1:'+port+'/json/list',{signal:AbortSignal.timeout(4000)})).json();
    page = targets.find(t => t.type === 'page' && t.url === url);
    if (page) break;
    await wait(250);
  }
  assert.ok(page?.id, 'Verifier tab is missing');
  const endpoint = new URL(page.webSocketDebuggerUrl);
  assert.ok(endpoint.protocol === 'ws:' && endpoint.hostname === '127.0.0.1' && endpoint.port === port);
  const ws = new WebSocket(endpoint);
  let seq=0;
  try {
    await once(ws,'open',{signal:AbortSignal.timeout(5000)});
    async function send(method, params={}) {
      const id = ++seq;
      const signal = AbortSignal.timeout(6000);
      ws.send(JSON.stringify({id,method,params}));
      while (true) {
        const [msg] = await once(ws,'message',{signal});
        const data = JSON.parse(msg.data);
        if (data.id !== id) continue;
        assert.ok(!data.error && !data.result.exceptionDetails, 'Chrome command failed: '+method);
        return data.result;
      }
    }
    const { frameTree: { frame } } = await send('Page.getFrameTree');
    assert.ok(frame.url === url && frame.loaderId && frame.securityOrigin === 'https://localhost:17444', 'Verifier origin mismatch');
    const {result} = await send('Runtime.evaluate', {returnByValue:true,expression: '(' + function () {
      const button = document.querySelector('#request');
      const output = document.querySelector('output');
      const rect = button?.getBoundingClientRect();
      return {
        trusted: window.isSecureContext && window === top && document.visibilityState === 'visible',
        domFocus:document.hasFocus(),
        digital: typeof DigitalCredential === 'function',
        enabled: !!button && !button.disabled && !button.hidden && rect.height > 0,
        left: rect?.left + rect?.width/2, top: rect?.top + rect?.height/2,
        status: output?.getClientRects().length && !output.hidden ? output.dataset.status : null
      };
    }.toString() + ')()'});
    assert.ok(result.value.trusted, 'Expected a visible secure top-level document');
    return await action({id:page.id, loaderId:frame.loaderId, url}, result.value, send);
  } finally { ws.close(); }
}

export async function navigateVerifier(url) {
  assert.match(url, /^https:\/\/localhost:17444\/check\/[a-f0-9-]{36}$/);
  const local='http://127.0.0.1:'+process.env.CHROME_PORT;
  const pages=await (await fetch(local+'/json/list')).json();
  const target=pages.find(p=>p.type==='page' && /^(chrome(-native)?:\/\/newtab|about:blank|chrome:\/\/new-tab-page)/.test(p.url));
  if(!target) {
    const created=await fetch(local+'/json/new?'+encodeURIComponent(url),{method:'PUT'});
    console.log('Opened verifier in a new tab',created.status);
    assert.ok(created.ok);return;
  }
  const endpoint=new URL(target.webSocketDebuggerUrl);
  assert.ok(endpoint.protocol==='ws:' && endpoint.hostname==='127.0.0.1' && endpoint.port===process.env.CHROME_PORT);
  const ws=new WebSocket(endpoint);
  await once(ws,'open',{signal:AbortSignal.timeout(6000)});
  try{
    ws.send(JSON.stringify({id:1,method:'Page.navigate',params:{url,transitionType:'typed'}}));
    const [msg]=await once(ws,'message',{signal:AbortSignal.timeout(20000)});
    const reply=JSON.parse(msg.data);
    console.log('Chrome verifier navigation',reply.result?.errorText || reply.error?.code || 'started');
  } finally {ws.close();}
}
export function chromeClick(url) {
  return inTab(url, async (tab, state, send) => {
    assert.ok(state.domFocus && state.enabled && state.digital, 'Digital Credentials API or the request button unavailable');
    const driver = fileURLToPath(new URL('./chrome.py',import.meta.url));
    const tapped = execFileSync('python3',[driver,'request'],{encoding:'utf8',timeout:25000}).trim();
    if (tapped !== 'tapped') {
      // Chrome sometimes omits web content from Android's accessibility hierarchy.
      // Deliver a real touch to the browser viewport, without invoking page JavaScript.
      await send('Input.dispatchTouchEvent',{type:'touchStart',touchPoints:[{x:state.left,y:state.top}]});
      await send('Input.dispatchTouchEvent',{type:'touchEnd',touchPoints:[]});
    }
    return tab;
  });
}

export function chromeCheck(tab) {
  return inTab(tab.url, (current, state) => {
    assert.ok(tab.id === current.id && tab.loaderId === current.loaderId, 'Verifier tab or document changed');
    assert.ok(state.status, 'No visible result on the verifier page');
    console.log("Same visible document and tab. Chrome content focus:",state.domFocus);
    return {status:state.status,domFocus:state.domFocus};
  });
}
