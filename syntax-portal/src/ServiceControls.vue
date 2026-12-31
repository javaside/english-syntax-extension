<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import ConfirmDialog from './ConfirmDialog.vue'
import { money } from './display'
import { change, describe, policy, routes, type Policy, type Routing } from './api'

const props=defineProps<{csrf:string,scope:Policy['scope'],notConfigured:boolean}>()
const emit=defineEmits<{expired:[]}>()
const ranges={TRIAL:'仅自己使用',OPEN:'所有已授权用户'}
type Range=keyof typeof ranges
type Action=Range|'PAUSED'|'EMERGENCY'|'RESET'
const current=ref<Policy & {savedScope?:Range}>()
const routing=ref<Routing>()
const pending=ref(false), blocked=ref(false), error=ref(''), notice=ref('')
const scope=computed(()=>current.value?.scope??props.scope)
const resume=computed(()=>current.value?.savedScope??'TRIAL')
const model=computed(()=>routing.value?.selected.find(p=>p.version===routing.value?.routes.model))
const micros=(amount:string)=>BigInt(amount.replace('.',''))
const reason=computed(()=>{
  const d=current.value, r=routing.value
  if(blocked.value || !d || !r) return '请刷新并核对最新配置。'
  if(!d.redis) return '请先恢复 Redis 连接。'
  if(!d.digest) return '请先检查计费密钥。'
  if(!d.compatible || !d.site) return '请先核对积分与预算设置，确认已设置每日费用上限并与当前模型价格相符。'
  if(!d.limits) return '请先配置请求限流。'
  // /routes 隐去头数量，已发布版本也不必是最新草稿。/quota 另核对默认版本凭据。
  if(!model.value || d.model!==r.routes.model || r.selected.some(p=>!p.verified || p.state!=='ENABLED') ||
    Object.values(r.routes).some(v=>v!==0 && !r.selected.some(p=>p.version===v)))
    return '请在模型管理中核对默认模型及任务分配，确保均已启用并验证。'
  if(!d.verified) return '默认模型当前不可用，请核对模型凭据及验证状态。'
  if(props.notConfigured) return '服务配置不可用，请核对任务分配和服务密钥后刷新。'
  if(d.pressure==='ALL' || micros(d.site)-micros(d.used)-micros(d.reserved)<micros(d.minimum)) return '剩余平台预算不足以预留一次基础解析的费用。'
  return ''
})
const dialog=ref<InstanceType<typeof ConfirmDialog>>()
let confirming=false
watch(()=>props.csrf,()=>dialog.value?.cancel())
onBeforeUnmount(()=>dialog.value?.cancel())
async function run(action?:Action){
  if(pending.value || confirming || (action && !props.csrf)) return
  let question:Parameters<InstanceType<typeof ConfirmDialog>['ask']>[0]|undefined
  const d=current.value
  let fields:Record<string,string>|undefined
  if(action==='TRIAL'||action==='OPEN') {
    if(!d || reason.value || !routing.value || action===d.scope) return
    const destinations=routing.value.selected.map(p=>`${describe(p)} · ${p.settings.provider} · ${p.settings.baseUrl}`)
    if(action==='OPEN'||d.scope==='PAUSED') question={
      title:d.scope==='PAUSED'?'恢复服务？':'扩大开放范围？',
      detail:`开放范围：${ranges[action]}。新请求可能产生模型费用，由平台承担。平台每日费用上限：${d.site?money(d.site):'未设置'}。\n${destinations.join('\n')}`,
      label:d.scope==='PAUSED'?'确认恢复':'确认开放'
    }
    fields={scope:action,confirm:action,version:d.version,epoch:d.epoch,model:String(routing.value.routes.model)}
  } else if(action==='RESET') {
    if(!d || blocked.value) return
    question={title:'解除紧急停止？',detail:'学习请求仍保持暂停，模型测试可再次产生费用。',label:'确认解除',danger:true}
    fields={scope:action,confirm:action,epoch:d.epoch}
  } else if(action) {
    if(action==='EMERGENCY') question={title:'紧急停止服务？',detail:'所有新的学习请求和付费模型测试都将停止。已发送的请求仍可能产生费用。',label:'确认紧急停止',danger:true}
    fields={scope:action}
  }
  if(question){
    const csrf=props.csrf
    confirming=true
    try {
      if(!await dialog.value?.ask(question) || !dialog.value || props.csrf!==csrf) return
      if((action==='TRIAL'||action==='OPEN') && reason.value) return
    } finally { confirming=false }
  }
  error.value=notice.value=''
  pending.value=true
  try {
    if(fields){
      const result=await change('scope',props.csrf,fields)
      if(result==='expired') return emit('expired')
      if(result!=='saved'){
        blocked.value=true
        error.value=result==='conflict'?'设置已变更或暂时无法执行此操作，请刷新后核对。':'开放范围未保存，请刷新后核对。'
        return
      }
      notice.value=action==='RESET'?'已解除紧急停止，学习请求保持暂停。':action==='PAUSED'?'已暂停服务。':action==='EMERGENCY'?'已紧急停止。':'开放范围已保存。'
    }
    routing.value=undefined
    const latest=await policy()
    if(!latest) return emit('expired')
    current.value=latest
    const r=await routes()
    if(!r) return emit('expired')
    if(r.version!==latest.version || r.epoch!==latest.epoch) throw Error()
    routing.value=r
    blocked.value=false
  } catch {
    blocked.value=true
    error.value='无法核对最新服务状态，请刷新后确认。'
  } finally { pending.value=false }
}
// Native radio selection precedes change. Keep the published scope selected until read-back.
function choose(event:Event,value:Range){
  const input=event.target as HTMLInputElement
  const previous=input.closest('fieldset')?.querySelector<HTMLInputElement>(`input[value="${scope.value}"]`)
  if(previous) previous.checked=true
  void run(value)
}
onMounted(()=>run())
</script>
<template>
  <section aria-label="服务管理">
    <h2>服务管理</h2>
    <dl>
      <div><dt>当前默认模型</dt><dd>{{ model?describe(model):routing?'未设置':'待核对' }}</dd></div>
      <div><dt>服务状态</dt><dd>{{ scope==='EMERGENCY'?'紧急停止':scope==='PAUSED'?'已暂停':scope==='TRIAL_UNAVAILABLE'?'原试用范围不可用（试用身份已变化）':reason?'运行受限':'运行中' }}</dd></div>
    </dl>
    <fieldset v-if="scope==='TRIAL'||scope==='OPEN'">
      <legend>开放范围</legend>
      <div class="actions">
        <label v-for="(name,key) in ranges" :key="key"><input type="radio" name="scope" :disabled="pending || !!reason" :value="key" :checked="scope===key" @change="choose($event,key)">{{ name }}</label>
      </div>
    </fieldset>
    <template v-else-if="current"><p>恢复服务后的开放范围：{{ ranges[resume] }}</p></template>
    <p v-if="!pending && reason && scope!=='EMERGENCY'" role="alert">无法开启或切换范围：{{ reason }}</p>
    <div class="actions">
      <button v-if="scope==='PAUSED'" class="primary" data-action="resume" :disabled="pending || !!reason" @click="run(resume)">恢复服务</button>
      <button v-else-if="scope!=='EMERGENCY'" data-action="pause" :disabled="pending" @click="run('PAUSED')">暂停服务</button>
    </div>
    <small v-if="scope==='EMERGENCY'">新的学习请求和付费模型测试均已停止。解除紧急停止后，学习服务仍保持暂停。</small>
    <small v-else>暂停服务只阻止新的学习请求，仍允许付费模型测试。紧急停止服务还会阻止新的付费模型测试。</small>
    <small>已发送的请求仍可能产生费用。</small>
    <div class="danger" role="group" aria-label="危险操作">
      <b>危险操作</b>
      <button v-if="scope==='EMERGENCY'" data-action="reset" :disabled="pending || blocked || !current" @click="run('RESET')">解除紧急停止</button>
      <button v-else class="stop" data-action="emergency" :disabled="pending" @click="run('EMERGENCY')">紧急停止服务</button>
    </div>
    <div v-if="pending || notice" role="status">{{ pending?'正在核对服务状态…':notice }}</div>
    <div v-if="error" role="alert">{{ error }}</div>
    <ConfirmDialog ref="dialog" />
  </section>
</template>
<style scoped>
fieldset { padding:0; margin:12px 0; border:0; min-width:0 }
legend { padding:0 }
label,.danger { display:flex; align-items:center; gap:8px; min-height:44px }
input[type=radio] { width:18px; height:18px; min-height:0; margin:0; accent-color:#10675c }
.danger { border-top:1px solid #efd8d0; padding-top:16px; margin-top:16px; flex-wrap:wrap; justify-content:space-between; color:#953219 }
dt { flex-shrink:0 }
</style>
