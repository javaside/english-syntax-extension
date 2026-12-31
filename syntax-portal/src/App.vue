<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from 'vue'
import * as api from './api'
import ConfirmDialog from './ConfirmDialog.vue'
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
// Only this flag survives session revalidation, never the paid request or its response.
const billingWarning = ref(false)
function paidExpired(){
  billingWarning.value=true
  void refresh()
}
const failure = ref('')
const navigation = [
  {href:'/manage', label:'数据概览'},
  {href:'/manage/models', label:'模型管理'},
  {href:'/manage/quota', label:'积分与预算'},
  {href:'/manage/requests', label:'调用记录'},
  {href:'/manage/test', label:'模型测试'}
]
const currentPage = navigation.find(page=>page.href===location.pathname) ?? navigation[0]
const showWorkspace = computed(()=>state.value?.stage==='READY' && !busy.value && !failure.value)
const dirty=ref(false)
const parked=ref(false)
const editorCsrf=ref('')
// Keep the live form off-document during a transport outage. Block even
// synthetic submissions through previously captured element references.
const parking=document.createElement('div')
parking.inert=true
for(const type of ['click','submit','input','change']) parking.addEventListener(type,event=>{
  event.preventDefault()
  event.stopImmediatePropagation()
},true)
const discard='有未保存的修改，离开将丢失这些修改。'
function beforeUnload(event:BeforeUnloadEvent){
  if(!dirty.value) return
  event.preventDefault()
  event.returnValue=true
}
const confirmation=ref<InstanceType<typeof ConfirmDialog>>()
let confirmationEpoch=0
function cancelConfirmation(){
  confirmationEpoch++
  confirmation.value?.cancel()
}
async function confirmAction(title:string,detail:string,label:string,apply:()=>void){
  if(document.hidden || busy.value || parked.value || !state.value) return
  const epoch=++confirmationEpoch
  const accepted=await confirmation.value?.ask({title,detail,label,danger:true})
  if(accepted && epoch===confirmationEpoch && !document.hidden) apply()
}
function navigate(event:MouseEvent){
  if(!dirty.value || event.defaultPrevented || event.button || event.ctrlKey || event.metaKey || event.shiftKey || event.altKey) return
  const link=event.target instanceof Element && event.target.closest('a[href]')
  if(!(link instanceof HTMLAnchorElement) || link.target==='_blank') return
  event.preventDefault()
  const href=link.href
  void confirmAction('离开当前页面？',discard,'确认离开',()=>{
    dirty.value=false // avoid a second beforeunload prompt
    location.assign(href)
  })
}
function reload(){
  if(parked.value) return refresh(undefined,true)
  if(!dirty.value) return refresh()
  return confirmAction('刷新当前页面？',discard,'确认刷新',()=>refresh())
}
const environment = location.host
const logoutScope = '将退出当前浏览器中的网页登录，不影响插件的登录状态。'
const expiredLogin = '登录已过期，请重新登录。'
const networkFailure = '暂时无法连接管理后台，请检查网络连接后重试。'
function logout(){
  return confirmAction('退出登录？',(dirty.value?discard:'')+logoutScope,'确认退出登录',()=>refresh('logout'))
}
let timer: number
let generation = 0

// Polls replace the masked CSRF token, not the grant or its throttle window.
let activityEpoch=0
let lastReport=-Infinity
let tail:number | undefined
const gestures=['input','keydown','click']
function resetActivity() {
  activityEpoch++
  window.clearTimeout(tail)
  tail=undefined
  lastReport=-Infinity
}
async function report() {
  tail=undefined
  const current=state.value
  if(current?.stage!=='READY' || !current.grantId || busy.value || failure.value || document.hidden) return
  lastReport=performance.now()
  const epoch=activityEpoch
  try {
    const {status,data}=await api.request('activity',current.csrfToken,new URLSearchParams())
    if(status===200 && data.stage==='READY') return
    if(epoch===activityEpoch && (status===401 || status===403)) {
      void refresh()
      return
    }
  } catch { /* Never replay an activity on transport failure. */ }
  if(epoch===activityEpoch) void refresh(undefined,true)
}
function gesture(event:Event) {
  if(!event.isTrusted || document.hidden || busy.value || failure.value || state.value?.stage!=='READY') return
  // The modifier keydown can reach the page before the browser handles tab switching.
  if(event instanceof KeyboardEvent && (event.altKey || event.ctrlKey || event.metaKey || event.key==='Shift' || event.repeat)) return
  // Checkbox/radio activation generates a trusted input even for scripted click().
  if(event.type==='input' && event.target instanceof HTMLInputElement && ['checkbox','radio'].includes(event.target.type)) return
  if(event.target instanceof Element && event.target.closest('header button')) return
  const delay=5000-(performance.now()-lastReport)
  window.clearTimeout(tail)
  if(delay<=0) void report()
  else tail=window.setTimeout(()=>{
    // A suspended tab must not replay a gesture minutes later.
    if(performance.now()-lastReport<10000) void report()
  },delay)
}
function clear() {
  cancelConfirmation()
  dirty.value=parked.value=false
  editorCsrf.value=''
  restartDraft.value=undefined
  resetActivity()
  generation++
  window.clearTimeout(timer)
  catalog.value = undefined
  state.value = undefined
  snapshot.value = undefined
  busy.value = false
}

async function refresh(action?:'logout'|'recheck', background=false) {
  if (busy.value) return
  const current = state.value
  const resumeDraft=action==='recheck' && current?.grantId ? restartDraft.value : undefined
  if (background) {
    // 切回与定时检查共用一条会话检查链，旧响应不能覆盖新状态。
    window.clearTimeout(timer)
    generation++
  } else clear()
  const id = generation
  if (!background) busy.value = true
  notice.value = ''
  if(!background) failure.value=''
  try {
    if (action==='logout' && current) {
      const result = await api.logout(current.csrfToken)
      if (id!==generation) return
      notice.value = result
    }
    let next = await api.session()
    if (id!==generation) return
    if (background && next.grantId!==current?.grantId) {
      resetActivity()
      if(next.stage==='READY') { restartDraft.value=undefined; void refresh(); return }
    }
    if (next.stage==='READY' && !background && !quotaPage) {
      state.value = next
      const data = modelPage ? await api.models() : await api.overview()
      if (id!==generation) return
      if (!data) {
        state.value = undefined
        next = await api.session()
        if (id!==generation) return
        if (next.stage==='READY') throw Error()
      }
      if (data && 'provider' in data) catalog.value=data
      else snapshot.value=data
    }
    // A fresh mask on the same grant isn't a credential change. ProfileEditor
    // clears password inputs on CSRF changes, so keep its valid mask until reconnect.
    if(modelPage && next.stage==='READY' && (!background || parked.value || !current?.grantId)) {
      editorCsrf.value=next.csrfToken
    }
    failure.value=''
    parked.value=false
    if (next.stage==='READY') {
      if(resumeDraft && next.grantId===current?.grantId) restartDraft.value=resumeDraft
      timer = window.setTimeout(() => refresh(undefined,true),15000)
    } else {
      clear()
      if (current?.stage==='READY' && !action && next.nextAction==='LOGIN') notice.value=expiredLogin
    }
    state.value = next
  } catch (error) {
    if (id!==generation) return
    if(background && !(error instanceof api.LegacyBackend)) return offline(error)
    if(background) clear()
    failure.value = failureMessage(error, state.value?.stage==='READY')
    if (action) notice.value='未能确认操作结果，请刷新核对。'
  } finally {
    if (id===generation) busy.value = false
  }
}
function resume() { if (!document.hidden) void refresh() }
function suspend() { clear(); notice.value = failure.value = '' }
function failureMessage(error:unknown, confirmed=false){
  if(error instanceof TypeError || (error instanceof DOMException && error.name==='TimeoutError')) return networkFailure
  if(error instanceof api.DatabaseUnavailable && confirmed) return '数据库暂不可用，请联系管理员检查数据库连接。'
  return '管理服务暂不可用，请稍后重试。若问题持续，请联系管理员。'
}
function offline(error:unknown){
  cancelConfirmation()
  if(!showWorkspace.value && !parked.value) return
  generation++
  window.clearTimeout(timer)
  resetActivity()
  if(state.value?.grantId) parked.value=true
  else clear()
  failure.value=error instanceof Event ? networkFailure : failureMessage(error, false)
}
function online(){ if(parked.value && !document.hidden) void reload() }
onMounted(() => {
  const expired = location.hash==='#login-expired'
  if (expired) history.replaceState(null,'',location.pathname)
  void refresh().then(() => {
    if (expired && state.value?.nextAction==='LOGIN') notice.value=expiredLogin
  })
  for(const type of gestures) document.addEventListener(type,gesture,true)
  window.addEventListener('beforeunload',beforeUnload)
  document.addEventListener('click',navigate)
  window.addEventListener('offline',offline)
  window.addEventListener('online',online)
  window.addEventListener('pagehide', suspend)
  window.addEventListener('pageshow', restore)
  document.addEventListener('visibilitychange', checkVisible)
})
function restore(event: PageTransitionEvent) { if (event.persisted) resume() }
function checkVisible() {
  cancelConfirmation()
  if (document.hidden || state.value?.stage !== 'READY') return
  // Revalidate without resetting forms, request filters or cursor history.
  void refresh(undefined, parked.value || (!failure.value && (modelPage || quotaPage)))
}
onUnmounted(() => {
  clear()
  for(const type of gestures) document.removeEventListener(type,gesture,true)
  window.removeEventListener('beforeunload',beforeUnload)
  document.removeEventListener('click',navigate)
  window.removeEventListener('offline',offline)
  window.removeEventListener('online',online)
  window.removeEventListener('pagehide', suspend)
  window.removeEventListener('pageshow', restore)
  document.removeEventListener('visibilitychange', checkVisible)
})
</script>

<template>
  <header><div class="bar">
    <strong><svg width="30" height="30" viewBox="0 0 30 30" aria-hidden="true"><rect width="30" height="30" rx="8" fill="#10675c"/><path d="M7 10h16M7 15h7m3 0h6M7 20h11" stroke="white" stroke-width="2.5"/></svg>英语句法伴读 · 管理后台</strong>
    <small>当前环境：{{ environment }}</small>
    <div class="actions">
      <a v-if="showWorkspace" href="/account">账号中心</a>
      <button aria-label="刷新" :disabled="busy" @click="reload">刷新</button>
      <button v-if="state && state.stage!=='SIGN_IN_REQUIRED'" :aria-describedby="state.stage==='FORBIDDEN' ? 'logout-scope' : undefined" :disabled="busy || parked" @click="logout">退出登录</button>
    </div>
  </div></header>
  <div :class="{workspace:showWorkspace}">
  <nav v-if="showWorkspace" aria-label="管理导航">
    <a v-for="page in navigation" :key="page.href" :href="page.href"
       :aria-current="page===currentPage ? 'page' : undefined">{{ page.label }}</a>
  </nav>
  <main :class="{gate:!showWorkspace}" aria-live="polite">
    <p v-if="billingWarning" role="alert">上次请求可能已计费。请在恢复管理权限后先核对调用记录，确认前请勿重试。</p>
    <p v-if="notice" role="alert">{{ notice }}</p>
    <p v-if="state?.stage==='READY' && !state.grantId" role="alert">当前服务版本无法自动保持登录。请先保存修改，再重启 Java 服务并刷新页面。</p>
    <p v-if="busy">正在确认管理权限…</p>
    <template v-else-if="failure"><h1>连接异常</h1><p>{{ failure }}</p><button class="primary" @click="reload">重新连接</button></template>
    <template v-else-if="state?.stage==='SIGN_IN_REQUIRED'">
      <h1>管理员登录</h1>
      <template v-if="state.nextAction==='LOGIN'">
        <p>请使用有管理权限的 GitHub 账号登录。</p>
        <form method="post" action="/api/admin/v1/login">
          <input type="hidden" name="_csrf" :value="state.csrfToken">
          <button class="primary">使用 GitHub 登录</button>
        </form>
      </template>
      <p v-else>暂时无法登录，请稍后重试或联系管理员。</p>
    </template>
    <template v-else-if="state?.stage==='FORBIDDEN'">
      <h1>当前账号无管理权限</h1>
      <p>使用插件学习无需进入后台，可以直接关闭此页。</p>
      <p id="logout-scope">点击“退出登录”{{ logoutScope }}</p>
    </template>
    <Teleport v-if="state?.stage==='READY' && (showWorkspace || parked)" :to="parking" :disabled="!parked">
      <Requests v-if="requestsPage" @expired="refresh()" />
      <Trial v-else-if="trialPage" @paid-expired="paidExpired" :csrf="parked?'':state.csrfToken" @dirty="dirty=$event" @expired="refresh()" />
      <Quota v-else-if="quotaPage" :csrf="parked?'':state.csrfToken" @dirty="dirty=$event" @expired="refresh()" />
      <!-- ProfileEditor clears credentials synchronously on CSRF invalidation. -->
      <Models v-else-if="catalog" @paid-expired="paidExpired" :initial="catalog" :grant-id="state.grantId" :resume="restartDraft"
        @restart-draft="restartDraft=$event" @recheck="refresh('recheck')" :csrf="parked?'':editorCsrf" @dirty="dirty=$event" @expired="refresh()" />
      <Dashboard v-else-if="snapshot" :data="snapshot" :csrf="parked?'':state.csrfToken" @expired="refresh()" />
    </Teleport>
  </main>
  </div>
  <ConfirmDialog ref="confirmation" />
</template>
