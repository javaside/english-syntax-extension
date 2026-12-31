<script setup lang="ts">
import { computed } from 'vue'
import type { Overview } from './api'
import ServiceControls from './ServiceControls.vue'

import { diagnosis, money, taskLabel } from './display'

const metrics={users:'用户数',calls:'请求数',success:'成功',failures:'失败',points:'消耗积分',running:'当前执行中',waiting:'当前等待中'}
type Stats=Record<Exclude<keyof typeof metrics,'points'>,number> & {
  points:string,recent:{number:string,at:string,task:string,result:string}[]
}
const props=defineProps<{data:Overview & {stats?:Stats},csrf:string}>()
const emit=defineEmits<{expired:[]}>()
const labels={database:'数据库',redis:'限流服务（Redis）',model:'模型',ledger:'计费密钥',limits:'请求限流',policy:'积分与预算',trial:'模型测试'}
const statuses={VERIFIED:'验证通过',FAILED:'测试失败',DRAFT:'草稿待验证',AVAILABLE:'可用',UNAVAILABLE:'连接异常',MISSING:'未设置',CONFIGURED:'已配置',INCOMPATIBLE:'设置需调整',NOT_RUN:'尚未进行'}
const healthy=(status:string)=>['AVAILABLE','CONFIGURED','VERIFIED'].includes(status)
const issues=computed(()=>Object.values(props.data.checks).filter(value=>!healthy(value)).length)
const steps={CHECK_REDIS:'请检查 Redis 连接，恢复后刷新页面。',SET_MODEL:'请在模型管理中保存并验证模型。',CHECK_LEDGER:'请检查计费密钥。',SET_POLICY:'请核对积分与预算设置。',RUN_TEST:'模型测试需要确认费用，紧急停止期间无法测试。',SET_SCOPE:'请核对模型测试结果与开放范围。'}
const alerts={AVAILABLE:'',NOT_CONFIGURED:'服务未开通。',PAUSED:'',SCOPE:'账号不在试用范围内。',COOLDOWN:'连续中断，账号保护性暂停。',SITE:'平台预算不足，请核对待结算金额并等待重置。',PERSONAL:'个人积分不足，请等待重置。'}

const beijing=new Intl.DateTimeFormat('zh-CN',{timeZone:'Asia/Shanghai',dateStyle:'short',timeStyle:'medium',hourCycle:'h23'})
const micros=(v:string)=>BigInt(v.replace('.',''))
const progress=computed(()=>{
  const {used,reserved,limit}=props.data.budget
  if(!limit) return
  const total=micros(used)+micros(reserved), cap=micros(limit)
  const left=cap>total?cap-total:0n
  return {remaining:`${left/1000000n}.${String(left%1000000n).padStart(6,'0')}`,percent:cap?Number(total*1000n/cap)/10:undefined}
})
</script>
<template>
  <h1>数据概览</h1>
  <div class="dashboard">
    <div class="columns">
      <ServiceControls :csrf="csrf" :scope="data.scope" :not-configured="data.availability==='NOT_CONFIGURED'" @expired="emit('expired')" />
      <section>
        <h2>平台预算</h2>
        <small>每日北京时间 08:00 重置</small>
        <dl class="money">
          <div><dt>今日已用</dt><dd>{{ money(data.budget.used) }}</dd></div>
          <div><dt>待结算</dt><dd>{{ money(data.budget.reserved) }}</dd></div>
          <div><dt>剩余</dt><dd>{{ progress?money(progress.remaining):'—' }}</dd></div>
          <div><dt>每日费用上限</dt><dd>{{ data.budget.limit?money(data.budget.limit):'未设置' }}</dd></div>
        </dl>
        <template v-if="progress?.percent!==undefined">
          <b>预算使用率（含待结算） {{ progress.percent }}%</b>
          <progress aria-label="预算使用率（含待结算）" max="100" :value="progress.percent"></progress>
        </template>
        <small>已用金额为估算值，费用未知时可能按上限暂记。实际扣费以供应商账单为准。</small>
        <div v-if="data.availability && alerts[data.availability]" role="alert">{{ alerts[data.availability] }}</div>
      </section>
    </div>
    <section>
      <details :open="issues>0">
        <summary>系统状态 · {{ issues?`${issues} 项需关注`:'全部正常' }}</summary>
        <div v-if="issues" role="alert">{{ steps[data.nextAction] }}</div>
        <dl><div v-for="(label,key) in labels" :key="key"><dt>{{ label }}</dt><dd :class="{ok:healthy(data.checks[key])}">{{ statuses[data.checks[key]] }}</dd></div></dl>
      </details>
    </section>
    <section>
      <h2>今日使用情况</h2>
      <small>从最近一次北京时间 08:00 起统计，不含管理测试。请求数不等于实际调用次数。执行中和等待中的请求数为当前快照。</small>
      <dl v-if="data.stats" class="metrics"><div v-for="(label,key) in metrics" :key="key"><dt>{{ label }}</dt><dd>{{ data.stats[key] }}</dd></div></dl>
      <small v-else>暂无统计数据</small>
    </section>
    <section>
      <h2>今日最近 5 条失败记录 · 北京时间</h2>
      <small v-if="!data.stats">暂无统计数据</small>
      <small v-else-if="!data.stats.recent.length">暂无失败记录</small>
      <div v-else v-for="item in data.stats.recent" :key="item.number+item.at" class="incident">
        <time :datetime="item.at">{{ beijing.format(new Date(item.at)) }}</time>
        <span>{{ item.number }} · {{ taskLabel(item.task) }}</span><span>{{ diagnosis(item.result) }}</span>
      </div>
    </section>
  </div>
</template>
<style scoped>
.dashboard,.metrics,.incident { display:grid; gap:20px; font-variant-numeric:tabular-nums }
.columns { align-items:stretch }
progress { display:block; width:100%; margin:8px 0; accent-color:#10675c }
summary { cursor:pointer; font-weight:600 }
.metrics { grid-template-columns:repeat(auto-fit,minmax(min(105px,100%),1fr)) }
.metrics div { display:block }
.metrics dd { font-size:22px; color:inherit }
.incident { grid-template-columns:repeat(auto-fit,minmax(min(180px,100%),1fr)); padding:12px 0; border-top:1px solid #dde4e7; gap:6px }
</style>
