// @vitest-environment jsdom
import { createApp, type App } from 'vue'
import { afterEach, expect, test, vi } from 'vitest'
import Portal from './App.vue'

const ready = [200, {stage:'READY', nextAction:'OVERVIEW', csrfToken:'fresh'}] as const
const verify = [403, {stage:'VERIFY_REQUIRED', nextAction:'VERIFY', csrfToken:'old'}] as const
const snapshot = {
  scope:'TRIAL', nextAction:'CHECK_REDIS',
  checks:{model:'CONFIGURED',redis:'UNAVAILABLE',database:'AVAILABLE',ledger:'MISSING',limits:'MISSING',policy:'INCOMPATIBLE',trial:'NOT_RUN'},
  budget:{used:'1.000001',reserved:'0.020000',limit:'4.000000',unit:'CNY'}
}
let app: App
const text = () => document.body.textContent!
function mount(...responses: (readonly [number, unknown])[]) {
  const request = vi.fn(async () => {
    const next = responses.shift()
    if (!next) throw Error('offline')
    const [status, body] = next
    return new Response(JSON.stringify(body), {status,headers:{'Content-Type':'application/json'}})
  })
  vi.stubGlobal('fetch', request)
  app = createApp(Portal)
  app.mount(document.body)
  return request
}
afterEach(() => { app.unmount(); vi.unstubAllGlobals(); history.replaceState(null,'','/') })

test('概览区分全站预算和个人积分',async()=>{
  mount(ready,[200,{...snapshot,nextAction:'SET_SCOPE',availability:'SITE'}])
  await vi.waitFor(()=>expect(text()).toContain('全站预算不足'))
})
test('最近调用按请求扣分，翻页失权清空',async()=>{
  history.replaceState(null,'','/manage/requests')
  const at='2026-12-29T12:00:00Z', next='1234567890123456:'+ 'b'.repeat(64)
  const attempt={at,result:'流式被拒',denied:null,tokens:null,cached:null,meter:'UNKNOWN',yuan:'0.100000'}
  const request=mount(ready,[200,{next,items:[{modelVersion:2,priceVersion:4000000002,number:'1234abcd',at,client:'CHROME',task:'CHAT',status:'USED',points:'3',held:'0',site:'0.200000',attempts:[{...attempt,ordinal:1},{...attempt,ordinal:2,result:'供应商已返回',meter:'ESTIMATE'}]}]}],[403,{}],verify)
  await vi.waitFor(()=>expect(text()).toContain('已扣 3 积分'))
  document.querySelector<HTMLButtonElement>('section button')!.click()
  await vi.waitFor(()=>expect(text()).toContain('降级 · 供应商已返回'))
  expect(text().match(/已扣/g)).toHaveLength(1)
  expect(text()).toContain('费用未知')
  document.querySelector<HTMLButtonElement>('button.policy')!.click()
  await vi.waitFor(()=>expect(text()).toContain('二次验证'))
  expect(text()).not.toContain('1234abcd')
  expect(request).toHaveBeenCalledWith('/api/admin/v1/requests',expect.objectContaining({headers:expect.objectContaining({'X-Cursor':next})}))
})
const catalog = {provider:'deepseek',model:'deepseek-flash',version:0,updatedAt:null,writable:true,
  priceVersion:20261229,inputRate:2,outputRate:8,maxInput:131072,maxOutput:8192}
test.each([404,405,503,403])('配置接口 %i 区分版本、网络与授权',async status=>{
  history.replaceState(null,'','/manage/models')
  mount(ready,[200,{...catalog,canInitialize:false}],[status,{}],verify)
  const upgrade='请在 IDEA 重启新版后端，再刷新'
  await vi.waitFor(()=>expect(text()).toContain(status===403?'二次验证':status===503?'网络':upgrade))
  if(status===403 || status===503) expect(text()).not.toContain(upgrade)
  expect(document.querySelector('input[type=password]:enabled[autocomplete=new-password]')).toBeNull()
})
test('旧版即便声明可写也不接收凭据',async()=>{
  history.replaceState(null,'','/manage/models')
  const fetch=mount(ready,[200,catalog],[200,inventory])
  await vi.waitFor(()=>expect(text()).toContain('请在 IDEA 重启新版后端，再刷新'))
  expect(document.querySelector('input[name=provider]:enabled')).not.toBeNull()
  expect(document.querySelector('input[type=password]:disabled')).not.toBeNull()
  expect(fetch).toHaveBeenCalledTimes(2)
})
test('模型管理缺主密钥时不收集凭据',async()=>{
  history.replaceState(null,'','/manage/models')
  mount(ready,[200,{...catalog,writable:false}])
  await vi.waitFor(()=>expect(text()).toContain('主密钥'))
  expect(document.querySelector<HTMLInputElement>('input[type=password]')?.disabled).toBe(true)
  expect(text()).toContain('恢复')
  expect(text()).not.toContain('确认初始化')
})
test('空库显式确认，重启前不接收密钥',async()=>{
  history.replaceState(null,'','/manage/models')
  const request=mount(ready,[200,{...catalog,writable:false,canInitialize:true}],[200,{writable:false,profiles:[]}],[200,{restart:true}])
  await vi.waitFor(()=>expect(text()).toContain('确认初始化'))
  const button=document.querySelector<HTMLButtonElement>('button.initialize')!
  expect(button.disabled).toBe(true)
  document.querySelector<HTMLInputElement>('input[type=checkbox]')!.click()
  await vi.waitFor(()=>expect(button.disabled).toBe(false))
  button.click()
  await vi.waitFor(()=>expect(text()).toContain('IDEA'))
  expect(request).toHaveBeenLastCalledWith('/api/admin/v1/models/initialize',expect.objectContaining({method:'POST',headers:expect.objectContaining({'X-CSRF-TOKEN':'fresh'})}))
  document.querySelector('form')!.dispatchEvent(new Event('submit'))
  expect(request).toHaveBeenNthCalledWith(3,'/api/admin/v1/profiles',expect.objectContaining({method:'GET'}))
  expect(request).toHaveBeenCalledTimes(4)
  expect(document.querySelector<HTMLInputElement>('input[type=password]')?.disabled).toBe(true)
})
test('初始化后切回页面、重新验证和检查只保留普通草稿',async()=>{
  history.replaceState(null,'','/manage/models')
  const empty={...catalog,writable:false,canInitialize:true}
  const active={...catalog,canInitialize:false}
  mount(ready,[200,empty],[200,{writable:false,profiles:[]}],[200,{restart:true}],verify,[200,{stage:'READY'}],ready,[200,active],[200,inventory])
  await vi.waitFor(()=>expect(text()).toContain('确认初始化'))
  const provider=()=>document.querySelector<HTMLInputElement>('input[name=provider]')!
  provider().value='draft';provider().dispatchEvent(new Event('input'))
  document.querySelector<HTMLInputElement>('input[type=checkbox]')!.click()
  const init=document.querySelector<HTMLButtonElement>('button.initialize')!
  await vi.waitFor(()=>expect(init.disabled).toBe(false));init.click()
  await vi.waitFor(()=>expect(text()).toContain('重新检查'))
  document.dispatchEvent(new Event('visibilitychange'))
  await vi.waitFor(()=>expect(text()).toContain('二次验证'))
  expect(provider()).toBeNull()
  document.querySelector('form')!.dispatchEvent(new Event('submit'))
  await vi.waitFor(()=>expect(text()).toContain('Alpha'))
  expect(provider().value).toBe('draft')
  expect(document.querySelector<HTMLInputElement>('input[type=password]')!.value).toBe('')
})
test('轮换冲突清空密钥且不重放',async()=>{
  history.replaceState(null,'','/manage/models')
  const request=mount(ready,[200,{...catalog,canInitialize:false,version:1,updatedAt:'2026-12-29T12:00:00Z'}],[200,inventory],[409,{}])
  await vi.waitFor(()=>expect(text()).toContain('替换密钥'))
  const field=document.querySelector<HTMLInputElement>('input[type=password]')!
  field.value='sk-fake-only-0123456789'
  document.querySelector('form')!.dispatchEvent(new Event('submit'))
  expect(field.value).toBe('')
  await vi.waitFor(()=>expect(text()).toContain('其他'))
  document.querySelector('form')!.dispatchEvent(new Event('submit'))
  expect(request).toHaveBeenCalledTimes(4)
  expect(request).toHaveBeenLastCalledWith('/api/admin/v1/profiles',expect.objectContaining({headers:expect.objectContaining({'X-CSRF-TOKEN':'fresh','Content-Type':'application/json'})}))
})
const profile={id:3,version:8,priceVersion:4000000008,state:'ENABLED',verified:false,headerCount:2,settings:{name:'Alpha',provider:'example',model:'a',baseUrl:'https://example.org',timeoutMs:45000,stream:true,thinking:'DEFAULT',maxOutput:512,concurrency:2,currency:'CNY',exchangeRate:'1',inputPrice:'2',cachePrice:'1',outputPrice:'8'}}
const inventory={writable:true,profiles:[profile]}
test('换源立即清除秘密且探测不能复用旧配置',async()=>{
  history.replaceState(null,'','/manage/models')
  const fetch=mount(ready,[200,{...catalog,canInitialize:false}],[200,inventory])
  await vi.waitFor(()=>expect(text()).toContain('Alpha'))
  const key=document.querySelector<HTMLInputElement>('input[type=password]')!
  key.value='fixture'
  const provider=document.querySelector<HTMLInputElement>('input[name=provider]')!
  provider.value='another'; provider.dispatchEvent(new Event('input'))
  expect(key.value).toBe('')
  Array.from(document.querySelectorAll('button')).find(b=>b.textContent==='检查连接')!.click()
  expect(fetch).toHaveBeenCalledTimes(3)
})
test('拒绝其他版本报价',async()=>{
  history.replaceState(null,'','/manage/test')
  mount(ready,[200,inventory],[200,{key:crypto.randomUUID(),id:3,model:7,price:profile.priceVersion,maxMicros:100}])
  await vi.waitFor(()=>expect(text()).toContain('Alpha'))
  Array.from(document.querySelectorAll('button')).find(b=>b.textContent==='检查配置')!.click()
  await vi.waitFor(()=>expect(text()).toContain('无法检查配置'))
  expect(text()).not.toContain('配置检查通过')
})

test.each([
  [401,'SIGN_IN_REQUIRED','LOGIN','使用 GitHub 登录'],
  [401,'SIGN_IN_REQUIRED','CONFIGURE_LOGIN','尚未配置'],
  [403,'FORBIDDEN','LOGOUT','无管理权限'],
  [403,'VERIFY_REQUIRED','VERIFY','二次验证'],
] as const)('%s %s %s 不读概览',async (status, stage, nextAction, label) => {
  const request = mount([status,{stage,nextAction,csrfToken:'test'}])
  await vi.waitFor(() => expect(text()).toContain(label))
  expect(request).toHaveBeenCalledTimes(1)
  expect(!!document.querySelector('form[method=post] input[name=_csrf]')).toBe(nextAction==='LOGIN')
})

test('拒绝后不重放，重新读取会话', async () => {
  const request = mount(verify,[403,{error:'INVALID_CODE'}],verify)
  await vi.waitFor(() => expect(document.querySelector('input')).toBeTruthy())
  document.querySelector('form')!.dispatchEvent(new Event('submit'))
  await vi.waitFor(() => expect(text()).toContain('重新生成'))
  expect(request).toHaveBeenCalledTimes(3)
  expect(request).toHaveBeenNthCalledWith(2,'/api/admin/v1/verify',expect.objectContaining({method:'POST',headers:expect.objectContaining({'X-CSRF-TOKEN':'old'})}))
})

test('精确金额与依赖故障；断网立即撤掉概览', async () => {
  mount(ready,[200,snapshot])
  await vi.waitFor(() => expect(text()).toContain('1.000001'))
  expect(text()).toContain('仅本人')
  expect(text()).toContain('恢复 Redis')
  expect(text()).not.toMatch(/TRIAL|UNAVAILABLE|INCOMPATIBLE/)
  document.querySelector<HTMLButtonElement>('[aria-label="刷新"]')!.click()
  await vi.waitFor(() => expect(text()).toContain('连接'))
  expect(text()).not.toContain('1.000001')
})

test('管理员更换后旧试用范围不可用',async () => {
  mount(ready,[200,{...snapshot,scope:'TRIAL_UNAVAILABLE'}])
  await vi.waitFor(() => expect(text()).toContain('原试用范围不可用'))
  expect(text()).not.toMatch(/仅本人|所有授权账号/)
})

test('概览读到过期则重查身份',async () => {
  mount(ready,[403,{stage:'VERIFY_REQUIRED'}],verify)
  await vi.waitFor(() => expect(text()).toContain('二次验证'))
})

test('超限且依赖故障仍可暂停；冲突不重放',async()=>{
  history.replaceState(null,'','/manage/quota')
  const request=mount(ready,[200,{scope:'OPEN',points:'1',chat:'1',version:'20261229000001',epoch:'5',model:2,
    site:'1.000000',used:'1.100000',reserved:'0.000000',pressure:'ALL',limits:'1,2,3,4,5,6',minimum:'0.075000',minimumPoints:75,
    verified:false,tried:false,digest:false,redis:false,compatible:true}],[409,{}],[200,{saved:true}],[403,{}],verify)
  await vi.waitFor(()=>expect(text()).toContain('超过预算'))
  document.querySelector('form')!.dispatchEvent(new Event('submit'))
  await vi.waitFor(()=>expect(text()).toContain('冲突'))
  expect(request).toHaveBeenCalledTimes(3)
  document.querySelector<HTMLButtonElement>('.stop')!.click()
  await vi.waitFor(()=>expect(text()).toContain('二次验证'))
  expect(request).toHaveBeenNthCalledWith(4,'/api/admin/v1/scope',expect.objectContaining({method:'POST'}))
})

test('剩余金额及积分恰好等于预留下界时不误报不足',async()=>{
  history.replaceState(null,'','/manage/quota')
  mount(ready,[200,{scope:'PAUSED',points:'75',chat:'70',version:'20261229',epoch:'5',model:2,
    site:'0.100000',used:'0.020000',reserved:'0.005000',pressure:'OPEN',limits:'1,2,3,4,5,6',minimum:'0.075000',minimumPoints:75,
    verified:false,tried:false,digest:true,redis:true,compatible:true}],
    [200,{version:'20261229',epoch:'5',routes:{model:0,core:0,detail:0,chat:0,correction:0},selected:[]}],[200,inventory])
  await vi.waitFor(()=>expect(text()).toContain('保存预算与限流'))
  expect(text()).not.toContain('不足一次基础解析')
})

test('数据库错误不冒充登录失效', async () => {
  mount([503,{error:'DATABASE_UNAVAILABLE'}])
  await vi.waitFor(() => expect(text()).toContain('数据库'))
  expect(text()).not.toMatch(/GitHub|今日/)
})
