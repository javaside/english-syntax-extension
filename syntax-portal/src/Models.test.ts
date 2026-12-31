// @vitest-environment jsdom
import {createApp,h,nextTick,ref,type App} from 'vue'
import {afterEach,test,expect,vi} from 'vitest'
import Models from './Models.vue'
import ConfirmDialog from './ConfirmDialog.vue'

const settings={name:'Alpha',provider:'example',model:'a',baseUrl:'https://example.org',timeoutMs:45000,stream:true,thinking:'DEFAULT',maxOutput:512,concurrency:2,currency:'CNY',exchangeRate:'1',inputPrice:'2',cachePrice:'1',outputPrice:'8'}
const profile={id:3,version:8,priceVersion:10,state:'ENABLED',verified:false,headerCount:2,settings}
const old={...profile,id:2,version:7,verified:true,settings:{...settings,name:'Old'}}
const quota={scope:'PAUSED',points:'900',chat:'400',version:'1',epoch:'5',model:7,site:'2.000000',used:'0.100000',reserved:'0.000000',pressure:'OPEN',limits:'1,2,3,4,5,6',minimum:'0.075000',minimumPoints:75,verified:true,tried:false,digest:true,redis:true,compatible:true}
const key=crypto.randomUUID()
const get=<T extends HTMLElement=HTMLInputElement>(selector:string)=>document.querySelector<T>(selector)!
const button=(label:string)=>Array.from(document.querySelectorAll('button')).find(b=>b.textContent===label)!
const input=(el:HTMLInputElement,value:string)=>{el.value=value;el.dispatchEvent(new Event('input'))}
let app:App
async function mount({verified=false,model=7,chat=7,status=400,quoteModel=model}:{verified?:boolean,model?:number,chat?:number,status?:number,quoteModel?:number}={}){
  const routes={model,chat,detail:0,core:0,correction:0}
  const dirty=vi.fn(),confirm=vi.fn(()=>true)
  vi.stubGlobal('confirm',confirm)
  const posts:{path:string,body:string}[]=[]
  vi.stubGlobal('fetch',async(url:string,init:RequestInit)=>{
    const path=url.split('/v1/')[1]!
    if(init.body) posts.push({path,body:String(init.body)})
    if(path==='quota') return Response.json({...quota,model})
    if(path==='routes') return Response.json(init.body?{saved:true}:{epoch:'5',version:'1',routes,selected:model?[old]:[]})
    if(path==='profiles/quick-check') return Response.json({key,id:3,version:8,price:10,provider:'example',baseUrl:settings.baseUrl,model:'a',maxMicros:100,siteMicros:2000000,initialize:false,points:900,chat:400,limits:quota.limits,policy:'1',epoch:'5',current:'PAUSED',routes:{...routes,model:quoteModel},overrides:!!chat})
    if(path==='profiles/activate') return Response.json({key,id:3,version:8,model:'a',scope:model?'PAUSED':'OPEN',micros:5})
    if(init.body) return JSON.parse(String(init.body)).action==='models'?Response.json({models:['beta']}):Response.json({},{status})
    return Response.json({writable:true,profiles:[{...profile,verified},old]})
  })
  const grant=ref('test')
  const initial={initialization:'READY',canInitialize:false,writable:true} as const
  app=createApp(()=>h(Models,{initial:initial as InstanceType<typeof Models>['$props']['initial'],grantId:grant.value,csrf:'test',onDirty:dirty}))
  app.mount(document.body)
  await vi.waitFor(()=>expect(get('input[type=password]')?.disabled).toBe(false))
  return {posts,dirty,confirm,grant}
}
afterEach(()=>{app.unmount();vi.unstubAllGlobals()})

test('重复确认不替换原请求，主动取消和卸载均返回 false',async()=>{
  const visible=ref(true),dialog=ref<InstanceType<typeof ConfirmDialog>>()
  app=createApp(()=>visible.value?h(ConfirmDialog,{ref:dialog}):null)
  app.mount(document.body)
  const api=dialog.value!
  const options={title:'第一次',detail:'第一行\n第二行',label:'继续'}
  const first=api.ask(options)
  expect(await api.ask({...options,title:'第二次'})).toBe(false)
  expect(get('dialog h2').textContent).toBe('第一次')
  button('继续').click();expect(await first).toBe(true)
  const second=api.ask(options)
  api.cancel();expect(await second).toBe(false)
  const last=api.ask(options)
  await nextTick();visible.value=false
  expect(await last).toBe(false)
})

test('超时按秒编辑，空值、越界和不足一毫秒的增量不能提交',async()=>{
  const {posts}=await mount()
  const timeout=get('input[type=number]')
  expect(timeout.closest('label')?.textContent).toBe('请求超时时间（秒）')
  expect([timeout.value,timeout.min,timeout.max,timeout.step]).toEqual(['45','1','120','0.001'])
  for(const invalid of ['','0.999','120.001','1.0001']){
    input(timeout,invalid);await nextTick()
    get('form').dispatchEvent(new Event('submit'))
    expect(posts).toHaveLength(0)
  }
  input(timeout,'1.001');await nextTick();button('保存配置').click()
  expect(JSON.parse(posts[0]!.body).timeoutMs).toBe(1001)
  await vi.waitFor(()=>expect(document.body.textContent).toContain('保存失败'))
})

test('确认期间草稿再次修改，不丢弃新内容',async()=>{
  await mount()
  const field=get('input[name=provider]')
  input(field,'first');await nextTick()
  button('添加模型').click();await nextTick()
  input(field,'second');get('dialog .danger').click();await nextTick();await nextTick()
  expect(get('input[name=provider]').value).toBe('second')
})
test('取消新增不丢稿，确认后销毁旧密码框',async()=>{
  const {dirty,confirm}=await mount()
  const field=get('[type=password]');input(field,'fixture-private-1234');await nextTick()
  expect(dirty).toHaveBeenLastCalledWith(true)
  button('添加模型').click();await nextTick();await nextTick()
  expect(confirm).not.toHaveBeenCalled()
  expect(document.activeElement).toBe(get('dialog button[autofocus]'))
  expect(get('dialog .danger').textContent).toBe('放弃修改')
  get('dialog button[autofocus]').click();await nextTick();await nextTick()
  expect(field.isConnected).toBe(true);expect(field.value).toBe('fixture-private-1234')
  button('添加模型').click();await nextTick()
  get('dialog .danger').click();await nextTick();await nextTick()
  expect(field.value).toBe('');expect(dirty).toHaveBeenLastCalledWith(false)
  expect(Array.from(document.querySelectorAll<HTMLDetailsElement>('form details')).map(d=>d.open)).toEqual([false,true])
})
test('更改凭据使目录失效，添加再移除请求头不沿用清空指令，400 保留输入',async()=>{
  const {posts}=await mount()
  button('获取可用模型').click();await nextTick();button('确认发送').click()
  await vi.waitFor(()=>expect(document.body.textContent).toContain('beta'))
  const field=get('[type=password]');input(field,'fixture-private-1234');await nextTick()
  expect(document.body.textContent).not.toContain('beta')
  get('form details input[type=checkbox]').click();button('添加请求头').click();await nextTick();button('移除末项').click();await nextTick()
  get('form').dispatchEvent(new Event('submit'))
  await vi.waitFor(()=>expect(document.body.textContent).toContain('保存失败'))
  expect(JSON.parse(posts[1]!.body)).not.toHaveProperty('headers');expect(field.value).toBe('fixture-private-1234')
})
test('更改供应商后保存前重新确认凭据接收方',async()=>{
  const {posts}=await mount()
  input(get('[type=password]'),'fixture-private-1234')
  input(get('input[name=provider]'),'changed');await nextTick()
  get('form').dispatchEvent(new Event('submit'));await nextTick()
  expect(posts.length).toBe(0)
  expect(get('dialog').textContent).toContain('changed')
})
test.each([401,403,409])('失权或冲突 %i 不恢复凭据',async status=>{
  await mount({status})
  const field=get('[type=password]');input(field,'fixture-private-1234')
  get('form').dispatchEvent(new Event('submit'))
  await vi.waitFor(()=>expect(field.disabled).toBe(true))
  expect(field.value).toBe('')
})
test('首存须明确备份，初始化后 400 可原地修正且不再次发钥',async()=>{
  const posts:string[]=[]
  vi.stubGlobal('fetch',async(url:string,init:RequestInit)=>{
    if(!init.body) return Response.json({writable:false,profiles:[]})
    posts.push(url.split('/v1/')[1]!)
    return url.endsWith('/initialize')?Response.json({restart:false}):Response.json({},{status:400})
  })
  app=createApp(Models,{initial:{initialization:'CONFIRM_UNUSED',canInitialize:true,writable:false,version:0,updatedAt:null},grantId:'test',csrf:'test'})
  app.mount(document.body)
  await vi.waitFor(()=>expect(get('[type=password]').disabled).toBe(false))
  for(const [label,value] of Object.entries({'显示名称':'First','模型供应商':'example','API 地址':settings.baseUrl,'模型名称':'a','输入单价':'1','输出单价':'2','API Key':'fixture-private-1234'})){
    input(Array.from(document.querySelectorAll('form label')).find(el=>el.textContent===label)!.querySelector('input')!,value)
  }
  await nextTick();get('form').dispatchEvent(new Event('submit'));await nextTick()
  expect(get('dialog').textContent).toContain('未发过主密钥或计费密钥')
  expect(get('dialog .primary').disabled).toBe(true);expect(posts).toEqual([])
  get('dialog input').click();await nextTick();get('dialog .primary').click()
  await vi.waitFor(()=>expect(document.body.textContent).toContain('保存失败'))
  expect(get('[type=password]').value).toBe('fixture-private-1234')
  get('form').dispatchEvent(new Event('submit'))
  expect(posts).toEqual(['models/initialize','profiles','profiles'])
})
test('报价期间默认模型变化不降级为首次开放',async()=>{
  await mount({quoteModel:0})
  button('付费验证并设为默认').click()
  await vi.waitFor(()=>expect(!!get('dialog') || !!get('[role=alert]')).toBe(true))
  expect(!!get('dialog')).toBe(false)
})
test('已验证只发布默认，不重新计费',async()=>{
  const {posts,confirm}=await mount({verified:true})
  expect(document.body.textContent).toContain('保存后只影响新请求')
  expect(document.body.textContent).not.toContain('重新授权')
  button('设为默认').click();await nextTick()
  expect(confirm).not.toHaveBeenCalled()
  expect(get('dialog').textContent).toContain('保留单独分配')
  expect(get('dialog').textContent).toContain('追问：Old')
  get('dialog').dispatchEvent(new Event('cancel',{cancelable:true}));await nextTick()
  expect(posts).toEqual([])
  button('设为默认').click();await nextTick()
  button('确认设为默认').click();await nextTick()
  expect(posts).toEqual([{path:'routes',body:expect.any(String)}])
  expect(Object.fromEntries(new URLSearchParams(posts[0]!.body))).toEqual({model:'8',chat:'7',core:'0',detail:'0',correction:'0',version:'1',epoch:'5',confirm:'ROUTE'})
})
test('确认期间权限变化使旧确认失效',async()=>{
  const {posts,grant}=await mount({verified:true})
  button('设为默认').click();await nextTick()
  const accept=button('确认设为默认')
  grant.value='';accept.click();await nextTick();await nextTick()
  expect(get('dialog')).toBeNull();expect(posts).toEqual([])
})
test('等待确认时分配发生变化，不提交未经确认的选择',async()=>{
  const {posts}=await mount({verified:true})
  const select=get<HTMLSelectElement>('select[aria-label="追问"]')
  select.value='8';select.dispatchEvent(new Event('change'));await nextTick()
  button('保存模型分配').click();await nextTick()
  select.value='0';select.dispatchEvent(new Event('change'))
  button('确认保存分配').click();await nextTick()
  expect(posts).toEqual([])
})
test('高级任务可单独发布并报告草稿',async()=>{
  const {posts,dirty}=await mount({verified:true})
  const select=get<HTMLSelectElement>('details select[aria-label="追问"]')
  expect(select?.closest('details')?.open).toBe(false)
  select.value='8';select.dispatchEvent(new Event('change'));await nextTick()
  expect(dirty).toHaveBeenLastCalledWith(true)
  button('保存模型分配').click();await nextTick()
  expect(posts).toEqual([])
  button('确认保存分配').click();await nextTick()
  expect(new URLSearchParams(posts[0]!.body).get('chat')).toBe('8')
  await vi.waitFor(()=>expect(dirty).toHaveBeenLastCalledWith(false))
})
test.each([[7,7,'KEEP','KEEP'],[7,0,'KEEP','NONE'],[0,0,'OPEN','NONE']] as const)('付费确认 model=%i chat=%i',async(model,chat,scope,overrides)=>{
  const {posts}=await mount({model,chat})
  button(model?'付费验证并设为默认':'付费验证并启用').click()
  await vi.waitFor(()=>expect(get('dialog')).toBeTruthy())
  expect(get('dialog').textContent).toContain('「Birds fly.」')
  expect(document.body.textContent).toContain('平台预算 ¥2.00 · 已用 ¥0.10 · 待结算 ¥0.00')
  expect(get('dialog').textContent).toContain('每日追问积分上限为 400 积分')
  expect(get('dialog').textContent).toContain('账号 / IP / 平台')
  expect(get('dialog').textContent).toContain('预计验证费用')
  expect(get('dialog strong').textContent).toContain('¥')
  expect(get('dialog').textContent).not.toContain('验证最多')
  if(model){
    expect(get('dialog').textContent).toContain('暂停状态')
    expect(get('dialog').textContent).not.toContain('重新授权')
    expect(get('dialog input')).toBeNull()
    if(chat) expect(get('dialog').textContent).toContain('追问（版本 7）')
  }
  else {document.querySelectorAll<HTMLInputElement>('dialog [type=radio]')[1]!.click();await nextTick()}
  get('dialog .primary').click()
  expect(Object.fromEntries(new URLSearchParams(posts[1]!.body))).toMatchObject({scope,overrides})
  await vi.waitFor(()=>expect(document.body.textContent).toMatch(/验证费用 ¥[\d.]+。开放范围：/))
})
