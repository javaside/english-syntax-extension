<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { diagnosis, money, taskLabel } from './display'
import { requests, type Page, type RequestFilters } from './api'

type Row = Page['items'][number]
const emit = defineEmits<{ expired: [] }>()
const page = ref<Page>()
const busy = ref(false)
const failed = ref(false)
const selected = ref(-1)
const defaults = { search:'', task:'', status:'', since:'' } as const
const draft = ref<RequestFilters>({...defaults})
const applied = ref<RequestFilters>({...defaults})
const cursors = ref<string[]>([])
const clients = {ADMIN:'网页模型测试', CHROME:'Chrome', IDEA:'IntelliJ IDEA', 未知:'未知客户端'}
const tasks = ['CORE','DETAIL','SENTENCE_DETAILS','CHAT','CORRECTION','REPAIR'] as const
const states = {RESERVED:'等待调用', DISPATCHED:'等待结算', FALLBACK:'等待重试', USED:'已结算', CANCELLED:'已取消', RELEASED:'预留已退回', FAILED:'失败'}
const meters = {HELD:'预留上限', UNKNOWN:'费用待确认，按上限暂记', ESTIMATE:'估算'}
const clock = new Intl.DateTimeFormat('sv-SE', {timeZone:'Asia/Shanghai', dateStyle:'short', timeStyle:'medium'})
const beijing = (iso:string) => clock.format(new Date(iso))
const duration = (ms?:number|null) => ms == null ? '—' : `${ms} ms`
const pending = (row:Row) => ['RESERVED','DISPATCHED','FALLBACK'].includes(row.status)
type Attempt = Row['attempts'][number]
const notSent = (a:Attempt) => a.outcome==='NOT_SENT' || (a.outcome==null && a.reason==='NOT_SENT')
const noCharge = (a:Attempt) => notSent(a) && a.meter==='ESTIMATE' && Number(a.yuan)===0
function callResult(row:Row) {
  if (row.client==='ADMIN' && row.trialValid!=null) return row.trialValid ? '解析校验通过' : '解析校验失败'
  if (row.status==='RESERVED' || row.status==='FALLBACK') return states[row.status]
  const last=row.attempts[row.attempts.length-1]
  if (row.status==='CANCELLED' || last?.outcome==='CANCELLED' || last?.outcome==='UNVERIFIED_CANCELLED' || last?.reason==='CANCELLED') return '已取消'
  if (last?.outcome==='AWAITING_CALLBACK') return '等待回调'
  if (last?.denied) return '调用失败 · 未重试'
  if (last && notSent(last)) return row.attempts.length>1 ? '重试未发送' : '未发送'
  if (last?.outcome==='USED' || last?.outcome==='UNVERIFIED_USED' || last?.reason==='SUCCESS') return '供应商已返回'
  if (last?.outcome==='PLATFORM_ERROR' || last?.outcome==='CAPABILITY_REJECTED' ||
      ['STREAM_REJECTED','AUTH','BALANCE','RATE_LIMIT','REQUEST','PROVIDER','TIMEOUT','TRANSPORT','RESPONSE','MISSING_USAGE','LENGTH','FILTER','OVERFLOW'].includes(last?.reason ?? '')) return '调用失败'
  if (row.status==='USED') return '供应商已返回'
  if (row.status==='DISPATCHED' && !last?.outcome) return '调用中'
  if (row.status==='RELEASED' && !last) return '未发起'
  return '结果未知'
}
function costLabel(row:Row) {
  if (row.attempts.length && row.attempts.every(noCharge)) return '未发送，未产生费用'
  if (row.attempts.some(a => a.meter === 'UNKNOWN')) return meters.UNKNOWN
  if (row.status === 'RESERVED' || row.attempts.some(a => a.meter === 'HELD')) return meters.HELD
  return row.attempts.length ? meters.ESTIMATE : '未调用'
}

async function load(history?:string[]) {
  if (busy.value) return
  if (history) draft.value = {...applied.value}
  else applied.value = {...draft.value}
  cursors.value = history ?? []
  busy.value = true
  failed.value = false
  selected.value = -1
  try {
    page.value = await requests(cursors.value[cursors.value.length-1], applied.value)
    if (!page.value) emit('expired')
  } catch {
    page.value = undefined
    failed.value = true
  } finally { busy.value = false }
}
function reset() {
  draft.value = {...defaults}
  void load()
}
onMounted(() => load())
</script>

<template>
  <div class="records">
    <h1>调用记录</h1>
    <p>可筛选近 48 小时的调用记录，最新记录排在前面。时间均为北京时间。</p>
    <form @submit.prevent="load()">
      <label class="search">搜索
        <input v-model="draft.search" type="search" name="search" maxlength="160" placeholder="请求编号、用户编号或模型" autocomplete="off">
      </label>
      <label>功能
        <select v-model="draft.task" name="task">
          <option value="">全部功能</option>
          <option v-for="key in tasks" :key="key" :value="key">{{ taskLabel(key) }}</option>
        </select>
      </label>
      <label>状态
        <select v-model="draft.status" name="status">
          <option value="">全部状态</option>
          <option v-for="(label,key) in states" :key="key" :value="key">{{ label }}</option>
        </select>
      </label>
      <label>时间范围
        <select v-model="draft.since" name="since">
          <option value="">近 48 小时</option>
          <option v-for="h in [1,3,6,12,24]" :key="h" :value="h">近 {{ h }} 小时</option>
        </select>
      </label>
      <div class="controls">
        <button class="apply" :disabled="busy">筛选</button>
        <button type="button" :disabled="busy" @click="draft.status='FAILED';load()">只看失败</button>
        <button type="button" :disabled="busy" @click="reset">重置</button>
      </div>
    </form>
    <p v-if="page && !busy && JSON.stringify(draft)!==JSON.stringify(applied)" role="status">筛选修改尚未应用。点击「筛选」更新结果，翻页将恢复原条件。</p>
    <p v-if="busy" role="status">正在读取调用记录…</p>
    <p v-else-if="failed" role="alert">读取失败，请检查筛选条件或网络连接后重新筛选。</p>
    <template v-else-if="page">
      <p v-if="!page.items.length" role="status">暂无符合条件的调用记录。</p>
      <section v-else aria-label="筛选结果">
        <table aria-label="调用记录">
          <thead><tr>
            <th>请求编号 / 记录时间</th><th>用户 / 客户端</th><th>使用功能 / 模型</th>
            <th>调用结果</th><th>积分消耗</th><th>本次预算占用</th><th>操作</th>
          </tr></thead>
          <tbody v-for="(row,i) in page.items" :key="i">
            <tr class="summary" :class="{open:selected===i}">
              <td data-label="请求编号 / 记录时间"><div><code>#{{ row.number }}</code><small>{{ beijing(row.at) }}</small></div></td>
              <td data-label="用户 / 客户端"><div><code>{{ row.userRef ?? '—' }}</code><small>{{ clients[row.client] }}</small></div></td>
              <td data-label="使用功能 / 模型"><div>{{ taskLabel(row.task) }}<small>{{ row.model || '—' }}</small></div></td>
              <td data-label="调用结果"><b>{{ callResult(row) }}</b></td>
              <td data-label="积分消耗"><div>
                <b v-if="row.status==='USED'" class="settled">已结算</b>
                <small v-if="pending(row)">积分尚未结算<span v-if="row.held!=='0'"> · 预留 {{ row.held }} 积分</span></small>
                <small v-else>{{ row.points==='0' ? '未扣分' : `已扣 ${row.points} 积分` }}</small>
              </div></td>
              <td data-label="本次预算占用"><div>{{ money(row.site) }}<small :class="{warn:row.attempts.some(a=>a.meter==='UNKNOWN')}">{{ costLabel(row) }}</small></div></td>
              <td><button :aria-expanded="selected===i" @click="selected=selected===i ? -1 : i">{{ selected===i ? '收起详情' : '查看详情' }}</button></td>
            </tr>
            <tr v-if="selected===i"><td colspan="7" class="details">
              <div>供应商 {{ row.provider || '—' }} · 模型版本 {{ row.modelVersion ?? '未知' }} · 价格版本 {{ row.priceVersion ?? '未知' }}</div>
              <div>排队 {{ duration(row.queueMs) }} · 调用及结算耗时 {{ duration(row.elapsedMs) }}（从首次调用到结算完成，包含重试，不含首次调用前的排队时间）</div>
              <b v-if="row.client==='ADMIN' && row.trialValid!=null">{{ row.trialValid ? '解析校验通过' : '解析校验失败，请检查输入及模型输出格式' }}</b>
              <div v-if="!row.attempts.length">{{ row.status==='RESERVED' ? '等待调用，尚无调用记录。' : '暂无调用明细。' }}</div>
              <article v-for="a in row.attempts" :key="a.ordinal">
                <b>{{ a.ordinal===1 ? '首次调用' : `第 ${a.ordinal-1} 次重试` }} · {{ diagnosis(a.result) }}</b>
                <small>{{ beijing(a.at) }} 北京时间</small>
                <div>Token（输入 / 输出 / 隐藏）：{{ a.tokens ?? '无用量明细' }} · 其中缓存输入 {{ a.cached ?? '未知' }}</div>
                <div :class="{warn:a.meter==='UNKNOWN'}">{{ noCharge(a) ? '未发送，未产生费用' : meters[a.meter] }} {{ money(a.yuan) }}</div>
                <b v-if="a.denied" class="warn">未能重试，{{ a.denied==='ACCESS' ? '请核对设备状态与账号权限' : '请检查预算、服务是否暂停及试用范围' }}</b>
              </article>
              <small v-if="row.attempts.length">供应商已返回结果不代表解析校验通过。</small>
            </td></tr>
          </tbody>
        </table>
      </section>
      <div class="pager">
        <button :disabled="!cursors.length" @click="load(cursors.slice(0,-1))">上一页</button>
        <span>第 {{ cursors.length+1 }} 页</span>
        <button :disabled="!page.next" @click="page.next && load([...cursors,page.next])">下一页</button>
      </div>
    </template>
    <small>每个请求只结算一次积分。预算占用不代表实际扣款，实际费用以供应商账单为准。插件直接使用本地缓存或请求在预留预算前被拒绝时，不会生成记录。</small>
  </div>
</template>

<style scoped>
.records { container-type:inline-size; min-width:0; overflow-wrap:anywhere; font-variant-numeric:tabular-nums }
p { margin-bottom:18px }
form { display:grid; grid-template-columns:minmax(220px,2fr) 1fr 1.25fr 1fr auto; gap:12px; align-items:end; margin-bottom:20px }
label { min-width:0; font-size:14px; font-weight:600 }
input,select { width:100%; letter-spacing:normal; margin:5px 0 0; padding:8px; min-height:44px; font-weight:400 }
.controls { display:flex; gap:8px }
button { min-height:44px; padding:7px 13px; white-space:nowrap }
.apply { background:#10675c; color:white; border-color:#10675c }
.apply:hover { background:#0c5048 }
section { padding:0; overflow:hidden; border-radius:12px }
table { width:100%; table-layout:fixed; border-collapse:collapse; text-align:left; font-size:14px }
th,td { padding:15px 12px; vertical-align:top }
th { background:#f1f5f6; color:#455c64; font-size:13px }
th:first-child { width:21% }
th:last-child { width:110px }
td { border-top:1px solid #dde4e7 }
td button { padding:5px 10px; min-height:36px; font-size:14px; color:#10675c }
code { font-size:14px }
small { display:block; font-size:13px; margin:4px 0 0 }
.records > small { margin-top:16px }
.settled { color:#10675c }
.warn { color:#984509 }
.open,.details { background:#f3f9f8 }
.details { padding:16px 20px; line-height:1.85 }
article { margin:12px 0; border-top:1px solid #d7e5e2; padding-top:12px }
.pager { display:flex; align-items:center; gap:12px; justify-content:flex-end; flex-wrap:wrap; margin-top:16px }
@container (max-width: 920px) {
  form { grid-template-columns:repeat(3,minmax(0,1fr)) }
  .search { grid-column:span 2 }
  .controls { grid-column:1/-1; flex-wrap:wrap; justify-content:end }
  section { background:none; border:none; overflow:visible }
  table,tbody,tr,td { display:block }
  thead { position:absolute; width:1px; height:1px; overflow:hidden; clip-path:inset(50%) }
  tbody { margin-bottom:12px; background:white; border:1px solid #dde4e7; border-radius:12px; overflow:hidden }
  .summary { padding:12px 16px }
  .summary td { display:flex; justify-content:space-between; gap:12px; text-align:right; border:none; padding:5px 0 }
  .summary td::before { content:attr(data-label); flex:none; color:#536575 }
  td button { width:100%; min-height:44px }
  .summary td:last-child::before { display:none }
  .details { padding:14px }
}
@container (max-width: 520px) {
  form { grid-template-columns:repeat(2,minmax(0,1fr)) }
  .controls button { flex:1 0 max-content; padding-inline:4px }
  input,select { font-size:16px }
}
</style>
