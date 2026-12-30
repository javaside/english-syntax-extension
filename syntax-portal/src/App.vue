<script setup lang="ts">
import { onMounted, onUnmounted, ref } from 'vue'
import * as api from './api'
import Dashboard from './Dashboard.vue'
import Models from './Models.vue'
import Quota from './Quota.vue'
import Trial from './Trial.vue'
import Requests from './Requests.vue'
const requestsPage=location.pathname==='/manage/requests'
const trialPage=location.pathname==='/manage/test'
const quotaPage = location.pathname==='/manage/quota' || trialPage || requestsPage
const modelPage = location.pathname==='/manage/models'
const catalog = ref<api.Catalog>()
// Only public settings survive an in-page restart check, never credential inputs.
const restartDraft = ref<api.Profile['settings']>()

const state = ref<api.Session>()
const snapshot = ref<api.Overview>()
const busy = ref(false)
const notice = ref('')
const failure = ref('')
const input = ref<HTMLInputElement>()
let timer: number
let generation = 0

function clear() {
  generation++
  window.clearTimeout(timer)
  catalog.value = undefined
  state.value = undefined
  snapshot.value = undefined
  busy.value = false
}

async function refresh(action?:api.Action, background=false) {
  if (busy.value) return
  if(action==='lock' || action==='logout') restartDraft.value=undefined
  const current = state.value
  const code = input.value?.value.trim() ?? ''
  if (input.value) input.value.value = ''
  if (!background) clear()
  const id = generation
  if (!background) busy.value = true
  notice.value = failure.value = ''
  try {
    if (action && current) {
      const result = await api.submit(action,current.csrfToken,code)
      if (id!==generation) return
      notice.value = result
    }
    let next = await api.session()
    if (id!==generation) return
    if (next.stage==='READY' && !background && !quotaPage) {
      state.value = next
      const data = modelPage ? await api.models() : await api.overview()
      if (id!==generation) return
      if (!data) {
        next = await api.session()
        if (id!==generation) return
        if (next.stage==='READY') throw Error()
      }
      if (data && 'provider' in data) catalog.value=data
      else snapshot.value=data
    }
    state.value = next
    if(next.stage==='SIGN_IN_REQUIRED' || next.stage==='FORBIDDEN') restartDraft.value=undefined
    if (next.stage==='READY') {
      timer = window.setTimeout(() => refresh(undefined,true),15000)
    } else {
      snapshot.value = undefined
      if (current?.stage==='READY' && !action) notice.value='授权已到期或已锁定。'
    }
  } catch (error) {
    if (id!==generation) return
    snapshot.value = undefined
    failure.value = error instanceof api.DatabaseUnavailable
      ? '数据库暂不可用，请联系部署者检查数据库连接。'
      : '无法获取有效响应，请检查网络、后台服务和数据库连接。'
    if (action) notice.value='未能确认操作结果，请刷新核对。'
  } finally {
    if (id===generation) busy.value = false
  }
}
function resume() { if (!document.hidden) void refresh() }
function suspend() { restartDraft.value=undefined; clear(); notice.value = failure.value = '' }
onMounted(() => {
  const expired = location.hash==='#login-expired'
  if (expired) history.replaceState(null,'',location.pathname)
  void refresh().then(() => {
    if (expired && state.value?.nextAction==='LOGIN') notice.value='登录会话已失效，请重新点击登录。'
  })
  window.addEventListener('pagehide', suspend)
  window.addEventListener('pageshow', restore)
  document.addEventListener('visibilitychange', checkVisible)
})
function restore(event: PageTransitionEvent) { if (event.persisted) resume() }
function checkVisible() { if (state.value?.stage==='READY') resume() }
onUnmounted(() => {
  clear()
  window.removeEventListener('pagehide', suspend)
  window.removeEventListener('pageshow', restore)
  document.removeEventListener('visibilitychange', checkVisible)
})
</script>

<template>
  <header><div class="bar">
    <strong><svg width="30" height="30" viewBox="0 0 30 30" aria-hidden="true"><rect width="30" height="30" rx="8" fill="#10675c"/><path d="M7 10h16M7 15h7m3 0h6M7 20h11" stroke="white" stroke-width="2.5"/></svg>句法学习 · 管理后台</strong>
    <div class="actions">
      <button aria-label="刷新" :disabled="busy" @click="refresh()">刷新</button>
      <button v-if="state?.stage==='READY'" :disabled="busy" @click="refresh('lock')">锁定</button>
      <button v-if="state && state.stage!=='SIGN_IN_REQUIRED'" :disabled="busy" @click="refresh('logout')">退出</button>
    </div>
  </div></header>
  <main :class="{gate:!snapshot && !((quotaPage || catalog) && state?.stage==='READY' && !failure)}" aria-live="polite">
    <p v-if="notice" role="alert">{{ notice }}</p>
    <p v-if="busy">正在核对管理状态…</p>
    <template v-else-if="failure"><h1>连接异常</h1><p>{{ failure }}</p><button class="primary" @click="refresh()">重新连接</button></template>
    <template v-else-if="state?.stage==='SIGN_IN_REQUIRED'">
      <h1>管理员登录</h1>
      <template v-if="state.nextAction==='LOGIN'">
        <p>请使用已获授权的 GitHub 账号登录，再完成二次验证以查看服务概览。</p>
        <form method="post" action="/api/admin/v1/login">
          <input type="hidden" name="_csrf" :value="state.csrfToken">
          <button class="primary">使用 GitHub 登录</button>
        </form>
      </template>
      <p v-else>尚未配置 GitHub 登录，请联系部署者完成配置后刷新。</p>
    </template>
    <template v-else-if="state?.stage==='FORBIDDEN'"><h1>当前账号无管理权限</h1><p>请退出并换用已获授权的 GitHub 账号。学习账号无需进入后台。</p></template>
    <template v-else-if="state?.stage==='VERIFY_REQUIRED'">
      <h1>二次验证</h1>
      <p>请输入本机生成的 24 位口令。口令两分钟内有效，只能使用一次。</p>
      <form @submit.prevent="refresh('verify')">
        <label>一次性口令<input type="password" autocomplete="off" ref="input" required pattern="[a-f0-9]{24}" title="24 位数字或小写字母 a 到 f"></label>
        <button class="primary">验证并查看概览</button>
      </form>
      <small>验证后可查看 5 分钟。离开时请锁定后台。</small>
    </template>
    <Requests v-else-if="requestsPage && state?.stage==='READY'" @expired="refresh()" />
    <Trial v-else-if="trialPage && state?.stage==='READY'" :csrf="state.csrfToken" @expired="refresh()" />
    <Quota v-else-if="quotaPage && state?.stage==='READY'" :csrf="state.csrfToken" @expired="refresh()" />
    <Models v-else-if="catalog && state?.stage==='READY'" :initial="catalog" :resume="restartDraft" @restart-draft="restartDraft=$event" @recheck="refresh()" :csrf="state.csrfToken" @expired="refresh()" />
    <Dashboard v-else-if="snapshot" :data="snapshot" />
  </main>
</template>
