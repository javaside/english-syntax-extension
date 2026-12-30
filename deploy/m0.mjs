// Invoked by ChromeLearning only after the isolated Spring context has bound its port.
import { createRequire } from 'node:module';
import { createServer } from 'node:http';
import { once } from 'node:events';
const { chromium, expect } = createRequire(new URL('../chrome-plugin/package.json', import.meta.url))('@playwright/test');
const [, , dir, subject] = process.argv;
const origin = 'http://127.0.0.1:28765';
const id = 'gncenmibgbfjkolajppdkpehhomdlcna';
const ctx = await chromium.launchPersistentContext('', {
  channel: 'chromium', headless: true, args: [`--disable-extensions-except=${dir}`, `--load-extension=${dir}`,
    '--no-proxy-server', '--disable-background-networking', '--host-resolver-rules=MAP * ~NOTFOUND, EXCLUDE 127.0.0.1'],
});
const site = createServer((_, res) => {
  res.setHeader('Content-Type', 'text/html');
  res.end('<article><p>The young engineer fixed the broken printer this morning.</p></article>');
});
ctx.setDefaultTimeout(8000);
try {
  site.listen(0, '127.0.0.1');
  await once(site, 'listening');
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
    await auth.getByText(cancel?'取消':'允许',{exact:true}).click({noWaitAfter:true});
    const location = (await redirect).headers().location;
    expect(location?.startsWith(callback+'?')).toBe(true);
    await auth.close();
    await sw.evaluate(url => globalThis.finishLogin(url),location);
    await expect.poll(() => sw.evaluate(async () => {
      const {learningGeneration:g,learningReady:r} = await chrome.storage.session.get(['learningGeneration','learningReady']);
      return !!g && g===r;
    })).toBe(true);
    // Before opening any UI (popup() brings the article to front), verify the same live document.
    expect(await active()).toEqual(original);
    expect(ctx.pages().map(p=>p.url())).toEqual(pages);
    expect(article.url()).toBe(articleURL);
    expect(await article.evaluate(d=>d===document && !document.hidden,documentHandle)).toBe(true);
    await expect(article.locator('.component')).toHaveCount(0);
    expect(requests).toEqual(cancel ? [] : ['/oauth2/token','/api/v1/me','/api/v1/quota']);
    const result = await popup();
    await expect.poll(result.text).toMatch(cancel ? /登录免费使用/ : subject==='42' ? /已登录.*官方服务尚未开通/ : /已登录.*此账号尚未开通/);
    await result.close();
  }
  await authorize(true);
  expect(requests).toEqual([]);
  console.log('M0 cancelled; original tab, zero token/API calls');
  await authorize(false);
  console.log('M0 authorized; original tab, no automatic learning');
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
    const link = name => panel.getByRole('link',{name,exact:true}).click();
    const show = text => panel.getByText(text,{exact:true}).waitFor();
    async function enable() {
      await show('已暂停');
      panel.once('dialog',d=>d.accept());
      await click('仅本人试用');
      await panel.locator('h2 span').getByText('仅本人试用').waitFor();
    }
    await panel.goto(origin+'/manage/');
    await panel.getByLabel('一次性口令').fill('0123456789abcdef01234567');
    await click('验证并查看概览');
    await show('尚未设置模型');
    await link('模型管理');
    // Preserve the recipient of the device grant issued before configuration.
    for (const [label,value] of Object.entries({'配置名称':'Fixture','供应商':'deepseek','兼容 API 基址':'https://api.deepseek.com','模型名':'deepseek-flash','输入单价':'2','缓存命中单价':'2','输出单价':'8'})) {
      await panel.getByLabel(label,{exact:true}).fill(value);
    }
    await panel.getByLabel('思考策略').selectOption('DEEPSEEK_OFF');
    await panel.getByLabel('API Key').fill('sk-fixture-only-0123456789');
    await click('保存草稿');
    await show('草稿已保存，尚未验证。');
    await link('返回概览');
    await link('积分与预算');
    await panel.getByLabel('每人每日积分').fill('2000');
    await panel.getByLabel('其中追问上限').fill('500');
    await panel.getByLabel('全站每日预算（元）').fill('2');
    await click('保存预算与限流');
    await show('已保存，服务范围未变。');
    await show('已暂停');
    await expect(panel.getByRole('button',{name:'仅本人试用'})).toBeDisabled();
    await link('试解析');
    await click('检查配置');
    await show('配置检查通过，尚未连接上游。');
    await panel.getByLabel('英文原文').fill('The young engineer fixed the broken printer this morning.');
    panel.once('dialog',d=>d.accept());
    await click('付费试解析一次');
    await show('修好了');
    await link('前往仅本人试用');
    await panel.getByLabel('默认模型').selectOption('1');
    panel.once('dialog',d=>d.accept());
    await click('发布任务分配');
    await show('已发布，服务范围未变。');
    await enable();
    await account.locator('#official-status').click();
    await expect(account.getByText(/今日剩余 1998/)).toBeVisible();
    expect(requests.filter(path=>path.startsWith('/api/v1/ai/'))).toEqual([]);
    const sample = ctx.waitForEvent('page');
    await account.locator(`a[href="${origin}/sample"]`).click();
    const example = await sample;
    await expect(example.locator('article')).toBeVisible();
    await example.close();
    await expect(article.locator('.component')).toHaveCount(0);
    await link('返回概览');
    await link('最近调用');
    await show('网页试解析 · CORE');
    await expect(panel.getByRole('button',{name:'查看详情'})).toHaveCount(1);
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
    const rows = panel.locator('section.policy');
    await expect(rows).toHaveCount(4);
    for (const task of ['网页试解析 · CORE','Chrome · CORE','Chrome · DETAIL','Chrome · CHAT']) {
      const row = rows.filter({hasText:task});
      await row.getByRole('button',{name:'查看详情'}).click();
      await expect(row.locator('article')).toContainText('500 / 100 / 0');
      await expect(row.locator('article')).toContainText('估算 0.001800 元');
    }
    console.log('M0 trial, core, detail, chat + reload cache; 4 metered attempts');
    await link('返回概览');
    await link('积分与预算');
    await click('暂停新请求');
    await show('已暂停新请求。');
    await article.reload();
    await paused();
    await learn('查看缓存');
    await enable();
    await account.locator('#official-status').click();
    await expect(account.getByText(/今日剩余 1992/)).toBeVisible();
    console.log('M0 pause, cache and restore');
  }
  expect(requests.filter(path=>path.startsWith('/api/v1/ai/'))).toEqual(subject==='42' ?
    ['/api/v1/ai/core','/api/v1/ai/detail','/api/v1/ai/chat'] : []);
} finally { site.close(); await ctx.close(); }
