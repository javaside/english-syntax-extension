// Display only: keep submitted values and accounting in their original units.
export function money(value: string): string {
  if (!/^\d+(?:\.\d{1,6})?$/.test(value)) return '—'
  const [whole, fraction = ''] = value.split('.')
  return `¥${whole}.${fraction.replace(/0+$/, '').padEnd(2, '0')}`
}

export function microMoney(value: number): string {
  if (!Number.isSafeInteger(value) || value < 0) return '—'
  const digits = String(value).padStart(7, '0')
  return money(`${digits.slice(0, -6)}.${digits.slice(-6)}`)
}

const tasks = new Map([
  ['CORE','句法分析'], ['DETAIL','成分详解'], ['SENTENCE_DETAILS','整句详解'],
  ['CHAT','追问对话'], ['CORRECTION','纠正反馈'], ['REPAIR','自动修正']
])
export const taskLabel = (task: string) => tasks.get(task) ?? '未知功能'

// Accept legacy server labels too, but never render arbitrary provider text.
const messages = new Map([
  ['派发中，请刷新','调用中，请稍后刷新'],
  ['等待回调，请刷新','正在等待调用结果，请稍后刷新'],
  ['供应商已返回','供应商已返回'],
  ['已取消，请检查客户端连接','请求已取消，请检查客户端连接'],
  ['流式被拒，请核对降级记录','供应商不支持本次流式请求，请查看重试记录'],
  ['流式被拒','供应商拒绝了流式请求'],
  ['未发送，请检查服务状态','本次请求未发送给模型'],
  ['供应商拒绝授权，请核对模型密钥和权限','模型身份验证失败，请检查 API Key 和访问权限'],
  ['余额不足，请核对供应商账户','模型供应商账户余额不足，请检查余额'],
  ['供应商限流，请稍后重试','供应商限流，请检查请求频率和并发设置'],
  ['请求被拒，请核对模型配置和参数','请求被拒绝，请检查模型配置和请求参数'],
  ['供应商异常，请检查服务状态','模型供应商服务异常，请稍后再试'],
  ['超时，请检查网络或缩短输入','模型响应超时，请检查超时设置和供应商服务状态'],
  ['连接失败，请检查网络','无法连接模型供应商，请检查网络和 API 地址'],
  ['响应异常或中断，请核对供应商记录','模型响应异常或中断，请核对供应商的调用记录'],
  ['缺少用量，请核对供应商账单','供应商未返回用量信息，请核对供应商账单'],
  ['输出超限或编码异常，请缩短输入','输出过长或编码异常，请缩短输入'],
  ['内容被过滤，请检查输入','内容被过滤，请检查输入'],
  ['结果未知，请核对供应商记录','暂时无法确认调用结果，请核对供应商账单']
])
export const diagnosis = (result: string) => messages.get(result) ?? '原因未知，请核对供应商的调用记录'
