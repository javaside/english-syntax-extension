<script setup lang="ts">
import {computed,onBeforeUnmount,ref,watch} from 'vue'
import {z} from 'zod'
import {request,profileSchema,type Profile} from './api'
const props=defineProps<{resume?:Profile['settings'],profile?:Profile,csrf:string,locked:boolean,pending:boolean}>()
const emit=defineEmits<{saved:[Profile],busy:[boolean],block:[],expired:[]}>()
const original=props.profile?.settings
const draft=ref<Profile['settings']>(original?{...original}:{name:'',provider:'',baseUrl:'',model:'',timeoutMs:45000,stream:true,thinking:'DEFAULT',maxOutput:8192,concurrency:2,currency:'CNY',exchangeRate:'1',inputPrice:'',cachePrice:'',outputPrice:''})
if(!original && props.resume) Object.assign(draft.value,props.resume)
defineExpose({draft})
const changed=computed(()=>!original || draft.value.baseUrl!==original.baseUrl || draft.value.provider!==original.provider)
const headerNames=['OpenAI-Organization','OpenAI-Project','X-Tenant','X-Tenant-Id','X-Project-Id','X-Organization-Id','X-Title','X-Client-Id','X-Region']
const keys=ref<string[]>([]),clearHeaders=ref(false),options=ref<string[]>([])
const form=ref<HTMLFormElement>(),key=ref<HTMLInputElement>(),error=ref(''),message=ref('')
function clear(){
  form.value?.querySelectorAll<HTMLInputElement>('input[type=password]').forEach(el=>el.value='')
  keys.value=[];clearHeaders.value=false;options.value=[];message.value=''
}
onBeforeUnmount(clear)
watch(()=>[draft.value.provider,draft.value.baseUrl,props.locked],clear,{flush:'sync'})
async function act(action:'save'|'models'|'probe'|'enable'|'disable'|'delete'){
  if(props.locked || props.pending || !key.value || !form.value) return
  error.value=message.value=''
  const p=props.profile, probe=action==='models'||action==='probe'
  const body:Record<string,unknown>={action,id:p?.id??0,version:p?.version??0}
  if(action==='save'||probe){
    if(!draft.value.provider || !draft.value.baseUrl || (changed.value && !key.value.value)){
      error.value='请填写供应商、基址和 API Key。换源后必须重新输入凭据。';return
    }
    Object.assign(body,probe?{baseUrl:draft.value.baseUrl}:draft.value)
    if(key.value.value) body.apiKey=key.value.value
    const values=Array.from(form.value.querySelectorAll<HTMLInputElement>('[data-header]'),el=>el.value)
    const secrets=key.value.value?[key.value.value,...values]:values
    if(secrets.some(v=>v.length<16 || v.length>1024 || draft.value.baseUrl.includes(v))){
      error.value='密钥和头值须为 16–1024 个字符，不得出现在公开基址中。';return
    }
    if(new Set(keys.value).size!==keys.value.length || values.some(v=>!v)) {error.value='请求头不能重复或留空。';return}
    if(keys.value.length || clearHeaders.value || changed.value) body.headers=Object.fromEntries(keys.value.map((k,i)=>[k,values[i]]))
    if(probe && !confirm(`将凭据发给 ${draft.value.provider} · ${draft.value.baseUrl}/models，确认信任此地址？`)) return
  }else if(!confirm(`确认${action==='delete'?'删除（保留历史）':action==='enable'?'启用':'停用'} ${original?.name} v${p?.version}？启停后需重新试解析。`)) return
  emit('busy',true)
  if(!probe) clear()
  else options.value=[]
  let saved:Profile|undefined
  try{
    const {status,data}=await request('profiles',props.csrf,JSON.stringify(body))
    if(status===401 || status===403) return emit('expired')
    if(status===409 || status===503){
      clear();emit('block')
      error.value=status===503?'密钥不可用，请恢复原件后重启。':data?.error==='PROFILE_IN_USE'?'仍被引用，请先在积分与预算切换默认和任务模型，再刷新。':'其他窗口可能已修改配置，请刷新核对。'
    }else if(status!==200) error.value=probe?'连接失败，请检查地址与凭据。若不支持模型目录，可手填模型名。':'保存失败，请核对公网 HTTPS 基址、模型名、凭据和价格格式，重新输入秘密。'
    else if(action==='models'){
      options.value=z.array(z.string()).parse(data.models)
      message.value=`获取到 ${options.value.length} 个模型，可选择或手填。`
    }else if(action==='probe'){
      z.literal(true).parse(data.connected);message.value='目录连接成功，尚未验证解析。'
    }else saved=profileSchema.parse(data)
  }catch{
    if(!probe) emit('block')
    error.value=probe?'无法获取目录，可手填模型名。':'结果未知，请刷新核对版本，不要重复提交。'
  }finally{emit('busy',false)}
  if(saved) emit('saved',saved)
}
</script>
<template>
<form ref="form" class="policy" autocomplete="off" @submit.prevent="act('save')">
  <fieldset :disabled="pending && !locked">
    <section>
      <h2>{{profile?`编辑 v${profile.version}`:'新增模型'}}</h2>
      <div class="columns">
        <label>配置名称<input v-model="draft.name" maxlength="80" required></label>
        <label>供应商<input name="provider" v-model="draft.provider" maxlength="64" required></label>
      </div>
      <label>兼容 API 基址<input v-model="draft.baseUrl" type="url" required placeholder="https://api.example.org/v1"></label>
      <small>仅信任的公网 HTTPS 域名，可含路径，不带端口或参数。自动追加 /chat/completions；探测会携凭据访问 /models。</small>
      <label>API Key<input ref="key" type="password" :disabled="locked || pending" :required="changed" minlength="16" maxlength="1024" autocomplete="new-password"></label>
      <small>密钥和头值只写，限 16–1024 个可打印 ASCII 字符，旧短值须替换或清除。基址会公开显示，禁止包含凭据。{{changed?'新增或换源须重填。':`留空保留；输入新值替换密钥。原请求头 ${profile!.headerCount<0?'未知':profile!.headerCount+' 项'}，添加即整组替换。`}}</small>
      <fieldset :disabled="locked || pending">
      <div v-for="(_,i) in keys" :key="i" class="columns">
        <label>头名称<select v-model="keys[i]"><option v-for="name in headerNames" :key="name">{{name}}</option></select></label>
        <label>头值<input data-header type="password" autocomplete="new-password" required minlength="16" maxlength="1024"></label>
      </div>
      <div class="actions">
        <button type="button" :disabled="keys.length>=8" @click="keys.push(headerNames.find(n=>!keys.includes(n))!)">添加请求头</button>
        <button v-if="keys.length" type="button" @click="keys.pop()">移除末项</button>
        <label v-if="!changed && !keys.length"><input type="checkbox" v-model="clearHeaders">清空原请求头</label>
      </div>
      <div class="actions policy"><button type="button" @click="act('probe')">检查连接</button><button type="button" @click="act('models')">获取模型列表</button></div>
      </fieldset>
      <small role="status">{{message}}</small>
      <label v-if="options.length">可用模型<select @change="draft.model=($event.target as HTMLSelectElement).value"><option value="">请选择</option><option v-for="name in options" :key="name">{{name}}</option></select></label>
      <label>模型名<input required maxlength="160" v-model="draft.model" placeholder="可直接手填"></label>
    </section>
    <div class="columns policy">
      <section>
        <h2>请求参数</h2>
        <label>超时（毫秒）<input type="number" min="1000" max="120000" required v-model.number="draft.timeoutMs"></label>
        <label>输出上限（Token）<input type="number" min="1" max="8192" required v-model.number="draft.maxOutput"></label>
        <label>并发上限<input type="number" min="1" max="64" required v-model.number="draft.concurrency"></label>
        <label>思考策略<select v-model="draft.thinking"><option value="DEFAULT">供应商默认</option><option value="DEEPSEEK_OFF">关闭（thinking.type）</option><option v-for="v in ['NONE','LOW','MEDIUM','HIGH']" :key="v" :value="v">reasoning_effort: {{v.toLowerCase()}}</option></select></label>
        <label><input type="checkbox" v-model="draft.stream">流式响应（可能降级再请求一次）</label>
      </section>
      <section>
        <h2>每百万 Token 单价</h2>
        <label>币种<select v-model="draft.currency" @change="draft.exchangeRate=draft.currency==='CNY'?'1':''"><option>CNY</option><option>USD</option></select></label>
        <label>每单位折合人民币（元）<input required :readonly="draft.currency==='CNY'" v-model="draft.exchangeRate" inputmode="decimal"></label>
        <label>输入单价<input required v-model="draft.inputPrice" inputmode="decimal"></label>
        <label>缓存命中单价<input required v-model="draft.cachePrice" inputmode="decimal"></label>
        <label>输出单价<input required v-model="draft.outputPrice" inputmode="decimal"></label>
        <small>最多六位小数，汇率大于 0 且不超过 100。缓存价不超过输入价，不确定请填输入价。</small>
      </section>
    </div>
    <button class="primary policy" :disabled="locked || pending">{{pending?'处理中…':profile?'保存新版本':'保存草稿'}}</button>
    <div v-if="profile && !locked" class="actions policy">
      <button type="button" @click="act(profile.state==='ENABLED'?'disable':'enable')">{{profile.state==='ENABLED'?'停用':'启用'}}</button>
      <button type="button" class="stop" @click="act('delete')">删除</button>
    </div>
  </fieldset>
  <p v-if="error" role="alert">{{error}}</p>
</form>
</template>
<style scoped>fieldset{border:0;padding:0;margin:0;min-width:0}input{letter-spacing:normal}[role=alert]{position:sticky;bottom:0;padding:12px;background:#fff1e8}</style>
