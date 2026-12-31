<script setup lang="ts">
import {ref,onMounted,computed,watch} from 'vue'
import {z} from 'zod'
import {profiles,MissingProfiles,request,describe,type Catalog,type Profile} from './api'
import {money,microMoney} from './display'
import ProfileEditor from './ProfileEditor.vue'
const props=defineProps<{initial:Catalog,grantId?:string,csrf:string,resume?:Profile['settings']}>()
const editor=ref<InstanceType<typeof ProfileEditor>>()
const emit=defineEmits<{dirty:[boolean],expired:[],paidExpired:[],recheck:[],restartDraft:[Profile['settings']|undefined]}>()
const editDirty=ref(false),editorArea=ref<HTMLElement>(),revision=ref(0)
import ConfirmDialog from './ConfirmDialog.vue'
const confirmation=ref<InstanceType<typeof ConfirmDialog>>()
let contextVersion=0
async function edit(p?:Profile,reset=false){
  if(pending.value || blocked.value || offer.value || routeDirty.value) return
  if(reset || current.value?.id!==p?.id){
    if(editDirty.value){
      const version=contextVersion
      const discard=await confirmation.value?.ask({
        title:'放弃未保存的模型修改？',detail:'本页填写的凭据也会被清除，放弃后无法恢复。',label:'放弃修改',danger:true
      })
      if(!discard || !confirmation.value || version!==contextVersion) return
    }
    current.value=p;revision.value++;notice.value=''
  }
  void nextTick(()=>editorArea.value?.focus())
}
watch(()=>props.grantId,()=>{checkId++;offer.value=undefined;editor.value?.clear();blocked.value=true;emit('expired')})
const pending=ref(false),blocked=ref(false),confirmed=ref(false),restart=ref(!!props.resume)
const warning=ref(''),notice=ref(''),writable=ref(false)
const list=ref<Profile[]>([]),current=ref<Profile>()
const unavailable='主密钥或计费密钥不可用，或无法确认当前数据库是这台电脑上最初创建且从未使用的空库。请核对原服务、数据库与文件权限，恢复配套原件后重启。不要删除标记或重新发钥。'
const emptyInventory=ref(false),risk=ref<HTMLInputElement>()
const stage=props.initial.initialization
const diagnostics={
  CHECK_LOCAL_SETUP:'请按标准 local 配置启动本机服务，核对 127.0.0.1:18765 后刷新。',
  CHECK_INSTALLATION:'请核对本机部署目录、读写权限和 Docker Desktop 原卷及端口映射，再刷新。',
  CHECK_DATABASE:'请确认已完成数据库升级，且原库从未使用过模型、策略或账本。关闭其他数据库客户端后刷新；旧库请恢复配套原件。',
  RESTORE_KEYS:'密钥可能已发放。请检查原密钥文件与外部配置，恢复配套原件后重启，不可补发。'
}
const initialized=ref(false)
const eligible=computed(()=>!!props.grantId && props.initial.canInitialize===true && !props.initial.writable &&
  props.initial.version===0 && props.initial.updatedAt===null && emptyInventory.value && !warning.value &&
  !restart.value && !blocked.value && !initialized.value && !writable.value)
const privateDraft=computed(()=>!stage && eligible.value && !pending.value)
const firstSave=computed(()=>stage==='CONFIRM_UNUSED' && eligible.value)
const reason=computed(()=>warning.value || (pending.value?'正在核验安全存储。':restart.value?'请重启 Java 并用 GitHub 重新登录后再输入 API Key。':blocked.value?'配置状态已变化，请刷新核对。':unavailable))
function review(){risk.value?.focus();risk.value?.scrollIntoView({block:'center'})}
async function initialize() {
  if (!privateDraft.value || !confirmed.value || !editor.value) return
  editor.value.clear()
  blocked.value=pending.value=true
  try {
    const reply=await request('models/initialize',props.csrf,new URLSearchParams({confirm:'UNUSED-INSTALLATION'}))
    if (reply.status===401 || reply.status===403) return emit('expired')
    if (reply.status===200 && reply.data?.restart===true && editor.value) {
      restart.value=true
      emit('restartDraft',editor.value.draft)
    }
    else warning.value=unavailable
  } catch { warning.value='无法确认初始化结果，请勿重试。'+unavailable }
  finally { pending.value=false }
}
const upgrade='后端版本不兼容。请在 IDEA 重启新版后端，再刷新。若主密钥丢失，请恢复原件，不要重新发钥。'
import {nextTick} from 'vue'
import {policy,routes,change,offerSchema,receiptSchema,type Policy,type Routing,type Offer} from './api'
const budget=ref<Policy>(),routing=ref<Routing>(),offer=ref<Offer>(),candidate=ref<Profile>()
const modal=ref<HTMLDialogElement>(),feedback=ref<HTMLElement>(),legacy=ref(false)
const agree=ref(false),everyone=ref(false),limit=ref('')
const scopes={PAUSED:'已暂停',TRIAL:'仅本人',OPEN:'所有已授权读者',EMERGENCY:'紧急停止',TRIAL_UNAVAILABLE:'试用身份已变化，请先暂停'}
const tasks={core:'句法分析',detail:'详解',chat:'追问',correction:'纠正'}
function assignments(r:Routing['routes']){
  return (Object.keys(tasks) as Array<keyof typeof tasks>).filter(k=>r[k]).map(k=>`${tasks[k]}（版本 ${r[k]}）`).join('、')
}
const selected=computed(()=>routing.value?.selected.find(p=>p.version===routing.value?.routes.model))
const live=computed(()=>budget.value && ['TRIAL','OPEN'].includes(budget.value.scope))
const available=computed(()=>live.value && budget.value?.compatible && budget.value.redis && budget.value.digest && budget.value.pressure!=='ALL' && routing.value?.selected.every(p=>p.verified))
const quick=computed(()=>!!stage && !legacy.value && (firstSave.value || (writable.value && !!budget.value && !['EMERGENCY','TRIAL_UNAVAILABLE'].includes(budget.value.scope))))
const yuan=(n:number)=>(n/1e6).toFixed(6)
const revised=computed(()=>/^(0|[1-9]\d{0,8})(\.\d{1,6})?$/.test(limit.value)?Math.round(Number(limit.value)*1e6):0)
const replacing=computed(()=>!!offer.value?.routes.model)
const receipt=receiptSchema.extend({scope:z.enum(['PAUSED','TRIAL','OPEN'])})
const approved=computed(()=>offer.value && !pending.value && (!offer.value.initialize || (agree.value && revised.value===offer.value.siteMicros)))
const checkAgain='报价已失效，其他标签页可能已验证该模型。请刷新页面并核对调用记录；如有已验证版本，直接选择「设为默认」，不要重复付费验证。'
function explain(code:string,status:number){
  const reasons:Record<string,string>={UPSTREAM_AUTH:'请检查 API Key 和模型访问权限。',UPSTREAM_BALANCE:'请检查供应商账户余额。',UPSTREAM_MISSING_USAGE:'供应商未返回用量，请检查计费支持。',UPSTREAM_TIMEOUT:'供应商响应超时，请检查地址和超时设置。',INVALID_RESULT:'解析结果不完整，请检查模型名与输出上限。',EMERGENCY:'紧急停止中，不能启用。',BUSY:'还有请求在处理，请稍后再核对。',CHECK_LEDGER:'请检查计费和限流服务。',CHECK_BUDGET:'请核对平台预算、本人剩余积分和限流设置。',QUOTA_EXHAUSTED:'本人今日积分已用完，请等待重置。',SITE_BUDGET:'平台预算不足，请核对预算。',WORKER:'解析服务未就绪，请检查后台服务。'}
  return reasons[code]??(status===429?'请检查可用额度和请求频率。':status===502?'请检查模型名、地址与供应商服务。':'配置或授权可能已变化，请刷新核对。')
}
function reveal(){void nextTick(()=>feedback.value?.scrollIntoView?.({block:'center'}))}
let checkId=0
function cancelOffer(){
  if(!offer.value) return
  ++checkId
  offer.value=undefined;pending.value=false;notice.value=''
}
async function check(p:Profile,site?:number){
  if(pending.value || blocked.value || editDirty.value || routeDirty.value || p.state!=='ENABLED') return
  if(p.verified) return publish(p.version)
  if(!quick.value) return
  const id=++checkId
  pending.value=true;warning.value='';notice.value='正在核对费用，尚未调用模型。'
  agree.value=everyone.value=false
  try{
    const fields=new URLSearchParams({id:String(p.id),version:String(p.version)})
    if(site) fields.set('siteMicros',String(site))
    const {status,data}=await request('profiles/quick-check',props.csrf,fields)
    if(id!==checkId) return
    if(status===401 || (status===403 && data?.stage)) return emit('expired')
    if(status===403) throw new MissingProfiles()
    if(status===409 && data?.error==='CHECK_AGAIN'){warning.value=checkAgain;return}
    if(status!==200){warning.value=explain(data?.error,status);return}
    const q=offerSchema.parse(data)
    if(q.routes.model!==routing.value?.routes.model || (!q.routes.model && q.overrides)) throw Error()
    if(q.id!==p.id || q.version!==p.version || q.price!==p.priceVersion || q.provider!==p.settings.provider || q.model!==p.settings.model || q.baseUrl!==p.settings.baseUrl || q.overrides!==!!assignments(q.routes) || (site && q.siteMicros!==site)) throw Error()
    agree.value=everyone.value=false
    candidate.value=p;offer.value=q;limit.value=yuan(q.siteMicros)
    await nextTick();if(id===checkId && !modal.value?.open) modal.value?.showModal?.()
  }catch(e){
    if(id!==checkId) return
    legacy.value=e instanceof MissingProfiles
    warning.value=legacy.value?upgrade:'无法核对接收方和费用，请刷新检查。'
  }finally{
    if(id===checkId){
      pending.value=false;notice.value=''
      if(warning.value){offer.value=undefined;reveal()}
    }
  }
}
async function activate(){
  const q=offer.value
  if(!q || !approved.value) return
  offer.value=undefined;pending.value=true;notice.value='正在验证，成功后才切换服务，请勿重复操作。';reveal()
  const scope=q.routes.model?'KEEP':everyone.value?'OPEN':'TRIAL'
  try{
    const {data,status}=await request('profiles/activate',props.csrf,new URLSearchParams({key:q.key,confirmMicros:String(q.maxMicros),siteMicros:String(q.siteMicros),policy:q.initialize?'INITIALIZE':'KEEP',overrides:q.overrides?'KEEP':'NONE',scope}))
    if(status===401 || status===403) return emit('paidExpired')
    if(status===409 && data?.error==='TRIAL_CHARGED') notice.value='本次验证已计费，未能完成启用。请先核对调用记录和当前服务，确认前请勿重试。'
    else if(status===409 && data?.error==='CHECK_AGAIN') notice.value=checkAgain
    else if(status===409 && data?.error==='VERIFIED_NOT_ACTIVATED') notice.value='模型已通过付费验证，但当前额度不足以启用。请到「积分与预算」核对余量，再回本页设置默认模型，不要重复付费验证。'
    else if(status!==200) notice.value='验证可能已计费，请先核对调用记录和当前服务，确认前请勿重试。'+explain(data?.error,status)
    else {
      const r=receipt.parse(data)
      if(r.key!==q.key || r.scope!==(scope==='KEEP'?q.current:scope) || r.id!==q.id || r.version!==q.version || r.model!==q.model) throw Error()
      notice.value=`已设 ${r.model} 为默认模型，验证费用 ${microMoney(r.micros)}。开放范围：${scopes[r.scope]}。`
    }
  }catch{notice.value='启用结果未知，请先核对当前服务和调用记录，不要重复付费。'}
  finally{pending.value=false}
  await load();reveal()
}
type Choice=Routing['routes']
const choice=ref<Choice>({model:0,core:0,detail:0,chat:0,correction:0})
const routeDirty=computed(()=>!!routing.value && (Object.keys(choice.value) as (keyof Choice)[]).some(k=>choice.value[k]!==routing.value!.routes[k]))
watch(()=>editDirty.value || routeDirty.value,v=>emit('dirty',v),{flush:'sync'})
const routeReason=computed(()=>blocked.value?'配置状态已变化，请刷新核对。':editDirty.value?'请先保存或放弃模型修改。':!budget.value?.site?'请先设置平台预算。':!budget.value.digest?'计费密钥不可用。':'')
const eligibleProfiles=computed(()=>list.value.filter(p=>p.state==='ENABLED' && p.verified && p.headerCount>=0))
function candidates(k:keyof Choice){
  const previous=routing.value?.selected.find(p=>p.version===routing.value?.routes[k])
  return previous && !eligibleProfiles.value.some(p=>p.version===previous.version)?[previous,...eligibleProfiles.value]:eligibleProfiles.value
}
// 等待确认时页面仍可更新；即使确认已 resolve，旧上下文也不能继续提交。
function invalidateConfirmation(){
  contextVersion++
  confirmation.value?.cancel()
}
watch([()=>props.grantId,()=>props.csrf,()=>props.initial.writable,pending,blocked,writable,offer,
  editDirty,current,revision,budget,routing,()=>({...choice.value})],invalidateConfirmation,{flush:'sync'})
async function publish(model?:number){
  const r=routing.value
  if(!r || !props.grantId || !writable.value || pending.value || offer.value || routeReason.value || (model && routeDirty.value)) return
  const next=model?{...r.routes,model}:{...choice.value}
  if(!next.model) return
  const lines=[]
  for(const k of Object.keys(next) as (keyof Choice)[]){
    const p=candidates(k).find(p=>p.version===next[k])
    if(next[k] && !p){warning.value='版本不可用，请刷新核对。';return}
    lines.push(`${k==='model'?'默认':tasks[k]}：${p?`${describe(p)} · ${p.settings.provider} · ${p.settings.baseUrl}`:'使用默认模型'}`)
  }
  const version=contextVersion
  const accepted=await confirmation.value?.ask({
    title:model?'只更换默认模型，保留单独分配？':'保存模型分配？',
    detail:`开放范围和暂停状态不变。不重复付费验证，新请求按所选价格计费。\n\n${lines.join('\n')}`,
    label:model?'确认设为默认':'确认保存分配'
  })
  if(!accepted || !confirmation.value || version!==contextVersion) return
  pending.value=true;warning.value=notice.value=''
  try{
    const result=await change('routes',props.csrf,{...Object.fromEntries(Object.entries(next).map(([k,v])=>[k,String(v)])),version:r.version,epoch:r.epoch,confirm:'ROUTE'})
    if(result==='expired') return emit('expired')
    if(result!=='saved'){
      blocked.value=result==='conflict';warning.value='未保存模型分配，请刷新核对版本与预算。';return
    }
    notice.value='已保存模型分配，开放范围和暂停状态不变。'
  }catch{blocked.value=true;warning.value='保存模型分配结果未知，请刷新核对。';return}finally{pending.value=false}
  await load();reveal()
}
async function load(saved?:Profile,start=false){
  if(pending.value) return
  pending.value=true
  warning.value=''
  writable.value=false
  budget.value=undefined;routing.value=undefined
  try {
    emptyInventory.value=false
    if(props.initial.canInitialize===undefined) throw new MissingProfiles()
    const data=await profiles()
    if(!data) return emit('expired')
    if(!props.grantId){
      list.value=data.profiles
      throw new MissingProfiles()
    }
    emptyInventory.value=!data.writable && data.profiles.length===0
    if(stage && stage!=='READY' && stage!=='CONFIRM_UNUSED'){
      warning.value=diagnostics[stage];return
    }
    if(!initialized.value && (stage==='CONFIRM_UNUSED' || (!stage && !props.initial.writable))){
      if(!eligible.value) warning.value=stage?'空库证明与配置清单不一致，请刷新核对。'+unavailable:upgrade
      return
    }
    if(!data.writable || (!initialized.value && props.initial.canInitialize)){warning.value=unavailable;return}
    list.value=data.profiles
    if(!restart.value) current.value=list.value.find(p=>p.id===(saved?.id??current.value?.id))??list.value[0]
    if(stage){
      const [b,r]=await Promise.all([policy(),routes()])
      if(!b || !r) return emit('expired')
      if(b.epoch!==r.epoch || b.version!==r.version) throw Error()
      budget.value=b;choice.value={...r.routes};routing.value=r
    }else warning.value=upgrade
    emit('restartDraft',undefined)
    writable.value=true
    blocked.value=restart.value=false
    if(saved) notice.value=saved.state==='DELETED'?'已删除，历史记录保留。':saved.state==='DISABLED'?'已停用。':saved.verified?'配置已保存，模型已验证。':'配置已保存，尚未验证。'
  } catch(error) { warning.value=error instanceof MissingProfiles?upgrade:'无法读取最新配置，请检查网络和后台服务。' }
  finally {pending.value=false}
  if(saved && start && current.value?.version===saved.version && quick.value) await check(saved)
  else if(saved) reveal()
}
onMounted(()=>{
  if(restart.value) emit('restartDraft',editor.value?.draft)
  void load()
})
</script>
<template>
  <h1>模型管理</h1>
  <ConfirmDialog ref="confirmation" />
  <section v-if="budget && routing" class="step">
    <h2>{{available && selected?'正在提供服务':live?'服务暂不可用':scopes[budget.scope]}} · {{selected?describe(selected):'未设置默认模型'}}</h2>
    <p v-if="live">开放范围：{{scopes[budget.scope]}}</p>
    <p v-if="assignments(routing.routes)">单独分配：{{assignments(routing.routes)}}</p>
    <p v-if="budget.site">每日平台预算 {{money(budget.site)}} · 已用 {{money(budget.used)}} · 待结算 {{money(budget.reserved)}}</p>
    <h2>功能模型分配</h2>
    <p>更换默认模型后，未单独分配模型的功能会改用新模型，已单独分配的功能不受影响。</p>
    <label>默认模型<select aria-label="默认模型" v-model="choice.model" :disabled="pending || !!routeReason">
      <option disabled :value="0">请选择已验证模型</option>
      <option v-for="p in candidates('model')" :key="p.version" :value="p.version">{{describe(p)}}</option>
    </select></label>
    <details>
      <summary>为各功能单独选择模型</summary>
      <div class="columns"><label v-for="(title,k) in tasks" :key="k">{{title}}
        <select :aria-label="title" v-model="choice[k]" :disabled="pending || !!routeReason">
          <option :value="0">使用默认模型</option>
          <option v-for="p in candidates(k)" :key="p.version" :value="p.version">{{describe(p)}}</option>
        </select>
      </label></div>
      <small>详解包含整句详解，修复沿用原任务。旧版本仅可在原位置保留。</small>
    </details>
    <small>{{routeReason || (!eligibleProfiles.length?'请先验证模型。':'保存后只影响新请求，不改变开放范围或暂停状态。')}}</small>
    <div class="actions policy">
      <button class="primary" :disabled="pending || !!routeReason || !routeDirty || !choice.model" @click="publish()">保存模型分配</button>
      <button v-if="routeDirty" :disabled="pending" @click="choice={...routing.routes}">撤销分配修改</button>
    </div>
  </section>
  <p>保存配置免费，不会切换模型。检查连接和获取可用模型只访问供应商的模型列表。付费验证会实际调用模型，请先确认预计费用和开放范围。</p>
  <dialog v-if="offer && candidate" ref="modal" aria-labelledby="activation" @cancel.prevent="cancelOffer">
    <h2 id="activation">{{replacing?'更换默认模型为':'启用'}} {{offer.model}}？</h2>
    <p>{{offer.provider}} · {{offer.baseUrl}}<br>确认后，系统将向此地址发送已保存的凭据，请模型解析示例句「Birds fly.」</p>
    <p>预计验证费用 <strong>{{microMoney(offer.maxMicros)}}</strong>，按已保存的单价估算，包含流式请求被拒后可能发起的一次普通请求。估算不是费用上限，实际费用以供应商账单为准。</p>
    <p>当前：{{scopes[offer.current]}}。验证成功才会设为默认模型。失败不切换服务，但可能已产生费用。</p>
    <p>每日北京时间 08:00 重置。每日平台预算 {{microMoney(offer.siteMicros)}}，每人 {{offer.points}} 积分，其中每日追问积分上限为 {{offer.chat}} 积分。验证需本人积分大于 0，按实际用量结算，余额可能为负，次日不结转。{{offer.initialize?'':'沿用现有预算和用量。'}}</p>
    <small>账号 / IP / 平台：每分钟 {{offer.limits.split(',').slice(0,3).join(' / ')}} 次，同时最多 {{offer.limits.split(',').slice(3).join(' / ')}} 个请求。</small>
    <template v-if="offer.initialize">
      <label>每日上限（元）<input inputmode="decimal" v-model="limit" @input="agree=false" :disabled="pending"></label>
      <button v-if="revised!==offer.siteMicros" :disabled="pending || !revised" @click="check(candidate,revised)">重新核算</button>
      <label v-else><input type="checkbox" :disabled="pending" v-model="agree">同意创建以上预算和限制，验证失败也保留</label>
    </template>
    <p v-if="replacing"><strong>使用默认模型的功能将改用新模型并按新价格计费。开放范围、暂停状态和单独分配的模型不变。</strong>{{assignments(offer.routes)}}</p>
    <template v-else>
    <label><input type="radio" :disabled="pending" v-model="everyone" :value="false">仅本人{{offer.current==='OPEN'?'（其他读者将无法使用）':''}}</label>
    <label><input type="radio" :disabled="pending" v-model="everyone" :value="true">向所有已授权读者开放</label>
    </template>
    <div class="actions"><button autofocus @click="cancelOffer">取消</button><button class="primary" :disabled="!approved" @click="activate">{{replacing?'确认付费验证并更换默认模型':'确认付费验证并启用'}}</button></div>
  </dialog>
  <section v-if="firstSave" class="step">
    <h2>首次保存 · 本机安全存储</h2>
    <p>填好模型、API Key 和价格后，点击「保存配置」。首次确认后会生成密钥并加密保存凭据，无需重启。初始化前无法检查连接或获取可用模型。</p>
  </section>
  <section v-else-if="!writable && (!blocked || !stage)" class="step">
    <h2>安全存储未就绪 · 草稿未保存</h2>
    <p>{{privateDraft?'API Key 仅暂留本页密码框，不发送、不保存。确认初始化时清除，重启后须重新输入。':'仅可填写普通字段，不能输入 API Key。'}}暂时无法设置请求头、检查连接、获取可用模型或保存配置。</p>
    <button v-if="restart" :disabled="pending" @click="emit('recheck')">重新检查</button>
    <p v-if="restart" role="status">初始化完成。分开安全备份密钥与数据库，在 IDEA 重启服务一次，用 GitHub 重新登录后返回这里保存草稿。</p>
    <div v-else-if="privateDraft">
      <button class="primary" @click="review">初始化安全存储</button>
      <p>先生成本机主密钥和计费密钥。仅可发放一次，中断也不能补发。若曾丢失密钥、回滚或历史不明，请停止并恢复原件。</p>
      <label><input ref="risk" type="checkbox" v-model="confirmed" :disabled="pending">我已备份并核对原卷、IDEA、环境、外部配置和历史备份，确认从未配置或使用模型、策略或账本，未发过主密钥或计费密钥。</label>
      <button class="initialize" :disabled="!confirmed || pending || blocked" @click="initialize">{{ pending?'正在核验…':'确认初始化' }}</button>
    </div>
    <p v-else-if="!warning && !pending" role="alert">{{ unavailable }}</p>
  </section>
  <div ref="feedback"></div>
  <p v-if="warning" role="alert">{{warning}}</p>
  <p v-if="notice" role="status">{{notice}}</p>
  <section class="step">
    <div class="actions"><h2>模型列表 · {{list.length}}</h2><button v-if="current" :disabled="!writable || blocked || pending || routeDirty" @click="edit()">添加模型</button></div>
    <p v-if="routeDirty">请先保存或撤销模型分配修改。</p>
    <p v-else-if="editDirty">有未保存的修改，保存或放弃后可切换默认模型。</p>
    <table v-if="list.length">
      <thead><tr><th>名称 / 版本</th><th>供应商 / 模型</th><th>状态</th><th>操作</th></tr></thead>
      <tbody><tr v-for="p in list" :key="p.id" :class="{active:current?.id===p.id}">
        <th scope="row">{{p.settings.name}} · v{{p.version}}</th>
        <td>{{p.settings.provider}} · {{p.settings.model}}</td>
        <td>{{p.state==='DELETED'?'已删除':p.state==='DISABLED'?'已停用':selected?.version===p.version?'默认模型':routing?.selected.some(s=>s.version===p.version)?'已单独分配':!p.verified?'已保存，未验证':routing?'已验证，未分配':'已验证'}}</td>
        <td><div class="actions">
          <button :aria-pressed="current?.id===p.id" :disabled="pending || blocked || routeDirty" @click="edit(p)">编辑</button>
          <template v-if="routing && p.state==='ENABLED' && routing.routes.model!==p.version">
            <small v-if="p.headerCount<0">请先更新凭据</small>
            <button v-else-if="p.verified || quick" class="primary" :disabled="pending || blocked || editDirty || routeDirty || (p.verified && !!routeReason)" @click="check(p)">{{p.verified?'设为默认':routing.routes.model?'付费验证并设为默认':'付费验证并启用'}}</button>
            <small v-else>当前无法付费验证，请核对服务状态。</small>
          </template>
        </div></td>
      </tr></tbody>
    </table>
  </section>
  <p v-if="initialized" role="status">安全存储已初始化，请分开备份密钥与数据库。</p>
  <div ref="editorArea" tabindex="-1" @input.capture="invalidateConfirmation" @change.capture="invalidateConfirmation">
    <button v-if="editDirty && !blocked && !restart" :disabled="pending" @click="edit(current,true)">放弃修改</button>
    <ProfileEditor ref="editor" :key="`${current?.id}:${current?.version}:${revision}`" :profile="current" :csrf="csrf"
      :assigned="routing?.selected.some(s=>s.id===current?.id)" :quick="quick || (initialized && !budget && writable)" :first-save="firstSave"
      :route-dirty="routeDirty" :replacing="!!routing?.routes.model" @dirty="editDirty=$event"
      @initialized="initialized=true" @retry-save="writable=true" @recheck="emit('recheck')" :private-draft="privateDraft" :reason="reason" @review="review" :resume="resume"
      :locked="!writable || blocked" :pending="pending" @busy="pending=$event;notice=''" @saved="load" @expired="blocked=true;emit('expired')" @block="blocked=true" />
  </div>
</template>
<style scoped>dialog{padding:22px;width:min(90vw,540px);border:0;border-radius:16px;color:#153d36;overflow-wrap:anywhere;line-height:1.6;box-sizing:border-box}dialog::backdrop{background:#0d292581}dialog input[type=radio]{width:auto}dialog .actions{margin-top:18px;justify-content:flex-end}
table{width:100%;border-collapse:collapse;text-align:left;overflow-wrap:anywhere;margin-top:16px}
th,td{padding:12px 8px;border-bottom:1px solid #c7e6db}
thead{font-size:.9rem;color:#46635e}
.active{background:#eef8f5}
@media(max-width:720px){
  table,tbody,tr,td,th{display:block}
  thead{display:none}
  tr{padding:12px;border-top:1px solid #c7e6db}
  th,td{border:0;padding:4px 0}
}
button[aria-pressed=true]{color:white;background:#10675c}</style>
