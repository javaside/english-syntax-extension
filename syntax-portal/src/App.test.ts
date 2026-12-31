// @vitest-environment jsdom
import { createApp, nextTick, type App } from 'vue'
import { afterEach, expect, test, vi } from 'vitest'
import Portal from './App.vue'

const ready = [200, {stage:'READY', nextAction:'OVERVIEW', csrfToken:'fresh', grantId:'first'}] as const
const signedOut = [401, {stage:'SIGN_IN_REQUIRED', nextAction:'LOGIN', csrfToken:'guest'}] as const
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

test('空闲轮询、聚焦和合成事件不续期，换授权丢弃旧编辑器',async()=>{
  const timers=vi.spyOn(window,'setTimeout')
  async function poll() {
    const callback=timers.mock.calls.filter(([,ms])=>ms===15000).at(-1)![0]
    if(typeof callback==='function') await callback()
  }
  try {
    history.replaceState(null,'','/manage/models')
    const next=[200,{...ready[1],grantId:'second'}] as const
    const models=[200,{...catalog,canInitialize:false}] as const
    const req=mount(ready,models,[200,inventory],[200,{...ready[1],csrfToken:'remasked'}],next,next,models,[200,inventory])
    await vi.waitFor(()=>expect(req).toHaveBeenCalledTimes(3))
    const key=document.querySelector<HTMLInputElement>('input[type=password]')!
    key.value='private'
    key.focus();key.click();key.dispatchEvent(new Event('input',{bubbles:true}))
    await poll()
    expect(req).toHaveBeenCalledTimes(4)
    expect(req).toHaveBeenNthCalledWith(4,'/api/admin/v1/session',expect.objectContaining({method:'GET'}))
    expect(key.isConnected).toBe(true)
    expect(key.value).toBe('private')
    await poll()
    expect(key.isConnected).toBe(false)
    expect(key.value).toBe('')
    expect(leaving()).toBe(false)
    expect(text()).not.toContain('连接异常')
  } finally { timers.mockRestore() }
})

test('前台加载模型时切回标签不会使加载结果失效',async()=>{
  history.replaceState(null,'','/manage/models')
  const req=mount(ready,[200,inventory])
  req.mockImplementationOnce(async()=>{
    document.dispatchEvent(new Event('visibilitychange'))
    return Response.json({...catalog,canInitialize:false})
  })
  await vi.waitFor(()=>expect(text()).toContain('Alpha'))
  expect(req).toHaveBeenCalledTimes(3)
})

test('旧 Java 无授权标识时提示重启，复核保留编辑，失权卸载密钥框',async()=>{
  history.replaceState(null,'','/manage/models')
  const legacy=[200,{...ready[1],grantId:undefined}] as const
  const req=mount(legacy,[200,{...catalog,canInitialize:false}],[200,inventory],legacy,signedOut)
  await vi.waitFor(()=>expect(text()).toContain('重启 Java'))
  await vi.waitFor(()=>expect(text()).toContain('Alpha'))
  const key=document.querySelector<HTMLInputElement>('input[type=password]')!
  expect(key.disabled).toBe(true)
  const name=document.querySelector<HTMLInputElement>('input[name=provider]')!
  name.value='unsaved';name.dispatchEvent(new Event('input'))
  document.dispatchEvent(new Event('visibilitychange'))
  await vi.waitFor(()=>expect(req).toHaveBeenCalledTimes(4))
  expect(key.isConnected).toBe(true)
  expect(key.disabled).toBe(true)
  expect(name.value).toBe('unsaved')
  document.dispatchEvent(new Event('visibilitychange'))
  await vi.waitFor(()=>expect(text()).toContain('管理员登录'))
  expect(key.isConnected).toBe(false)
})

const pages = [
  ['/manage','数据概览'], ['/manage/models','模型管理'], ['/manage/quota','积分与预算'],
  ['/manage/requests','调用记录'], ['/manage/test','模型测试']
] as const
test.each(pages)('%s 仅在授权后显示统一导航、当前页和账号入口',async(path,title)=>{
  history.replaceState(null,'',path)
  if(path==='/manage/models') mount(ready,[200,{...catalog,canInitialize:false}],[200,inventory])
  else if(path==='/manage/quota') mount(ready,[200,quota],[200,routing],[200,inventory])
  else mount(ready,[200,path==='/manage'?snapshot:path==='/manage/test'?inventory:{next:null,items:[]}])
  expect(document.querySelector('nav')).toBeNull()
  await vi.waitFor(()=>expect(document.querySelector('h1')).not.toBeNull())
  const links = Array.from(document.querySelectorAll('nav[aria-label="管理导航"] a'))
  expect(links.map(a=>[a.getAttribute('href'),a.textContent])).toEqual(pages)
  expect(links.filter(a=>a.getAttribute('aria-current')==='page').map(a=>a.textContent)).toEqual([title])
  expect(document.querySelector('a[href="/account"]')?.textContent).toContain('账号')
  expect(document.querySelector('h1')?.textContent).toBe(title)
  expect(document.querySelector('main nav')).toBeNull()
  expect(text()).not.toContain('返回概览')
  expect(text()).not.toMatch(/试解析|最近调用|派发|UTC/)
  if(path==='/manage' || path==='/manage/quota') expect(text()).toContain('北京时间 08:00')
})

test('概览区分全站预算和个人积分',async()=>{
  mount(ready,[200,{...snapshot,nextAction:'SET_SCOPE',availability:'SITE'}])
  await vi.waitFor(()=>expect(text()).toContain('平台预算不足'))
})
test.each(['RESERVED','DISPATCHED','FALLBACK'])('在途 %s 不把零预扣当成结算结果',async status=>{
  history.replaceState(null,'','/manage/requests')
  mount(ready,[200,{next:null,items:[{modelVersion:2,priceVersion:1,number:'1234abcd',at:'2026-12-29T12:00:00Z',client:'ADMIN',task:'CORE',status,points:'0',held:'0',site:'0.200000',attempts:[]}]}])
  await vi.waitFor(()=>expect(text()).toContain('1234abcd'))
  expect(text()).toContain('积分尚未结算')
  expect(text()).not.toContain('未扣分')
})
test('调用记录切回标签保留筛选和页码，只核验授权',async()=>{
  history.replaceState(null,'','/manage/requests')
  const page={next:'1234567890123456:'+ 'a'.repeat(64),items:[]}
  const req=mount(ready,[200,page],[200,page],[200,{...page,next:null}],ready)
  await vi.waitFor(()=>expect(text()).toContain('第 1 页'))
  const search=document.querySelector<HTMLInputElement>('[name=search]')!
  search.value='Alpha';search.dispatchEvent(new Event('input'))
  search.form!.dispatchEvent(new Event('submit'));await nextTick()
  await vi.waitFor(()=>expect(button('下一页')?.disabled).toBe(false))
  button('下一页').click()
  await vi.waitFor(()=>expect(text()).toContain('第 2 页'))
  document.dispatchEvent(new Event('visibilitychange'))
  await new Promise(resolve=>setTimeout(resolve,0))
  expect(text()).toContain('第 2 页')
  expect(search.isConnected).toBe(true)
  expect(search.value).toBe('Alpha')
  expect(req).toHaveBeenCalledTimes(5)
  expect(req).toHaveBeenLastCalledWith('/api/admin/v1/session',expect.objectContaining({method:'GET'}))
})
test('调用记录按请求扣分，翻页失权清空',async()=>{
  history.replaceState(null,'','/manage/requests')
  const at='2026-12-29T12:00:00Z', next='1234567890123456:'+ 'b'.repeat(64)
  const attempt={at,result:'流式被拒',denied:null,tokens:null,cached:null,meter:'UNKNOWN',yuan:'0.100000'}
  const request=mount(ready,[200,{next,items:[{modelVersion:2,priceVersion:4000000002,number:'1234abcd',at,client:'CHROME',task:'CHAT',status:'USED',points:'3',held:'0',site:'0.200000',attempts:[{...attempt,ordinal:1},{...attempt,ordinal:2,result:'供应商已返回',meter:'ESTIMATE'}]}]}],[403,{}],signedOut)
  await vi.waitFor(()=>expect(text()).toContain('已扣 3 积分'))
  document.querySelector<HTMLButtonElement>('button[aria-expanded="false"]')!.click()
  await vi.waitFor(()=>expect(text()).toContain('第 1 次重试 · 供应商已返回'))
  expect(text().match(/已扣/g)).toHaveLength(1)
  expect(text()).toContain('费用待确认，按上限暂记')
  Array.from(document.querySelectorAll('button')).find(b=>b.textContent==='下一页')!.click()
  await vi.waitFor(()=>expect(text()).toContain('管理员登录'))
  expect(text()).not.toContain('1234abcd')
  expect(request).toHaveBeenCalledWith('/api/admin/v1/requests',expect.objectContaining({headers:expect.objectContaining({'X-Cursor':next})}))
})
const catalog = {provider:'deepseek',model:'deepseek-flash',version:0,updatedAt:null,writable:true,
  priceVersion:20261229,inputRate:2,outputRate:8,maxInput:131072,maxOutput:8192}
test.each([404,405,503,403])('配置接口 %i 区分版本、网络与授权',async status=>{
  history.replaceState(null,'','/manage/models')
  mount(ready,[200,{...catalog,canInitialize:false}],[status,{}],signedOut)
  const upgrade='请在 IDEA 重启新版后端，再刷新'
  await vi.waitFor(()=>expect(text()).toContain(status===403?'管理员登录':status===503?'网络':upgrade))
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
test.each(['旧授权','非空','历史','不可初始化'])('%s 不开放私密草稿',async reason=>{
  history.replaceState(null,'','/manage/models')
  mount([200,{...ready[1],grantId:reason==='旧授权'?undefined:'first'}],
    [200,{...catalog,writable:false,version:reason==='历史'?1:0,canInitialize:reason!=='不可初始化'}],
    [200,{writable:false,profiles:reason==='非空'?[profile]:[]}])
  await vi.waitFor(()=>expect(document.querySelector('input[name=provider]')).not.toBeNull())
  expect(document.querySelector<HTMLInputElement>('input[type=password]')!.disabled).toBe(true)
  expect(document.querySelector('.initialize')).toBeNull()
})
test('首次初始化与已有模型冲突时提示恢复原密钥',async()=>{
  history.replaceState(null,'','/manage/models')
  mount(ready,[200,first],[200,{writable:false,profiles:[profile]}])
  await vi.waitFor(()=>expect(text()).toContain('主密钥或计费密钥'))
  expect(text()).toContain('不要删除标记或重新发钥')
})
const first={...catalog,writable:false,canInitialize:true,initialization:'CONFIRM_UNUSED'}
const blank={writable:false,profiles:[]}
test.each(['CHECK_LOCAL_SETUP','CHECK_INSTALLATION','CHECK_DATABASE','RESTORE_KEYS'] as const)('安全门 %s 即使标志矛盾也拒绝凭据',async initialization=>{
  history.replaceState(null,'','/manage/models')
  mount(ready,[200,{...first,initialization}],[200,blank])
  const hint={CHECK_LOCAL_SETUP:'18765',CHECK_INSTALLATION:'Docker',CHECK_DATABASE:'完成数据库升级',RESTORE_KEYS:'外部配置'}
  await vi.waitFor(()=>expect(text()).toContain(hint[initialization]))
  expect(document.querySelector('input[type=password]:enabled')).toBeNull()
})
test('首存前拦截 Java 明确拒绝的字段，不消耗一次性许可',async()=>{
  history.replaceState(null,'','/manage/models')
  const request=mount(ready,[200,first],[200,blank])
  await vi.waitFor(()=>expect(text()).toContain('首次保存'))
  const form=document.querySelector('form')!
  const valid:Record<string,string>={'显示名称':'First','模型供应商':'custom','API 地址':'https://a.example.org','模型名称':'fixture-a','输入单价':'1','缓存命中单价':'0','输出单价':'2','API Key':'private-browser-draft'}
  function fill(label:string,value:string){
    const field=Array.from(form.querySelectorAll('label')).find(l=>l.textContent===label)!.querySelector('input')!
    field.value=value;field.dispatchEvent(new Event('input'))
  }
  Object.entries(valid).forEach(([label,value])=>fill(label,value))
  for(const [label,value] of Object.entries({'输入单价':'0','缓存命中单价':'00','输出单价':'100000','模型名称':'bad id','显示名称':'   ','API Key':'private browser draft'})){
    fill(label,value)
    form.dispatchEvent(new Event('submit'))
    await Promise.resolve()
    expect(document.querySelector('dialog'),label).toBeNull()
    expect(form.querySelector('[role=alert]')?.textContent).toContain(label)
    Object.entries(valid).forEach(([name,v])=>fill(name,v))
  }
  expect(request).toHaveBeenCalledTimes(3)
})
test('旧 Java 缺初始化诊断且拒绝发放，提示重启新版而非猜测丢钥',async()=>{
  history.replaceState(null,'','/manage/models')
  mount(ready,[200,{...catalog,writable:false,canInitialize:false}],[200,blank])
  await vi.waitFor(()=>expect(text()).toContain('请在 IDEA 重启新版后端'))
  expect(document.querySelector('input[type=password]:enabled')).toBeNull()
})
test.each(['成功','未知','拒绝','保存断线','旧回执'])('首存：%s',async mode=>{
  history.replaceState(null,'','/manage/models')
  const request=mount(ready,[200,first],[200,blank],mode==='拒绝'?[409,{}]:[200,mode==='未知'?{}:{restart:mode==='旧回执'}],
    ...(mode==='成功'?[[200,profile],[200,inventory],[200,quota],[200,routing]] as const:mode==='未知'?[ready,[200,{...first,initialization:'READY',canInitialize:false}],[200,inventory],[200,quota],[200,routing]] as const:[]))
  await vi.waitFor(()=>expect(text()).toContain('首次保存'))
  const form=document.querySelector('form')!
  for(const [label,value] of Object.entries({'显示名称':'First','模型供应商':'custom','API 地址':'https://a.example.org','模型名称':'fixture-a','输入单价':'1','缓存命中单价':'0.5','输出单价':'2','API Key':'private-browser-draft'})){
    const field=Array.from(form.querySelectorAll('label')).find(l=>l.textContent===label)!.querySelector('input')!
    field.value=value;field.dispatchEvent(new Event('input'))
  }
  const submit=()=>form.dispatchEvent(new Event('submit'))
  submit()
  await vi.waitFor(()=>expect(document.querySelector<HTMLButtonElement>('dialog .primary')?.disabled).toBe(true))
  expect(request).toHaveBeenCalledTimes(3)
  document.querySelector<HTMLInputElement>('dialog input')!.click()
  await vi.waitFor(()=>expect(document.querySelector<HTMLButtonElement>('dialog .primary')?.disabled).toBe(false))
  document.querySelector<HTMLButtonElement>('dialog .primary')!.click()
  await vi.waitFor(()=>expect(text()).toContain(mode==='成功'?'配置已保存，尚未验证':mode==='拒绝'?'拒绝':mode==='旧回执'?'要求重启 Java':'未知'))
  expect(request).toHaveBeenNthCalledWith(4,'/api/admin/v1/models/initialize',expect.objectContaining({body:new URLSearchParams({confirm:'UNUSED-INSTALLATION'})}))
  if(mode!=='成功') submit()
  expect(request).toHaveBeenCalledTimes(mode==='成功'?8:mode==='保存断线'?5:4)
  if(mode==='未知'){
    expect(form.querySelector(':scope > fieldset:disabled')).not.toBeNull()
    form.querySelector<HTMLButtonElement>('.storage button')!.click()
    await vi.waitFor(()=>expect(text()).toContain('编辑 v8'))
    expect(request).toHaveBeenCalledTimes(9)
    for(const [index,path] of ['session','models','profiles'].entries())
      expect(request).toHaveBeenNthCalledWith(index+5,'/api/admin/v1/'+path,expect.objectContaining({method:'GET'}))
  }
  expect(document.querySelector<HTMLInputElement>('input[type=password]')!.value).toBe('')
})
test('已核实空库仅 DOM 暂存，初始化前清除且不发送',async()=>{
  history.replaceState(null,'','/manage/models')
  const request=mount(ready,[200,{...catalog,writable:false,canInitialize:true}],[200,{writable:false,profiles:[]}],[200,{restart:true}])
  await vi.waitFor(()=>expect(text()).toContain('确认初始化'))
  const button=document.querySelector<HTMLButtonElement>('button.initialize')!
  expect(button.disabled).toBe(true)
  const secret=document.querySelector<HTMLInputElement>('input[type=password]')!
  expect(secret.disabled).toBe(false)
  secret.value='only-in-this-password'
  secret.dispatchEvent(new Event('input'))
  document.querySelector('form')!.dispatchEvent(new Event('submit'))
  expect(request).toHaveBeenCalledTimes(3)
  document.querySelector<HTMLInputElement>('input[type=checkbox]')!.click()
  await vi.waitFor(()=>expect(button.disabled).toBe(false))
  button.click()
  expect(secret.value).toBe('')
  expect(request).toHaveBeenLastCalledWith(expect.anything(),expect.objectContaining({body:new URLSearchParams({confirm:'UNUSED-INSTALLATION'})}))
  await vi.waitFor(()=>expect(text()).toContain('IDEA'))
  expect(request).toHaveBeenLastCalledWith('/api/admin/v1/models/initialize',expect.objectContaining({method:'POST',headers:expect.objectContaining({'X-CSRF-TOKEN':'fresh'})}))
  document.querySelector('form')!.dispatchEvent(new Event('submit'))
  expect(request).toHaveBeenNthCalledWith(3,'/api/admin/v1/profiles',expect.objectContaining({method:'GET'}))
  expect(request).toHaveBeenCalledTimes(4)
  expect(document.querySelector<HTMLInputElement>('input[type=password]')?.disabled).toBe(true)
})
test('初始化后切回页面、同一会话重新检查只保留普通草稿',async()=>{
  history.replaceState(null,'','/manage/models')
  const empty={...catalog,writable:false,canInitialize:true}
  const active={...catalog,canInitialize:false}
  mount(ready,[200,empty],[200,{writable:false,profiles:[]}],[200,{restart:true}],ready,ready,[200,active],[200,inventory])
  await vi.waitFor(()=>expect(text()).toContain('确认初始化'))
  const provider=()=>document.querySelector<HTMLInputElement>('input[name=provider]')!
  provider().value='draft';provider().dispatchEvent(new Event('input'))
  document.querySelector<HTMLInputElement>('input[type=checkbox]')!.click()
  const init=document.querySelector<HTMLButtonElement>('button.initialize')!
  await vi.waitFor(()=>expect(init.disabled).toBe(false));init.click()
  await vi.waitFor(()=>expect(text()).toContain('重新检查'))
  document.dispatchEvent(new Event('visibilitychange'))
  await nextTick()
  button('重新检查').click()
  await vi.waitFor(()=>expect(text()).toContain('Alpha'))
  expect(provider().value).toBe('draft')
  expect(document.querySelector<HTMLInputElement>('input[type=password]')!.value).toBe('')
})
test('切回标签只检查会话，保留正在填写的表单及密钥输入节点',async()=>{
  history.replaceState(null,'','/manage/models')
  const fetch=mount(ready,[200,{...catalog,canInitialize:false}],[200,inventory],ready)
  await vi.waitFor(()=>expect(text()).toContain('Alpha'))
  const field=document.querySelector<HTMLInputElement>('input[name=provider]')!
  field.value='unsaved';field.dispatchEvent(new Event('input'))
  const key=document.querySelector<HTMLInputElement>('input[type=password]')!
  key.value='temporary-test-only'
  document.dispatchEvent(new Event('visibilitychange'))
  await vi.waitFor(()=>expect(fetch.mock.calls.length).toBeGreaterThanOrEqual(4))
  await new Promise(resolve=>setTimeout(resolve,0))
  expect(field.isConnected).toBe(true)
  expect(field.value).toBe('unsaved')
  expect(key.isConnected).toBe(true)
  expect(key.value).toBe('temporary-test-only')
  expect(fetch).toHaveBeenCalledTimes(4)
})
test('轮换冲突清空密钥且不重放',async()=>{
  history.replaceState(null,'','/manage/models')
  const request=mount(ready,[200,{...catalog,canInitialize:false,version:1,updatedAt:'2026-12-29T12:00:00Z'}],[200,inventory],[409,{}])
  await vi.waitFor(()=>expect(text()).toContain('API Key 留空保留原值，输入新值后保存即可替换。'))
  const timeout=Array.from(document.querySelectorAll('form label')).find(l=>l.textContent==='请求超时时间（秒）')!.querySelector('input')!
  expect(timeout.value).toBe('45')
  timeout.value='12.345'
  timeout.dispatchEvent(new Event('input'))
  await nextTick()
  const field=document.querySelector<HTMLInputElement>('input[type=password]')!
  field.value='sk-fake-only-0123456789'
  document.querySelector('form')!.dispatchEvent(new Event('submit'))
  expect(field.value).toBe('')
  await vi.waitFor(()=>expect(text()).toContain('其他窗口可能已修改配置，请刷新核对。'))
  const [,init]=vi.mocked(fetch).mock.calls[3]!
  expect(JSON.parse(String(init?.body)).timeoutMs).toBe(12345)
  document.querySelector('form')!.dispatchEvent(new Event('submit'))
  expect(request).toHaveBeenCalledTimes(4)
  expect(request).toHaveBeenLastCalledWith('/api/admin/v1/profiles',expect.objectContaining({headers:expect.objectContaining({'X-CSRF-TOKEN':'fresh','Content-Type':'application/json'})}))
})
const profile={id:3,version:8,priceVersion:4000000008,state:'ENABLED',verified:false,headerCount:2,settings:{name:'Alpha',provider:'example',model:'a',baseUrl:'https://example.org',timeoutMs:45000,stream:true,thinking:'DEFAULT',maxOutput:512,concurrency:2,currency:'CNY',exchangeRate:'1',inputPrice:'2',cachePrice:'1',outputPrice:'8'}}
const inventory={writable:true,profiles:[profile]}
test('改供应商保留输入，清空后探测不能复用旧配置',async()=>{
  history.replaceState(null,'','/manage/models')
  const fetch=mount(ready,[200,{...catalog,canInitialize:false}],[200,inventory])
  await vi.waitFor(()=>expect(text()).toContain('Alpha'))
  const key=document.querySelector<HTMLInputElement>('input[type=password]')!
  key.value='fixture'
  const provider=document.querySelector<HTMLInputElement>('input[name=provider]')!
  provider.value='another'; provider.dispatchEvent(new Event('input'))
  expect(key.value).toBe('fixture')
  key.value=''
  Array.from(document.querySelectorAll('button')).find(b=>b.textContent==='检查连接')!.click()
  await nextTick()
  expect(document.querySelector('dialog')).toBeNull()
  expect(fetch).toHaveBeenCalledTimes(3)
})
const quota={scope:'PAUSED',points:'900',chat:'400',version:'1',epoch:'5',model:0,site:'2.000000',used:'0.100000',reserved:'0.000000',pressure:'OPEN',limits:'1,2,3,4,5,6',minimum:'0.075000',minimumPoints:75,verified:false,tried:false,digest:true,redis:true,compatible:true}
const routing={version:'1',epoch:'5',routes:{model:0,core:0,detail:0,chat:0,correction:0},selected:[]}
const quote={key:crypto.randomUUID(),id:3,version:8,price:profile.priceVersion,provider:'example',baseUrl:'https://example.org',model:'a',maxMicros:100,siteMicros:2000000,initialize:false,points:900,chat:400,limits:quota.limits,policy:'1',epoch:'5',current:'PAUSED',routes:routing.routes,overrides:false}
const modern=[200,{...catalog,initialization:'READY',canInitialize:false}] as const
const button=(name:string)=>Array.from(document.querySelectorAll('button')).find(b=>b.textContent===name)!
test.each(['失败','换址','旧版','覆盖'])('已存配置直接启用：%s',async mode=>{
  history.replaceState(null,'','/manage/models')
  const offer=mode==='覆盖'?{...quote,current:'OPEN',overrides:true,routes:{...routing.routes,chat:7}}:mode==='换址'?{...quote,baseUrl:'https://other.org'}:quote
  const req=mount(ready,modern,[200,inventory],[200,quota],[200,routing],[mode==='旧版'?404:200,offer],[502,{error:'UPSTREAM_AUTH'}],[200,inventory],[200,quota],[200,routing])
  await vi.waitFor(()=>expect(text()).toContain('已保存，未验证'))
  button('付费验证并启用').click()
  await vi.waitFor(()=>expect(req).toHaveBeenCalledTimes(6))
  expect(req).toHaveBeenLastCalledWith('/api/admin/v1/profiles/quick-check',expect.objectContaining({body:new URLSearchParams('id=3&version=8')}))
  if(mode!=='失败'){
    await vi.waitFor(()=>expect(document.querySelector('[role=alert]')?.textContent).toContain(mode==='旧版'?'新版后端':'无法核对'))
    expect(document.querySelector('dialog')).toBeNull()
    expect(req).toHaveBeenCalledTimes(6);return
  }
  await vi.waitFor(()=>expect(text()).toContain('Birds fly.'))
  expect(document.querySelector('dialog')!.textContent).toContain('余额可能为负')
  const confirm=button('确认付费验证并启用')
  confirm.click();confirm.click()
  await vi.waitFor(()=>expect(text()).toContain('检查 API Key'))
  expect(req).toHaveBeenNthCalledWith(7,'/api/admin/v1/profiles/activate',expect.objectContaining({body:new URLSearchParams({key:quote.key,confirmMicros:'100',siteMicros:'2000000',policy:'KEEP',overrides:'NONE',scope:'TRIAL'})}))
  expect(req).toHaveBeenCalledTimes(10)
})
test.each(['取消','Esc','确认'])('首次预算慢网重新核算：%s',async mode=>{
  history.replaceState(null,'','/manage/models')
  const first={...quote,initialize:true}
  const fresh={...first,key:crypto.randomUUID(),siteMicros:3000000}
  const req=mount(ready,modern,[200,inventory],[200,quota],[200,routing],[200,first],
    [409,{error:'CHECK_AGAIN'}],[200,inventory],[200,quota],[200,routing])
  await vi.waitFor(()=>expect(button('付费验证并启用')).toBeTruthy())
  button('付费验证并启用').click()
  await vi.waitFor(()=>expect(text()).toContain('Birds fly.'))
  const inputs=(type:string)=>Array.from(document.querySelectorAll<HTMLInputElement>(`dialog input[type=${type}]`))
  inputs('radio')[1].click()
  inputs('checkbox').forEach(i=>i.click())
  const limit=document.querySelector<HTMLInputElement>('dialog input[inputmode=decimal]')!
  limit.value='3';limit.dispatchEvent(new Event('input'));await nextTick()
  let release!:()=>void
  req.mockImplementationOnce(()=>new Promise<Response>(resolve=>{
    release=()=>resolve(Response.json(fresh))
  }))
  button('重新核算').click();await nextTick()
  const confirm=button('确认付费验证并启用')
  if(mode!=='确认'){
    if(mode==='取消') button('取消').click()
    else document.querySelector('dialog')!.dispatchEvent(new Event('cancel',{cancelable:true}))
    await nextTick();expect(document.querySelector('dialog')).toBeNull()
    release();await new Promise(resolve=>setTimeout(resolve,0))
    expect(document.querySelector('dialog')).toBeNull()
    expect(req).toHaveBeenCalledTimes(7);return
  }
  expect([...inputs('radio'),...inputs('checkbox'),confirm].every(i=>i.disabled)).toBe(true)
  inputs('radio')[1].dispatchEvent(new Event('change'))
  release()
  await vi.waitFor(()=>expect(limit.value).toBe('3.000000'))
  expect(inputs('checkbox')).toHaveLength(1)
  expect(inputs('radio').map(i=>i.checked)).toEqual([true,false])
  expect(confirm.disabled).toBe(true)
  inputs('checkbox').forEach(i=>i.click());await nextTick()
  confirm.click();confirm.click()
  await vi.waitFor(()=>expect(text()).toMatch(/报价已失效.*刷新.*已验证版本/))
  expect(req).toHaveBeenNthCalledWith(8,'/api/admin/v1/profiles/activate',expect.objectContaining({body:new URLSearchParams({key:fresh.key,confirmMicros:'100',siteMicros:'3000000',policy:'INITIALIZE',overrides:'NONE',scope:'TRIAL'})}))
  expect(req).toHaveBeenCalledTimes(11)
  expect(document.querySelector('dialog')).toBeNull()
})
test('其他标签页已验证导致报价失效，提示刷新使用已验证版本，不发起付费',async()=>{
  history.replaceState(null,'','/manage/models')
  const req=mount(ready,modern,[200,inventory],[200,quota],[200,routing],[409,{error:'CHECK_AGAIN'}])
  await vi.waitFor(()=>expect(button('付费验证并启用')).toBeTruthy())
  button('付费验证并启用').click()
  await vi.waitFor(()=>expect(text()).toMatch(/其他标签页.*刷新.*已验证版本/))
  expect(document.querySelector('dialog')).toBeNull()
  expect(req).toHaveBeenCalledTimes(6)
})
test('首次启用默认仅本人，主动选择后才开放',async()=>{
  history.replaceState(null,'','/manage/models')
  const req=mount(ready,modern,[200,inventory],[200,quota],[200,routing],[200,quote],[409,{error:'CHECK_AGAIN'}],[200,inventory],[200,quota],[200,routing])
  await vi.waitFor(()=>expect(button('付费验证并启用')).toBeTruthy())
  button('付费验证并启用').click()
  await vi.waitFor(()=>expect(text()).toContain('Birds fly.'))
  const radios=document.querySelectorAll<HTMLInputElement>('dialog input[type=radio]')
  expect(radios[0].checked).toBe(true)
  radios[1].click();await nextTick();button('确认付费验证并启用').click()
  await vi.waitFor(()=>expect(text()).toMatch(/报价已失效.*刷新.*已验证版本/))
  expect(req).toHaveBeenNthCalledWith(7,'/api/admin/v1/profiles/activate',expect.objectContaining({body:new URLSearchParams({key:quote.key,confirmMicros:'100',siteMicros:'2000000',policy:'KEEP',overrides:'NONE',scope:'OPEN'})}))
})
test('切换时旧默认仍在线，验证后切换且保留原范围',async()=>{
  history.replaceState(null,'','/manage/models')
  const previous={...profile,id:2,version:7,verified:true,settings:{...profile.settings,model:'old'}}
  const active={...profile,verified:true}
  const assigned=(p:typeof profile)=>({...routing,selected:p===previous?[previous]:[p,previous],routes:{...routing.routes,model:p.version,chat:previous.version}})
  const open={...quota,scope:'OPEN',verified:true}
  const req=mount(ready,modern,[200,{...inventory,profiles:[previous,profile]}],[200,{...open,model:7}],[200,assigned(previous)],
    [200,{...quote,current:'OPEN',overrides:true,routes:assigned(previous).routes}],
    [200,{key:quote.key,id:3,version:8,model:'a',scope:'OPEN',micros:55}],
    [200,{...inventory,profiles:[previous,active]}],[200,{...open,model:8}],[200,assigned(active)])
  await vi.waitFor(()=>expect(text()).toContain('正在提供服务 · Alpha · v7'))
  button('付费验证并设为默认').click()
  await vi.waitFor(()=>expect(text()).toContain('Birds fly.'))
  expect(text()).toContain('正在提供服务 · Alpha · v7')
  expect(document.querySelector('dialog input[type=radio]')).toBeNull()
  expect(document.querySelector('dialog')!.textContent).toContain('开放范围、暂停状态和单独分配的模型不变。')
  button('确认付费验证并更换默认模型').click()
  expect(req).toHaveBeenNthCalledWith(7,'/api/admin/v1/profiles/activate',expect.objectContaining({body:new URLSearchParams({key:quote.key,confirmMicros:'100',siteMicros:'2000000',policy:'KEEP',overrides:'KEEP',scope:'KEEP'})}))
  await vi.waitFor(()=>expect(text()).toContain('正在提供服务 · Alpha · v8'))
  expect(text()).toContain('单独分配：追问（版本 7）')
  expect(text()).toContain('开放范围：所有已授权读者')
  expect(req).toHaveBeenCalledTimes(10)
})
test.each(['activate','trial'])('%s 付费后失权只保留通用费用提醒，刷新不重发',async path=>{
  const activate=path==='activate'
  history.replaceState(null,'',activate?'/manage/models':'/manage/test')
  const denied=[403,{stage:'FORBIDDEN',nextAction:'LOGOUT',csrfToken:'regular'}] as const
  const req=activate
    ?mount(ready,modern,[200,inventory],[200,quota],[200,routing],[200,quote],[401,{error:'private'}],signedOut,signedOut)
    :mount(ready,[200,inventory],[200,{key:quote.key,id:3,model:8,price:profile.priceVersion,maxMicros:100}],[403,{error:'private'}],denied,denied)
  const start=activate?'付费验证并启用':'检查配置（免费）'
  await vi.waitFor(()=>expect(button(start)).toBeTruthy())
  await vi.waitFor(()=>expect(button(start).disabled).toBe(false))
  button(start).click()
  await vi.waitFor(()=>expect(text()).toContain(activate?'Birds fly.':'配置检查通过'))
  if(!activate){
    const input=document.querySelector('textarea')!
    input.value='Private sentence.';input.dispatchEvent(new Event('input'));await nextTick()
    button('开始测试').click();await nextTick()
  }
  button(activate?'确认付费验证并启用':'确认付费测试').click()
  const gate=activate?'管理员登录':'无管理权限'
  await vi.waitFor(()=>expect(text()).toContain(gate))
  expect(text()).toMatch(/可能已计费.*先核对调用记录.*请勿重试/)
  expect(document.querySelector('nav,textarea,dialog,input[type=password],a[href="/manage/requests"]')).toBeNull()
  expect(document.body.innerHTML).not.toMatch(/private|Alpha|example.org/i)
  expect(document.body.innerHTML).not.toContain(quote.key)
  expect(leaving()).toBe(false)
  button('刷新').click();await nextTick()
  await vi.waitFor(()=>expect(text()).toContain(gate))
  expect(text()).toContain('可能已计费')
  expect(req).toHaveBeenCalledTimes(activate?9:6)
})
test('启用返回 TRIAL_CHARGED 明示已计费并阻止盲目重试',async()=>{
  history.replaceState(null,'','/manage/models')
  mount(ready,modern,[200,inventory],[200,quota],[200,routing],[200,quote],[409,{error:'TRIAL_CHARGED'}],[200,inventory],[200,quota],[200,routing])
  await vi.waitFor(()=>expect(button('付费验证并启用')).toBeTruthy())
  button('付费验证并启用').click()
  await vi.waitFor(()=>expect(text()).toContain('Birds fly.'))
  button('确认付费验证并启用').click()
  await vi.waitFor(()=>expect(text()).toMatch(/验证已计费.*先核对调用记录.*请勿重试/))
})
test('拒绝其他版本报价',async()=>{
  history.replaceState(null,'','/manage/test')
  mount(ready,[200,inventory],[200,{key:crypto.randomUUID(),id:3,model:7,price:profile.priceVersion,maxMicros:100}])
  await vi.waitFor(()=>expect(text()).toContain('Alpha'))
  Array.from(document.querySelectorAll('button')).find(b=>b.textContent==='检查配置（免费）')!.click()
  await vi.waitFor(()=>expect(text()).toContain('无法检查配置'))
  expect(text()).not.toContain('配置检查通过')
})

test.each([
  [401,'SIGN_IN_REQUIRED','LOGIN','使用 GitHub 登录'],
  [401,'SIGN_IN_REQUIRED','CONFIGURE_LOGIN','暂时无法登录'],
  [403,'FORBIDDEN','LOGOUT','无管理权限'],
  [403,'VERIFY_REQUIRED','VERIFY','连接异常'],
] as const)('%s %s %s 不读概览',async (status, stage, nextAction, label) => {
  const request = mount([status,{stage,nextAction,csrfToken:'test'}])
  await vi.waitFor(() => expect(text()).toContain(label))
  expect(request).toHaveBeenCalledTimes(1)
  expect(!!document.querySelector('form[method=post] input[name=_csrf]')).toBe(nextAction==='LOGIN')
  expect(text()).not.toMatch(/分钟|小时|配置|部署|Java|后端|数据库|预算|密钥/)
})

test('后台标题与环境标识分开显示，登录过期提示重新登录',async()=>{
  history.replaceState(null,'','/manage#login-expired')
  mount(signedOut)
  await vi.waitFor(()=>expect(text()).toContain('登录已过期，请重新登录。'))
  expect(document.querySelector('header strong')?.textContent).toBe('英语句法伴读 · 管理后台')
  expect(document.querySelector('header')?.textContent).toContain(`当前环境：${location.host}`)
})

test('普通账号直达模型页，说明退出范围，退出后只显示登录表单',async()=>{
  history.replaceState(null,'','/manage/models')
  const request=mount([403,{stage:'FORBIDDEN',nextAction:'LOGOUT',csrfToken:'regular'}],[200,{stage:'SIGN_IN_REQUIRED'}],signedOut)
  await vi.waitFor(()=>expect(text()).toContain('当前账号无管理权限'))
  expect(request).toHaveBeenCalledTimes(1)
  expect(text()).toContain('退出当前浏览器中的网页登录，不影响插件的登录状态。')
  expect(document.querySelector('input,form,a')).toBeNull()
  button('退出登录').click();await nextTick()
  expect(request).toHaveBeenCalledTimes(1)
  button('确认退出登录').click()
  await vi.waitFor(()=>expect(text()).toContain('使用 GitHub 登录'))
  expect(request).toHaveBeenNthCalledWith(2,'/api/admin/v1/logout',expect.objectContaining({method:'POST',headers:expect.objectContaining({'X-CSRF-TOKEN':'regular'})}))
  expect(request).toHaveBeenCalledTimes(3)
  expect(document.querySelector<HTMLInputElement>('form[action="/api/admin/v1/login"][method=post] input[name=_csrf]')?.value).toBe('guest')
  expect(document.querySelector('input[type=password],a')).toBeNull()
  expect(text()).not.toMatch(/退出|模型|密钥|预算/)
})

test('退出后回到登录，不重放', async () => {
  const request = mount(ready,[200,snapshot],[200,quota],[200,routing],[200,{stage:'SIGN_IN_REQUIRED'}],signedOut)
  await vi.waitFor(() => expect(request).toHaveBeenCalledTimes(4))
  button('退出登录').click();await nextTick()
  expect(document.querySelector('dialog')?.textContent).toMatch(/当前浏览器中的网页登录.*不影响插件/)
  button('取消').click();await nextTick()
  expect(request).toHaveBeenCalledTimes(4)
  button('退出登录').click();await nextTick()
  button('确认退出登录').click()
  await vi.waitFor(() => expect(text()).toContain('管理员登录'))
  expect(request).toHaveBeenCalledTimes(6)
  expect(request).toHaveBeenNthCalledWith(5,'/api/admin/v1/logout',expect.objectContaining({method:'POST',headers:expect.objectContaining({'X-CSRF-TOKEN':'fresh'})}))
})

test('精确金额与依赖故障；断网立即撤掉概览', async () => {
  mount(ready,[200,snapshot])
  await vi.waitFor(() => expect(text()).toContain('1.000001'))
  expect(text()).toContain('仅自己使用')
  expect(document.querySelector<HTMLInputElement>('input[name=scope]:checked')?.value).toBe('TRIAL')
  expect(text()).toContain('请检查 Redis 连接，恢复后刷新页面。')
  expect(text()).not.toMatch(/TRIAL|UNAVAILABLE|INCOMPATIBLE/)
  document.querySelector<HTMLButtonElement>('[aria-label="刷新"]')!.click()
  await vi.waitFor(() => expect(text()).toContain('连接'))
  expect(text()).not.toContain('1.000001')
})

test('管理员更换后旧试用范围不可用',async () => {
  mount(ready,[200,{...snapshot,scope:'TRIAL_UNAVAILABLE'}])
  await vi.waitFor(() => expect(text()).toContain('原试用范围不可用'))
  expect(text()).not.toMatch(/仅自己使用|所有已授权用户/)
})

test('概览读到过期则重查身份',async () => {
  mount(ready,[401,{stage:'SIGN_IN_REQUIRED'}],signedOut)
  await vi.waitFor(() => expect(text()).toContain('管理员登录'))
})

const over={...quota,scope:'OPEN',points:'1',chat:'1',model:2,site:'1.000000',used:'1.100000',pressure:'ALL',digest:false,redis:false}
test('超限且依赖故障仍可修改预算；冲突不重放',async()=>{
  history.replaceState(null,'','/manage/quota')
  const request=mount(ready,[200,over],[409,{}])
  await vi.waitFor(()=>expect(text()).toContain('超过预算'))
  const site=document.querySelector<HTMLInputElement>('input[inputmode=decimal]')!
  site.value='2';site.dispatchEvent(new Event('input'));await nextTick()
  document.querySelector('form')!.dispatchEvent(new Event('submit'))
  await vi.waitFor(()=>expect(text()).toContain('设置已变更，本次修改未保存。请刷新后核对。'))
  expect(request).toHaveBeenCalledTimes(3)
  expect(button('暂停服务')).toBeUndefined()
})
test('概览超限且依赖故障仍可暂停，回读失权卸载',async()=>{
  const request=mount(ready,[200,{...snapshot,scope:'OPEN'}],[200,over],[200,routing],[200,{saved:true}],[403,{}],signedOut)
  await vi.waitFor(()=>expect(text()).toContain('无法开启或切换范围'))
  const pause=Array.from(document.querySelectorAll('button')).find(b=>b.textContent==='暂停服务')
  expect(pause?.disabled).toBe(false)
  pause!.click()
  await vi.waitFor(()=>expect(text()).toContain('管理员登录'))
  expect(document.querySelector('nav, a[href="/account"]')).toBeNull()
  expect(request).toHaveBeenNthCalledWith(5,'/api/admin/v1/scope',expect.objectContaining({
    method:'POST',headers:expect.objectContaining({'X-CSRF-TOKEN':'fresh'}),body:new URLSearchParams({scope:'PAUSED'})
  }))
})

test('个人及追问各一分仍可申请，平台预算不足仍警告',async()=>{
  history.replaceState(null,'','/manage/quota')
  mount(ready,[200,{...quota,points:'1',chat:'1',model:8}],[200,{...routing,routes:{...routing.routes,model:8},selected:[profile]}],[200,inventory])
  await vi.waitFor(()=>expect(text()).toContain('保存设置'))
  expect(text()).not.toMatch(/积分不足|75 积分|追问上限/)
  expect(text()).toContain('余额可能为负')
  const site=document.querySelector<HTMLInputElement>('input[inputmode=decimal]')!
  site.value='0.15';site.dispatchEvent(new Event('input'));await nextTick()
  expect(text()).toContain('剩余平台预算不足以预留一次基础解析的费用。')
})

test('剩余金额恰好等于预留下界时不误报不足',async()=>{
  history.replaceState(null,'','/manage/quota')
  mount(ready,[200,{scope:'PAUSED',points:'75',chat:'70',version:'20261229',epoch:'5',model:2,
    site:'0.100000',used:'0.020000',reserved:'0.005000',pressure:'OPEN',limits:'1,2,3,4,5,6',minimum:'0.075000',minimumPoints:75,
    verified:false,tried:false,digest:true,redis:true,compatible:true}],
    [200,{version:'20261229',epoch:'5',routes:{model:0,core:0,detail:0,chat:0,correction:0},selected:[]}],[200,inventory])
  await vi.waitFor(()=>expect(text()).toContain('保存设置'))
  expect(text()).not.toContain('剩余平台预算不足')
})

function leaving(){
  return !window.dispatchEvent(new Event('beforeunload',{cancelable:true}))
}
test.each([['quota','input[inputmode=decimal]','3'],['test','textarea','Birds fly.'],['models','input[name=provider]','draft']])('%s 未保存时可取消离开、刷新和退出',async(path,selector,value)=>{
  history.replaceState(null,'','/manage/'+path)
  const req=path==='models'?mount(ready,[200,{...catalog,canInitialize:false}],[200,inventory]):mount(ready,[200,path==='quota'?over:inventory])
  await vi.waitFor(()=>expect(text()).toContain(path==='quota'?'超过预算':'Alpha'))
  expect(leaving()).toBe(false)
  const count=req.mock.calls.length
  const field=document.querySelector<HTMLInputElement>(selector)!
  field.value=value;field.dispatchEvent(new Event('input'));await nextTick()
  expect(leaving()).toBe(true)
  const links=document.querySelectorAll('nav a[href="/manage"],a[href="/account"]')
  expect(links).toHaveLength(2)
  for(const link of links){
    expect(link.dispatchEvent(new MouseEvent('click',{cancelable:true,bubbles:true}))).toBe(false)
    await nextTick()
    expect(button('确认离开')).toBeDefined()
    button('取消').click();await nextTick()
  }
  button('刷新').click();await nextTick()
  expect(button('确认刷新')).toBeDefined()
  button('取消').click();await nextTick()
  button('退出登录').click();await nextTick()
  expect(document.querySelector('dialog')?.textContent).toMatch(/未保存.*当前浏览器中的网页登录/)
  button('取消').click();await nextTick()
  expect(leaving()).toBe(true)
  expect(req).toHaveBeenCalledTimes(count)
  expect(field.isConnected).toBe(true)
  expect(field.value).toBe(value)
})
test('切换标签后旧退出确认失效，保留草稿直到确认刷新',async()=>{
  history.replaceState(null,'','/manage/quota')
  const req=mount(ready,[200,over],ready,signedOut)
  await vi.waitFor(()=>expect(text()).toContain('超过预算'))
  const field=document.querySelector<HTMLInputElement>('input[inputmode=decimal]')!
  field.value='3';field.dispatchEvent(new Event('input'));await nextTick()
  button('退出登录').click();await nextTick()
  const stale=button('确认退出登录')
  document.dispatchEvent(new Event('visibilitychange'))
  await nextTick()
  expect(button('确认退出登录')).toBeUndefined()
  stale.click();await nextTick()
  expect(req).toHaveBeenCalledTimes(3)
  expect(leaving()).toBe(true)
  button('刷新').click();await nextTick()
  button('确认刷新').click()
  await vi.waitFor(()=>expect(text()).toContain('管理员登录'))
  expect(leaving()).toBe(false)
  expect(req).toHaveBeenCalledTimes(4)
})
test('断网期间阻止有效预算提交，重连失权销毁草稿',async()=>{
  history.replaceState(null,'','/manage/quota')
  const req=mount(ready,[200,over],signedOut)
  await vi.waitFor(()=>expect(text()).toContain('超过预算'))
  const site=document.querySelector<HTMLInputElement>('input[inputmode=decimal]')!
  site.value='3';site.dispatchEvent(new Event('input'));await nextTick()
  expect(button('保存设置').disabled).toBe(false)
  button('退出登录').click();await nextTick()
  button('确认退出登录').click()
  window.dispatchEvent(new Event('offline'));await nextTick()
  expect(button('确认退出登录')).toBeUndefined()
  expect(site.isConnected).toBe(false)
  expect(leaving()).toBe(true)
  site.form!.dispatchEvent(new Event('submit'))
  button('退出登录').click()
  expect(req).toHaveBeenCalledTimes(2)
  window.dispatchEvent(new Event('online'))
  await vi.waitFor(()=>expect(text()).toContain('管理员登录'))
  expect(leaving()).toBe(false)
  expect(site.isConnected).toBe(false)
  expect(req).toHaveBeenCalledTimes(3)
})
test('断网撤下编辑器并清凭据，禁止提交，同授权重连恢复普通字段',async()=>{
  history.replaceState(null,'','/manage/models')
  const req=mount(ready,[200,{...catalog,canInitialize:false}],[200,inventory],[503,{}],ready)
  await vi.waitFor(()=>expect(text()).toContain('Alpha'))
  const field=document.querySelector<HTMLInputElement>('input[name=provider]')!
  const key=document.querySelector<HTMLInputElement>('input[type=password]')!
  field.value='draft';field.dispatchEvent(new Event('input'))
  key.value='temporary';key.dispatchEvent(new Event('input'))
  document.dispatchEvent(new Event('visibilitychange'))
  await vi.waitFor(()=>expect(text()).toContain('重新连接'))
  expect(text()).not.toContain('Alpha')
  expect(document.querySelector('nav,form')).toBeNull()
  expect(key.value).toBe('')
  key.form!.dispatchEvent(new Event('submit',{cancelable:true}))
  expect(req).toHaveBeenCalledTimes(4)
  button('重新连接').click()
  await vi.waitFor(()=>expect(text()).toContain('Alpha'))
  expect(document.querySelector<HTMLInputElement>('input[name=provider]')!.value).toBe('draft')
  expect(document.querySelector<HTMLInputElement>('input[type=password]')!.value).toBe('')
  expect(leaving()).toBe(true)
  expect(req).toHaveBeenCalledTimes(5)
})

test('断网提示检查网络，不提示登录过期',async()=>{
  mount(ready,[200,snapshot])
  await vi.waitFor(()=>expect(document.querySelector('nav')).not.toBeNull())
  window.dispatchEvent(new Event('offline'));await nextTick()
  expect(text()).toContain('请检查网络连接')
  expect(text()).not.toContain('登录已过期')
})

test('数据库错误不冒充登录失效', async () => {
  mount([503,{error:'DATABASE_UNAVAILABLE'}])
  await vi.waitFor(() => expect(text()).toContain('重新连接'))
  expect(text()).toContain('服务暂不可用')
  expect(text()).not.toMatch(/登录已过期|GitHub|今日|数据库|部署|后端/)
})

test('已确认管理员后保留概览故障诊断',async()=>{
  mount(ready,[503,{error:'DATABASE_UNAVAILABLE'}])
  await vi.waitFor(()=>expect(text()).toContain('数据库暂不可用'))
})
