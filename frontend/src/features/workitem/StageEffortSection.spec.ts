// SPDX-License-Identifier: MIT
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { nextTick } from 'vue'
import { QueryClient, VueQueryPlugin } from '@tanstack/vue-query'
import type {
  StageEffortRecord,
  StageEffortResponse,
  StageEffortStage,
  StageEffortTotal,
  StageKey,
} from '@/api/stageEfforts'
import type { MemberResponse } from '@/api/projects'
import { ApiError } from '@/api/types'
import { AI_AUTO_TOOLTIP, STAGE_ROLLUP_HINT } from '@/features/workitem/stageEffortValidation'

const mocks = vi.hoisted(() => ({
  fetchStageEfforts: vi.fn(),
  removeStageHuman: vi.fn(),
  assignStageMembers: vi.fn(),
  updateStageHuman: vi.fn(),
  success: vi.fn(),
  error: vi.fn(),
  warning: vi.fn(),
  confirm: vi.fn(),
}))

vi.mock('@/api/stageEfforts', () => ({
  fetchStageEfforts: mocks.fetchStageEfforts,
  removeStageHuman: mocks.removeStageHuman,
  assignStageMembers: mocks.assignStageMembers,
  updateStageHuman: mocks.updateStageHuman,
}))

vi.mock('element-plus', async () => {
  const actual = await vi.importActual<typeof import('element-plus')>('element-plus')
  return {
    ...actual,
    ElMessage: {
      success: mocks.success,
      warning: mocks.warning,
      error: mocks.error,
    },
    ElMessageBox: { confirm: mocks.confirm },
  }
})

import StageEffortSection from './StageEffortSection.vue'

const stubs = {
  'el-button': {
    name: 'ElButton',
    inheritAttrs: false,
    props: ['disabled', 'loading'],
    emits: ['click'],
    template:
      '<button :disabled="disabled || loading" v-bind="$attrs" @click="$emit(\'click\')"><slot /></button>',
  },
  // 弹窗有独立 spec，这里仅保留占位并暴露 props / 事件。
  StageAssignDialog: {
    name: 'StageAssignDialog',
    props: ['modelValue', 'itemKey', 'stage', 'stageLabel', 'members', 'existingUserIds'],
    emits: ['update:modelValue', 'assigned'],
    template: '<div data-test="assign-stub" />',
  },
  StageEffortDialog: {
    name: 'StageEffortDialog',
    props: ['modelValue', 'itemKey', 'stage', 'stageLabel', 'record'],
    emits: ['update:modelValue', 'saved', 'conflict'],
    template: '<div data-test="edit-stub" />',
  },
}

const members: MemberResponse[] = [
  { userId: 'u1', username: 'zhang', displayName: '张三', role: 'MEMBER', joinedAt: '' },
  { userId: 'u2', username: 'zhao', displayName: '赵六', role: 'MEMBER', joinedAt: '' },
  { userId: 'u3', username: 'wang', displayName: '王五', role: 'MEMBER', joinedAt: '' },
  { userId: 'u4', username: 'li', displayName: '李四', role: 'MEMBER', joinedAt: '' },
]

function total(overrides: Partial<StageEffortTotal> = {}): StageEffortTotal {
  return {
    estimatedHours: null,
    actualHours: null,
    missingEstimateCount: 0,
    missingActualCount: 0,
    ...overrides,
  }
}

function rec(overrides: Partial<StageEffortRecord> = {}): StageEffortRecord {
  return {
    id: '1',
    assigneeType: 'HUMAN',
    userId: 'u1',
    userName: '张三',
    executorName: null,
    baseEstimatedHours: 10,
    bufferHours: 3,
    estimatedHours: 13,
    actualHours: 14,
    source: 'MANUAL',
    aiJobId: null,
    note: null,
    // 与后端一致：editable 由服务端按当前用户计算；管理 / 本人入口由前端权限再兜底。
    editable: false,
    version: '1',
    createdAt: '2026-12-01T00:00:00Z',
    updatedAt: '2026-12-02T00:00:00Z',
    ...overrides,
  }
}

function stage(
  key: StageKey,
  label: string,
  records: StageEffortRecord[],
  overrides: Partial<StageEffortStage> = {},
): StageEffortStage {
  return {
    stage: key,
    label,
    records,
    totals: total(),
    humanTotals: total(),
    aiTotals: total(),
    ...overrides,
  }
}

/**
 * 7 阶段样例：
 * - 需求评审：张三 13/14（实际超出 1 小时）
 * - 开发：王五 6/未填 + AI 10/9；开发统计工时（含自测）20/15
 * - 自测：李四 4/6（实际超出 2 小时）
 * - 联调：赵六 已指派未填写
 * - 质量检验 / 产品验收：空
 * 顶层合计预估 33，实际 29；人工 23/20；AI 10/9；缺预估 1，缺实际 2。
 */
function makeResponse(): StageEffortResponse {
  const zhang = rec()
  const ai = rec({
    id: '2',
    assigneeType: 'AI',
    source: 'AI_AUTO',
    userId: null,
    userName: null,
    executorName: 'steadtrack-runner',
    aiJobId: '900',
    baseEstimatedHours: 8,
    bufferHours: 2,
    estimatedHours: 10,
    actualHours: 9,
    editable: false,
  })
  const wang = rec({
    id: '3',
    userId: 'u3',
    userName: '王五',
    baseEstimatedHours: 5,
    bufferHours: 1,
    estimatedHours: 6,
    actualHours: null,
  })
  const li = rec({
    id: '4',
    userId: 'u4',
    userName: '李四',
    baseEstimatedHours: 3,
    bufferHours: 1,
    estimatedHours: 4,
    actualHours: 6,
    note: '自测回归',
  })
  const zhao = rec({
    id: '5',
    userId: 'u2',
    userName: '赵六',
    baseEstimatedHours: null,
    bufferHours: null,
    estimatedHours: null,
    actualHours: null,
  })

  return {
    itemKey: 'PAY-12',
    stages: [
      stage('REQUIREMENT_REVIEW', '需求评审', [zhang], {
        totals: total({ estimatedHours: 13, actualHours: 14 }),
        humanTotals: total({ estimatedHours: 13, actualHours: 14 }),
      }),
      stage('REQUIREMENT_ANALYSIS', '需求系分', []),
      stage('DEVELOPMENT', '开发', [wang, ai], {
        rollupIncludes: ['SELF_TEST'],
        totals: total({ estimatedHours: 16, actualHours: 9, missingActualCount: 1 }),
        humanTotals: total({ estimatedHours: 6, actualHours: null, missingActualCount: 1 }),
        aiTotals: total({ estimatedHours: 10, actualHours: 9 }),
        effectiveTotals: total({
          estimatedHours: 20,
          actualHours: 15,
          missingActualCount: 1,
        }),
      }),
      stage('SELF_TEST', '自测', [li], {
        rolledInto: 'DEVELOPMENT',
        totals: total({ estimatedHours: 4, actualHours: 6 }),
        humanTotals: total({ estimatedHours: 4, actualHours: 6 }),
      }),
      stage('INTEGRATION_TEST', '联调', [zhao], {
        totals: total({ missingEstimateCount: 1, missingActualCount: 1 }),
        humanTotals: total({ missingEstimateCount: 1, missingActualCount: 1 }),
      }),
      stage('QUALITY_CHECK', '质量检验', []),
      stage('PRODUCT_ACCEPTANCE', '产品验收', []),
    ],
    totals: {
      estimatedHours: 33,
      actualHours: 29,
      missingEstimateCount: 1,
      missingActualCount: 2,
      developmentEffectiveTotals: total({
        estimatedHours: 20,
        actualHours: 15,
        missingActualCount: 1,
      }),
      humanTotals: total({
        estimatedHours: 23,
        actualHours: 20,
        missingEstimateCount: 1,
        missingActualCount: 2,
      }),
      aiTotals: total({ estimatedHours: 10, actualHours: 9 }),
    },
  }
}

function mountSection(props: Record<string, unknown> = {}): ReturnType<typeof mount> {
  const queryClient = new QueryClient({
    defaultOptions: { queries: { retry: false }, mutations: { retry: false } },
  })
  return mount(StageEffortSection, {
    props: {
      itemKey: 'PAY-12',
      projectKey: 'PAY',
      role: 'OWNER',
      userId: 'admin',
      systemAdmin: false,
      itemAssigneeId: 'u1',
      members,
      projectArchived: false,
      deleted: false,
      ...props,
    },
    global: {
      plugins: [[VueQueryPlugin, { queryClient }]],
      stubs,
    },
  })
}

async function settle(): Promise<void> {
  await flushPromises()
  await nextTick()
}

function group(wrapper: ReturnType<typeof mount>, key: StageKey) {
  const found = wrapper.find(`[data-test="stage-group"][data-stage="${key}"]`)
  if (!found.exists()) {
    throw new Error(`stage group ${key} not found`)
  }
  return found
}

function rowsOf(stageGroup: ReturnType<ReturnType<typeof mount>['find']>) {
  const records = stageGroup.find('.stage-records')
  return records.exists() ? records.findAll('[data-test="stage-record"]') : []
}

describe('StageEffortSection', () => {
  beforeEach(() => {
    mocks.fetchStageEfforts.mockReset()
    mocks.removeStageHuman.mockReset()
    mocks.assignStageMembers.mockReset()
    mocks.updateStageHuman.mockReset()
    mocks.success.mockReset()
    mocks.error.mockReset()
    mocks.warning.mockReset()
    mocks.confirm.mockReset()
    mocks.fetchStageEfforts.mockResolvedValue(makeResponse())
    mocks.removeStageHuman.mockResolvedValue(undefined)
    mocks.confirm.mockResolvedValue(true)
  })

  it('混合展示人工 + AI、各口径合计、自测嵌套在开发下与提示文案', async () => {
    const wrapper = mountSection()
    await settle()

    expect(mocks.fetchStageEfforts).toHaveBeenCalledWith('PAY-12')
    expect(wrapper.find('[data-test="stage-effort-section"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="stage-rollup-hint"]').text()).toBe(STAGE_ROLLUP_HINT)
    expect(wrapper.find('[data-test="stage-filled-summary"]').text()).toBe(
      '已填预估 4 条 / 已填实际 3 条',
    )
    expect(wrapper.find('[data-test="stage-top-missing"]').text()).toBe(
      '1 条记录未填预估 / 2 条记录未填实际',
    )
    expect(wrapper.find('[data-test="stage-top-over"]').exists()).toBe(false)

    const top = wrapper.find('[data-test="stage-top-summary"]').text()
    expect(top).toMatch(/总预估 33 小时 \/ 总实际\s+29 小时/)
    expect(top).toMatch(/人工合计：预估 23 小时 \/ 实际\s+20 小时/)
    expect(top).toMatch(/AI 合计：预估 10 小时 \/ 实际\s+9 小时/)

    // 7 个阶段全部渲染；自测卡片位于开发卡片内部（缩进嵌套）。
    expect(wrapper.findAll('[data-test="stage-group"]')).toHaveLength(7)
    const dev = group(wrapper, 'DEVELOPMENT')
    const selfTest = group(wrapper, 'SELF_TEST')
    expect(dev.find('[data-test="stage-nested"]').exists()).toBe(true)
    expect(dev.find('[data-test="stage-nested"]').find('[data-stage="SELF_TEST"]').exists()).toBe(
      true,
    )
    expect(dev.find('[data-test="stage-label"]').text()).toBe('开发（含自测）')
    expect(selfTest.find('[data-test="stage-rollup-tag"]').text()).toBe('计入开发工时')
    expect(dev.find('[data-test="stage-effective-totals"]').text()).toMatch(
      /开发统计工时（开发 \+ 自测）：预估\s+20 小时 \/ 实际\s+15 小时/,
    )

    // 开发阶段同时存在人工与 AI 记录，AI 只读且给出任务链接。
    const devRows = rowsOf(dev)
    expect(devRows).toHaveLength(2)
    const humanRow = devRows.find((row) => row.attributes('data-assignee-type') === 'HUMAN')
    const aiRow = devRows.find((row) => row.attributes('data-assignee-type') === 'AI')
    if (!humanRow || !aiRow) {
      throw new Error('mixed rows not found')
    }
    expect(humanRow.find('[data-test="stage-mode-badge"]').text()).toBe('人工完成')
    expect(humanRow.find('[data-test="stage-executor"]').text()).toBe('王五')
    expect(humanRow.find('[data-test="stage-edit"]').exists()).toBe(true)
    expect(humanRow.find('[data-test="stage-remove"]').exists()).toBe(true)

    expect(aiRow.find('[data-test="stage-mode-badge"]').text()).toBe('AI 完成')
    expect(aiRow.find('[data-test="stage-executor"]').text()).toBe(
      'AI · steadtrack-runner（任务 #900）',
    )
    expect(aiRow.find('[data-test="stage-ai-auto"]').attributes('title')).toBe(AI_AUTO_TOOLTIP)
    expect(aiRow.find('[data-test="stage-edit"]').exists()).toBe(false)
    expect(aiRow.find('[data-test="stage-remove"]').exists()).toBe(false)
    expect(aiRow.find('[data-test="stage-ai-job-link"]').attributes('href')).toBe(
      '/projects/PAY/ai-jobs/900',
    )
    expect(aiRow.find('[data-test="stage-ai-job-link"]').text()).toBe('查看任务')

    // 阶段小计与人工/AI 拆分均来自服务端 totals；开发卡片内含嵌套自测卡片，
    // DOM 顺序上自测小计先出现，开发自身小计为最后一个。
    const devTotals = dev.findAll('[data-test="stage-totals"]').at(-1)?.text() ?? ''
    expect(devTotals).toMatch(/人工小计：预估 6 小时 \/ 实际\s+—/)
    expect(devTotals).toMatch(/AI 小计：预估 10 小时 \/ 实际\s+9 小时/)
    expect(devTotals).toMatch(/阶段合计：预估 16 小时 \/ 实际\s+9 小时/)
    expect(dev.find('[data-test="stage-missing"]').text()).toBe('0 条记录未填预估 / 1 条记录未填实际')

    // 自测记录：基础/缓冲说明 + 超出预估标签 + 备注。
    const selfRow = rowsOf(selfTest)[0]
    if (!selfRow) {
      throw new Error('self test row not found')
    }
    expect(selfRow.find('[data-test="stage-base-buffer"]').text()).toBe('基础 3 小时 + 缓冲 1 小时')
    expect(selfRow.find('[data-test="stage-buffer-note"]').text()).toBe('含缓冲 1 小时')
    expect(selfRow.find('[data-test="stage-over-tag"]').text()).toBe('超出预估 2 小时')
    expect(selfRow.text()).toContain('备注：自测回归')

    // 已指派未填写与空阶段不伪造为 0。
    const integrationRow = rowsOf(group(wrapper, 'INTEGRATION_TEST'))[0]
    if (!integrationRow) {
      throw new Error('unfilled row not found')
    }
    expect(integrationRow.find('[data-test="stage-unfilled"]').text()).toBe('已指派，未填写')
    expect(integrationRow.find('[data-test="stage-estimated"]').text()).toBe('—')
    expect(integrationRow.find('[data-test="stage-actual"]').text()).toBe('—')
    expect(group(wrapper, 'QUALITY_CHECK').find('[data-test="stage-empty"]').text()).toBe(
      '未分配 / 未填写',
    )
    expect(group(wrapper, 'QUALITY_CHECK').find('[data-test="stage-edit"]').exists()).toBe(false)
  })

  it('管理员可打开指派弹窗并带入当前阶段已有成员；可打开编辑弹窗', async () => {
    const wrapper = mountSection()
    await settle()

    const dev = group(wrapper, 'DEVELOPMENT')
    // 开发与其嵌套的自测各有一个指派按钮；DOM 顺序第一个属于开发。
    expect(dev.findAll('[data-test="stage-assign"]')).toHaveLength(2)
    expect(wrapper.findAll('[data-test="stage-assign"]')).toHaveLength(7)
    await dev.find('[data-test="stage-assign"]').trigger('click')
    await settle()

    const assignStub = wrapper.findComponent({ name: 'StageAssignDialog' })
    expect(assignStub.exists()).toBe(true)
    expect(assignStub.props()).toMatchObject({
      modelValue: true,
      itemKey: 'PAY-12',
      stage: 'DEVELOPMENT',
      stageLabel: '开发',
      existingUserIds: ['u3'],
    })
    expect(assignStub.props('members')).toHaveLength(4)

    const humanRow = rowsOf(dev).find((row) => row.attributes('data-assignee-type') === 'HUMAN')
    if (!humanRow) {
      throw new Error('human row not found')
    }
    await humanRow.find('[data-test="stage-edit"]').trigger('click')
    await settle()

    const editStub = wrapper.findComponent({ name: 'StageEffortDialog' })
    expect(editStub.exists()).toBe(true)
    expect(editStub.props()).toMatchObject({
      modelValue: true,
      itemKey: 'PAY-12',
      stage: 'DEVELOPMENT',
      stageLabel: '开发',
      record: { id: '3', userId: 'u3' },
    })
  })

  it('被指派的普通成员仅本人记录出现编辑入口（自测入口同样生效），无指派 / 移除', async () => {
    const response = makeResponse()
    // 模拟后端 editable=false：前端仍需凭 userId 命中本人，保留自编辑入口。
    for (const item of response.stages) {
      for (const record of item.records) {
        record.editable = false
      }
    }
    mocks.fetchStageEfforts.mockResolvedValue(response)

    const wrapper = mountSection({
      role: 'MEMBER',
      userId: 'u3',
      itemAssigneeId: 'u1',
      systemAdmin: false,
    })
    await settle()

    expect(wrapper.find('[data-test="stage-effort-readonly-hint"]').text()).toContain(
      '仅管理员、需求负责人或本阶段被指派人可编辑工时',
    )
    expect(wrapper.findAll('[data-test="stage-assign"]')).toHaveLength(0)
    expect(wrapper.findAll('[data-test="stage-remove"]')).toHaveLength(0)
    expect(wrapper.findAll('[data-test="stage-edit"]')).toHaveLength(1)

    const dev = group(wrapper, 'DEVELOPMENT')
    const humanRow = rowsOf(dev).find((row) => row.attributes('data-assignee-type') === 'HUMAN')
    expect(humanRow?.find('[data-test="stage-edit"]').exists()).toBe(true)
    await humanRow?.find('[data-test="stage-edit"]').trigger('click')
    await settle()
    expect(wrapper.findComponent({ name: 'StageEffortDialog' }).props('record')).toMatchObject({
      userId: 'u3',
    })

    // 编辑弹窗（会触发 8006 冲突）后刷新会重新拉取阶段工时。
    const callsBefore = mocks.fetchStageEfforts.mock.calls.length
    wrapper.findComponent({ name: 'StageEffortDialog' }).vm.$emit('conflict', {
      itemKey: 'PAY-12',
      stage: 'DEVELOPMENT',
      userId: 'u3',
      yourVersion: 1,
      currentVersion: 2,
      lastModifiedAt: '',
    })
    await settle()
    expect(mocks.fetchStageEfforts.mock.calls.length).toBeGreaterThan(callsBefore)
  })

  it('需求负责人（非管理员）拥有管理入口', async () => {
    const wrapper = mountSection({
      role: 'MEMBER',
      userId: 'u1',
      itemAssigneeId: 'u1',
      systemAdmin: false,
    })
    await settle()

    expect(wrapper.findAll('[data-test="stage-assign"]')).toHaveLength(7)
    expect(wrapper.find('[data-test="stage-effort-readonly-hint"]').exists()).toBe(false)
    expect(wrapper.findAll('[data-test="stage-remove"]').length).toBeGreaterThan(0)
  })

  it('只读成员与 VIEWER 无任何编辑入口，并展示权限提示', async () => {
    const viewer = mountSection({ role: 'VIEWER', userId: 'u9', itemAssigneeId: 'u1' })
    await settle()
    expect(viewer.findAll('[data-test="stage-assign"]')).toHaveLength(0)
    expect(viewer.findAll('[data-test="stage-edit"]')).toHaveLength(0)
    expect(viewer.findAll('[data-test="stage-remove"]')).toHaveLength(0)
    expect(viewer.find('[data-test="stage-effort-readonly-hint"]').text()).toContain(
      '仅管理员、需求负责人或本阶段被指派人可编辑工时',
    )

    const member = mountSection({
      role: 'MEMBER',
      userId: 'u9',
      itemAssigneeId: 'u1',
      systemAdmin: false,
    })
    await settle()
    expect(member.findAll('[data-test="stage-edit"]')).toHaveLength(0)
    expect(member.findAll('[data-test="stage-remove"]')).toHaveLength(0)
  })

  it('项目归档 / 需求删除时只读：隐藏操作并提示原因', async () => {
    const archived = mountSection({ role: 'OWNER', projectArchived: true })
    await settle()
    expect(archived.findAll('[data-test="stage-assign"]')).toHaveLength(0)
    expect(archived.findAll('[data-test="stage-edit"]')).toHaveLength(0)
    expect(archived.findAll('[data-test="stage-remove"]')).toHaveLength(0)
    expect(archived.find('[data-test="stage-effort-readonly-hint"]').text()).toBe(
      '项目已归档，阶段工时与指派只读。',
    )

    const deleted = mountSection({ role: 'OWNER', deleted: true })
    await settle()
    expect(deleted.findAll('[data-test="stage-assign"]')).toHaveLength(0)
    expect(deleted.findAll('[data-test="stage-edit"]')).toHaveLength(0)
    expect(deleted.findAll('[data-test="stage-remove"]')).toHaveLength(0)
    expect(deleted.find('[data-test="stage-effort-readonly-hint"]').text()).toBe(
      '需求已删除，阶段工时只读保留，恢复后可继续编辑。',
    )
  })

  it('移除前二次确认；确认后调用接口、提示成功并刷新；取消不调用', async () => {
    const wrapper = mountSection()
    await settle()
    const dev = group(wrapper, 'DEVELOPMENT')
    const humanRow = rowsOf(dev).find((row) => row.attributes('data-assignee-type') === 'HUMAN')
    if (!humanRow) {
      throw new Error('human row not found')
    }

    mocks.confirm.mockRejectedValueOnce('cancel')
    await humanRow.find('[data-test="stage-remove"]').trigger('click')
    await settle()
    expect(mocks.confirm).toHaveBeenCalledTimes(1)
    expect(mocks.removeStageHuman).not.toHaveBeenCalled()

    await humanRow.find('[data-test="stage-remove"]').trigger('click')
    await settle()

    expect(mocks.confirm).toHaveBeenLastCalledWith(
      expect.stringContaining('确认将「王五」从「开发」阶段移除'),
      '移除阶段成员',
      expect.objectContaining({ confirmButtonText: '确认移除', cancelButtonText: '取消' }),
    )
    expect(mocks.removeStageHuman).toHaveBeenCalledWith('PAY-12', 'DEVELOPMENT', 'u3')
    expect(mocks.success).toHaveBeenCalledWith('已移除阶段成员')
    // 初始加载 1 次 + 失效刷新（可能因详情前缀失效触发多次）。
    expect(mocks.fetchStageEfforts.mock.calls.length).toBeGreaterThanOrEqual(2)
  })

  it('移除失败展示接口错误提示，不误报成功', async () => {
    mocks.removeStageHuman.mockRejectedValue(
      new ApiError({ code: 4002, message: 'deleted', status: 404 }),
    )
    const wrapper = mountSection()
    await settle()
    const humanRow = rowsOf(group(wrapper, 'DEVELOPMENT')).find(
      (row) => row.attributes('data-assignee-type') === 'HUMAN',
    )
    if (!humanRow) {
      throw new Error('human row not found')
    }

    await humanRow.find('[data-test="stage-remove"]').trigger('click')
    await settle()

    expect(mocks.error).toHaveBeenCalledWith('需求已删除，阶段工时只读保留。')
    expect(mocks.success).not.toHaveBeenCalled()
  })

  it('顶层缺少预估 / 实际超出预估时展示警告，不阻塞展示', async () => {
    const response = makeResponse()
    response.totals.estimatedHours = 10
    response.totals.actualHours = 12
    response.totals.missingEstimateCount = 2
    response.totals.missingActualCount = 1
    mocks.fetchStageEfforts.mockResolvedValue(response)

    const wrapper = mountSection()
    await settle()

    expect(wrapper.find('[data-test="stage-top-missing"]').text()).toBe(
      '2 条记录未填预估 / 1 条记录未填实际',
    )
    expect(wrapper.find('[data-test="stage-top-over"]').text()).toBe(
      '实际合计超出预估合计 2 小时',
    )
    // 警告只做提示，阶段卡片仍完整渲染。
    expect(wrapper.findAll('[data-test="stage-group"]')).toHaveLength(7)
  })

  it('加载失败仅影响本卡片，可重试恢复', async () => {
    mocks.fetchStageEfforts.mockRejectedValueOnce(
      new ApiError({ code: 8001, message: 'unsupported', status: 400 }),
    )
    const wrapper = mountSection()
    await settle()

    expect(wrapper.find('[data-test="stage-effort-error"]').text()).toContain(
      '阶段工时加载失败：当前工作项类型不支持阶段工时',
    )
    expect(wrapper.find('[data-test="stage-groups"]').exists()).toBe(false)

    await wrapper.find('[data-test="stage-effort-retry"]').trigger('click')
    await settle()
    expect(wrapper.find('[data-test="stage-groups"]').exists()).toBe(true)
    expect(mocks.fetchStageEfforts.mock.calls.length).toBeGreaterThanOrEqual(2)
  })
})
