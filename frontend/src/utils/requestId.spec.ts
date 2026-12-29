// SPDX-License-Identifier: MIT
import { describe, expect, it } from 'vitest'
import { createRequestId, ensureRequestId, isValidRequestId } from './requestId'

const UUID_V4_PATTERN = /^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i

describe('requestId', () => {
  it('createRequestId 返回合法的 UUID v4', () => {
    const id = createRequestId()
    expect(id).toMatch(UUID_V4_PATTERN)
    expect(isValidRequestId(id)).toBe(true)
  })

  it('createRequestId 连续生成的 ID 不重复', () => {
    const ids = new Set(Array.from({ length: 100 }, () => createRequestId()))
    expect(ids.size).toBe(100)
  })

  it('拒绝非法请求 ID', () => {
    expect(isValidRequestId(undefined)).toBe(false)
    expect(isValidRequestId(null)).toBe(false)
    expect(isValidRequestId('')).toBe(false)
    expect(isValidRequestId('not-a-uuid')).toBe(false)
    expect(isValidRequestId('550e8400-e29b-11d4-a716-446655440000')).toBe(false) // 非 v4
    expect(isValidRequestId('550e8400-e29b-41d4-c716-446655440000')).toBe(false) // 变体位非法
  })

  it('ensureRequestId 复用合法的已有 ID', () => {
    const id = createRequestId()
    expect(ensureRequestId(id)).toBe(id)
  })

  it('ensureRequestId 对非法或缺省的 ID 生成新值', () => {
    const generated = ensureRequestId('invalid')
    expect(generated).not.toBe('invalid')
    expect(isValidRequestId(generated)).toBe(true)

    const generatedFromEmpty = ensureRequestId()
    expect(isValidRequestId(generatedFromEmpty)).toBe(true)
  })
})
