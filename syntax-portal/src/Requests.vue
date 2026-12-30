<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { requests, type Page } from './api'
const emit=defineEmits<{expired:[]}>()
const page=ref<Page>()
const busy=ref(false)
const failed=ref(false)
const selected=ref(-1)
const clients={ADMIN:'网页试解析',CHROME:'Chrome',IDEA:'IntelliJ IDEA',未知:'未知客户端'}
const states={RESERVED:'等待派发',DISPATCHED:'等待结算',FALLBACK:'等待降级',USED:'已结算',CANCELLED:'已取消',RELEASED:'积分已释放',UNKNOWN:'状态未知'}
const meters={HELD:'预留',UNKNOWN:'费用未知，按上界暂记',ESTIMATE:'估算'}
async function load(cursor?:string){
  if(busy.value) return
  busy.value=true
  failed.value=false
  selected.value=-1
  try {
    page.value=await requests(cursor)
    if(!page.value) emit('expired')
  } catch {
    page.value=undefined
    failed.value=true
  } finally { busy.value=false }
}
onMounted(()=>load())
</script>
<template>
  <a href="/manage">返回概览</a>
  <h1>最近调用</h1>
  <p>近 48 小时 · 按预留时间倒序。插件本地缓存命中和预留前拒绝不入账，供应商缓存按配置计价。若找不到请求，请先核对试用范围、暂停、积分与预算；遇限流请减少并发，稍后再试。</p>
  <p v-if="busy">正在读取账本…</p>
  <p v-else-if="failed" role="alert">读取失败，请检查连接并刷新。</p>
  <template v-else-if="page">
    <p v-if="!page.items.length">暂无调用记录。</p>
    <section class="policy" v-for="(row,i) in page.items" :key="i">
      <small>{{ row.at }} · #{{ row.number }}…</small>
      <h2>{{ clients[row.client] }} · {{ row.task }}</h2>
      <b>{{ states[row.status] }}</b> · {{ row.held!=='0'?`预留 ${row.held} 积分，尚未结算`:row.points==='0'?'未扣分':`已扣 ${row.points} 积分` }}
      <p>全站占用 {{ row.site }} 元（{{ row.attempts.some(a=>a.meter==='UNKNOWN')?'含未知上界，需核对账单':row.status==='RESERVED'||row.attempts.some(a=>a.meter==='HELD')?'含预留':'估算' }}，非实扣）</p>
      <p v-if="!row.attempts.length">未派发，请刷新或核对授权、暂停状态与预算。</p>
      <button v-else :aria-expanded="selected===i" @click="selected=selected===i?-1:i">{{ selected===i?'收起详情':'查看详情' }}</button>
      <div v-if="selected===i">
        <div>模型版本 {{row.modelVersion??'未知'}} · 价格版本 {{row.priceVersion??'未知'}}</div>
        <b v-if="row.client==='ADMIN'">{{ row.trialValid===true?'服务端解析校验通过':row.trialValid===false?'服务端解析校验失败，请检查输入及模型输出格式':'无服务端校验结论' }}</b>
        <article v-for="a in row.attempts" :key="a.ordinal">
          <strong>{{ a.ordinal===1?'首派':'降级' }} · {{ a.result }}</strong>
          <small>{{ a.at }}</small>
          <div>输入 / 输出 / 隐藏 token：{{ a.tokens ?? '无用量明细' }} · 其中缓存输入 {{a.cached??'未知'}}</div>
          <div>{{ meters[a.meter] }} {{ a.yuan }} 元</div>
          <b v-if="a.denied">降级未派发，{{ a.denied==='ACCESS'?'请重新授权设备':'请核对预算、暂停与试用范围' }}</b>
        </article>
        <small>积分按请求结算一次。上游返回不代表解析校验通过，未知费用请核对供应商账单后再重试。</small>
      </div>
    </section>
    <button class="policy" v-if="page.next" @click="load(page.next)">下一页</button>
  </template>
</template>
<style scoped>
article { border-top:1px solid #dde4e7; margin:16px 0; padding-top:12px }
section { overflow-wrap:anywhere; font-variant-numeric:tabular-nums }
</style>
