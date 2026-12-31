<script setup lang="ts">
import {computed,nextTick,onMounted,ref,watch} from 'vue'
import {profiles,describe,type Profile} from './api'
import {microMoney} from './display'
const list=ref<Profile[]>([]),version=ref(0)
const selected=computed(()=>list.value.find(p=>p.version===version.value))
onMounted(async()=>{
  try{
    const data=await profiles()
    if(!data) return emit('expired')
    list.value=data.profiles.filter(p=>p.state==='ENABLED' && data.writable)
    version.value=list.value[0]?.version??0
    if(!version.value) error.value='暂无可用版本，请先保存并启用模型，检查主密钥。'
  }catch{error.value='无法加载模型，请刷新。'}
})
import {z} from 'zod'
import {request} from './api'
import {decode,sentences} from './learning'
import {GRAMMAR_LABELS} from '../../chrome-plugin/src/shared/grammar'
const props=defineProps<{csrf:string}>()
const emit=defineEmits<{expired:[],paidExpired:[],dirty:[value:boolean]}>()
const confirming=ref(false), checkRecords=ref(false)
const modal=ref<HTMLDialogElement>()
const quoteSchema=z.object({key:z.uuid(),maxMicros:z.int().positive()})
const units=z.int().nonnegative()
const replySchema=z.object({key:z.uuid(),ms:units,micros:units,usage:z.object({input:units,output:units}),result:z.unknown()})
const quote=ref<z.infer<typeof quoteSchema>>()
const text=ref(''),error=ref('')
const action=ref<'check'|'test'|null>(null)
const busy=computed(()=>action.value!==null)
const rows=ref<{span:string,label:string,translation:string}[]>([])
const metrics=ref('')
const preview=computed(()=>{try{return sentences(text.value)}catch{return []}})
watch(()=>Boolean(text.value || quote.value || busy.value),dirty=>emit('dirty',dirty))
const disabledReason=computed(()=>{
  if(busy.value || checkRecords.value || rows.value.length) return ''
  if(!selected.value) return error.value || '正在加载模型。'
  if(!quote.value) return '付费测试前，请先通过免费配置检查。'
  return preview.value.length ? '' : '请输入符合要求的英文原文。'
})
async function review(){
  if(!quote.value || !preview.value.length || busy.value || confirming.value) return
  confirming.value=true
  await nextTick()
  modal.value?.showModal?.()
}
async function run(paid:boolean){
  const q=quote.value,input=text.value
  const p=selected.value
  if(!p || busy.value || paid!==confirming.value || paid && (!q || !preview.value.length)) return
  confirming.value=false
  checkRecords.value=false
  action.value=paid?'test':'check'; quote.value=undefined; rows.value=[]; error.value=''
  try {
    const fields=new URLSearchParams()
    if(paid && q){fields.set('key',q.key);fields.set('text',input);fields.set('confirmMicros',String(q.maxMicros))}
    else {fields.set('id',String(p.id));fields.set('version',String(p.version))}
    const {status,data}=await request('profiles/'+(paid?'trial':'check'),props.csrf,fields)
    if(status===401 || status===403) return paid ? emit('paidExpired') : emit('expired')
    if(status!==200){
      checkRecords.value=paid && (status===409 || status>=500)
      error.value=data?.error==='SITE_BUDGET'?'平台预算不足，请等待重置或核对预算。':
        data?.error==='QUOTA_EXHAUSTED'?'个人积分已用完，每日北京时间 08:00 重置。':
        status===409?'配置或请求状态已变化，无法确认本次结果。':
        status===502?'模型响应异常或解析结果未通过检查。':status===429?'请求限流或账号保护中。':
        status===503?'服务不可用或预算不足，请检查服务状态和剩余预算。':'请求未完成，请核对模型配置、请求限制与预算。'
      if(checkRecords.value) error.value=status===409 && data?.error==='TRIAL_CHARGED'
        ?'本次测试已计费，但未能保存验证结果。':error.value+'本次测试可能已计费。'
      return
    }
    if(!paid){
      if(data.id!==p.id || data.model!==p.version || data.price!==p.priceVersion) throw Error()
      quote.value=quoteSchema.parse(data); return
    }
    const r=replySchema.parse(data)
    if(!q || r.key!==q.key || r.micros>q.maxMicros) throw Error()
    const parts=sentences(input)
    rows.value=decode(input,r.result).flatMap((a,i)=>a.components.map(c=>({
      span:parts[i].text.slice(parts[i].tokens[c.startToken].start,parts[i].tokens[c.endToken].end),
      label:GRAMMAR_LABELS[c.role],translation:c.translation
    })))
    metrics.value=`${r.ms} ms · 输入 ${r.usage.input} / 输出 ${r.usage.output} Token · 本次预计费用 ${microMoney(r.micros)}，实际费用以供应商账单为准。`
  }catch{
    checkRecords.value=paid
    error.value=paid?'未能确认结果或网页校验失败，本次测试可能已计费。':'无法检查配置，请检查服务连接。'
  }
  finally{action.value=null}
}
</script>
<template>
  <h1>模型测试</h1>
  <section class="step">
    <p>可在服务运行时测试备用模型。测试不会更改默认模型、各功能使用的模型或开放范围。</p>
    <label>选择模型<select v-model="version" :disabled="busy || confirming || !list.length" @change="quote=undefined;rows=[];error='';checkRecords=false">
      <option v-for="p in list" :key="p.version" :value="p.version">{{describe(p)}}</option>
    </select></label>
    <p v-if="selected">{{selected.settings.provider}} · {{selected.settings.baseUrl}} · 价格版本 {{selected.priceVersion}}</p>
    <p>只检查本地密钥配置、预算和请求限制，不访问供应商，也不发送测试文本。检查通过不代表密钥有效或供应商账户余额充足。</p>
    <button :disabled="busy || confirming || !selected" @click="run(false)">{{ action==='check'?'正在检查配置…':'检查配置（免费）' }}</button>
    <p v-if="quote">配置检查通过，未访问供应商。</p>
    <label>测试文本<textarea v-model="text" :disabled="busy || confirming" maxlength="800" rows="4" autocomplete="off" spellcheck="false" @input="rows=[]"></textarea></label>
    <small>请输入英文，最多 800 字符、6 句。请勿输入敏感信息。</small>
    <p v-if="text && !preview.length" role="alert">请输入符合长度与句数限制的英文。</p>
    <p v-if="quote">本次预计最高费用：{{ microMoney(quote.maxMicros) }}（流式输出时计入一次可能的重试）。该金额用于预留平台预算，不是实际收费上限。实际费用以供应商账单为准。个人积分须大于 0，按实际用量结算，余额可能为负。</p>
    <button class="primary" :disabled="!quote || busy || confirming || !preview.length" aria-describedby="trial-help" @click="review">{{ action==='test'?'正在测试模型…':'开始测试' }}</button>
    <div id="trial-help">
      <small v-if="disabledReason && disabledReason!==error">{{ disabledReason }}</small>
      <p v-if="error" role="alert">{{ error }}<template v-if="checkRecords">请先核对<a href="/manage/requests">调用记录</a>，确认前请勿重试。</template></p>
    </div>
    <dialog v-if="confirming && selected && quote" ref="modal" aria-labelledby="trial-title" @cancel.prevent="confirming=false">
      <h2 id="trial-title">确认向供应商发送测试文本并付费测试？</h2>
      <p>{{ describe(selected) }} · {{ selected.settings.provider }} · {{ selected.settings.baseUrl }}</p>
      <p>本次预计最高费用：{{ microMoney(quote.maxMicros) }}。该金额不是实际收费上限。测试失败也可能计费，实际费用以供应商账单为准。个人积分按用量结算，余额可能为负。</p>
      <button autofocus @click="confirming=false">取消</button>
      <button class="primary" @click="run(true)">确认付费测试</button>
    </dialog>
  </section>
  <section v-if="rows.length">
    <h2>解析结果</h2><small>{{ metrics }}</small>
    <p v-for="(row,i) in rows" :key="i"><b>{{ row.span }}</b> · {{ row.label }} · <span>{{ row.translation }}</span></p>
    <p>测试通过，当前服务配置未改变。</p>
    <a href="/manage/models">前往模型管理设置默认模型</a>
  </section>
</template>
<style scoped>
dialog{padding:22px;width:min(90vw,520px);border:0;border-radius:16px;color:#153d36;line-height:1.6;box-sizing:border-box}
dialog::backdrop{background:#0d292581}
dialog button+button{margin-left:12px}
textarea{display:block;width:100%;padding:12px;font:inherit;margin:10px 0}p{overflow-wrap:anywhere}button{margin:14px 0}</style>
