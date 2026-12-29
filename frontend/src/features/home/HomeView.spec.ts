// SPDX-License-Identifier: MIT
/* eslint-disable vue/one-component-per-file */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { defineComponent, h, nextTick } from 'vue'
import { QueryClient, VueQueryPlugin } from '@tanstack/vue-query'
import { createPinia, setActivePinia } from 'pinia'
import { createMemoryHistory, createRouter } from 'vue-router'
import { ApiError } from '@/api/types'
import { makeExecutorNode, makeGlobalConfig, makeJob, makeJobSummary } from '@/features/ai/aiTestFixtures'

const mocks = vi.hoisted(() => ({
  fetchMyWorkSummary: vi.fn(),
  listMyWorkItems: vi.fn(),
  listProjects: vi.fn(),
  listStates: vi.fn(),
  listMyActivity: vi.fn(),
  patchWorkItem: vi.fn(),
  listAllAiJobs: vi.fn(),
  fetchAiJobSummary: vi.fn(),
  fetchGlobalAiConfig: vi.fn(),
  retryAiJob: vi.fn(),
  approveAiRelease: vi.fn(),
  openPeek: vi.fn(),
  elMessage: vi.fn(),
  elMessageSuccess: vi.fn(),
  elMessageError: vi.fn(),
  elPrompt: vi.fn(),
}))

vi.mock('@/api/me', () => ({
  fetchMyWorkSummary: mocks.fetchMyWorkSummary,
  listMyWorkItems: mocks.listMyWorkItems,
}))
vi.mock('@/api/projects', () => ({
  listProjects: mocks.listProjects,
  listStates: mocks.listStates,
}))
vi.mock('@/api/activity', () => ({
  listMyActivity: mocks.listMyActivity,
}))
vi.mock('@/api/workitems', () => ({
  patchWorkItem: mocks.patchWorkItem,
}))
vi.mock('@/api/ai', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@/api/ai')>()
  return {
    ...actual,
    listAllAiJobs: mocks.listAllAiJobs,
    fetchAiJobSummary: mocks.fetchAiJobSummary,
    fetchGlobalAiConfig: mocks.fetchGlobalAiConfig,
    retryAiJob: mocks.retryAiJob,
    approveAiRelease: mocks.approveAiRelease,
  }
})
vi.mock('@/features/workitem/usePeek', () => ({
  usePeek: () => ({ openPeek: mocks.openPeek }),
}))
vi.mock('element-plus', () => {
  const fn = Object.assign(mocks.elMessage, {
    success: mocks.elMessageSuccess,
    error: mocks.elMessageError,
  })
  return {
    ElMessage: fn,
    ElMessageBox: { prompt: mocks.elPrompt },
  }
})

import HomeView from './HomeView.vue'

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

async function mountHome() {
  const pinia = createPinia()
  setActivePinia(pinia)
  const queryClient = new QueryClient({
    defaultOptions: { queries: { retry: false, gcTime: Infinity }, mutations: { retry: false } },
  })
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/home', name: 'home', component: { render: () => null } },
      { path: '/ai-automation', name: 'ai-automation', component: { render: () => null } },
      { path: '/projects', name: 'project-list', component: { render: () => null } },
      { path: '/projects/:projectKey/overview', name: 'project-overview', component: { render: () => null } },
      { path: '/projects/:projectKey/items/:itemKey', name: 'project-item-detail', component: { render: () => null } },
    ],
  })
  await router.push('/home')
  await router.isReady()
  const wrapper = mount(HomeView, {
    global: {
      plugins: [pinia, [VueQueryPlugin, { queryClient }], router],
      stubs: {
        QuickCreateDialog: true,
        ItemPriorityTag: true,
        ItemStateTag: true,
        ItemTypeTag: true,
        'el-pagination': true,
        'el-select': SelectStub,
        'el-option': OptionStub,
      },
    },
  })
  await flushPromises()
  await nextTick()
  await flushPromises()
  return { wrapper, router }
}

describe('HomeView 工作台 v3.0', () => {
  beforeEach(() => {
    Object.values(mocks).forEach((fn) => fn.mockReset())
    mocks.fetchMyWorkSummary.mockResolvedValue({ pending: 3, overdue: 1, dueToday: 1 })
    mocks.listMyWorkItems.mockResolvedValue({
      list: [
        {
          id: '1',
          itemKey: 'STEADTRACK-47',
          projectKey: 'STEADTRACK',
          projectName: 'SteadTrack 平台',
          type: 'BUG',
          title: '样式焦点修复',
          stateId: 's1',
          stateName: '进行中',
          stateCategory: 'doing',
          priority: 'P1',
          dueDate: '2026-12-20',
          version: '1',
        },
      ],
      total: 1,
      page: 1,
      size: 20,
    })
    mocks.listProjects.mockResolvedValue({
      list: [{ key: 'STEADTRACK', name: 'SteadTrack 平台', itemCount: 10, doneItemCount: 7, memberCount: 4 }],
      total: 1,
      page: 1,
      size: 6,
    })
    mocks.listMyActivity.mockResolvedValue([])
    mocks.listAllAiJobs.mockResolvedValue({
      list: [
        makeJob({ id: 'j1', itemKey: 'STEADTRACK-59', status: 'FAILED', canRetry: true }),
        makeJob({ id: 'j2', itemKey: 'STEADTRACK-60', status: 'WAITING_APPROVAL', canApproveRelease: true }),
      ],
      total: 2,
      page: 1,
      size: 100,
    })
    mocks.fetchAiJobSummary.mockResolvedValue(makeJobSummary({ exception: 1, total: 2 }))
    mocks.fetchGlobalAiConfig.mockResolvedValue(
      makeGlobalConfig({
        executorNodes: [makeExecutorNode({ id: 'n1', online: true })],
      }),
    )
    mocks.listStates.mockResolvedValue([
      { id: 's1', category: 'doing', active: true },
      { id: 's2', category: 'done', active: true },
    ])
    mocks.patchWorkItem.mockResolvedValue({
      id: '1',
      itemKey: 'STEADTRACK-47',
      projectKey: 'STEADTRACK',
      stateId: 's2',
      version: '2',
    })
  })

  it('默认展示 Dashboard 4 张 KPI 卡、需要你处理与双标签切换', async () => {
    const { wrapper } = await mountHome()

    expect(wrapper.find('[data-test="home-panel-dashboard"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="home-kpi-todo"]').text()).toContain('3')
    expect(wrapper.find('[data-test="home-kpi-ai-total"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="home-kpi-ai-rate"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="home-kpi-attention"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="home-ai-pill"]').text()).toContain('1 / 1 执行器在线')

    // 失败优先于待确认合并
    const attnRows = wrapper.findAll('[data-test="home-attention-row"]')
    expect(attnRows).toHaveLength(2)
    expect(attnRows[0]?.text()).toContain('STEADTRACK-59')
    expect(attnRows[1]?.text()).toContain('STEADTRACK-60')

    // 切换到「我的待办」
    await wrapper.get('[data-test="home-tab-todo"]').trigger('click')
    await nextTick()
    expect(wrapper.find('[data-test="home-panel-todo"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="home-todo-stats"]').text()).toContain('3')
  })

  it('行内勾选待办完成触发 4.5s 撤销提示', async () => {
    const { wrapper } = await mountHome()
    await wrapper.get('[data-test="home-todo-check"]').trigger('click')
    await flushPromises()

    expect(mocks.patchWorkItem).toHaveBeenCalledWith('STEADTRACK-47', { stateId: 's2' }, '1')
    expect(mocks.elMessage).toHaveBeenCalledWith(
      expect.objectContaining({ duration: 4500 }),
    )
  })

  it('AI 开关关闭（7001）时优雅降级：展示轻提示、隐藏 AI 专属卡片并保留待办', async () => {
    mocks.listAllAiJobs.mockRejectedValue(new ApiError({ code: 7001, message: 'disabled' }))
    mocks.fetchAiJobSummary.mockRejectedValue(new ApiError({ code: 7001, message: 'disabled' }))
    mocks.fetchGlobalAiConfig.mockRejectedValue(new ApiError({ code: 7001, message: 'disabled' }))

    const { wrapper } = await mountHome()

    expect(wrapper.find('[data-test="home-ai-disabled-tip"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="home-error"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="home-ai-pill"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="home-kpi-ai-total"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="home-attention-card"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="home-feed-tab-ai"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="home-focus-todo"]').exists()).toBe(true)
  })

  it('支持动态双标签切换、时间范围切换、行内快捷合并/重试与智能跳转', async () => {
    mocks.approveAiRelease.mockResolvedValueOnce(makeJob({ id: 'j2', status: 'SUCCEEDED' }))
    mocks.retryAiJob.mockResolvedValueOnce(makeJob({ id: 'j1', status: 'QUEUED' }))
    mocks.elPrompt.mockResolvedValue({ value: '确认处理' })

    const { wrapper, router } = await mountHome()

    // 切换时间范围与动态标签
    await wrapper.get('[data-test="home-range-d7"]').trigger('click')
    await nextTick()
    expect(wrapper.get('[data-test="home-kpi-ai-total"]').text()).toContain('近 7 天')

    await wrapper.get('[data-test="home-feed-tab-ai"]').trigger('click')
    await nextTick()
    expect(wrapper.get('[data-test="home-feed-card"]').text()).toContain('STEADTRACK-59')

    // 行内快捷合并与重试
    await wrapper.get('[data-test="home-attention-approve"]').trigger('click')
    await flushPromises()
    expect(mocks.approveAiRelease).toHaveBeenCalledWith('j2', '确认处理')

    await wrapper.get('[data-test="home-attention-retry"]').trigger('click')
    await flushPromises()
    expect(mocks.retryAiJob).toHaveBeenCalledWith(
      'j1',
      expect.objectContaining({ feedback: '确认处理' }),
    )

    // 有异常任务时「去处理 →」跳 EXCEPTION
    await wrapper.get('[data-test="home-kpi-attention-go"]').trigger('click')
    await flushPromises()
    expect(router.currentRoute.value.query).toEqual({ tab: 'pool', view: 'EXCEPTION' })
  })

  it('仅有待确认合并任务时「去处理 →」跳到待确认合并视图，且接口失败态展示错误码与请求 ID', async () => {
    mocks.listAllAiJobs.mockResolvedValue({
      list: [makeJob({ id: 'j9', itemKey: 'STEADTRACK-99', status: 'WAITING_APPROVAL', canApproveRelease: true })],
      total: 1,
      page: 1,
      size: 100,
    })
    mocks.fetchAiJobSummary.mockResolvedValue(makeJobSummary({ exception: 0, total: 1 }))

    const { wrapper, router } = await mountHome()
    await wrapper.get('[data-test="home-kpi-attention-go"]').trigger('click')
    await flushPromises()
    expect(router.currentRoute.value.query).toEqual({ tab: 'pool', status: 'WAITING_APPROVAL' })
    wrapper.unmount()

    // 接口失败态展示错误码与请求 ID
    mocks.listMyWorkItems.mockRejectedValue(
      new ApiError({ code: 5002, message: '待办服务异常', traceId: 'req-home-1' }),
    )
    const errCase = await mountHome()
    expect(errCase.wrapper.get('[data-test="home-error"]').text()).toContain('错误码 5002')
    expect(errCase.wrapper.get('[data-test="home-error"]').text()).toContain('请求 ID req-home-1')
  })

  it('我的待办页签支持按优先级筛选与空态提示', async () => {
    const { wrapper } = await mountHome()
    await wrapper.get('[data-test="home-tab-todo"]').trigger('click')
    await nextTick()
    expect(wrapper.findAll('[data-test="home-todo-row"]')).toHaveLength(1)

    await wrapper.get('[data-test="home-todo-filter-priority"]').setValue('P0')
    await nextTick()
    expect(wrapper.find('[data-test="home-todo-empty"]').exists()).toBe(true)

    await wrapper.get('[data-test="home-todo-filter-priority"]').setValue('P1')
    await nextTick()
    expect(wrapper.findAll('[data-test="home-todo-row"]')).toHaveLength(1)
  })
})
