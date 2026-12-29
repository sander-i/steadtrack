// SPDX-License-Identifier: MIT
import { describe, expect, it } from 'vitest'
import { ApiError } from '@/api/types'
import { makeExecutorNode, makeGlobalConfig, makeJob, makeJobEvent } from './aiTestFixtures'
import {
  buildAttentionJobs,
  buildProjectShare,
  buildRealtimeFeed,
  buildStageAvgDurations,
  buildSuccessRateMetrics,
  buildThroughputBuckets,
  buildTodayProgress,
  extractErrorMeta,
  filterJobsByRange,
  jobPipelineProgress,
  nodeSlotCapacity,
  projectColorFor,
  sortJobsByUrgency,
} from './aiDashboardMetrics'

describe('aiDashboardMetrics', () => {
  const fixedNow = new Date('2026-12-23T06:00:00Z').getTime() // 上海时间 2026-12-23 14:00

  it('按时间范围过滤并构建吞吐趋势桶与过滤空时段的成功率折线', () => {
    const jobs = [
      makeJob({ id: '1', status: 'SUCCEEDED', createdAt: '2026-12-23T02:30:00Z' }), // 10:30
      makeJob({ id: '2', status: 'SUCCEEDED', createdAt: '2026-12-23T04:10:00Z' }), // 12:10
      makeJob({ id: '3', status: 'FAILED', createdAt: '2026-12-23T04:40:00Z' }), // 12:40
      makeJob({ id: '4', status: 'RUNNING', createdAt: '2026-12-23T05:10:00Z' }), // 13:10（非终态）
      makeJob({ id: '5', status: 'SUCCEEDED', createdAt: '2026-12-20T05:00:00Z' }), // 3 天前
    ]

    expect(filterJobsByRange(jobs, 'today', fixedNow)).toHaveLength(4)
    expect(filterJobsByRange(jobs, 'd7', fixedNow)).toHaveLength(5)

    const todayBuckets = buildThroughputBuckets(jobs, 'today', fixedNow)
    expect(todayBuckets).toHaveLength(12)
    expect(todayBuckets[5]?.done).toBe(1) // 10:00-12:00
    expect(todayBuckets[6]?.done).toBe(1) // 12:00-14:00
    expect(todayBuckets[6]?.failed).toBe(1)

    const rate = buildSuccessRateMetrics(todayBuckets)
    expect(rate.done).toBe(2)
    expect(rate.failed).toBe(1)
    expect(rate.sampleCount).toBe(3)
    expect(rate.rate).toBe(66.7)
    // 空时段已被过滤，仅保留 2 个有终态样本的时段：100% 与 50%
    expect(rate.sparkValues).toEqual([100, 50])
  })

  it('无终态样本时成功率为 null 且不输出折线点', () => {
    const buckets = buildThroughputBuckets(
      [makeJob({ id: '1', status: 'RUNNING', createdAt: '2026-12-23T03:00:00Z' })],
      'today',
      fixedNow,
    )
    const rate = buildSuccessRateMetrics(buckets)
    expect(rate.rate).toBeNull()
    expect(rate.sparkValues).toEqual([])
  })

  it('项目占比 Top 3 + 其他 汇总与稳定颜色映射', () => {
    const jobs = [
      makeJob({ id: '1', projectKey: 'STEADTRACK' }),
      makeJob({ id: '2', projectKey: 'STEADTRACK' }),
      makeJob({ id: '3', projectKey: 'STEADTRACK' }),
      makeJob({ id: '4', projectKey: 'GUARD' }),
      makeJob({ id: '5', projectKey: 'GUARD' }),
      makeJob({ id: '6', projectKey: 'SSO' }),
      makeJob({ id: '7', projectKey: 'IAM' }),
    ]
    const share = buildProjectShare(jobs)
    expect(share.map((s) => s.key)).toEqual(['STEADTRACK', 'GUARD', 'SSO', 'OTHER'])
    expect(share[0]?.count).toBe(3)
    expect(share[3]?.count).toBe(1)
    expect(projectColorFor('STEADTRACK')).toBe(projectColorFor('steadtrack'))
  })

  it('各阶段平均耗时计算并标出瓶颈阶段', () => {
    const jobs = [
      makeJob({ id: '1', stage: 'CODING', elapsedSeconds: '120' }),
      makeJob({ id: '2', stage: 'CODING', elapsedSeconds: '240' }),
      makeJob({ id: '3', stage: 'TESTING', elapsedSeconds: '600' }),
      makeJob({ id: '4', stage: 'RELEASE', elapsedSeconds: '60' }),
    ]
    const stages = buildStageAvgDurations(jobs, fixedNow)
    const coding = stages.find((s) => s.stage === 'CODING')
    const testing = stages.find((s) => s.stage === 'TESTING')
    expect(coding?.avgMinutes).toBe(3)
    expect(testing?.avgMinutes).toBe(10)
    expect(testing?.isBottleneck).toBe(true)
    expect(coding?.isBottleneck).toBe(false)
  })

  it('按紧急度排序与需要你处理队列（失败优先、待确认合并次之）', () => {
    const jobs = [
      makeJob({ id: '1', status: 'SUCCEEDED' }),
      makeJob({ id: '2', status: 'WAITING_APPROVAL' }),
      makeJob({ id: '3', status: 'RUNNING' }),
      makeJob({ id: '4', status: 'FAILED' }),
      makeJob({ id: '5', status: 'WAITING_HUMAN' }),
    ]
    expect(sortJobsByUrgency(jobs).map((j) => j.id)).toEqual(['4', '5', '2', '3', '1'])
    expect(buildAttentionJobs(jobs).map((j) => j.id)).toEqual(['4', '5', '2'])
  })

  it('今日处理进度统计与 5 段流水线进度条', () => {
    const jobs = [
      makeJob({ id: '1', status: 'SUCCEEDED', createdAt: '2026-12-23T01:00:00Z' }),
      makeJob({ id: '2', status: 'WAITING_HUMAN', createdAt: '2026-12-23T02:00:00Z' }),
      makeJob({ id: '3', status: 'RUNNING', retryCount: 1, createdAt: '2026-12-23T03:00:00Z' }),
      makeJob({ id: '4', status: 'FAILED', createdAt: '2026-12-23T04:00:00Z' }),
    ]
    const progress = buildTodayProgress(jobs, fixedNow)
    expect(progress).toMatchObject({
      merged: 1,
      takenOver: 1,
      retried: 1,
      pending: 1,
      handled: 3,
      total: 4,
      percent: 75,
    })

    expect(jobPipelineProgress({ stage: 'CODING', status: 'RUNNING' }).segments).toEqual([
      'done',
      'current',
      'idle',
      'idle',
      'idle',
    ])
    expect(jobPipelineProgress({ stage: 'TESTING', status: 'FAILED' }).segments).toEqual([
      'done',
      'done',
      'error',
      'idle',
      'idle',
    ])
    expect(jobPipelineProgress({ stage: 'RELEASE', status: 'SUCCEEDED' }).segments).toEqual([
      'done',
      'done',
      'done',
      'done',
      'done',
    ])
  })

  it('执行器槽位推导、实时事件流与错误元信息提取', () => {
    const cfg = makeGlobalConfig({ maxConcurrency: 3 })
    expect(nodeSlotCapacity(makeExecutorNode({ capabilities: { maxConcurrency: 5 }, activeJobs: 2 }), cfg)).toBe(5)
    expect(nodeSlotCapacity(makeExecutorNode({ capabilities: {}, activeJobs: 1 }), cfg)).toBe(3)

    const feed = buildRealtimeFeed([
      makeJob({
        id: '1',
        itemKey: 'STEADTRACK-59',
        status: 'RUNNING',
        leaseOwner: 'exec-01',
        eventSummary: '正在编码',
        events: [makeJobEvent({ createdAt: '2026-12-23T05:30:00Z' })],
      }),
    ])
    expect(feed).toHaveLength(1)
    expect(feed[0]?.text).toContain('STEADTRACK-59')
    expect(feed[0]?.executor).toBe('exec-01')

    const meta = extractErrorMeta(new ApiError({ code: 5001, message: '服务异常', traceId: 'req-123' }))
    expect(meta).toEqual({ message: '服务异常', code: 5001, traceId: 'req-123' })
  })
})
