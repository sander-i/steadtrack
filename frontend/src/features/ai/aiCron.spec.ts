// SPDX-License-Identifier: MIT
import { describe, expect, it } from 'vitest'
import {
  AI_CRON_DEFAULT_EXPRESSION,
  aiCronValidationError,
  describeAiCron,
  isValidAiCronExpression,
} from './aiCron'

describe('aiCron 校验', () => {
  it('合法 6 段表达式通过，空值与格式错误返回中文提示', () => {
    expect(isValidAiCronExpression(AI_CRON_DEFAULT_EXPRESSION)).toBe(true)
    expect(isValidAiCronExpression('  0 30 9 * * 1-5  ')).toBe(true)
    expect(isValidAiCronExpression('*/5 */10 0-23 1,15 1-12 0-7')).toBe(true)
    expect(isValidAiCronExpression('0 0 2 * * * *')).toBe(false)
    expect(isValidAiCronExpression('0 2 * * *')).toBe(false)
    expect(isValidAiCronExpression('60 0 2 * * *')).toBe(false)
    expect(isValidAiCronExpression('0 0 24 * * *')).toBe(false)
    expect(isValidAiCronExpression('0 0 2 0 * *')).toBe(false)
    expect(isValidAiCronExpression('0 0 2 * 13 *')).toBe(false)
    expect(isValidAiCronExpression('0 0 2 * * 8')).toBe(false)
    expect(isValidAiCronExpression('0 */0 * * * *')).toBe(false)
    expect(isValidAiCronExpression('0 5-1 * * * *')).toBe(false)

    expect(aiCronValidationError('   ')).toBe('定时表达式不能为空')
    expect(aiCronValidationError('0 0 2 * * *')).toBe('')
    expect(aiCronValidationError('bad')).toBe(
      '定时表达式需为 6 段（秒 分 时 日 月 周），例如 0 0 2 * * *',
    )
  })
})

describe('describeAiCron 中文描述', () => {
  it('常见表达式转换为中文描述', () => {
    expect(describeAiCron('0 0 2 * * *')).toBe('每天 02:00')
    expect(describeAiCron('0 30 9 * * 1-5')).toBe('工作日 09:30')
    expect(describeAiCron('0 0 0 1 * *')).toBe('每月 1 日 00:00')
    expect(describeAiCron('0 0 8 * * 1,3')).toBe('每周一、周三 08:00')
    expect(describeAiCron('0 0 8 * * 7')).toBe('每周日 08:00')
    expect(describeAiCron('0 0 1 5 6 *')).toBe('每年 6 月 5 日 01:00')
    expect(describeAiCron('0 15 * * * *')).toBe('每小时第 15 分')
    expect(describeAiCron('0 */10 * * * *')).toBe('每 10 分钟')
    expect(describeAiCron('0 * * * * *')).toBe('每分钟')
    expect(describeAiCron('*/5 * * * * *')).toBe('每 5 秒')
    expect(describeAiCron('* * * * * *')).toBe('每秒')
    expect(describeAiCron('0 0 2 * * *'.replace('0 0 2', '5 0 2'))).toBe('每天 02:00:05')
  })

  it('无法识别的表达式原样展示，空值显示破折号', () => {
    expect(describeAiCron('')).toBe('—')
    expect(describeAiCron(null)).toBe('—')
    expect(describeAiCron('0 0 2 ? * MON')).toBe('0 0 2 ? * MON')
    expect(describeAiCron('0 0 2 * *')).toBe('0 0 2 * *')
    expect(describeAiCron('0 */10 8 * * *')).toBe('0 */10 8 * * *')
  })
})
