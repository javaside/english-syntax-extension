import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { createRequire } from 'node:module';
const { chromium } = createRequire(new URL('../chrome-plugin/package.json', import.meta.url))('@playwright/test');
const dir = resolve(process.argv[2] ?? 'build/local-clients/chrome');
const manifest = JSON.parse(readFileSync(resolve(dir, 'manifest.json')));
const id = 'gncenmibgbfjkolajppdkpehhomdlcna';
const origin = 'http://127.0.0.1:18765';
const local = process.argv[3] !== 'default';
assert.equal(Boolean(manifest.key), local, 'local manifest must have its own key only in test builds');
if (local) assert.equal(createHash('sha256').update(Buffer.from(manifest.key, 'base64')).digest('hex')
  .slice(0, 32).replace(/./g, c => String.fromCharCode(97 + parseInt(c, 16))), id);
const ctx = await chromium.launchPersistentContext('', {
  headless: true, channel: 'chromium', args: [`--disable-extensions-except=${dir}`, `--load-extension=${dir}`,
    '--disable-background-networking', '--host-resolver-rules=MAP * ~NOTFOUND'],
});
try {
  const sw = ctx.serviceWorkers()[0] ?? await ctx.waitForEvent('serviceworker');
  const actual = await sw.evaluate(() => chrome.runtime.id);
  assert.equal(actual === id, local);
  const page = await ctx.newPage();
  await page.goto(`chrome-extension://${actual}/${manifest.options_ui.page}`);
  const login = page.locator('#official-login');
  if (!local) {
    await page.locator('button').first().waitFor();
    assert.equal(await login.count(), 0);
  } else {
    await sw.evaluate(() => {
      globalThis.calls = [];
      chrome.identity.launchWebAuthFlow = async ({url}) => {
        globalThis.authURL = url;
        const q = new URL(url).searchParams;
        return `${q.get('redirect_uri')}?state=${q.get('state')}&code=sample`;
      };
      globalThis.fetch = async (url, init) => {
        calls.push([url, init.body?.toString(), init.redirect]);
        return Response.json(url.endsWith('/token') ? {access_token:'access',refresh_token:'refresh',expires_in:600,token_type:'Bearer'} :
          url.endsWith('/me') ? {accountId:'12345678-1234-1234-1234-123456789abc'} : {remaining:42,resetAt:'2030-01-01T00:00:00Z'});
      };
    });
    await login.click({timeout:5000});
    await page.getByText(/今日剩余 42/).waitFor({timeout:5000});
    const {authURL, calls} = await sw.evaluate(() => ({authURL, calls}));
    const u = new URL(authURL), q = u.searchParams;
    assert.equal(u.origin + u.pathname, origin + '/oauth2/authorize');
    assert.equal(q.get('client_id'), 'chrome');
    assert.equal(q.get('redirect_uri'), `https://${id}.chromiumapp.org/oauth/callback`);
    const form = new URLSearchParams(calls[0][1]);
    assert.equal(form.get('redirect_uri'), q.get('redirect_uri'));
    assert.equal(createHash('sha256').update(form.get('code_verifier')).digest('base64url'), q.get('code_challenge'));
    assert.deepEqual(calls.map(([url,,redirect]) => [url,redirect]), ['/oauth2/token','/api/v1/me','/api/v1/quota'].map(path => [origin+path,'error']));
  }
} finally { await ctx.close(); }
