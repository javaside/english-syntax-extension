<script setup lang="ts">
import {computed,nextTick,onBeforeUnmount,ref,watch} from 'vue'
import {z} from 'zod'
import {request,profileSchema,type Profile} from './api'
const props=defineProps<{routeDirty?:boolean,replacing?:boolean,assigned?:boolean,quick?:boolean,resume?:Profile['settings'],profile?:Profile,csrf:string,locked:boolean,pending:boolean,privateDraft?:boolean,firstSave?:boolean,reason?:string}>()
const backedUp=ref(false),recover=ref(false)
let consumed=false
const emit=defineEmits<{dirty:[boolean],initialized:[],retrySave:[],recheck:[],saved:[Profile,boolean],busy:[boolean],block:[],expired:[],review:[]}>()
import {presets,presetGroups,type ProviderPreset} from './provider-presets'
const preset=ref<ProviderPreset>()
const original=props.profile?.settings
const defaults:Profile['settings']={name:'',provider:'',baseUrl:'',model:'',timeoutMs:45000,stream:true,thinking:'DEFAULT',maxOutput:8192,concurrency:2,currency:'CNY',exchangeRate:'1',inputPrice:'',cachePrice:'',outputPrice:''}
const draft=ref<Profile['settings']>({...original??defaults})
if(!original && props.resume) Object.assign(draft.value,props.resume)
const timeoutSeconds=ref<number|''>(draft.value.timeoutMs/1000)
watch(timeoutSeconds,seconds=>{
  if(seconds!=='') draft.value.timeoutMs=Math.round(seconds*1000)
},{flush:'sync'})
defineExpose({draft,clear})
const groups=computed(()=>preset.value?.groups??[])
import {referencePrice} from './model-prices'
const reference=computed(()=>referencePrice(draft.value.provider,draft.value.baseUrl,draft.value.model))
const blankPrices={inputPrice:'',cachePrice:'',outputPrice:''}
const priceKeys=['inputPrice','cachePrice','outputPrice'] as const
const hasPrices=()=>priceKeys.some(k=>draft.value[k]!=='')
let automatic:typeof blankPrices|undefined
function restorePrices(){
  const refPrice=reference.value
  if(!refPrice?.prices) return
  if(draft.value.currency!==refPrice.currency){
    draft.value.currency=refPrice.currency
    draft.value.exchangeRate=refPrice.currency==='CNY'?'1':''
  }
  automatic=refPrice.prices
  Object.assign(draft.value,automatic)
  reviewPrice.value=false
}
function clearAutomatic(){
  if(!automatic) return
  for(const k of priceKeys) if(draft.value[k]===automatic[k]) draft.value[k]=''
  automatic=undefined
}
const isAutomatic=()=>!!automatic && priceKeys.every(k=>draft.value[k]===automatic![k])
watch(()=>draft.value.model,(_,previous)=>{
  if(previous) Object.assign(draft.value,blankPrices)
  automatic=undefined
  if(!hasPrices() && !reference.value?.manualOnly) restorePrices()
},{flush:'sync'})
const dialog=ref<HTMLDialogElement>()
const decision=ref<{title:string,detail:string,label:string,accept:()=>void,first:boolean}>()
function ask(title:string,detail:string,label:string,accept:()=>void,first=false){
  decision.value={title,detail,label,accept,first}
  void nextTick(()=>dialog.value?.showModal?.())
}
function dismiss(){
  dialog.value?.close?.()
  decision.value=undefined
  backedUp.value=false
}
function approve(){
  if(decision.value?.first && !backedUp.value) return
  const choice=decision.value
  dismiss()
  if(!props.pending) choice?.accept()
}
const normalize=(url:string)=>url.trim().replace(/\/$/,'')
const target=computed(()=>normalize(draft.value.baseUrl))
const changed=computed(()=>!original || target.value!==normalize(original.baseUrl) || draft.value.provider.trim()!==original.provider)
// Only the destination is tracked. Editing one password must not rebind another.
const destination=computed(()=>JSON.stringify([draft.value.provider.trim(),target.value]))
let destinations=new WeakMap<HTMLInputElement,string>()
function bindDestination(event:Event){
  const input=event.target as HTMLInputElement
  if(input===key.value) hasKey.value=!!input.value
  invalidate()
  if(!input.value) destinations.delete(input)
  else if(!destinations.has(input)) destinations.set(input,destination.value)
}
const reviewPrice=ref(false)
let revision=0
const headerNames=['OpenAI-Organization','OpenAI-Project','X-Tenant','X-Tenant-Id','X-Project-Id','X-Organization-Id','X-Title','X-Client-Id','X-Region']
const keys=ref<string[]>([]),clearHeaders=ref(false),options=ref<string[]>([])
const form=ref<HTMLFormElement>(),key=ref<HTMLInputElement>(),error=ref(''),message=ref('')
const hasKey=ref(false)
const dirty=computed(()=>timeoutSeconds.value!==draft.value.timeoutMs/1000 || hasKey.value || !!keys.value.length || clearHeaders.value || JSON.stringify(draft.value)!==JSON.stringify(original??defaults))
watch(dirty,v=>emit('dirty',v),{immediate:true,flush:'sync'})
function invalidate(){
  revision++;dismiss();options.value=[];message.value='';error.value=''
}
watch(keys,()=>{clearHeaders.value=false;invalidate()},{deep:true,flush:'sync'})
watch(clearHeaders,invalidate,{flush:'sync'})
function clear(){
  revision++;hasKey.value=false
  destinations=new WeakMap()
  dismiss()
  form.value?.querySelectorAll<HTMLInputElement>('input[type=password]').forEach(el=>el.value='')
  const previous=error.value
  keys.value=[];clearHeaders.value=false;options.value=[];message.value='';error.value=previous
}
onBeforeUnmount(clear)
let retryInitialized=false
watch(()=>props.csrf,clear,{flush:'sync'})
watch([()=>props.locked,()=>props.privateDraft],()=>{
  if(!props.locked && retryInitialized){retryInitialized=false;return}
  clear()
},{flush:'sync'})
watch(()=>props.pending,dismiss,{flush:'sync'})
watch([()=>draft.value.provider,()=>draft.value.baseUrl],()=>{
  clearHeaders.value=false
  invalidate()
  preset.value=undefined
  if(!reference.value?.prices || reference.value.manualOnly) clearAutomatic()
  reviewPrice.value=hasPrices()
},{flush:'sync'})
function choosePreset(event:Event){
  const select=event.target as HTMLSelectElement
  const next=presets.find(p=>p.id===select.value)
  select.value=preset.value?.id??''
  if(decision.value || props.pending) return
  const baseline=sourceFields(preset.value)
  const edited=(Object.keys(baseline) as (keyof typeof baseline)[]).some(k=>draft.value[k]!==baseline[k])
  const losses=[key.value?.value && 'API Key', (keys.value.length || clearHeaders.value) && '请求头设置',
    options.value.length && '模型目录', hasPrices() && !isAutomatic() && '三项单价'].filter(Boolean)
  if(!edited && !losses.length && !(original && !preset.value)) return applyPreset(next)
  ask(`切换至${next?.provider??'自定义'}？`,
    '将重置显示名称、供应商、API 地址、模型名称、推理模式、币种和汇率。'+(losses.length?`同时清除本页的${losses.join('、')}。`:'')+'已保存的配置不受影响。',
    '确认切换',()=>applyPreset(next))
}
function sourceFields(next?:ProviderPreset){
  const provider=next?.provider??''
  return {name:provider,provider,baseUrl:next?.baseUrl??'',model:next?.models[0]??'',
    currency:next?.currency??'CNY',exchangeRate:next?.currency==='USD'?'':'1',thinking:next?.id==='deepseek'?'DEEPSEEK_OFF':'DEFAULT'}
}
function applyPreset(next?:ProviderPreset){
  clear()
  Object.assign(draft.value,sourceFields(next),blankPrices)
  automatic=undefined
  restorePrices()
  reviewPrice.value=false
  preset.value=next
}
type Action='save'|'models'|'probe'|'enable'|'disable'|'delete'
function confirmAction(action:Action){
  const proceed=()=>act(action,true)
  if(action==='models'||action==='probe') return ask('信任此地址并发送凭据？',
    `将携带 API Key 和请求头访问 ${target.value}/models。请核对域名和路径。`,'确认发送',proceed)
  const verb=action==='delete'?'删除':action==='enable'?'恢复配置':'停用'
  ask(`${verb} ${original?.name} v${props.profile?.version}？`,
    '未保存的编辑和凭据将清除。'+(action==='delete'?'删除后保留历史记录。':'恢复配置后，需重新付费验证才能使用。'),`确认${verb}`,proceed)
}
async function act(action:Action,approved=false,start=false){
  const first=props.firstSave && action==='save' && !props.profile
  if(consumed || decision.value || (props.locked && !first) || props.privateDraft || props.pending || !key.value || !form.value) return
  if(action==='save'){
    if(!form.value.reportValidity() || timeoutSeconds.value==='' || timeoutSeconds.value<1 || timeoutSeconds.value>120 || timeoutSeconds.value!==draft.value.timeoutMs/1000) return
    const {name,provider,model,inputPrice,outputPrice,exchangeRate}=draft.value
    const cachePrice=draft.value.cachePrice || inputPrice
    // Match ManagedProfiles before spending the single issuance permit.
    if(!name.trim() || !provider.trim()) error.value='显示名称和供应商不能只填空格。'
    else if(!/^[A-Za-z0-9][A-Za-z0-9._:/-]{0,159}$/.test(model)) error.value='模型名称须以英文字母或数字开头，仅可另含 . _ : / -。'
    else if((changed.value || key.value.value) && !/^[!-~]{16,1024}$/.test(key.value.value)) error.value='API Key 须为 16–1024 个可打印 ASCII 字符，不含空格。'
    else if(![inputPrice,cachePrice,outputPrice,exchangeRate].every(v=>/^(0|[1-9]\d{0,4})(\.\d{1,6})?$/.test(v)))
      error.value='输入单价、缓存命中单价、输出单价和汇率最多五位整数、六位小数，不加多余前导零。'
    else if(+inputPrice<=0 || +outputPrice<=0 || +cachePrice>+inputPrice) error.value='输入单价和输出单价须大于零，缓存命中单价不能超过输入单价。'
    else if(+exchangeRate<=0 || +exchangeRate>100) error.value='汇率须大于零且不超过 100。'
    else error.value=''
    if(error.value) return
  }
  error.value=''
  const p=props.profile, probe=action==='models'||action==='probe'
  const body:Record<string,unknown>={action,id:p?.id??0,version:p?.version??0}
  if(action==='save'||probe){
    const baseUrl=target.value,provider=draft.value.provider.trim()
    if(!provider || !baseUrl || (changed.value && !key.value.value)){
      error.value='请填写模型供应商、API 地址和 API Key。更换供应商或地址后需重新输入凭据。';return
    }
    // PublicHttps path allowlist; reject credential-like segments before rendering a destination.
    if(baseUrl.length>512 || !/^https:\/\/(?:[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?\.)+[A-Za-z]{2,63}(?:\/[a-zA-Z0-9_-][a-zA-Z0-9._~-]*)*$/.test(baseUrl)
      || /(?:^|[/.])(?:sk-[\w-]{6,}|(?:api[-_]?key|token|bearer|secret|password)(?:[._/-]|$))/i.test(baseUrl)){
      error.value='请填写公网 HTTPS 地址，不带端口、参数或凭据。';return
    }
    Object.assign(body,probe?{baseUrl}:{...draft.value,baseUrl,provider,cachePrice:draft.value.cachePrice || draft.value.inputPrice})
    if(key.value.value) body.apiKey=key.value.value
    const headers=Array.from(form.value.querySelectorAll<HTMLInputElement>('[data-header]'))
    const values=headers.map(el=>el.value)
    const inputs=key.value.value?[key.value,...headers]:headers
    if(inputs.some(({value:v})=>v.length<16 || v.length>1024 || [baseUrl,provider,draft.value.name,draft.value.model].some(field=>field.includes(v)))){
      error.value='API Key 和请求头内容须为 16–1024 个字符，不能出现在 API 地址、供应商或名称中。';return
    }
    if(new Set(keys.value).size!==keys.value.length || values.some(v=>!v)) {error.value='请求头不能重复或留空。';return}
    if(keys.value.length || clearHeaders.value || changed.value) body.headers=Object.fromEntries(keys.value.map((k,i)=>[k,values[i]]))
    if(!probe && !approved){
      const moved=inputs.some(el=>destinations.has(el)?destinations.get(el)!==destination.value:changed.value)
      const detail=`请确认 API Key 和请求头用于 ${provider} · ${baseUrl}，并核对单价和汇率。保存不会调用模型。`
      if(first) return ask('首次保存模型',detail+
        '系统会为这台电脑创建加密存储，保护你的 API Key。只能初始化一次。'+(start?'下一步会先显示费用，由你确认是否启用。':'本次仅保存，不启用服务。'),
        '确认保存模型',()=>act('save',true,start),true)
      if(moved || (original && changed.value)) return ask('将凭据用于新供应商或 API 地址？',detail,'确认保存',()=>act('save',true,start))
    }
  }
  if(action!=='save' && !approved) return confirmAction(action)
  const submitted=revision
  if(first) consumed=true
  message.value=''
  emit('busy',true)
  if(probe) options.value=[]
  let saved:Profile|undefined
  try{
    if(first){
      const init=await request('models/initialize',props.csrf,new URLSearchParams({confirm:'UNUSED-INSTALLATION'}))
      if(init.status===401 || init.status===403) return emit('expired')
      if(init.status!==200 || !z.strictObject({restart:z.literal(false)}).safeParse(init.data).success){
        error.value=init.status===409?'服务拒绝初始化，请重新检查本机与数据库状态。':init.status===400?'确认无效，请检查后端版本。':
          init.status===200 && init.data?.restart===true?'旧版服务要求重启 Java，用 GitHub 重新登录后核对密钥。':'初始化结果未知，请核对密钥原件。'
        return
      }
      emit('initialized')
      // Logout, grant change or source edit may have cleared the original editor.
      if(submitted!==revision || !key.value || key.value.value!==body.apiKey || !props.firstSave){error.value='表单已变化，草稿未发送。';return}
    }
    // Keep the pending secret only in this request; never restore into another editor.
    if(!probe) form.value.querySelectorAll<HTMLInputElement>('input[type=password]').forEach(el=>el.value='')
    const {status,data}=await request('profiles',props.csrf,JSON.stringify(body))
    if(first && status>=500) throw Error()
    if(status===401 || status===403){clear();return emit('expired')}
    if(submitted!==revision) return
    if(action==='save' && status===400 && key.value && form.value){
      key.value.value=String(body.apiKey??'')
      hasKey.value=!!key.value.value
      const headers=body.headers as Record<string,string>|undefined
      form.value.querySelectorAll<HTMLInputElement>('[data-header]').forEach((el,i)=>el.value=headers?.[keys.value[i]!]??'')
      if(first){retryInitialized=true;consumed=false;emit('retrySave')}
    }else if(!probe) clear()
    if(status===409 || status===503){
      clear();emit('block')
      error.value=status===503?'密钥不可用，请恢复原件后重启。':data?.error==='PROFILE_IN_USE'?'此配置仍在使用，请刷新后在「功能模型分配」中切换模型。':'其他窗口可能已修改配置，请刷新核对。'
    }else if(status!==200) error.value=probe?'连接失败，请检查地址与凭据。若不支持模型目录，可手填模型名称。':status===400 && action==='save'?'保存失败，输入仅保留在本页。请核对 API 地址、模型名称、凭据和价格格式。':'操作未确认，请刷新核对。'
    else if(action==='models'){
      options.value=z.array(z.string()).parse(data.models)
      message.value=`获取到 ${options.value.length} 个模型，可选择或手填。`
    }else if(action==='probe'){
      z.literal(true).parse(data.connected);message.value='目录连接成功，尚未验证解析。'
    }else saved=profileSchema.parse(data)
  }catch{
    if(probe && submitted!==revision) return
    if(!probe) emit('block')
    error.value=probe?'无法获取目录，可手填模型名称。':'结果未知，请刷新核对版本，不要重复提交。'
  }finally{
    if(first && !saved && consumed){clear();recover.value=true;emit('block')}
    emit('busy',false)
  }
  if(saved) emit('saved',saved,start)
}
</script>
<template>
<form ref="form" class="policy" autocomplete="off" @submit.prevent="act('save',false,props.quick && ($event as SubmitEvent).submitter?.hasAttribute('data-start'))">
  <small v-if="routeDirty">请先保存或撤销模型分配修改，再编辑模型。</small>
  <fieldset :disabled="routeDirty || recover || pending">
    <section>
      <h2>{{profile?`编辑 v${profile.version} · ${profile.settings.name}`:'添加模型'}}</h2>
      <label>供应商预设<select name="providerPreset" :value="preset?.id??''" @change="choosePreset">
        <option value="">自定义（手填）</option>
        <optgroup v-for="group in presetGroups" :key="group.label" :label="group.label">
          <option v-for="item in group.items" :key="item.id" :value="item.id">{{item.provider}}</option>
        </optgroup>
      </select></label>
      <small>预设仅在本地填表，价格和外币汇率请手填。常用模型仅供参考，实际可用模型取决于供应商账号权限。{{preset?.hint}}</small>
      <div class="columns">
        <label>显示名称<input v-model="draft.name" maxlength="80" required></label>
        <label>模型供应商<input name="provider" v-model="draft.provider" maxlength="64" required></label>
      </div>
      <label>API 地址<input v-model="draft.baseUrl" type="text" inputmode="url" spellcheck="false" required placeholder="https://api.example.org/v1"></label>
      <small>请填写可信的公网 HTTPS 地址，可包含路径，不带端口或参数。调用模型时会自动追加 /chat/completions。检查连接和获取可用模型只会携带凭据访问 /models，不验证解析能力。</small>
      <label>API Key<input ref="key" type="password" @input="bindDestination" :disabled="(locked && !privateDraft && !firstSave) || pending" :required="changed && (!locked || firstSave)" minlength="16" maxlength="1024" autocomplete="new-password" aria-describedby="key-mode"></label>
      <div v-if="locked" class="storage" id="key-mode">
        <template v-if="firstSave">仅暂留本页，生成密钥成功后才提交给本机保存。保存前请核对目标地址。</template>
        <template v-else-if="privateDraft"><strong>旧版 Java · 请重启新版后端再刷新，或按旧流程初始化</strong>
          <p>API Key 仅留在此输入框，不发送。确认初始化时会清除，重启后须重新输入。</p>
          <button type="button" class="primary" @click="emit('review')">初始化安全存储</button>
        </template>
        <template v-else>暂不能输入 API Key。{{reason}}</template>
      </div>
      <small>API Key 和请求头内容会加密保存，不再显示。每项限 16–1024 个可打印 ASCII 字符，过短的旧值需替换或清除。请勿将凭据填入 API 地址或名称。</small>
      <small>{{changed?'请填写 API Key。更换供应商或 API 地址后，原有 API Key 和请求头不会沿用。':'API Key 留空保留原值，输入新值后保存即可替换。'}}</small>
      <details><summary>连接设置</summary>
      <small v-if="!changed">已保存的请求头：{{profile!.headerCount<0?'数量未知':profile!.headerCount+' 项'}}。添加后保存会整组替换原请求头。</small>
      <fieldset :disabled="locked || pending">
      <div v-for="(_,i) in keys" :key="i" class="columns">
        <label>请求头名称<select v-model="keys[i]"><option v-for="name in headerNames" :key="name">{{name}}</option></select></label>
        <label>请求头内容<input data-header type="password" @input="bindDestination" autocomplete="new-password" required minlength="16" maxlength="1024"></label>
      </div>
      <div class="actions">
        <button type="button" :disabled="keys.length>=8" @click="!locked && !pending && keys.push(headerNames.find(n=>!keys.includes(n))!)">添加请求头</button>
        <button v-if="keys.length" type="button" @click="keys.pop()">移除末项</button>
        <label v-if="!changed && !keys.length"><input type="checkbox" v-model="clearHeaders">清空原请求头</label>
      </div>
      <div class="actions policy"><button type="button" @click="act('probe')">检查连接</button><button type="button" @click="act('models')">获取可用模型</button></div>
      </fieldset>
      <small role="status">{{message}}</small></details>
      <label v-if="options.length">可选模型<select @change="draft.model=($event.target as HTMLSelectElement).value"><option value="">请选择</option><option v-for="name in options" :key="name">{{name}}</option></select></label>
      <label v-if="preset?.models.length">常用模型
        <select name="modelPreset" :value="preset.models.includes(draft.model)?draft.model:''" @change="draft.model=($event.target as HTMLSelectElement).value">
          <option value="">自定义（下方手填）</option>
          <optgroup v-for="group in groups" :key="group.label" :label="group.label">
            <option v-for="model in group.models" :key="model" :value="model">{{model}}</option>
          </optgroup>
        </select>
      </label>
      <small>更换型号会重置单价。匹配到官方参考价时自动填写，仍可手动修改。</small>
      <label>模型名称<input required maxlength="160" v-model="draft.model" placeholder="可直接手填"></label>
    </section>
    <div class="columns policy">
      <details open>
        <summary>请求参数</summary>
        <label>请求超时时间（秒）<input type="number" min="1" max="120" step="0.001" required v-model.number="timeoutSeconds"></label>
        <label>最大输出 Token 数<input type="number" min="1" max="8192" required v-model.number="draft.maxOutput"></label>
        <label>最大并发请求数<input type="number" min="1" max="64" required v-model.number="draft.concurrency"></label>
        <label>推理模式<select v-model="draft.thinking">
          <option value="DEFAULT">供应商默认</option>
          <option value="DEEPSEEK_OFF">关闭推理（DeepSeek 专用）</option>
          <option value="NONE">关闭推理（通用）</option>
          <option value="LOW">低强度推理</option>
          <option value="MEDIUM">中等强度推理</option>
          <option value="HIGH">高强度推理</option>
        </select></label>
        <label><input type="checkbox" v-model="draft.stream">流式响应（可能降级再请求一次）</label>
      </details>
      <section>
        <h2>模型价格（每百万 Token）</h2>
        <div v-if="reference" class="price-reference">
          <p v-if="reference.manualOnly"><strong>智谱 Coding 接口</strong> · 以下为标准 API 按量参考价，不代表套餐实际费用。仅在点击恢复后填入，用于估算费用和积分。</p>
          <small>{{reference.provider}} · {{reference.checked}} 核对 · <a :href="reference.source" target="_blank" rel="noopener noreferrer">查看官方定价</a></small>
          <template v-if="reference.prices">
            <p>参考价（{{reference.currency}}）：输入 {{reference.prices.inputPrice}} · 缓存命中 {{reference.prices.cachePrice}} · 输出 {{reference.prices.outputPrice}}</p>
            <button type="button" :disabled="pending" @click="restorePrices">恢复官方参考价</button>
          </template>
          <small v-if="reference.note">{{reference.note}}</small>
        </div>
        <small v-else>自定义接口请按实际供应商报价填写。</small>
        <small>保存前请核对单价与汇率。系统按所填固定单价估算费用和积分，不自动分档。</small>
        <small v-if="reviewPrice">供应商或 API 地址已修改，请重新核对单价和汇率。</small>
        <label>币种<select v-model="draft.currency" @change="clearAutomatic();draft.exchangeRate=draft.currency==='CNY'?'1':''"><option>CNY</option><option>USD</option></select></label>
        <label>每单位折合人民币（元）<input required :readonly="draft.currency==='CNY'" v-model="draft.exchangeRate" inputmode="decimal"></label>
        <label>输入单价<input required v-model="draft.inputPrice" inputmode="decimal"></label>
        <label>缓存命中单价<input placeholder="留空按输入价计算" v-model="draft.cachePrice" inputmode="decimal"></label>
        <label>输出单价<input required v-model="draft.outputPrice" inputmode="decimal"></label>
        <small>最多六位小数，汇率大于 0 且不超过 100。缓存价不超过输入价，不确定请填输入价。</small>
      </section>
    </div>
    <p v-if="clearHeaders" role="alert">保存时将清空原请求头，请在请求头设置中核对。</p>
    <div class="actions policy">
      <button v-if="quick && profile?.state!=='DISABLED' && (!profile?.verified || dirty)" class="primary" data-start :disabled="pending || (locked && !firstSave)">保存并查看验证费用</button>
      <button :disabled="(locked && !firstSave) || pending">保存配置</button>
    </div>
    <small v-if="quick && profile?.state!=='DISABLED' && (!profile?.verified || dirty)">查看费用不收费。确认付费验证并成功启用后，{{replacing?'此模型将替换当前默认模型，单独分配的模型不变。':'此模型将成为默认模型。'}}</small>
    <small v-if="assigned">此配置仍在使用，切换到其他配置后才能停用或删除。</small>
    <div v-else-if="profile && !locked" class="actions policy">
      <button type="button" @click="act(profile.state==='ENABLED'?'disable':'enable')">{{profile.state==='ENABLED'?'停用':'恢复配置'}}</button>
      <button type="button" class="stop" @click="act('delete')">删除</button>
    </div>
  </fieldset>
  <p v-if="error" role="alert">{{error}}</p>
  <div v-if="recover" class="storage">不要重复提交或删除记录。请先核对原件，再重新读取安全状态与已存版本（会清空本页草稿）。
    <button type="button" @click="emit('recheck')">重新检查</button>
  </div>
</form>
<dialog v-if="decision" ref="dialog" aria-labelledby="decision-title" aria-describedby="decision-detail" @cancel.prevent="dismiss">
  <h2 id="decision-title">{{decision.title}}</h2>
  <p id="decision-detail">{{decision.detail}}</p>
  <template v-if="decision.first">
    <label class="storage consent"><input type="checkbox" v-model="backedUp"><span>我已备份原库，核对管理员账户、原卷、IDEA、环境变量、外部配置和历史备份，确认从未配置或使用模型、策略或账本，未发过主密钥或计费密钥。</span></label>
    <p class="caution">历史不明、曾回滚或丢失密钥？请取消并恢复原件。生成后请分开备份密钥与数据库。</p>
  </template>
  <div class="actions">
    <button type="button" autofocus @click="dismiss">取消</button>
    <button type="button" class="primary" :disabled="decision.first && !backedUp" @click="approve">{{decision.label}}</button>
  </div>
</dialog>
</template>
<style scoped>
dialog{border:0;border-radius:16px;padding:24px;width:min(440px,90vw);color:#153d36;overflow-wrap:anywhere;box-sizing:border-box}
dialog::backdrop{background:#0d292581}
dialog h2{margin:0;font-size:1.25rem}
dialog p{margin:14px 0 24px;line-height:1.75}
dialog .actions{justify-content:flex-end}
dialog .consent{display:flex;align-items:flex-start;gap:12px;border-radius:8px;cursor:pointer}
.consent input{flex:none;width:20px;height:20px;margin:3px 0;accent-color:#10675c}
dialog .caution{font-size:.9rem;color:#784620}
@media(max-width:480px){dialog{padding:18px}dialog p{margin:12px 0}dialog .actions button{flex:auto}}
dialog button:focus-visible{outline:3px solid #10675c;outline-offset:3px}
.storage{margin:12px 0;padding:16px;background:#eef8f5;border-left:4px solid #10675c;line-height:1.6}
.storage p{margin:4px 0 12px}
fieldset{border:0;padding:0;margin:0;min-width:0}input{letter-spacing:normal}[role=alert]{position:sticky;bottom:0;padding:12px;background:#fff1e8}</style>
