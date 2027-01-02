// SPDX-License-Identifier: MIT
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
/* eslint-disable vue/one-component-per-file -- 测试用的 Element Plus / 子组件最小 stub */
import { flushPromises, mount } from '@vue/test-utils'
import { defineComponent, h, nextTick } from 'vue'
import { QueryClient, VueQueryPlugin } from '@tanstack/vue-query'
import { createMemoryHistory, createRouter, type RouteLocationRaw } from 'vue-router'
import { ApiError } from '@/api/types'
import type { AiGlobalConfig, AiJob, AiJobSummary } from '@/api/ai'
import {
  makeExecutorNode,
  makeExecutorNodes,
  makeGlobalConfig,
  makeJob,
  makeJobEvent,
  makeJobSummary,
  makeProjectCronSetting,
} from './aiTestFixtures'

const mocks = vi.hoisted(() => ({
  listAllAiJobs: vi.fn(),
  fetchAiJobSummary: vi.fn(),
  fetchGlobalAiConfig: vi.fn(),
  fetchAiJob: vi.fn(),
  cancelAiJob: vi.fn(),
  retryAiJob: vi.fn(),
  takeoverAiJob: vi.fn(),
  listProjects: vi.fn(),
  prompt: vi.fn(),
  success: vi.fn(),
  error: vi.fn(),
  warning: vi.fn(),
}))

vi.mock('@/api/ai', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@/api/ai')>()
  return {
    ...actual,
    listAllAiJobs: mocks.listAllAiJobs,
    fetchAiJobSummary: mocks.fetchAiJobSummary,
    fetchGlobalAiConfig: mocks.fetchGlobalAiConfig,
    fetchAiJob: mocks.fetchAiJob,
    cancelAiJob: mocks.cancelAiJob,
    retryAiJob: mocks.retryAiJob,
    takeoverAiJob: mocks.takeoverAiJob,
  }
})

vi.mock('@/api/projects', () => ({
  listProjects: mocks.listProjects,
}))

vi.mock('element-plus', async () => {
  const actual = await vi.importActual<typeof import('element-plus')>('element-plus')
  return {
    ...actual,
    ElMessage: { success: mocks.success, error: mocks.error, warning: mocks.warning },
    ElMessageBox: { prompt: mocks.prompt, confirm: vi.fn() },
  }
})

import { AI_POOL_POLL_INTERVAL_MS } from './aiFormat'
import AiAutomationPoolView from './AiAutomationPoolView.vue'

const TopologyPanelStub = defineComponent({
  name: 'AiTopologyPanel',
  props: {
    config: { type: Object, default: null },
    jobs: { type: Array, default: () => [] },
    loading: { type: Boolean, default: false },
    error: { type: Object, default: null },
    featureDisabled: { type: Boolean, default: false },
  },
  emits: ['retry', 'open-agents', 'open-queued', 'select-job'],
  setup() {
    return () => h('div', { 'data-test': 'ai-subtab-panel-topology' })
  },
})

const GlobalPanelStub = defineComponent({
  name: 'AiGlobalConfigPanel',
  props: {
    config: { type: Object, default: null },
    loading: { type: Boolean, default: false },
    loadError: { type: String, default: '' },
    featureDisabled: { type: Boolean, default: false },
  },
  emits: ['retry', 'saved'],
  setup() {
    return () => h('div', { 'data-test': 'global-panel-stub' })
  },
})

const CronOverviewStub = defineComponent({
  name: 'AiProjectCronOverview',
  props: {
    settings: { type: Array, default: () => [] },
    baselineCron: { type: String, default: '' },
  },
  setup() {
    return () => h('div', { 'data-test': 'cron-overview-stub' })
  },
})

const DispatchPanelStub = defineComponent({
  name: 'AiDispatchConfigPanel',
  props: {
    config: { type: Object, default: null },
    loading: { type: Boolean, default: false },
    loadError: { type: String, default: '' },
    featureDisabled: { type: Boolean, default: false },
  },
  emits: ['retry', 'saved', 'open-agents'],
  setup() {
    return () => h('div', { 'data-test': 'dispatch-panel-stub' })
  },
})

const AgentPoolPanelStub = defineComponent({
  name: 'AiAgentPoolPanel',
  props: {
    config: { type: Object, default: null },
    loading: { type: Boolean, default: false },
    loadError: { type: String, default: '' },
    featureDisabled: { type: Boolean, default: false },
  },
  emits: ['retry', 'changed'],
  setup() {
    return () => h('div', { 'data-test': 'agent-pool-panel-stub' })
  },
})

const TimelineStub = defineComponent({
  name: 'AiJobTimeline',
  props: {
    job: { type: Object, default: null },
    loading: { type: Boolean, default: false },
  },
  setup(props) {
    return () =>
      h(
        'div',
        {
          'data-test': 'timeline-stub',
          'data-job-id': (props.job as AiJob | null)?.id ?? '',
          'data-loading': props.loading ? 'true' : 'false',
        },
        ((props.job as AiJob | null)?.events ?? []).map((event) =>
          h('span', { 'data-test': 'timeline-event' }, event.message ?? ''),
        ),
      )
  },
})

const CreateBugDialogStub = defineComponent({
  name: 'AiCreateBugDialog',
  props: {
    modelValue: { type: Boolean, default: false },
    job: { type: Object, default: null },
  },
  emits: ['update:modelValue', 'created', 'peek-bug'],
  setup(props) {
    return () =>
      h('div', {
        'data-test': 'create-bug-dialog-stub',
        'data-open': props.modelValue ? 'true' : 'false',
        'data-job-id': (props.job as AiJob | null)?.id ?? '',
      })
  },
})

const AssignNodeDialogStub = defineComponent({
  name: 'AiAssignNodeDialog',
  props: {
    modelValue: { type: Boolean, default: false },
    job: { type: Object, default: null },
    nodes: { type: Array, default: () => [] },
    loadingNodes: { type: Boolean, default: false },
  },
  emits: ['update:modelValue', 'assigned', 'feature-disabled'],
  setup(props) {
    return () =>
      props.modelValue
        ? h('div', {
            'data-test': 'assign-dialog-stub',
            'data-job-id': (props.job as AiJob | null)?.id ?? '',
            'data-node-count': String((props.nodes as unknown[]).length),
          })
        : null
  },
})

const PaginationStub = defineComponent({
  name: 'ElPagination',
  props: {
    currentPage: { type: Number, default: 1 },
    pageSize: { type: Number, default: 20 },
    total: { type: Number, default: 0 },
    pageSizes: { type: Array, default: () => [] },
  },
  emits: ['current-change', 'size-change'],
  setup(props) {
    return () =>
      h('div', {
        class: 'el-pagination',
        'data-page': String(props.currentPage),
        'data-size': String(props.pageSize),
        'data-total': String(props.total),
      })
  },
})

const SelectStub = defineComponent({
  name: 'ElSelect',
  props: {
    modelValue: { type: [String, Number], default: '' },
    disabled: { type: Boolean, default: false },
    clearable: { type: Boolean, default: false },
    filterable: { type: Boolean, default: false },
    placeholder: { type: String, default: '' },
    noMatchText: { type: String, default: '' },
  },
  emits: ['update:modelValue', 'change'],
  setup(props, { slots, emit }) {
    return () =>
      h(
        'select',
        {
          value: props.modelValue ?? '',
          disabled: props.disabled,
          'data-filterable': props.filterable ? 'true' : 'false',
          'data-clearable': props.clearable ? 'true' : 'false',
          'data-no-match-text': props.noMatchText,
          onChange: (event: Event) => {
            const value = (event.target as HTMLSelectElement).value
            emit('update:modelValue', value)
            emit('change', value)
          },
        },
        [
          ...(props.clearable ? [h('option', { value: '' }, props.placeholder)] : []),
          ...(slots.default?.() ?? []),
        ],
      )
  },
})

const OptionStub = defineComponent({
  name: 'ElOption',
  props: {
    label: { type: String, default: '' },
    value: { type: [String, Number], default: '' },
    disabled: { type: Boolean, default: false },
  },
  setup(props, { slots }) {
    return () =>
      h(
        'option',
        { value: props.value, disabled: props.disabled },
        slots.default ? slots.default() : props.label,
      )
  },
})

const stubs = {
  'el-card': { template: '<div class="el-card"><slot /></div>' },
  'el-select': SelectStub,
  'el-option': OptionStub,
  'el-button': {
    props: ['disabled', 'loading', 'type', 'size', 'text', 'plain', 'title'],
    emits: ['click'],
    template:
      '<button :disabled="disabled" :data-size="size || \'default\'" :data-loading="loading ? \'true\' : \'false\'" @click="$emit(\'click\')"><slot /></button>',
  },
  'el-alert': {
    props: ['title', 'type', 'description'],
    template: '<div class="el-alert">{{ title }} {{ description }}<slot /></div>',
  },
  'el-tag': {
    props: ['type', 'size'],
    template: '<span class="el-tag" :data-type="type"><slot /></span>',
  },
  'el-skeleton': { template: '<div class="el-skeleton" />' },
  'el-empty': {
    props: ['description', 'imageSize'],
    template: '<div class="el-empty">{{ description }}</div>',
  },
  'el-pagination': PaginationStub,
  'el-popover': {
    template:
      '<div class="el-popover-stub"><slot name="reference" /><div class="el-popover-stub__content"><slot /></div></div>',
  },
  AiTopologyPanel: TopologyPanelStub,
  AiGlobalConfigPanel: GlobalPanelStub,
  AiDispatchConfigPanel: DispatchPanelStub,
  AiAgentPoolPanel: AgentPoolPanelStub,
  AiProjectCronOverview: CronOverviewStub,
  AiJobTimeline: TimelineStub,
  AiCreateBugDialog: CreateBugDialogStub,
  AiAssignNodeDialog: AssignNodeDialogStub,
}

let listState: { list: AiJob[]; total: number }
let summaryState: AiJobSummary
const mountedWrappers: Array<ReturnType<typeof mount>> = []

function makePoolJob(overrides: Partial<AiJob> = {}): AiJob {
  return makeJob({
    id: '101',
    projectKey: 'PAY',
    projectName: '支付网关',
    itemKey: 'PAY-12',
    itemTitle: '支付回调重试',
    itemType: 'REQUIREMENT',
    stage: 'CODING',
    stageLabel: 'AI 开发',
    status: 'RUNNING',
    triggerMode: 'SCHEDULED',
    configSource: 'GLOBAL',
    attempt: 2,
    retryCount: 1,
    leaseOwner: 'runner-1',
    createdAt: '2026-12-18T02:00:00Z',
    startedAt: '2026-12-18T02:01:00Z',
    elapsedSeconds: '125',
    eventSummary: '执行中：等待执行器回报',
    errorMessage: null,
    canCancel: true,
    canRetry: true,
    canTakeover: true,
    canApproveRelease: true,
    ...overrides,
  })
}

async function settle(): Promise<void> {
  await flushPromises()
  await nextTick()
  await flushPromises()
}

function deferred<T>() {
  let resolve!: (value: T) => void
  let reject!: (reason?: unknown) => void
  const promise = new Promise<T>((res, rej) => {
    resolve = res
    reject = rej
  })
  return { promise, resolve, reject }
}

async function mountPool(initialLocation: RouteLocationRaw = '/ai-automation?tab=pool') {
  const queryClient = new QueryClient({
    defaultOptions: {
      queries: { retry: false, gcTime: Infinity },
      mutations: { retry: false },
    },
  })
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/home', name: 'home', component: { render: () => null } },
      { path: '/:pathMatch(.*)*', component: { render: () => null } },
    ],
  })
  await router.push(initialLocation)
  await router.isReady()
  const wrapper = mount(AiAutomationPoolView, {
    global: {
      plugins: [[VueQueryPlugin, { queryClient }], router],
      stubs,
    },
  })
  mountedWrappers.push(wrapper)
  await settle()
  return { wrapper, router, queryClient }
}

function jobRow(wrapper: ReturnType<typeof mount>, id: string) {
  return wrapper.get(`[data-test="ai-pool-job-row"][data-job-id="${id}"]`)
}

describe('AiAutomationPoolView', () => {
  beforeEach(() => {
    Object.values(mocks).forEach((fn) => fn.mockReset())
    listState = { list: [], total: 0 }
    summaryState = makeJobSummary()
    mocks.listAllAiJobs.mockImplementation(
      async (params: { page?: number; size?: number } = {}) => ({
        list: listState.list,
        total: listState.total,
        page: params.page ?? 1,
        size: params.size ?? 20,
      }),
    )
    mocks.fetchAiJobSummary.mockImplementation(async () => summaryState)
    mocks.fetchGlobalAiConfig.mockResolvedValue(makeGlobalConfig())
    mocks.fetchAiJob.mockResolvedValue(makeJob())
    mocks.cancelAiJob.mockResolvedValue(makeJob())
    mocks.retryAiJob.mockResolvedValue(makeJob())
    mocks.takeoverAiJob.mockResolvedValue(makeJob())
    mocks.listProjects.mockResolvedValue({
      list: [
        { key: 'PAY', name: '支付网关' },
        { key: 'NAV', name: '导航站' },
      ],
      total: 2,
      page: 1,
      size: 100,
    })
    mocks.prompt.mockResolvedValue({ value: '测试原因' })
  })

  afterEach(() => {
    while (mountedWrappers.length > 0) {
      mountedWrappers.pop()?.unmount()
    }
    vi.useRealTimers()
    Object.defineProperty(document, 'visibilityState', {
      configurable: true,
      value: 'visible',
    })
  })

  it('任务池默认加载当前活跃视图：展示汇总计数、任务行字段与操作入口', async () => {
    const job = makePoolJob()
    listState = { list: [job], total: 6 }
    summaryState = makeJobSummary({
      pending: '2',
      processing: '3',
      completed: '10',
      exception: '1',
      total: '16',
      active: '6',
      waitingApproval: '1',
    })
    const { wrapper } = await mountPool()

    expect(mocks.listAllAiJobs).toHaveBeenCalledWith({
      view: 'ACTIVE',
      projectKey: undefined,
      itemType: undefined,
      stage: undefined,
      status: undefined,
      q: undefined,
      page: 1,
      size: 20,
    })
    expect(mocks.fetchAiJobSummary).toHaveBeenCalledWith({
      projectKey: undefined,
      itemType: undefined,
      stage: undefined,
      q: undefined,
    })

    // 活跃计数直接来自后端汇总接口，不再显示旧发布审批胶囊
    expect(wrapper.get('[data-test="ai-pool-count-ALL"]').text()).toBe('6')
    expect(wrapper.find('[data-test="ai-pool-tab-APPROVE"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="ai-pool-merge-sets"]').exists()).toBe(false)
    expect(wrapper.get('[data-test="ai-pool-count-PENDING"]').text()).toBe('2')
    expect(wrapper.get('[data-test="ai-pool-count-PROCESSING"]').text()).toBe('3')
    expect(wrapper.get('[data-test="ai-pool-count-COMPLETED"]').text()).toBe('10')
    expect(wrapper.get('[data-test="ai-pool-count-EXCEPTION"]').text()).toBe('1')
    expect(wrapper.get('[data-test="ai-pool-tab-ALL"]').attributes('aria-selected')).toBe('true')
    expect(wrapper.find('[data-test="ai-pool-refreshing"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="ai-last-updated"]').text()).toContain('自动刷新 · 更新于')
    expect(wrapper.find('[data-test="ai-pool-pagination"]').text()).toContain('共 6 条')

    const row = jobRow(wrapper, '101')
    const link = row.get('[data-test="ai-job-item-link"]')
    expect(link.attributes('href')).toBe('/projects/PAY/items/PAY-12')
    expect(row.get('[data-test="ai-job-item-key"]').text()).toBe('PAY-12')
    expect(row.get('[data-test="ai-job-item-title"]').text()).toBe('支付回调重试')
    expect(row.get('[data-test="ai-job-status"]').text()).toBe('执行中')
    expect(row.get('[data-test="ai-job-status"]').attributes('data-status')).toBe('RUNNING')
    expect(row.get('[data-test="ai-job-status"]').attributes('data-type')).toBe('primary')
    expect(row.get('[data-test="ai-job-stage"]').text()).toBe('AI 开发')
    expect(row.get('[data-test="ai-job-pipe-segs"]').attributes('data-total-steps')).toBe('4')
    expect(row.get('[data-test="ai-job-item-type"]').text()).toBe('需求')
    expect(row.get('[data-test="ai-job-project"]').text()).toContain('支付网关（PAY）')
    expect(row.get('[data-test="ai-job-trigger-mode"]').attributes('data-trigger-mode')).toBe(
      'SCHEDULED',
    )
    expect(row.get('[data-test="ai-job-trigger-mode"]').text()).toContain('定时触发')
    expect(row.get('[data-test="ai-job-config-source"]').attributes('data-config-source')).toBe(
      'GLOBAL',
    )
    expect(row.get('[data-test="ai-job-config-source"]').text()).toContain('继承全局配置（GLOBAL）')
    expect(row.get('[data-test="ai-job-attempt"]').text()).toContain('第 2 次尝试 · 重试 1 次')
    expect(row.get('[data-test="ai-job-executor"]').text()).toContain('runner-1')
    expect(row.get('[data-test="ai-job-created-at"]').text()).toContain('2026-12-18 10:00')
    expect(row.get('[data-test="ai-job-started-at"]').text()).toContain('2026-12-18 10:01')
    expect(row.get('[data-test="ai-job-elapsed"]').text()).toContain('2 分 5 秒')
    expect(row.get('[data-test="ai-job-event-summary"]').text()).toContain(
      '执行中：等待执行器回报',
    )
    expect(row.find('[data-test="ai-job-error"]').exists()).toBe(false)
    expect(row.find('[data-test="ai-job-approve"]').exists()).toBe(false)
    for (const action of ['view-events', 'cancel', 'retry', 'takeover']) {
      expect(row.find(`[data-test="ai-job-${action}"]`).exists()).toBe(true)
    }
  })

  it('初始加载展示骨架与汇总占位；刷新时列表保留并同时刷新列表与汇总', async () => {
    const firstList = deferred<{ list: AiJob[]; total: number; page: number; size: number }>()
    const firstSummary = deferred<AiJobSummary>()
    mocks.listAllAiJobs.mockReturnValueOnce(firstList.promise)
    mocks.fetchAiJobSummary.mockReturnValueOnce(firstSummary.promise)
    const { wrapper } = await mountPool()

    expect(wrapper.find('[data-test="ai-pool-loading"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="ai-pool-list"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="ai-pool-refreshing"]').exists()).toBe(true)
    for (const view of ['ALL', 'PENDING', 'PROCESSING', 'COMPLETED', 'EXCEPTION']) {
      expect(wrapper.get(`[data-test="ai-pool-count-${view}"]`).text()).toBe('—')
    }

    const job = makePoolJob()
    summaryState = makeJobSummary({ pending: 4, processing: 5, completed: 6, exception: 7, total: 22 })
    firstList.resolve({ list: [job], total: 22, page: 1, size: 20 })
    firstSummary.resolve(summaryState)
    await settle()

    expect(wrapper.find('[data-test="ai-pool-loading"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="ai-pool-job-row"]').exists()).toBe(true)
    expect(wrapper.get('[data-test="ai-pool-count-ALL"]').text()).toBe('9')

    const secondList = deferred<{ list: AiJob[]; total: number; page: number; size: number }>()
    const secondSummary = deferred<AiJobSummary>()
    mocks.listAllAiJobs.mockReturnValueOnce(secondList.promise)
    mocks.fetchAiJobSummary.mockReturnValueOnce(secondSummary.promise)
    const listCalls = mocks.listAllAiJobs.mock.calls.length
    const summaryCalls = mocks.fetchAiJobSummary.mock.calls.length

    await wrapper.get('[data-test="ai-pool-refresh"]').trigger('click')
    await settle()
    expect(mocks.listAllAiJobs.mock.calls.length).toBe(listCalls + 1)
    expect(mocks.fetchAiJobSummary.mock.calls.length).toBe(summaryCalls + 1)
    expect(wrapper.find('[data-test="ai-pool-refreshing"]').exists()).toBe(true)
    expect(wrapper.get('[data-test="ai-pool-refresh"]').attributes('data-loading')).toBe('true')
    expect(wrapper.find('[data-test="ai-pool-job-row"]').exists()).toBe(true)

    secondList.resolve({ list: [job], total: 22, page: 1, size: 20 })
    secondSummary.resolve(summaryState)
    await settle()
    expect(wrapper.find('[data-test="ai-pool-refreshing"]').exists()).toBe(false)
    expect(wrapper.get('[data-test="ai-pool-refresh"]').attributes('data-loading')).toBe('false')
  })

  it('从 URL query 解析筛选、视图、分页与当前项目选项（无 tab 时自动落到 pool）', async () => {
    listState = { list: [makePoolJob()], total: 120 }
    const { wrapper } = await mountPool({
      path: '/ai-automation',
      query: {
        view: 'PROCESSING',
        projectKey: 'other',
        itemType: 'BUG',
        stage: 'TESTING',
        status: 'WAITING_APPROVAL',
        q: ' hello ',
        page: '2',
        size: '50',
      },
    })

    expect(wrapper.find('[data-test="ai-subtab-panel-pool"]').exists()).toBe(true)
    expect(
      (wrapper.get('[data-test="ai-pool-filter-project"]').element as HTMLSelectElement).value,
    ).toBe('OTHER')
    expect(wrapper.get('[data-test="ai-pool-filter-project"]').attributes('data-filterable')).toBe(
      'true',
    )
    expect(
      wrapper.get('[data-test="ai-pool-filter-project"]').attributes('data-no-match-text'),
    ).toBe('无匹配项')
    expect(
      (wrapper.get('[data-test="ai-pool-filter-item-type"]').element as HTMLSelectElement).value,
    ).toBe('BUG')
    expect(wrapper.get('[data-test="ai-pool-filter-item-type"]').attributes('data-filterable')).toBe(
      'true',
    )
    expect(
      (wrapper.get('[data-test="ai-pool-filter-stage"]').element as HTMLSelectElement).value,
    ).toBe('TESTING')
    expect(wrapper.get('[data-test="ai-pool-filter-stage"]').attributes('data-filterable')).toBe(
      'true',
    )
    expect(
      (wrapper.get('[data-test="ai-pool-filter-status"]').element as HTMLSelectElement).value,
    ).toBe('WAITING_APPROVAL')
    expect(wrapper.get('[data-test="ai-pool-filter-status"]').attributes('data-filterable')).toBe(
      'true',
    )
    expect(
      (wrapper.get('[data-test="ai-pool-filter-keyword"]').element as HTMLInputElement).value,
    ).toBe('hello')
    expect(wrapper.find('[data-test="ai-pool-filter-reset"]').exists()).toBe(true)

    expect(mocks.listAllAiJobs).toHaveBeenCalledWith({
      view: 'PROCESSING',
      projectKey: 'OTHER',
      itemType: 'BUG',
      stage: 'TESTING',
      status: 'WAITING_APPROVAL',
      q: 'hello',
      page: 2,
      size: 50,
    })
    const pagination = wrapper.findComponent(PaginationStub)
    expect(pagination.props()).toMatchObject({ currentPage: 2, pageSize: 50, total: 120 })
  })

  it('切换胶囊视图更新 URL 并重置页码，归档胶囊展示历史归档', async () => {
    listState = { list: [makePoolJob()], total: 200 }
    const { wrapper, router } = await mountPool('/ai-automation?tab=pool&page=3&size=50')
    expect(mocks.listAllAiJobs).toHaveBeenLastCalledWith(
      expect.objectContaining({ view: 'ACTIVE', page: 3, size: 50 }),
    )

    await wrapper.get('[data-test="ai-pool-tab-PROCESSING"]').trigger('click')
    await settle()
    expect(router.currentRoute.value.query).toEqual({ tab: 'pool', view: 'PROCESSING', size: '50' })
    expect(mocks.listAllAiJobs).toHaveBeenLastCalledWith(
      expect.objectContaining({ view: 'PROCESSING', status: undefined, page: 1, size: 50 }),
    )

    await wrapper.get('[data-test="ai-pool-tab-PENDING"]').trigger('click')
    await settle()
    expect(router.currentRoute.value.query).toEqual({ tab: 'pool', view: 'PENDING', size: '50' })
    expect(mocks.listAllAiJobs).toHaveBeenLastCalledWith(
      expect.objectContaining({ view: 'PENDING', status: undefined, page: 1, size: 50 }),
    )

    await wrapper.get('[data-test="ai-pool-tab-COMPLETED"]').trigger('click')
    await settle()
    expect(router.currentRoute.value.query).toEqual({ tab: 'pool', view: 'COMPLETED', size: '50' })
    expect(mocks.listAllAiJobs).toHaveBeenLastCalledWith(
      expect.objectContaining({ view: 'COMPLETED', page: 1, size: 50 }),
    )
    expect(wrapper.get('[data-test="ai-pool-tab-COMPLETED"]').attributes('aria-selected')).toBe(
      'true',
    )

    await wrapper.get('[data-test="ai-pool-tab-EXCEPTION"]').trigger('click')
    await settle()
    expect(router.currentRoute.value.query).toEqual({ tab: 'pool', view: 'EXCEPTION', size: '50' })
    expect(wrapper.get('[data-test="ai-pool-tab-EXCEPTION"]').attributes('aria-selected')).toBe(
      'true',
    )
  })

  it('筛选条件写回 URL 并重置页码；关键词草稿、提交 / Enter 与重置生效', async () => {
    const { wrapper, router } = await mountPool()

    await wrapper.get('[data-test="ai-pool-filter-project"]').setValue('NAV')
    await settle()
    expect(router.currentRoute.value.query).toEqual({ tab: 'pool', projectKey: 'NAV' })

    await wrapper.get('[data-test="ai-pool-filter-item-type"]').setValue('BUG')
    await settle()
    await wrapper.get('[data-test="ai-pool-filter-stage"]').setValue('RELEASE')
    await settle()
    await wrapper.get('[data-test="ai-pool-filter-status"]').setValue('FAILED')
    await settle()
    expect(router.currentRoute.value.query).toEqual({
      tab: 'pool',
      projectKey: 'NAV',
      itemType: 'BUG',
      stage: 'RELEASE',
      status: 'FAILED',
    })

    const input = wrapper.get('[data-test="ai-pool-filter-keyword"]')
    await input.setValue('  回调  ')
    await input.trigger('keyup', { key: 'Enter' })
    await settle()
    expect(router.currentRoute.value.query).toEqual({
      tab: 'pool',
      projectKey: 'NAV',
      itemType: 'BUG',
      stage: 'RELEASE',
      status: 'FAILED',
      q: '回调',
    })

    await wrapper.get('[data-test="ai-pool-filter-reset"]').trigger('click')
    await settle()
    expect(router.currentRoute.value.query).toEqual({ tab: 'pool' })
    expect(wrapper.find('[data-test="ai-pool-filter-reset"]').exists()).toBe(false)
  })

  it('分页与页大小变更写回 URL；越界页码自动收敛到末页', async () => {
    listState = { list: [makePoolJob()], total: 120 }
    const { wrapper, router } = await mountPool('/ai-automation?tab=pool&page=2&size=50')
    const pagination = wrapper.findComponent(PaginationStub)
    expect(pagination.props()).toMatchObject({ currentPage: 2, pageSize: 50, total: 120 })

    pagination.vm.$emit('current-change', 3)
    await settle()
    expect(router.currentRoute.value.query).toEqual({ tab: 'pool', page: '3', size: '50' })

    pagination.vm.$emit('size-change', 100)
    await settle()
    expect(router.currentRoute.value.query).toEqual({ tab: 'pool', size: '100' })
    wrapper.unmount()

    listState = { list: [makePoolJob()], total: 5 }
    const second = await mountPool('/ai-automation?tab=pool&page=3')
    await settle()
    expect(second.router.currentRoute.value.query).toEqual({ tab: 'pool' })
    expect(second.wrapper.findComponent(PaginationStub).props('currentPage')).toBe(1)
  })

  it('无任务时展示空态，不渲染列表与分页', async () => {
    const { wrapper } = await mountPool()
    expect(wrapper.get('[data-test="ai-pool-empty"]').text()).toContain('暂无匹配的 AI 任务')
    expect(wrapper.find('[data-test="ai-pool-list"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="ai-pool-pagination"]').exists()).toBe(false)
  })

  it('历史归档与失败行展示：MANUAL 不显示配置来源，事件 / 错误回退，操作按钮遵循 can*', async () => {
    const manual = makePoolJob({
      id: '102',
      projectName: 'PAY',
      itemKey: 'PAY-13',
      itemTitle: '',
      itemType: 'TASK',
      stage: 'RELEASE',
      stageLabel: '',
      status: 'SUCCEEDED',
      triggerMode: 'MANUAL',
      configSource: null,
      attempt: 1,
      retryCount: 0,
      leaseOwner: null,
      startedAt: null,
      elapsedSeconds: null,
      eventSummary: null,
      events: [
        makeJobEvent({ id: 'e1', message: '第一次事件' }),
        makeJobEvent({ id: 'e2', message: '最终事件' }),
      ],
      canCancel: false,
      canRetry: false,
      canTakeover: false,
      canApproveRelease: false,
    })
    const failed = makePoolJob({
      id: '103',
      projectKey: 'NAV',
      projectName: '导航站',
      itemKey: 'NAV-5',
      itemTitle: '导航修复',
      itemType: 'BUG',
      stage: 'ACCEPTANCE',
      stageLabel: '',
      status: 'FAILED',
      triggerMode: 'SCHEDULED',
      configSource: 'CUSTOM',
      errorMessage: '部署失败',
      eventSummary: null,
      events: [],
      canCancel: false,
      canRetry: true,
      canTakeover: false,
      canApproveRelease: false,
    })
    // 在历史归档视图验证已完成行
    listState = { list: [manual], total: 1 }
    const doneCase = await mountPool('/ai-automation?tab=pool&view=COMPLETED')
    const rowB = jobRow(doneCase.wrapper, '102')
    expect(rowB.get('[data-test="ai-job-item-title"]').text()).toBe('（未命名）')
    expect(rowB.get('[data-test="ai-job-stage"]').text()).toBe('AI 发布（历史只读）')
    expect(rowB.get('[data-test="ai-job-pipe-segs"]').attributes('data-total-steps')).toBe('5')
    expect(rowB.get('[data-test="ai-job-release-console"]').attributes('href')).toBe(
      '/projects/PAY/releases?tab=candidates&q=PAY-13',
    )
    expect(rowB.get('[data-test="ai-job-status"]').text()).toBe('成功')
    expect(rowB.find('[data-test="ai-job-config-source"]').exists()).toBe(false)
    expect(rowB.get('[data-test="ai-job-event-summary"]').text()).toContain('最终事件')
    for (const action of ['cancel', 'retry', 'takeover', 'approve']) {
      expect(rowB.find(`[data-test="ai-job-${action}"]`).exists()).toBe(false)
    }
    doneCase.wrapper.unmount()

    // 在活跃视图验证失败行
    listState = { list: [failed], total: 1 }
    const { wrapper } = await mountPool()
    const rowC = jobRow(wrapper, '103')
    expect(rowC.get('[data-test="ai-job-item-type"]').text()).toBe('Bug')
    expect(rowC.get('[data-test="ai-job-stage"]').text()).toBe('AI 验收')
    expect(rowC.get('[data-test="ai-job-status"]').text()).toBe('失败')
    expect(rowC.get('[data-test="ai-job-config-source"]').text()).toContain('项目自定义（CUSTOM）')
    expect(rowC.get('[data-test="ai-job-error"]').text()).toContain('部署失败')
    expect(rowC.find('[data-test="ai-job-retry"]').exists()).toBe(true)
  })

  it('查看事件 / 时间线抽屉：加载详情、收起与重新打开、失败重试', async () => {
    listState = { list: [makePoolJob()], total: 1 }
    const { wrapper } = await mountPool()
    const pending = deferred<AiJob>()
    mocks.fetchAiJob.mockReturnValueOnce(pending.promise)

    await wrapper.get('[data-test="ai-job-view-events"]').trigger('click')
    await settle()
    expect(mocks.fetchAiJob).toHaveBeenCalledWith('101')
    expect(wrapper.find('[data-test="ai-job-detail"]').exists()).toBe(true)
    expect(wrapper.findComponent(TimelineStub).props('loading')).toBe(true)

    const fresh = makePoolJob({
      eventSummary: '详情摘要',
      events: [
        makeJobEvent({ id: 'e10', message: '事件一' }),
        makeJobEvent({ id: 'e11', message: '事件二' }),
      ],
    })
    pending.resolve(fresh)
    await settle()
    const timeline = wrapper.findComponent(TimelineStub)
    expect(timeline.props('loading')).toBe(false)
    expect(timeline.findAll('[data-test="timeline-event"]').map((node) => node.text())).toEqual([
      '事件一',
      '事件二',
    ])

    await wrapper.get('[data-test="ai-job-view-events"]').trigger('click')
    await nextTick()
    expect(wrapper.find('[data-test="ai-job-detail"]').exists()).toBe(false)

    mocks.fetchAiJob.mockRejectedValueOnce(new ApiError({ code: 5000, message: '详情失败' }))
    await wrapper.get('[data-test="ai-job-view-events"]').trigger('click')
    await settle()
    expect(wrapper.get('[data-test="ai-job-detail-error"]').text()).toContain('详情失败')

    const retryFresh = makePoolJob({ eventSummary: '重试成功', events: [makeJobEvent({ id: 'e12', message: '重试事件' })] })
    mocks.fetchAiJob.mockResolvedValueOnce(retryFresh)
    await wrapper.get('[data-test="ai-job-detail-retry"]').trigger('click')
    await settle()
    expect(wrapper.find('[data-test="ai-job-detail-error"]').exists()).toBe(false)
    expect(wrapper.findComponent(TimelineStub).props('job')).toEqual(retryFresh)
  })

  it('取消 / 重试 / 人工接管：遵循原因校验、去重与 7001 降级，不再提供单任务合并编排', async () => {
    listState = { list: [makePoolJob()], total: 1 }
    const { wrapper } = await mountPool()

    expect(wrapper.find('[data-test="ai-job-approve"]').exists()).toBe(false)

    mocks.prompt.mockResolvedValueOnce({ value: ' 测试原因 ' })
    await wrapper.get('[data-test="ai-job-cancel"]').trigger('click')
    await settle()
    expect(mocks.cancelAiJob).toHaveBeenCalledWith('101', '测试原因')
    expect(mocks.success).toHaveBeenLastCalledWith('已请求取消 AI 任务')

    mocks.prompt.mockResolvedValueOnce({ value: '   ' })
    await wrapper.get('[data-test="ai-job-takeover"]').trigger('click')
    await settle()
    expect(mocks.takeoverAiJob).toHaveBeenCalledWith('101', null)

    await wrapper.get('[data-test="ai-job-retry"]').trigger('click')
    await settle()
    expect(wrapper.find('[data-test="ai-retry-dialog"]').exists()).toBe(true)
    expect(mocks.retryAiJob).not.toHaveBeenCalled()
    await wrapper.get('[data-test="ai-retry-feedback"]').setValue(' 补充测试 ')
    await wrapper.get('[data-test="ai-retry-confirm"]').trigger('click')
    await settle()
    expect(mocks.retryAiJob).toHaveBeenCalledWith('101', {
      feedback: '补充测试',
      idempotencyKey: expect.stringMatching(/^retry-/),
    })
    expect(wrapper.find('[data-test="ai-retry-dialog"]').exists()).toBe(false)

    mocks.takeoverAiJob.mockRejectedValueOnce(new ApiError({ code: 7001, message: 'disabled' }))
    mocks.prompt.mockResolvedValueOnce({ value: '' })
    await wrapper.get('[data-test="ai-job-takeover"]').trigger('click')
    await settle()
    expect(wrapper.find('[data-test="ai-pool-feature-disabled"]').exists()).toBe(true)
  })

  it('列表首次加载失败与汇总失败展示错误并支持重试', async () => {
    listState = { list: [makePoolJob()], total: 1 }
    mocks.listAllAiJobs.mockRejectedValueOnce(
      new ApiError({ code: 5000, message: '列表失败', traceId: 'req-99' }),
    )
    const { wrapper } = await mountPool()

    expect(wrapper.get('[data-test="ai-pool-load-error"]').text()).toContain('列表失败')
    expect(wrapper.get('[data-test="ai-pool-load-error"]').text()).toContain('req-99')

    await wrapper.get('[data-test="ai-pool-retry"]').trigger('click')
    await settle()
    expect(wrapper.find('[data-test="ai-pool-load-error"]').exists()).toBe(false)
    expect(wrapper.get('[data-test="ai-job-item-key"]').text()).toBe('PAY-12')
  })

  it('6 个分段胶囊页签：默认执行拓扑，按需挂载面板并同步路由 query.tab', async () => {
    const { wrapper, router } = await mountPool('/ai-automation')

    const tabList = wrapper.get('[data-test="ai-subtab-list"]')
    expect(tabList.attributes('role')).toBe('tablist')
    const tabs = wrapper.findAll('[data-test="ai-subtab-list"] [role="tab"]')
    expect(tabs.map((tab) => tab.attributes('data-test'))).toEqual([
      'ai-subtab-topology',
      'ai-subtab-pool',
      'ai-subtab-agents',
      'ai-subtab-cron',
      'ai-subtab-dispatch',
      'ai-subtab-global',
    ])

    // 默认执行拓扑
    expect(wrapper.get('[data-test="ai-subtab-topology"]').attributes('aria-selected')).toBe('true')
    expect(wrapper.find('[data-test="ai-subtab-panel-topology"]').exists()).toBe(true)
    expect(router.currentRoute.value.query.tab).toBeUndefined()

    for (const key of ['pool', 'agents', 'cron', 'dispatch', 'global'] as const) {
      await wrapper.get(`[data-test="ai-subtab-${key}"]`).trigger('click')
      await settle()
      expect(router.currentRoute.value.query.tab).toBe(key)
      expect(wrapper.find(`[data-test="ai-subtab-panel-${key}"]`).exists()).toBe(true)
    }

    await wrapper.get('[data-test="ai-subtab-topology"]').trigger('click')
    await settle()
    expect(router.currentRoute.value.query.tab).toBeUndefined()
    expect(wrapper.find('[data-test="ai-subtab-panel-topology"]').exists()).toBe(true)
  })

  it('执行拓扑使用独立全量样本查询，不受任务池筛选或历史归档污染', async () => {
    const runningJob = makePoolJob({ id: '201', status: 'RUNNING', itemKey: 'STEADTRACK-201' })
    const doneJob = makePoolJob({ id: '202', status: 'SUCCEEDED', itemKey: 'STEADTRACK-202' })
    mocks.listAllAiJobs.mockImplementation(
      async (params: { view?: string; page?: number; size?: number } = {}) => {
        if (params.size === 100) {
          return { list: [runningJob, doneJob], total: 2, page: 1, size: 100 }
        }
        return { list: [doneJob], total: 1, page: 1, size: 20 }
      },
    )

    const { wrapper } = await mountPool('/ai-automation?tab=pool&view=COMPLETED')
    await wrapper.get('[data-test="ai-subtab-topology"]').trigger('click')
    await settle()

    expect(mocks.listAllAiJobs).toHaveBeenCalledWith({ view: 'ALL', page: 1, size: 100 })
    const topoStub = wrapper.findComponent(TopologyPanelStub)
    expect((topoStub.props('jobs') as AiJob[]).map((j) => j.id)).toEqual(['201', '202'])
  })

  it('全局配置、调度配置保存与 Agent 池节点手动覆盖均正确更新本地缓存', async () => {
    const nodes = makeExecutorNodes()
    const initial: AiGlobalConfig = makeGlobalConfig({
      version: '30',
      executorNodes: nodes,
      agentPoolSummary: { total: 2, online: 1, offline: 1, activeJobs: 5 },
      projectCronSettings: [makeProjectCronSetting()],
    })
    const saved: AiGlobalConfig = makeGlobalConfig({
      version: '31',
      agentPoolSummary: { total: 2, online: 1, offline: 1, activeJobs: 5 },
      projectCronSettings: [makeProjectCronSetting({ projectKey: 'NAV', projectName: '导航站' })],
    })
    mocks.fetchGlobalAiConfig.mockResolvedValue(initial)
    const { wrapper } = await mountPool('/ai-automation?tab=dispatch')

    wrapper.findComponent(DispatchPanelStub).vm.$emit('saved', saved)
    await settle()
    expect(wrapper.findComponent(DispatchPanelStub).props('config')).toEqual(saved)

    await wrapper.get('[data-test="ai-subtab-cron"]').trigger('click')
    await settle()
    expect(wrapper.findComponent(CronOverviewStub).props('settings')).toEqual(
      saved.projectCronSettings,
    )

    await wrapper.get('[data-test="ai-subtab-agents"]').trigger('click')
    await settle()
    const updated = makeExecutorNode({
      id: 'node-2',
      name: 'runner-2',
      status: 'OFFLINE',
      online: true,
      activeJobs: 0,
      manualOverride: 'ONLINE',
    })
    wrapper.findComponent(AgentPoolPanelStub).vm.$emit('changed', updated)
    await settle()
    const extra = makeExecutorNode({
      id: 'node-3',
      name: 'runner-3',
      status: 'OFFLINE',
      online: false,
      activeJobs: 0,
    })
    wrapper.findComponent(AgentPoolPanelStub).vm.$emit('changed', extra)
    await settle()
    const cfg = wrapper.findComponent(AgentPoolPanelStub).props('config') as AiGlobalConfig
    expect(cfg.executorNodes.some((n) => n.id === 'node-2' && n.online)).toBe(true)
    expect(cfg.executorNodes).toEqual([nodes[0], updated, extra])
    expect(cfg.agentPoolSummary).toEqual({ total: 3, online: 2, offline: 1, activeJobs: 5 })
    expect(cfg.executorConfig.configuredNodeCount).toBe(3)
    expect(mocks.fetchGlobalAiConfig).toHaveBeenCalledTimes(1)

    // 切回调度与执行配置页签，确认已配置节点数已同步更新
    await wrapper.get('[data-test="ai-subtab-dispatch"]').trigger('click')
    await settle()
    const dispatchCfg = wrapper.findComponent(DispatchPanelStub).props('config') as AiGlobalConfig
    expect(dispatchCfg.executorConfig.configuredNodeCount).toBe(3)
  })

  it('异常单行内与详情抽屉均提供提交 BUG 入口，已提 BUG 徽标点击触发 ItemPeek 侧滑预览', async () => {
    const failedJob = makePoolJob({
      id: '301',
      status: 'FAILED',
      errorCode: 'AI_PIPELINE_FAILED',
      errorMessage: 'WriteAllText 冲突',
      linkedBugs: [],
    })
    const linkedJob = makePoolJob({
      id: '302',
      status: 'WAITING_HUMAN',
      linkedBugs: [
        {
          itemId: '900',
          itemKey: 'PAY-88',
          projectKey: 'PAY',
          title: '修复文件锁冲突',
          stateName: '处理中',
          stateCategory: 'doing',
          closed: false,
        },
      ],
    })
    listState = { list: [failedJob, linkedJob], total: 2 }
    mocks.fetchAiJob.mockResolvedValue(failedJob)

    const { wrapper, router } = await mountPool('/ai-automation?tab=pool&view=EXCEPTION')

    // 未关联异常单：展示「提交 BUG 修复单」按钮，点击打开归并弹窗
    const failedRow = jobRow(wrapper, '301')
    expect(failedRow.get('[data-test="ai-job-create-bug"]').text()).toContain('提交 BUG 修复单')
    await failedRow.get('[data-test="ai-job-create-bug"]').trigger('click')
    await settle()
    const dialogStub = wrapper.findComponent(CreateBugDialogStub)
    expect(dialogStub.props('modelValue')).toBe(true)
    expect((dialogStub.props('job') as AiJob).id).toBe('301')

    // 已关联未关闭 BUG 异常单：展示语义徽标与「查看修复单」按钮，点击触发 ?peek=PAY-88
    const linkedRow = jobRow(wrapper, '302')
    expect(linkedRow.get('[data-test="ai-job-linked-bug"]').text()).toContain('已提 BUG：PAY-88')
    expect(linkedRow.get('[data-test="ai-job-view-bug"]').text()).toContain('查看修复单 PAY-88')
    await linkedRow.get('[data-test="ai-job-linked-bug"]').trigger('click')
    await settle()
    expect(router.currentRoute.value.query.peek).toBe('PAY-88')

    // 打开详情抽屉：抽屉内也展示关联 BUG 卡片与「提交 BUG 修复单」按钮
    await failedRow.get('[data-test="ai-job-view-events"]').trigger('click')
    await settle()
    expect(wrapper.find('[data-test="ai-detail-bug-card"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="ai-detail-create-bug"]').exists()).toBe(true)

    // 模拟弹窗创建 BUG 成功：弹出成功轻提示、刷新列表并更新已打开的详情抽屉
    const updatedFailedJob = makePoolJob({
      ...failedJob,
      linkedBugs: [
        {
          itemId: '901',
          itemKey: 'PAY-99',
          projectKey: 'PAY',
          title: '修复锁冲突',
          stateName: '待办',
          stateCategory: 'todo',
          closed: false,
        },
      ],
    })
    mocks.fetchAiJob.mockResolvedValueOnce(updatedFailedJob)
    dialogStub.vm.$emit(
      'created',
      {
        bug: updatedFailedJob.linkedBugs![0],
        linkedJobIds: ['301', '302'],
        takenOverJobIds: [],
        errorFingerprint: 'a1b2c3d4e5f60718',
        idempotentReplay: false,
      },
      'create',
    )
    await settle()

    expect(mocks.success).toHaveBeenCalledTimes(1)
    expect(wrapper.get('[data-test="ai-detail-linked-bug"]').text()).toContain('PAY-99')
    expect(wrapper.get('[data-test="ai-detail-view-bug"]').text()).toContain('查看修复单 PAY-99')
  })

  it('跨标签切换时不残留上一标签数据或分页，加载中显示骨架屏，失败时展示错误态', async () => {
    const runningJob = makePoolJob({ id: '301', status: 'RUNNING', itemKey: 'STEADTRACK-301' })
    const queuedJob = makePoolJob({
      id: '302',
      status: 'QUEUED',
      itemKey: 'STEADTRACK-302',
    })
    listState = { list: [runningJob], total: 1 }
    summaryState = makeJobSummary({
      pending: 1,
      processing: 1,
      completed: 0,
      exception: 0,
      total: 2,
      active: 2,
      waitingApproval: 0,
    })

    const { wrapper } = await mountPool('/ai-automation?tab=pool')
    expect(wrapper.find('[data-test="ai-pool-job-row"][data-job-id="301"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="ai-pool-pagination"]').text()).toContain('共 1 条')

    // 切到「排队中」，在新请求返回前必须清空上一标签行与分页，并展示骨架屏
    const queuedDeferred = deferred<{ list: AiJob[]; total: number; page: number; size: number }>()
    mocks.listAllAiJobs.mockReturnValueOnce(queuedDeferred.promise)

    await wrapper.get('[data-test="ai-pool-tab-PENDING"]').trigger('click')
    await settle()

    expect(wrapper.find('[data-test="ai-pool-loading"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="ai-pool-job-row"][data-job-id="301"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="ai-pool-pagination"]').exists()).toBe(false)

    queuedDeferred.resolve({ list: [queuedJob], total: 1, page: 1, size: 20 })
    await settle()
    expect(wrapper.find('[data-test="ai-pool-loading"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="ai-pool-job-row"][data-job-id="302"]').exists()).toBe(true)

    // 切到「失败 · 阻塞」且请求失败时，必须展示错误态且绝不残留上一标签行
    mocks.listAllAiJobs.mockRejectedValueOnce(new ApiError({ code: 5000, message: '查询异常' }))
    await wrapper.get('[data-test="ai-pool-tab-EXCEPTION"]').trigger('click')
    await settle()

    expect(wrapper.find('[data-test="ai-pool-load-error"]').text()).toContain('查询异常')
    expect(wrapper.find('[data-test="ai-pool-job-row"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="ai-pool-pagination"]').exists()).toBe(false)
  })

  it('任务池计数由后端汇总驱动，且执行操作后联动刷新列表、汇总与全局配置', async () => {
    const runningJob = makePoolJob({
      id: '401',
      status: 'RUNNING',
      itemKey: 'STEADTRACK-401',
      canCancel: true,
    })
    mocks.listAllAiJobs.mockImplementation(
      async (params: { view?: string; status?: string; size?: number } = {}) => {
        if (params.size === 100) {
          return {
            list: [
              runningJob,
              makePoolJob({ id: '402', status: 'RUNNING', itemKey: 'STEADTRACK-402' }),
            ],
            total: 2,
            page: 1,
            size: 100,
          }
        }
        return { list: listState.list, total: listState.total, page: 1, size: 20 }
      },
    )
    listState = { list: [runningJob], total: 1 }
    summaryState = makeJobSummary({
      pending: 0,
      processing: 1,
      completed: 0,
      exception: 0,
      total: 1,
      active: 1,
      waitingApproval: 0,
    })

    // 先访问执行拓扑再切到任务池，确认任务池角标由后端汇总驱动
    const { wrapper } = await mountPool('/ai-automation')
    await wrapper.get('[data-test="ai-subtab-pool"]').trigger('click')
    await settle()

    expect(wrapper.get('[data-test="ai-pool-count-PROCESSING"]').text()).toBe('1')

    // 执行取消操作后，同时失效并重拉 list / summary / globalConfig
    listState = { list: [], total: 0 }
    summaryState = makeJobSummary({
      pending: 0,
      processing: 0,
      completed: 0,
      exception: 1,
      total: 1,
      active: 0,
      waitingApproval: 0,
    })
    const summaryBefore = mocks.fetchAiJobSummary.mock.calls.length
    const globalBefore = mocks.fetchGlobalAiConfig.mock.calls.length
    const listBefore = mocks.listAllAiJobs.mock.calls.length

    await wrapper.get('[data-test="ai-job-cancel"]').trigger('click')
    await settle()

    expect(mocks.cancelAiJob).toHaveBeenCalledWith('401', '测试原因')
    expect(mocks.fetchAiJobSummary.mock.calls.length).toBeGreaterThan(summaryBefore)
    expect(mocks.fetchGlobalAiConfig.mock.calls.length).toBeGreaterThan(globalBefore)
    expect(mocks.listAllAiJobs.mock.calls.length).toBeGreaterThan(listBefore)
    expect(wrapper.get('[data-test="ai-pool-count-PROCESSING"]').text()).toBe('0')
    expect(wrapper.get('[data-test="ai-pool-count-ALL"]').text()).toBe('0')
    expect(wrapper.get('[data-test="ai-pool-count-EXCEPTION"]').text()).toBe('1')
  })

  it('自动轮询周期内同步最新列表与汇总；页面隐藏时暂停轮询，回到前台立即刷新', async () => {
    vi.useFakeTimers()
    const runningJob = makePoolJob({ id: '501', status: 'RUNNING', itemKey: 'STEADTRACK-501' })
    listState = { list: [runningJob], total: 1 }
    summaryState = makeJobSummary({
      pending: 0,
      processing: 1,
      completed: 0,
      exception: 0,
      total: 1,
      active: 1,
      waitingApproval: 0,
    })

    const { wrapper } = await mountPool('/ai-automation?tab=pool')
    expect(wrapper.find('[data-test="ai-pool-job-row"][data-job-id="501"]').exists()).toBe(true)
    expect(wrapper.get('[data-test="ai-pool-count-PROCESSING"]').text()).toBe('1')

    // 后端任务流转完成后，无需手动刷新，等待一个轮询周期自动更新
    listState = { list: [], total: 0 }
    summaryState = makeJobSummary({
      pending: 0,
      processing: 0,
      completed: 1,
      exception: 0,
      total: 1,
      active: 0,
      waitingApproval: 0,
    })
    await vi.advanceTimersByTimeAsync(AI_POOL_POLL_INTERVAL_MS + 100)
    await settle()

    expect(wrapper.find('[data-test="ai-pool-empty"]').exists()).toBe(true)
    expect(wrapper.get('[data-test="ai-pool-count-PROCESSING"]').text()).toBe('0')
    expect(wrapper.get('[data-test="ai-pool-count-COMPLETED"]').text()).toBe('1')

    // 页面切到后台：停止无效轮询
    Object.defineProperty(document, 'visibilityState', {
      configurable: true,
      value: 'hidden',
    })
    document.dispatchEvent(new Event('visibilitychange'))
    await settle()

    const listCallsWhileHidden = mocks.listAllAiJobs.mock.calls.length
    const summaryCallsWhileHidden = mocks.fetchAiJobSummary.mock.calls.length
    await vi.advanceTimersByTimeAsync(AI_POOL_POLL_INTERVAL_MS * 3)
    await settle()
    expect(mocks.listAllAiJobs.mock.calls.length).toBe(listCallsWhileHidden)
    expect(mocks.fetchAiJobSummary.mock.calls.length).toBe(summaryCallsWhileHidden)

    // 页面切回前台：立即自动刷新最新状态
    const newJob = makePoolJob({ id: '502', status: 'QUEUED', itemKey: 'STEADTRACK-502' })
    listState = { list: [newJob], total: 1 }
    summaryState = makeJobSummary({
      pending: 1,
      processing: 0,
      completed: 1,
      exception: 0,
      total: 2,
      active: 1,
      waitingApproval: 0,
    })
    Object.defineProperty(document, 'visibilityState', {
      configurable: true,
      value: 'visible',
    })
    document.dispatchEvent(new Event('visibilitychange'))
    await settle()

    expect(mocks.listAllAiJobs.mock.calls.length).toBeGreaterThan(listCallsWhileHidden)
    expect(mocks.fetchAiJobSummary.mock.calls.length).toBeGreaterThan(summaryCallsWhileHidden)
    expect(wrapper.find('[data-test="ai-pool-job-row"][data-job-id="502"]').exists()).toBe(true)
    expect(wrapper.get('[data-test="ai-pool-count-PENDING"]').text()).toBe('1')

    wrapper.unmount()
  })

  it('快速连续切换标签时慢请求滞后返回不会覆盖当前标签数据（无竞态串数）', async () => {
    const activeJob = makePoolJob({ id: '601', status: 'RUNNING', itemKey: 'STEADTRACK-601' })
    const queuedJob = makePoolJob({
      id: '602',
      status: 'QUEUED',
      itemKey: 'STEADTRACK-602',
    })
    const failedJob = makePoolJob({ id: '603', status: 'FAILED', itemKey: 'STEADTRACK-603' })

    const pendingDeferred = deferred<{ list: AiJob[]; total: number; page: number; size: number }>()
    mocks.listAllAiJobs.mockImplementation(
      async (params: { view?: string; status?: string; page?: number; size?: number } = {}) => {
        if (params.view === 'PENDING') {
          return pendingDeferred.promise
        }
        if (params.view === 'EXCEPTION') {
          return { list: [failedJob], total: 1, page: 1, size: 20 }
        }
        return { list: [activeJob], total: 3, page: 1, size: 20 }
      },
    )
    summaryState = makeJobSummary({
      pending: 1,
      processing: 1,
      completed: 0,
      exception: 1,
      total: 3,
      active: 2,
      waitingApproval: 0,
    })

    const { wrapper } = await mountPool('/ai-automation?tab=pool')
    expect(wrapper.find('[data-test="ai-pool-job-row"][data-job-id="601"]').exists()).toBe(true)

    // 先切到「排队中」（慢请求挂起），再立刻切到「失败 · 阻塞」（快请求立即返回）
    await wrapper.get('[data-test="ai-pool-tab-PENDING"]').trigger('click')
    await settle()
    expect(wrapper.find('[data-test="ai-pool-loading"]').exists()).toBe(true)

    await wrapper.get('[data-test="ai-pool-tab-EXCEPTION"]').trigger('click')
    await settle()
    expect(wrapper.find('[data-test="ai-pool-job-row"][data-job-id="603"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="ai-pool-pagination"]').text()).toContain('共 1 条')

    // 滞后的「排队中」慢请求返回，绝不能覆盖当前「失败 · 阻塞」列表
    pendingDeferred.resolve({ list: [queuedJob], total: 1, page: 1, size: 20 })
    await settle()
    expect(wrapper.find('[data-test="ai-pool-job-row"][data-job-id="603"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="ai-pool-job-row"][data-job-id="602"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="ai-pool-pagination"]').text()).toContain('共 1 条')
  })

  it('从执行拓扑操作任务后切回任务池，不闪现切走前的过期任务行', async () => {
    const failedJob = makePoolJob({
      id: '701',
      status: 'FAILED',
      itemKey: 'STEADTRACK-701',
      canRetry: true,
    })
    let poolJobs: AiJob[] = [failedJob]
    const reloadPoolDeferred = deferred<{
      list: AiJob[]
      total: number
      page: number
      size: number
    }>()
    let poolFetchCount = 0

    mocks.listAllAiJobs.mockImplementation(
      async (params: { view?: string; size?: number } = {}) => {
        if (params.size === 100) {
          return { list: poolJobs, total: poolJobs.length, page: 1, size: 100 }
        }
        poolFetchCount += 1
        if (poolFetchCount === 2) {
          return reloadPoolDeferred.promise
        }
        return { list: poolJobs, total: poolJobs.length, page: 1, size: 20 }
      },
    )
    summaryState = makeJobSummary({
      pending: 0,
      processing: 0,
      completed: 0,
      exception: 1,
      total: 1,
      active: 0,
      waitingApproval: 0,
    })

    const { wrapper } = await mountPool('/ai-automation?tab=pool')
    expect(wrapper.find('[data-test="ai-pool-job-row"][data-job-id="701"]').exists()).toBe(true)

    // 切去执行拓扑，在拓扑打开抽屉并触发重试
    await wrapper.get('[data-test="ai-subtab-topology"]').trigger('click')
    await settle()
    poolJobs = []
    summaryState = makeJobSummary({
      pending: 1,
      processing: 0,
      completed: 0,
      exception: 0,
      total: 1,
      active: 1,
      waitingApproval: 0,
    })
    mocks.fetchAiJob.mockResolvedValueOnce(failedJob).mockResolvedValueOnce(
      makePoolJob({
        id: '701',
        status: 'QUEUED',
        itemKey: 'STEADTRACK-701',
        canRetry: false,
      }),
    )
    wrapper.findComponent(TopologyPanelStub).vm.$emit('select-job', failedJob)
    await settle()
    const retryBtn = wrapper
      .findAll('[data-test="ai-job-detail"] .drawer-foot button')
      .find((btn) => btn.text().includes('重试任务'))
    expect(retryBtn).toBeTruthy()
    await retryBtn!.trigger('click')
    await settle()
    expect(wrapper.find('[data-test="ai-retry-dialog"]').exists()).toBe(true)
    await wrapper.get('[data-test="ai-retry-feedback"]').setValue('测试原因')
    await wrapper.get('[data-test="ai-retry-confirm"]').trigger('click')
    await settle()
    expect(mocks.retryAiJob).toHaveBeenCalledWith('701', {
      feedback: '测试原因',
      idempotencyKey: expect.stringMatching(/^retry-/),
    })

    // 切回任务池：新请求返回前展示骨架屏，绝不闪现旧 #701 或过期分页条
    await wrapper.get('[data-test="ai-subtab-pool"]').trigger('click')
    await settle()
    expect(wrapper.find('[data-test="ai-pool-loading"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="ai-pool-job-row"][data-job-id="701"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="ai-pool-pagination"]').exists()).toBe(false)

    reloadPoolDeferred.resolve({ list: [], total: 0, page: 1, size: 20 })
    await settle()
    expect(wrapper.find('[data-test="ai-pool-empty"]').exists()).toBe(true)
    expect(wrapper.get('[data-test="ai-pool-count-EXCEPTION"]').text()).toBe('0')
  })

  it('切回已访问过的旧标签时不闪现历史缓存行，且同筛选翻页期间保留分页总数防抖', async () => {
    const activeOld = makePoolJob({ id: '751', status: 'RUNNING', itemKey: 'STEADTRACK-751' })
    const activeFresh = makePoolJob({ id: '752', status: 'QUEUED', itemKey: 'STEADTRACK-752' })
    const activePage2 = makePoolJob({ id: '753', status: 'RUNNING', itemKey: 'STEADTRACK-753' })
    const processingJob = makePoolJob({
      id: '754',
      status: 'RUNNING',
      itemKey: 'STEADTRACK-754',
    })

    const activeReturnDeferred = deferred<{
      list: AiJob[]
      total: number
      page: number
      size: number
    }>()
    const page2Deferred = deferred<{
      list: AiJob[]
      total: number
      page: number
      size: number
    }>()
    let activePage1Calls = 0

    mocks.listAllAiJobs.mockImplementation(
      async (params: { view?: string; status?: string; page?: number; size?: number } = {}) => {
        if (params.view === 'PROCESSING') {
          return { list: [processingJob], total: 1, page: 1, size: 20 }
        }
        if (params.view === 'ACTIVE' && params.page === 2) {
          return page2Deferred.promise
        }
        activePage1Calls += 1
        if (activePage1Calls === 1) {
          return { list: [activeOld], total: 25, page: 1, size: 20 }
        }
        return activeReturnDeferred.promise
      },
    )

    const { wrapper } = await mountPool('/ai-automation?tab=pool')
    expect(wrapper.find('[data-test="ai-pool-job-row"][data-job-id="751"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="ai-pool-pagination"]').text()).toContain('共 25 条')

    // 切到「执行中」，再切回「当前活跃」（此时 query cache 中已有 activeOld）
    await wrapper.get('[data-test="ai-pool-tab-PROCESSING"]').trigger('click')
    await settle()
    expect(wrapper.find('[data-test="ai-pool-job-row"][data-job-id="754"]').exists()).toBe(true)

    await wrapper.get('[data-test="ai-pool-tab-ALL"]').trigger('click')
    await settle()
    expect(wrapper.find('[data-test="ai-pool-loading"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="ai-pool-job-row"][data-job-id="751"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="ai-pool-job-row"][data-job-id="754"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="ai-pool-pagination"]').exists()).toBe(false)

    activeReturnDeferred.resolve({ list: [activeFresh], total: 25, page: 1, size: 20 })
    await settle()
    expect(wrapper.find('[data-test="ai-pool-job-row"][data-job-id="752"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="ai-pool-pagination"]').text()).toContain('共 25 条')

    // 同筛选条件翻到第 2 页：加载期间展示骨架屏、不残留第 1 页行，但分页总数保持防抖不消失
    wrapper.findComponent(PaginationStub).vm.$emit('current-change', 2)
    await settle()
    expect(wrapper.find('[data-test="ai-pool-loading"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="ai-pool-job-row"][data-job-id="752"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="ai-pool-pagination"]').text()).toContain('共 25 条')

    page2Deferred.resolve({ list: [activePage2], total: 25, page: 2, size: 20 })
    await settle()
    expect(wrapper.find('[data-test="ai-pool-loading"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="ai-pool-job-row"][data-job-id="753"]').exists()).toBe(true)
  })

  it('窗口聚焦自动刷新最新状态，且 visibilitychange 与 focus 连发时去重不重复请求', async () => {
    vi.useFakeTimers()
    vi.setSystemTime(new Date('2026-12-23T06:00:00Z'))
    listState = { list: [makePoolJob({ id: '801', status: 'RUNNING' })], total: 1 }
    summaryState = makeJobSummary({
      pending: 0,
      processing: 1,
      completed: 0,
      exception: 0,
      total: 1,
      active: 1,
      waitingApproval: 0,
    })

    const { wrapper } = await mountPool('/ai-automation?tab=pool')
    const callsBeforeFocus = mocks.listAllAiJobs.mock.calls.length

    // 推进超过节流窗口，触发 window.focus（分屏场景，visibilityState 始终为 visible）
    vi.advanceTimersByTime(1000)
    listState = { list: [makePoolJob({ id: '802', status: 'QUEUED' })], total: 1 }
    window.dispatchEvent(new Event('focus'))
    await settle()

    expect(mocks.listAllAiJobs.mock.calls.length).toBe(callsBeforeFocus + 1)
    expect(wrapper.find('[data-test="ai-pool-job-row"][data-job-id="802"]').exists()).toBe(true)

    // 模拟切标签页回来时 visibilitychange 与 focus 同一时刻连发：只发一次请求
    vi.advanceTimersByTime(1000)
    Object.defineProperty(document, 'visibilityState', {
      configurable: true,
      value: 'hidden',
    })
    document.dispatchEvent(new Event('visibilitychange'))
    await settle()

    const callsBeforeReturn = mocks.listAllAiJobs.mock.calls.length
    Object.defineProperty(document, 'visibilityState', {
      configurable: true,
      value: 'visible',
    })
    document.dispatchEvent(new Event('visibilitychange'))
    window.dispatchEvent(new Event('focus'))
    await settle()

    expect(mocks.listAllAiJobs.mock.calls.length).toBe(callsBeforeReturn + 1)
    wrapper.unmount()
  })

  it('执行拓扑支持自动轮询与后台暂停；配置类静态页签不触发无效轮询', async () => {
    vi.useFakeTimers()
    let topoJobs: AiJob[] = [makePoolJob({ id: '901', status: 'RUNNING', itemKey: 'STEADTRACK-901' })]
    mocks.listAllAiJobs.mockImplementation(
      async (params: { size?: number } = {}) => ({
        list: topoJobs,
        total: topoJobs.length,
        page: 1,
        size: params.size ?? 100,
      }),
    )

    const { wrapper } = await mountPool('/ai-automation')
    expect(
      (wrapper.findComponent(TopologyPanelStub).props('jobs') as AiJob[]).map((j) => j.id),
    ).toEqual(['901'])

    // 拓扑自动轮询同步最新任务
    topoJobs = [makePoolJob({ id: '902', status: 'QUEUED', itemKey: 'STEADTRACK-902' })]
    await vi.advanceTimersByTimeAsync(AI_POOL_POLL_INTERVAL_MS + 100)
    await settle()
    expect(
      (wrapper.findComponent(TopologyPanelStub).props('jobs') as AiJob[]).map((j) => j.id),
    ).toEqual(['902'])

    // 切换到全局配置页签：暂停自动轮询
    await wrapper.get('[data-test="ai-subtab-global"]').trigger('click')
    await settle()
    const summaryCallsOnGlobal = mocks.fetchAiJobSummary.mock.calls.length
    const globalCallsOnGlobal = mocks.fetchGlobalAiConfig.mock.calls.length
    await vi.advanceTimersByTimeAsync(AI_POOL_POLL_INTERVAL_MS * 3)
    await settle()
    expect(mocks.fetchAiJobSummary.mock.calls.length).toBe(summaryCallsOnGlobal)
    expect(mocks.fetchGlobalAiConfig.mock.calls.length).toBe(globalCallsOnGlobal)

    wrapper.unmount()
  })

  it('已打开时间线抽屉的运行中任务流转完成移出活跃列表后，抽屉自动静默同步为成功态', async () => {
    vi.useFakeTimers()
    const runningJob = makePoolJob({
      id: '951',
      status: 'RUNNING',
      itemKey: 'STEADTRACK-951',
      updatedAt: '2026-12-23T06:00:00Z',
    })
    const succeededJob = makePoolJob({
      id: '951',
      status: 'SUCCEEDED',
      itemKey: 'STEADTRACK-951',
      updatedAt: '2026-12-23T06:00:10Z',
      events: [makeJobEvent({ id: 'e951', message: '发布完成' })],
    })
    listState = { list: [runningJob], total: 1 }
    mocks.fetchAiJob.mockResolvedValueOnce(runningJob).mockResolvedValueOnce(succeededJob)

    const { wrapper } = await mountPool('/ai-automation?tab=pool')
    await wrapper.get('[data-test="ai-job-view-events"]').trigger('click')
    await settle()
    expect((wrapper.findComponent(TimelineStub).props('job') as AiJob).status).toBe('RUNNING')

    // 后端推进为 SUCCEEDED 后该任务离开 ACTIVE 列表，自动轮询应静默拉取抽屉最新状态
    listState = { list: [], total: 0 }
    await vi.advanceTimersByTimeAsync(AI_POOL_POLL_INTERVAL_MS + 100)
    await settle()

    expect(mocks.fetchAiJob).toHaveBeenCalledTimes(2)
    expect((wrapper.findComponent(TimelineStub).props('job') as AiJob).status).toBe('SUCCEEDED')
    expect(wrapper.find('[data-test="timeline-event"]').text()).toBe('发布完成')

    wrapper.unmount()
  })

  it('页头刷新按钮与任务池筛选按钮使用默认 34px 尺寸，与同排控件对齐', async () => {
    const { wrapper } = await mountPool('/ai-automation?tab=pool&q=PAY')

    expect(wrapper.get('[data-test="ai-pool-refresh"]').attributes('data-size')).toBe('default')
    expect(wrapper.get('[data-test="ai-pool-filter-more"]').attributes('data-size')).toBe('default')
    expect(wrapper.get('[data-test="ai-pool-filter-submit"]').attributes('data-size')).toBe('default')
    expect(wrapper.get('[data-test="ai-pool-filter-reset"]').attributes('data-size')).toBe('default')
  })

  it('次要筛选收进更多筛选浮层：展示数量角标、已收起筛选标签，支持单项移除与一键清空', async () => {
    const { wrapper, router } = await mountPool(
      '/ai-automation?tab=pool&projectKey=NAV&status=FAILED&itemType=BUG&stage=TESTING',
    )

    expect(wrapper.get('[data-test="ai-pool-filter-more-count"]').text()).toBe('2')
    const chips = wrapper.get('[data-test="ai-pool-active-chips"]')
    expect(chips.get('[data-test="ai-pool-chip-item-type"]').text()).toContain('类型：Bug')
    expect(chips.get('[data-test="ai-pool-chip-stage"]').text()).toContain('阶段：AI 测试')

    await wrapper.get('[data-test="ai-pool-chip-close-item-type"]').trigger('click')
    await settle()
    expect(router.currentRoute.value.query).toEqual({
      tab: 'pool',
      projectKey: 'NAV',
      status: 'FAILED',
      stage: 'TESTING',
    })
    expect(wrapper.get('[data-test="ai-pool-filter-more-count"]').text()).toBe('1')
    expect(wrapper.find('[data-test="ai-pool-chip-item-type"]').exists()).toBe(false)
    expect(wrapper.get('[data-test="ai-pool-chip-stage"]').text()).toContain('阶段：AI 测试')

    await wrapper.get('[data-test="ai-pool-more-clear"]').trigger('click')
    await settle()
    expect(router.currentRoute.value.query).toEqual({
      tab: 'pool',
      projectKey: 'NAV',
      status: 'FAILED',
    })
    expect(wrapper.find('[data-test="ai-pool-filter-more-count"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="ai-pool-active-chips"]').exists()).toBe(false)
  })

  it('瘦身去耦：移除旧合并任务集操作面板与确认合并按钮，保留只读联合发布徽标、发布台跳转与 3 阶段流转对齐', async () => {
    const acceptedWithRelease = makePoolJob({
      id: '881',
      projectKey: 'PAY',
      itemKey: 'PAY-881',
      stage: 'ACCEPTANCE',
      stageLabel: 'AI 验收',
      status: 'SUCCEEDED',
      canApproveRelease: true,
      result: {
        jointIterationId: '900',
        jointIterationKey: 'JI-12',
        jointIterationStatus: 'ACTIVE',
      },
    })
    const legacyReleaseJob = makePoolJob({
      id: '882',
      projectKey: 'PAY',
      itemKey: 'PAY-882',
      stage: 'RELEASE',
      stageLabel: 'AI 发布',
      status: 'SUCCEEDED',
    })
    listState = { list: [acceptedWithRelease, legacyReleaseJob], total: 2 }

    const { wrapper } = await mountPool('/ai-automation?tab=pool')

    // 彻底移除旧 STEADTRACK-99 合并任务集操作面板与新建按钮
    expect(wrapper.find('[data-test="ai-pool-merge-sets"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="merge-set-new"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="merge-set-card"]').exists()).toBe(false)

    // 阶段筛选选项保留 CODING/TESTING/ACCEPTANCE 并对 RELEASE 标记历史只读
    const stageOptions = wrapper
      .get('[data-test="ai-pool-filter-stage"]')
      .findAll('option')
      .map((opt) => opt.text())
    expect(stageOptions).toContain('AI 开发')
    expect(stageOptions).toContain('AI 测试')
    expect(stageOptions).toContain('AI 验收')
    expect(stageOptions).toContain('AI 发布（历史只读）')

    // 常规验收完成任务：展示 4 段进度条、只读联合发布关联徽标与前往项目发布台链接，无确认合并按钮
    const row1 = jobRow(wrapper, '881')
    expect(row1.get('[data-test="ai-job-pipe-segs"]').attributes('data-total-steps')).toBe('4')
    expect(row1.find('[data-test="ai-job-approve"]').exists()).toBe(false)
    const releaseBadge = row1.get('[data-test="ai-job-joint-release-badge"]')
    expect(releaseBadge.text()).toContain('JI-12')
    expect(releaseBadge.text()).toContain('进行中')
    expect(releaseBadge.attributes('href')).toBe('/projects/PAY/releases/900')
    expect(row1.get('[data-test="ai-job-release-console"]').attributes('href')).toBe(
      '/projects/PAY/releases/900',
    )

    // 历史 RELEASE 任务：仅做只读兼容展示（5 段 + 历史只读标注）
    const row2 = jobRow(wrapper, '882')
    expect(row2.get('[data-test="ai-job-stage"]').text()).toBe('AI 发布（历史只读）')
    expect(row2.get('[data-test="ai-job-pipe-segs"]').attributes('data-total-steps')).toBe('5')

    // 详情抽屉内已关联具体联合发布集时仅保留单一精准直达链接，不重复显示通用发布台链接
    mocks.fetchAiJob.mockResolvedValueOnce(acceptedWithRelease)
    await row1.get('[data-test="ai-job-view-events"]').trigger('click')
    await settle()
    const drawer = wrapper.get('[data-test="ai-job-detail"]')
    expect(drawer.get('[data-test="ai-detail-joint-release-badge"]').text()).toContain('JI-12')
    expect(drawer.find('[data-test="ai-detail-release-console"]').exists()).toBe(false)
    expect(drawer.get('.drawer-foot').text()).not.toContain('确认合并')
  })

  describe('心跳探活与自动同步（STEADTRACK-46）', () => {
    const originalVisibilityDescriptor = Object.getOwnPropertyDescriptor(
      Document.prototype,
      'visibilityState',
    )

    function setDocumentVisibility(state: DocumentVisibilityState): void {
      Object.defineProperty(document, 'visibilityState', {
        configurable: true,
        get: () => state,
      })
      document.dispatchEvent(new Event('visibilitychange'))
    }

    afterEach(() => {
      vi.useRealTimers()
      if (originalVisibilityDescriptor) {
        Object.defineProperty(Document.prototype, 'visibilityState', originalVisibilityDescriptor)
      }
      // 移除实例级属性覆盖
      delete (document as unknown as Record<string, unknown>).visibilityState
    })

    it('存在活动任务时按心跳周期自动同步列表、汇总与展开时间线（静默不闪烁），全部终态后切换 30 秒低频', async () => {
      vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })
      const running = makePoolJob({
        id: '201',
        status: 'RUNNING',
        eventSummary: '执行中：初始化工作区',
      })
      listState = { list: [running], total: 1 }
      summaryState = makeJobSummary({
        pending: 0,
        processing: 1,
        completed: 0,
        exception: 0,
        total: 1,
      })
      mocks.fetchGlobalAiConfig.mockResolvedValue(
        makeGlobalConfig({
          executorConfig: {
            ...makeGlobalConfig().executorConfig,
            heartbeatIntervalSeconds: 15,
          },
        }),
      )

      const { wrapper } = await mountPool()

      expect(wrapper.get('[data-test="ai-pool-sync-status"]').text()).toContain('每 7 秒自动同步')
      expect(wrapper.get('[data-test="ai-pool-sync-status"]').attributes('data-interval-ms')).toBe(
        '7000',
      )
      expect(wrapper.find('[data-test="ai-pool-last-synced"]').exists()).toBe(true)

      // 展开时间线详情
      const initialDetail = makePoolJob({
        id: '201',
        status: 'RUNNING',
        events: [makeJobEvent({ id: 'ev-1', message: '拉取代码完成' })],
      })
      mocks.fetchAiJob.mockResolvedValueOnce(initialDetail)
      await wrapper.get('[data-test="ai-job-view-events"]').trigger('click')
      await settle()
      expect(
        wrapper
          .findComponent(TimelineStub)
          .findAll('[data-test="timeline-event"]')
          .map((n) => n.text()),
      ).toEqual(['拉取代码完成'])

      // 准备下一轮静默刷新数据：详情更新且静默期间不置 loading=true
      const silentDetailPending = deferred<AiJob>()
      mocks.fetchAiJob.mockReturnValueOnce(silentDetailPending.promise)
      const updatedRunning = makePoolJob({
        id: '201',
        status: 'RUNNING',
        eventSummary: '执行中：运行单测',
      })
      listState = { list: [updatedRunning], total: 1 }
      summaryState = makeJobSummary({
        pending: 1,
        processing: 1,
        completed: 0,
        exception: 0,
        total: 2,
      })

      const listCallsBefore = mocks.listAllAiJobs.mock.calls.length
      const summaryCallsBefore = mocks.fetchAiJobSummary.mock.calls.length
      const detailCallsBefore = mocks.fetchAiJob.mock.calls.length

      vi.advanceTimersByTime(7000)
      await settle()

      expect(mocks.listAllAiJobs.mock.calls.length).toBe(listCallsBefore + 1)
      expect(mocks.fetchAiJobSummary.mock.calls.length).toBe(summaryCallsBefore + 1)
      expect(mocks.fetchAiJob.mock.calls.length).toBe(detailCallsBefore + 1)
      // 静默刷新不闪烁 loading
      expect(wrapper.findComponent(TimelineStub).props('loading')).toBe(false)
      expect(wrapper.get('[data-test="ai-pool-count-PENDING"]').text()).toBe('1')
      expect(wrapper.get('[data-test="ai-job-event-summary"]').text()).toContain('运行单测')

      silentDetailPending.resolve(
        makePoolJob({
          id: '201',
          status: 'RUNNING',
          events: [
            makeJobEvent({ id: 'ev-1', message: '拉取代码完成' }),
            makeJobEvent({ id: 'ev-2', message: '单测通过' }),
          ],
        }),
      )
      await settle()
      expect(
        wrapper
          .findComponent(TimelineStub)
          .findAll('[data-test="timeline-event"]')
          .map((n) => n.text()),
      ).toEqual(['拉取代码完成', '单测通过'])

      // 静默详情刷新偶发失败时保留已有时间线，不展示详情错误打断查看
      const succeeded = makePoolJob({
        id: '201',
        status: 'SUCCEEDED',
        eventSummary: '执行成功',
      })
      listState = { list: [succeeded], total: 1 }
      summaryState = makeJobSummary({
        pending: 0,
        processing: 0,
        completed: 1,
        exception: 0,
        total: 1,
      })
      mocks.fetchAiJob.mockRejectedValue(new ApiError({ code: 5000, message: '短暂波动' }))
      vi.advanceTimersByTime(7000)
      await settle()
      expect(wrapper.find('[data-test="ai-job-detail-error"]').exists()).toBe(false)
      expect(
        wrapper
          .findComponent(TimelineStub)
          .findAll('[data-test="timeline-event"]')
          .map((n) => n.text()),
      ).toEqual(['拉取代码完成', '单测通过'])

      // 收起详情后所有任务均为终态，自动降级为 30 秒空闲同步
      await wrapper.get('[data-test="ai-job-view-events"]').trigger('click')
      await settle()
      expect(wrapper.get('[data-test="ai-pool-sync-status"]').text()).toContain('空闲每 30 秒同步')
      expect(wrapper.get('[data-test="ai-pool-sync-status"]').attributes('data-interval-ms')).toBe(
        '30000',
      )

      const callsAtIdle = mocks.listAllAiJobs.mock.calls.length
      vi.advanceTimersByTime(14000)
      await settle()
      expect(mocks.listAllAiJobs.mock.calls.length).toBe(callsAtIdle)

      vi.advanceTimersByTime(16000)
      await settle()
      expect(mocks.listAllAiJobs.mock.calls.length).toBe(callsAtIdle + 1)

      wrapper.unmount()
    })

    it('页面不可见、切离任务池 tab 或组件卸载时停止无效轮询，恢复可见时立即同步', async () => {
      vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })
      listState = { list: [makePoolJob({ id: '202', status: 'QUEUED' })], total: 1 }
      summaryState = makeJobSummary({
        pending: 1,
        processing: 0,
        completed: 0,
        exception: 0,
        total: 1,
      })
      const { wrapper } = await mountPool()

      // 1) 页面不可见：停止轮询
      setDocumentVisibility('hidden')
      await settle()
      expect(wrapper.get('[data-test="ai-pool-sync-status"]').text()).toContain('页面不可见，已暂停')
      const callsWhileHidden = mocks.listAllAiJobs.mock.calls.length
      const summaryWhileHidden = mocks.fetchAiJobSummary.mock.calls.length
      vi.advanceTimersByTime(30000)
      await settle()
      expect(mocks.listAllAiJobs.mock.calls.length).toBe(callsWhileHidden)
      expect(mocks.fetchAiJobSummary.mock.calls.length).toBe(summaryWhileHidden)

      // 2) 页面恢复可见：立即同步一次最新状态
      setDocumentVisibility('visible')
      await settle()
      expect(mocks.listAllAiJobs.mock.calls.length).toBe(callsWhileHidden + 1)
      expect(mocks.fetchAiJobSummary.mock.calls.length).toBe(summaryWhileHidden + 1)

      // 3) 切离任务池 tab：停止轮询并隐藏同步状态条
      await wrapper.get('[data-test="ai-subtab-agents"]').trigger('click')
      await settle()
      expect(wrapper.find('[data-test="ai-pool-sync-bar"]').exists()).toBe(false)
      const callsOnAgentsTab = mocks.listAllAiJobs.mock.calls.length
      const summaryOnAgentsTab = mocks.fetchAiJobSummary.mock.calls.length
      vi.advanceTimersByTime(30000)
      await settle()
      expect(mocks.listAllAiJobs.mock.calls.length).toBe(callsOnAgentsTab)
      expect(mocks.fetchAiJobSummary.mock.calls.length).toBe(summaryOnAgentsTab)

      // 4) 切回任务池并卸载：卸载后彻底清理定时器与监听
      await wrapper.get('[data-test="ai-subtab-pool"]').trigger('click')
      await settle()
      wrapper.unmount()
      const callsAfterUnmount = mocks.listAllAiJobs.mock.calls.length
      vi.advanceTimersByTime(30000)
      setDocumentVisibility('hidden')
      setDocumentVisibility('visible')
      await settle()
      expect(mocks.listAllAiJobs.mock.calls.length).toBe(callsAfterUnmount)
    })

    it('打开操作弹窗或处于 actionPending 时暂缓刷新；支持关闭自动刷新并保留手动刷新', async () => {
      vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })
      listState = { list: [makePoolJob({ id: '203', status: 'PRECHECKING' })], total: 1 }
      summaryState = makeJobSummary({
        pending: 1,
        processing: 0,
        completed: 0,
        exception: 0,
        total: 1,
      })
      const { wrapper } = await mountPool()

      // 1) 打开确认弹窗期间暂缓轮询
      const promptDeferred = deferred<{ value: string }>()
      const cancelDeferred = deferred<AiJob>()
      mocks.prompt.mockReturnValueOnce(promptDeferred.promise)
      mocks.cancelAiJob.mockReturnValueOnce(cancelDeferred.promise)

      await wrapper.get('[data-test="ai-job-cancel"]').trigger('click')
      await settle()
      expect(wrapper.get('[data-test="ai-pool-sync-status"]').text()).toContain('操作中，暂缓同步')
      const callsInDialog = mocks.listAllAiJobs.mock.calls.length
      vi.advanceTimersByTime(20000)
      await settle()
      expect(mocks.listAllAiJobs.mock.calls.length).toBe(callsInDialog)

      // 2) 提交确认进入 actionPending 期间仍暂缓轮询
      promptDeferred.resolve({ value: '暂缓测试' })
      await settle()
      expect(wrapper.get('[data-test="ai-pool-sync-status"]').text()).toContain('操作中，暂缓同步')
      vi.advanceTimersByTime(20000)
      await settle()
      expect(mocks.listAllAiJobs.mock.calls.length).toBe(callsInDialog)

      // 操作结束后恢复自动同步
      cancelDeferred.resolve(makePoolJob({ id: '203', status: 'CANCELED' }))
      await settle()
      await settle()
      expect(wrapper.get('[data-test="ai-pool-sync-status"]').text()).toContain('自动同步')

      // 3) 关闭自动刷新开关：不再轮询，但手动点击「刷新」仍立即同步列表、汇总与展开详情
      mocks.fetchAiJob.mockResolvedValueOnce(makePoolJob({ id: '203', status: 'PRECHECKING' }))
      await wrapper.get('[data-test="ai-job-view-events"]').trigger('click')
      await settle()

      const checkbox = wrapper.get('[data-test="ai-pool-auto-refresh-checkbox"]')
      await checkbox.setValue(false)
      await settle()
      expect(wrapper.get('[data-test="ai-pool-sync-status"]').text()).toContain('自动同步已关闭')

      const callsAutoOff = mocks.listAllAiJobs.mock.calls.length
      const summaryAutoOff = mocks.fetchAiJobSummary.mock.calls.length
      const detailAutoOff = mocks.fetchAiJob.mock.calls.length
      vi.advanceTimersByTime(60000)
      await settle()
      expect(mocks.listAllAiJobs.mock.calls.length).toBe(callsAutoOff)
      expect(mocks.fetchAiJobSummary.mock.calls.length).toBe(summaryAutoOff)
      expect(mocks.fetchAiJob.mock.calls.length).toBe(detailAutoOff)

      mocks.fetchAiJob.mockResolvedValueOnce(
        makePoolJob({
          id: '203',
          status: 'PRECHECKING',
          events: [makeJobEvent({ id: 'ev-manual', message: '手动刷新事件' })],
        }),
      )
      await wrapper.get('[data-test="ai-pool-refresh"]').trigger('click')
      await settle()
      expect(mocks.listAllAiJobs.mock.calls.length).toBe(callsAutoOff + 1)
      expect(mocks.fetchAiJobSummary.mock.calls.length).toBe(summaryAutoOff + 1)
      expect(mocks.fetchAiJob.mock.calls.length).toBe(detailAutoOff + 1)

      wrapper.unmount()
    })

    it('展开的任务离开当前页列表后保留详情并静默同步为终态，降级为空闲周期且不再轮询详情', async () => {
      vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })
      const runningJob = makePoolJob({ id: '210', status: 'RUNNING' })
      listState = { list: [runningJob], total: 1 }
      summaryState = makeJobSummary({
        pending: 0,
        processing: 1,
        completed: 0,
        exception: 0,
        total: 1,
      })
      const { wrapper } = await mountPool()

      mocks.fetchAiJob.mockResolvedValueOnce(
        makePoolJob({
          id: '210',
          status: 'RUNNING',
          events: [makeJobEvent({ id: 'ev-210', message: '执行中事件' })],
        }),
      )
      await wrapper.get('[data-test="ai-job-view-events"]').trigger('click')
      await settle()
      expect(wrapper.find('[data-test="ai-job-detail"]').exists()).toBe(true)

      // 下一轮同步后，任务 #210 已完成并离开列表（替换为已完成的 #211）
      const completedJob = makePoolJob({ id: '211', status: 'SUCCEEDED' })
      listState = { list: [completedJob], total: 1 }
      summaryState = makeJobSummary({
        pending: 0,
        processing: 0,
        completed: 1,
        exception: 0,
        total: 1,
      })
      mocks.fetchAiJob.mockResolvedValueOnce(makePoolJob({ id: '210', status: 'SUCCEEDED' }))

      vi.advanceTimersByTime(7000)
      await settle()

      // 详情保留并静默同步为成功态，同时降级为 30 秒空闲同步
      expect(wrapper.find('[data-test="ai-job-detail"]').exists()).toBe(true)
      expect((wrapper.findComponent(TimelineStub).props('job') as AiJob).status).toBe('SUCCEEDED')
      expect(wrapper.get('[data-test="ai-pool-sync-status"]').text()).toContain('空闲每 30 秒同步')
      expect(wrapper.get('[data-test="ai-pool-sync-status"]').attributes('data-interval-ms')).toBe(
        '30000',
      )

      const detailCallsAfterClosed = mocks.fetchAiJob.mock.calls.length
      vi.advanceTimersByTime(30000)
      await settle()
      // 空闲轮询不应再为已不可见的 #210 发起 fetchAiJob
      expect(mocks.fetchAiJob.mock.calls.length).toBe(detailCallsAfterClosed)

      wrapper.unmount()
    })

    it('初始停留在非任务池 tab 时不轮询，切回任务池后立即同步一次并恢复自动刷新', async () => {
      vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })
      listState = { list: [makePoolJob({ id: '220', status: 'QUEUED' })], total: 1 }
      summaryState = makeJobSummary({
        pending: 1,
        processing: 0,
        completed: 0,
        exception: 0,
        total: 1,
      })
      const { wrapper } = await mountPool('/ai-automation?tab=agents')

      expect(wrapper.find('[data-test="ai-pool-sync-bar"]').exists()).toBe(false)
      const callsOnAgents = mocks.listAllAiJobs.mock.calls.length
      const summaryOnAgents = mocks.fetchAiJobSummary.mock.calls.length

      vi.advanceTimersByTime(30000)
      await settle()
      expect(mocks.listAllAiJobs.mock.calls.length).toBe(callsOnAgents)
      expect(mocks.fetchAiJobSummary.mock.calls.length).toBe(summaryOnAgents)

      // 切回任务池 tab：立即同步一次最新状态，并按活动任务周期继续轮询
      await wrapper.get('[data-test="ai-subtab-pool"]').trigger('click')
      await settle()
      expect(wrapper.find('[data-test="ai-pool-sync-bar"]').exists()).toBe(true)
      expect(mocks.listAllAiJobs.mock.calls.length).toBe(callsOnAgents + 1)
      expect(mocks.fetchAiJobSummary.mock.calls.length).toBe(summaryOnAgents + 1)

      vi.advanceTimersByTime(7000)
      await settle()
      expect(mocks.listAllAiJobs.mock.calls.length).toBe(callsOnAgents + 2)

      wrapper.unmount()
    })

    it('切换展开任务时旧静默请求不会覆盖或阻塞新任务同步；收到 7001 自动停止轮询', async () => {
      vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })
      const jobA = makePoolJob({ id: '230', status: 'RUNNING', itemKey: 'PAY-30' })
      const jobB = makePoolJob({ id: '231', status: 'RUNNING', itemKey: 'PAY-31' })
      listState = { list: [jobA, jobB], total: 2 }
      summaryState = makeJobSummary({
        pending: 0,
        processing: 2,
        completed: 0,
        exception: 0,
        total: 2,
      })
      const { wrapper } = await mountPool()

      // 展开任务 A
      mocks.fetchAiJob.mockResolvedValueOnce(
        makePoolJob({
          id: '230',
          status: 'RUNNING',
          events: [makeJobEvent({ id: 'a-1', message: 'A 初始事件' })],
        }),
      )
      await jobRow(wrapper, '230').get('[data-test="ai-job-view-events"]').trigger('click')
      await settle()

      // 触发一轮静默刷新，让任务 A 的静默请求挂起
      const slowSilentA = deferred<AiJob>()
      mocks.fetchAiJob.mockReturnValueOnce(slowSilentA.promise)
      vi.advanceTimersByTime(7000)
      await settle()

      // 在 A 静默请求未返回时切换展开任务 B
      mocks.fetchAiJob.mockResolvedValueOnce(
        makePoolJob({
          id: '231',
          status: 'RUNNING',
          events: [makeJobEvent({ id: 'b-1', message: 'B 初始事件' })],
        }),
      )
      await jobRow(wrapper, '231').get('[data-test="ai-job-view-events"]').trigger('click')
      await settle()
      expect(wrapper.findComponent(TimelineStub).props('job')).toMatchObject({ id: '231' })

      // 此时手动刷新（A 的旧静默请求仍未结束）：B 的静默刷新不应被阻塞
      mocks.fetchAiJob.mockResolvedValueOnce(
        makePoolJob({
          id: '231',
          status: 'RUNNING',
          events: [
            makeJobEvent({ id: 'b-1', message: 'B 初始事件' }),
            makeJobEvent({ id: 'b-2', message: 'B 最新事件' }),
          ],
        }),
      )
      await wrapper.get('[data-test="ai-pool-refresh"]').trigger('click')
      await settle()
      expect(
        wrapper
          .findComponent(TimelineStub)
          .findAll('[data-test="timeline-event"]')
          .map((n) => n.text()),
      ).toEqual(['B 初始事件', 'B 最新事件'])

      // 旧的 A 响应迟到返回：不应覆盖 B 的详情
      slowSilentA.resolve(
        makePoolJob({
          id: '230',
          status: 'RUNNING',
          events: [makeJobEvent({ id: 'a-late', message: 'A 迟到事件' })],
        }),
      )
      await settle()
      expect(wrapper.findComponent(TimelineStub).props('job')).toMatchObject({ id: '231' })

      // 下一轮静默刷新返回 7001：降级为功能未启用并彻底停止轮询
      mocks.fetchAiJob.mockRejectedValueOnce(new ApiError({ code: 7001, message: 'disabled' }))
      vi.advanceTimersByTime(7000)
      await settle()
      expect(wrapper.find('[data-test="ai-pool-feature-disabled"]').exists()).toBe(true)
      expect(wrapper.find('[data-test="ai-pool-sync-bar"]').exists()).toBe(false)

      const callsAfterDisabled = mocks.listAllAiJobs.mock.calls.length
      vi.advanceTimersByTime(30000)
      await settle()
      expect(mocks.listAllAiJobs.mock.calls.length).toBe(callsAfterDisabled)

      wrapper.unmount()
    })

    it('后台标签页隐藏挂载时不轮询，首次切到可见后立即同步；重新开启自动刷新及更新心跳周期均立即生效', async () => {
      vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })
      listState = { list: [makePoolJob({ id: '240', status: 'RUNNING' })], total: 1 }
      summaryState = makeJobSummary({
        pending: 0,
        processing: 1,
        completed: 0,
        exception: 0,
        total: 1,
      })
      const initialConfig = makeGlobalConfig({
        version: '40',
        executorConfig: {
          ...makeGlobalConfig().executorConfig,
          heartbeatIntervalSeconds: 15,
        },
      })
      mocks.fetchGlobalAiConfig.mockResolvedValue(initialConfig)

      // 1) 在页面初始不可见（后台标签页）状态下挂载：不启动轮询
      Object.defineProperty(document, 'visibilityState', {
        configurable: true,
        get: () => 'hidden',
      })
      const { wrapper } = await mountPool()
      expect(wrapper.get('[data-test="ai-pool-sync-status"]').text()).toContain('页面不可见，已暂停')
      expect(wrapper.get('[data-test="ai-pool-sync-status"]').attributes('data-interval-ms')).toBe('')

      const callsWhileInitiallyHidden = mocks.listAllAiJobs.mock.calls.length
      vi.advanceTimersByTime(30000)
      await settle()
      expect(mocks.listAllAiJobs.mock.calls.length).toBe(callsWhileInitiallyHidden)

      // 2) 首次切到前台可见：立即同步一次，并按 7 秒心跳探活周期继续自动同步
      setDocumentVisibility('visible')
      await settle()
      expect(mocks.listAllAiJobs.mock.calls.length).toBe(callsWhileInitiallyHidden + 1)
      expect(wrapper.get('[data-test="ai-pool-sync-status"]').text()).toContain('每 7 秒自动同步')

      // 3) 关闭自动刷新后再重新开启：重新恢复自动轮询
      const checkbox = wrapper.get('[data-test="ai-pool-auto-refresh-checkbox"]')
      await checkbox.setValue(false)
      await settle()
      const callsWhileOff = mocks.listAllAiJobs.mock.calls.length
      vi.advanceTimersByTime(20000)
      await settle()
      expect(mocks.listAllAiJobs.mock.calls.length).toBe(callsWhileOff)

      await checkbox.setValue(true)
      await settle()
      expect(wrapper.get('[data-test="ai-pool-sync-status"]').text()).toContain('每 7 秒自动同步')
      vi.advanceTimersByTime(7000)
      await settle()
      expect(mocks.listAllAiJobs.mock.calls.length).toBe(callsWhileOff + 1)

      // 4) 在调度配置更新 heartbeatIntervalSeconds=20 后切回任务池，自动刷新周期随心跳配置更新为 10 秒
      await wrapper.get('[data-test="ai-subtab-dispatch"]').trigger('click')
      await settle()
      const updatedConfig: AiGlobalConfig = makeGlobalConfig({
        version: '41',
        executorConfig: {
          ...initialConfig.executorConfig,
          heartbeatIntervalSeconds: 20,
        },
      })
      wrapper.findComponent(DispatchPanelStub).vm.$emit('saved', updatedConfig)
      await settle()

      await wrapper.get('[data-test="ai-subtab-pool"]').trigger('click')
      await settle()
      expect(wrapper.get('[data-test="ai-pool-sync-status"]').text()).toContain('每 10 秒自动同步')
      expect(wrapper.get('[data-test="ai-pool-sync-status"]').attributes('data-interval-ms')).toBe(
        '10000',
      )

      const callsAfterHeartbeatUpdate = mocks.listAllAiJobs.mock.calls.length
      vi.advanceTimersByTime(7000)
      await settle()
      expect(mocks.listAllAiJobs.mock.calls.length).toBe(callsAfterHeartbeatUpdate)

      vi.advanceTimersByTime(3000)
      await settle()
      expect(mocks.listAllAiJobs.mock.calls.length).toBe(callsAfterHeartbeatUpdate + 1)

      wrapper.unmount()
    })
  })

  it('调度与执行配置触发 open-agents 时切换到 Agent 池页签并同步 query.tab=agents', async () => {
    const { wrapper, router } = await mountPool('/ai-automation?tab=dispatch')

    expect(wrapper.find('[data-test="ai-subtab-panel-dispatch"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="ai-subtab-panel-agents"]').exists()).toBe(false)

    wrapper.findComponent(DispatchPanelStub).vm.$emit('open-agents')
    await settle()

    expect(router.currentRoute.value.query.tab).toBe('agents')
    expect(wrapper.find('[data-test="ai-subtab-panel-dispatch"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="ai-subtab-panel-agents"]').exists()).toBe(true)
  })

  it('任务池人工指派入口：非处理中且非完成状态可见，RUNNING/WAITING_APPROVAL/SUCCEEDED 不可见，并展示指定节点与实际执行器', async () => {
    const statuses: Array<{ id: string; status: AiJob['status']; expectAssign: boolean }> = [
      { id: '201', status: 'QUEUED', expectAssign: true },
      { id: '202', status: 'PRECHECKING', expectAssign: true },
      { id: '203', status: 'WAITING_HUMAN', expectAssign: true },
      { id: '204', status: 'FAILED', expectAssign: true },
      { id: '205', status: 'CANCELED', expectAssign: true },
      { id: '206', status: 'RUNNING', expectAssign: false },
      { id: '207', status: 'WAITING_APPROVAL', expectAssign: false },
      { id: '208', status: 'SUCCEEDED', expectAssign: false },
    ]
    listState = {
      list: statuses.map((item) =>
        makePoolJob({
          id: item.id,
          status: item.status,
          targetNode: item.id === '201' ? 'win-gemini' : null,
          leaseOwner: item.id === '206' ? 'win-gemini' : null,
        }),
      ),
      total: statuses.length,
    }
    const { wrapper } = await mountPool()

    for (const item of statuses) {
      const row = jobRow(wrapper, item.id)
      expect(row.find('[data-test="ai-job-assign"]').exists()).toBe(item.expectAssign)
    }

    const queuedRow = jobRow(wrapper, '201')
    expect(queuedRow.get('[data-test="ai-job-target-node"]').text()).toContain('win-gemini')
    expect(queuedRow.get('[data-test="ai-job-executor"]').text()).toContain('—')

    const runningRow = jobRow(wrapper, '206')
    expect(runningRow.get('[data-test="ai-job-target-node"]').text()).toContain('—')
    expect(runningRow.get('[data-test="ai-job-executor"]').text()).toContain('win-gemini')
  })

  it('点击「指派节点」打开弹窗，确认指派后刷新任务池与展开的详情时间线', async () => {
    const job = makePoolJob({
      id: '301',
      status: 'QUEUED',
      targetNode: null,
      leaseOwner: null,
      canAssign: true,
    })
    listState = { list: [job], total: 1 }
    mocks.fetchAiJob.mockResolvedValueOnce(
      makePoolJob({
        id: '301',
        status: 'QUEUED',
        targetNode: null,
        events: [makeJobEvent({ id: 'e1', message: '任务已创建' })],
      }),
    )

    const { wrapper } = await mountPool()

    // 先展开详情时间线
    await jobRow(wrapper, '301').get('[data-test="ai-job-view-events"]').trigger('click')
    await settle()
    expect(wrapper.find('[data-test="ai-job-detail"]').exists()).toBe(true)

    // 点击「指派节点」打开弹窗
    await jobRow(wrapper, '301').get('[data-test="ai-job-assign"]').trigger('click')
    await settle()
    const dialog = wrapper.findComponent(AssignNodeDialogStub)
    expect(dialog.props('modelValue')).toBe(true)
    expect(dialog.props('job')).toMatchObject({ id: '301' })
    expect((dialog.props('nodes') as unknown[]).length).toBe(2)

    // 模拟指派成功回传
    const assigned = makePoolJob({
      id: '301',
      status: 'QUEUED',
      targetNode: 'win-gemini',
      events: [
        makeJobEvent({ id: 'e1', message: '任务已创建' }),
        makeJobEvent({ id: 'e2', eventType: 'NODE_ASSIGNED', message: '已人工指派执行节点：win-gemini' }),
      ],
    })
    listState = { list: [assigned], total: 1 }
    mocks.fetchAiJob.mockResolvedValueOnce(assigned)
    const listCallsBefore = mocks.listAllAiJobs.mock.calls.length
    const summaryCallsBefore = mocks.fetchAiJobSummary.mock.calls.length

    dialog.vm.$emit('assigned', assigned)
    await settle()

    expect(mocks.success).toHaveBeenCalledWith('已将任务 #301 指派给节点 win-gemini')
    expect(mocks.listAllAiJobs.mock.calls.length).toBeGreaterThan(listCallsBefore)
    expect(mocks.fetchAiJobSummary.mock.calls.length).toBeGreaterThan(summaryCallsBefore)
    expect(mocks.fetchAiJob).toHaveBeenLastCalledWith('301')
    expect(jobRow(wrapper, '301').get('[data-test="ai-job-target-node"]').text()).toContain(
      'win-gemini',
    )
    expect(
      wrapper
        .findComponent(TimelineStub)
        .findAll('[data-test="timeline-event"]')
        .map((node) => node.text()),
    ).toContain('已人工指派执行节点：win-gemini')
  })

  it('FAILED 任务指派节点后创建新任务并重新入队：提示新任务编号并刷新列表、汇总与原任务时间线', async () => {
    const failedJob = makePoolJob({
      id: '401',
      status: 'FAILED',
      targetNode: null,
      leaseOwner: 'old-runner',
      canAssign: true,
    })
    listState = { list: [failedJob], total: 1 }
    mocks.fetchAiJob.mockResolvedValueOnce(
      makePoolJob({
        id: '401',
        status: 'FAILED',
        events: [makeJobEvent({ id: 'e1', message: '执行失败' })],
      }),
    )

    const { wrapper } = await mountPool()

    await jobRow(wrapper, '401').get('[data-test="ai-job-view-events"]').trigger('click')
    await settle()
    await jobRow(wrapper, '401').get('[data-test="ai-job-assign"]').trigger('click')
    await settle()

    const requeued = makePoolJob({
      id: '402',
      status: 'QUEUED',
      attempt: 2,
      targetNode: 'win-gemini',
      leaseOwner: null,
      canAssign: true,
    })
    listState = { list: [requeued, failedJob], total: 2 }
    mocks.fetchAiJob.mockResolvedValueOnce(
      makePoolJob({
        id: '401',
        status: 'FAILED',
        events: [
          makeJobEvent({ id: 'e1', message: '执行失败' }),
          makeJobEvent({
            id: 'e2',
            eventType: 'NODE_ASSIGNED',
            message: '已人工指派执行节点 win-gemini，创建新任务 #402',
          }),
        ],
      }),
    )

    const dialog = wrapper.findComponent(AssignNodeDialogStub)
    dialog.vm.$emit('assigned', requeued)
    await settle()

    expect(mocks.success).toHaveBeenCalledWith(
      '已指派给节点 win-gemini 并重新入队（新任务 #402）',
    )
    expect(mocks.fetchAiJob).toHaveBeenLastCalledWith('401')
    expect(jobRow(wrapper, '402').get('[data-test="ai-job-target-node"]').text()).toContain(
      'win-gemini',
    )
    expect(
      wrapper
        .findComponent(TimelineStub)
        .findAll('[data-test="timeline-event"]')
        .map((node) => node.text()),
    ).toContain('已人工指派执行节点 win-gemini，创建新任务 #402')
  })

  it('重试弹窗：可选「补充文档绝对路径」；取消不提交；未勾选时不发送 includeAbsoluteDocPaths', async () => {
    listState = { list: [makePoolJob({ id: '101', canRetry: true })], total: 1 }
    const { wrapper } = await mountPool()

    // 取消弹窗：不触发请求
    await wrapper.get('[data-test="ai-job-retry"]').trigger('click')
    await settle()
    expect(wrapper.find('[data-test="ai-retry-dialog"]').exists()).toBe(true)
    await wrapper.get('[data-test="ai-retry-cancel"]').trigger('click')
    await settle()
    expect(wrapper.find('[data-test="ai-retry-dialog"]').exists()).toBe(false)
    expect(mocks.retryAiJob).not.toHaveBeenCalled()

    // 勾选「补充文档绝对路径」后提交
    await wrapper.get('[data-test="ai-job-retry"]').trigger('click')
    await settle()
    await wrapper.get('[data-test="ai-retry-feedback"]').setValue('请补充文档路径')
    const checkbox = wrapper.get('[data-test="ai-retry-include-abs-paths"]')
    expect((checkbox.element as HTMLInputElement).checked).toBe(false)
    await checkbox.setValue(true)
    await wrapper.get('[data-test="ai-retry-confirm"]').trigger('click')
    await settle()

    expect(mocks.retryAiJob).toHaveBeenCalledWith('101', {
      feedback: '请补充文档路径',
      idempotencyKey: expect.stringMatching(/^retry-/),
      includeAbsoluteDocPaths: true,
    })
    expect(mocks.prompt).not.toHaveBeenCalled()
    expect(wrapper.find('[data-test="ai-retry-dialog"]').exists()).toBe(false)

    // 默认不勾选时不发送新字段
    await wrapper.get('[data-test="ai-job-retry"]').trigger('click')
    await settle()
    await wrapper.get('[data-test="ai-retry-confirm"]').trigger('click')
    await settle()
    expect(mocks.retryAiJob).toHaveBeenLastCalledWith('101', {
      feedback: null,
      idempotencyKey: expect.stringMatching(/^retry-/),
    })
  })
})
