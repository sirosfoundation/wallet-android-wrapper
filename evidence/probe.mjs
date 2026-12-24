import { startSite } from './site-test/site.mjs';
import { chromeClick, chromeCheck, navigateVerifier } from './chrome-test/tab.mjs';
import { once } from 'node:events';
import { execFileSync, spawn } from 'node:child_process';
import { mkdirSync, readFileSync, writeFileSync, existsSync } from 'node:fs';
import { createInterface } from 'node:readline';
import { setTimeout as wait } from 'node:timers/promises';
import assert from 'node:assert/strict';
import { issue, createRequest } from './verifier.mjs';
import { serve } from './serve.mjs';

const { OUT, SIGNER_DIGEST, FRONTEND, PICKER_JSON, WWWALLET_ANDROID_APPLICATION_ID: pkg } = process.env;
assert.equal(pkg, 'org.siros.wwwallet.debug');
assert.match(SIGNER_DIGEST, /^[a-f0-9]{64}$/i);
const origin = 'android:apk-key-hash:' + Buffer.from(SIGNER_DIGEST, 'hex').toString('base64').slice(0,43);
const site = process.env.SUITE?.startsWith('site') ? await startSite() : null;
const chrome = ()=>focus().includes('u0 com.android.chrome/');
const wallet = 'https://localhost:17443';
const readJSON = file => JSON.parse(readFileSync(file, 'utf8'));
const t = readJSON(FRONTEND + '/src/locales/en.json');
const { entries } = readJSON(PICKER_JSON);
const adb = (...args) => execFileSync('adb', ['-e', ...args], { timeout: 30000, maxBuffer: 8e6, stdio: ['ignore','pipe','pipe'] });
const shell = command => adb('shell',command).toString().trim();
const focus = () => shell('dumpsys -t 5 window displays | grep mCurrentFocus= || true');
const on = activity => focus().includes(pkg+'/org.siros.wwwallet.'+activity+'Activity');
const waitUntil = async (label, fn, ms = 25000) => {
  const end = Date.now()+ms;
  do {
    const value = await fn();
    if (value) return value;
    await wait(350);
  } while (Date.now() < end);
  throw Error('Timed out waiting for '+label);
};
let dir, active, result, stage, ready, picked, reviewed, connected = false;
function start(name) {
  dir = OUT+'/en/'+name;
  mkdirSync(dir, {recursive:true});
  writeFileSync(OUT+'/current','en/'+name);
  stage = name;
  console.log('Starting', name);
}
function report(outcome) {
  const log = dir+'/android-prompts.log';
  const prompts = existsSync(log) ? readFileSync(log,'utf8').trim().split('\n') : [];
  writeFileSync(dir+'/outcome.json',JSON.stringify({stage,connected,prompts,...outcome}));
  console.log('Outcome',stage,outcome.status);
}
function frame(label) {
  const f = focus();
  if (!(site && f.includes('u0 com.android.chrome/')) && !f.includes(pkg+'/') && !/u0 (com\.(google\.)?android\.credentialmanager|com\.google\.android\.gms)\//.test(f)) return;
  const png = adb('exec-out','screencap','-p');
  if (png.length > 20000) writeFileSync(dir+'/'+Date.now()+'-'+label+'.png',png);
  console.log('Screen',label, f.slice(-130));
}
const server = await serve(async (req,res) => {
  const end = (text,status=200) => { res.writeHead(status,{'Content-Type':'text/plain; charset=utf-8'});res.end(text) };
  if(!active) return end('',404);
  if(req.method==='GET' && req.url==='/test/request') {
    ready = true;
    return end(JSON.stringify({title:active.title,button:'Request credentials',request:JSON.stringify(active.request)}));
  }
  if(req.method!=='POST' || result) return end('',409);
  let raw='';
  for await (const chunk of req) {raw+=chunk;if(raw.length>4e6) return end('',413);}
  if(req.url==='/test/error') {
    result={status:'requester-error',code:/^[A-Za-z]{2,100}$/.test(raw)?raw:'Error'};
    return end('Request ended · '+result.code);
  }
  if(req.url!=='/test/response') return end('',404);
  try {
    const verdict=await active.verify(raw);
    assert.ok(connected);
    result={status:verdict.verified?'verified':'refused',...verdict};
    return end(verdict.verified?'Presentation verified':'Request declined');
  } catch(e) {
    console.log('Verification failed',e.name, e.stack?.split('\n').find(l=>l.includes('verifier.mjs'))?.slice(-60));
    result={status:'verification-failed'};
    return end('Verification failed');
  }
});
let ws, seq=0;
async function attach() {
  ws?.close();
  await waitUntil('wallet WebView', async()=>{
    try {
      const pid=shell('pidof '+pkg);
      if(!/^\d+$/.test(pid))return;
      adb('forward','tcp:17242','localabstract:webview_devtools_remote_'+pid);
      const pages=await (await fetch('http://127.0.0.1:17242/json/list',{signal:AbortSignal.timeout(2500)})).json();
      const matching=pages.filter(x=>x.type==='page' && x.url.startsWith(wallet+'/'));
      const p=matching.find(x=>new URL(x.url).searchParams.has('request_id')) || matching.find(x=>{try{return JSON.parse(x.description).visible}catch{return false}}) || matching[0];
      if(p) console.log('Wallet WebViews',matching.length,'callback',new URL(p.url).searchParams.has('request_id'),'path',new URL(p.url).pathname);
      if(!p) return;
      const endpoint=new URL(p.webSocketDebuggerUrl);
      if(!['127.0.0.1','localhost'].includes(endpoint.hostname)||endpoint.port!=='17242')return;
      ws=new WebSocket(endpoint);
      await once(ws,'open',{signal:AbortSignal.timeout(3000)});
      return true;
    } catch {return false;}
  },42000);
}
async function evaluate(expression) {
  const id=++seq,signal=AbortSignal.timeout(16000);
  ws.send(JSON.stringify({id,method:'Runtime.evaluate',params:{expression,awaitPromise:true,returnByValue:true,userGesture:true}}));
  while (true) {
    const [msg]=await once(ws,'message',{signal});
    const reply=JSON.parse(msg.data);
    if(reply.id!==id)continue;
    if(reply.error || reply.result.exceptionDetails)throw Error('WebView interaction failed');
    return reply.result.result.value;
  }
}
const visibleButtons = '[...document.querySelectorAll("button")].filter(b=>b.getClientRects().length)';
async function press(label,screen) {
  const control = visibleButtons+'.find(b=>!b.disabled && b.innerText.trim()==='+JSON.stringify(label)+')';
  await waitUntil('wallet action '+screen,()=>evaluate('!!'+control));
  await wait(420);frame(screen);
  await evaluate(control+'.click()');
}
const provider=spawn('python3',['evidence/provider/loopback.py',process.argv[2]],{stdio:['pipe','pipe','inherit']});
const answers=createInterface({input:provider.stdout})[Symbol.asyncIterator]();
provider.stdin.on('error',()=>{});
async function providerStep(step,expected) {
  if(step)provider.stdin.write(step+'\n');
  const {value}=await answers.next();
  if(!value)throw Error('Provider stopped');
  const response=JSON.parse(value);
  console.log('Passkey provider',response.step,response.status);
  if(response.status!==expected)throw Error('Provider did not reach '+expected);
}
const main = () => shell('am start -a android.intent.action.VIEW -d '+wallet+'/signup -n '+pkg+'/org.siros.wwwallet.MainActivity');
async function open() {
  await wait(1800);
  for(let i=0;i<3;i++) {
    console.log('Launching wallet',main().slice(0,100));
    await wait(4200);
    if(on('Main'))break;
    console.log('Launch status',focus().slice(-110));
    if(!focus().includes('launcher'))break;
  }
  await attach();
  let slowStart=Date.now();
  await waitUntil('signup',async()=>{
    if(slowStart && Date.now()-slowStart>41000 && on('Main') && await evaluate('location.pathname==="/signup" && !document.querySelector("input[name=name]")')){
      slowStart=0;
      console.log("Retrying cold startup before any account exists");
      await evaluate('location.reload()');await wait(4000);await attach();return false;
    }
    if(await evaluate(visibleButtons+'.some(b=>b.innerText.trim()==='+JSON.stringify('Take Over')+')')){
      frame('unexpected-takeover');
      throw Error('Android displayed the browser handoff on signup');
    }
    return evaluate('!!document.querySelector("input[name=name]")');
  },90000);
  await wait(1100);
  const info=await evaluate(`({secure:isSecureContext,lang:document.documentElement.lang,
    wallet:typeof nativeWrapper?.getDcApiRequest==='function',auth:typeof window.sirosStrongAuthentication?.postMessage==='function'})`);
  console.log('WebView',info);
  assert.ok(info.secure && info.wallet);
}
async function provision(prepared) {
  await open();
  await evaluate(`{
    const input=document.querySelector('input[name=name]');
    Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(input,'Erika');
    input.dispatchEvent(new Event('input',{bubbles:true}));
  }`);
  for(let n=0;n<4;n++) {
    await providerStep('register','armed');
    await press(t.loginSignup.signUpWithPasskey,'signup');
    await providerStep(null,'returned');
    await wait(6000);
    if(await evaluate('!!document.querySelector("#continue-prf-loginsignup:enabled") || '+visibleButtons+'.some(b=>b.innerText.trim()==='+JSON.stringify(t.labelSecurityKeyPopup.skip)+')'))break;
    const cancel=visibleButtons+'.find(b=>!b.disabled && b.innerText.trim()==='+JSON.stringify(t.common.cancel)+')';
    if(on('Main') && await evaluate('!!'+cancel))await evaluate(cancel+'.click()');
    await wait(1800);
    if(!await evaluate('!!document.querySelector("input[name=name]")'))break;
    console.log('Retrying after unsuccessful Android registration');
  }
  await waitUntil('passkey creation',async()=>{
    if(await evaluate('!!document.querySelector("#continue-prf-loginsignup:enabled")')){
      await usePasskey('document.getElementById("continue-prf-loginsignup")','unlock-passkey');
    }
    return evaluate(visibleButtons+'.some(b=>b.innerText.trim()==='+JSON.stringify(t.labelSecurityKeyPopup.skip)+')');
  },35000);
  await waitUntil('fresh wallet',()=>evaluate('!!window.provisionExample'));
  const keys=await evaluate('window.provisionExample.generate(6)');
  const rows=await issue(keys,process.env.SUITE==='teen' || process.env.SUITE?.startsWith('site-teen-'));
  assert.equal(await evaluate('window.provisionExample.store('+JSON.stringify(rows)+')'),rows.length);
  await press(t.labelSecurityKeyPopup.skip,'passkey-created');
  await wait(2300);await attach();
  await press(t.welcomeModal.dismissButton,'welcome');
  await wait(2000);
  await attach();
  await waitUntil('wallet after signup',()=>evaluate('!window.provisionExample && location.pathname==="/" && document.body.innerText.trim().length>20'));
  await wait(2500);
  if(await evaluate('!!document.querySelector("#credential-view-select")')) {
    await evaluate('document.querySelector("#credential-view-select").click()');
    await wait(500);
    await evaluate('document.querySelector("#credential-view-option-list")?.click()');
    await wait(1500);
  }
  // Registry publication is asynchronous after the test account's first sync.
  await wait(14000);
  assert.ok(on('Main'));
  frame('issued');
  connected=true;
  report({status:'provisioned'});
}
async function scrollDisclosure(){
  const moved=await evaluate(`(() => {
    let count=0;
    const root=document.scrollingElement;
    if(root && root.scrollHeight>root.clientHeight+10) {
      root.scrollTo({top:root.scrollHeight,behavior:'instant'});
      if(root.scrollTop>0)count++;
    }
    for(const node of document.querySelectorAll('main,section,div')){
      if(node.clientHeight && node.scrollHeight>node.clientHeight+10 && /(auto|scroll)/.test(getComputedStyle(node).overflowY)){
        node.scrollTo({top:node.scrollHeight,behavior:'instant'});if(node.scrollTop>0)count++;
      }
    }
    return count;
  })()`);
  if(moved){await wait(700);frame('details');}
}
async function usePasskey(button,name) {
  frame(name);
  if(name==='disclosure')await scrollDisclosure();
  await providerStep('authenticate','armed');
  await evaluate(button+'.click()');
  await providerStep(null,'returned');
  await wait(850);
}
async function respond(scenario) {
  const strong = ['sca','payment','payment-multi','zkp-nym-payment'].includes(scenario);
  const known = 'document.querySelector("#login-cached-user-0-loginsignup:enabled,#continue-login-state:enabled")';
  const label=t.presentCredentialsFlow.overview.share;
  const consent=visibleButtons+'.find(b=>!b.disabled && b.innerText.trim()==='+JSON.stringify(label)+')';
  const confirm=visibleButtons+'.find(b=>!b.disabled && b.innerText.trim().startsWith("Confirm"))';
  for(let n=0;n<4&&!result;n++){
    const action = await waitUntil('wallet consent',async()=>{
      if(result)return 'result';
      return evaluate('('+known+')?"login":('+consent+')?"share":('+confirm+')?"confirm":false').catch(()=>false);
    });
    if(result || action==='result' || existsSync(dir+'/android-prompts.log'))break;
    if(action==='login'){
      await usePasskey(known,'unlock');
      await wait(1100);await attach();continue;
    }
    reviewed=true;
    if(!strong) {
      assert.equal(action,'share');
      if(scenario==='zkp-window'){
        const text=await evaluate('document.body.innerText');
        assert.ok(text.includes('1980-01-01') && text.includes('2000-12-31') && text.includes('Pseudonym'));
      }
      await usePasskey(consent,'disclosure');
    } else {
      assert.equal(action,'confirm');
      const body=await evaluate('document.body.innerText');
      if(scenario==='sca') assert.ok(body.includes('Update postal address'));
      else assert.ok(body.includes('Example Merchant B.V.') && body.includes('129.95'));
      if(scenario==='payment-multi')assert.ok(body.includes('Erika'));
      frame('transaction');await scrollDisclosure();
      await evaluate(confirm+'.click()');
    }
    break;
  }
  if(scenario.endsWith('-refused')){
    const send=visibleButtons+'.find(b=>!b.disabled && b.innerText.trim()==='+JSON.stringify(t.presentCredentialsFlow.error.sendError)+')';
    await waitUntil('decline',async()=>result||await evaluate('!!'+send).catch(()=>false),60000);
    if(!result){frame('permission');await evaluate(send+'.click()');}
  }
  if(scenario.startsWith('zkp-') && !result && reviewed) {
    await wait(1800);
    if(!result && on('Main'))frame('processing');
  }
  await waitUntil('signed response',()=>result,scenario.startsWith('zkp-') ? 290000 : 90000);
}
async function present(scenario,title,retry=false) {
  start(scenario+(retry?'-retry':''));
  active=site?null:{...await createRequest(scenario,origin),title};
  ready=false;result=null;picked=false;reviewed=false;
  assert.ok(connected && on('Main'));
  await waitUntil('the credential list',()=>evaluate('!!document.querySelector("[id^=credential-grid-],[id^=credential-slide-]")'));
  frame('ready');
  let page,tab,watch;
  if(site){
    page=await site.open(scenario,title);
    for(let i=0;i<3 && !chrome();++i){
      if(i){
        shell('input keyevent KEYCODE_HOME');
        await wait(1400);
      }
      console.log('Opening Chrome',shell('am start -W -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -p com.android.chrome').slice(0,360));
      await wait(2200);
      console.log("Before request",focus().slice(0,130));
      if(chrome())await wait(6000);
    }
    await waitUntil('Chrome',chrome,12000);
    assert.ok(chrome(),'Chrome stopped before opening the website');
    await navigateVerifier(page.url);
    await waitUntil('secure verifier',()=>page.ready && chrome(),40000);
    await wait(1200);
    frame('request');
    assert.ok(page.digital);
    tab=await chromeClick(page.url);
    watch=setInterval(()=>{if(page.result) {result=page.result;clearInterval(watch);}},100);watch.unref();
  } else {
  shell('am start -f 0x10008000 -n '+pkg+'/org.siros.wwwallet.RequestActivity');
  await waitUntil('the test requester',()=>ready && on('Request'));
  await wait(2350);
  frame('request');
  const [w,h]=shell('wm size').match(/(\d+)x(\d+)/).slice(1).map(Number);
  assert.equal(w,1080);assert.equal(h,2400);
  shell('input tap 540 1200');
  }
  const picker=()=>/u0 (com\.(google\.)?android\.credentialmanager|com\.google\.android\.gms)\//.test(focus());
  if(site){
    await wait(2500);
    if(!result && chrome()) {
      frame('browser');
      execFileSync('python3',['evidence/chrome-test/chrome.py','confirm'],{timeout:20000});
    }
  }
  await waitUntil('Android picker',()=>result||picker(),40000);
  if(!result) {
    await wait(4700);
    if(!result) {
      assert.ok(picker());frame('picker');picked=true;
      assert.ok(picker());shell('input tap 860 2220');
      await waitUntil('wallet callback',()=>result||on('Main')||focus().includes('BiometricPrompt')||existsSync(dir+'/android-prompts.log'));
    }
  }
  // A direct biometric can start after MainActivity resumes. Leave the WebView
  // alone until Android has either prompted or left the user a review to act on.
  const prompted=()=>existsSync(dir+'/android-prompts.log')||focus().includes('BiometricPrompt');
  for(let n=0;n<24 && !result && !prompted();n++)await wait(450);
  if(!result && prompted()) {
    console.log('Direct system prompt after the picker');
    await wait(4600);
    if(!result && on('Main') && scenario.startsWith('zkp-'))frame('processing');
    if(scenario.endsWith('-refused'))await wait(9500);
    else await waitUntil('the website response',()=>result,scenario.startsWith('zkp-') ? 290000 : 90000);
  }
  if(!result) {
    await attach();
    await waitUntil('loaded wallet',async()=>{
      if(result)return true;
      try {return await evaluate('!!document.body && document.readyState!=="loading" && document.body.innerText.trim().length>15');}
      catch{await wait(800);await attach();return false;}
    },53000);
    await wait(900);
    const state=await evaluate(`({page:location.pathname,lang:document.documentElement.lang,
       request:!!new URL(location.href).searchParams.get('request_id'),
       visible:document.visibilityState,auth:!!window.sirosStrongAuthentication,buttons:${visibleButtons}.length})`);
    console.log('Wallet after selection',state);
    assert.equal(state.visible,'visible');
    if(await evaluate(visibleButtons+'.some(b=>b.innerText.trim()==='+JSON.stringify('Take Over')+')')){
      frame('unexpected-takeover');
      throw Error('Android displayed the browser handoff after selection');
    }
    console.log('Wallet activities',shell('dumpsys activity activities | grep -E "Hist +#.*org.siros.wwwallet.MainActivity" | wc -l'));
    frame('wallet');
    await respond(scenario);
  }
  await wait(900);
  if(site){
    clearInterval(watch);
    console.log('Credential request ended',result.status,result.code||'');
    await waitUntil('original visible Chrome verifier',()=>page.shown && chrome(),24000);
    await wait(1000);
    assert.ok(connected && page.result && chrome());
    console.log("Server verdict",result.status, result.code||'');
    let documentState=await chromeCheck(tab);
    assert.equal(documentState.status,result.status);
    frame('result');
    if(!documentState.domFocus){
      await wait(6500);
      documentState=await chromeCheck(tab);
      assert.equal(documentState.status,result.status);
    }
    const resumed=shell('dumpsys activity activities | grep -iE "resumedActivity|Resumed:|state=RESUMED|mFocusedApp" | head -8 || true');
    console.log("Chrome resumed",resumed.includes("com.android.chrome/"),"focused",chrome());
    assert.ok(chrome() && resumed.includes("com.android.chrome/"),'Chrome not resumed');
    const walletClosed=!shell('dumpsys activity activities | grep -E "Hist +#.*org.siros.wwwallet.MainActivity" || true');
    assert.ok(walletClosed,'Wallet still open after return');
    result={...result,reviewed,domFocus:documentState.domFocus,walletClosed,website:new URL(page.url).origin,originalDocument:true,foreground:true};
    console.log('Original Chrome document visible in foreground',result.status,result.code||'');
  }
  if(!site)frame('result');
  report(result);
  if(site && (result.verified || result.status==='refused') && !['payment','payment-multi','sca','zkp-nym-payment'].includes(scenario)){
    assert.equal(reviewed,scenario==='zkp-window','Check the disclosure shown by Credential Manager');
    const events=readFileSync(dir+'/android-prompts.log','utf8').trim().split('\n');
    for(const event of events) assert.match(event,/biometric prompt observed/);
    if(scenario==='zkp-window'){
      // In a reviewed flow the test passkey provider needs two independent
      // Keystore operations for a single assertion. Neither is a PIN.
      assert.equal(events.length,2);
      const phases=shell('logcat -d -v raw -s LoopbackPasskey:I').split('\n');
      const operations=phases.slice(phases.lastIndexOf('get_begin'))
        .filter(x=>/^(get_begin|get_complete|prf_requested|prf_complete|biometric_prompt|biometric_complete)$/.test(x));
      assert.deepEqual(operations,['get_begin','prf_requested','biometric_prompt','biometric_complete',
        'prf_complete','biometric_prompt','biometric_complete','get_complete']);
      report({...result,operations});
    }else assert.equal(events.length,1);
  }
  return !!result.verified || result.error==='access_denied' && scenario.endsWith('-refused');
}
try {
  start('setup');
  assert.ok(!process.env.DIAGNOSTIC);
  await providerStep('prepare','ready');
  await provision(true);
  assert.ok(connected);
  const scenarios = {single:'Identity check',payment:'Payment',multi:'Identity and bank account',
    'payment-multi':'Payment and identity',sca:'Address change','age-claim':'Age check',
    'zkp-nym':'Pseudonym','zkp-age':'Prove 18 or over','zkp-both':'Pseudonym and 18 or over',
    'zkp-both-id':'Pseudonym, age 18+ and given name',
    'zkp-window':'Pseudonym and birthdate interval',
    'zkp-mixed-mdoc':'Pseudonym, signed age and given name',
    'zkp-age-id':'Age and identity','zkp-nym-id':'Pseudonym and identity',
    'zkp-nym-bank':'Pseudonym and account','zkp-nym-payment':'Pseudonym and payment',
    'zkp-age-control':'Prove age 13–17','zkp-both-control':'Pseudonym and age 13–17',
    'zkp-age-refused':'Prove 18 or over','zkp-both-refused':'Pseudonym and 18 or over'};
  const names={
    'site-labels':['zkp-both-id'], 'site-window':['zkp-window'], 'site-formats':['zkp-mixed-mdoc'],
    'site-payments':['zkp-nym-payment','payment','payment-multi'],
    'site-other':['zkp-age-id','zkp-nym-bank'],
    'site-teen-all':['zkp-age-refused','zkp-both-refused','zkp-age-control','zkp-both-control'],
    'site-bank':['payment','sca','payment-multi'], 'site-ages':['zkp-age','zkp-age-id'],
    'site-nyms':['zkp-nym','zkp-nym-id','zkp-both'], 'site-account':['zkp-nym-bank','zkp-nym-payment'],
    'site-teen-controls':['zkp-age-control','zkp-both-control'], 'site-teen-no':['zkp-age-refused','zkp-both-refused'],
    'site-teen-age':['zkp-age-control'],'site-teen-both':['zkp-both-control'],
    'site-teen-age-refused':['zkp-age-refused'],'site-teen-both-refused':['zkp-both-refused'],
    'site-nym-bank':['zkp-nym-bank'],'site-mdoc':['age-claim'],'site-both':['zkp-both'],'site-age-id':['zkp-age-id'],'site-nym-payment':['zkp-nym-payment'],
    'site-age':['zkp-age'],'site-nym':['zkp-nym'],'site-payment-multi':['payment-multi'], 'site-nym-id':['zkp-nym-id'],
    'site-cards':['single','multi','age-claim'], 'site-proofs':['zkp-nym','zkp-age','zkp-both','zkp-nym-id'],
    site:['single'], 'site-payment':['payment'], 'site-multi':['multi'], 'site-sca':['sca'],
    base:['multi','sca','age-claim','payment-multi'],
    proof:['zkp-age','zkp-nym','zkp-both','zkp-age-id','zkp-nym-id','zkp-nym-bank','zkp-nym-payment'],
    teen:['zkp-age-control','zkp-both-control','zkp-age-refused','zkp-both-refused']
  }[process.env.SUITE]||['multi','sca','age-claim'];
  async function returnHome(){
    active=null;await wait(1700);
    if(!on('Main')) {
      if(!site)shell('input keyevent KEYCODE_BACK');
      await wait(1800);
    }
    if(!on('Main'))shell('am start -n '+pkg+'/org.siros.wwwallet.MainActivity');
    await waitUntil('the signed-in wallet',()=>on('Main'));
    await wait(3000);await attach();
    await waitUntil('the populated wallet',()=>evaluate('document.body?.innerText.includes("Credentials") && !document.querySelector("input[name=name]")'));
  }
  for(const name of names) {
    let ok=await present(name,scenarios[name]);
    if(!ok && !picked && result?.code==='GetCredentialCancellationException' && !existsSync(dir+'/android-prompts.log')){
      await returnHome();await wait(2400);
      ok=await present(name,scenarios[name],true);
    }
    if(!ok)process.exitCode=1;
    if(name!==names.at(-1))await returnHome();
  }
} catch(e) {
  console.log('Stopped',stage,e.name,e.message.slice(0,100),focus().slice(-110));
  if(!existsSync(dir+'/outcome.json')) {frame('stop');report({status:'incomplete'});}
  process.exitCode=1;
} finally {
  ws?.close();provider.stdin.end('quit\n');provider.kill();await server.close();await site?.close();
}
