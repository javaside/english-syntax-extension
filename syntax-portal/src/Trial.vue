<script setup lang="ts">
import {computed,ref} from 'vue'
import {z} from 'zod'
import {request} from './api'
import {decode,sentences} from './learning'
import {GRAMMAR_LABELS} from '../../chrome-plugin/src/shared/grammar'
const props=defineProps<{csrf:string}>()
const emit=defineEmits<{expired:[]}>()
const quoteSchema=z.object({key:z.uuid(),maxMicros:z.int().positive()})
const units=z.int().nonnegative()
const replySchema=z.object({key:z.uuid(),ms:units,micros:units,usage:z.object({input:units,output:units}),result:z.unknown()})
const quote=ref<z.infer<typeof quoteSchema>>()
const text=ref(''),busy=ref(false),error=ref('')
const rows=ref<{span:string,label:string,translation:string}[]>([])
const metrics=ref('')
const yuan=(v:number)=>(v/1e6).toFixed(6)
const preview=computed(()=>{try{return sentences(text.value)}catch{return []}})
async function run(paid:boolean){
  const q=quote.value,input=text.value
  if(busy.value || paid && (!q || !preview.value.length || !confirm(`确认将英文发送至 DeepSeek？本次最多 ${yuan(q.maxMicros)} 元，含一次可能的降级。`))) return
  busy.value=true; quote.value=undefined; rows.value=[]; error.value=''
  try {
    const fields=new URLSearchParams()
    if(paid && q){fields.set('key',q.key);fields.set('text',input);fields.set('confirmMicros',String(q.maxMicros))}
    const {status,data}=await request('models/deepseek-flash/'+(paid?'trial':'check'),props.csrf,fields)
    if(status===401 || status===403) return emit('expired')
    if(status!==200){
      error.value=data?.error==='SITE_BUDGET'?'全站预算不足，请等待重置或核对预算。':
        data?.error==='QUOTA_EXHAUSTED'?'个人积分不足，请等待重置或缩短输入。':
        status===502?'上游响应或解析校验失败，可能已计费，请核对最近调用。':status===429?'请求限流或账号保护暂停，请稍后再试。':
        status===503?'服务不可用或预算不足，请核对账本与运行环境。':'请确认已暂停普通请求、未紧急全停，检查草稿与预算后重新检查配置。'
      return
    }
    if(!paid){quote.value=quoteSchema.parse(data); return}
    const r=replySchema.parse(data)
    if(!q || r.key!==q.key || r.micros>q.maxMicros) throw Error()
    const parts=sentences(input)
    rows.value=decode(input,r.result).flatMap((a,i)=>a.components.map(c=>({
      span:parts[i].text.slice(parts[i].tokens[c.startToken].start,parts[i].tokens[c.endToken].end),
      label:GRAMMAR_LABELS[c.role],translation:c.translation
    })))
    metrics.value=`${r.ms} ms · 输入 ${r.usage.input} / 输出 ${r.usage.output} Token · 全站估算 ${yuan(r.micros)} 元`
  }catch{error.value=paid?'未能确认结果或网页校验失败，可能已计费，请勿直接重试。':'无法检查配置，请检查服务连接。'}
  finally{busy.value=false}
}
</script>
<template>
  <a href="/manage">返回概览</a> · <a href="/manage/requests">最近调用</a>
  <h1>试解析</h1>
  <section class="step">
    <h2>DeepSeek Flash</h2>
    <p>仅在普通请求暂停时可用。免费检查本地密钥、策略和限流配置，不验证上游余额或密钥有效性。</p>
    <button :disabled="busy" @click="run(false)">检查配置</button>
    <p v-if="quote">配置检查通过，尚未连接上游。</p>
    <label>英文原文<textarea v-model="text" :disabled="busy" maxlength="800" rows="4" autocomplete="off" spellcheck="false" @input="rows=[]"></textarea></label>
    <small>最多 800 字符、6 句。请勿输入敏感信息。付费试解析不会开放给他人。</small>
    <p v-if="text && !preview.length" role="alert">请输入符合长度与句数限制的英文。</p>
    <p v-if="quote">本次最高估算 {{ yuan(quote.maxMicros) }} 元（含一次可能的降级），占用本人积分和全站预算。</p>
    <button class="primary" :disabled="!quote || busy || !preview.length" @click="run(true)">{{ busy?'处理中…':'付费试解析一次' }}</button>
    <p v-if="error" role="alert">{{ error }}</p>
  </section>
  <section v-if="rows.length">
    <h2>拆解结果</h2><small>{{ metrics }}</small>
    <p v-for="(row,i) in rows" :key="i"><b>{{ row.span }}</b> · {{ row.label }} · <span>{{ row.translation }}</span></p>
    <a href="/manage/quota">前往仅本人试用</a>
  </section>
</template>
<style scoped>textarea{display:block;width:100%;padding:12px;font:inherit;margin:10px 0}p{overflow-wrap:anywhere}button{margin:14px 0}</style>
