// SPDX-License-Identifier: MIT
import { beforeEach, describe, expect, it, vi } from 'vitest'
/* eslint-disable vue/one-component-per-file -- 测试用的 el-table 最小 stub */
import { flushPromises, mount } from '@vue/test-utils'
import { computed, defineComponent, h, inject, nextTick, provide, type PropType } from 'vue'
import { QueryClient, VueQueryPlugin } from '@tanstack/vue-query'
import type { IterationRecord, MilestoneRecord } from '@/api/iterations'
import type {
  DeliveryCandidateResponse,
  JointIterationDetailResponse,
  JointIterationSummaryResponse,
} from '@/api/releases'
import { ApiError } from '@/api/types'

const mocks = vi.hoisted(() => ({
  listIterations: vi.fn(),
  listMilestones: vi.fn(),
  createIteration: vi.fn(),
  updateIteration: vi.fn(),
  deleteIteration: vi.fn(),
  createMilestone: vi.fn(),
  updateMilestone: vi.fn(),
  deleteMilestone: vi.fn(),
  fetchProjectRole: vi.fn(),
  listJointIterations: vi.fn(),
  listReleaseCandidates: vi.fn(),
  routerPush: vi.fn(),
  msgInfo: vi.fn(),
  msgSuccess: vi.fn(),
  msgError: vi.fn(),
  confirm: vi.fn(),
}))

vi.mock('@/api/iterations', () => ({
  listIterations: mocks.listIterations,
  listMilestones: mocks.listMilestones,
  createIteration: mocks.createIteration,
  updateIteration: mocks.updateIteration,
  deleteIteration: mocks.deleteIteration,
  createMilestone: mocks.createMilestone,
  updateMilestone: mocks.updateMilestone,
  deleteMilestone: mocks.deleteMilestone,
}))

vi.mock('@/api/releases', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@/api/releases')>()
  return {
    ...actual,
    listJointIterations: mocks.listJointIterations,
    listReleaseCandidates: mocks.listReleaseCandidates,
  }
})

vi.mock('@/api/projects', () => ({
  fetchProjectRole: mocks.fetchProjectRole,
}))

vi.mock('vue-router', () => ({
  useRouter: () => ({ push: mocks.routerPush }),
}))

vi.mock('@/features/project/useProjectContext', () => ({
  useProjectContext: () => ({
    projectKey: computed(() => 'PAY'),
    project: computed(() => ({
      id: '1',
      key: 'PAY',
      name: '支付',
      ownerId: 'u1',
      ownerName: '甲',
      status: 'ACTIVE',
      createdAt: '',
      updatedAt: '',
    })),
    isFetching: computed(() => false),
  }),
}))

vi.mock('element-plus', async () => {
  const actual = await vi.importActual<typeof import('element-plus')>('element-plus')
  return {
    ...actual,
    ElMessage: {
      success: mocks.msgSuccess,
      warning: vi.fn(),
      error: mocks.msgError,
      info: mocks.msgInfo,
    },
    ElMessageBox: { confirm: mocks.confirm },
  }
})

import IterationPanel from './IterationPanel.vue'

// el-table 的最小实现：逐行渲染 el-table-column 的默认插槽，并把 row 注入给列。
const ROW_KEY = Symbol('row')

const RowProvider = defineComponent({
  props: { row: { type: Object as PropType<unknown>, required: true } },
  setup(props, { slots }) {
    provide(ROW_KEY, props.row)
    return () => slots.default?.()
  },
})

const ElTableStub = defineComponent({
  props: { data: { type: Array as PropType<unknown[]>, default: () => [] } },
  setup(props, { slots }) {
    return () =>
      h(
        'div',
        { class: 'table' },
        props.data.map((row, index) =>
          h(
            'div',
            { class: 'table-row', 'data-row-index': String(index) },
            [h(RowProvider, { row }, () => slots.default?.())],
          ),
        ),
      )
  },
})

const ElTableColumnStub = defineComponent({
  props: { label: { type: String, default: '' } },
  setup(props, { slots }) {
    const row = inject(ROW_KEY)
    return () =>
      h(
        'div',
        { class: 'table-cell', 'data-label': props.label },
        slots.default ? slots.default({ row }) : [],
      )
  },
})

const stubs = {
  'el-table': ElTableStub,
  'el-table-column': ElTableColumnStub,
  'el-alert': {
    props: ['title'],
    template: '<div class="alert" data-test="alert">{{ title }}</div>',
  },
  'el-button': {
    props: ['disabled', 'loading'],
    emits: ['click'],
    template: '<button :disabled="disabled" @click="$emit(\'click\')"><slot /></button>',
  },
  'el-tag': { template: '<span class="tag"><slot /></span>' },
  'el-switch': {
    props: ['modelValue'],
    emits: ['change'],
    template: '<button class="switch" @click="$emit(\'change\', !modelValue)" />',
  },
  'el-select': {
    name: 'ElSelect',
    props: ['modelValue'],
    emits: ['change'],
    template: '<div class="select"><slot /></div>',
  },
  'el-option': { template: '<div />' },
  'el-dialog': {
    props: ['modelValue'],
    template: '<div class="dialog" v-if="modelValue"><slot /><slot name="footer" /></div>',
  },
  'el-form': {
    methods: {
      validate: () => Promise.resolve(true),
    },
    template: '<form><slot /></form>',
  },
  'el-form-item': { template: '<div><slot /></div>' },
  'el-input': { template: '<input />' },
  'el-input-number': { template: '<input />' },
  'el-date-picker': { template: '<input />' },
  CreateReleaseDialog: defineComponent({
    name: 'CreateReleaseDialog',
    props: {
      modelValue: { type: Boolean, default: false },
      selectedCandidates: { type: Array as PropType<DeliveryCandidateResponse[]>, default: () => [] },
      projectKey: { type: String, default: '' },
      defaultIterationId: { type: String, default: '' },
    },
    emits: ['update:modelValue', 'completed'],
    setup(props) {
      return () =>
        props.modelValue
          ? h('div', {
              'data-test': 'create-release-dialog-stub',
              'data-candidate-count': String(props.selectedCandidates.length),
              'data-default-iteration-id': props.defaultIterationId,
            })
          : null
    },
  }),
}

function iteration(overrides: Partial<IterationRecord> = {}): IterationRecord {
  return {
    id: '3',
    name: '2026-12 迭代',
    goal: '完成通知模块',
    status: 'PLANNED',
    startDate: '2026-12-01',
    endDate: '2026-12-15',
    sort: 0,
    itemTotal: 0,
    itemDone: 0,
    createdAt: '',
    updatedAt: '',
    ...overrides,
  }
}

function milestone(overrides: Partial<MilestoneRecord> = {}): MilestoneRecord {
  return {
    id: '8',
    name: 'v1.0 发布',
    description: '首个正式版本',
    dueDate: '2026-12-31',
    reached: false,
    reachedAt: null,
    sort: 0,
    itemTotal: 0,
    itemDone: 0,
    createdAt: '',
    updatedAt: '',
    ...overrides,
  }
}

function mountPanel(): ReturnType<typeof mount> {
  const queryClient = new QueryClient({
    defaultOptions: { queries: { retry: false }, mutations: { retry: false } },
  })
  return mount(IterationPanel, {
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

describe('IterationPanel', () => {
  beforeEach(() => {
    for (const mock of Object.values(mocks)) {
      mock.mockReset()
    }
    mocks.listIterations.mockResolvedValue([iteration()])
    mocks.listMilestones.mockResolvedValue([milestone()])
    mocks.fetchProjectRole.mockResolvedValue({ role: 'OWNER' })
    mocks.deleteIteration.mockResolvedValue(undefined)
    mocks.deleteMilestone.mockResolvedValue(undefined)
    mocks.listJointIterations.mockResolvedValue({ list: [], total: 0, page: 1, size: 100 })
    mocks.listReleaseCandidates.mockResolvedValue([])
  })

  it('渲染迭代与里程碑列表', async () => {
    const wrapper = mountPanel()
    await settle()
    expect(wrapper.text()).toContain('2026-12 迭代')
    expect(wrapper.text()).toContain('完成通知模块')
    expect(wrapper.text()).toContain('v1.0 发布')
  })

  it('OWNER 可见新建 / 编辑 / 删除按钮', async () => {
    const wrapper = mountPanel()
    await settle()
    expect(wrapper.find('[data-test="iteration-create"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="milestone-create"]').exists()).toBe(true)
    expect(wrapper.text()).toContain('编辑')
  })

  it('MEMBER 无 MANAGE_ITERATION：隐藏新建按钮且只读展示状态', async () => {
    mocks.fetchProjectRole.mockResolvedValue({ role: 'MEMBER' })
    const wrapper = mountPanel()
    await settle()
    expect(wrapper.find('[data-test="iteration-create"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="milestone-create"]').exists()).toBe(false)
    expect(wrapper.find('.switch').exists()).toBe(false)
    // 只读提示
    expect(wrapper.text()).toContain('MANAGE_ITERATION')
  })

  it('删除仍被引用的迭代：本地前置提示，不发请求', async () => {
    mocks.listIterations.mockResolvedValue([iteration({ itemTotal: 2 })])
    const wrapper = mountPanel()
    await settle()
    const deleteButton = wrapper
      .findAll('button')
      .find((button) => button.text() === '删除')
    expect(deleteButton).toBeTruthy()
    await deleteButton!.trigger('click')
    await settle()
    expect(mocks.deleteIteration).not.toHaveBeenCalled()
    expect(wrapper.find('[data-test="iteration-error"]').text()).toContain('3016')
  })

  it('服务端返回 3016：展示冲突提示', async () => {
    mocks.deleteIteration.mockRejectedValue(new ApiError({ code: 3016, message: '仍被引用' }))
    mocks.confirm.mockResolvedValue(true)
    const wrapper = mountPanel()
    await settle()
    const deleteButton = wrapper
      .findAll('button')
      .find((button) => button.text() === '删除')
    await deleteButton!.trigger('click')
    await settle()
    expect(mocks.deleteIteration).toHaveBeenCalledWith('PAY', '3')
    expect(wrapper.find('[data-test="iteration-error"]').text()).toContain('3016')
  })

  it('切换 ACTIVE 冲突 3015：展示提示并保留原状态', async () => {
    mocks.updateIteration.mockRejectedValue(new ApiError({ code: 3015, message: '已有进行中迭代' }))
    const wrapper = mountPanel()
    await settle()
    const select = wrapper.findComponent({ name: 'ElSelect' })
    expect(select.exists()).toBe(true)
    select.vm.$emit('change', 'ACTIVE')
    await settle()
    expect(mocks.updateIteration).toHaveBeenCalledWith('PAY', '3', { status: 'ACTIVE' })
    expect(wrapper.find('[data-test="iteration-error"]').text()).toContain('3015')
  })

  it('里程碑达成开关调用 updateMilestone', async () => {
    const wrapper = mountPanel()
    await settle()
    await wrapper.find('.switch').trigger('click')
    await settle()
    expect(mocks.updateMilestone).toHaveBeenCalledWith('PAY', '8', { reached: true })
  })

  it('展示关联联合发布单状态徽标并支持点击直达发布详情页', async () => {
    const releaseSummary: JointIterationSummaryResponse = {
      id: '900',
      jointIterationKey: 'JI-12',
      projectId: '1',
      projectKey: 'PAY',
      iterationId: '3',
      iterationName: '2026-12 迭代',
      title: '支付联合发布',
      baseRef: 'main',
      status: 'ACTIVE',
      currentRevision: 3,
      frozenRevision: null,
      queuePosition: null,
      enqueuedAt: null,
      currentRevisionStatus: 'READY',
      riskLevel: 'LOW',
      memberCount: 2,
      unresolvedConflictCount: 0,
      baseDrifted: false,
      latestRemoteBaseSha: null,
      releaseSnapshotId: null,
      releaseTag: null,
      releaseArtifactRef: null,
      createdBy: 'u1',
      createdAt: '',
      updatedAt: '2026-12-20T00:00:00Z',
      publishedAt: null,
      rolledBackAt: null,
    }
    mocks.listJointIterations.mockResolvedValue({
      list: [releaseSummary],
      total: 1,
      page: 1,
      size: 100,
    })

    const wrapper = mountPanel()
    await settle()

    const badge = wrapper.get('[data-test="iteration-release-badge"]')
    expect(badge.text()).toContain('JI-12')
    expect(badge.text()).toContain('进行中')
    expect(badge.text()).toContain('r3')

    await badge.trigger('click')
    expect(mocks.routerPush).toHaveBeenCalledWith({
      name: 'project-release-detail',
      params: { projectKey: 'PAY', releaseId: '900' },
    })
  })

  it('点击「将本迭代已验收需求创建为联合迭代集」：无候选提示中文，有候选弹出创建框并跳转详情', async () => {
    const wrapper = mountPanel()
    await settle()

    mocks.listReleaseCandidates.mockResolvedValueOnce([])
    await wrapper.get('[data-test="iteration-create-release"]').trigger('click')
    await settle()
    expect(mocks.listReleaseCandidates).toHaveBeenCalledWith(
      'PAY',
      { iterationId: '3', status: 'AVAILABLE' },
      { silentError: true },
    )
    expect(mocks.msgInfo).toHaveBeenCalledWith(
      '迭代「2026-12 迭代」暂无已验收且未入集的待集成候选需求',
    )
    expect(wrapper.find('[data-test="create-release-dialog-stub"]').exists()).toBe(false)

    const candidate: DeliveryCandidateResponse = {
      id: 'c1',
      projectId: '1',
      projectKey: 'PAY',
      workItemId: '101',
      itemKey: 'PAY-101',
      itemTitle: '扫码支付优化',
      itemType: 'REQUIREMENT',
      producerType: 'AI',
      producerRef: 'job:1',
      sourceBranch: 'agent/PAY-101',
      sourceSha: 'abc1234567890abcdef',
      changedFiles: ['a.ts'],
      acceptanceTestCommands: ['npm test'],
      acceptanceTestsRef: null,
      requirementSpecRef: null,
      sourceUpdated: false,
      status: 'AVAILABLE',
      activeJointIterationId: null,
      registeredBy: 'u1',
      createdAt: '',
      updatedAt: '',
    }
    mocks.listReleaseCandidates.mockResolvedValueOnce([candidate])
    await wrapper.get('[data-test="iteration-create-release"]').trigger('click')
    await settle()

    const dialog = wrapper.get('[data-test="create-release-dialog-stub"]')
    expect(dialog.attributes('data-candidate-count')).toBe('1')
    expect(dialog.attributes('data-default-iteration-id')).toBe('3')

    const createdDetail = { id: '901' } as JointIterationDetailResponse
    wrapper.findComponent({ name: 'CreateReleaseDialog' }).vm.$emit('completed', createdDetail)
    await settle()
    expect(mocks.routerPush).toHaveBeenCalledWith({
      name: 'project-release-detail',
      params: { projectKey: 'PAY', releaseId: '901' },
    })
  })
})
