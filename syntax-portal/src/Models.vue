<script setup lang="ts">
import { ref, onBeforeUnmount } from 'vue'
import { save, type Catalog } from './api'
const props=defineProps<{ initial:Catalog, csrf:string }>()
const emit=defineEmits<{ expired:[] }>()
const data=ref(props.initial)
const field=ref<HTMLInputElement>()
const pending=ref(false)
const blocked=ref(false)
const success=ref(false)
const warning=ref('')
const unavailable='主密钥缺失或不匹配，无法保存。请部署者核对原主密钥并重启服务。'
onBeforeUnmount(()=>{ if(field.value) field.value.value='' })
async function submit() {
  if (!field.value || pending.value || blocked.value) return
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
      <p v-if="!data.writable || warning" role="alert">{{ warning || unavailable }}</p>
      <form v-if="data.writable && !blocked" autocomplete="off" @submit.prevent="submit">
        <label>API Key<input ref="field" type="password" required maxlength="512" placeholder="sk-" autocomplete="off" :disabled="pending"></label>
        <button class="primary" :disabled="pending">{{ pending?'正在保存…':data.version?'替换密钥':'保存草稿' }}</button>
      </form>
      <small>密钥加密保存，保存后无法查看。替换时会保留原版本。</small>
    </section>
  </div>
</template>
