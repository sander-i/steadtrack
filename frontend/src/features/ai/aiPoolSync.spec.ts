// SPDX-License-Identifier: MIT
import { describe, expect, it } from 'vitest'
import {
  AI_POOL_ACTIVE_POLL_DEFAULT_MS,
  AI_POOL_ACTIVE_POLL_MAX_MS,
  AI_POOL_ACTIVE_POLL_MIN_MS,
  AI_POOL_IDLE_POLL_INTERVAL_MS,
  formatAiSyncTime,
  hasLivePoolJobs,
  isLivePoolJobStatus,
  resolveAiPoolPollIntervalMs,
  resolveHeartbeatProbeIntervalMs,
} from './aiPoolSync'

describe('isLivePoolJobStatus', () => {
  it('仅 PRECHECKING / QUEUED / RUNNING 视为实时活动任务', () => {
    expect(isLivePoolJobStatus('PRECHECKING')).toBe(true)
    expect(isLivePoolJobStatus('QUEUED')).toBe(true)
    expect(isLivePoolJobStatus('RUNNING')).toBe(true)

    expect(isLivePoolJobStatus('WAITING_APPROVAL')).toBe(false)
    expect(isLivePoolJobStatus('WAITING_HUMAN')).toBe(false)
    expect(isLivePoolJobStatus('SUCCEEDED')).toBe(false)
    expect(isLivePoolJobStatus('FAILED')).toBe(false)
    expect(isLivePoolJobStatus('CANCELED')).toBe(false)
    expect(isLivePoolJobStatus('')).toBe(false)
    expect(isLivePoolJobStatus(null)).toBe(false)
    expect(isLivePoolJobStatus(undefined)).toBe(false)
  })
})

describe('hasLivePoolJobs', () => {
  it('列表或展开详情包含活动任务时返回 true', () => {
    expect(hasLivePoolJobs({ jobs: [{ status: 'QUEUED' }] })).toBe(true)
    expect(hasLivePoolJobs({ jobs: [{ status: 'PRECHECKING' }] })).toBe(true)
    expect(hasLivePoolJobs({ jobs: [{ status: 'RUNNING' }] })).toBe(true)
    expect(
      hasLivePoolJobs({
        jobs: [{ status: 'SUCCEEDED' }],
        detailJob: { status: 'RUNNING' },
      }),
    ).toBe(true)
  })

  it('根据汇总计数与当前视图覆盖度判定是否存在后台活动任务', () => {
    // summary.pending > 0 必然存在 QUEUED 或 PRECHECKING
    expect(
      hasLivePoolJobs({
        jobs: [{ status: 'SUCCEEDED' }],
        summary: { pending: 1, processing: 0, completed: 1, exception: 0, total: 2, active: 1, waitingApproval: 0 },
        total: 1,
        view: 'COMPLETED',
      }),
    ).toBe(true)

    // 非 ALL 视图看不到 processing 任务，保守视为存在活动任务
    expect(
      hasLivePoolJobs({
        jobs: [{ status: 'SUCCEEDED' }],
        summary: { pending: 0, processing: 2, completed: 1, exception: 0, total: 3, active: 2, waitingApproval: 0 },
        total: 1,
        view: 'COMPLETED',
      }),
    ).toBe(true)

    // ALL 视图未看全所有分页且 processing > 0，保守视为存在活动任务
    expect(
      hasLivePoolJobs({
        jobs: [{ status: 'SUCCEEDED' }],
        summary: { pending: 0, processing: 1, completed: 20, exception: 0, total: 21, active: 1, waitingApproval: 0 },
        total: 21,
        view: 'ALL',
      }),
    ).toBe(true)

    // ALL 视图无状态筛选且已覆盖全部任务，仅存在 WAITING_APPROVAL / WAITING_HUMAN 时返回 false
    expect(
      hasLivePoolJobs({
        jobs: [{ status: 'WAITING_APPROVAL' }, { status: 'WAITING_HUMAN' }],
        summary: { pending: 0, processing: 2, completed: 0, exception: 0, total: 2, active: 2, waitingApproval: 2 },
        total: 2,
        view: 'ALL',
        hasStatusFilter: false,
      }),
    ).toBe(false)

    // 指定了状态筛选时未覆盖全部范围，processing > 0 返回 true
    expect(
      hasLivePoolJobs({
        jobs: [{ status: 'SUCCEEDED' }],
        summary: { pending: 0, processing: 1, completed: 1, exception: 0, total: 2, active: 1, waitingApproval: 0 },
        total: 1,
        view: 'ALL',
        hasStatusFilter: true,
      }),
    ).toBe(true)

    // 无活动任务且 pending/processing 均为 0 返回 false
    expect(
      hasLivePoolJobs({
        jobs: [{ status: 'SUCCEEDED' }, { status: 'FAILED' }],
        summary: { pending: 0, processing: 0, completed: 1, exception: 1, total: 2, active: 0, waitingApproval: 0 },
        total: 2,
        view: 'ALL',
      }),
    ).toBe(false)
  })
})

describe('resolveHeartbeatProbeIntervalMs & resolveAiPoolPollIntervalMs', () => {
  it('按心跳间隔半周期计算活动探活间隔并夹紧在 5–10 秒区间', () => {
    expect(resolveHeartbeatProbeIntervalMs(null)).toBe(AI_POOL_ACTIVE_POLL_DEFAULT_MS)
    expect(resolveHeartbeatProbeIntervalMs(undefined)).toBe(AI_POOL_ACTIVE_POLL_DEFAULT_MS)
    expect(resolveHeartbeatProbeIntervalMs(0)).toBe(AI_POOL_ACTIVE_POLL_DEFAULT_MS)
    expect(resolveHeartbeatProbeIntervalMs(-10)).toBe(AI_POOL_ACTIVE_POLL_DEFAULT_MS)
    expect(resolveHeartbeatProbeIntervalMs(Number.NaN)).toBe(AI_POOL_ACTIVE_POLL_DEFAULT_MS)

    expect(resolveHeartbeatProbeIntervalMs(4)).toBe(AI_POOL_ACTIVE_POLL_MIN_MS)
    expect(resolveHeartbeatProbeIntervalMs(10)).toBe(5_000)
    expect(resolveHeartbeatProbeIntervalMs(15)).toBe(7_000)
    expect(resolveHeartbeatProbeIntervalMs(18)).toBe(9_000)
    expect(resolveHeartbeatProbeIntervalMs(20)).toBe(AI_POOL_ACTIVE_POLL_MAX_MS)
    expect(resolveHeartbeatProbeIntervalMs(60)).toBe(AI_POOL_ACTIVE_POLL_MAX_MS)
  })

  it('在关闭、非任务池页签、不可见、禁用或交互暂缓时返回 null', () => {
    const base = {
      autoRefreshEnabled: true,
      isPoolTabActive: true,
      isPageVisible: true,
      featureDisabled: false,
      interactionPaused: false,
      hasLiveJobs: true,
      heartbeatIntervalSeconds: 15,
    }
    expect(resolveAiPoolPollIntervalMs(base)).toBe(7_000)
    expect(resolveAiPoolPollIntervalMs({ ...base, hasLiveJobs: false })).toBe(
      AI_POOL_IDLE_POLL_INTERVAL_MS,
    )
    expect(resolveAiPoolPollIntervalMs({ ...base, autoRefreshEnabled: false })).toBeNull()
    expect(resolveAiPoolPollIntervalMs({ ...base, isPoolTabActive: false })).toBeNull()
    expect(resolveAiPoolPollIntervalMs({ ...base, isPageVisible: false })).toBeNull()
    expect(resolveAiPoolPollIntervalMs({ ...base, featureDisabled: true })).toBeNull()
    expect(resolveAiPoolPollIntervalMs({ ...base, interactionPaused: true })).toBeNull()
  })
})

describe('formatAiSyncTime', () => {
  it('按 Asia/Shanghai 格式化为 HH:mm:ss，非法值返回空串', () => {
    expect(formatAiSyncTime(Date.parse('2026-12-22T10:15:09Z'))).toBe('18:15:09')
    // 午夜 0 点应格式化为 00:05:09（避免出现 24:05:09）
    expect(formatAiSyncTime(Date.parse('2026-12-22T16:05:09Z'))).toBe('00:05:09')
    expect(formatAiSyncTime(0)).toBe('')
    expect(formatAiSyncTime(-1)).toBe('')
    expect(formatAiSyncTime(Number.NaN)).toBe('')
    expect(formatAiSyncTime(null)).toBe('')
    expect(formatAiSyncTime(undefined)).toBe('')
  })
})
