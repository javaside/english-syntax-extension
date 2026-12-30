<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { change, policy, routes, profiles, describe, type Routing, type Profile, type Policy } from './api'
const routing=ref<Routing>(),available=ref<Profile[]>([]),writable=ref(false)
const labels={model:'默认模型',core:'基础解析',detail:'详解（含整句）',chat:'追问',correction:'纠正'}
const choice=ref({model:0,core:0,detail:0,chat:0,correction:0})
const changed=computed(()=>Object.entries(choice.value).some(([k,v])=>routing.value?.routes[k as keyof typeof labels]!==v))
function candidates(k:keyof typeof labels){
  const previous=routing.value?.selected.find(p=>p.version===routing.value?.routes[k])
  return previous && !available.value.some(p=>p.version===previous.version)?[previous,...available.value]:available.value
}
const destinations=computed(()=>[...new Set(Object.values(choice.value))].filter(Boolean).map(v=>{
  const p=[...available.value,...routing.value?.selected??[]].find(p=>p.version===v)!
  return `${describe(p)} · ${p.settings.provider} · ${p.settings.baseUrl}`
}))
const props=defineProps<{csrf:string}>()
const emit=defineEmits<{expired:[]}>()
const scopes={EMERGENCY:'紧急全停',PAUSED:'已暂停',TRIAL:'仅本人试用',OPEN:'所有授权账号',TRIAL_UNAVAILABLE:'本人身份已变化，请暂停'}
const pressure={OPEN:'',WARN:'已达预算八成。',PRELOAD:'已达预算九成，停止详解。',ALL:'已达或超过预算，停止新派发。'}
const data=ref<Policy>()
const points=ref(''), chat=ref(''), site=ref(''), limits=ref<string[]>([])
const notice=ref(''), error=ref(''), pending=ref(false), blocked=ref(false)
const micros=(v:string)=>{const [whole,fraction='']=v.split('.'); return BigInt(whole+fraction.padEnd(6,'0'))}
const warning=computed(()=>{
  const d=data.value
  if(!d || !/^(0|[1-9]\d{0,8})(\.\d{1,6})?$/.test(site.value)) return ''
  const remaining=micros(site.value)-micros(d.used)-micros(d.reserved)
  if(remaining<=0n) return '预算不超过已用与预留之和，停止新派发。'
  const cap=micros(site.value)
  if(d.site!==site.value && remaining*10n<=cap) return '保存后达到九成预算，将暂停详解。'
  if(d.site!==site.value && remaining*5n<=cap) return '保存后达到八成预算，请核对。'
  if(remaining<micros(d.minimum) || Number(points.value)<d.minimumPoints) return '剩余预算或积分不足一次基础解析预留。'
  const chatVersion=routing.value?.routes.chat || routing.value?.routes.model
  const settings=routing.value?.selected.find(p=>p.version===chatVersion)?.settings
  if(settings && Number(chat.value)<Math.ceil(settings.maxOutput*Number(settings.outputPrice)*Number(settings.exchangeRate)/1000))
    return `追问积分不足以预留 ${settings.maxOutput} 个输出 Token。`
  return ''
})
const dirty=computed(()=>{
  const d=data.value
  return !d || d.site!==site.value || d.points!==points.value || d.chat!==chat.value || d.limits!==limits.value.join(',')
})
const ready=computed(()=>{
  const d=data.value
  return d && writable.value && routing.value?.routes.model && !changed.value && d.scope==='PAUSED' && d.compatible && d.digest && d.redis && routing.value.selected.every(p=>p.verified) && !dirty.value && !pending.value && !blocked.value && d.pressure!=='ALL'
})
let sequence=0
async function run(action:'load'|'save'|'routes'|'PAUSED'|'OPEN'|'TRIAL'|'EMERGENCY'|'RESET') {
  const current=data.value
  if(action==='routes' && !confirm(`确认立即发布以下模型？不改变开放范围，供应商或基址变化需重新授权。\n${destinations.value.join('\n')}`)) return
  if(action==='RESET' && !confirm('确认解除紧急全停？普通请求仍暂停，允许单次付费试解析。')) return
  const enabling=action==='OPEN'||action==='TRIAL'
  if(enabling && (!ready.value || !window.confirm(`确认向${action==='OPEN'?'所有授权账号':'本人授权设备'}开放付费请求并承担费用？\n${destinations.value.join('\n')}`))) return
  const id=++sequence
  pending.value=true
  notice.value=error.value=''
  try {
    if(action!=='load') {
      const result=action==='routes'?await change('routes',props.csrf,{
        ...Object.fromEntries(Object.entries(choice.value).map(([k,v])=>[k,String(v)])),version:current!.version,epoch:current!.epoch,confirm:'ROUTE'
      }):await change(action==='save'?'quota':'scope',props.csrf,action==='PAUSED'||action==='EMERGENCY'?{scope:action}:
        action==='RESET'?{scope:action,confirm:action,epoch:current!.epoch}:
        action==='save'?{version:current!.version,points:points.value,chat:chat.value,site:site.value,limits:limits.value.join(',')}:
        {scope:action,confirm:action,version:current!.version,epoch:current!.epoch,model:String(routing.value!.routes.model)})
      if(id!==sequence) return
      if(result==='expired') return emit('expired')
      if(result==='invalid') { error.value=action!=='save'?'请刷新并核对已验证版本与开放范围。':'请填正数。追问不得超过总积分；金额最多 9 位整数、6 位小数。'; return }
      if(result==='conflict') { blocked.value=true; error.value='版本冲突或启用条件未满足，请刷新核对后再操作。'; return }
      notice.value=action==='routes'?'已发布，服务范围未变。':action==='PAUSED'?'已暂停新请求。':action==='save'?'已保存，服务范围未变。':'已更新服务范围。'
      data.value=undefined
    }
    const d=await policy()
    if(id!==sequence) return
    if(!d) return emit('expired')
    routing.value=undefined
    if(d.site && d.digest){
      const [r,list]=await Promise.all([routes(),profiles()])
      if(id!==sequence) return
      if(!r || !list) return emit('expired')
      if(r.version!==d.version || r.epoch!==d.epoch) throw Error()
      writable.value=list.writable
      if(!list.writable) error.value='请在模型管理核对主密钥并恢复原件。'
      routing.value=r;choice.value={...r.routes}
      available.value=list.profiles.filter(p=>list.writable && p.state==='ENABLED' && p.verified && p.headerCount>=0)
    }
    data.value=d
    blocked.value=false
    points.value=d.points; chat.value=d.chat; site.value=d.site??''
    limits.value=(d.limits??'60,120,120,4,8,8').split(',')
  } catch {
    if(id!==sequence) return
    data.value=undefined
    error.value='无法核对最新状态，请检查服务连接并刷新。'
  } finally { if(id===sequence) pending.value=false }
}
onMounted(()=>run('load'))
</script>
<template>
  <a href="/manage">返回概览</a>
  <h1>积分与预算</h1>
  <section class="step">
    <h2>服务范围 · <span v-if="data">{{ scopes[data.scope] }}</span></h2>
    <div class="actions">
      <button class="stop" @click="run('PAUSED')">暂停新请求</button>
      <button v-if="data?.scope==='EMERGENCY'" @click="run('RESET')">解除全停，保持暂停</button>
      <button v-else-if="data?.site" class="stop" @click="run('EMERGENCY')">紧急全停（含试解析）</button>
      <button :disabled="!ready" @click="run('TRIAL')">仅本人试用</button>
      <button :disabled="!ready || !data?.tried" @click="run('OPEN')">向所有授权账号开放</button>
    </div>
    <small>暂停不撤回已派发请求。先验证模型，再仅本人试用；切换范围前请暂停。</small>
    <div v-if="notice" role="status">{{ notice }}</div>
    <div v-if="error" role="alert">{{ error }}</div>
    <template v-if="data">
      <div v-if="!data.site">请先保存预算，再试解析。</div>
      <div v-else-if="!routing?.routes.model">试解析后，请在下方选择并发布默认模型。</div>
      <a href="/manage/models">模型管理</a>
      <div v-if="!data.digest || !data.redis" role="alert">请部署者检查{{ !data.digest?'账本摘要密钥':'Redis' }}。仍可保存预算。</div>
      <div v-if="!data.compatible" role="alert">策略与当前价格不兼容，请检查数据库，不能覆盖。</div>
      <a v-if="data.model && data.site" href="/manage/test">试解析</a>
      <a v-if="!data.model" href="/manage/models">先保存模型草稿</a>
    </template>
  </section>
  <template v-if="data">
    今日全站估算：已用 {{ data.used }} 元 · 预留 {{ data.reserved }} 元 · 上限 {{ data.site??'未设置' }} {{ data.site?'元':'' }}
    <div v-if="pressure[data.pressure]" role="alert">{{ pressure[data.pressure] }}</div>
    <section v-if="routing" class="policy">
      <h2>任务分配 · 第 {{routing.epoch}} 代</h2>
      <p>只可新选已验证的启用版本。编辑不切换，原位置可保留旧版。修复沿用原任务。变更供应商或基址后需在插件重新授权。</p>
      <div class="columns">
        <label v-for="(title,k) in labels" :key="k">{{title}}
          <select :aria-label="title" v-model="choice[k]" :disabled="pending || blocked">
            <option :value="0" :disabled="k==='model'">{{k==='model'?'请选择':'继承默认'}}</option>
            <option v-for="p in candidates(k)" :value="p.version" :key="p.version">{{describe(p)}}</option>
          </select>
        </label>
      </div>
      <div v-for="dest in destinations" :key="dest">{{dest}}</div>
      <small>发布立即影响新请求。请先保存预算修改。向所有账号开放前，须用同一组分配仅本人试用，再暂停。</small>
      <button class="primary" :disabled="!writable || !choice.model || !changed || pending || blocked || dirty" @click="run('routes')">发布任务分配</button>
    </section>
    <form v-if="data.model && data.compatible" class="policy" @submit.prevent="run('save')">
      <div class="columns">
        <section>
          <h2>每日上限 · 00:00 UTC 重置</h2>
          <label>每人每日积分<input v-model="points" inputmode="numeric" required pattern="[1-9][0-9]{0,15}"></label>
          <label>其中追问上限<input v-model="chat" inputmode="numeric" required pattern="[1-9][0-9]{0,15}"></label>
          <label>全站每日预算（元）<input v-model="site" inputmode="decimal" required maxlength="16"></label>
          <small>基础解析预留参考：{{ data.minimumPoints }} 积分、{{ data.minimum }} 元。未发布时仅为参考，实际按所选版本和输入计算。修复和降级可能另计费。</small>
          <div v-if="warning" role="alert">{{ warning }}</div>
        </section>
        <section>
          <template v-for="(title,i) in ['每分钟请求数','同时在途请求数']" :key="title">
            <h2>{{ title }}</h2>
            <div class="windows"><label v-for="(name,j) in ['每账号','每 IP','全站']" :key="name">{{ name }}
              <input v-model="limits[i*3+j]" :aria-label="title+name" required inputmode="numeric" pattern="[1-9][0-9]{0,8}">
            </label></div>
          </template>
          <small>首次保存保持暂停。修改立即作用于所有账号的新请求，不重置用量、限流窗口或服务范围。</small>
          <button class="primary" :disabled="pending || blocked || !dirty">保存预算与限流</button>
        </section>
      </div>
    </form>
  </template>
</template>
