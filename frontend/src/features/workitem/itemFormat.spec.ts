// SPDX-License-Identifier: MIT
import { describe, expect, it, vi } from 'vitest'
import type { StateCategory } from '@/api/types'
import {
  eventActionLabel,
  eventFieldLabel,
  eventHasDiff,
  eventTone,
  formatDateOnly,
  formatEstimateHours,
  formatEventValue,
  isItemOverdue,
  overdueDays,
  STATE_CATEGORY_META,
  WORK_ITEM_PRIORITY_META,
  WORK_ITEM_SEVERITY_META,
  WORK_ITEM_TYPE_META,
  workItemTypeLabel,
} from './itemFormat'

const NOW = new Date('2026-12-07T04:00:00Z') // Asia/Shanghai 2026-12-07 12:00

describe('标签映射', () => {
  it('类型、优先级、严重程度、状态类别使用 UI 规范中文', () => {
    expect(WORK_ITEM_TYPE_META.REQUIREMENT.label).toBe('需求')
    expect(WORK_ITEM_TYPE_META.BUG.label).toBe('Bug')
    expect(workItemTypeLabel('TASK')).toBe('任务')
    expect(WORK_ITEM_PRIORITY_META.P0).toMatchObject({ label: '紧急', bars: 3 })
    expect(WORK_ITEM_PRIORITY_META.P3).toMatchObject({ label: '低', bars: 1 })
    expect(WORK_ITEM_SEVERITY_META.blocker.label).toBe('阻断')
    expect(WORK_ITEM_SEVERITY_META.minor.label).toBe('轻微')
    expect(STATE_CATEGORY_META.doing.label).toBe('进行中')
  })

  it('事件字段与动作中文名', () => {
    expect(eventFieldLabel('state_id')).toBe('状态')
    expect(eventFieldLabel('assignee_id')).toBe('负责人')
    expect(eventFieldLabel('estimate_hours')).toBe('预估工时')
    expect(eventFieldLabel('parent_id')).toBe('父项')
    expect(eventFieldLabel('iteration_id')).toBe('迭代')
    expect(eventFieldLabel('milestone_id')).toBe('里程碑')
    expect(eventFieldLabel('verification')).toBe('验收结论')
    expect(eventFieldLabel('external_link')).toBe('外部链接')
    expect(eventFieldLabel('stage_effort')).toBe('阶段工时')
    expect(eventFieldLabel('stage_effort_rollup')).toBe('阶段工时汇总')
    expect(eventFieldLabel('ai_job_transferred')).toBe('AI 任务节点转移')
    expect(eventActionLabel('created')).toBe('创建了工作项')
    expect(eventActionLabel('iteration_id')).toBe('修改了迭代')
    expect(eventActionLabel('milestone_id')).toBe('修改了里程碑')
    expect(eventActionLabel('verification')).toBe('提交了验收结论')
    expect(eventActionLabel('external_link')).toBe('更新了外部链接')
    expect(eventActionLabel('stage_effort')).toBe('调整了阶段工时')
    expect(eventActionLabel('stage_effort_rollup')).toBe('自动汇总了预估工时')
    expect(eventActionLabel('ai_job_transferred')).toBe('转移了 AI 任务执行节点')
    expect(eventActionLabel('deleted')).toContain('删除')
    expect(eventActionLabel('restored')).toContain('恢复')
  })

  it('created / deleted / restored 不显示旧值→新值', () => {
    expect(eventHasDiff('created')).toBe(false)
    expect(eventHasDiff('deleted')).toBe(false)
    expect(eventHasDiff('restored')).toBe(false)
    expect(eventHasDiff('ai_job_created')).toBe(false)
    expect(eventHasDiff('ai_job_transferred')).toBe(true)
    expect(eventTone('ai_job_transferred', 'win-gemini #83')).toBe('state')
    expect(eventHasDiff('state_id')).toBe(true)
    expect(eventHasDiff('title')).toBe(true)
    expect(eventHasDiff('external_link')).toBe(true)
  })
})

describe('事件值格式化', () => {
  const lookups = {
    stateNames: { s1: '待办', s3: '已完成' },
    memberNames: { u1: '林知远' },
  }

  it('state_id 映射为状态名，assignee_id 映射为成员昵称', () => {
    expect(formatEventValue('state_id', 's3', lookups)).toBe('已完成')
    expect(formatEventValue('assignee_id', 'u1', lookups)).toBe('林知远')
    expect(formatEventValue('state_id', 'unknown', lookups)).toBe('unknown')
  })

  it('优先级 / 严重程度 / 工时 / 日期 / 标签', ({ onTestFinished }) => {
    vi.useFakeTimers()
    onTestFinished(() => {
      vi.useRealTimers()
    })
    vi.setSystemTime(NOW)

    expect(formatEventValue('priority', 'P1')).toBe('高')
    expect(formatEventValue('severity', 'critical')).toBe('严重')
    expect(formatEventValue('estimate_hours', '8.5')).toBe('8.5 小时')
    expect(formatEventValue('stage_effort_rollup', '12')).toBe('12 小时')
    expect(formatEventValue('stage_effort_rollup', '0.5')).toBe('0.5 小时')
    expect(formatEventValue('stage_effort_rollup', 'not-a-number')).toBe('not-a-number')
    expect(formatEventValue('due_date', '2026-12-05')).toBe('12月5日')
    expect(formatEventValue('labels', '后端, 支付')).toBe('后端, 支付')
    expect(formatEventValue('verification', 'PASS')).toBe('通过')
    expect(formatEventValue('verification', 'FAIL')).toBe('不通过')
    expect(
      formatEventValue('parent_id', '12', { itemKeys: { '12': 'PAY-1' } }),
    ).toBe('PAY-1')
    expect(
      formatEventValue('iteration_id', '3', { iterationNames: { '3': '2026-12 迭代' } }),
    ).toBe('2026-12 迭代')
    expect(
      formatEventValue('milestone_id', '8', { milestoneNames: { '8': 'v1.0 发布' } }),
    ).toBe('v1.0 发布')
  })

  it('空值统一显示「—」', () => {
    expect(formatEventValue('state_id', null)).toBe('—')
    expect(formatEventValue('assignee_id', '')).toBe('—')
  })

  it('external_link 载荷格式化新增 / 移除，非法 JSON 安全截断', () => {
    const added = JSON.stringify({
      added: [{ externalId: '12345678', url: 'https://docmost.example.com/p/design-12345678' }],
    })
    const removed = JSON.stringify({
      removed: [{ externalId: '87654321', url: 'https://docmost.example.com/p/old-87654321' }],
    })
    expect(formatEventValue('external_link', added)).toBe(
      '新增 https://docmost.example.com/p/design-12345678',
    )
    expect(formatEventValue('external_link', removed)).toBe(
      '移除 https://docmost.example.com/p/old-87654321',
    )
    expect(formatEventValue('external_link', 'not-json')).toBe('not-json')
  })
})

describe('事件时间线色调节点', () => {
  const categories: Record<string, StateCategory> = { s3: 'done', s2: 'doing' }

  it('创建、状态、完成、删除、恢复使用不同 tone', () => {
    expect(eventTone('created', null)).toBe('create')
    expect(eventTone('state_id', 's2', categories)).toBe('state')
    expect(eventTone('state_id', 's3', categories)).toBe('done')
    expect(eventTone('state_id', 's1', { s1: 'todo' })).toBe('default')
    expect(eventTone('deleted', null)).toBe('danger')
    expect(eventTone('restored', null)).toBe('restored')
    expect(eventTone('title', null)).toBe('default')
  })
})

describe('日期与工时格式', () => {
  it('当年日期显示 M月D日，跨年显示 YYYY-MM-DD', () => {
    expect(formatDateOnly('2026-12-05', NOW)).toBe('12月5日')
    expect(formatDateOnly('2025-12-05', NOW)).toBe('2025-12-05')
    expect(formatDateOnly(null, NOW)).toBe('—')
    expect(formatDateOnly('not-a-date', NOW)).toBe('—')
  })

  it('预估工时保留必要小数', () => {
    expect(formatEstimateHours(8)).toBe('8 小时')
    expect(formatEstimateHours(0.5)).toBe('0.5 小时')
    expect(formatEstimateHours(2.999)).toBe('3 小时')
    expect(formatEstimateHours(0)).toBe('0 小时')
    expect(formatEstimateHours(null)).toBe('—')
  })
})

describe('逾期判断', () => {
  it('未完成且截止日早于今天才算逾期', () => {
    expect(isItemOverdue({ dueDate: '2026-12-06', stateCategory: 'doing' }, NOW)).toBe(true)
    expect(isItemOverdue({ dueDate: '2026-12-07', stateCategory: 'todo' }, NOW)).toBe(false)
    expect(isItemOverdue({ dueDate: '2026-12-01', stateCategory: 'done' }, NOW)).toBe(false)
    expect(isItemOverdue({ dueDate: '2026-12-01', stateCategory: 'canceled' }, NOW)).toBe(false)
    expect(isItemOverdue({ dueDate: null, stateCategory: 'doing' }, NOW)).toBe(false)
    expect(isItemOverdue(null, NOW)).toBe(false)
  })

  it('逾期天数按日历日计算', () => {
    expect(overdueDays({ dueDate: '2026-12-04', stateCategory: 'doing' }, NOW)).toBe(3)
    expect(overdueDays({ dueDate: '2026-12-07', stateCategory: 'doing' }, NOW)).toBe(0)
    expect(overdueDays({ dueDate: '2026-12-01', stateCategory: 'done' }, NOW)).toBe(0)
  })
})
