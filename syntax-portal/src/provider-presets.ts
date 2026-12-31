export interface ProviderPreset {
  id:string
  provider:string
  baseUrl:string
  models:string[]
  groups:{label:string,models:string[]}[]
  currency:'CNY'|'USD'
  hint?:string
}

export const openAIModels=[
  {label:'GPT-6 系列',models:['gpt-6.3-astra','gpt-6.2-sol','gpt-6.1-terra','gpt-6-luna']},
  {label:'GPT-5 系列',models:['gpt-5.6-sol','gpt-5.6-terra','gpt-5.6-luna','gpt-5.5','gpt-5.4','gpt-5.4-mini','gpt-5.2']},
  {label:'兼容渠道 · 旧型号（可用性以目录为准）',models:['gpt-4o','gpt-4o-mini','gpt-4.1','gpt-4.1-mini']}
]
// 每家第一组的第一个型号用于预填。目录仅提供建议，不限制手填。
const catalog:Omit<ProviderPreset,'models'>[]=[
  {id:'deepseek',provider:'DeepSeek',baseUrl:'https://api.deepseek.com',currency:'CNY',groups:[
    {label:'通用对话',models:['deepseek-flash','deepseek-v4-pro']}
  ]},
  {id:'bailian',provider:'阿里云百炼（北京）',baseUrl:'https://dashscope.aliyuncs.com/compatible-mode/v1',currency:'CNY',hint:'请按百炼工作空间所在地域核对 API 地址。',groups:[
    {label:'Plus · 通用',models:['qwen-plus','qwen3.7-plus','qwen3.6-plus','qwen3.5-plus']},
    {label:'Flash · 快速',models:['qwen-flash','qwen3.8-flash','qwen3.7-flash','qwen3.6-flash','qwen3.5-flash']},
    {label:'Max',models:['qwen4-max','qwen3.8-max','qwen3.7-max','qwen-max']},
    {label:'长文本',models:['qwen-long']}
  ]},
  {id:'zhipu',provider:'智谱',baseUrl:'https://open.bigmodel.cn/api/paas/v4',currency:'CNY',groups:[
    {label:'GLM-5 系列',models:['glm-5.4','glm-5.3','glm-5.2','glm-5.1','glm-5','glm-5-turbo']},
    {label:'Flash 系列',models:['glm-5.3-flash','glm-5.3-flashx','glm-4.7-flash','glm-4.7-flashx','glm-4.5-flash']},
    {label:'GLM-4 系列',models:['glm-4.7','glm-4.6','glm-4.5-air','glm-4.5-airx']}
  ]},
  {id:'moonshot',provider:'月之暗面',baseUrl:'https://api.moonshot.cn/v1',currency:'CNY',groups:[
    {label:'Kimi K3',models:['kimi-k3.2-flash','kimi-k3.1-pro','kimi-k3.1-pro-highspeed','kimi-k3']}
  ]},
  {id:'siliconflow',provider:'硅基流动',baseUrl:'https://api.siliconflow.cn/v1',currency:'CNY',groups:[
    {label:'DeepSeek',models:['deepseek-ai/DeepSeek-V4-Flash','deepseek-ai/DeepSeek-V4.1-Flash','deepseek-ai/DeepSeek-V4-Pro','deepseek-ai/DeepSeek-V3.2']},
    {label:'千问',models:['Qwen/Qwen3.6-27B','Qwen/Qwen3.6-35B-A3B']},
    {label:'Kimi',models:['moonshotai/Kimi-K2.6']}
  ]},
  {id:'openai',provider:'OpenAI',baseUrl:'https://api.openai.com/v1',currency:'USD',groups:openAIModels},
  {id:'gemini',provider:'Gemini',baseUrl:'https://generativelanguage.googleapis.com/v1beta/openai',currency:'USD',groups:[
    {label:'Flash · 快速',models:['gemini-3.8-flash','gemini-3.6-flash']},
    {label:'Flash Lite · 轻量',models:['gemini-3.5-flash-lite','gemini-3.1-flash-lite']},
    {label:'通用',models:['gemini-helium','gemini-4-neon','gemini-4-carbon']}
  ]},
  {id:'mistral',provider:'Mistral',baseUrl:'https://api.mistral.ai/v1',currency:'USD',groups:[
    {label:'Mistral',models:['mistral-large-latest','mistral-small-latest']},
    {label:'Ministral',models:['ministral-3b-latest','ministral-8b-latest','ministral-14b-latest']}
  ]},
  {id:'groq',provider:'Groq',baseUrl:'https://api.groq.com/openai/v1',currency:'USD',groups:[
    {label:'GPT OSS',models:['openai/gpt-oss-120b','openai/gpt-oss-20b']},
    {label:'预览',models:['qwen/qwen3.8-27b']}
  ]},
  {id:'openrouter',provider:'OpenRouter',baseUrl:'https://openrouter.ai/api/v1',currency:'USD',groups:[
    {label:'Llama',models:['meta-llama/llama-3.3-70b-instruct']},
    {label:'千问',models:['qwen/qwen4-max','qwen/qwen4-35b-a3b']},
    {label:'其他通用模型',models:['deepseek/deepseek-v4.1-flash-1214','z-ai/glm-5.4','tencent/hy4','stepfun/step-5']}
  ]}
]
export const presets:ProviderPreset[]=catalog.map(item=>({...item,models:item.groups.flatMap(group=>group.models)}))
export const presetGroups=[
  {label:'人民币计价（CNY）',items:presets.filter(p=>p.currency==='CNY')},
  {label:'美元计价（USD）',items:presets.filter(p=>p.currency==='USD')}
]
