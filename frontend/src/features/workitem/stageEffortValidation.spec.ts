// SPDX-License-Identifier: MIT
import { describe, expect, it } from 'vitest'
import type { StageEffortRecord, StageEffortStage, StageEffortTotal, StageKey } from '@/api/stageEfforts'
import {
  AI_AUTO_TOOLTIP,
  DEFAULT_BUFFER_RATE,
  MAX_STAGE_NOTE_LENGTH,
  MIN_BUFFER_RATE,
  REQUIREMENT_ESTIMATE_HINT,
  REQUIREMENT_ESTIMATE_TOOLTIP,
  STAGE_LABELS,
  STAGE_ROLLUP_HINT,
  aiJobHref,
  baseBufferText,
  bufferNoteText,
  buildStageDisplayGroups,
  canEditStageRecord,
  canManageStageEffort,
  canRemoveStageRecord,
  defaultBufferHours,
  filledSummary,
  formatAiExecutor,
  hasAtMostTwoDecimals,
  isPendingAi,
  isUnfilledHuman,
  missingSummary,
  normalizeAssignSelection,
  overEstimateHours,
  overEstimateText,
  stageReadOnlyReason,
  totalEstimatedHours,
  validateStageActualHours,
  validateStageBaseHours,
  validateStageBufferHours,
  validateStageEffortForm,
  validateStageNote,
} from './stageEffortValidation'

function emptyTotal(): StageEffortTotal {
  return {
    estimatedHours: null,
    actualHours: null,
    missingEstimateCount: 0,
    missingActualCount: 0,
  }
}

function makeRecord(overrides: Partial<StageEffortRecord> = {}): StageEffortRecord {
  return {
    id: '1',
    assigneeType: 'HUMAN',
    userId: 'u1',
    userName: '张三',
    executorName: null,
    baseEstimatedHours: 10,
    bufferHours: 3,
    estimatedHours: 13,
    actualHours: null,
    source: 'MANUAL',
    aiJobId: null,
    note: null,
    editable: true,
    version: '1',
    createdAt: '2026-12-01T00:00:00Z',
    updatedAt: '2026-12-02T00:00:00Z',
    ...overrides,
  }
}

function makeStage(stage: StageKey, records: StageEffortRecord[] = []): StageEffortStage {
  return {
    stage,
    label: STAGE_LABELS[stage],
    records,
    totals: emptyTotal(),
    humanTotals: emptyTotal(),
    aiTotals: emptyTotal(),
  }
}

describe('阶段工时校验（与后端 8003 一致）', () => {
  it('常量与提示文案符合口径', () => {
    expect(MIN_BUFFER_RATE).toBe(0.2)
    expect(DEFAULT_BUFFER_RATE).toBe(0.3)
    expect(MAX_STAGE_NOTE_LENGTH).toBe(512)
    expect(REQUIREMENT_ESTIMATE_TOOLTIP).toContain('包含开发（含自测）')
    expect(REQUIREMENT_ESTIMATE_TOOLTIP).toContain('自测不重复计入')
    expect(REQUIREMENT_ESTIMATE_HINT).toBe('由阶段工时总预估自动回写')
    expect(AI_AUTO_TOOLTIP).toContain('不可手工编辑')
    expect(STAGE_ROLLUP_HINT).toContain('开发（含自测）')
  })

  it('基础预估：>0、≤9999.99、最多 2 位小数', () => {
    expect(validateStageBaseHours(null)).toBeNull()
    expect(validateStageBaseHours(undefined)).toBeNull()
    expect(validateStageBaseHours(0.01)).toBeNull()
    expect(validateStageBaseHours(9999.99)).toBeNull()
    expect(validateStageBaseHours(0)).toContain('大于 0')
    expect(validateStageBaseHours(-1)).toContain('大于 0')
    expect(validateStageBaseHours(10000)).toContain('9999.99')
    expect(validateStageBaseHours(1.234)).toContain('2 位小数')
    expect(hasAtMostTwoDecimals(10.25)).toBe(true)
    expect(hasAtMostTwoDecimals(10.255)).toBe(false)
  })

  it('缓冲成对：只有基础或只有缓冲都拒绝', () => {
    expect(validateStageBufferHours(10, null)).toContain('必须同时填写缓冲')
    expect(validateStageBufferHours(null, 2)).toContain('请先填写基础')
    expect(validateStageBufferHours(null, null)).toBeNull()
    expect(validateStageBufferHours(undefined, undefined)).toBeNull()
  })

  it('缓冲 20% 边界：恰好 20% 通过，低于 0.01 即拒绝', () => {
    expect(validateStageBufferHours(100, 20)).toBeNull()
    expect(validateStageBufferHours(100, 19.99)).toContain('20%')
    expect(validateStageBufferHours(10, 2)).toBeNull()
    expect(validateStageBufferHours(10, 1.99)).toContain('20%')
    // 分为单位避免浮点误差：0.15 * 20% = 0.03 恰好通过。
    expect(validateStageBufferHours(0.15, 0.03)).toBeNull()
    expect(validateStageBufferHours(0.15, 0.02)).toContain('20%')
    expect(validateStageBufferHours(0.01, 0.01)).toBeNull()
  })

  it('缓冲上限、小数位与总预估上限', () => {
    expect(validateStageBufferHours(10, 0)).toContain('大于 0')
    expect(validateStageBufferHours(10, 1.234)).toContain('2 位小数')
    expect(validateStageBufferHours(7999.99, 2000)).toBeNull()
    expect(validateStageBufferHours(8000, 2000)).toContain('总预估工时不能超过 9999.99')
    expect(validateStageBufferHours(8000, 2000.01)).toContain('总预估工时不能超过 9999.99')
    expect(validateStageBufferHours(8333.33, 1666.67)).toContain('总预估工时不能超过 9999.99')
  })

  it('实际工时：0–9999.99、最多 2 位小数，可空', () => {
    expect(validateStageActualHours(null)).toBeNull()
    expect(validateStageActualHours(undefined)).toBeNull()
    expect(validateStageActualHours(0)).toBeNull()
    expect(validateStageActualHours(9999.99)).toBeNull()
    expect(validateStageActualHours(-0.01)).toContain('不能为负数')
    expect(validateStageActualHours(10000)).toContain('9999.99')
    expect(validateStageActualHours(1.005)).toContain('2 位小数')
  })

  it('备注 ≤512 字', () => {
    expect(validateStageNote(null)).toBeNull()
    expect(validateStageNote('a'.repeat(512))).toBeNull()
    expect(validateStageNote('a'.repeat(513))).toContain('512')
  })

  it('整表校验返回第一条错误', () => {
    expect(
      validateStageEffortForm({
        baseEstimatedHours: 10,
        bufferHours: 3,
        actualHours: 12,
        note: 'ok',
      }),
    ).toBeNull()
    expect(
      validateStageEffortForm({
        baseEstimatedHours: 10,
        bufferHours: 1,
        actualHours: -1,
        note: 'a'.repeat(513),
      }),
    ).toContain('20%')
    expect(
      validateStageEffortForm({
        baseEstimatedHours: null,
        bufferHours: null,
        actualHours: null,
        note: 'a'.repeat(513),
      }),
    ).toContain('512')
  })

  it('默认缓冲 30%，最小 0.01，最大 9999.99；总预估自动求和', () => {
    expect(defaultBufferHours(10)).toBe(3)
    expect(defaultBufferHours(1)).toBe(0.3)
    expect(defaultBufferHours(0.01)).toBe(0.01)
    expect(defaultBufferHours(0.02)).toBe(0.01)
    expect(defaultBufferHours(9999.99)).toBe(3000)
    expect(defaultBufferHours(null)).toBeNull()
    expect(defaultBufferHours(0)).toBeNull()
    expect(totalEstimatedHours(10, 3)).toBe(13)
    expect(totalEstimatedHours(0.1, 0.02)).toBe(0.12)
    expect(totalEstimatedHours(10, null)).toBeNull()
    expect(totalEstimatedHours(null, null)).toBeNull()
  })
})

describe('阶段工时展示辅助', () => {
  it('人工未填 / AI 待生成态不伪造 0', () => {
    expect(
      isUnfilledHuman(
        makeRecord({ baseEstimatedHours: null, bufferHours: null, estimatedHours: null, actualHours: null }),
      ),
    ).toBe(true)
    expect(
      isUnfilledHuman(
        makeRecord({ baseEstimatedHours: null, bufferHours: null, estimatedHours: null, actualHours: 0 }),
      ),
    ).toBe(false)
    expect(
      isUnfilledHuman(
        makeRecord({
          assigneeType: 'AI',
          source: 'AI_AUTO',
          userId: null,
          userName: null,
          executorName: 'runner',
          baseEstimatedHours: null,
          bufferHours: null,
          estimatedHours: null,
          actualHours: null,
        }),
      ),
    ).toBe(false)

    const pendingAi = makeRecord({
      assigneeType: 'AI',
      source: 'AI_AUTO',
      userId: null,
      userName: null,
      executorName: 'runner',
      baseEstimatedHours: null,
      bufferHours: null,
      estimatedHours: null,
      actualHours: null,
    })
    expect(isPendingAi(pendingAi)).toBe(true)
    expect(isPendingAi(makeRecord({ actualHours: 1 }))).toBe(false)
  })

  it('超出预估：仅实际大于预估时提示', () => {
    expect(overEstimateHours(10, 12)).toBe(2)
    expect(overEstimateHours(10, 10)).toBeNull()
    expect(overEstimateHours(10, 9)).toBeNull()
    expect(overEstimateHours(10, null)).toBeNull()
    expect(overEstimateHours(null, 12)).toBeNull()
    expect(overEstimateHours(10.1, 10.35)).toBe(0.25)
    expect(overEstimateText(makeRecord({ estimatedHours: 13, actualHours: 15.5 }))).toBe(
      '超出预估 2.5 小时',
    )
    expect(overEstimateText(makeRecord({ estimatedHours: 13, actualHours: 13 }))).toBeNull()
  })

  it('缺失提示与已填条数只做展示，不重算合计', () => {
    expect(missingSummary({ missingEstimateCount: 0, missingActualCount: 0 })).toBe('')
    expect(missingSummary({ missingEstimateCount: 2, missingActualCount: 1 })).toBe(
      '2 条记录未填预估 / 1 条记录未填实际',
    )
    const stages = [
      makeStage('DEVELOPMENT', [makeRecord({ id: '1' }), makeRecord({ id: '2' })]),
      makeStage('SELF_TEST', [makeRecord({ id: '3', estimatedHours: null, actualHours: null })]),
    ]
    expect(filledSummary(stages, { missingEstimateCount: 1, missingActualCount: 2 })).toBe(
      '已填预估 2 条 / 已填实际 1 条',
    )
  })

  it('基础+缓冲 / 缓冲说明 / AI 执行者与任务链接', () => {
    const record = makeRecord({ baseEstimatedHours: 10, bufferHours: 3, estimatedHours: 13 })
    expect(baseBufferText(record)).toBe('基础 10 小时 + 缓冲 3 小时')
    expect(bufferNoteText(record)).toBe('含缓冲 3 小时')
    expect(baseBufferText(makeRecord({ baseEstimatedHours: null, bufferHours: null }))).toBe('')
    expect(bufferNoteText(makeRecord({ bufferHours: null }))).toBe('')

    const ai = makeRecord({
      assigneeType: 'AI',
      source: 'AI_AUTO',
      userId: null,
      userName: null,
      executorName: 'steadtrack-runner',
      aiJobId: '123',
    })
    expect(formatAiExecutor(ai)).toBe('AI · steadtrack-runner（任务 #123）')
    expect(formatAiExecutor(makeRecord({ executorName: 'AI runner', aiJobId: null }))).toBe(
      'AI runner',
    )
    expect(formatAiExecutor(makeRecord({ executorName: null, aiJobId: null }))).toBe('AI')
    expect(aiJobHref('PAY', '123')).toBe('/projects/PAY/ai-jobs/123')
  })

  it('展示分组：自测嵌套到开发下，其余阶段保持固定顺序', () => {
    const stages = [
      makeStage('PRODUCT_ACCEPTANCE'),
      makeStage('SELF_TEST'),
      makeStage('REQUIREMENT_REVIEW'),
      makeStage('DEVELOPMENT'),
      makeStage('QUALITY_CHECK'),
      makeStage('INTEGRATION_TEST'),
      makeStage('REQUIREMENT_ANALYSIS'),
    ]
    const groups = buildStageDisplayGroups(stages)
    expect(groups.map((group) => group.stage.stage)).toEqual([
      'REQUIREMENT_REVIEW',
      'REQUIREMENT_ANALYSIS',
      'DEVELOPMENT',
      'INTEGRATION_TEST',
      'QUALITY_CHECK',
      'PRODUCT_ACCEPTANCE',
    ])
    const dev = groups.find((group) => group.stage.stage === 'DEVELOPMENT')
    expect(dev?.nested.map((stage) => stage.stage)).toEqual(['SELF_TEST'])
    expect(groups.some((group) => group.stage.stage === 'SELF_TEST')).toBe(false)
  })

  it('展示分组兜底：只有自测时仍展示，避免丢数据', () => {
    const groups = buildStageDisplayGroups([makeStage('SELF_TEST')])
    expect(groups.map((group) => group.stage.stage)).toEqual(['SELF_TEST'])
    expect(groups[0]?.nested).toEqual([])
  })
})

describe('阶段工时权限（前端 UX 镜像）', () => {
  const human = makeRecord()
  const otherHuman = makeRecord({ userId: 'u2', userName: '李四', editable: false })
  const ai = makeRecord({
    assigneeType: 'AI',
    source: 'AI_AUTO',
    userId: null,
    userName: null,
    executorName: 'runner',
  })

  it('管理员 / OWNER / 需求负责人可管理；普通成员与只读不可', () => {
    expect(canManageStageEffort({ role: 'ADMIN' })).toBe(true)
    expect(canManageStageEffort({ role: 'OWNER' })).toBe(true)
    expect(canManageStageEffort({ role: 'MEMBER', userId: 'u1', itemAssigneeId: 'u1' })).toBe(true)
    expect(canManageStageEffort({ role: null, systemAdmin: true })).toBe(true)
    expect(canManageStageEffort({ role: 'MEMBER', userId: 'u1', itemAssigneeId: 'u9' })).toBe(false)
    expect(canManageStageEffort({ role: 'VIEWER', userId: 'u1', itemAssigneeId: 'u1' })).toBe(true)
    expect(canManageStageEffort({ role: 'OWNER', projectArchived: true })).toBe(false)
    expect(canManageStageEffort({ role: 'OWNER', deleted: true })).toBe(false)
  })

  it('编辑：管理员任意人工记录；成员仅本人；AI 与归档 / 删除一律不可', () => {
    expect(canEditStageRecord(human, { role: 'MEMBER', canManage: false })).toBe(true)
    expect(
      canEditStageRecord(otherHuman, { role: 'MEMBER', userId: 'u1', canManage: false }),
    ).toBe(false)
    // 后端 editable=false 时，本人仍可凭 userId 命中获得编辑入口。
    expect(
      canEditStageRecord(otherHuman, { role: 'MEMBER', userId: 'u2', canManage: false }),
    ).toBe(true)
    expect(canEditStageRecord(otherHuman, { role: 'OWNER', canManage: true })).toBe(true)
    expect(canEditStageRecord(ai, { role: 'OWNER', canManage: true })).toBe(false)
    expect(
      canEditStageRecord(human, {
        role: 'OWNER',
        canManage: true,
        projectArchived: true,
      }),
    ).toBe(false)
    expect(
      canEditStageRecord(human, { role: 'MEMBER', userId: 'u1', canManage: false, deleted: true }),
    ).toBe(false)
  })

  it('移除：仅管理角色可移除人工记录；AI 不可移除', () => {
    expect(canRemoveStageRecord(human, { role: 'OWNER', canManage: true })).toBe(true)
    expect(
      canRemoveStageRecord(human, { role: 'MEMBER', userId: 'u1', canManage: false }),
    ).toBe(false)
    expect(canRemoveStageRecord(ai, { role: 'OWNER', canManage: true })).toBe(false)
    expect(
      canRemoveStageRecord(human, { role: 'OWNER', canManage: true, projectArchived: true }),
    ).toBe(false)
    expect(canRemoveStageRecord(human, { role: 'OWNER', canManage: true, deleted: true })).toBe(
      false,
    )
  })

  it('只读原因文案', () => {
    expect(stageReadOnlyReason(false, false)).toBe('')
    expect(stageReadOnlyReason(true, false)).toContain('项目已归档')
    expect(stageReadOnlyReason(false, true)).toContain('需求已删除')
  })

  it('批量指派选择去空、去重、排除已指派成员', () => {
    expect(normalizeAssignSelection(['u1', 'u2', 'u1', ' u3 ', '', 'u4'], ['u2', 'u4'])).toEqual([
      'u1',
      'u3',
    ])
    expect(normalizeAssignSelection([], ['u1'])).toEqual([])
    expect(normalizeAssignSelection(['u1', 'u1', 'u1'], [])).toEqual(['u1'])
  })
})
