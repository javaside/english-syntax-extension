// @vitest-environment jsdom
import {createApp,nextTick,type App} from 'vue'
import {afterEach,expect,test,vi} from 'vitest'
import Trial from './Trial.vue'

const settings={name:'备用',provider:'Example',model:'beta',baseUrl:'https://example.org',timeoutMs:1000,stream:true,thinking:'none',maxOutput:100,concurrency:1,currency:'CNY',exchangeRate:'1',inputPrice:'1',cachePrice:'1',outputPrice:'2'}
const profile={id:2,version:7,priceVersion:4,state:'ENABLED',verified:false,headerCount:0,settings}
const key='12345678-1234-4234-8234-123456789abc'
const quote={id:2,model:7,price:4,key,maxMicros:12000}
const button=(name:string)=>Array.from(document.querySelectorAll('button')).find(b=>b.textContent===name)!
const text=()=>document.body.textContent!
let app:App
async function setup(reply:()=>Response){
  const fetch=vi.fn(async (_url:string,_init:RequestInit)=>reply())
    .mockResolvedValueOnce(Response.json({writable:true,profiles:[{...profile,id:1,version:6,settings:{...settings,name:'当前'}},profile]}))
    .mockResolvedValueOnce(Response.json(quote))
  vi.stubGlobal('fetch',fetch)
  const dirty=vi.fn()
  app=createApp(Trial,{csrf:'csrf',onDirty:dirty});app.mount(document.body)
  await vi.waitFor(()=>expect(document.querySelectorAll('option')).toHaveLength(2))
  const select=document.querySelector('select')!
  select.value='7';select.dispatchEvent(new Event('change'));await nextTick()
  expect(text()).toMatch(/选择模型.*检查配置（免费）.*测试文本.*开始测试/)
  button('检查配置（免费）').click()
  await vi.waitFor(()=>expect(text()).toContain('配置检查通过'))
  expect(String(fetch.mock.calls[1][1].body)).toBe('id=2&version=7')
  expect(button('开始测试').disabled).toBe(true)
  const input=document.querySelector('textarea')!
  input.value='Birds';input.dispatchEvent(new Event('input'));await nextTick()
  return {fetch,dirty}
}
afterEach(()=>{app.unmount();vi.unstubAllGlobals()})

test('正常服务免费检查备用模型，取消不发送，明确确认才付费且不改默认或开放范围',async()=>{
  const result={sentences:[{sentenceId:'s0',components:[{startToken:0,endToken:0,role:'FRAGMENT_HEAD',translation:'鸟类'}]}]}
  const {fetch,dirty}=await setup(()=>Response.json({key,ms:50,micros:12,usage:{input:1,output:1},result}))
  expect(text()).not.toMatch(/暂停服务|上游|账本|降级/)
  expect(text()).toMatch(/配置检查通过.*未访问供应商.*本次预计最高费用：¥0\.012.*平台预算.*不是实际收费上限.*实际费用以供应商账单为准/)
  expect(text()).toMatch(/不.*默认模型.*开放范围/)
  expect(dirty).toHaveBeenCalledWith(true)
  button('开始测试').click();await nextTick()
  const dialog=document.querySelector('dialog')!
  for(const word of ['备用','Example',settings.baseUrl,'本次预计最高费用：¥0.012','不是实际收费上限','失败也可能计费','实际费用以供应商账单为准']) expect(dialog.textContent).toContain(word)
  button('取消').click();await nextTick()
  expect(fetch).toHaveBeenCalledTimes(2)
  button('开始测试').click();await nextTick()
  button('确认付费测试').click()
  await nextTick()
  expect(text()).toContain('正在测试模型')
  await vi.waitFor(()=>expect(text()).toContain('鸟类'))
  expect(text()).toMatch(/解析结果.*50 ms.*Token.*本次预计费用.*¥0\.000012.*实际费用以供应商账单为准/)
  expect(fetch).toHaveBeenCalledTimes(3)
  expect(fetch.mock.calls[2][0]).toBe('/api/admin/v1/profiles/trial')
  expect(String(fetch.mock.calls[2][1].body)).toBe(`key=${key}&text=Birds&confirmMicros=12000`)
  expect(document.querySelector('a[href="/manage/models"]')?.textContent).toContain('默认')
})

test('TRIAL_CHARGED 明示已计费，不按未知结果处理',async()=>{
  await setup(()=>Response.json({error:'TRIAL_CHARGED'},{status:409}))
  button('开始测试').click();await nextTick()
  button('确认付费测试').click()
  await vi.waitFor(()=>expect(text()).toMatch(/测试已计费.*先核对调用记录.*请勿重试/))
  expect(text()).not.toContain('可能已计费')
  expect(document.querySelector('a[href="/manage/requests"]')).toBeTruthy()
})

test.each([409,0])('付费结果不确定 %i 时先查记录，不自动重试',async status=>{
  const {fetch}=await setup(()=>{if(!status) throw Error();return Response.json({},{status})})
  button('开始测试').click();await nextTick()
  expect(document.querySelector('dialog')).toBeTruthy()
  button('确认付费测试').click()
  await vi.waitFor(()=>expect(text()).toMatch(/可能已计费.*先.*调用记录/))
  expect(document.querySelector('a[href="/manage/requests"]')).toBeTruthy()
  expect(button('开始测试').disabled).toBe(true)
  expect(fetch).toHaveBeenCalledTimes(3)
})
