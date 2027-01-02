// SPDX-License-Identifier: MIT
import { describe, expect, it } from 'vitest'
import { ApiError } from '@/api/types'
import {
  AI_NODE_KIND_META,
  aiJobLiveStatus,
  aiNodeKind,
  aiJobStatusText,
  aiJobStatusTone,
  buildStageProgress,
  buildTimelineGroups,
  configConflictMessage,
  configSourceText,
  defaultStartStage,
  eventLogTail,
  eventOffsetSeconds,
  eventTypeLabel,
  eventTypeTone,
  formatAiClockTime,
  formatAiDuration,
  formatAiDateTime,
  formatAiTokens,
  formatEventOffset,
  formatJobElapsed,
  isAiErrorCode,
  isHeartbeatEvent,
  jobLogTail,
  jobResultSummary,
  latestJobFromList,
  latestJobOf,
  newerJob,
  precheckFromTriggerError,
  precheckResultText,
  precheckResultTone,
  resolveAiErrorMessage,
  triggerDisabledReason,
  type TriggerBlockContext,
} from './aiFormat'
import {
  makeChecks,
  makeEffective,
  makeItemConfig,
  makeJob,
  makeJobEvent,
  makePrecheck,
} from './aiTestFixtures'

function apiError(code: number, message = '', details?: unknown): ApiError {
  return new ApiError({ code, message, details })
}

function blockContext(overrides: Partial<TriggerBlockContext> = {}): TriggerBlockContext {
  return {
    itemType: 'REQUIREMENT',
    projectArchived: false,
    terminal: false,
    config: {
      featureEnabled: true,
      effective: makeEffective(),
      activeJob: null,
      latestPrecheck: null,
    },
    ...overrides,
  }
}

describe('aiFormat 耗时与状态', () => {
  it('formatAiDuration 覆盖秒 / 分 / 时与无效值', () => {
    expect(formatAiDuration(null)).toBe('—')
    expect(formatAiDuration(undefined)).toBe('—')
    expect(formatAiDuration('abc')).toBe('—')
    expect(formatAiDuration(-5)).toBe('0 秒')
    expect(formatAiDuration(45)).toBe('45 秒')
    expect(formatAiDuration('60')).toBe('1 分钟')
    expect(formatAiDuration(125)).toBe('2 分 5 秒')
    expect(formatAiDuration(3600)).toBe('1 小时')
    expect(formatAiDuration(3780)).toBe('1 小时 3 分')
  })

  it('formatJobElapsed 优先后端 elapsedSeconds，否则按开始时间回退', () => {
    expect(formatJobElapsed(null)).toBe('—')
    expect(
      formatJobElapsed({ elapsedSeconds: '90', startedAt: null, finishedAt: null }),
    ).toBe('1 分 30 秒')
    expect(
      formatJobElapsed(
        {
          elapsedSeconds: null,
          startedAt: '2026-12-18T02:00:00Z',
          finishedAt: '2026-12-18T02:00:30Z',
        },
        0,
      ),
    ).toBe('30 秒')
    expect(
      formatJobElapsed(
        { elapsedSeconds: null, startedAt: '2026-12-18T02:00:00Z', finishedAt: null },
        new Date('2026-12-18T02:01:05Z').getTime(),
      ),
    ).toBe('1 分 5 秒')
    expect(formatJobElapsed({ elapsedSeconds: null, startedAt: null, finishedAt: null })).toBe('—')
    expect(
      formatJobElapsed({ elapsedSeconds: null, startedAt: 'bad', finishedAt: null }),
    ).toBe('—')
  })

  it('状态文案与 tone', () => {
    expect(aiJobStatusText('WAITING_APPROVAL')).toBe('等待发布确认')
    expect(aiJobStatusText('WHATEVER')).toBe('WHATEVER')
    expect(aiJobStatusText(null)).toBe('—')
    expect(aiJobStatusTone('SUCCEEDED')).toBe('success')
    expect(aiJobStatusTone('FAILED')).toBe('danger')
    expect(aiJobStatusTone('CANCELED')).toBe('info')
    expect(aiJobStatusTone('WAITING_APPROVAL')).toBe('warning')
    expect(aiJobStatusTone('WAITING_HUMAN')).toBe('warning')
    expect(aiJobStatusTone('RUNNING')).toBe('primary')
    expect(aiJobStatusTone('QUEUED')).toBe('info')
    expect(aiJobStatusTone('PRECHECKING')).toBe('info')
  })

  it('newerJob / latestJobFromList 按 createdAt 再按 id', () => {
    const older = makeJob({ id: '101', createdAt: '2026-12-18T01:00:00Z' })
    const newer = makeJob({ id: '102', createdAt: '2026-12-18T02:00:00Z' })
    expect(newerJob(null, older)?.id).toBe('101')
    expect(newerJob(older, null)?.id).toBe('101')
    expect(newerJob(null, null)).toBeNull()
    expect(newerJob(older, newer)?.id).toBe('102')
    expect(newerJob(newer, older)?.id).toBe('102')
    const sameTimeA = makeJob({ id: '101', createdAt: '2026-12-18T02:00:00Z' })
    const sameTimeB = makeJob({ id: '105', createdAt: '2026-12-18T02:00:00Z' })
    expect(newerJob(sameTimeA, sameTimeB)?.id).toBe('105')
    expect(latestJobFromList([older, newer, sameTimeB])?.id).toBe('105')
    expect(latestJobFromList([])).toBeNull()
  })

  it('latestJobOf 活动任务优先，其次列表、各阶段最新', () => {
    const active = makeJob({ id: '1', createdAt: '2026-12-18T01:00:00Z' })
    const listed = makeJob({ id: '2', createdAt: '2026-12-18T03:00:00Z' })
    const stage = makeJob({ id: '3', createdAt: '2026-12-18T02:00:00Z' })
    expect(
      latestJobOf(
        { activeJob: active, latestByStage: { CODING: stage } },
        [listed],
      )?.id,
    ).toBe('1')
    expect(latestJobOf({ activeJob: active, latestByStage: { CODING: stage } }, [])?.id).toBe('1')
    expect(latestJobOf({ activeJob: null, latestByStage: { CODING: stage } }, [listed])?.id).toBe('2')
    expect(latestJobOf({ activeJob: null, latestByStage: { CODING: stage } }, [])?.id).toBe('3')
    expect(latestJobOf(null, [listed])?.id).toBe('2')
    expect(latestJobOf({ activeJob: null, latestByStage: {} })).toBeNull()
  })

  it('buildStageProgress 四阶段顺序、未启用/未开始/执行中', () => {
    const running = makeJob({
      id: '11',
      stage: 'TESTING',
      stageLabel: 'AI 测试',
      status: 'RUNNING',
      startedAt: '2026-12-18T02:00:00Z',
      elapsedSeconds: '61',
      leaseOwner: 'runner-1',
      retryCount: 2,
    })
    const items = buildStageProgress(
      {
        effective: makeEffective({ stages: ['CODING', 'TESTING'] }),
        latestByStage: { TESTING: running },
      },
      [],
      0,
    )
    expect(items.map((item) => item.stage)).toEqual([
      'CODING',
      'TESTING',
      'ACCEPTANCE',
      'RELEASE',
    ])
    expect(items[0]).toMatchObject({ status: 'NOT_STARTED', statusLabel: '未开始', tone: 'info' })
    expect(items[1]).toMatchObject({
      status: 'RUNNING',
      statusLabel: '执行中',
      tone: 'primary',
      elapsedText: '1 分 1 秒',
      executor: 'runner-1',
      retryCount: 2,
    })
    expect(items[2]).toMatchObject({ status: 'DISABLED', statusLabel: '未启用' })
    expect(items[3]!.job).toBeNull()
  })

  it('buildStageProgress 列表任务补充 latestByStage 缺失的阶段', () => {
    const done = makeJob({
      stage: 'CODING',
      status: 'SUCCEEDED',
      startedAt: '2026-12-18T02:00:00Z',
      finishedAt: '2026-12-18T02:05:00Z',
      elapsedSeconds: '300',
    })
    const items = buildStageProgress(
      { effective: makeEffective(), latestByStage: {} },
      [done],
    )
    expect(items[0]!.status).toBe('SUCCEEDED')
    expect(items[0]!.elapsedText).toBe('5 分钟')
  })

  it('预检文案、来源、默认阶段', () => {
    expect(precheckResultText(null)).toBe('未预检')
    expect(precheckResultText(makePrecheck({ result: 'PASS', stale: false }))).toBe('通过')
    expect(precheckResultText(makePrecheck({ result: 'BLOCK', stale: true }))).toBe('阻断（已失效）')
    expect(precheckResultTone(null)).toBe('info')
    expect(precheckResultTone(makePrecheck({ result: 'PASS' }))).toBe('success')
    expect(precheckResultTone(makePrecheck({ result: 'BLOCK' }))).toBe('danger')
    expect(precheckResultTone(makePrecheck({ result: 'PASS', stale: true }))).toBe('info')
    expect(configSourceText(makeItemConfig({ effective: makeEffective({ source: 'ITEM_OVERRIDE' }) }))).toBe(
      '需求级覆盖',
    )
    expect(defaultStartStage(makeEffective({ stages: ['TESTING', 'RELEASE'] }))).toBe('TESTING')
    expect(defaultStartStage(makeEffective({ stages: [] }))).toBeNull()
  })
})

describe('triggerDisabledReason', () => {
  it('可触发时返回空串', () => {
    expect(triggerDisabledReason(blockContext())).toBe('')
    expect(triggerDisabledReason(blockContext(), 'RELEASE')).toBe('')
  })

  it('归档 / 功能关闭 / 类型不支持 / 终态', () => {
    expect(triggerDisabledReason(blockContext({ projectArchived: true }))).toBe(
      '项目已归档，无法触发 AI 自动化',
    )
    expect(
      triggerDisabledReason(
        blockContext({
          config: { featureEnabled: false, effective: makeEffective(), activeJob: null, latestPrecheck: null },
        }),
      ),
    ).toBe('AI 自动化功能未启用')
    expect(triggerDisabledReason(blockContext({ itemType: 'TASK' }))).toBe(
      '当前类型不支持 AI 自动化',
    )
    expect(triggerDisabledReason(blockContext({ terminal: true }))).toBe(
      '工作项已处于终态，无法触发 AI 自动化',
    )
  })

  it('总开关关闭细分项目级与需求级覆盖', () => {
    expect(
      triggerDisabledReason(
        blockContext({
          config: {
            featureEnabled: true,
            effective: makeEffective({ enabled: false, projectEnabled: false }),
            activeJob: null,
            latestPrecheck: null,
          },
        }),
      ),
    ).toBe('项目 AI 自动化总开关未开启')
    expect(
      triggerDisabledReason(
        blockContext({
          config: {
            featureEnabled: true,
            effective: makeEffective({
              enabled: false,
              projectEnabled: true,
              itemEnabledOverride: false,
            }),
            activeJob: null,
            latestPrecheck: null,
          },
        }),
      ),
    ).toBe('当前需求已通过需求级覆盖关闭 AI 自动化')
    expect(
      triggerDisabledReason(
        blockContext({
          config: {
            featureEnabled: true,
            effective: makeEffective({ enabled: false, projectEnabled: true }),
            activeJob: null,
            latestPrecheck: null,
          },
        }),
      ),
    ).toBe('AI 自动化未启用')
  })

  it('活动任务 / 阶段未启用 / 无阶段', () => {
    expect(
      triggerDisabledReason(
        blockContext({
          config: {
            featureEnabled: true,
            effective: makeEffective(),
            activeJob: makeJob(),
            latestPrecheck: null,
          },
        }),
      ),
    ).toBe('已有执行中的 AI 任务，请先等待完成或取消')
    expect(triggerDisabledReason(blockContext(), 'RELEASE')).toBe('')
    expect(
      triggerDisabledReason(
        blockContext({
          config: {
            featureEnabled: true,
            effective: makeEffective({ stages: ['CODING'] }),
            activeJob: null,
            latestPrecheck: null,
          },
        }),
        'TESTING',
      ),
    ).toBe('AI 测试阶段未启用')
    expect(
      triggerDisabledReason(
        blockContext({
          config: {
            featureEnabled: true,
            effective: makeEffective({ stages: [] }),
            activeJob: null,
            latestPrecheck: null,
          },
        }),
      ),
    ).toBe('未启用任何 AI 阶段')
  })

  it('最新预检为有效 BLOCK 时带出首条阻断原因；失效预检不阻断', () => {
    const blocked = makePrecheck({ result: 'BLOCK', checks: makeChecks(), stale: false })
    expect(
      triggerDisabledReason(
        blockContext({
          config: {
            featureEnabled: true,
            effective: makeEffective(),
            activeJob: null,
            latestPrecheck: blocked,
          },
        }),
      ),
    ).toBe('AI 预检未通过：命中高风险关键词：支付')
    expect(
      triggerDisabledReason(
        blockContext({
          config: {
            featureEnabled: true,
            effective: makeEffective(),
            activeJob: null,
            latestPrecheck: { ...blocked, stale: true },
          },
        }),
      ),
    ).toBe('')
    expect(
      triggerDisabledReason(
        blockContext({
          config: {
            featureEnabled: true,
            effective: makeEffective(),
            activeJob: null,
            latestPrecheck: { ...blocked, checks: [] },
          },
        }),
      ),
    ).toBe('AI 预检未通过，请先处理阻断原因')
  })
})

describe('错误与 7002 还原', () => {
  it('isAiErrorCode / resolveAiErrorMessage', () => {
    expect(isAiErrorCode(apiError(7001), 7001)).toBe(true)
    expect(isAiErrorCode(apiError(7001), 7002)).toBe(false)
    expect(isAiErrorCode(new Error('x'), 7001)).toBe(false)
    expect(resolveAiErrorMessage(apiError(7007, 'down'), 'fallback')).toBe(
      'AI 执行器暂不可用，请确认执行器在线后重试',
    )
    expect(resolveAiErrorMessage(new Error('boom'), 'fallback')).toBe('boom')
    expect(resolveAiErrorMessage(null, 'fallback')).toBe('fallback')
  })

  it('configConflictMessage 带版本信息', () => {
    expect(
      configConflictMessage(
        apiError(7010, 'conflict', { currentVersion: '9', expectedVersion: '8' }),
      ),
    ).toBe('AI 配置已被他人修改（当前版本 9，你基于版本 8 编辑），请刷新后重新编辑。')
    expect(configConflictMessage(apiError(7010, 'conflict'))).toBe(
      'AI 配置已被他人修改，请刷新后重新编辑。',
    )
    expect(configConflictMessage(new Error('other'))).toBe('other')
  })

  it('precheckFromTriggerError 从 7002 details 还原 checks', () => {
    const restored = precheckFromTriggerError(
      apiError(7002, 'blocked', {
        precheckId: 99,
        result: 'BLOCK',
        ruleVersion: 'v3',
        stage: 'CODING',
        changeCategory: 'ADD_FIELD',
        checks: [
          { ruleKey: 'a', status: 'BLOCK', message: '阻断 A', evidence: { x: 1 } },
          { ruleKey: 'b', status: 'PASS', message: '通过 B' },
        ],
      }),
    )
    expect(restored).toMatchObject({
      id: '99',
      result: 'BLOCK',
      ruleVersion: 'v3',
      stage: 'CODING',
      changeCategory: 'ADD_FIELD',
      stale: false,
    })
    expect(restored?.checks).toHaveLength(2)
    expect(restored?.checks[0]).toEqual({
      ruleKey: 'a',
      status: 'BLOCK',
      message: '阻断 A',
      evidence: { x: 1 },
    })
    expect(restored?.checks[1]?.evidence).toEqual({})

    expect(precheckFromTriggerError(apiError(7003, 'x', {}))).toBeNull()
    expect(precheckFromTriggerError(apiError(7002, 'x', null))).toBeNull()
    expect(precheckFromTriggerError(apiError(7002, 'x', { checks: [] }))).toBeNull()
    expect(precheckFromTriggerError(new Error('x'))).toBeNull()
  })

  it('日志摘要 / 结果摘要 / 日期格式化', () => {
    expect(eventLogTail(null)).toBe('')
    expect(eventLogTail({ data: { logTail: '  line  ' } } as never)).toBe('line')
    expect(eventLogTail({ data: { log_tail: 'tail' } } as never)).toBe('tail')
    expect(eventLogTail({ data: { output: 'out' } } as never)).toBe('out')
    expect(eventLogTail({ data: { other: 'x' } } as never)).toBe('')

    expect(jobLogTail(null)).toBe('')
    expect(jobLogTail(makeJob({ result: { logTail: ' log ' } }))).toBe('log')
    expect(jobLogTail(makeJob({ result: { logTail: 1 } }))).toBe('')

    expect(jobResultSummary(null)).toBe('')
    expect(jobResultSummary(makeJob({ result: { summary: ' done ' } }))).toBe('done')
    expect(jobResultSummary(makeJob({ result: { message: 'msg' } }))).toBe('msg')
    expect(jobResultSummary(makeJob({ result: { latestEvent: 'evt' } }))).toBe('evt')
    expect(jobResultSummary(makeJob({ result: {} }))).toBe('')

    expect(formatAiDateTime(null)).toBe('—')
    expect(formatAiDateTime('2026-12-18T02:00:00Z')).toBe('2026-12-18 10:00')
    expect(formatAiClockTime(null)).toBe('')
    expect(formatAiClockTime(0)).toBe('')
    expect(formatAiClockTime(Date.parse('2026-12-18T02:03:04Z'))).toBe('10:03:04')
    expect(formatAiClockTime(Date.parse('2026-12-18T16:00:00Z'))).toBe('00:00:00')
  })
})

describe('事件时间线展示辅助', () => {
  it('eventTypeLabel / eventTypeTone 映射中文标签与色调，未知回退原名', () => {
    expect(eventTypeLabel('phase')).toBe('阶段')
    expect(eventTypeLabel(' MODEL ')).toBe('模型')
    expect(eventTypeLabel('RESULT')).toBe('结果')
    expect(eventTypeLabel('HEARTBEAT')).toBe('心跳')
    expect(eventTypeLabel('STAGE_FAILED')).toBe('阶段失败')
    expect(eventTypeLabel('CUSTOM_X')).toBe('CUSTOM_X')
    expect(eventTypeLabel('')).toBe('事件')
    expect(eventTypeLabel(null)).toBe('事件')

    expect(eventTypeTone('PHASE')).toBe('primary')
    expect(eventTypeTone('RESULT')).toBe('success')
    expect(eventTypeTone('STAGE_FAILED')).toBe('danger')
    expect(eventTypeTone('HEARTBEAT')).toBe('info')
    expect(eventTypeTone('CUSTOM_X')).toBe('info')
    expect(eventTypeTone(undefined)).toBe('info')
  })

  it('isHeartbeatEvent 识别 HEARTBEAT 类型与 data.heartbeat 标记', () => {
    expect(isHeartbeatEvent(null)).toBe(false)
    expect(isHeartbeatEvent(makeJobEvent({ eventType: 'heartbeat' }))).toBe(true)
    expect(
      isHeartbeatEvent(makeJobEvent({ eventType: 'PROGRESS', data: { heartbeat: true } })),
    ).toBe(true)
    expect(isHeartbeatEvent(makeJobEvent({ eventType: 'PROGRESS', data: { heartbeat: false } }))).toBe(
      false,
    )
    expect(isHeartbeatEvent(makeJobEvent({ eventType: 'LOG', data: {} }))).toBe(false)
  })

  it('buildTimelineGroups 合并连续相同事件并计算次数与跨度', () => {
    const events = [
      makeJobEvent({
        id: 'e1',
        seq: 1,
        eventType: 'PROGRESS',
        message: '调用 Claude 执行 coding STEADTRACK-99',
        createdAt: '2026-12-18T02:00:00Z',
      }),
      makeJobEvent({
        id: 'e2',
        seq: 2,
        eventType: 'progress',
        message: '调用 Claude 执行 coding STEADTRACK-99',
        createdAt: '2026-12-18T02:01:05Z',
      }),
      makeJobEvent({
        id: 'e3',
        seq: 3,
        eventType: 'LOG',
        message: '调用 Claude 执行 coding STEADTRACK-99',
        createdAt: '2026-12-18T02:02:00Z',
      }),
      makeJobEvent({
        id: 'e4',
        seq: 4,
        eventType: 'PROGRESS',
        message: '调用 Claude 执行 coding STEADTRACK-99',
        createdAt: '2026-12-18T02:03:00Z',
      }),
      makeJobEvent({
        id: 'e5',
        seq: 5,
        eventType: 'TOOL',
        message: '读取 a.ts',
        createdAt: '2026-12-18T02:03:10Z',
      }),
    ]
    const groups = buildTimelineGroups(events)
    expect(groups).toHaveLength(4)
    expect(groups[0]).toMatchObject({
      key: 'e1',
      count: 2,
      firstAt: '2026-12-18T02:00:00Z',
      lastAt: '2026-12-18T02:01:05Z',
      durationSeconds: 65,
    })
    expect(groups[0]!.event.id).toBe('e1')
    expect(groups[1]).toMatchObject({ key: 'e3', count: 1, durationSeconds: null })
    expect(groups[2]).toMatchObject({ key: 'e4', count: 1, durationSeconds: null })
    expect(groups[3]).toMatchObject({ key: 'e5', count: 1, durationSeconds: null })
    expect(buildTimelineGroups([])).toEqual([])
  })

  it('buildTimelineGroups 缺 createdAt 时保留单条且不计算跨度', () => {
    const groups = buildTimelineGroups([
      makeJobEvent({ id: 'a', eventType: 'PROGRESS', message: 'x', createdAt: 'bad' }),
      makeJobEvent({ id: 'b', eventType: 'PROGRESS', message: 'x', createdAt: 'bad' }),
    ])
    expect(groups).toHaveLength(1)
    expect(groups[0]).toMatchObject({ count: 2, durationSeconds: null })
  })

  it('eventOffsetSeconds / formatEventOffset 相对任务开始时间', () => {
    const start = '2026-12-18T02:00:00Z'
    expect(eventOffsetSeconds('2026-12-18T02:00:00Z', start)).toBe(0)
    expect(eventOffsetSeconds('2026-12-18T02:01:30Z', start)).toBe(90)
    expect(eventOffsetSeconds('2026-12-18T01:59:59Z', start)).toBeNull()
    expect(eventOffsetSeconds(null, start)).toBeNull()
    expect(eventOffsetSeconds('2026-12-18T02:01:30Z', null)).toBeNull()
    expect(eventOffsetSeconds('bad', start)).toBeNull()

    expect(formatEventOffset('2026-12-18T02:00:00Z', start)).toBe('+0 秒')
    expect(formatEventOffset('2026-12-18T02:01:30Z', start)).toBe('+1 分 30 秒')
    expect(formatEventOffset('2026-12-18T01:59:59Z', start)).toBe('')
    expect(formatEventOffset('2026-12-18T02:01:30Z', null)).toBe('')
  })

  it('formatAiTokens 紧凑格式', () => {
    expect(formatAiTokens(0)).toBe('0')
    expect(formatAiTokens(987)).toBe('987')
    expect(formatAiTokens(1000)).toBe('1k')
    expect(formatAiTokens(12345)).toBe('12.3k')
    expect(formatAiTokens(1_250_000)).toBe('1.25M')
    expect(formatAiTokens(2_000_000)).toBe('2M')
    expect(formatAiTokens(null)).toBe('')
    expect(formatAiTokens(undefined)).toBe('')
    expect(formatAiTokens(-1)).toBe('')
    expect(formatAiTokens(Number.NaN)).toBe('')
  })

  it('aiJobLiveStatus 汇总模型、当前进度、耗时、token、费用与工具调用', () => {
    const job = makeJob({
      id: '87',
      status: 'RUNNING',
      elapsedSeconds: '10',
      events: [
        makeJobEvent({
          id: 'e1',
          eventType: 'MODEL',
          message: 'Claude 模型：claude-opus-5',
          data: { model: 'claude-opus-5' },
          createdAt: '2026-12-18T02:00:00Z',
        }),
        makeJobEvent({
          id: 'e2',
          eventType: 'PHASE',
          message: '调用 Claude 执行 coding STEADTRACK-99',
          data: {
            elapsedSeconds: 42,
            inputTokens: '12345',
            outputTokens: 6789,
            costUsd: 0.5123,
          },
          createdAt: '2026-12-18T02:00:42Z',
        }),
        makeJobEvent({
          id: 'e3',
          eventType: 'TOOL',
          message: '',
          data: { tool: 'Read', toolId: 't1' },
          createdAt: '2026-12-18T02:00:43Z',
        }),
        makeJobEvent({
          id: 'e4',
          eventType: 'TOOL',
          message: '',
          data: { tool: 'Read', toolId: 't1' },
          createdAt: '2026-12-18T02:00:44Z',
        }),
        makeJobEvent({
          id: 'e5',
          eventType: 'TOOL',
          message: '',
          data: { tool: 'Edit', toolId: 't2' },
          createdAt: '2026-12-18T02:00:45Z',
        }),
        makeJobEvent({
          id: 'e6',
          eventType: 'TOOL',
          message: '',
          data: { tool: 'Grep' },
          createdAt: '2026-12-18T02:00:46Z',
        }),
        makeJobEvent({
          id: 'e7',
          eventType: 'HEARTBEAT',
          message: '执行中，已用时 60 秒',
          data: { heartbeat: true, elapsedSeconds: 60 },
          createdAt: '2026-12-18T02:01:00Z',
        }),
      ],
    })
    const status = aiJobLiveStatus(job)
    expect(status).toMatchObject({
      model: 'claude-opus-5',
      phaseText: '调用 Claude 执行 coding STEADTRACK-99',
      elapsedSeconds: 60,
      elapsedText: '1 分钟',
      tokenText: '入 12.3k / 出 6.8k',
      costUsd: 0.5123,
      costText: '$0.5123',
      toolCount: 3,
      heartbeatCount: 1,
      lastEventAt: '2026-12-18T02:01:00Z',
      isLive: true,
    })
  })

  it('aiJobLiveStatus 耗时回退、仅 totalTokens、无费用与终态', () => {
    const finished = makeJob({
      id: '88',
      status: 'FAILED',
      elapsedSeconds: null,
      startedAt: '2026-12-18T02:00:00Z',
      finishedAt: '2026-12-18T02:00:30Z',
      events: [
        makeJobEvent({
          id: 'e1',
          eventType: 'RESULT',
          message: 'Claude 执行完成',
          data: { totalTokens: 1500, costUsd: 0, model: '  claude-sonnet-5  ' },
          createdAt: '2026-12-18T02:00:30Z',
        }),
      ],
    })
    const status = aiJobLiveStatus(finished)
    expect(status).toMatchObject({
      model: 'claude-sonnet-5',
      phaseText: 'Claude 执行完成',
      elapsedSeconds: null,
      elapsedText: '30 秒',
      tokenText: '1.5k',
      costUsd: 0,
      costText: '',
      toolCount: 0,
      heartbeatCount: 0,
      isLive: false,
    })

    const empty = aiJobLiveStatus(makeJob({ id: '89', events: [] }))
    expect(empty).toMatchObject({
      model: '',
      phaseText: '',
      elapsedText: '—',
      tokenText: '',
      costText: '',
      isLive: false,
    })
    expect(aiJobLiveStatus(null).elapsedText).toBe('—')
  })

  it('非 REGENT 即使上报多个 agent 也归入 LEGACY', () => {
    const capabilities = { agents: [{ agentId: 'a' }, { agentId: 'b' }] }
    for (const apiProtocol of [undefined, null, '', 'LEGACY', 'UNKNOWN']) {
      expect(aiNodeKind({ apiProtocol, capabilities })).toBe('LEGACY')
    }
  })

  it('REGENT 仅在心跳的 agents 是非空数组时归入 aggregate', () => {
    expect(aiNodeKind({ apiProtocol: 'REGENT' })).toBe('PER_AGENT')
    expect(aiNodeKind({ apiProtocol: 'REGENT', capabilities: null })).toBe('PER_AGENT')
    for (const agents of [[], null, 'agent', { length: 1 }]) {
      expect(aiNodeKind({ apiProtocol: 'REGENT', capabilities: { agents } })).toBe('PER_AGENT')
    }
    const node = { apiProtocol: 'REGENT', agents: [{ agentId: 'a' }], capabilities: {} }
    expect(aiNodeKind(node)).toBe('PER_AGENT')
    expect(aiNodeKind({ apiProtocol: ' regent ', capabilities: { agents: node.agents } })).toBe(
      'AGGREGATE',
    )
  })

  it('aiNodeKind 区分 LEGACY、REGENT per-agent 与 aggregate，并暴露分组展示元数据', () => {
    expect(aiNodeKind({ apiProtocol: 'LEGACY', capabilities: {} })).toBe('LEGACY')
    expect(aiNodeKind({ apiProtocol: 'REGENT', capabilities: { agentId: 'claude' } })).toBe(
      'PER_AGENT',
    )
    expect(
      aiNodeKind({
        apiProtocol: 'REGENT',
        capabilities: {
          stages: ['CODING'],
          agents: [{ agentId: 'claude' }, { agentId: 'dsh' }],
        },
      }),
    ).toBe('AGGREGATE')
    expect(AI_NODE_KIND_META.LEGACY.label).toBe('LEGACY')
    expect(AI_NODE_KIND_META.PER_AGENT.label).toBe('per-agent')
    expect(AI_NODE_KIND_META.AGGREGATE.label).toBe('aggregate')
    expect(AI_NODE_KIND_META.AGGREGATE.tagClass).not.toBe(AI_NODE_KIND_META.PER_AGENT.tagClass)
  })
})
