<script setup lang="ts">
import {ref,onMounted} from 'vue'
import {profiles,request,describe,type Catalog,type Profile} from './api'
import ProfileEditor from './ProfileEditor.vue'
const props=defineProps<{initial:Catalog,csrf:string}>()
const emit=defineEmits<{expired:[]}>()
const pending=ref(false),blocked=ref(false),confirmed=ref(false),restart=ref(false)
const warning=ref(''),notice=ref(''),writable=ref(false)
const list=ref<Profile[]>([]),current=ref<Profile>()
const unavailable='主密钥或账本密钥不可用，或无法证明是原本机空库。请核对原服务、数据库与文件权限，恢复配套原件后重启。不要删除标记或重新发钥。'
async function initialize() {
  if (!confirmed.value || !props.initial.canInitialize || props.initial.writable || blocked.value || pending.value) return
  blocked.value=pending.value=true
  try {
    const reply=await request('models/initialize',props.csrf,new URLSearchParams({confirm:'UNUSED-INSTALLATION'}))
    if (reply.status===401 || reply.status===403) return emit('expired')
    if (reply.status===200 && reply.data?.restart===true) restart.value=true
    else warning.value=unavailable
  } catch { warning.value='无法确认初始化结果，请勿重试。'+unavailable }
  finally { pending.value=false }
}
async function load(saved?:Profile){
  pending.value=true
  try {
    const data=await profiles()
    if(!data) return emit('expired')
    list.value=data.profiles
    current.value=list.value.find(p=>p.id===saved?.id)??list.value[0]
    writable.value=data.writable
    if(!data.writable) warning.value=unavailable
    else if(saved) notice.value=saved.state==='DELETED'?'已删除，历史记录保留。':saved.state==='DISABLED'?'已停用。':'草稿已保存，尚未验证。'
  } catch { blocked.value=true;warning.value='无法读取最新配置，请刷新核对。' }
  finally {pending.value=false}
}
onMounted(()=>{if(props.initial.writable) void load()})
</script>
<template>
  <nav class="actions"><a href="/manage">返回概览</a><a href="/manage/quota">积分与预算</a><a href="/manage/test">试解析</a><a href="/manage/requests">最近调用</a></nav>
  <h1>模型管理</h1>
  <p>保存不联网、不切换服务。先设置预算，暂停后试解析，再到积分与预算发布默认模型与任务分配。</p>
  <section v-if="!initial.writable" class="step">
    <p v-if="restart" role="status">初始化完成。分开安全备份密钥与数据库，在 IDEA 重启服务一次，重新登录并验证后返回这里保存草稿。</p>
    <div v-else-if="initial.canInitialize && !warning">
      <p>先生成本机主密钥和账本摘要密钥。仅可发放一次，中断也不能补发。若曾丢失密钥、回滚或历史不明，请停止并恢复原件。</p>
      <label><input type="checkbox" v-model="confirmed" :disabled="pending">我已备份并核对原卷、IDEA、环境、外部配置和历史备份，确认从未配置或使用模型、策略或账本，未发过主密钥或正式摘要密钥。</label>
      <button class="initialize" :disabled="!confirmed || pending || blocked" @click="initialize">{{ pending?'正在核验…':'确认初始化' }}</button>
    </div>
    <p v-else role="alert">{{ unavailable }}</p>
  </section>
  <p v-if="warning" role="alert">{{warning}}</p>
  <p v-if="notice" role="status">{{notice}}</p>
  <section class="step">
    <div class="actions"><h2>配置 · {{list.length}}</h2><button :disabled="!writable || blocked || pending || !current" @click="current=undefined;notice=''">新增配置</button></div>
    <div v-for="p in list" :key="p.id" class="actions entry">
      <button :aria-pressed="current?.id===p.id" :disabled="pending || blocked" @click="current=p;notice=''">{{describe(p)}}</button>
      {{p.settings.provider}} · {{p.state==='DISABLED'?'已停用':p.verified?'已验证':'待试解析'}} · 价格版本 {{p.priceVersion}}
    </div>
  </section>
  <ProfileEditor :key="current?.version??0" :profile="current" :csrf="csrf" :locked="!writable || blocked" :pending="pending" @busy="pending=$event;notice=''" @saved="load" @expired="emit('expired')" @block="blocked=true" />
</template>
<style scoped>.entry{border-top:1px solid #c7e6db;padding-top:12px;margin-top:12px}button[aria-pressed=true]{color:white;background:#10675c}</style>
