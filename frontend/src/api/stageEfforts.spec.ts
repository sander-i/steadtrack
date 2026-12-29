// SPDX-License-Identifier: MIT
import { beforeEach, describe, expect, it, vi } from 'vitest'
import type { QueryClient } from '@tanstack/vue-query'

const { requestMock } = vi.hoisted(() => ({ requestMock: vi.fn() }))

vi.mock('@/api/client', () => ({
  request: requestMock,
}))

import {
  assignStageMembers,
  fetchStageEfforts,
  rejectStageAiWrite,
  removeStageHuman,
  updateStageHuman,
} from './stageEfforts'
import { stageEffortKeys } from './queryKeys'
import { invalidateStageEfforts } from './invalidation'

const SILENT_CODES = [3003, 4002, 8001, 8002, 8003, 8004, 8005, 8006, 8007, 8008, 8009]

describe('阶段工时 API 契约（STEADTRACK-32）', () => {
  beforeEach(() => {
    requestMock.mockReset()
    requestMock.mockResolvedValue({ data: {} })
  })

  it('查询：GET /work-items/{itemKey}/stage-efforts 返回 itemKey/stages/totals', async () => {
    const payload = { itemKey: 'PAY-12', stages: [], totals: {} }
    requestMock.mockResolvedValue({ data: payload })

    await expect(fetchStageEfforts('PAY-12')).resolves.toBe(payload)
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/work-items/PAY-12/stage-efforts',
      method: 'GET',
    })
  })

  it('批量指派：POST assignments，携带 userIds 并静默业务码', async () => {
    const records = [{ id: '1', userId: 'u1', assigneeType: 'HUMAN' }]
    requestMock.mockResolvedValue({ data: records })

    await expect(assignStageMembers('PAY-12', 'DEVELOPMENT', ['u1', 'u2'])).resolves.toBe(
      records,
    )
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/work-items/PAY-12/stage-efforts/DEVELOPMENT/assignments',
      method: 'POST',
      data: { userIds: ['u1', 'u2'] },
      silentBusinessCodes: SILENT_CODES,
    })
  })

  it('更新人工工时：PUT /human/{userId}，If-Match 带引号版本号，静默业务码', async () => {
    const record = { id: '1', version: '4' }
    const payload = {
      baseEstimatedHours: 10,
      bufferHours: 3,
      actualHours: null,
      note: null,
    }
    requestMock.mockResolvedValue({ data: record })

    await expect(updateStageHuman('PAY-12', 'SELF_TEST', 'u1', payload, '3')).resolves.toBe(
      record,
    )
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/work-items/PAY-12/stage-efforts/SELF_TEST/human/u1',
      method: 'PUT',
      headers: { 'If-Match': '"3"' },
      data: payload,
      silentBusinessCodes: SILENT_CODES,
    })
  })

  it('移除人工成员：DELETE /human/{userId}，204 返回 undefined', async () => {
    requestMock.mockResolvedValue({ data: undefined })

    await expect(removeStageHuman('PAY-12', 'QUALITY_CHECK', 'u1')).resolves.toBeUndefined()
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/work-items/PAY-12/stage-efforts/QUALITY_CHECK/human/u1',
      method: 'DELETE',
      silentBusinessCodes: SILENT_CODES,
    })
  })

  it('AI 写入入口：PUT /ai（仅用于承接 8005 契约）', async () => {
    requestMock.mockResolvedValue({ data: undefined })

    await expect(rejectStageAiWrite('PAY-12', 'DEVELOPMENT')).resolves.toBeUndefined()
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/work-items/PAY-12/stage-efforts/DEVELOPMENT/ai',
      method: 'PUT',
    })
  })

  it('itemKey / userId 做 URL 编码', async () => {
    await fetchStageEfforts('A B/1')
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/work-items/A%20B%2F1/stage-efforts',
      method: 'GET',
    })

    await updateStageHuman(
      'A B/1',
      'DEVELOPMENT',
      'u/1 2',
      { baseEstimatedHours: null, bufferHours: null, actualHours: null, note: null },
      '1',
    )
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/work-items/A%20B%2F1/stage-efforts/DEVELOPMENT/human/u%2F1%202',
      method: 'PUT',
      headers: { 'If-Match': '"1"' },
      data: { baseEstimatedHours: null, bufferHours: null, actualHours: null, note: null },
      silentBusinessCodes: SILENT_CODES,
    })
  })
})

describe('阶段工时 queryKey 与失效策略', () => {
  it('queryKey 位于工作项前缀下，空值归一化为 ALL', () => {
    expect(stageEffortKeys.all('PAY-12')).toEqual(['work-items', 'PAY-12', 'stage-efforts'])
    expect(stageEffortKeys.list('PAY-12')).toEqual([
      'work-items',
      'PAY-12',
      'stage-efforts',
      'list',
    ])
    expect(stageEffortKeys.list('')).toEqual(['work-items', 'ALL', 'stage-efforts', 'list'])
  })

  it('写操作失效阶段工时、详情事件、列表与看板', () => {
    const invalidateQueries = vi.fn()
    const qc = { invalidateQueries } as unknown as QueryClient

    invalidateStageEfforts(qc, 'PAY-12', 'PAY')

    const keys = invalidateQueries.mock.calls.map(([arg]) => arg.queryKey)
    expect(keys).toContainEqual(['work-items', 'PAY-12', 'stage-efforts'])
    expect(keys).toContainEqual(['work-items', 'PAY-12'])
    expect(keys).toContainEqual(['work-items', 'PAY-12', 'events'])
    expect(keys).toContainEqual(['projects', 'PAY', 'items'])
    expect(keys).toContainEqual(['projects', 'PAY', 'board'])
  })

  it('未传 projectKey 时不失效项目列表', () => {
    const invalidateQueries = vi.fn()
    const qc = { invalidateQueries } as unknown as QueryClient

    invalidateStageEfforts(qc, 'PAY-12')

    const keys = invalidateQueries.mock.calls.map(([arg]) => arg.queryKey)
    expect(keys).toContainEqual(['work-items', 'PAY-12', 'stage-efforts'])
    expect(keys.some((key) => key[0] === 'projects')).toBe(false)
  })
})
