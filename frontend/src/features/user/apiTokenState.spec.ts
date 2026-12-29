// SPDX-License-Identifier: MIT
import { describe, expect, it } from 'vitest'
import type { ApiTokenRecord } from '@/api/apiTokens'
import {
  getApiTokenStatus,
  getApiTokenStatusMeta,
  isApiTokenActive,
  isApiTokenCopyable,
  isApiTokenExpired,
  partitionApiTokens,
} from './apiTokenState'

const NOW = new Date('2026-12-23T12:00:00.000Z').getTime()

function makeToken(overrides: Partial<ApiTokenRecord> = {}): ApiTokenRecord {
  return {
    id: 'tok-default',
    name: '默认令牌',
    tokenPrefix: 'steadtrack_pat_abcd',
    scopes: ['workitem:read'],
    expiresAt: '2027-01-23T12:00:00.000Z',
    lastUsedAt: null,
    revokedAt: null,
    createdAt: '2026-12-01T00:00:00.000Z',
    ...overrides,
  }
}

describe('apiTokenState 令牌状态判定与分区工具', () => {
  it('准确判定过期边界（含 null、未来、当前时刻与过去时间）', () => {
    expect(isApiTokenExpired(null, NOW)).toBe(false)
    expect(isApiTokenExpired('2026-12-23T12:00:01.000Z', NOW)).toBe(false)
    expect(isApiTokenExpired('2026-12-23T12:00:00.000Z', NOW)).toBe(true)
    expect(isApiTokenExpired('2026-12-22T23:59:59.000Z', NOW)).toBe(true)
    expect(isApiTokenExpired('invalid-date', NOW)).toBe(false)
  })

  it('区分有效、已过期、已吊销三类状态与徽标语义', () => {
    const active = makeToken({ id: '1', expiresAt: '2027-01-01T00:00:00.000Z' })
    const noExpiry = makeToken({ id: '2', expiresAt: null })
    const expired = makeToken({ id: '3', expiresAt: '2026-12-01T00:00:00.000Z' })
    const revoked = makeToken({ id: '4', revokedAt: '2026-12-10T00:00:00.000Z' })
    const revokedAndExpired = makeToken({
      id: '5',
      expiresAt: '2026-12-01T00:00:00.000Z',
      revokedAt: '2026-12-02T00:00:00.000Z',
    })

    expect(getApiTokenStatus(active, NOW)).toBe('active')
    expect(getApiTokenStatusMeta(active, NOW)).toEqual({
      status: 'active',
      label: '有效',
      tagType: 'success',
      tagEffect: 'plain',
    })

    expect(getApiTokenStatus(noExpiry, NOW)).toBe('active')
    expect(isApiTokenActive(noExpiry, NOW)).toBe(true)

    expect(getApiTokenStatus(expired, NOW)).toBe('expired')
    expect(getApiTokenStatusMeta(expired, NOW)).toEqual({
      status: 'expired',
      label: '已过期',
      tagType: 'warning',
      tagEffect: 'plain',
    })

    expect(getApiTokenStatus(revoked, NOW)).toBe('revoked')
    expect(getApiTokenStatusMeta(revoked, NOW)).toEqual({
      status: 'revoked',
      label: '已吊销',
      tagType: 'info',
      tagEffect: 'light',
    })

    // 同时满足已吊销和已过期时，优先展示已吊销
    expect(getApiTokenStatus(revokedAndExpired, NOW)).toBe('revoked')
  })

  it('将三类令牌准确分入可用与不可用分区并保持顺序', () => {
    const tokens: ApiTokenRecord[] = [
      makeToken({ id: 'a1', name: '在用-1', expiresAt: '2027-02-01T00:00:00.000Z' }),
      makeToken({ id: 'e1', name: '已过期-1', expiresAt: '2026-12-20T00:00:00.000Z' }),
      makeToken({ id: 'r1', name: '已吊销-1', revokedAt: '2026-12-21T00:00:00.000Z' }),
      makeToken({ id: 'a2', name: '在用-2', expiresAt: null }),
    ]

    const result = partitionApiTokens(tokens, NOW)
    expect(result.active.map((item) => item.id)).toEqual(['a1', 'a2'])
    expect(result.inactive.map((item) => item.id)).toEqual(['e1', 'r1'])
    expect(result.active.length + result.inactive.length).toBe(tokens.length)
  })

  it('copyable 缺省或 false 时均不可复制，仅显式 true 时可复制', () => {
    expect(isApiTokenCopyable(makeToken())).toBe(false)
    expect(isApiTokenCopyable(makeToken({ copyable: false }))).toBe(false)
    expect(isApiTokenCopyable(makeToken({ copyable: true }))).toBe(true)
  })

  it('空字符串 revokedAt 视为未吊销，恰好到达过期时刻归入不可用分区', () => {
    const emptyRevoked = makeToken({
      id: 'empty-revoked',
      revokedAt: '',
      expiresAt: '2027-01-01T00:00:00.000Z',
    })
    const boundaryExpired = makeToken({
      id: 'boundary-expired',
      revokedAt: null,
      expiresAt: '2026-12-23T12:00:00.000Z',
    })

    expect(getApiTokenStatus(emptyRevoked, NOW)).toBe('active')
    expect(getApiTokenStatus(boundaryExpired, NOW)).toBe('expired')

    const partitioned = partitionApiTokens([emptyRevoked, boundaryExpired], NOW)
    expect(partitioned.active.map((item) => item.id)).toEqual(['empty-revoked'])
    expect(partitioned.inactive.map((item) => item.id)).toEqual(['boundary-expired'])
    expect(partitionApiTokens([], NOW)).toEqual({ active: [], inactive: [] })
  })
})
