import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
const api = 'http://127.0.0.1:18410';
const { requests } = JSON.parse(readFileSync(process.env.PICKER_JSON));
async function vc(path, body) {
  const r = await fetch(api + path, body && {method:'POST', body,
    headers: body instanceof URLSearchParams ? {} : {'content-type':'application/json'}});
  if (!r.ok) {
    const message = (await r.text()).toLowerCase();
    const reason = ['state: missing or empty', 'invalid_transaction_data', 'audience', 'issuer', 'not trusted',
      'invalid_request', 'dc api session mismatch', 'proof', 'expired', 'credential type'].filter(x=>message.includes(x));
    const log=readFileSync(process.env.RUNNER_TEMP+'/siros-vc/log','utf8').toLowerCase();
    const categories=['device auth binding failed','mdoc verification failed','signature verification failed',
      'not trusted','invalid signature','certificate','failed to unmarshal','invalid device response',
      'no valid','doc type','scope mismatch','missing or empty','unexpected format','unsupported format'];
    console.log('SIROS VC error categories', reason, categories.filter(x=>log.includes(x)));
    throw Error('VC ' + path.split('?')[0] + ' HTTP ' + r.status);
  }
  return r;
}

export async function createRequest(scenario, origin) {
  const combination = {
    'zkp-both-id': ['zkp-both','single'],
    'zkp-window': ['zkp-both'],
    'zkp-mixed-mdoc': ['zkp-nym','age-claim','single'],
  }[scenario];
  const dcql_query = structuredClone(combination
    ? {credentials:combination.flatMap(id=>requests[id].dcql_query.credentials)}
    : requests[scenario.replace(/-refused$/, '')].dcql_query);
  if(scenario==='zkp-window') {
    dcql_query.credentials[0]._req.find(item=>item.fn_id==='age_check').params={ge:'1980-01-01',le:'2000-12-31'};
  }
  const queries = dcql_query.credentials;
  for (const q of queries) if (q.id === 'account') q.meta.vct_values=['https://issuer.bank.example/credentials/account/1.0'];
  const payment = scenario.includes('payment') ? {credential_id:'sca', currency:'EUR', amount:'129.95',
    payee_name:'Example Merchant B.V.', payee_id:'NL-KVK-12345678'} : undefined;
  const login_risk = scenario==='sca' ? {credential_id:'sca',service:'Example Bank Online Banking',action:'Update postal address'} : undefined;
  const start = await (await vc('/ui/interaction', JSON.stringify({dcql_query, payment, login_risk}))).json();
  const link = new URL(start.dc_api_authorization_request);
  const address = new URL(link.searchParams.get('request_uri'));
  assert.equal(address.origin, origin);
  assert.equal(address.pathname, '/verification/request-object');
  const jar = await (await vc(address.pathname + address.search)).text();
  const payload = JSON.parse(Buffer.from(jar.split('.')[1],'base64url'));
  assert.equal(payload.response_mode, 'dc_api.jwt');
  assert.equal(payload.client_id, 'x509_san_dns:localhost');
  assert.deepEqual(payload.expected_origins,[origin]);
  assert.deepEqual(payload.dcql_query, dcql_query);
  assert.equal(payload.transaction_data?.length ?? 0, payment || login_risk ? 1 : 0);
  if (login_risk) {
    const tx=JSON.parse(Buffer.from(payload.transaction_data[0],'base64url'));
    assert.equal(tx.type,'urn:eudi:sca:login_risk_transaction:1');
    assert.deepEqual(tx.credential_ids,['sca']);
    assert.ok(tx.payload.transaction_id);
    assert.equal(tx.payload.action,login_risk.action);
    assert.equal(tx.payload.service,login_risk.service);
  }
  const protocol = 'openid4vp-v1-signed';
  const request = {requests:[{protocol, data:{request:jar}}]};
  async function verify({protocol:returned, data}) {
    assert.equal(returned, protocol);
    if (data.error) {
      assert.ok(scenario.endsWith('-refused'));
      assert.equal(data.error,'access_denied');
      assert.ok(!data.response && !data.vp_token);
      const completion=await (await vc('/ui/completion?session_id='+encodeURIComponent(start.session_id))).json();
      assert.equal(completion.status,'pending');
      assert.ok(!completion.response_code);
      return {scenario, error:data.error, verifier:'siros-vc', completion:'pending', credentialsShared:false};
    }
    assert.ok(typeof data.response==='string' && data.response.split('.').length===5);
    const reply = await (await vc('/verification/direct_post', new URLSearchParams({response:data.response,dc_api:'true'}))).json();
    const completion = await (await vc('/ui/completion?session_id='+encodeURIComponent(start.session_id))).json();
    if (scenario.endsWith('-refused')) {
      assert.equal(completion.status,'declined');
      return {scenario, error:'access_denied', verifier:'siros-vc'};
    }
    const redirect = new URL(reply.redirect_uri);
    assert.equal(redirect.origin,origin);
    assert.equal(redirect.pathname,'/verification/callback');
    const code = redirect.searchParams.get('response_code');
    assert.ok(code && completion.response_code===code);
    const {credential_data: rows} = await (await vc('/ui/result?response_code='+encodeURIComponent(code))).json();
    assert.deepEqual(rows.map(r=>r.scope).sort(),queries.map(q=>q.id).sort());
    const fields=[];
    let hasPseudonym, proof;
    for (const q of queries) {
      const row = rows.find(r=>r.scope===q.id);
      const claims=Object.fromEntries(row.claims.map(c=>[c.claim_name,c.value]));
      if (q.format==='zkp_req') {
        if(combination){
          assert.equal(claims.proof_system,'longfellow-libzk-v2-compact-experimental');
          assert.equal(claims.circuit_id,'urn:circuits:sha256:b2cf49f1575fdee4abb06eb03434cd88cb8651f6ad867aaa6a1f815e5b0b9189');
          const age=q._req.some(f=>f.fn_id==='age_check');
          assert.deepEqual(Object.keys(claims).sort(),[...(age?['age_check']:[]),'circuit_id','nym','proof_system','proof_time']);
          proof={age,pseudonym:true,circuit:claims.circuit_id};
        }
        assert.match(claims.proof_system,/^longfellow-libzk-v2-/);
        hasPseudonym=q._req.some(f=>f.fn_id==='pseudonym');
        assert.equal(!!claims.nym,hasPseudonym);
        assert.equal(claims.age_check===true,q._req.some(f=>f.fn_id==='age_check'));
      } else {
        for(const c of q.claims){
          const field=c.path.at(-1), expected={given_name:'Erika',iban:'NL91ABNA0417164300',user_id:'erika-01',age_over_18:true}[field];
          assert.notEqual(expected,undefined);
          const name=q.format==='mso_mdoc' ? c.path.join('.') : field;
          assert.equal(claims[name],expected);
          fields.push(field);
        }
      }
    }
    return {verified:true,scenario,verifier:'siros-vc',fields,hasPseudonym,proof,paymentAccepted:!!payment,actionAccepted:!!login_risk};
  }
  return {request,verify};
}
