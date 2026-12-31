// Invoked by ChromeLearning only after the isolated Spring context has bound its port.
import { createRequire } from 'node:module';
import { createServer } from 'node:http';
import { once } from 'node:events';
import { createInterface } from 'node:readline';
const { chromium, expect } = createRequire(new URL('../chrome-plugin/package.json', import.meta.url))('@playwright/test');
const [, , dir, mode] = process.argv;
expect(['42','43','queue']).toContain(mode);
const origin = 'http://127.0.0.1:28765';
const id = 'gncenmibgbfjkolajppdkpehhomdlcna';
const contexts = new Set();
async function reader(subject) {
  const ctx = await chromium.launchPersistentContext('', {
  channel: 'chromium', headless: true, args: [`--disable-extensions-except=${dir}`, `--load-extension=${dir}`,
    '--no-proxy-server', '--disable-background-networking', '--host-resolver-rules=MAP * ~NOTFOUND, EXCLUDE 127.0.0.1'],
  });
  contexts.add(ctx);
  ctx.setDefaultTimeout(8000);
  const sw = ctx.serviceWorkers()[0] ?? await ctx.waitForEvent('serviceworker');
  const manifest = await sw.evaluate(() => chrome.runtime.getManifest());
  expect(new URL(sw.url()).hostname).toBe(id);
  const extension = `chrome-extension://${id}/`;
  const optionsURL = extension + manifest.options_ui.page;
  const article = await ctx.newPage();
  await article.goto(`http://127.0.0.1:${site.address().port}/`);
  // Playwright pages omit action popups. A tab at the same URL would have sender.tab
  // and correctly fail the SW page-control guard. Click the native target via CDP.
  async function popup() {
    await article.bringToFront();
    await sw.evaluate(() => chrome.action.openPopup());
    const url = extension + manifest.action.default_popup;
    const cdp = await ctx.newCDPSession(article);
    const {targetId} = (await cdp.send('Target.getTargets')).targetInfos.find(t=>t.url===url);
    const {sessionId} = await cdp.send('Target.attachToTarget',{targetId});
    let seq=0;
    async function send(method,params) {
      const id=++seq;
      const reply = new Promise(resolve => {
        const receive = event => {
          const data=JSON.parse(event.message);
          if (data.id!==id) return;
          cdp.off('Target.receivedMessageFromTarget',receive);
          resolve(data.result);
        };
        cdp.on('Target.receivedMessageFromTarget',receive);
      });
      await cdp.send('Target.sendMessageToTarget',{sessionId,message:JSON.stringify({method,params,id})});
      return Promise.race([reply, new Promise((_, reject) =>
        setTimeout(() => reject(Error(`Popup timeout: ${method}`)), 5000).unref())]);
    }
    return {
      async text() { return (await send('Runtime.evaluate',{expression:'document.body.innerText'})).result.value; },
      async click(label) {
        await expect.poll(this.text).toContain(label);
        const expression=`[...document.querySelectorAll('button')].find(b=>b.innerText===${JSON.stringify(label)}).getBoundingClientRect().toJSON()`;
        const rect=(await send('Runtime.evaluate',{expression,returnByValue:true})).result.value;
        for(const type of ['mousePressed','mouseReleased']) await send('Input.dispatchMouseEvent',{type,x:rect.x+rect.width/2,y:rect.y+rect.height/2,button:'left',clickCount:1});
      },
      async close() { await cdp.send('Target.closeTarget',{targetId}).catch(()=>{}); await cdp.detach(); },
    };
  }
  // Only substitute the native identity window handoff. Never manufacture code/state or touch fetch/storage.
  await sw.evaluate(() => {
    chrome.identity.launchWebAuthFlow = ({url}) => new Promise(resolve => {
      globalThis.finishLogin = resolve;
      void chrome.tabs.create({url});
    });
  });
  const active = () => sw.evaluate(async () => {
    const [tab] = await chrome.tabs.query({active:true,lastFocusedWindow:true});
    return [tab.id,tab.windowId];
  });
  const original = await active();
  const articleURL = article.url();
  const documentHandle = await article.evaluateHandle(() => document);
  const requests = [];
  ctx.on('request',r => {
    const u = new URL(r.url());
    if (u.origin===origin && (u.pathname==='/oauth2/token' || u.pathname.startsWith('/api/'))) requests.push(u.pathname);
  });
  async function authorize(cancel) {
    const pages = ctx.pages().map(p=>p.url());
    const login = await popup();
    await expect.poll(login.text).toContain('授权后回到原网页');
    const before = await sw.evaluate(async () => (await chrome.storage.session.get('learningGeneration')).learningGeneration);
    const pending = ctx.waitForEvent('page');
    await login.click('登录免费使用');
    const auth = await pending;
    await login.close();
    // Retry retains only the Spring browser session, not a device grant.
    if (cancel) {
      await auth.waitForURL(origin+'/login/page**');
      await auth.getByText('使用 GitHub 登录').click();
    }
    await expect(auth.getByText(`GitHub 数字 ID：${subject}`)).toBeVisible();
    const callback = `https://${id}.chromiumapp.org/oauth/callback`;
    const redirect = auth.waitForResponse(r => r.url()===origin+'/oauth2/authorize' && r.request().method()==='POST');
    await auth.getByText(cancel?'取消':'同意平台处理并授权此设备',{exact:true}).click({noWaitAfter:true});
    const location = (await redirect).headers().location;
    expect(location?.startsWith(callback+'?')).toBe(true);
    await auth.close();
    await sw.evaluate(url => globalThis.finishLogin(url),location);
    // A ready generation already exists at SW startup. Successful login must commit a new one.
    await expect.poll(() => sw.evaluate(async ({before,cancel}) => {
      const {learningGeneration:g,learningReady:r} = await chrome.storage.session.get(['learningGeneration','learningReady']);
      return !!g && g===r && (cancel || g!==before);
    },{before,cancel})).toBe(true);
    // Before opening any UI (popup() brings the article to front), verify the same live document.
    expect(await active()).toEqual(original);
    expect(ctx.pages().map(p=>p.url())).toEqual(pages);
    expect(article.url()).toBe(articleURL);
    expect(await article.evaluate(d=>d===document && !document.hidden,documentHandle)).toBe(true);
    await expect(article.locator('.component')).toHaveCount(0);
    expect(requests).toEqual(cancel ? [] : ['/oauth2/token','/api/v1/me','/api/v1/quota']);
    const result = await popup();
    await expect.poll(result.text).toMatch(cancel ? /登录免费使用/ : mode==='queue' ? /已登录.*今日剩余/ : subject==='42' ? /已登录.*官方服务尚未开通/ : /已登录.*此账号尚未开通/);
    await result.close();
  }
  await authorize(true);
  expect(requests).toEqual([]);
  console.log('M0 cancelled; original tab, zero token/API calls');
  await authorize(false);
  console.log('M0 authorized; original tab, no automatic learning');
  return {ctx, article, popup, requests, optionsURL};
}

async function originalM0(subject) {
  const {ctx, article, popup, requests, optionsURL} = await reader(subject);
  const account = await ctx.newPage();
  await account.goto(optionsURL);
  await expect(account.locator('#official-login')).not.toBeVisible();
  await expect(account.getByText(subject==='42' ? /已登录.*官方服务尚未开通/ : /已登录.*此账号尚未开通/)).toBeVisible();
  expect(requests.slice(0,3)).toEqual(['/oauth2/token','/api/v1/me','/api/v1/quota']);
  console.log('M0 login + consent + trusted options',subject);
  const paused = async () => {
    const p = await popup();
    await expect.poll(p.text).toMatch(/已登录.*已暂停/);
    expect(await p.text()).toContain('查看缓存');
    await p.close();
  };
  if (subject==='43') {
    const restricted = await popup();
    await expect.poll(restricted.text).toMatch(/已登录.*此账号尚未开通/);
    await restricted.click('查看缓存');
    await expect.poll(restricted.text).toMatch(/缓存命中|恢复网页原文|未命中/);
    await expect(article.locator('.component')).toHaveCount(0);
    await restricted.close();
    console.log('M0 stop');
    process.stdin.resume();
    await once(process.stdin,'end');
    const offline = await popup();
    await expect.poll(offline.text).toContain('暂时无法连接官方服务');
    expect(await offline.text()).not.toMatch(/重新授权|登录免费使用/);
    await offline.close();
    console.log('M0 offline without forced login');
  } else {
    const panel = await ctx.newPage();
    const click = name => panel.getByRole('button',{name,exact:true}).click();
    const nav = panel.getByRole('navigation',{name:'管理导航'});
    const link = name => nav.getByRole('link',{name,exact:true}).click();
    const show = text => panel.getByText(text,{exact:true}).waitFor();
    const service = panel.getByRole('region',{name:'服务管理'});
    const resume = service.getByRole('button',{name:'恢复服务',exact:true});
    async function expectTrial() {
      await expect(service.getByText('运行中',{exact:true})).toBeVisible();
      await expect(service.getByRole('radio',{name:'仅自己使用'})).toBeChecked();
    }
    await panel.goto(origin+'/manage/');
    await expect(service.getByText('未设置',{exact:true})).toBeVisible();
    await link('模型管理');
    // Preserve the recipient of the device grant issued before configuration.
    for (const [label,value] of Object.entries({'显示名称':'Fixture','模型供应商':'deepseek','API 地址':'https://api.deepseek.com','模型名称':'deepseek-flash','输入单价':'2','缓存命中单价':'2','输出单价':'8'})) {
      await panel.getByLabel(label,{exact:true}).fill(value);
    }
    await expect(panel.getByLabel('推理模式')).toBeVisible();
    await panel.getByLabel('推理模式').selectOption('DEEPSEEK_OFF');
    await expect(panel.getByLabel('请求超时时间（秒）',{exact:true})).toHaveValue('45');
    await panel.getByLabel('最大并发请求数').fill('1');
    await panel.getByLabel('API Key').fill('sk-fixture-only-0123456789');
    await click('保存配置');
    await show('配置已保存，尚未验证。');
    await link('积分与预算');
    await panel.getByLabel('每位用户每日积分总额').fill('2000');
    await panel.getByLabel('每日追问积分上限').fill('500');
    await panel.getByLabel('每日费用上限（元）').fill('2');
    await click('保存设置');
    await show('已保存，适用于新请求。已用额度不重置。');
    await expect(service).toHaveCount(0);
    await link('数据概览');
    await expect(service.getByText('已暂停',{exact:true})).toBeVisible();
    await expect(service.getByRole('alert')).toContainText('确保均已启用并验证');
    await expect(resume).toBeDisabled();
    await link('模型管理');
    const model = panel.getByRole('row').filter({has:panel.getByRole('rowheader',{name:/^Fixture · v\d+$/})});
    await expect(model).toContainText('已保存，未验证');
    await expect(panel.getByLabel('API Key')).toHaveValue('');
    await model.getByRole('button',{name:'付费验证并启用',exact:true}).click();
    await expect(panel.locator('dialog')).toContainText('每人 2000 积分');
    await expect(panel.getByLabel('仅本人',{exact:true})).toBeChecked();
    const result=panel.waitForResponse(r=>r.url().endsWith('/profiles/activate'));
    await click('确认付费验证并启用');
    const activation=await result;
    if(!activation.ok()) throw Error(`Activation ${activation.status()}: ${(await activation.json()).error}`);
    await expect(panel.getByText(/正在提供服务.*deepseek-flash/)).toBeVisible();
    await show('开放范围：仅本人');
    await account.locator('#official-status').click();
    await expect(account.getByText(/今日剩余 1998/)).toBeVisible();
    expect(requests.filter(path=>path.startsWith('/api/v1/ai/'))).toEqual([]);
    const sample = ctx.waitForEvent('page');
    await account.locator(`a[href="${origin}/sample"]`).click();
    const example = await sample;
    await expect(example.locator('article')).toBeVisible();
    await example.close();
    await expect(article.locator('.component')).toHaveCount(0);
    await link('调用记录');
    // Each tbody groups a summary and its optional expanded detail row.
    const rows = panel.getByRole('table',{name:'调用记录'}).locator('tbody');
    const record = (client,task) => rows
      .filter({has:panel.getByText(client,{exact:true})})
      .filter({has:panel.locator('td[data-label="使用功能 / 模型"]',{hasText:task})});
    await expect(rows).toHaveCount(1);
    await expect(record('网页模型测试','句法分析').getByRole('button',{name:'查看详情'})).toHaveCount(1);
    console.log('M0 trial ready, no automatic dispatch');
    ctx.on('response', r => {const u=new URL(r.url()); if(u.pathname.startsWith('/api/')) console.log('M0',u.pathname,r.status());});
    async function learn(label='开始学习') {
      const p = await popup();
      await p.click(label);
      await expect(article.locator('.translation')).toHaveText(['那位年轻工程师','修好了','那台坏打印机','今天早上']);
      await p.close();
      await article.locator('.component').nth(1).click();
      await expect(article.locator('.detail')).toContainText('fixed 是过去式');
    }
    await learn();
    await article.locator('[data-syntax-chat-ask]').click();
    const chat = article.locator('[data-syntax-chat-panel]');
    await chat.locator('textarea').fill('为什么用 fixed');
    await chat.locator('textarea').press('Enter');
    await expect(chat.locator('.message.assistant')).toContainText('谓语 fixed');
    await article.reload();
    await learn();
    await panel.reload();
    await expect(rows).toHaveCount(4);
    for (const [client,task] of [['网页模型测试','句法分析'],['Chrome','句法分析'],['Chrome','成分详解'],['Chrome','追问对话']]) {
      const row = record(client,task);
      await expect(row.getByText('已结算',{exact:true})).toBeVisible();
      await expect(row.getByText('已扣 2 积分',{exact:true})).toBeVisible();
      await row.getByRole('button',{name:'查看详情'}).click();
      await expect(row.locator('article')).toContainText('500 / 100 / 0');
      await expect(row.locator('article').getByText('估算 ¥0.0018',{exact:true})).toBeVisible();
    }
    console.log('M0 trial, core, detail, chat + reload cache; 4 metered attempts');
    await link('数据概览');
    await expectTrial();
    await service.getByRole('button',{name:'暂停服务',exact:true}).click();
    await expect(service.getByRole('status')).toHaveText('已暂停服务。');
    await expect(service.getByText('已暂停',{exact:true})).toBeVisible();
    await article.reload();
    await paused();
    await learn('查看缓存');
    await expect(service.getByText('恢复服务后的开放范围：仅自己使用',{exact:true})).toBeVisible();
    await resume.click();
    const confirmation=panel.getByRole('dialog');
    await expect(confirmation).toContainText('仅自己使用');
    await confirmation.getByRole('button',{name:'确认恢复',exact:true}).click();
    await expectTrial();
    await account.locator('#official-status').click();
    await expect(account.getByText(/今日剩余 1992/)).toBeVisible();
    console.log('M0 pause, cache and restore');
  }
  expect(requests.filter(path=>path.startsWith('/api/v1/ai/'))).toEqual(subject==='42' ?
    ['/api/v1/ai/core','/api/v1/ai/detail','/api/v1/ai/chat'] : []);
}

// Separate opt-in child: node deploy/m0.mjs <isolated extension dir> queue
// Parent replies OK <step> only after observing the corresponding fixture state.
async function queueM0() {
  const lines = createInterface({input:process.stdin});
  const replies = lines[Symbol.asyncIterator]();
  async function barrier(step) {
    console.log(`M0Q ${step}`);
    const reply = await Promise.race([replies.next(), new Promise((_,reject) =>
      setTimeout(() => reject(Error(`Fixture timeout: ${step}`)), 15000).unref())]);
    if (reply.value !== `OK ${step}`) throw Error(`Fixture failed: ${step}`);
  }
  const core = '/api/v1/ai/core';
  const calls = user => user.requests.filter(path => path.startsWith('/api/v1/ai/'));
  const translations = user => user.article.locator('.translation');
  async function balance(user) {
    const before = user.requests.length;
    const p = await user.popup();
    await expect.poll(p.text).toMatch(/今日剩余 \d+ 积分/);
    expect(user.requests.slice(before)).toContain('/api/v1/quota');
    const points = Number((await p.text()).match(/今日剩余 (\d+) 积分/)[1]);
    await p.close();
    return points;
  }
  async function start(user, count) {
    const p = await user.popup();
    await p.click('开始学习');
    await expect.poll(() => calls(user)).toEqual(Array(count).fill(core));
    await expect.poll(p.text).toContain('解析中… 0/1');
    return p;
  }
  try {
    // Sequential identity handoffs, concurrent model demand. Same sentence, separate profiles.
    await barrier('LOGIN_42');
    const a = await reader('42');
    await barrier('LOGIN_43');
    const b = await reader('43');
    const initialA = await balance(a);
    const initialB = await balance(b);
    expect(calls(a)).toEqual([]);
    expect(calls(b)).toEqual([]);
    await barrier('ARM'); // hold the next fake upstream response, capacity one
    const first = await start(a, 1);
    await barrier('HELD_42');
    const stopped = await start(b, 1);
    await barrier('WAITING_43');
    await stopped.click('恢复网页原文');
    await expect.poll(stopped.text).toContain('开始学习');
    await stopped.close();
    await barrier('CANCELLED_43'); // waiter removed, 42 still owns the only slot
    await expect(b.article.locator('.component')).toHaveCount(0);
    expect(await balance(b)).toBe(initialB);
    const second = await start(b, 2);
    await barrier('REQUEUED_43');
    for (const user of [a,b]) await expect(translations(user)).toHaveCount(0);
    await barrier('RELEASE');
    for (const [user,p] of [[a,first],[b,second]]) {
      await expect(translations(user)).toHaveText(['那位年轻工程师','修好了','那台坏打印机','今天早上']);
      await expect.poll(p.text).toContain('恢复网页原文');
      await expect.poll(p.text).not.toContain('点击暂停');
      await p.close();
    }
    await barrier('SETTLED'); // drained; two upstream calls, one charged attempt per account
    expect(await balance(a)).toBe(initialA - 2);
    expect(await balance(b)).toBe(initialB - 2);
    expect(calls(a)).toEqual([core]);
    expect(calls(b)).toEqual([core,core]); // stopped request + one explicit restart, no retry
    console.log('M0 queue: both completed; stopped waiter free; one charge each');
  } finally {
    lines.close();
    process.stdin.pause();
  }
}

const site = createServer((_, res) => {
  res.setHeader('Content-Type', 'text/html');
  res.end('<article><p>The young engineer fixed the broken printer this morning.</p></article>');
});
try {
  site.listen(0, '127.0.0.1');
  await once(site, 'listening');
  if (mode==='queue') await queueM0();
  else await originalM0(mode);
} finally {
  site.close();
  await Promise.all([...contexts].map(ctx => ctx.close()));
}
