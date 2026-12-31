import { z } from 'zod'

// The portal CSP prohibits dynamic code generation.
z.config({ jitless: true })

const stages = { SIGN_IN_REQUIRED:401, FORBIDDEN:403, READY:200 }
const sessionSchema = z.object({
  stage:z.enum(['SIGN_IN_REQUIRED','FORBIDDEN','READY']),
  grantId:z.string().min(1).optional(),
  csrfToken:z.string().min(1), nextAction:z.enum(['CONFIGURE_LOGIN','LOGIN','LOGOUT','OVERVIEW'])
})
export type Session = z.infer<typeof sessionSchema>
const setting = z.enum(['MISSING','CONFIGURED'])
const amount = z.string().regex(/^\d+\.\d{6}$/)
const overviewSchema = z.object({
  stats:z.object({users:z.int().nonnegative(),calls:z.int().nonnegative(),success:z.int().nonnegative(),
    failures:z.int().nonnegative(),points:z.string().regex(/^\d+$/),running:z.int().nonnegative(),waiting:z.int().nonnegative(),
    recent:z.array(z.object({number:z.string().regex(/^[a-f0-9]{8}$/),at:z.iso.datetime(),task:z.string(),result:z.string().max(100)}))}).optional(),
  availability:z.enum(['AVAILABLE','NOT_CONFIGURED','PAUSED','SCOPE','COOLDOWN','SITE','PERSONAL']).optional(),
  scope:z.enum(['EMERGENCY','PAUSED','TRIAL','TRIAL_UNAVAILABLE','OPEN']),
  checks:z.object({database:z.literal('AVAILABLE'),redis:z.enum(['AVAILABLE','UNAVAILABLE']),
    model:setting.or(z.literal('DRAFT')),ledger:setting,limits:setting,policy:setting.or(z.literal('INCOMPATIBLE')),trial:z.enum(['NOT_RUN','VERIFIED','FAILED'])}),
  nextAction:z.enum(['CHECK_REDIS','SET_MODEL','CHECK_LEDGER','SET_POLICY','RUN_TEST','SET_SCOPE']),
  budget:z.object({unit:z.literal('CNY'),used:amount,reserved:amount,limit:amount.nullable()})
})
const catalogSchema = z.strictObject({
  initialization:z.enum(['CONFIRM_UNUSED','READY','CHECK_LOCAL_SETUP','CHECK_INSTALLATION','CHECK_DATABASE','RESTORE_KEYS']).optional(),
  provider:z.string().min(1),model:z.string().min(1),version:z.int().nonnegative(),
  updatedAt:z.iso.datetime().nullable(),writable:z.boolean(),canInitialize:z.boolean().optional(),priceVersion:z.int(),
  inputRate:z.number().positive(),outputRate:z.number().positive(),maxInput:z.int(),maxOutput:z.int()
})
export type Catalog = z.infer<typeof catalogSchema>
export async function models() {
  const {status,data}=await request('models')
  if (status===401 || status===403) return
  if (status!==200) throw Error()
  return catalogSchema.parse(data)
}
const str=z.string(), version=z.int().nonnegative()
export const profileSchema=z.strictObject({id:z.int().positive(),version:z.int().positive(),priceVersion:z.int(),
  state:z.enum(['ENABLED','DISABLED','DELETED']),verified:z.boolean(),headerCount:z.int(),
  settings:z.strictObject({name:str,provider:str,model:str,baseUrl:str,timeoutMs:z.int(),stream:z.boolean(),thinking:str,
    maxOutput:z.int(),concurrency:z.int(),currency:str,exchangeRate:str,inputPrice:str,cachePrice:str,outputPrice:str})})
export type Profile=z.infer<typeof profileSchema>
const inventory=z.strictObject({profiles:z.array(profileSchema),writable:z.boolean()})
const routing=z.strictObject({version:str,epoch:str,selected:z.array(profileSchema),routes:z.strictObject({model:version,core:version,detail:version,chat:version,correction:version})})
export type Routing=z.infer<typeof routing>
export const offerSchema=z.strictObject({
  key:z.uuid(),id:z.int().positive(),version:z.int().positive(),price:z.int(),provider:str,baseUrl:str,model:str,
  maxMicros:z.int().positive(),initialize:z.boolean(),siteMicros:z.int().positive(),points:z.int().positive(),chat:version,
  limits:z.string().regex(/^\d+(,\d+){5}$/),policy:str,epoch:str,current:z.enum(['PAUSED','TRIAL','OPEN']),
  routes:routing.shape.routes,overrides:z.boolean()
})
export type Offer=z.infer<typeof offerSchema>
export const receiptSchema=z.strictObject({key:z.uuid(),micros:version,scope:z.enum(['TRIAL','OPEN','PAUSED']),id:version,version,model:str})
async function read<T>(path:string,schema:z.ZodType<T>) {
  const {status,data}=await request(path)
  if(status===401 || status===403) return
  if(status!==200) throw Error()
  return schema.parse(data)
}
export const profiles=()=>read('profiles',inventory)
export const routes=()=>read('routes',routing)
export const describe=(p:Profile)=>`${p.settings.name} · v${p.version} · ${p.settings.model}`
const quotaSchema=z.strictObject({
  savedScope:z.enum(['OPEN','TRIAL']).optional(),scope:overviewSchema.shape.scope,version:z.string().regex(/^\d+$/),epoch:z.string().regex(/^\d+$/),model:z.int().nonnegative(),
  site:amount.nullable(),points:z.string().regex(/^\d*$/),chat:z.string().regex(/^\d*$/),
  limits:z.string().regex(/^\d+(,\d+){5}$/).nullable(),used:amount,reserved:amount,
  pressure:z.enum(['OPEN','WARN','PRELOAD','ALL']),minimum:amount,minimumPoints:z.int().positive(),
  compatible:z.boolean(),verified:z.boolean(),tried:z.boolean(),digest:z.boolean(),redis:z.boolean()
})
export type Policy=z.infer<typeof quotaSchema>
export async function policy() {
  const {status,data}=await request('quota')
  if(status===401 || status===403) return
  if(status!==200) throw Error()
  return quotaSchema.parse(data)
}
export async function change(path:'scope'|'quota'|'routes',csrf:string,fields:Record<string,string>) {
  const {status,data}=await request(path,csrf,new URLSearchParams(fields))
  if(status===401 || status===403) return 'expired'
  if(status===409) return 'conflict'
  if(status===400) return 'invalid'
  if(status!==200 || data.saved!==true) throw Error()
  return 'saved'
}
export type Overview = z.infer<typeof overviewSchema>
export class LegacyBackend extends Error {}
export class DatabaseUnavailable extends Error {}
export class MissingProfiles extends Error {}

const attempt=z.strictObject({
  outcome:z.string().max(64).nullish(),reason:z.string().max(64).nullish(),
  ordinal:z.union([z.literal(1),z.literal(2)]),at:z.iso.datetime(),result:z.string().max(100),
  denied:z.enum(['ACCESS','POLICY']).nullable(),tokens:z.string().regex(/^\d+ \/ \d+ \/ \d+$/).nullable(),
  cached:z.string().regex(/^\d+$/).nullable(),meter:z.enum(['HELD','UNKNOWN','ESTIMATE']),yuan:amount
})
const page=z.strictObject({
  items:z.array(z.strictObject({
    modelVersion:version.nullable(),priceVersion:version.nullable(),number:z.string().regex(/^[a-f0-9]{8}$/),at:z.iso.datetime(),client:z.enum(['CHROME','IDEA','ADMIN','未知']),
    userRef:z.string().regex(/^[a-f0-9]{12}$/).nullish(),model:str.nullish(),provider:str.nullish(),
    queueMs:z.number().nonnegative().nullish(),elapsedMs:z.number().nonnegative().nullish(),
    task:z.enum(['CORE','DETAIL','SENTENCE_DETAILS','CHAT','CORRECTION','REPAIR','未知']),
    status:z.enum(['RESERVED','DISPATCHED','FALLBACK','USED','CANCELLED','RELEASED','UNKNOWN']),
    points:z.string().regex(/^\d+$/),held:z.string().regex(/^\d+$/),site:amount,trialValid:z.boolean().nullable().optional(),attempts:z.array(attempt).max(2)
  })).max(50),next:z.string().regex(/^\d{16}:[a-f0-9]{64}$/).nullable()
})
export type Page=z.infer<typeof page>
type CallRow=Page['items'][number]
export type RequestFilters = {
  search?:string
  task?:Exclude<CallRow['task'],'未知'> | ''
  status?:Exclude<CallRow['status'],'UNKNOWN'> | 'FAILED' | ''
  since?:number | ''
}
export async function requests(cursor?:string, filters:RequestFilters={}) {
  const {status,data}=await request('requests',undefined,undefined,cursor,filters)
  if(status===401 || status===403) return
  if(status!==200) throw Error()
  return page.parse(data)
}
export async function request(path: string, csrf?: string, body?:URLSearchParams|string,cursor?:string,filters?:RequestFilters) {
  const headers: Record<string,string> = {Accept:'application/json'}
  if (filters) {
    const search=filters.search?.trim()
    if(search) headers['X-Search']=encodeURIComponent(search)
    if(filters.task) headers['X-Task']=filters.task
    if(filters.status) headers['X-Status']=filters.status
    if(typeof filters.since==='number') headers['X-Since']=String(z.int().min(1).max(48).parse(filters.since))
  }
  if(typeof body==='string') headers['Content-Type']='application/json'
  if(cursor) headers['X-Cursor']=cursor
  if (csrf) headers['X-CSRF-TOKEN'] = csrf
  const response = await fetch('/api/admin/v1/'+path, {
    method:body?(path==='quota'?'PUT':'POST'):'GET', credentials:'same-origin', mode:'same-origin', redirect:'error',
    cache:'no-store', signal:AbortSignal.timeout(path.endsWith('/trial') || path==='profiles/activate'?255000:path==='profiles' && body?135000:12000), headers, body
  })
  const type=response.headers.get('content-type')??''
  if(path==='profiles/quick-check' && ([404,405].includes(response.status) || type.includes('text/html'))) throw new MissingProfiles()
  if(path==='profiles' || path==='models'){
    if(response.status===401 || response.status===403) return {status:response.status,data:null}
    if(path==='profiles' && (response.status===404 || response.status===405 || (response.ok && type.includes('text/html')))) throw new MissingProfiles()
  }
  if (!type.includes('application/json')) throw Error()
  const data = await response.json()
  if (response.status===503 && data?.error==='DATABASE_UNAVAILABLE') throw new DatabaseUnavailable()
  return {status:response.status,data}
}
export async function session() {
  const {status,data} = await request('session')
  if(status===403 && data.stage==='VERIFY_REQUIRED') throw new LegacyBackend()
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
export async function logout(csrf:string) {
  const {status,data} = await request('logout',csrf,new URLSearchParams())
  return status===200 && data.stage==='SIGN_IN_REQUIRED' ? '' : '退出未确认，请核对当前状态后重试。'
}
