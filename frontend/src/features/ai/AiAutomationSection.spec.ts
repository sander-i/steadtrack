// SPDX-License-Identifier: MIT
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
/* eslint-disable vue/one-component-per-file -- 测试用的 Element Plus / 子组件最小 stub */
import { flushPromises, mount } from '@vue/test-utils'
import { defineComponent, h, nextTick } from 'vue'
import { QueryClient, VueQueryPlugin } from '@tanstack/vue-query'
import { ApiError } from '@/api/types'
import { makeEffective, makeItemConfig, makeItemOverride, makeJob, makePrecheck } from './aiTestFixtures'
import type { AiJob } from '@/api/ai'
import { aiKeys } from '@/features/ai/aiQueryKeys'

const mocks = vi.hoisted(() => ({
  fetchItemAiConfig: vi.fn(),
  updateItemAiConfig: vi.fn(),
  listAiJobs: vi.fn(),
  fetchAiJob: vi.fn(),
  cancelAiJob: vi.fn(),
  retryAiJob: vi.fn(),
  takeoverAiJob: vi.fn(),
  approveAiRelease: vi.fn(),
  prompt: vi.fn(),
  success: vi.fn(),
  error: vi.fn(),
  warning: vi.fn(),
}))

vi.mock('@/api/ai', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@/api/ai')>()
  return {
    ...actual,
    fetchItemAiConfig: mocks.fetchItemAiConfig,
    updateItemAiConfig: mocks.updateItemAiConfig,
    listAiJobs: mocks.listAiJobs,
    fetchAiJob: mocks.fetchAiJob,
    cancelAiJob: mocks.cancelAiJob,
    retryAiJob: mocks.retryAiJob,
    takeoverAiJob: mocks.takeoverAiJob,
    approveAiRelease: mocks.approveAiRelease,
  }
})

vi.mock('element-plus', async () => {
  const actual = await vi.importActual<typeof import('element-plus')>('element-plus')
  return {
    ...actual,
    ElMessage: {
      success: mocks.success,
      error: mocks.error,
      warning: mocks.warning,
    },
    ElMessageBox: { prompt: mocks.prompt, confirm: vi.fn() },
  }
})

import AiAutomationSection from './AiAutomationSection.vue'

const TriggerDialogStub = defineComponent({
  name: 'AiTriggerDialog',
  props: {
    modelValue: { type: Boolean, default: false },
    itemKey: { type: String, default: '' },
    itemType: { type: String, default: '' },
    config: { type: Object, default: null },
    initialStage: { type: String, default: null },
  },
  emits: ['update:modelValue', 'triggered'],
  setup(props) {
    return () =>
      props.modelValue
        ? h('div', { 'data-test': 'ai-trigger-dialog-stub' }, [
            h('span', { 'data-test': 'ai-trigger-dialog-stage' }, String(props.initialStage ?? '')),
          ])
        : null
  },
})

const OverrideDrawerStub = defineComponent({
  name: 'AiOverrideDrawer',
  props: {
    modelValue: { type: Boolean, default: false },
    itemKey: { type: String, default: '' },
    config: { type: Object, default: null },
  },
  emits: ['update:modelValue', 'updated', 'reload'],
  setup(props) {
    return () =>
      props.modelValue
        ? h('div', { 'data-test': 'ai-override-drawer-stub' })
        : null
  },
})

const stubs = {
  'el-button': {
    props: ['disabled', 'loading', 'type', 'size', 'title'],
    emits: ['click'],
    template:
      '<button :disabled="disabled" :data-title="title" @click="$emit(\'click\')"><slot /></button>',
  },
  'el-tag': {
    props: ['type', 'size'],
    template: '<span class="el-tag"><slot /></span>',
  },
  'el-alert': {
    props: ['title', 'type', 'description'],
    template: '<div class="el-alert">{{ title }} {{ description }}<slot /></div>',
  },
  'el-skeleton': { template: '<div class="el-skeleton" />' },
  AiTriggerDialog: TriggerDialogStub,
  AiOverrideDrawer: OverrideDrawerStub,
}

async function settle(): Promise<void> {
  await flushPromises()
  await nextTick()
  await flushPromises()
}

function mountSection(
  props: Record<string, unknown> = {},
  queryClient?: QueryClient,
) {
  const client =
    queryClient ??
    new QueryClient({
      defaultOptions: { queries: { retry: false, gcTime: Infinity }, mutations: { retry: false } },
    })
  return mount(AiAutomationSection, {
    props: {
      itemKey: 'PAY-12',
      itemType: 'REQUIREMENT',
      itemStateCategory: 'doing',
      ...props,
    },
    global: {
      plugins: [[VueQueryPlugin, { queryClient: client }]],
      stubs,
    },
  })
}

const runningJob = (overrides: Partial<AiJob> = {}): AiJob =>
  makeJob({
    id: '201',
    stage: 'CODING',
    stageLabel: 'AI 开发',
    status: 'RUNNING',
    active: true,
    canCancel: true,
    canRetry: true,
    canTakeover: true,
    canApproveRelease: true,
    startedAt: '2026-12-18T02:00:00Z',
    leaseOwner: 'runner-1',
    ...overrides,
  })

describe('AiAutomationSection', () => {
  beforeEach(() => {
    Object.values(mocks).forEach((fn) => fn.mockReset())
    mocks.fetchItemAiConfig.mockResolvedValue(makeItemConfig())
    mocks.updateItemAiConfig.mockResolvedValue(makeItemConfig())
    mocks.listAiJobs.mockResolvedValue({ list: [], total: 0, page: 1, size: 50 })
    mocks.fetchAiJob.mockResolvedValue(makeJob())
    mocks.cancelAiJob.mockResolvedValue(makeJob())
    mocks.retryAiJob.mockResolvedValue(makeJob())
    mocks.takeoverAiJob.mockResolvedValue(makeJob())
    mocks.approveAiRelease.mockResolvedValue(makeJob())
    mocks.prompt.mockResolvedValue({ value: ' 测试原因 ' })
  })

  afterEach(() => {
    vi.useRealTimers()
  })

  it('TASK 类型：展示「当前类型不支持 AI 自动化」，不拉任务也不显示操作按钮', async () => {
    mocks.fetchItemAiConfig.mockResolvedValue(makeItemConfig({ itemType: 'TASK' }))
    const wrapper = mountSection({ itemType: 'TASK' })
    await settle()

    expect(wrapper.find('[data-test="ai-task-unsupported"]').text()).toBe(
      '当前类型不支持 AI 自动化',
    )
    expect(wrapper.find('[data-test="ai-start-trigger"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="ai-open-override"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="ai-stage-actions"]').exists()).toBe(false)
    expect(mocks.listAiJobs).not.toHaveBeenCalled()
    expect(mocks.fetchAiJob).not.toHaveBeenCalled()
  })

  it('只读角色：展示只读提示，无触发 / 覆盖 / 分阶段 / 任务操作按钮', async () => {
    const job = runningJob({ status: 'WAITING_APPROVAL', stage: 'RELEASE', stageLabel: 'AI 发布' })
    mocks.fetchItemAiConfig.mockResolvedValue(
      makeItemConfig({ canManage: false, activeJob: job, latestByStage: { RELEASE: job } }),
    )
    mocks.listAiJobs.mockResolvedValue({ list: [job], total: 1, page: 1, size: 50 })
    mocks.fetchAiJob.mockResolvedValue(job)
    const wrapper = mountSection()
    await settle()

    expect(wrapper.find('[data-test="ai-readonly-hint"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="ai-start-trigger"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="ai-open-override"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="ai-stage-actions"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="ai-job-actions"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="ai-waiting-approval"]').text()).toContain('历史 AI 发布确认阶段')
    expect(wrapper.find('[data-test="ai-waiting-release-link"]').attributes('href')).toBe(
      '/projects/PAY/releases',
    )
    expect(wrapper.find('[data-test="ai-job-status"]').text()).toBe('等待发布确认')
  })

  it('featureEnabled=false 时整区静默隐藏且不拉任务', async () => {
    mocks.fetchItemAiConfig.mockResolvedValue(makeItemConfig({ featureEnabled: false }))
    const wrapper = mountSection()
    await settle()

    expect(wrapper.find('[data-test="ai-automation-section"]').exists()).toBe(false)
    expect(mocks.listAiJobs).not.toHaveBeenCalled()
  })

  it('7001 时整区静默隐藏，不显示错误', async () => {
    mocks.fetchItemAiConfig.mockRejectedValue(new ApiError({ code: 7001, message: 'disabled' }))
    const wrapper = mountSection()
    await settle()

    expect(wrapper.find('[data-test="ai-automation-section"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="ai-section-load-error"]').exists()).toBe(false)
    expect(mocks.listAiJobs).not.toHaveBeenCalled()
  })

  it('加载失败展示错误，可重试加载', async () => {
    mocks.fetchItemAiConfig
      .mockRejectedValueOnce(new ApiError({ code: 500, message: '服务不可用' }))
      .mockResolvedValueOnce(makeItemConfig())
    const wrapper = mountSection()
    await settle()

    expect(wrapper.find('[data-test="ai-section-load-error"]').exists()).toBe(true)
    await wrapper.find('[data-test="ai-section-retry"]').trigger('click')
    await settle()
    expect(mocks.fetchItemAiConfig).toHaveBeenCalledTimes(2)
    expect(wrapper.find('[data-test="ai-automation-section"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="ai-effective-source"]').text()).toBe('继承项目默认')
  })

  it('有效 BLOCK 预检：逐条展示阻断原因并禁用触发；失效 BLOCK 不阻断', async () => {
    const blocked = makePrecheck({
      result: 'BLOCK',
      checks: [
        { ruleKey: 'ok', status: 'PASS', message: '类型允许', evidence: {} },
        { ruleKey: 'risk', status: 'BLOCK', message: '命中高风险关键词：支付', evidence: {} },
      ],
    })
    mocks.fetchItemAiConfig.mockResolvedValue(makeItemConfig({ latestPrecheck: blocked }))
    const wrapper = mountSection()
    await settle()

    expect(wrapper.findAll('[data-test="ai-precheck-check"]')).toHaveLength(2)
    expect(wrapper.find('[data-test="ai-precheck-check"][data-status="BLOCK"]').text()).toContain(
      '命中高风险关键词：支付',
    )
    expect(wrapper.find('[data-test="ai-start-trigger"]').attributes('disabled')).toBeDefined()
    expect(wrapper.find('[data-test="ai-trigger-disabled-reason"]').text()).toContain(
      'AI 预检未通过：命中高风险关键词：支付',
    )
    wrapper.unmount()

    mocks.fetchItemAiConfig.mockResolvedValue(
      makeItemConfig({ latestPrecheck: { ...blocked, stale: true } }),
    )
    const staleWrapper = mountSection()
    await settle()
    expect(staleWrapper.find('[data-test="ai-precheck-stale"]').exists()).toBe(true)
    expect(staleWrapper.find('[data-test="ai-start-trigger"]').attributes('disabled')).toBeUndefined()
    expect(staleWrapper.find('[data-test="ai-trigger-disabled-reason"]').exists()).toBe(false)
  })

  it('归档项目：触发、分阶段、覆盖与任务操作全部禁用并说明原因', async () => {
    const job = runningJob()
    mocks.fetchItemAiConfig.mockResolvedValue(makeItemConfig({ activeJob: job }))
    mocks.listAiJobs.mockResolvedValue({ list: [job], total: 1, page: 1, size: 50 })
    mocks.fetchAiJob.mockResolvedValue(job)
    const wrapper = mountSection({ projectArchived: true })
    await settle()

    expect(wrapper.find('[data-test="ai-start-trigger"]').attributes('disabled')).toBeDefined()
    expect(wrapper.find('[data-test="ai-open-override"]').attributes('disabled')).toBeDefined()
    expect(wrapper.find('[data-test="ai-trigger-disabled-reason"]').text()).toContain(
      '项目已归档，无法触发 AI 自动化',
    )
    expect(wrapper.find('[data-test="ai-stage-trigger-CODING"]').attributes('disabled')).toBeDefined()
    expect(wrapper.find('[data-test="ai-job-cancel"]').attributes('disabled')).toBeDefined()
    expect(wrapper.find('[data-test="ai-job-disabled-reason"]').text()).toBe(
      '项目已归档，无法执行该操作',
    )
  })

  it('工作项终态：触发与重试被禁用；取消仍可用', async () => {
    const job = runningJob({ status: 'WAITING_HUMAN' })
    mocks.fetchItemAiConfig.mockResolvedValue(
      makeItemConfig({ activeJob: job, latestByStage: { CODING: job } }),
    )
    mocks.listAiJobs.mockResolvedValue({ list: [job], total: 1, page: 1, size: 50 })
    mocks.fetchAiJob.mockResolvedValue(job)
    const wrapper = mountSection({ itemStateCategory: 'done' })
    await settle()

    expect(wrapper.find('[data-test="ai-start-trigger"]').attributes('disabled')).toBeDefined()
    expect(wrapper.find('[data-test="ai-trigger-disabled-reason"]').text()).toContain(
      '工作项已处于终态',
    )
    expect(wrapper.find('[data-test="ai-job-retry"]').attributes('disabled')).toBeDefined()
    expect(wrapper.find('[data-test="ai-job-disabled-reason"]').text()).toBe(
      '工作项已处于终态，无法重试 AI 任务',
    )
    expect(wrapper.find('[data-test="ai-job-cancel"]').attributes('disabled')).toBeUndefined()
    expect(wrapper.find('[data-test="ai-waiting-human"]').exists()).toBe(true)
  })

  it('点击「开始 AI 流程」打开触发弹窗；触发成功刷新查询、通知父组件并提示', async () => {
    mocks.fetchItemAiConfig.mockResolvedValue(makeItemConfig({ latestPrecheck: makePrecheck() }))
    const wrapper = mountSection()
    await settle()

    const start = wrapper.find('[data-test="ai-start-trigger"]')
    expect(start.attributes('disabled')).toBeUndefined()
    await start.trigger('click')
    await settle()

    const dialog = wrapper.findComponent(TriggerDialogStub)
    expect(dialog.props('modelValue')).toBe(true)
    expect(dialog.props('initialStage')).toBeNull()
    expect(dialog.props('itemKey')).toBe('PAY-12')

    const created = makeJob({ id: '301', stage: 'CODING', stageLabel: 'AI 开发' })
    dialog.vm.$emit('triggered', created)
    await settle()

    expect(mocks.success).toHaveBeenCalledWith('已创建 AI 开发 AI 任务')
    expect(wrapper.emitted('changed')).toHaveLength(1)
    expect(mocks.fetchItemAiConfig.mock.calls.length).toBeGreaterThan(1)
    expect(mocks.listAiJobs.mock.calls.length).toBeGreaterThan(1)
  })

  it('分阶段触发按钮传入对应初始阶段', async () => {
    const wrapper = mountSection()
    await settle()

    await wrapper.find('[data-test="ai-stage-trigger-TESTING"]').trigger('click')
    await settle()
    const dialog = wrapper.findComponent(TriggerDialogStub)
    expect(dialog.props('modelValue')).toBe(true)
    expect(dialog.props('initialStage')).toBe('TESTING')
  })

  it('需求级覆盖：打开抽屉，更新后写入缓存并刷新周边；reload 触发重拉配置', async () => {
    const wrapper = mountSection()
    await settle()

    await wrapper.find('[data-test="ai-open-override"]').trigger('click')
    await settle()
    const drawer = wrapper.findComponent(OverrideDrawerStub)
    expect(drawer.props('modelValue')).toBe(true)

    const saved = makeItemConfig({
      itemOverride: makeItemOverride({ hasOverride: true, enabled: true, reason: '试点' }),
      effective: makeEffective({ source: 'ITEM_OVERRIDE' }),
    })
    drawer.vm.$emit('updated', saved)
    await settle()
    expect(wrapper.find('[data-test="ai-effective-source"]').text()).toBe('需求级覆盖')
    expect(wrapper.find('[data-test="ai-effective-summary"]').text()).toContain('需求级覆盖：试点')
    expect(wrapper.emitted('changed')).toHaveLength(1)

    const before = mocks.fetchItemAiConfig.mock.calls.length
    drawer.vm.$emit('reload')
    await settle()
    expect(mocks.fetchItemAiConfig.mock.calls.length).toBeGreaterThan(before)
  })

  it('取消 / 重试 / 人工接管：调用对应接口并刷新；已停用旧确认合并入口且分阶段触发仅含 3 个开发阶段', async () => {
    const job = runningJob({ status: 'WAITING_APPROVAL', stage: 'RELEASE', stageLabel: 'AI 发布' })
    mocks.fetchItemAiConfig.mockResolvedValue(
      makeItemConfig({ activeJob: job, latestByStage: { RELEASE: job } }),
    )
    mocks.listAiJobs.mockResolvedValue({ list: [job], total: 1, page: 1, size: 50 })
    mocks.fetchAiJob.mockResolvedValue(job)
    const wrapper = mountSection()
    await settle()

    expect(wrapper.find('[data-test="ai-waiting-approval"]').text()).toContain(
      '单任务直接合并入口已停用',
    )
    expect(wrapper.find('[data-test="ai-waiting-release-link"]').attributes('href')).toBe(
      '/projects/PAY/releases',
    )
    expect(wrapper.find('[data-test="ai-job-approve"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="ai-stage-trigger-RELEASE"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="ai-stage-trigger-CODING"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="ai-stage-trigger-TESTING"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="ai-stage-trigger-ACCEPTANCE"]').exists()).toBe(true)

    await wrapper.find('[data-test="ai-job-cancel"]').trigger('click')
    await settle()
    expect(mocks.prompt).toHaveBeenCalledTimes(1)
    expect(mocks.cancelAiJob).toHaveBeenCalledWith('201', '测试原因')
    expect(mocks.success).toHaveBeenCalledWith('已请求取消 AI 任务')

    await wrapper.find('[data-test="ai-job-retry"]').trigger('click')
    await settle()
    expect(mocks.retryAiJob).toHaveBeenCalledWith('201', {
      feedback: '测试原因',
      idempotencyKey: expect.stringMatching(/^retry-/),
    })
    expect(mocks.success).toHaveBeenCalledWith('已创建 AI 重试任务')

    await wrapper.find('[data-test="ai-job-takeover"]').trigger('click')
    await settle()
    expect(mocks.takeoverAiJob).toHaveBeenCalledWith('201', '测试原因')
    expect(mocks.success).toHaveBeenCalledWith('已人工接管 AI 任务')

    expect(mocks.approveAiRelease).not.toHaveBeenCalled()
    expect(wrapper.emitted('changed')).toHaveLength(3)
  })

  it('取消原因留空确认后传 null；取消输入弹窗则不调用接口', async () => {
    const job = runningJob()
    mocks.fetchItemAiConfig.mockResolvedValue(makeItemConfig({ activeJob: job }))
    mocks.listAiJobs.mockResolvedValue({ list: [job], total: 1, page: 1, size: 50 })
    mocks.fetchAiJob.mockResolvedValue(job)
    const wrapper = mountSection()
    await settle()

    mocks.prompt.mockRejectedValueOnce(new Error('cancel'))
    await wrapper.find('[data-test="ai-job-cancel"]').trigger('click')
    await settle()
    expect(mocks.cancelAiJob).not.toHaveBeenCalled()

    mocks.prompt.mockResolvedValueOnce({ value: '   ' })
    await wrapper.find('[data-test="ai-job-cancel"]').trigger('click')
    await settle()
    expect(mocks.cancelAiJob).toHaveBeenCalledWith('201', null)
  })

  it('任务操作 7001 时整区静默隐藏；其它错误内联展示', async () => {
    const job = runningJob()
    mocks.fetchItemAiConfig.mockResolvedValue(makeItemConfig({ activeJob: job }))
    mocks.listAiJobs.mockResolvedValue({ list: [job], total: 1, page: 1, size: 50 })
    mocks.fetchAiJob.mockResolvedValue(job)
    mocks.cancelAiJob.mockRejectedValueOnce(new ApiError({ code: 7001, message: 'disabled' }))
    const wrapper = mountSection()
    await settle()

    await wrapper.find('[data-test="ai-job-cancel"]').trigger('click')
    await settle()
    expect(wrapper.find('[data-test="ai-automation-section"]').exists()).toBe(false)
    wrapper.unmount()

    mocks.cancelAiJob.mockRejectedValueOnce(new ApiError({ code: 7008, message: 'conflict' }))
    const second = mountSection()
    await settle()
    await second.find('[data-test="ai-job-cancel"]').trigger('click')
    await settle()
    expect(second.find('[data-test="ai-action-error"]').text()).toContain(
      'AI 任务当前状态不允许该操作，请刷新后重试',
    )
  })

  it('任务列表加载失败展示错误，可重试', async () => {
    mocks.listAiJobs
      .mockRejectedValueOnce(new ApiError({ code: 7007, message: 'unavailable' }))
      .mockResolvedValueOnce({ list: [], total: 0, page: 1, size: 50 })
    const wrapper = mountSection()
    await settle()

    expect(wrapper.find('[data-test="ai-jobs-error"]').exists()).toBe(true)
    await wrapper.find('[data-test="ai-jobs-retry"]').trigger('click')
    await settle()
    expect(wrapper.find('[data-test="ai-jobs-error"]').exists()).toBe(false)
  })

  it('BUG 安全确认：展示持久化区块；保存勾选携带版本并刷新缓存、周边与触发弹窗配置', async () => {
    const initial = makeItemConfig({ itemType: 'BUG', version: '5', bugSafeConfirmed: false })
    mocks.fetchItemAiConfig.mockResolvedValue(initial)
    const queryClient = new QueryClient({
      defaultOptions: { queries: { retry: false, gcTime: Infinity }, mutations: { retry: false } },
    })
    const invalidateSpy = vi.spyOn(queryClient, 'invalidateQueries')
    const wrapper = mountSection({ itemType: 'BUG' }, queryClient)
    await settle()

    expect(wrapper.find('[data-test="ai-bug-safe-section"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="ai-bug-safe-hint"]').text()).toContain(
      '定时触发只读取这里已保存的确认状态',
    )
    expect(wrapper.find('[data-test="ai-bug-safe-hint"]').text()).toContain(
      '未保存或未确认时不会自动触发 BUG 修复任务',
    )
    expect(wrapper.find('[data-test="ai-bug-safe-status"]').text()).toBe('未保存确认')
    const checkbox = wrapper.find('[data-test="ai-bug-safe-checkbox"]')
    expect((checkbox.element as HTMLInputElement).checked).toBe(false)
    expect(checkbox.attributes('disabled')).toBeUndefined()

    const savedOn = makeItemConfig({ itemType: 'BUG', version: '6', bugSafeConfirmed: true })
    mocks.updateItemAiConfig.mockResolvedValueOnce(savedOn)
    await checkbox.setValue(true)
    await settle()

    expect(mocks.updateItemAiConfig).toHaveBeenCalledWith('PAY-12', '5', { bugSafeConfirmed: true })
    expect(wrapper.find('[data-test="ai-bug-safe-status"]').text()).toBe('已保存确认')
    expect((wrapper.find('[data-test="ai-bug-safe-checkbox"]').element as HTMLInputElement).checked).toBe(
      true,
    )
    expect(mocks.success).toHaveBeenCalledWith('已保存 BUG 安全确认')
    expect(wrapper.emitted('changed')).toHaveLength(1)
    expect(invalidateSpy).toHaveBeenCalledWith({ queryKey: ['work-items', 'PAY-12'] })
    expect(queryClient.getQueryData(aiKeys.itemConfig('PAY-12'))).toEqual(savedOn)

    await wrapper.find('[data-test="ai-start-trigger"]').trigger('click')
    await settle()
    const dialog = wrapper.findComponent(TriggerDialogStub)
    expect(dialog.props('config')).toMatchObject({ version: '6', bugSafeConfirmed: true })
    dialog.vm.$emit('update:modelValue', false)
    await settle()

    const savedOff = makeItemConfig({ itemType: 'BUG', version: '7', bugSafeConfirmed: false })
    mocks.updateItemAiConfig.mockResolvedValueOnce(savedOff)
    await wrapper.find('[data-test="ai-bug-safe-checkbox"]').setValue(false)
    await settle()

    expect(mocks.updateItemAiConfig).toHaveBeenLastCalledWith('PAY-12', '6', {
      bugSafeConfirmed: false,
    })
    expect(wrapper.find('[data-test="ai-bug-safe-status"]').text()).toBe('未保存确认')
    expect(mocks.success).toHaveBeenCalledWith('已取消 BUG 安全确认')
    expect(wrapper.emitted('changed')).toHaveLength(2)
  })

  it('BUG 安全确认：只读、归档、已删除时禁用并提示，REQUIREMENT / TASK 不展示该区块', async () => {
    mocks.fetchItemAiConfig.mockResolvedValue(
      makeItemConfig({ itemType: 'BUG', canManage: false, bugSafeConfirmed: true }),
    )
    const readOnlyConfig = mountSection({ itemType: 'BUG' })
    await settle()
    expect(readOnlyConfig.find('[data-test="ai-bug-safe-checkbox"]').attributes('disabled')).toBeDefined()
    expect(
      (readOnlyConfig.find('[data-test="ai-bug-safe-checkbox"]').element as HTMLInputElement).checked,
    ).toBe(true)
    expect(readOnlyConfig.find('[data-test="ai-bug-safe-readonly"]').text()).toBe(
      '当前角色只读，仅项目负责人可修改 BUG 安全确认。',
    )
    await readOnlyConfig.find('[data-test="ai-bug-safe-checkbox"]').setValue(false)
    await settle()
    expect(mocks.updateItemAiConfig).not.toHaveBeenCalled()
    readOnlyConfig.unmount()

    mocks.fetchItemAiConfig.mockResolvedValue(makeItemConfig({ itemType: 'BUG', bugSafeConfirmed: false }))
    for (const prop of [{ projectArchived: true }, { itemDeleted: true }]) {
      const blocked = mountSection({ itemType: 'BUG', ...prop })
      await settle()
      expect(blocked.find('[data-test="ai-bug-safe-checkbox"]').attributes('disabled')).toBeDefined()
      expect(blocked.find('[data-test="ai-bug-safe-readonly"]').text()).toBe(
        '项目已归档或工作项已删除，无法修改 BUG 安全确认。',
      )
      blocked.unmount()
    }

    mocks.fetchItemAiConfig.mockResolvedValue(makeItemConfig({ itemType: 'REQUIREMENT' }))
    const requirement = mountSection()
    await settle()
    expect(requirement.find('[data-test="ai-bug-safe-section"]').exists()).toBe(false)
    requirement.unmount()

    mocks.fetchItemAiConfig.mockResolvedValue(makeItemConfig({ itemType: 'TASK' }))
    const task = mountSection({ itemType: 'TASK' })
    await settle()
    expect(task.find('[data-test="ai-bug-safe-section"]').exists()).toBe(false)
  })

  it('BUG 安全确认保存失败：恢复勾选并展示错误；7001 时整区隐藏', async () => {
    const initial = makeItemConfig({ itemType: 'BUG', version: '5', bugSafeConfirmed: false })
    mocks.fetchItemAiConfig.mockResolvedValue(initial)
    mocks.updateItemAiConfig.mockRejectedValueOnce(
      new ApiError({ code: 5000, message: '确认保存失败', status: 500 }),
    )
    const wrapper = mountSection({ itemType: 'BUG' })
    await settle()

    const checkbox = wrapper.find('[data-test="ai-bug-safe-checkbox"]')
    await checkbox.setValue(true)
    await settle()

    expect(mocks.updateItemAiConfig).toHaveBeenCalledWith('PAY-12', '5', { bugSafeConfirmed: true })
    expect((checkbox.element as HTMLInputElement).checked).toBe(false)
    expect(wrapper.find('[data-test="ai-bug-safe-status"]').text()).toBe('未保存确认')
    expect(wrapper.find('[data-test="ai-bug-safe-error"]').text()).toContain('确认保存失败')
    expect(wrapper.emitted('changed')).toBeUndefined()
    wrapper.unmount()

    mocks.fetchItemAiConfig.mockResolvedValue(initial)
    mocks.updateItemAiConfig.mockRejectedValueOnce(new ApiError({ code: 7001, message: 'disabled' }))
    const second = mountSection({ itemType: 'BUG' })
    await settle()
    await second.find('[data-test="ai-bug-safe-checkbox"]').setValue(true)
    await settle()
    expect(second.find('[data-test="ai-automation-section"]').exists()).toBe(false)
  })

  it('活动任务时每 3 秒轮询配置 / 任务列表 / 详情，卸载后停止', async () => {
    vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] })
    const job = runningJob()
    mocks.fetchItemAiConfig.mockResolvedValue(makeItemConfig({ activeJob: job }))
    mocks.listAiJobs.mockResolvedValue({ list: [job], total: 1, page: 1, size: 50 })
    mocks.fetchAiJob.mockResolvedValue(job)
    const wrapper = mountSection()
    await settle()

    const configCalls = mocks.fetchItemAiConfig.mock.calls.length
    const listCalls = mocks.listAiJobs.mock.calls.length
    const detailCalls = mocks.fetchAiJob.mock.calls.length

    vi.advanceTimersByTime(3000)
    await settle()
    expect(mocks.fetchItemAiConfig.mock.calls.length).toBeGreaterThan(configCalls)
    expect(mocks.listAiJobs.mock.calls.length).toBeGreaterThan(listCalls)
    expect(mocks.fetchAiJob.mock.calls.length).toBeGreaterThan(detailCalls)

    wrapper.unmount()
    const afterUnmountConfig = mocks.fetchItemAiConfig.mock.calls.length
    const afterUnmountList = mocks.listAiJobs.mock.calls.length
    const afterUnmountDetail = mocks.fetchAiJob.mock.calls.length
    vi.advanceTimersByTime(9000)
    await settle()
    expect(mocks.fetchItemAiConfig.mock.calls.length).toBe(afterUnmountConfig)
    expect(mocks.listAiJobs.mock.calls.length).toBe(afterUnmountList)
    expect(mocks.fetchAiJob.mock.calls.length).toBe(afterUnmountDetail)
  })

  it('无活动任务不启动轮询', async () => {
    vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] })
    const completed = runningJob({
      status: 'SUCCEEDED',
      active: false,
      canCancel: false,
      canRetry: false,
      canTakeover: false,
      canApproveRelease: false,
    })
    mocks.fetchItemAiConfig.mockResolvedValue(
      makeItemConfig({ latestByStage: { CODING: completed } }),
    )
    mocks.listAiJobs.mockResolvedValue({ list: [completed], total: 1, page: 1, size: 50 })
    mocks.fetchAiJob.mockResolvedValue(completed)
    const wrapper = mountSection()
    await settle()

    const configCalls = mocks.fetchItemAiConfig.mock.calls.length
    const listCalls = mocks.listAiJobs.mock.calls.length
    vi.advanceTimersByTime(9000)
    await settle()
    expect(mocks.fetchItemAiConfig.mock.calls.length).toBe(configCalls)
    expect(mocks.listAiJobs.mock.calls.length).toBe(listCalls)
    wrapper.unmount()
  })
})
