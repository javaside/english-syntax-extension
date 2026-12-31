import { presets } from './provider-presets'

// Offline standard text rates per million tokens: uncached input, cache read, output.
// null means no applicable automatic cache rate was verified, never a free cache hit.
type Rate = [number, number|null, number, string?]
type Table = {source:string, rows:Record<string,Rate>, note?:string}
const tier='阶梯计价，按最高常规档估算，短文本实际费用可能更低。'
const peak='分时计价，按高峰时段估算。'
const catalog:Record<string,Table> = {
  zhipu:{source:'https://docs.bigmodel.cn/cn/guide/start/pricing',rows:{
    'glm-5.4':[8,2,28], 'glm-5.3':[8,2,28], 'glm-5.2':[8,2,28],
    'glm-5.1':[8,2,28,tier], 'glm-5':[6,1.5,22,tier], 'glm-5-turbo':[7,1.8,26,tier],
    'glm-5.3-flash':[0.8,0.23,2.8], 'glm-5.3-flashx':[2,0.57,7],
    'glm-4.7-flashx':[0.5,0.1,3], 'glm-4.7':[4,0.8,16,tier], 'glm-4.5-air':[1.2,0.24,8,tier]
  }},
  deepseek:{source:'https://api-docs.deepseek.com/zh-cn/quick_start/pricing/',note:peak,rows:{
    'deepseek-flash':[2,0.04,8], 'deepseek-v4-pro':[9,0.3,27]
  }},
  // Beijing implicit cache rates: https://help.aliyun.com/zh/model-studio/context-cache
  bailian:{source:'https://help.aliyun.com/zh/model-studio/model-pricing',note:'适用于北京地域。',rows:{
    'qwen-plus':[4.8,0.96,64,tier+'输出按思考模式估算。'], 'qwen3.7-plus':[6,1.2,24,tier],
    'qwen3.6-plus':[8,null,48,tier], 'qwen3.5-plus':[4,null,24,tier],
    'qwen-flash':[1.2,0.24,12,tier], 'qwen3.8-flash':[0.8,0.1,2.7],
    'qwen3.7-flash':[1.2,0.24,4.8,tier], 'qwen3.6-flash':[4.8,null,28.8,tier],
    'qwen3.5-flash':[1.2,null,12,tier], 'qwen4-max':[10,null,30],
    'qwen3.8-max':[12,1.5,36], 'qwen3.7-max':[12,2.4,36], 'qwen-max':[2.4,0.48,9.6], 'qwen-long':[0.5,null,2]
  }},
  moonshot:{source:'https://platform.kimi.com/docs/pricing/chat',rows:{
    'kimi-k3.2-flash':[2,0.04,8], 'kimi-k3.1-pro':[13,1.3,68],
    'kimi-k3.1-pro-highspeed':[26,1.3,136], 'kimi-k3':[20,2,100]
  }},
  siliconflow:{source:'https://www.siliconflow.cn/pricing',rows:{
    'deepseek-ai/DeepSeek-V4-Flash':[3,0.3,9,peak], 'deepseek-ai/DeepSeek-V4.1-Flash':[2,0.04,8,peak],
    'deepseek-ai/DeepSeek-V4-Pro':[12,1,24], 'deepseek-ai/DeepSeek-V3.2':[4,0.4,6],
    'Qwen/Qwen3.6-27B':[3,null,18], 'Qwen/Qwen3.6-35B-A3B':[1.8,null,10.8]
  }},
  openai:{source:'https://developers.openai.com/api/docs/pricing',rows:{
    'gpt-6.3-astra':[16,0.8,60,tier], 'gpt-6.2-sol':[4,0.2,15,tier],
    'gpt-6.1-terra':[2,0.1,7.5,tier], 'gpt-6-luna':[0.2,0.02,0.75,tier],
    'gpt-5.6-sol':[10,1,45,tier], 'gpt-5.6-terra':[4,0.4,18,tier], 'gpt-5.6-luna':[0.4,0.04,1.8,tier],
    'gpt-5.5':[10,1,45,tier], 'gpt-5.4':[5,0.5,22.5,tier], 'gpt-5.4-mini':[0.75,0.075,4.5],
    'gpt-5.2':[1.75,0.175,14], 'gpt-4o':[2.5,1.25,10], 'gpt-4o-mini':[0.15,0.075,0.6],
    'gpt-4.1':[2,0.5,8], 'gpt-4.1-mini':[0.4,0.1,1.6]
  }},
  gemini:{source:'https://ai.google.dev/gemini-api/docs/pricing',rows:{
    'gemini-3.8-flash':[1.5,0.15,7.5,'采用 2027-01-01 起的常规价，不使用限时低价。'],
    'gemini-3.6-flash':[1.5,0.15,7.5,'采用 2027-01-01 起的常规价，不使用限时低价。'],
    'gemini-3.5-flash-lite':[0.3,0.03,2.5], 'gemini-3.1-flash-lite':[0.25,0.025,1.5],
    'gemini-helium':[1.5,0.075,7.5], 'gemini-4-neon':[3,0.15,15], 'gemini-4-carbon':[4,0.2,20]
  }},
  mistral:{source:'https://docs.mistral.ai/inference/pricing',note:'latest 指向的版本可能变化，请核对。',rows:{
    'mistral-large-latest':[0.7,0.07,2.1], 'mistral-small-latest':[0.15,null,0.6],
    'ministral-3b-latest':[0.1,null,0.1], 'ministral-8b-latest':[0.15,null,0.15], 'ministral-14b-latest':[0.2,null,0.2]
  }},
  groq:{source:'https://console.groq.com/docs/models',rows:{
    'openai/gpt-oss-120b':[0.33,0.17,0.71], 'openai/gpt-oss-20b':[0.17,0.09,0.36], 'qwen/qwen3.8-27b':[0.8,null,4]
  }},
  openrouter:{source:'https://openrouter.ai/models',rows:{}}
}

export function referencePrice(provider:string, baseUrl:string, model:string) {
  const endpoint=baseUrl.trim().replace(/\/$/,'')
  const manualOnly=endpoint==='https://open.bigmodel.cn/api/coding/paas/v4'
  const preset=presets.find(p=>(p.baseUrl===endpoint || (manualOnly && p.id==='zhipu')) &&
    [p.provider,p.id].some(name=>name.toLowerCase()===provider.trim().toLowerCase()))
  if(!preset || !model) return
  const table=catalog[preset.id]
  const known=preset.models.includes(model)
  const source=known && preset.id==='openrouter' ? `https://openrouter.ai/${model}` : table.source
  const meta={source,manualOnly,checked:'2026-12-31',currency:preset.currency,provider:preset.provider}
  if(!known || !Object.hasOwn(table.rows,model)) {
    let note='未核实此型号的标准单价，请按供应商报价手动填写。'
    if(preset.id==='openrouter') note='不同渠道的价格可能不同，请按实际使用的渠道手动填写。'
    if(preset.id==='zhipu' && model==='glm-4.7-flash') note='官方标注为免费模型。当前计费规则不支持零价，请勿虚填单价。'
    if(preset.id==='zhipu' && model==='glm-4.5-flash') note='该型号已下线，请改选 glm-4.7-flash 或其他在售型号。'
    return {...meta,note,prices:undefined}
  }
  const [input,cache,output,rule]=table.rows[model]
  const note=(table.note??'')+(rule??'')+(cache===null?'未核实适用的缓存命中单价，暂按输入单价估算。':'')
  return {...meta,note,prices:{inputPrice:String(input),cachePrice:String(cache??input),outputPrice:String(output)}}
}
