<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { money } from './display'
import { change, policy, type Policy } from './api'
const props=defineProps<{csrf:string}>()
const emit=defineEmits<{expired:[],dirty:[value:boolean]}>()
const pressure={OPEN:'',WARN:'预算使用率（含待结算）已达到 80%。',PRELOAD:'预算使用率（含待结算）已达到 90%，详解已暂停。',ALL:'已达或超过预算，不再向模型发送新请求。'}
const data=ref<Policy>()
const points=ref(''), chat=ref(''), site=ref(''), limits=ref<string[]>([])
const notice=ref(''), error=ref(''), pending=ref(false), blocked=ref(false)
const defaults='60,120,120,4,8,8'
const amount=/^(0|[1-9]\d{0,8})(\.\d{1,6})?$/
const micros=(v:string)=>{const [whole,fraction='']=v.split('.'); return BigInt(whole+fraction.padEnd(6,'0'))}
const warning=computed(()=>{
  const d=data.value
  if(!d || !amount.test(site.value)) return ''
  const cap=micros(site.value), remaining=cap-micros(d.used)-micros(d.reserved)
  const prefix=d.site!==site.value?'保存后，':''
  if(remaining<=0n) return prefix+'已用和待结算金额之和达到或超过平台预算，平台将停止发送新的模型请求。'
  if(remaining<micros(d.minimum)) return prefix+'剩余平台预算不足以预留一次基础解析的费用。'
  if(d.site!==site.value && remaining*10n<=cap) return '保存后，预算使用率（含待结算）将达到 90%，详解将暂停。'
  if(d.site!==site.value && remaining*5n<=cap) return '保存后，预算使用率（含待结算）将达到 80%，请核对每日费用上限。'
  return ''
})
const dirty=computed(()=>{
  const d=data.value
  return !!d && ((d.site??'')!==site.value || d.points!==points.value || d.chat!==chat.value || (d.limits??defaults)!==limits.value.join(','))
})
watch(dirty,value=>emit('dirty',value))
const reason=computed(()=>{
  if(pending.value) return '正在处理，请稍候。'
  if(blocked.value || !data.value) return '请刷新后核对最新设置。'
  if(!data.value.model) return '请先在模型管理中保存模型草稿。'
  if(!data.value.compatible) return '积分与预算设置和当前模型价格不符，暂时无法保存。请检查数据库中的设置。'
  if(!dirty.value) return '尚无修改。'
  if(![points.value,chat.value].every(v=>/^[1-9]\d{0,15}$/.test(v))) return '积分与追问额度须为最多 16 位正整数。'
  if(BigInt(chat.value)>BigInt(points.value)) return '每日追问积分上限不得超过每日积分总额。'
  if(!amount.test(site.value) || !micros(site.value)) return '预算须为正数，最多 9 位整数、6 位小数。'
  if(!limits.value.every(v=>/^[1-9]\d{0,8}$/.test(v))) return '请求限制须为最多 9 位正整数。'
  return ''
})
async function run(save=false){
  const d=data.value
  if(pending.value || (save && (!d || reason.value))) return
  pending.value=true
  notice.value=error.value=''
  try {
    if(save && d){
      const result=await change('quota',props.csrf,{version:d.version,points:points.value,chat:chat.value,site:site.value,limits:limits.value.join(',')})
      if(result==='invalid'){error.value='未保存，请核对积分、金额与请求限制。';return}
      if(result!=='saved'){
        blocked.value=true
        if(result==='expired') return emit('expired')
        error.value='设置已变更，本次修改未保存。请刷新后核对。'
        return
      }
      notice.value='已保存，适用于新请求。已用额度不重置。'
      data.value=undefined
    }
    const latest=await policy()
    if(!latest){blocked.value=true;return emit('expired')}
    data.value=latest
    points.value=latest.points; chat.value=latest.chat; site.value=latest.site??''
    limits.value=(latest.limits??defaults).split(',')
  } catch {
    blocked.value=true
    error.value='无法核对最新状态，请检查连接并刷新后确认。'
  } finally {pending.value=false}
}
onMounted(()=>run())
</script>
<template>
  <h1>积分与预算</h1>
  <div v-if="pending || notice" role="status">{{ pending?'正在核对积分与预算设置…':notice }}</div>
  <div v-if="error" role="alert">{{ error }}</div>
  <template v-if="data">
    <p>今日平台预算：已用 {{ money(data.used) }} · 待结算 {{ money(data.reserved) }} · 上限 {{ data.site?money(data.site):'未设置' }}<br>
      <small>平台预算与个人积分每日北京时间 08:00 重置。费用为估算值，实际扣费以供应商账单为准。</small>
    </p>
    <div v-if="pressure[data.pressure]" role="alert">{{ pressure[data.pressure] }}</div>
    <div v-if="!data.digest || !data.redis" role="alert">请检查{{ !data.digest?'计费密钥':' Redis 连接' }}。</div>
    <div v-if="!data.model || !data.compatible" role="alert">{{ reason }}</div>
    <form v-else class="policy" @submit.prevent="run(true)" @input="notice=error=''">
      <fieldset class="columns" :disabled="pending || blocked">
        <section>
          <h2>个人积分</h2>
          <label>每位用户每日积分总额<input v-model="points" inputmode="numeric" required pattern="[1-9][0-9]{0,15}"></label>
          <label>每日追问积分上限<input v-model="chat" inputmode="numeric" required pattern="[1-9][0-9]{0,15}"></label>
          <small>追问积分计入每日积分总额。发起请求时，个人积分余额须大于 0；追问时，追问积分余额也须大于 0。积分按实际用量结算，余额可能为负，次日不结转。</small>
          <h2>平台预算</h2>
          <label>每日费用上限（元）<input v-model="site" inputmode="decimal" required maxlength="16"></label>
          <small>平台按每次请求的费用上限预留预算。一次基础解析的参考预留金额为 {{ money(data.minimum) }}，实际金额取决于模型版本和输入内容。修复和降级可能另收费。</small>
          <div v-if="warning" role="alert">{{ warning }}</div>
        </section>
        <section>
          <template v-for="(title,i) in ['每分钟最大请求数','最大并发请求数']" :key="title">
            <h2>{{ title }}</h2>
            <div class="windows"><label v-for="(name,j) in ['每位用户','每个 IP 地址','整个平台']" :key="name">{{ name }}
              <input v-model="limits[i*3+j]" :aria-label="title+name" required inputmode="numeric" pattern="[1-9][0-9]{0,8}">
            </label></div>
          </template>
          <small>保存后，新设置立即适用于所有用户的新请求，已用额度和限流计时不会重置。</small>
          <button class="primary" :disabled="!!reason" aria-describedby="quota-reason">保存设置</button>
          <small id="quota-reason" aria-live="polite">{{ reason || '有未保存的修改。' }}</small>
        </section>
      </fieldset>
    </form>
  </template>
</template>
<style scoped>
fieldset { border:0; margin:0; padding:0; min-width:0 }
</style>
