// SPDX-License-Identifier: MIT
import { describe, expect, it } from 'vitest'
import { qk } from './queryKeys'

function hasUndefined(value: unknown): boolean {
  if (value === undefined) {
    return true
  }
  if (Array.isArray(value)) {
    return value.some((entry) => hasUndefined(entry))
  }
  if (typeof value === 'object' && value !== null) {
    return Object.values(value).some((entry) => hasUndefined(entry))
  }
  return false
}

describe('工作项 queryKey', () => {
  it('items 键包含项目 key 与分页参数，可序列化且无 undefined', () => {
    const key = qk.items('PAY', { page: 2, size: 50 })
    expect(key).toEqual(['projects', 'PAY', 'items', { page: 2, size: 50 }])
    expect(hasUndefined(key)).toBe(false)
    expect(JSON.parse(JSON.stringify(key))).toEqual(key)
  })

  it('item 键仅由 itemKey 组成', () => {
    const key = qk.item('PAY-118')
    expect(key).toEqual(['work-items', 'PAY-118'])
    expect(hasUndefined(key)).toBe(false)
  })

  it('itemEvents 键包含分页参数且可序列化', () => {
    const key = qk.itemEvents('PAY-118', { page: 3, size: 20 })
    expect(key).toEqual(['work-items', 'PAY-118', 'events', { page: 3, size: 20 }])
    expect(hasUndefined(key)).toBe(false)
    expect(JSON.parse(JSON.stringify(key))).toEqual(key)
  })

  it('itemExternalLinks 是独立缓存键，可序列化且无 undefined', () => {
    const key = qk.itemExternalLinks('PAY-118')
    expect(key).toEqual(['work-items', 'PAY-118', 'external-links'])
    expect(hasUndefined(key)).toBe(false)
    expect(JSON.parse(JSON.stringify(key))).toEqual(key)
  })
})
