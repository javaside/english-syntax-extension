// @vitest-environment jsdom
import { createApp, nextTick, type App } from 'vue'
import { afterEach, expect, test, vi } from 'vitest'
import Dashboard from './Dashboard.vue'
import Quota from './Quota.vue'
import { diagnosis } from './display'

const api = vi.hoisted(() => ({policy:vi.fn(), routes:vi.fn(), change:vi.fn(), profiles:vi.fn()}))
vi.mock('./api', async original => ({...await original<typeof import('./api')>(), ...api}))
const budget={used:'0.020000',reserved:'0.005000',limit:'0.100000',unit:'CNY'}
const policy={...budget,site:budget.limit,scope:'TRIAL',version:'2',epoch:'3',model:4,minimum:'0.075000',pressure:'OPEN',points:'10',chat:'5',limits:'1,2,3,4,5,6',redis:true,digest:true,compatible:true,verified:true,tried:false}
const data={scope:'TRIAL',availability:'AVAILABLE',nextAction:'SET_SCOPE',budget,checks:{database:'AVAILABLE',redis:'AVAILABLE',ledger:'CONFIGURED',policy:'CONFIGURED',limits:'CONFIGURED',model:'CONFIGURED',trial:'VERIFIED'}}
const routing={version:'2',epoch:'3',routes:{model:4,core:0,detail:0,chat:0,correction:0},selected:[{version:4,verified:true,state:'ENABLED',headerCount:-1,settings:{name:'主模型',model:'alpha',provider:'example',baseUrl:'https://example.org'}}]}
let app:App|undefined
const text=()=>document.body.textContent!
const get=(selector:string)=>document.querySelector<HTMLInputElement>(selector)!
const dialog='[role=dialog], [role=alertdialog], dialog'
async function answer(label:string,...details:string[]){
  await nextTick()
  const box=get(dialog)
  expect(box).toBeTruthy()
  for(const detail of details) expect(box.textContent).toContain(detail)
  const button=Array.from(box.querySelectorAll('button')).find(b=>b.textContent?.trim()===label)
  expect(button).toBeTruthy()
  button!.click()
  await nextTick();await nextTick()
}
async function dashboard(overrides={}, extra={}) {
  api.policy.mockResolvedValue({...policy,...overrides})
  api.routes.mockResolvedValue(routing)
  api.change.mockResolvedValue('saved')
  vi.stubGlobal('confirm',vi.fn(()=>false))
  app=createApp(Dashboard,{csrf:'token',data:{...data,...extra}})
  app.mount(document.body)
  await vi.waitFor(()=>expect(text()).toContain('alpha'))
}
function unmount(){app?.unmount();app=undefined}
afterEach(()=>{unmount();vi.unstubAllGlobals();vi.resetAllMocks()})

test('确认后立即失权卸载，不执行旧会话操作',async()=>{
  await dashboard()
  get('[data-action=emergency]').click();await nextTick()
  const button=Array.from(get(dialog).querySelectorAll('button')).find(b=>b.textContent?.trim()==='确认紧急停止')!
  button.click()
  unmount()
  await nextTick()
  expect(api.change).not.toHaveBeenCalled()
})

test('预算包含占用，健康默认折叠，缺统计不显示零值或设备承诺',async()=>{
  await dashboard()
  expect(document.querySelector('progress')?.value).toBe(25)
  for(const label of ['平台预算','待结算','¥0.075','¥0.10','预算使用率','系统状态','服务管理','开放范围','仅自己使用','所有已授权用户','危险操作']) expect(text()).toContain(label)
  expect(text()).not.toMatch(/本人插件|当前可使用解析服务/)
  expect(text()).toContain('暂无统计数据')
  expect(document.querySelector('details')?.open).toBe(false)
})
test('测试失败展开，异常使用北京时间',async()=>{
  await dashboard({}, {checks:{...data.checks,trial:'FAILED'},stats:{users:3,calls:12,success:11,failures:1,points:'12345',running:2,waiting:1,recent:[{at:'2026-12-29T18:02:03Z',number:'abcde123',task:'CHAT',result:'上游限流'}]}})
  expect(document.querySelector('details')?.open).toBe(true)
  for(const value of ['测试失败','12345','abcde123','02:02:03','追问','今日使用情况','北京时间 08:00 起','不含管理测试','请求数不等于实际调用次数','当前快照','最近 5 条失败']) expect(text()).toContain(value)
  expect(get('.incident span:last-child').textContent).toBe(diagnosis('上游限流'))
})
test('临界预算可直接扩大范围，取消回滚单选，确认携带版本',async()=>{
  await dashboard()
  get('[value=OPEN]').click();await nextTick()
  expect(window.confirm).not.toHaveBeenCalled()
  expect(get('[value=TRIAL]').checked).toBe(true)
  await answer('取消','所有已授权用户','费用','平台承担','¥0.10','主模型 · v4','example','https://example.org')
  expect(api.change).not.toHaveBeenCalled()
  expect(get('[value=TRIAL]').checked).toBe(true)
  get('[value=OPEN]').click()
  await answer('确认开放')
  expect(api.change).toHaveBeenCalledWith('scope','token',{scope:'OPEN',confirm:'OPEN',version:'2',epoch:'3',model:'4'})
})
test.each(['OPEN',undefined])('恢复上次范围 %s',async savedScope=>{
  await dashboard({scope:'PAUSED',savedScope})
  get('[data-action=resume]').click()
  get('[data-action=resume]').click()
  expect(api.change).not.toHaveBeenCalled()
  await answer('确认恢复',savedScope?'所有已授权用户':'仅自己使用','费用','¥0.10')
  expect(api.change).toHaveBeenCalledTimes(1)
  expect(api.change).toHaveBeenCalledWith('scope','token',expect.objectContaining({scope:savedScope??'TRIAL'}))
})
test('收窄范围无需确认，冲突后不重放，仍可暂停',async()=>{
  await dashboard({scope:'OPEN'})
  api.change.mockResolvedValueOnce('conflict')
  get('[value=TRIAL]').click()
  await vi.waitFor(()=>expect(text()).toContain('设置已变更'))
  expect(confirm).not.toHaveBeenCalled()
  expect(get('[value=OPEN]').checked).toBe(true)
  get('[value=TRIAL]').click()
  expect(api.change).toHaveBeenCalledTimes(1)
  get('[data-action=pause]').click()
  expect(api.change).toHaveBeenLastCalledWith('scope','token',{scope:'PAUSED'})
})
test('路由版本不一致不可恢复',async()=>{
  api.routes.mockResolvedValueOnce({...routing,epoch:'5'})
  api.policy.mockResolvedValue({...policy,scope:'PAUSED'})
  app=createApp(Dashboard,{csrf:'token',data});app.mount(document.body)
  await vi.waitFor(()=>expect(text()).toContain('无法核对最新服务状态'))
  expect(get('[data-action=resume]').disabled).toBe(true)
})
test('已生效旧版按发布快照恢复，不依赖最新草稿、头数量或本人试用记录',async()=>{
  await dashboard({scope:'PAUSED'},{availability:'PAUSED'})
  expect(api.profiles).not.toHaveBeenCalled()
  expect(get('[data-action=resume]').disabled).toBe(false)
  get('[data-action=resume]').click()
  await answer('确认恢复','主模型 · v4')
  expect(api.change).toHaveBeenCalledWith('scope','token',expect.objectContaining({model:'4'}))
})
test.each([
  [{verified:false},'模型凭据'],[{digest:false},'计费密钥'],[{redis:false},'Redis'],
  [{limits:null},'限流'],[{used:'0.020001'},'预算不足'],[{model:5},'默认模型']
] as const)('服务条件不满足时阻止恢复：%j',async(overrides,message)=>{
  await dashboard({scope:'PAUSED',...overrides})
  expect(document.querySelector('[aria-label="服务管理"] [role=alert]')?.textContent).toContain(message)
  expect(get('[data-action=resume]').disabled).toBe(true)
  get('[data-action=resume]').click()
  expect(api.change).not.toHaveBeenCalled()
})
test.each([null,{verified:false},{state:'DISABLED'}])('任务路由缺失、未验证或停用不得切换：%j',async patch=>{
  const selected=[...routing.selected]
  if(patch) selected.push({...selected[0],version:6,...patch})
  api.routes.mockResolvedValueOnce({...routing,routes:{...routing.routes,chat:6},selected})
  await dashboard()
  expect(get('[value=OPEN]').disabled).toBe(true)
  expect(text()).toContain('任务分配')
})
test('服务未配置不可切换，仍允许暂停',async()=>{
  await dashboard({},{availability:'NOT_CONFIGURED'})
  expect(get('[value=OPEN]').disabled).toBe(true)
  expect(get('[data-action=pause]').disabled).toBe(false)
})
test('Redis 故障仍可暂停',async()=>{
  await dashboard({redis:false})
  expect(get('[value=OPEN]').disabled).toBe(true)
  get('[data-action=pause]').click()
  expect(api.change).toHaveBeenCalledWith('scope','token',{scope:'PAUSED'})
})
test('紧急全停确认与解除不恢复',async()=>{
  await dashboard()
  get('[data-action=emergency]').click()
  await answer('取消')
  expect(api.change).not.toHaveBeenCalled()
  api.policy.mockResolvedValue({...policy,scope:'EMERGENCY'})
  get('[data-action=emergency]').click()
  await answer('确认紧急停止','学习请求','付费模型测试','已发送的请求仍可能产生费用')
  expect(api.change).toHaveBeenCalledWith('scope','token',{scope:'EMERGENCY'})
  await vi.waitFor(()=>expect(get('[data-action=reset]')).toBeTruthy())
  expect(get('[data-action=reset]').textContent).toBe('解除紧急停止')
  expect(text()).toContain('已发送的请求仍可能产生费用')
  expect(text()).not.toMatch(/仍允许付费模型测试|仍可测试/)
  expect(text()).toContain('模型测试均已停止')
  get('[data-action=reset]').click()
  expect(api.change).toHaveBeenCalledTimes(1)
  await answer('确认解除','学习请求仍保持暂停','模型测试可再次产生费用')
  expect(api.change).toHaveBeenLastCalledWith('scope','token',{scope:'RESET',confirm:'RESET',epoch:'3'})
})
test.each([['WARN','0.075000','80%'],['PRELOAD','0.085000','90%']])('预算提示含待结算，达到 %s 时显示对应百分比',async(pressure,used,threshold)=>{
  api.policy.mockResolvedValue({...policy,pressure,used,site:'0.099999',minimum:'0.001000'})
  app=createApp(Quota,{csrf:'token'});app.mount(document.body)
  await vi.waitFor(()=>expect(text()).toContain(`达到 ${threshold}`))
  const input=get('[inputmode=decimal]')
  input.value='0.100000';input.dispatchEvent(new Event('input'));await nextTick()
  expect(get('form [role=alert]').textContent).toContain(`达到 ${threshold}`)
  input.value='0.100001';input.dispatchEvent(new Event('input'));await nextTick()
  expect(get('form [role=alert]')?.textContent??'').not.toContain(threshold)
})
test('未保存的预算仅预告保存后的影响',async()=>{
  api.policy.mockResolvedValue(policy)
  app=createApp(Quota,{csrf:'token'});app.mount(document.body)
  await vi.waitFor(()=>expect(get('form input')).toBeTruthy())
  for(const label of ['个人积分','每日追问积分上限','计入每日积分总额','每日费用上限（元）','每分钟最大请求数','最大并发请求数','每位用户','每个 IP 地址','整个平台','保存设置','¥0.005']) expect(text()).toContain(label)
  const input=get('[inputmode=decimal]')
  for(const value of ['0.09','0.02']){
    input.value=value;input.dispatchEvent(new Event('input'));await nextTick()
    expect(get('form [role=alert]').textContent).toMatch(/^保存后/)
  }
})
test('模型缺失且 Redis 不可用时不承诺可保存',async()=>{
  api.policy.mockResolvedValue({...policy,model:0,redis:false})
  app=createApp(Quota,{csrf:'token'});app.mount(document.body)
  await vi.waitFor(()=>expect(text()).toContain('Redis'))
  expect(get('form')).toBeNull()
  expect(text()).not.toContain('仍可保存')
})
test.each(['saved','conflict','expired'])('预算只读策略，编辑通知与防重放 %s',async result=>{
  const dirty=vi.fn(),expired=vi.fn()
  api.policy.mockResolvedValueOnce(policy).mockResolvedValue({...policy,points:'11'})
  api.change.mockResolvedValue(result)
  app=createApp(Quota,{csrf:'token',onDirty:dirty,onExpired:expired});app.mount(document.body)
  await vi.waitFor(()=>expect(get('form input')).toBeTruthy())
  expect(api.routes).not.toHaveBeenCalled();expect(api.profiles).not.toHaveBeenCalled()
  expect(text()).not.toMatch(/暂停服务|任务分配|不足一次基础解析/)
  const input=get('form input');input.value='11';input.dispatchEvent(new Event('input'));await nextTick()
  expect(dirty).toHaveBeenLastCalledWith(true)
  const submit=()=>document.querySelector('form')!.dispatchEvent(new Event('submit'))
  submit();submit()
  await vi.waitFor(()=>expect(get('form button').disabled).toBe(true))
  expect(api.change).toHaveBeenCalledTimes(1)
  if(result==='saved') expect(dirty).toHaveBeenLastCalledWith(false)
  if(result==='expired') expect(expired).toHaveBeenCalled()
  if(result==='conflict') {expect(text()).toContain('设置已变更');submit();expect(api.change).toHaveBeenCalledTimes(1)}
})
