// Real HTTP only. Never follow a callback or print secrets on failure.
import { randomUUID, createHash } from 'node:crypto';
import { readFileSync } from 'node:fs';
const base = 'http://127.0.0.1:18765';
const gold = JSON.parse(readFileSync(new URL('../shared-fixtures/core-gold-annotations.json', import.meta.url))).sentences[0];
function check(ok, step) { if (!ok) throw Error(step); }
async function run(client, redirect_uri) {
  let cookie = '';
  async function call(path, status, form, headers = {}, body) {
    const url = new URL(path, base);
    check(url.origin === base, 'non-local redirect');
    if (form) body = new URLSearchParams(form);
    const r = await fetch(url, {redirect:'manual', method:body?'POST':'GET',body,headers:{cookie,...headers}});
    check(r.status === status, `${body?'POST':'GET'} ${url.pathname}: ${r.status}, expected ${status}`);
    if (r.headers.has('set-cookie')) {
      const value = r.headers.get('set-cookie');
      check(value.startsWith('syntax-demo=') && /HttpOnly/i.test(value) && !/;\s*Secure/i.test(value),'local cookie');
      cookie = value.split(';')[0];
    }
    return status === 302 ? r.headers.get('location') : r.text();
  }
  function fields(html, action) {
    const form = html.split(`action="${action}"`)[1]?.split('</form>')[0];
    check(form?.includes('_csrf'), action);
    return [...form.matchAll(/name="([^"]+)" value="([^"]+)"/g)].map(m=>m.slice(1));
  }
  const verifier = randomUUID()+randomUUID(), state=randomUUID();
  const query = new URLSearchParams({client_id:client, redirect_uri, state, response_type:'code', scope:'learning quota.read', code_challenge_method:'S256',code_challenge:createHash('sha256').update(verifier).digest('base64url')});
  const login = await call(await call('/oauth2/authorize?'+query,302),200);
  const email = ['email',randomUUID()+'@example.test'];
  await call('/login/email/start',403,[email]);
  const page = await call(await call('/login/email/start',302,[...fields(login,'/login/email/start'),email]),200);
  const inbox = await (await fetch('http://127.0.0.1:18766/',{redirect:'error'})).text();
  const code = inbox.split(email[1])[1]?.match(/验证码：(\d{6})/)?.[1];
  check(code,'inbox');
  const resume = await call('/login/email/verify',302,[...fields(page,'/login/email/verify'),email,['code',code]]);
  const consent = await call(await call(resume,302),200);
  const approval = fields(consent,'/oauth2/authorize');
  // CsrfFilter.sendError dispatches to the stateless /error fallback.
  await call('/oauth2/authorize',401,approval.filter(([k])=>k!=='_csrf'));
  const callback = new URL(await call('/oauth2/authorize',302,approval));
  check(callback.href.startsWith(redirect_uri+'?') && callback.searchParams.get('state')===state,'callback');
  cookie='';
  const token = JSON.parse(await call('/oauth2/token',200,{client_id:client,redirect_uri,grant_type:'authorization_code',code_verifier:verifier,code:callback.searchParams.get('code')}));
  check(token.access_token && token.refresh_token,'token');
  const auth = {Authorization:'Bearer '+token.access_token};
  const quota = async()=>JSON.parse(await call('/api/v1/quota',200,null,auth)).remaining;
  const before=await quota();
  const sentence={sentenceId:'demo',text:gold.text,tokens:[...gold.text.matchAll(/\w+|\./g)].map(({0:text,index:start},id)=>({id,text,start,end:start+text.length,leadingWhitespace:id&&text!=='.'?' ':'',punctuation:text==='.'}))};
  async function ai(task,payload,templateVersion=21) {
    const headers = {...auth,'Content-Type':'application/json','Idempotency-Key':randomUUID()};
    if (task==='chat') headers.Accept='text/event-stream';
    const raw=await call('/api/v1/ai/'+task,200,null,headers,JSON.stringify({contract:1,templateVersion,payload}));
    if (task!=='chat') return JSON.parse(JSON.parse(raw).text);
    const events=raw.split('\n').filter(line=>line.startsWith('data: ')).map(line=>JSON.parse(line.slice(6)));
    check(events.at(-1)?.type==='done','stream');
    return events.filter(e=>e.type==='delta').map(e=>e.data.content).join('');
  }
  const [answer]=(await ai('core',{sentences:[sentence]})).sentences;
  check(answer.sentenceId==='demo' && answer.components.length===gold.components.length && gold.components.every((x,i)=>Object.entries(x).every(([k,v])=>answer.components[i][k]===v) && /\p{Script=Han}/u.test(answer.components[i].translation)),'gold');
  const core={...answer,schemaVersion:3,modelProfileId:'official'};
  const focuses=core.components.map(({startToken,endToken})=>({startToken,endToken}));
  check((await ai('detail',{sentence,core,focus:focuses[0]},10)).structures.length,'detail');
  if(client==='chrome') check((await ai('sentence-details',{sentence,core,focuses},10)).details.length===4,'batch');
  check((await ai('chat',{sentence,core,history:[],question:'主语是什么？'})).includes('主语'),'chat');
  check(await quota()<before,'charge');
  console.log(client,'login, consent, PKCE, quota, analysis OK');
}
try {
  check(/^[a-p]{32}$/.test(process.argv[2]),'id');
  await run('chrome',`https://${process.argv[2]}.chromiumapp.org/oauth/callback`);
  await run('idea','http://127.0.0.1:49152/oauth/callback');
} catch(e) { console.error(e.constructor===Error ? e.message : 'HTTP or response failure'); process.exitCode=1; }
