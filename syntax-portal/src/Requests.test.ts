// @vitest-environment jsdom
import { createApp, nextTick, type App } from 'vue'
import { afterEach, expect, test, vi } from 'vitest'
import Requests from './Requests.vue'

const at = '2026-12-29T18:02:03Z'
const next = '1234567890123456:' + 'a'.repeat(64)
const attempt = { ordinal:1, at, result:'供应商限流，请稍后重试', denied:null, tokens:'100 / 20 / 3', cached:'10', meter:'UNKNOWN', yuan:'0.100000' }
const row = { at, number:'abcdef12', client:'CHROME', task:'CHAT', status:'USED', points:'3', held:'0', site:'0.200001', modelVersion:2, priceVersion:3, attempts:[attempt] }
let app: App
const text = () => document.body.textContent!
const button = (name:string) => Array.from(document.querySelectorAll('button')).find(b => b.textContent === name)!
function mount(...pages:unknown[]) {
  const fetch = vi.fn(async (_url:string, _init:RequestInit) => Response.json(pages.shift()))
  vi.stubGlobal('fetch', fetch)
  app = createApp(Requests)
  app.mount(document.body)
  return fetch
}
afterEach(() => { app.unmount(); vi.unstubAllGlobals() })

test('明确未发送且费用为零时不展示成估算', async () => {
  mount({items:[{...row,status:'RELEASED',points:'0',site:'0.000000',attempts:[{...attempt,result:'新诊断',outcome:'NOT_SENT',reason:'NOT_SENT',meter:'ESTIMATE',yuan:'0.000000'}]}],next:null})
  await vi.waitFor(() => expect(text()).toContain(row.number))
  button('查看详情').click()
  await nextTick()
  expect(document.querySelector('tbody')!.textContent).not.toContain('估算')
  expect(text()).toContain('未产生费用')
  expect(text()).not.toContain('已释放')
  expect(document.querySelector('[data-label="调用结果"]')?.textContent).toContain('未发送')
  expect(document.querySelector('[data-label="积分消耗"]')?.textContent).toContain('未扣分')
})

test('回调未到与调用失败分别展示；重试未发送不能抹掉首轮费用',async()=>{
  const second={...attempt,ordinal:2,outcome:'NOT_SENT',reason:null,meter:'ESTIMATE',yuan:'0.000000'}
  mount({next:null,items:[
    {...row,status:'DISPATCHED',attempts:[{...attempt,outcome:'AWAITING_CALLBACK',reason:null}]},
    {...row,status:'RELEASED',points:'0',attempts:[{...attempt,outcome:'UNVERIFIED',reason:'AUTH'}]},
    {...row,status:'RELEASED',points:'0',attempts:[attempt,second]}
  ]})
  await vi.waitFor(()=>expect(text()).toContain(row.number))
  const lines=Array.from(document.querySelectorAll('.summary'),tr=>tr.textContent)
  expect(lines[0]).toMatch(/等待回调.*积分尚未结算/)
  expect(lines[1]).toMatch(/调用失败.*未扣分.*待确认/)
  expect(lines[2]).toMatch(/重试未发送.*待确认/)
  expect(lines[2]).not.toContain('未产生费用')
})

test('旧中文诊断不能证明零费用；解析失败与积分扣款独立',async()=>{
  mount({items:[{...row,status:'RELEASED',site:'0.000000',attempts:[{...attempt,result:'未发送，请检查服务状态',meter:'ESTIMATE',yuan:'0.000000'}]},
    {...row,client:'ADMIN',trialValid:false}],next:null})
  await vi.waitFor(()=>expect(text()).toContain(row.number))
  expect(text()).not.toContain('未产生费用')
  expect(document.querySelectorAll('.summary')[1].textContent).toMatch(/校验失败.*已扣 3 积分/)
})

test('失败快捷筛选不拼 query，翻回首页仍使用已提交条件并恢复表单',async()=>{
  const first={items:[row],next}
  const fetch=mount(first,first,{items:[],next:null},first)
  await vi.waitFor(()=>expect(text()).toContain(row.number))
  button('只看失败').click();await nextTick()
  await vi.waitFor(()=>expect(text()).toContain('第 1 页'))
  const search=document.querySelector('input')!
  search.value='?草稿';search.dispatchEvent(new Event('input'));await nextTick()
  expect(text()).toContain('未应用')
  button('下一页').click()
  await vi.waitFor(()=>expect(text()).toContain('第 2 页'))
  expect(search.value).toBe('')
  button('上一页').click()
  await vi.waitFor(()=>expect(text()).toContain('第 1 页'))
  expect(button('上一页').disabled).toBe(true)
  for(const [url,init] of fetch.mock.calls.slice(1)) {
    expect(url).toBe('/api/admin/v1/requests')
    expect(init.headers).toMatchObject({'X-Status':'FAILED'})
  }
  expect(fetch.mock.calls[3][1].headers).not.toHaveProperty('X-Cursor')
})

test('全记录筛选通过 GET 请求头发送，下一页复用已提交条件，重置移除过滤头和游标', async () => {
  const page = {items:[row], next}
  const fetch = mount(page, {items:[{...row,number:'0123abcd'}], next}, {items:[{...row,number:'4567abcd'}], next:null}, page)
  await vi.waitFor(() => expect(text()).toContain(row.number))
  const empty = {Accept:'application/json'}
  expect(fetch.mock.calls[0][1].headers).toEqual(empty)
  function fill(name:string, value:string) {
    const field = document.querySelector<HTMLInputElement | HTMLSelectElement>(`[name=${name}]`)!
    field.value = value
    field.dispatchEvent(new Event(field.tagName === 'SELECT' ? 'change' : 'input'))
  }
  fill('search',' 模型 /A+ ')
  fill('task','CHAT')
  fill('status','USED')
  fill('since','12')
  button('筛选').click()
  await vi.waitFor(() => expect(text()).toContain('0123abcd'))
  const headers = {...empty, 'X-Search':encodeURIComponent('模型 /A+'), 'X-Task':'CHAT', 'X-Status':'USED', 'X-Since':'12'}
  expect(fetch).toHaveBeenNthCalledWith(2,'/api/admin/v1/requests',expect.objectContaining({method:'GET', headers}))
  fill('search','未提交')
  button('下一页').click()
  await vi.waitFor(() => expect(text()).toContain('4567abcd'))
  expect(fetch.mock.calls[2][1].headers).toEqual({...headers, 'X-Cursor':next})
  button('重置').click()
  await vi.waitFor(() => expect(fetch).toHaveBeenCalledTimes(4))
  expect(fetch.mock.calls[3][1].headers).toEqual(empty)
})

test('展示北京时间、脱敏用户与模型、结算耗时和分次费用，积分仅记一次', async () => {
  mount({next:null, items:[{...row,userRef:'0123456789ab',model:'模型 A',provider:'供应商 B',queueMs:0,elapsedMs:2150,
    attempts:[attempt,{...attempt, ordinal:2, result:'供应商已返回', meter:'ESTIMATE', yuan:'0.100001'}]}]})
  await vi.waitFor(() => expect(document.querySelector('tbody')).toBeTruthy())
  expect(document.querySelector('h1')?.textContent).toBe('调用记录')
  expect(document.querySelector('a')).toBeNull()
  expect(Array.from(document.querySelectorAll('th'), th=>th.textContent)).toEqual([
    '请求编号 / 记录时间','用户 / 客户端','使用功能 / 模型','调用结果','积分消耗','本次预算占用','操作'
  ])
  for (const value of ['2026-12-30 02:02:03','0123456789ab','模型 A','追问','已结算','¥0.200001','上限','待确认']) expect(document.querySelector('.summary')!.textContent).toContain(value)
  button('查看详情').click()
  await nextTick()
  for (const value of ['供应商 B','排队 0 ms','调用及结算耗时 2150 ms','从首次调用到结算完成','首次调用 · 供应商限流','第 1 次重试 · 供应商已返回','Token','100 / 20 / 3','估算 ¥0.100001']) expect(text()).toContain(value)
  expect(text().match(/已扣 3 积分/g)).toHaveLength(1)
  button('收起详情').click()
  await nextTick()
  expect(text()).not.toContain('100 / 20 / 3')
})

test('旧包及空字段兼容，预留不是实扣，不展示非标准诊断正文', async () => {
  mount({next:null, items:[{...row, status:'RESERVED', points:'0', held:'7', attempts:[]},
    {...row,number:'deadbeef',userRef:null,model:null,provider:null,queueMs:null,elapsedMs:null,attempts:[{...attempt,result:'sk-secret 模型正文'}]}]})
  await vi.waitFor(() => expect(text()).toContain('deadbeef'))
  expect(text()).toContain('积分尚未结算')
  expect(text()).toContain('预留 7 积分')
  expect(text()).not.toContain('未扣分')
  button('查看详情').click()
  await nextTick()
  expect(document.querySelector('.details')!.textContent).toContain('等待调用，尚无调用记录')
  expect(document.querySelector('.details')!.textContent).not.toMatch(/核对授权|失败/)
  document.querySelectorAll('tbody button')[1].dispatchEvent(new MouseEvent('click'))
  await nextTick()
  expect(text()).toContain('首次调用 · 原因未知')
  expect(text()).not.toMatch(/sk-secret|模型正文|null|undefined/)
})
