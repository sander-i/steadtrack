// SPDX-License-Identifier: MIT
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { qk } from './queryKeys'

const { requestMock } = vi.hoisted(() => ({ requestMock: vi.fn() }))

vi.mock('@/api/client', () => ({ request: requestMock }))

import {
  fetchAnnualStats,
  fetchCycleStats,
  fetchMonthlyStats,
  fetchOverdueStats,
  fetchWorklogStats,
  rebuildStats,
} from './stats'

beforeEach(() => {
  requestMock.mockReset()
  requestMock.mockResolvedValue({ data: { calcVersion: 1 } })
})

describe('统计 API 参数构造', () => {
  it('月度：未指定项目时不发送 project', async () => {
    await fetchMonthlyStats({ from: '2026-01', to: '2026-12' })
    expect(requestMock).toHaveBeenCalledWith({
      url: '/stats/monthly',
      method: 'GET',
      params: { from: '2026-01', to: '2026-12' },
    })
  })

  it('月度 / 周期：指定项目时发送 project', async () => {
    await fetchMonthlyStats({ projectKey: 'PAY', from: '2026-01', to: '2026-12' })
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/stats/monthly',
      method: 'GET',
      params: { project: 'PAY', from: '2026-01', to: '2026-12' },
    })

    await fetchCycleStats({ projectKey: 'PAY', from: '2026-01', to: '2026-12' })
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/stats/cycle',
      method: 'GET',
      params: { project: 'PAY', from: '2026-01', to: '2026-12' },
    })
  })

  it('年度：发送 year，null 项目省略 project', async () => {
    await fetchAnnualStats({ projectKey: null, year: 2026 })
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/stats/annual',
      method: 'GET',
      params: { year: 2026 },
    })

    await fetchAnnualStats({ projectKey: 'PAY', year: 2025 })
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/stats/annual',
      method: 'GET',
      params: { project: 'PAY', year: 2025 },
    })
  })

  it('逾期：未指定项目时 params 为空对象', async () => {
    await fetchOverdueStats({ projectKey: null })
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/stats/overdue',
      method: 'GET',
      params: {},
    })

    await fetchOverdueStats({ projectKey: 'PAY' })
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/stats/overdue',
      method: 'GET',
      params: { project: 'PAY' },
    })
  })

  it('工时统计：发送 year，null 项目省略 project', async () => {
    await fetchWorklogStats({ projectKey: null, year: 2026 })
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/stats/worklogs',
      method: 'GET',
      params: { year: 2026 },
    })

    await fetchWorklogStats({ projectKey: 'PAY', year: 2025 })
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/stats/worklogs',
      method: 'GET',
      params: { project: 'PAY', year: 2025 },
    })
  })

  it('重建：默认全部项目，指定项目时只传 projectKey，并放宽超时 / 静默错误', async () => {
    await rebuildStats()
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/admin/stats/rebuild',
      method: 'POST',
      data: {},
      timeout: 600_000,
      silentError: true,
    })

    await rebuildStats({ projectKey: 'PAY' })
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/admin/stats/rebuild',
      method: 'POST',
      data: { projectKey: 'PAY' },
      timeout: 600_000,
      silentError: true,
    })
  })

  it('解包 ApiResponse 的 data 层', async () => {
    requestMock.mockResolvedValueOnce({ data: { calcVersion: 7, months: [] } })
    await expect(
      fetchMonthlyStats({ from: '2026-01', to: '2026-12' }),
    ).resolves.toEqual({ calcVersion: 7, months: [] })
  })
})

describe('统计 queryKey', () => {
  it('null 项目归一化为 ALL，参数无 undefined', () => {
    expect(qk.statsMonthly(null, '2026-01', '2026-12')).toEqual([
      'stats',
      'monthly',
      'ALL',
      { from: '2026-01', to: '2026-12' },
    ])
    expect(qk.statsMonthly('PAY', '2026-01', '2026-12')).toEqual([
      'stats',
      'monthly',
      'PAY',
      { from: '2026-01', to: '2026-12' },
    ])
    expect(qk.statsMonthly('   ', '2026-01', '2026-12')[2]).toBe('ALL')
  })

  it('年度 / 周期 / 逾期 key 结构稳定', () => {
    expect(qk.statsAnnual('PAY', 2026)).toEqual([
      'stats',
      'annual',
      'PAY',
      { year: 2026 },
    ])
    expect(qk.statsAnnual(null, 2026)[2]).toBe('ALL')
    expect(qk.statsCycle('PAY', '2026-01', '2026-12')).toEqual([
      'stats',
      'cycle',
      'PAY',
      { from: '2026-01', to: '2026-12' },
    ])
    expect(qk.statsOverdue(null)).toEqual(['stats', 'overdue', 'ALL'])
    expect(qk.statsWorklogs('PAY', 2026)).toEqual([
      'stats',
      'worklogs',
      'PAY',
      { year: 2026 },
    ])
    expect(qk.statsWorklogs(null, 2026)[2]).toBe('ALL')
    expect(qk.statsRoot).toEqual(['stats'])
  })

  it('queryKey 序列化后不含 undefined', () => {
    const keys = [
      qk.statsMonthly(null, '2026-01', '2026-12'),
      qk.statsAnnual(null, 2026),
      qk.statsCycle(null, '2026-01', '2026-12'),
      qk.statsOverdue(null),
      qk.statsWorklogs(null, 2026),
    ]
    for (const key of keys) {
      expect(JSON.stringify(key)).not.toContain('undefined')
    }
  })
})