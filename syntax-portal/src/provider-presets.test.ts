// @vitest-environment jsdom
import {createApp,nextTick,type App} from 'vue'
import {test,expect,vi,afterEach} from 'vitest'
import ProfileEditor from './ProfileEditor.vue'
import {presets} from './provider-presets'
import {referencePrice} from './model-prices'

test('目录精确匹配 79 项，67 项付费价，未知缓存按输入价估算',()=>{
  const references=presets.flatMap(p=>p.models.map(model=>{
    const item=referencePrice(p.provider,p.baseUrl,model)!
    expect(item.currency).toBe(p.currency)
    expect(new URL(item.source).protocol).toBe('https:')
    expect(referencePrice(p.provider,p.baseUrl+'/proxy',model)).toBeUndefined()
    if(item.prices){
      const {inputPrice,cachePrice,outputPrice}=item.prices
      expect(+inputPrice).toBeGreaterThan(0)
      expect(+outputPrice).toBeGreaterThan(0)
      expect(+cachePrice).toBeLessThanOrEqual(+inputPrice)
      if(item.note.includes('暂按输入单价')) expect(cachePrice).toBe(inputPrice)
    } else expect(item.note).not.toBe('')
    return item
  }))
  expect(references).toHaveLength(79)
  expect(references.filter(item=>item.prices)).toHaveLength(67)
})
import type {Profile} from './api'

let app:App
const confirm=vi.fn(()=>true)
function mount(locked=false,profile?:Profile){
  vi.stubGlobal('confirm',confirm.mockClear())
  vi.stubGlobal('fetch',vi.fn())
  app=createApp(ProfileEditor,{locked,profile,csrf:'test',pending:false})
  const root=document.createElement('div')
  const {draft}=app.mount(root) as unknown as {draft:Profile['settings']}
  const select=root.querySelector<HTMLSelectElement>('select[name=providerPreset]')!
  expect(select).not.toBeNull()
  async function choose(id:string){
    select.value=id
    select.dispatchEvent(new Event('change'))
    await nextTick()
  }
  const button=(name:string)=>Array.from(root.querySelectorAll('button')).find(b=>b.textContent===name)
  return {root,draft,select,choose,button}
}
afterEach(()=>{app?.unmount();vi.unstubAllGlobals()})

test('智谱阶梯、免费、未知和自定义地址分别处理，不跨地址搬用自动价格', async()=>{
  const {draft,root,choose}=mount()
  await choose('zhipu')
  expect(draft).toMatchObject({inputPrice:'8',cachePrice:'2',outputPrice:'28'})
  draft.model='glm-4.7';await nextTick()
  expect(draft).toMatchObject({inputPrice:'4',cachePrice:'0.8',outputPrice:'16'})
  expect(root.textContent).toContain('阶梯')
  draft.model='glm-4.7-flash';await nextTick()
  expect(draft.inputPrice).toBe('')
  expect(root.textContent).toContain('免费模型')
  draft.model='glm-4.6';await nextTick()
  expect(root.textContent).toContain('未核实')
  draft.model='glm-5';draft.baseUrl+='-other';await nextTick()
  expect(draft.inputPrice).toBe('')
  expect(fetch).not.toHaveBeenCalled()
})

test('已有智谱 Coding 配置显示手动入口，保留套餐价格直到主动恢复',async()=>{
  const baseUrl='https://open.bigmodel.cn/api/coding/paas/v4'
  const settings={provider:'智谱',baseUrl,name:'自用',model:'glm-5.4',currency:'CNY',exchangeRate:'1',inputPrice:'1',cachePrice:'0.2',outputPrice:'3',thinking:'DEFAULT',stream:true,timeoutMs:45000,maxOutput:512,concurrency:2}
  const {draft,root,button}=mount(false,{settings,id:2,version:2,priceVersion:2,verified:true,state:'ENABLED',headerCount:0})
  expect(draft).toEqual(settings)
  expect(root.textContent).toContain('不代表套餐实际费用')
  button('恢复官方参考价')!.click();await nextTick()
  expect(draft).toMatchObject({baseUrl,inputPrice:'8',cachePrice:'2',outputPrice:'28'})
  draft.model='glm-5';await nextTick()
  expect(draft.inputPrice).toBe('')
  expect(button('恢复官方参考价')).toBeDefined()
  draft.baseUrl=baseUrl+'/proxy';await nextTick()
  expect(button('恢复官方参考价')).toBeUndefined()
  expect(fetch).not.toHaveBeenCalled()
})

test('编辑已有智谱配置不覆盖价格，恢复参考价不发送请求',async()=>{
  const settings={provider:'智谱',baseUrl:'https://open.bigmodel.cn/api/paas/v4/',name:'自用',model:'glm-5',currency:'CNY',exchangeRate:'1',inputPrice:'4',cachePrice:'1',outputPrice:'18',thinking:'DEFAULT',stream:true,timeoutMs:45000,maxOutput:512,concurrency:2}
  const {draft,button}=mount(false,{settings,id:4,version:1,priceVersion:1,verified:true,state:'ENABLED',headerCount:0})
  expect(draft).toEqual(settings)
  button('恢复官方参考价')!.click();await nextTick()
  expect(draft).toMatchObject({inputPrice:'6',cachePrice:'1.5',outputPrice:'22'})
  draft.outputPrice='20';draft.name='改名';await nextTick()
  expect(draft.outputPrice).toBe('20')
  expect(settings.outputPrice).toBe('18')
  expect(fetch).not.toHaveBeenCalled()
})

test('每个供应商都有独立的离线分组，切换不串型号、不发请求',async()=>{
  const {choose,root,draft}=mount(true)
  const counts={deepseek:2,bailian:14,zhipu:15,moonshot:4,siliconflow:7,openai:15,gemini:7,mistral:5,groq:3,openrouter:7}
  for(const [id,count] of Object.entries(counts)){
    await choose(id)
    const options=Array.from(root.querySelectorAll<HTMLOptionElement>('[name=modelPreset] optgroup option'),o=>o.value)
    expect(options,id).toHaveLength(count)
    expect(new Set(options).size,id).toBe(count)
    expect(draft.model,id).toBe(options[0])
    expect(root.querySelector('dialog[open]')).toBeNull()
  }
  expect(fetch).not.toHaveBeenCalled()
})

test('缺密钥可离线选择两组预设、点建议或手填；Gemini 默认快速模型',async()=>{
  const {select,choose,draft,button,root}=mount(true)
  expect(select.matches(':disabled')).toBe(false)
  expect(Array.from(select.querySelectorAll('optgroup'),g=>[g.label,g.children.length])).toEqual([['人民币计价（CNY）',5],['美元计价（USD）',5]])
  await choose('deepseek')
  expect(confirm).not.toHaveBeenCalled()
  expect(draft).toMatchObject({provider:'DeepSeek',baseUrl:'https://api.deepseek.com',thinking:'DEEPSEEK_OFF',model:'deepseek-flash',currency:'CNY',exchangeRate:'1'})
  expect(draft.name).toContain('DeepSeek')
  await choose('openai')
  expect(draft.provider).toBe('OpenAI')
  expect(root.querySelectorAll('[name=modelPreset] optgroup option')).toHaveLength(15)
  await choose('deepseek')
  expect(confirm).not.toHaveBeenCalled()
  const suggestions=root.querySelector<HTMLSelectElement>('[name=modelPreset]')!
  draft.inputPrice='4'
  suggestions.value='deepseek-v4-pro';suggestions.dispatchEvent(new Event('change'))
  expect(draft).toMatchObject({inputPrice:'9',cachePrice:'0.3',outputPrice:'27'})
  expect(draft.model).toBe('deepseek-v4-pro')
  const model=root.querySelector<HTMLInputElement>('input[placeholder="可直接手填"]')!
  model.value='manual';model.dispatchEvent(new Event('input'))
  expect(draft.model).toBe('manual')
  await choose('gemini')
  button('确认切换')!.click();await nextTick()
  expect(draft).toMatchObject({model:'gemini-3.8-flash',currency:'USD',thinking:'DEFAULT',exchangeRate:''})
  await choose('')
  expect(draft).toMatchObject({name:'',provider:'',baseUrl:'',model:'',exchangeRate:'1'})
  expect(fetch).not.toHaveBeenCalled()
})

test('编辑不覆盖；取消保留凭据和目录，确认换源清空',async()=>{
  const settings={name:'old',provider:'custom',baseUrl:'https://example.org',model:'mine',currency:'USD',exchangeRate:'7',inputPrice:'3',cachePrice:'2',outputPrice:'4',thinking:'LOW',timeoutMs:30000,maxOutput:3000,concurrency:1,stream:false}
  const {draft,root,select,choose,button}=mount(false,{settings,id:1,version:1,verified:false,priceVersion:1,state:'DISABLED',headerCount:1})
  expect(draft).toEqual(settings)
  button('添加请求头')!.click();await nextTick()
  const passwords=root.querySelectorAll<HTMLInputElement>('input[type=password]')
  passwords.forEach(i=>i.value='1234567890123456')
  vi.mocked(fetch).mockResolvedValue(Response.json({models:['old-model']}))
  button('获取可用模型')!.click();await nextTick()
  expect(fetch).not.toHaveBeenCalled()
  button('确认发送')!.click()
  await vi.waitFor(()=>expect(root.textContent).toContain('old-model'))
  await choose('openai')
  expect(root.querySelector('dialog')?.textContent).toContain('API Key')
  button('取消')!.click();await nextTick()
  expect(select.value).toBe('')
  expect(draft).toEqual(settings)
  expect(root.textContent).toContain('old-model')
  passwords.forEach(i=>expect(i.value).toHaveLength(16))
  await choose('openai')
  button('确认切换')!.click();await nextTick()
  expect(draft).toMatchObject({provider:'OpenAI',inputPrice:'16',cachePrice:'0.8',outputPrice:'60',exchangeRate:''})
  passwords.forEach(i=>expect(i.value).toBe(''))
  expect(root.querySelector('[data-header]')).toBeNull()
  expect(root.textContent).not.toContain('old-model')
  expect(fetch).toHaveBeenCalledTimes(1)
})

test('首次填写型号保留价格，探测待确认时换源使旧确认失效',async()=>{
  const {draft,root,choose,button}=mount()
  draft.inputPrice='3';draft.model='first'
  expect(draft.inputPrice).toBe('3')
  draft.inputPrice='';draft.model=''
  await choose('openai')
  const key=root.querySelector<HTMLInputElement>('input[type=password]')!
  key.value='test-only-private-key'
  button('检查连接')!.click();await nextTick()
  const send=button('确认发送')!
  await choose('deepseek')
  expect(draft.provider).toBe('OpenAI')
  draft.baseUrl='https://example.org'
  send.click();await nextTick()
  expect(root.querySelector('dialog')).toBeNull()
  expect(key.value).toBe('test-only-private-key')
  expect(fetch).not.toHaveBeenCalled()
})
test('手改基址取消预设与建议但保留计价',async()=>{
  const {draft,select,choose}=mount()
  await choose('openai')
  draft.exchangeRate='7';draft.inputPrice='2';draft.baseUrl='https://example.org'
  await nextTick()
  expect(select.value).toBe('')
  expect(select.closest('form')!.querySelector('[name=modelPreset]')).toBeNull()
  expect(draft.exchangeRate).toBe('7')
  expect(draft.inputPrice).toBe('2')
})

test('凭据按输入时地址绑定，撤回和尾斜线无需确认，换路径取消后仍须确认',async()=>{
  const {root,draft,button}=mount()
  const url='https://example.org'
  Object.assign(draft,{provider:'custom',baseUrl:url,name:'test',model:'test',inputPrice:'1',outputPrice:'2'})
  button('添加请求头')!.click();await nextTick()
  const inputs=root.querySelectorAll<HTMLInputElement>('input[type=password]')
  inputs.forEach(i=>{i.value='private-test-123456';i.dispatchEvent(new Event('input'))})
  const submit=async()=>{root.querySelector('form')!.dispatchEvent(new Event('submit'));await nextTick()}
  for(const bad of ['https://user:pass@example.org',url+'?token=abc',url+'/sk-example-secret-012345',url+'/private-test-123456']){
    draft.baseUrl=bad;await submit();expect(root.querySelector('dialog')).toBeNull()
  }
  draft.baseUrl=url+'/v1/';await submit()
  expect(root.querySelector('dialog')?.textContent).toContain(url+'/v1')
  expect(root.innerHTML).not.toContain('private-test-123456')
  button('取消')!.click();await nextTick();await submit()
  const stale=button('确认保存')!
  draft.baseUrl=url+'/v2';stale.click();await nextTick()
  expect(fetch).not.toHaveBeenCalled()
  inputs.forEach(i=>expect(i.value).toBe('private-test-123456'))
  draft.baseUrl=' '+url+'/ ';await submit()
  expect(fetch).toHaveBeenCalledTimes(1)
  expect(JSON.parse(String(vi.mocked(fetch).mock.calls[0][1]?.body))).toMatchObject({baseUrl:url,apiKey:'private-test-123456',headers:{'OpenAI-Organization':'private-test-123456'}})
})
