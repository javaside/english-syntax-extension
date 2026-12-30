<script setup lang="ts">
import { ref, onBeforeUnmount } from 'vue'
import { save, request, type Catalog } from './api'
const props=defineProps<{ initial:Catalog, csrf:string }>()
const emit=defineEmits<{ expired:[] }>()
const data=ref(props.initial)
const field=ref<HTMLInputElement>()
const pending=ref(false)
const blocked=ref(false)
const success=ref(false)
const warning=ref('')
const confirmed=ref(false)
const restart=ref(false)
const unavailable='主密钥或账本密钥不可用，或无法证明是原本机空库。请核对原服务、数据库与文件权限，恢复配套原件后重启。不要删除标记或重新发钥。'
async function initialize() {
  if (!confirmed.value || !data.value.canInitialize || data.value.writable || blocked.value || pending.value) return
  blocked.value=true
  pending.value=true
  try {
    const reply=await request('models/initialize',props.csrf,new URLSearchParams({confirm:'UNUSED-INSTALLATION'}))
    if (reply.status===401 || reply.status===403) return emit('expired')
    if (reply.status===200 && reply.data?.restart===true) restart.value=true
    else warning.value=unavailable
  } catch { warning.value='无法确认初始化结果，请勿重试。'+unavailable }
  finally { pending.value=false }
}
onBeforeUnmount(()=>{ if(field.value) field.value.value='' })
async function submit() {
  if (!data.value.writable || !field.value || pending.value || blocked.value) return
  pending.value=true
  warning.value=''
  success.value=false
  try {
    const reply=save(data.value,props.csrf,field.value.value)
    field.value.value=''
    const result=await reply
    if (result==='expired') return emit('expired')
    if (result==='invalid') warning.value='密钥格式不正确，请粘贴完整的 sk- 密钥，勿包含空格。'
    else if (result==='conflict' || result==='locked') {
      blocked.value=true
      warning.value=result==='conflict'?'其他窗口已保存新草稿，请刷新后核对。':unavailable
    } else {
      data.value=result
      success.value=true
    }
  } catch {
    blocked.value=true
    warning.value='无法确认保存结果，请刷新核对更新时间。'
  } finally { pending.value=false }
}
</script>

<template>
  <a href="/manage">返回概览</a>
  <a v-if="data.version" href="/manage/quota">　积分与预算</a>
  <h1>模型管理</h1>
  <p>这里只保存草稿，不会调用模型、产生费用或切换当前服务。</p>
  <div class="columns">
    <section>
      <h2>DeepSeek Flash</h2>
      <small>已审核的固定模型 · {{ data.model }}</small>
      <dl class="money">
        <div><dt>输入费率</dt><dd>{{ data.inputRate }} 元 / 百万</dd></div>
        <div><dt>输出费率</dt><dd>{{ data.outputRate }} 元 / 百万</dd></div>
        <div><dt>输入上限</dt><dd>{{ data.maxInput }} 字节</dd></div>
        <div><dt>输出上限</dt><dd>{{ data.maxOutput }} Token</dd></div>
      </dl>
      <small>按峰值价格估算，输入按字节保守预留，输出按 Token 计。费率依据：{{ data.priceVersion }} 审核快照，非实时账单。</small>
    </section>
    <section>
      <h2>{{ data.version?'草稿待验证':'新增密钥' }}</h2>
      <p v-if="data.updatedAt">上次保存：{{ new Date(data.updatedAt).toLocaleString('zh-CN') }}</p>
      <p v-if="success" class="ok" role="status">草稿已保存，尚未验证。</p>
      <p v-if="restart" role="status">初始化完成。分开安全备份密钥与数据库，在 IDEA 重启服务一次，重新登录并验证后返回这里保存草稿。</p>
      <p v-else-if="warning" role="alert">{{ warning }}</p>
      <div v-else-if="!data.writable && data.canInitialize">
        <p>先生成本机主密钥和账本摘要密钥。仅可发放一次，中断也不能补发。若曾丢失密钥、回滚或历史不明，请停止并恢复原件。</p>
        <label><input type="checkbox" v-model="confirmed" :disabled="pending">我已备份并核对原卷、IDEA、环境、外部配置和历史备份，确认从未配置或使用模型、策略或账本，未发过主密钥或正式摘要密钥。</label>
        <button class="initialize" :disabled="!confirmed || pending || blocked" @click="initialize">{{ pending?'正在核验…':'确认初始化' }}</button>
      </div>
      <p v-else-if="!data.writable" role="alert">{{ unavailable }}</p>
      <p v-else>输入 DeepSeek API Key 保存草稿，再去设置积分与预算。</p>
      <form autocomplete="off" @submit.prevent="submit">
        <label>API Key<input ref="field" type="password" required maxlength="512" placeholder="sk-" autocomplete="off" :disabled="pending || blocked || !data.writable"></label>
        <button class="primary" :disabled="pending || blocked || !data.writable">{{ pending && data.writable?'正在保存…':data.version?'替换密钥':'保存草稿' }}</button>
      </form>
      <small>密钥加密保存，保存后无法查看。替换时会保留原版本。</small>
    </section>
  </div>
</template>
