import { expect, test } from 'vitest'
import { money, microMoney, diagnosis, taskLabel } from './display'

test('两位起，保留微元精度，未知值不冒充零费用', () => {
  expect(money('100.000000')).toBe('¥100.00')
  expect(money('0.000000')).toBe('¥0.00')
  expect(money('999999999.000001')).toBe('¥999999999.000001')
  expect(microMoney(8692)).toBe('¥0.008692')
  expect(microMoney(120000)).toBe('¥0.12')
  expect(money('')).toBe('—')
})
test('概览和明细只展示已知任务与诊断，不回显未知内容', () => {
  expect(taskLabel('CORE')).toBe('句法分析')
  expect(taskLabel('constructor')).toBe('未知功能')
  expect(diagnosis('上游原文')).not.toContain('上游原文')
  expect(diagnosis('派发中，请刷新')).toContain('调用中')
  expect(diagnosis('流式被拒，请核对降级记录')).toContain('重试')
})
