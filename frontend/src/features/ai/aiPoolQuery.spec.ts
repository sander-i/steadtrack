// SPDX-License-Identifier: MIT
import { describe, expect, it } from 'vitest'
import {
  aiPoolKeyPart,
  aiPoolListParams,
  aiPoolSummaryParams,
  aiPoolViewCount,
  DEFAULT_AI_POOL_PAGE_SIZE,
  DEFAULT_AI_POOL_QUERY,
  derivePoolPill,
  normalizeAiJobSummary,
  parseAiPoolQuery,
  poolFilterPatchForPill,
  serializeAiPoolQuery,
} from './aiPoolQuery'

describe('parseAiPoolQuery', () => {
  it('空 query 返回默认值（当前活跃 ACTIVE）', () => {
    expect(parseAiPoolQuery({})).toEqual(DEFAULT_AI_POOL_QUERY)
    expect(DEFAULT_AI_POOL_QUERY.size).toBe(DEFAULT_AI_POOL_PAGE_SIZE)
    expect(DEFAULT_AI_POOL_QUERY.view).toBe('ACTIVE')
  })

  it('仅传 status 未传 view 时回退 view=ALL，避免与 ACTIVE 交集冲突', () => {
    expect(parseAiPoolQuery({ status: 'SUCCEEDED' })).toMatchObject({
      view: 'ALL',
      status: 'SUCCEEDED',
    })
    expect(parseAiPoolQuery({ status: 'WAITING_APPROVAL' })).toMatchObject({
      view: 'ALL',
      status: 'WAITING_APPROVAL',
    })
  })

  it('解析合法条件并规范化大小写 / 去空白', () => {
    const state = parseAiPoolQuery({
      view: 'processing',
      projectKey: ' pay ',
      itemType: 'bug',
      stage: 'testing',
      status: 'waiting_approval',
      q: '  支付  ',
      page: '3',
      size: '50',
    })
    expect(state).toEqual({
      view: 'PROCESSING',
      projectKey: 'PAY',
      itemType: 'BUG',
      stage: 'TESTING',
      status: 'WAITING_APPROVAL',
      q: '支付',
      page: 3,
      size: 50,
    })
  })

  it('非法 view / 类型 / 阶段 / 状态 / 页码 / 页大小回退默认', () => {
    const state = parseAiPoolQuery({
      view: 'UNKNOWN',
      projectKey: ['pay', 'other'],
      itemType: 'TASK2',
      stage: 'DEPLOY',
      status: 'DONE',
      page: '0',
      size: '15',
    })
    expect(state).toEqual({
      ...DEFAULT_AI_POOL_QUERY,
      projectKey: 'PAY',
    })

    expect(parseAiPoolQuery({ page: '-2', size: 'abc' })).toEqual(DEFAULT_AI_POOL_QUERY)
    expect(parseAiPoolQuery({ page: '2.5', size: '10' }).page).toBe(1)
    expect(parseAiPoolQuery({ size: '10' }).size).toBe(10)
    expect(parseAiPoolQuery({ size: '100' }).size).toBe(100)
    expect(parseAiPoolQuery({ view: ['pending', 'ALL'] }).view).toBe('PENDING')
  })
})

describe('serializeAiPoolQuery', () => {
  it('默认值不写入 URL，非默认值保留', () => {
    expect(serializeAiPoolQuery(DEFAULT_AI_POOL_QUERY)).toEqual({})
    expect(
      serializeAiPoolQuery({
        view: 'EXCEPTION',
        projectKey: ' PAY ',
        itemType: 'BUG',
        stage: 'RELEASE',
        status: 'FAILED',
        q: ' 崩溃 ',
        page: 2,
        size: 50,
      }),
    ).toEqual({
      view: 'EXCEPTION',
      projectKey: 'PAY',
      itemType: 'BUG',
      stage: 'RELEASE',
      status: 'FAILED',
      q: '崩溃',
      page: '2',
      size: '50',
    })
  })

  it('序列化后可无损解析', () => {
    const state = {
      view: 'COMPLETED' as const,
      projectKey: 'NAV',
      itemType: 'REQUIREMENT',
      stage: 'CODING' as const,
      status: 'SUCCEEDED' as const,
      q: '登录',
      page: 4,
      size: 100,
    }
    expect(parseAiPoolQuery(serializeAiPoolQuery(state))).toEqual(state)

    const approvalState = { ...DEFAULT_AI_POOL_QUERY, view: 'ALL' as const, status: 'WAITING_APPROVAL' as const }
    expect(serializeAiPoolQuery(approvalState)).toEqual({ status: 'WAITING_APPROVAL' })
    expect(parseAiPoolQuery(serializeAiPoolQuery(approvalState))).toEqual(approvalState)

    const explicitAll = { ...DEFAULT_AI_POOL_QUERY, view: 'ALL' as const, status: '' as const }
    expect(serializeAiPoolQuery(explicitAll)).toEqual({ view: 'ALL' })
    expect(parseAiPoolQuery(serializeAiPoolQuery(explicitAll))).toEqual(explicitAll)
  })
})

describe('胶囊标签与筛选口径映射', () => {
  it('6 个胶囊均映射到与后端统计严格一致的视图或状态条件', () => {
    expect(poolFilterPatchForPill('active')).toEqual({ view: 'ACTIVE', status: '' })
    expect(poolFilterPatchForPill('approve')).toEqual({ view: 'ALL', status: 'WAITING_APPROVAL' })
    expect(poolFilterPatchForPill('failed')).toEqual({ view: 'EXCEPTION', status: '' })
    expect(poolFilterPatchForPill('running')).toEqual({ view: 'PROCESSING', status: '' })
    expect(poolFilterPatchForPill('queued')).toEqual({ view: 'PENDING', status: '' })
    expect(poolFilterPatchForPill('done')).toEqual({ view: 'COMPLETED', status: '' })
  })

  it('derivePoolPill 覆盖全部 8 种状态与各视图', () => {
    expect(derivePoolPill({ view: 'ACTIVE', status: '' })).toBe('active')
    expect(derivePoolPill({ view: 'ALL', status: 'WAITING_APPROVAL' })).toBe('approve')
    expect(derivePoolPill({ view: 'EXCEPTION', status: '' })).toBe('failed')
    expect(derivePoolPill({ view: 'ALL', status: 'FAILED' })).toBe('failed')
    expect(derivePoolPill({ view: 'ALL', status: 'CANCELED' })).toBe('done')
    expect(derivePoolPill({ view: 'PROCESSING', status: '' })).toBe('running')
    expect(derivePoolPill({ view: 'ALL', status: 'RUNNING' })).toBe('running')
    expect(derivePoolPill({ view: 'ALL', status: 'WAITING_HUMAN' })).toBe('running')
    expect(derivePoolPill({ view: 'PENDING', status: '' })).toBe('queued')
    expect(derivePoolPill({ view: 'ALL', status: 'QUEUED' })).toBe('queued')
    expect(derivePoolPill({ view: 'ALL', status: 'PRECHECKING' })).toBe('queued')
    expect(derivePoolPill({ view: 'COMPLETED', status: '' })).toBe('done')
    expect(derivePoolPill({ view: 'ALL', status: 'SUCCEEDED' })).toBe('done')
  })
})

describe('查询参数与汇总整形', () => {
  const state = parseAiPoolQuery({
    view: 'PENDING',
    projectKey: 'PAY',
    itemType: 'BUG',
    stage: 'CODING',
    status: 'QUEUED',
    q: ' 支付 ',
    page: '2',
    size: '50',
  })

  it('列表参数包含视图 / 状态 / 分页；汇总参数仅含筛选范围', () => {
    expect(aiPoolListParams(state)).toEqual({
      view: 'PENDING',
      projectKey: 'PAY',
      itemType: 'BUG',
      stage: 'CODING',
      status: 'QUEUED',
      q: '支付',
      page: 2,
      size: 50,
    })
    expect(aiPoolSummaryParams(state)).toEqual({
      projectKey: 'PAY',
      itemType: 'BUG',
      stage: 'CODING',
      q: '支付',
    })
    expect(aiPoolSummaryParams(parseAiPoolQuery({ view: 'PENDING' }))).toEqual({})
  })

  it('查询键忽略空值且顺序稳定', () => {
    expect(aiPoolKeyPart({ view: 'ALL', page: 1, q: undefined, projectKey: '' })).toBe(
      aiPoolKeyPart({ view: 'ALL', page: 1 }),
    )
    expect(aiPoolKeyPart({ view: 'ALL', page: 1 })).not.toBe(
      aiPoolKeyPart({ view: 'ALL', page: 2 }),
    )
  })

  it('Long 字符串计数归一化并计算各视图数量（含 active 与 waitingApproval）', () => {
    const summary = normalizeAiJobSummary({
      pending: '2',
      processing: 3,
      completed: '10',
      exception: null as unknown as number,
      total: '16',
      waitingApproval: '1',
    })
    expect(summary).toEqual({
      pending: 2,
      processing: 3,
      completed: 10,
      exception: 0,
      total: 16,
      active: 5,
      waitingApproval: 1,
    })
    expect(aiPoolViewCount(summary, 'ALL')).toBe(16)
    expect(aiPoolViewCount(summary, 'ACTIVE')).toBe(5)
    expect(aiPoolViewCount(summary, 'PENDING')).toBe(2)
    expect(aiPoolViewCount(summary, 'PROCESSING')).toBe(3)
    expect(aiPoolViewCount(summary, 'COMPLETED')).toBe(10)
    expect(aiPoolViewCount(summary, 'EXCEPTION')).toBe(0)

    const explicitActive = normalizeAiJobSummary({
      pending: 1,
      processing: 2,
      completed: 4,
      exception: 1,
      total: 8,
      active: '4',
      waitingApproval: '2',
    })
    expect(explicitActive.active).toBe(4)
    expect(explicitActive.waitingApproval).toBe(2)

    expect(normalizeAiJobSummary(undefined)).toEqual({
      pending: 0,
      processing: 0,
      completed: 0,
      exception: 0,
      total: 0,
      active: 0,
      waitingApproval: 0,
    })
    expect(
      normalizeAiJobSummary({
        pending: -1,
        processing: 'NaN',
        completed: 2.9,
        exception: 'bad',
        total: '4',
        waitingApproval: '-3',
      }),
    ).toEqual({
      pending: 0,
      processing: 0,
      completed: 2,
      exception: 0,
      total: 4,
      active: 0,
      waitingApproval: 0,
    })
  })
})
