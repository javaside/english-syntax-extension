import { z } from 'zod'

// The portal CSP prohibits dynamic code generation.
z.config({ jitless: true })

const stages = { SIGN_IN_REQUIRED:401, FORBIDDEN:403, VERIFY_REQUIRED:403, READY:200 }
const sessionSchema = z.object({
  stage:z.enum(['SIGN_IN_REQUIRED','FORBIDDEN','VERIFY_REQUIRED','READY']),
  csrfToken:z.string().min(1), nextAction:z.enum(['CONFIGURE_LOGIN','LOGIN','VERIFY','LOGOUT','OVERVIEW'])
})
export type Session = z.infer<typeof sessionSchema>
const setting = z.enum(['MISSING','CONFIGURED'])
const amount = z.string().regex(/^\d+\.\d{6}$/)
const overviewSchema = z.object({
  scope:z.enum(['PAUSED','TRIAL','TRIAL_UNAVAILABLE','OPEN']),
  checks:z.object({database:z.literal('AVAILABLE'),redis:z.enum(['AVAILABLE','UNAVAILABLE']),
    model:setting.or(z.literal('DRAFT')),ledger:setting,limits:setting,policy:setting.or(z.literal('INCOMPATIBLE')),trial:z.literal('NOT_RUN')}),
  nextAction:z.enum(['CHECK_REDIS','SET_MODEL','CHECK_LEDGER','SET_POLICY','RUN_TEST']),
  budget:z.object({unit:z.literal('CNY'),used:amount,reserved:amount,limit:amount.nullable()})
})
const catalogSchema = z.strictObject({
  provider:z.literal('deepseek'),model:z.literal('deepseek-flash'),version:z.int().nonnegative(),
  updatedAt:z.iso.datetime().nullable(),writable:z.boolean(),priceVersion:z.int(),
  inputRate:z.number().positive(),outputRate:z.number().positive(),maxInput:z.int(),maxOutput:z.int()
})
export type Catalog = z.infer<typeof catalogSchema>
export async function models() {
  const {status,data}=await request('models')
  if (status===401 || status===403) return
  if (status!==200) throw Error()
  return catalogSchema.parse(data)
}
export async function save(current:Catalog,csrf:string,apiKey:string) {
  const {provider,model,version}=current
  const {status,data}=await request(version?'models/deepseek-flash/rotate':'models',csrf,
    new URLSearchParams({provider,model,version:String(version),apiKey}))
  if (status===401 || status===403) return 'expired'
  if (status===409) return 'conflict'
  if (status===400) return 'invalid'
  if (status===503 && data?.error==='MASTER_UNAVAILABLE') return 'locked'
  if (status!==200 || data?.version!==version+1) throw Error()
  return catalogSchema.parse(data)
}
export type Overview = z.infer<typeof overviewSchema>
export type Action = 'verify' | 'lock' | 'logout'
export class DatabaseUnavailable extends Error {}

async function request(path: string, csrf?: string, body?:URLSearchParams) {
  const headers: Record<string,string> = {Accept:'application/json'}
  if (csrf) headers['X-CSRF-TOKEN'] = csrf
  const response = await fetch('/api/admin/v1/'+path, {
    method:body?'POST':'GET', credentials:'same-origin', mode:'same-origin', redirect:'error',
    cache:'no-store', signal:AbortSignal.timeout(12000), headers, body
  })
  if (!response.headers.get('content-type')?.includes('application/json')) throw Error()
  const data = await response.json()
  if (response.status===503 && data?.error==='DATABASE_UNAVAILABLE') throw new DatabaseUnavailable()
  return {status:response.status,data}
}
export async function session() {
  const {status,data} = await request('session')
  const state = sessionSchema.parse(data)
  if (stages[state.stage]!==status) throw Error()
  return state
}
export async function overview() {
  const {status,data} = await request('overview')
  if (status===401 || status===403) return
  if (status!==200) throw Error()
  return overviewSchema.parse(data)
}
export async function submit(action:Action, csrf:string, code:string) {
  const {status,data} = await request(action,csrf,new URLSearchParams(action==='verify'?{code}:{}))
  if (status===200 && data.stage===({verify:'READY',lock:'VERIFY_REQUIRED',logout:'SIGN_IN_REQUIRED'})[action]) return ''
  return data.error==='INVALID_CODE'?'口令错误或已过期，请重新生成。':'操作未确认，请核对当前状态后重试。'
}
