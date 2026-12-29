// SPDX-License-Identifier: MIT
import { beforeEach, describe, expect, it, vi } from 'vitest'
/* eslint-disable vue/one-component-per-file -- 测试用的 Element Plus 最小 stub */
import { flushPromises, mount } from '@vue/test-utils'
import { defineComponent, h, inject, nextTick, provide } from 'vue'
import { QueryClient, VueQueryPlugin } from '@tanstack/vue-query'
import type { WorkItemResponse, WorkItemSummary } from '@/api/workitems'

const mocks = vi.hoisted(() => ({
  listChildren: vi.fn(),
  listWorkItems: vi.fn(),
  fetchWorkItem: vi.fn(),
  addChild: vi.fn(),
  patchWorkItem: vi.fn(),
  removeChild: vi.fn(),
  confirm: vi.fn(),
}))

vi.mock('@/api/workitems', () => ({
  listChildren: mocks.listChildren,
  listWorkItems: mocks.listWorkItems,
  fetchWorkItem: mocks.fetchWorkItem,
  addChild: mocks.addChild,
  patchWorkItem: mocks.patchWorkItem,
  removeChild: mocks.removeChild,
}))

vi.mock('element-plus', async () => {
  const actual = await vi.importActual<typeof import('element-plus')>('element-plus')
  return {
    ...actual,
    ElMessage: { success: vi.fn(), warning: vi.fn(), error: vi.fn() },
    ElMessageBox: { confirm: mocks.confirm },
  }
})

import ItemChildrenSection from './ItemChildrenSection.vue'

const ElDialogStub = defineComponent({
  name: 'ElDialogStub',
  props: {
    modelValue: { type: Boolean, default: false },
    title: { type: String, default: '' },
  },
  setup(props, { slots }) {
    return () =>
      props.modelValue
        ? h('div', { class: 'el-dialog-stub' }, [slots.default?.(), slots.footer?.()])
        : null
  },
})

const ElInputStub = defineComponent({
  name: 'ElInputStub',
  props: {
    modelValue: { type: String, default: '' },
    placeholder: { type: String, default: '' },
    clearable: { type: Boolean, default: false },
  },
  emits: ['update:modelValue'],
  setup(props, { emit }) {
    return () =>
      h('input', {
        class: 'el-input-stub',
        value: props.modelValue,
        placeholder: props.placeholder,
        onInput: (event: Event) =>
          emit('update:modelValue', (event.target as HTMLInputElement).value),
      })
  },
})

const ElButtonStub = defineComponent({
  name: 'ElButtonStub',
  props: {
    disabled: { type: Boolean, default: false },
    loading: { type: Boolean, default: false },
    type: { type: String, default: '' },
    size: { type: String, default: '' },
    text: { type: Boolean, default: false },
  },
  emits: ['click'],
  setup(props, { slots, emit }) {
    return () =>
      h('button', { disabled: props.disabled, onClick: () => emit('click') }, slots.default?.())
  },
})

const radioGroupKey = Symbol('radio-group')

const ElRadioGroupStub = defineComponent({
  name: 'ElRadioGroupStub',
  props: { modelValue: { type: String, default: '' } },
  emits: ['update:modelValue'],
  setup(_props, { slots, emit }) {
    provide(radioGroupKey, { select: (value: string) => emit('update:modelValue', value) })
    return () => h('div', { class: 'el-radio-group-stub' }, slots.default?.())
  },
})

const ElRadioButtonStub = defineComponent({
  name: 'ElRadioButtonStub',
  props: { value: { type: String, default: '' } },
  setup(props, { slots }) {
    const group = inject<{ select: (value: string) => void } | null>(radioGroupKey, null)
    return () =>
      h(
        'button',
        { class: 'el-radio-button-stub', onClick: () => group?.select(props.value) },
        slots.default?.(),
      )
  },
})

const stubs = {
  RouterLink: defineComponent({
    name: 'RouterLinkStub',
    setup(_props, { slots }) {
      return () => h('a', slots.default?.())
    },
  }),
  'el-dialog': ElDialogStub,
  'el-input': ElInputStub,
  'el-button': ElButtonStub,
  'el-radio-group': ElRadioGroupStub,
  'el-radio-button': ElRadioButtonStub,
}

function workItem(overrides: Partial<WorkItemResponse> = {}): WorkItemResponse {
  return {
    id: '100',
    itemKey: 'PAY-100',
    projectKey: 'PAY',
    seq: '100',
    type: 'REQUIREMENT',
    title: '需求',
    description: '',
    stateId: '1',
    stateName: '待办',
    stateCategory: 'todo',
    stateVerification: false,
    priority: 'P2',
    severity: null,
    assigneeId: null,
    assigneeName: null,
    assigneeAvatarUrl: null,
    reporterId: 'u1',
    reporterName: '甲',
    module: null,
    labels: [],
    estimateHours: null,
    startDate: null,
    dueDate: null,
    affectedScope: null,
    fixVersion: null,
    version: '1',
    closedAt: null,
    createdAt: '2026-01-01T00:00:00Z',
    updatedAt: '2026-01-01T00:00:00Z',
    deletedAt: null,
    parentId: null,
    parentKey: null,
    parentTitle: null,
    parentChain: [],
    childDone: 0,
    childTotal: 0,
    childPercent: 0,
    commentCount: 0,
    iterationId: null,
    iterationName: null,
    milestoneId: null,
    milestoneName: null,
    worklogHours: 0,
    ...overrides,
  }
}

function candidate(index: number): WorkItemResponse {
  return workItem({
    id: String(index),
    itemKey: `PAY-${index}`,
    seq: String(index),
    type: 'TASK',
    title: `候选 ${index}`,
  })
}

function summary(overrides: Partial<WorkItemSummary> = {}): WorkItemSummary {
  return {
    itemKey: 'PAY-1',
    title: '子项',
    type: 'TASK',
    stateId: '1',
    stateName: '待办',
    stateCategory: 'todo',
    priority: 'P2',
    severity: null,
    assigneeId: null,
    assigneeName: null,
    childDone: 0,
    childTotal: 0,
    childPercent: 0,
    ...overrides,
  }
}

function pageResult(
  list: WorkItemResponse[],
  page: number,
  size = 20,
  total = list.length,
): { list: WorkItemResponse[]; total: number; page: number; size: number } {
  return { list, total, page, size }
}

function mountSection(): ReturnType<typeof mount> {
  const queryClient = new QueryClient({
    defaultOptions: {
      queries: { retry: false, gcTime: Infinity },
      mutations: { retry: false },
    },
  })
  return mount(ItemChildrenSection, {
    props: {
      item: workItem(),
      projectKey: 'PAY',
      canEdit: true,
      projectArchived: false,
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

function wait(ms: number): Promise<void> {
  return new Promise((resolve) => setTimeout(resolve, ms))
}

async function openDialog(wrapper: ReturnType<typeof mount>): Promise<void> {
  const trigger = wrapper
    .findAll('button')
    .find((button) => button.text().includes('添加子项'))
  expect(trigger).toBeTruthy()
  await trigger!.trigger('click')
  await settle()
}

function findButton(wrapper: ReturnType<typeof mount>, text: string) {
  return wrapper.findAll('button').find((button) => button.text() === text)
}

describe('ItemChildrenSection 添加子项', () => {
  beforeEach(() => {
    for (const mock of Object.values(mocks)) {
      mock.mockReset()
    }
    mocks.listChildren.mockResolvedValue({
      parentKey: 'PAY-100',
      parentType: 'REQUIREMENT',
      depth: 1,
      maxDepth: 5,
      progress: { done: 0, total: 0, percent: 0 },
      list: [],
    })
    mocks.listWorkItems.mockResolvedValue(pageResult([], 1, 20, 0))
  })

  it('空关键字默认按最近更新排序，并从第 1 页取 20 条', async () => {
    mocks.listWorkItems.mockResolvedValue(pageResult([candidate(1)], 1, 20, 1))
    const wrapper = mountSection()
    await settle()
    await openDialog(wrapper)

    expect(mocks.listWorkItems).toHaveBeenCalledWith('PAY', {
      q: undefined,
      sort: 'updatedAt,desc',
      page: 1,
      size: 20,
    })
    expect(wrapper.findAll('.candidate-item')).toHaveLength(1)
  })

  it('搜索输入 300ms 防抖：连续输入只发最后一次，且搜索不带排序覆盖', async () => {
    const wrapper = mountSection()
    await settle()
    await openDialog(wrapper)

    mocks.listWorkItems.mockClear()
    mocks.listWorkItems.mockResolvedValue(pageResult([candidate(2)], 1, 20, 1))

    const input = wrapper.find('.el-input-stub')
    await input.setValue('新')
    await wait(100)
    await input.setValue('新任务')
    expect(mocks.listWorkItems).not.toHaveBeenCalled()

    await wait(200)
    expect(mocks.listWorkItems).not.toHaveBeenCalled()

    await wait(150)
    await settle()

    expect(mocks.listWorkItems).toHaveBeenCalledTimes(1)
    expect(mocks.listWorkItems).toHaveBeenCalledWith('PAY', {
      q: '新任务',
      sort: undefined,
      page: 1,
      size: 20,
    })
  })

  it('加载更多追加下一页，累计达到 total 后隐藏按钮', async () => {
    const firstPage = Array.from({ length: 20 }, (_, index) => candidate(index + 1))
    const secondPage = Array.from({ length: 5 }, (_, index) => candidate(index + 21))
    mocks.listWorkItems.mockImplementation(
      (_key: string, filter: { page?: number }) =>
        Promise.resolve(
          filter.page === 2
            ? pageResult(secondPage, 2, 20, 25)
            : pageResult(firstPage, 1, 20, 25),
        ),
    )

    const wrapper = mountSection()
    await settle()
    await openDialog(wrapper)
    expect(wrapper.findAll('.candidate-item')).toHaveLength(20)
    expect(findButton(wrapper, '加载更多')).toBeTruthy()

    await findButton(wrapper, '加载更多')!.trigger('click')
    await settle()

    expect(mocks.listWorkItems).toHaveBeenLastCalledWith('PAY', {
      q: undefined,
      sort: 'updatedAt,desc',
      page: 2,
      size: 20,
    })
    expect(wrapper.findAll('.candidate-item')).toHaveLength(25)
    expect(findButton(wrapper, '加载更多')).toBeFalsy()
  })

  it('关闭后重新打开重置到第 1 页', async () => {
    const firstPage = Array.from({ length: 20 }, (_, index) => candidate(index + 1))
    const secondPage = Array.from({ length: 5 }, (_, index) => candidate(index + 21))
    mocks.listWorkItems.mockImplementation(
      (_key: string, filter: { page?: number }) =>
        Promise.resolve(
          filter.page === 2
            ? pageResult(secondPage, 2, 20, 25)
            : pageResult(firstPage, 1, 20, 25),
        ),
    )

    const wrapper = mountSection()
    await settle()
    await openDialog(wrapper)
    await findButton(wrapper, '加载更多')!.trigger('click')
    await settle()
    expect(wrapper.findAll('.candidate-item')).toHaveLength(25)

    await findButton(wrapper, '取消')!.trigger('click')
    await settle()
    await openDialog(wrapper)

    expect(mocks.listWorkItems).toHaveBeenCalledTimes(3)
    expect(mocks.listWorkItems).toHaveBeenLastCalledWith('PAY', {
      q: undefined,
      sort: 'updatedAt,desc',
      page: 1,
      size: 20,
    })
    expect(wrapper.findAll('.candidate-item')).toHaveLength(20)
  })
})

describe('ItemChildrenSection 多级层级（STEADTRACK-18）', () => {
  beforeEach(() => {
    for (const mock of Object.values(mocks)) {
      mock.mockReset()
    }
    mocks.listWorkItems.mockResolvedValue(pageResult([], 1, 20, 0))
  })

  it('子项按「子需求 / 子任务」分组并显示层级', async () => {
    mocks.listChildren.mockResolvedValue({
      parentKey: 'PAY-100',
      parentType: 'REQUIREMENT',
      depth: 2,
      maxDepth: 5,
      progress: { done: 0, total: 2, percent: 0 },
      list: [
        summary({
          itemKey: 'PAY-101',
          type: 'REQUIREMENT',
          title: '子需求甲',
          childDone: 1,
          childTotal: 3,
          childPercent: 33,
        }),
        summary({ itemKey: 'PAY-102', type: 'TASK', title: '子任务乙' }),
      ],
    })

    const wrapper = mountSection()
    await settle()

    const labels = wrapper.findAll('.child-group__label').map((node) => node.text())
    expect(labels).toEqual(['子需求（1）', '子任务（1）'])
    expect(wrapper.findAll('.child-item')).toHaveLength(2)
    expect(wrapper.text()).toContain('层级 2 / 5')
    expect(wrapper.text()).toContain('1/3')
  })

  it('添加子项候选支持按「子需求 / 子任务」筛选', async () => {
    mocks.listChildren.mockResolvedValue({
      parentKey: 'PAY-100',
      parentType: 'REQUIREMENT',
      depth: 1,
      maxDepth: 5,
      progress: { done: 0, total: 0, percent: 0 },
      list: [],
    })
    mocks.listWorkItems.mockResolvedValue(
      pageResult(
        [
          candidate(1),
          workItem({
            id: '2',
            itemKey: 'PAY-2',
            seq: '2',
            type: 'REQUIREMENT',
            title: '候选需求',
          }),
        ],
        1,
        20,
        2,
      ),
    )

    const wrapper = mountSection()
    await settle()
    await openDialog(wrapper)
    expect(wrapper.findAll('.candidate-item')).toHaveLength(2)

    const requirementFilter = wrapper
      .findAll('.el-radio-button-stub')
      .find((node) => node.text().includes('子需求'))
    expect(requirementFilter).toBeTruthy()
    await requirementFilter!.trigger('click')
    await settle()

    expect(wrapper.findAll('.candidate-item')).toHaveLength(1)
    expect(wrapper.find('.candidate-item').text()).toContain('候选需求')
  })
})
