// SPDX-License-Identifier: MIT
import { describe, expect, it } from 'vitest'
import {
  todayInShanghai,
  validateWorklogDate,
  validateWorklogHours,
  validateWorklogNote,
} from './worklogValidation'

// Asia/Shanghai 2026-12-07 12:00
const NOW = new Date('2026-12-07T04:00:00Z')

describe('todayInShanghai', () => {
  it('按 Asia/Shanghai 取日历日', () => {
    expect(todayInShanghai(NOW)).toBe('2026-12-07')
    // UTC 仍是 12-06，但上海已跨到 12-07。
    expect(todayInShanghai(new Date('2026-12-06T16:30:00Z'))).toBe('2026-12-07')
  })
})

describe('validateWorklogDate', () => {
  it('必填', () => {
    expect(validateWorklogDate('', NOW)).toBe('请选择工时日期')
    expect(validateWorklogDate(null, NOW)).toBe('请选择工时日期')
  })

  it('今天及以前允许，晚于今天拒绝', () => {
    expect(validateWorklogDate('2026-12-07', NOW)).toBeNull()
    expect(validateWorklogDate('2026-11-30', NOW)).toBeNull()
    expect(validateWorklogDate('2026-12-08', NOW)).toBe('工时日期不能晚于今天')
  })
})

describe('validateWorklogHours', () => {
  it('0 与 25 拒绝，0.5 与 24 允许', () => {
    expect(validateWorklogHours(0)).not.toBeNull()
    expect(validateWorklogHours(25)).not.toBeNull()
    expect(validateWorklogHours(0.5)).toBeNull()
    expect(validateWorklogHours(24)).toBeNull()
  })

  it('空值与负数拒绝，边界 24.01 拒绝', () => {
    expect(validateWorklogHours(null)).toBe('请输入工时小时数')
    expect(validateWorklogHours(undefined)).toBe('请输入工时小时数')
    expect(validateWorklogHours(-1)).not.toBeNull()
    expect(validateWorklogHours(24.01)).not.toBeNull()
  })

  it('最多 2 位小数', () => {
    expect(validateWorklogHours(1.25)).toBeNull()
    expect(validateWorklogHours(1.234)).toBe('工时最多 2 位小数')
  })
})

describe('validateWorklogNote', () => {
  it('可空，≤512', () => {
    expect(validateWorklogNote('')).toBeNull()
    expect(validateWorklogNote(null)).toBeNull()
    expect(validateWorklogNote('a'.repeat(512))).toBeNull()
    expect(validateWorklogNote('a'.repeat(513))).toBe('备注最多 512 个字符')
  })
})
