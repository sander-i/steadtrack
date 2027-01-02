// SPDX-License-Identifier: MIT
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, shallowMount } from '@vue/test-utils'
import { nextTick } from 'vue'
import { QueryClient, VueQueryPlugin } from '@tanstack/vue-query'
import type { WorkItemResponse, WorkItemType } from '@/api/workitems'
import type {
  DeliveryCandidateResponse,
  JointIterationDetailResponse,
  WorkItemReleaseSummaryResponse,
} from '@/api/releases'

const mocks = vi.hoisted(() => ({
  deleteWorkItem: vi.fn(),
  fetchWorkItem: vi.fn(),
  getExternalLinks: vi.fn(),
  listWorkItemEvents: vi.fn(),
  listWorkItemFacets: vi.fn(),
  listWorkItemIterations: vi.fn(),
  listWorkItems: vi.fn(),
  listVerifications: vi.fn(),
  patchWorkItem: vi.fn(),
  restoreWorkItem: vi.fn(),
  submitVerification: vi.fn(),
  fetchProjectRole: vi.fn(),
  listMembers: vi.fn(),
  listStates: vi.fn(),
  listIterations: vi.fn(),
  listMilestones: vi.fn(),
  fetchWorkItemReleaseSummary: vi.fn(),
  listJointIterations: vi.fn(),
  routerPush: vi.fn(),
}))

vi.mock('@/api/workitems', () => ({
  deleteWorkItem: mocks.deleteWorkItem,
  fetchWorkItem: mocks.fetchWorkItem,
  getExternalLinks: mocks.getExternalLinks,
  listWorkItemEvents: mocks.listWorkItemEvents,
  listWorkItemFacets: mocks.listWorkItemFacets,
  listWorkItemIterations: mocks.listWorkItemIterations,
  listWorkItems: mocks.listWorkItems,
  listVerifications: mocks.listVerifications,
  patchWorkItem: mocks.patchWorkItem,
  restoreWorkItem: mocks.restoreWorkItem,
  submitVerification: mocks.submitVerification,
}))

vi.mock('@/api/projects', () => ({
  fetchProjectRole: mocks.fetchProjectRole,
  listMembers: mocks.listMembers,
  listStates: mocks.listStates,
}))

vi.mock('@/api/iterations', () => ({
  listIterations: mocks.listIterations,
  listMilestones: mocks.listMilestones,
}))

vi.mock('@/api/releases', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@/api/releases')>()
  return {
    ...actual,
    fetchWorkItemReleaseSummary: mocks.fetchWorkItemReleaseSummary,
    listJointIterations: mocks.listJointIterations,
  }
})

vi.mock('element-plus', async () => {
  const actual = await vi.importActual<typeof import('element-plus')>('element-plus')
  return {
    ...actual,
    ElMessage: { success: vi.fn(), warning: vi.fn(), error: vi.fn(), info: vi.fn() },
    ElMessageBox: { confirm: vi.fn(), alert: vi.fn() },
  }
})

vi.mock('vue-router', async () => {
  const { defineComponent, h } = await import('vue')
  return {
    RouterLink: defineComponent({
      name: 'RouterLink',
      props: { to: { type: [String, Object], default: '' } },
      setup(props, { slots }) {
        return () =>
          h(
            'a',
            { 'data-to': typeof props.to === 'string' ? props.to : JSON.stringify(props.to) },
            slots.default?.(),
          )
      },
    }),
    useRoute: () => ({ params: { itemKey: 'PAY-1' }, query: {} }),
    useRouter: () => ({ push: mocks.routerPush, replace: vi.fn() }),
  }
})

vi.mock('@/features/project/useProjectContext', async () => {
  const { ref } = await import('vue')
  return {
    useProjectContext: () => ({
      projectKey: ref('PAY'),
      project: ref({
        id: 'p1',
        key: 'PAY',
        name: '支付项目',
        ownerId: '1',
        ownerName: 'Tester',
        status: 'ACTIVE',
        bugVerificationFourEyes: true,
        createdAt: '2026-01-01T00:00:00Z',
        updatedAt: '2026-01-01T00:00:00Z',
      }),
      isFetching: ref(false),
    }),
  }
})

vi.mock('@/stores/auth', () => ({
  useAuthStore: () => ({
    user: { id: '1', username: 'tester', displayName: 'Tester' },
  }),
}))

vi.mock('@/features/workitem/ItemFormDialog.vue', () => ({
  default: {
    name: 'ItemFormDialog',
    props: ['modelValue', 'mode', 'projectKey', 'item', 'members', 'disabled'],
    emits: ['update:modelValue', 'created', 'saved', 'conflict'],
    template: '<div data-test="item-form-dialog" />',
  },
}))

vi.mock('@/features/workitem/components/CommentThread.vue', () => ({
  default: { name: 'CommentThread', template: '<div data-test="comment-thread" />' },
}))

vi.mock('@/features/workitem/components/ExternalLinksSection.vue', () => ({
  default: {
    name: 'ExternalLinksSection',
    props: ['itemKey', 'pollIntervalMs', 'maxPolls'],
    template: '<div data-test="external-links-section-stub" />',
  },
}))

vi.mock('@/features/workitem/components/ItemChildrenSection.vue', () => ({
  default: { name: 'ItemChildrenSection', template: '<div data-test="item-children" />' },
}))

vi.mock('@/features/workitem/components/ItemPerson.vue', () => ({
  default: { name: 'ItemPerson', props: ['name', 'avatarUrl'], template: '<span />' },
}))

vi.mock('@/features/workitem/components/ItemPriorityTag.vue', () => ({
  default: { name: 'ItemPriorityTag', props: ['value'], template: '<span />' },
}))

vi.mock('@/features/workitem/components/ItemSeverityTag.vue', () => ({
  default: { name: 'ItemSeverityTag', props: ['value'], template: '<span />' },
}))

vi.mock('@/features/workitem/components/ItemStateTag.vue', () => ({
  default: { name: 'ItemStateTag', props: ['name', 'category'], template: '<span />' },
}))

vi.mock('@/features/workitem/components/ItemTypeTag.vue', () => ({
  default: { name: 'ItemTypeTag', props: ['type'], template: '<span />' },
}))

vi.mock('@/features/workitem/WorklogSection.vue', () => ({
  default: { name: 'WorklogSection', template: '<div data-test="worklog-section" />' },
}))

vi.mock('@/features/ai/BugLinkedAiJobsSection.vue', () => ({
  default: {
    name: 'BugLinkedAiJobsSection',
    props: ['itemKey', 'itemStateCategory', 'projectArchived'],
    template: '<div data-test="bug-linked-ai-jobs-section-stub" />',
  },
}))

vi.mock('@/features/release/CreateReleaseDialog.vue', () => ({
  default: {
    name: 'CreateReleaseDialog',
    props: ['modelValue', 'mode', 'projectKey', 'selectedCandidates', 'joinableReleases'],
    emits: ['update:modelValue', 'completed'],
    template:
      '<div v-if="modelValue" data-test="create-release-dialog-stub" :data-mode="mode" :data-candidate-count="selectedCandidates?.length ?? 0" />',
  },
}))

vi.mock('@/features/release/ManualCandidateDialog.vue', () => ({
  default: {
    name: 'ManualCandidateDialog',
    props: ['modelValue', 'projectKey', 'defaultItemKey'],
    emits: ['update:modelValue', 'registered'],
    template:
      '<div v-if="modelValue" data-test="manual-candidate-dialog-stub" :data-default-item-key="defaultItemKey" />',
  },
}))

vi.mock('@/features/workitem/markdown', () => ({
  renderMarkdown: (value: string) => `<p>${value}</p>`,
}))

import { qk } from '@/api/queryKeys'
import ItemDetailView from './ItemDetailView.vue'

const ISO = '2026-12-01T00:00:00Z'

function makeItem(type: WorkItemType, overrides: Partial<WorkItemResponse> = {}): WorkItemResponse {
  return {
    id: '101',
    itemKey: 'PAY-1',
    projectKey: 'PAY',
    projectName: '支付项目',
    seq: '1',
    type,
    title: '测试工作项',
    description: '初始描述',
    stateId: 's1',
    stateName: '待办',
    stateCategory: 'todo',
    stateVerification: false,
    priority: 'P2',
    severity: null,
    assigneeId: null,
    assigneeName: null,
    assigneeAvatarUrl: null,
    reporterId: '1',
    reporterName: 'Tester',
    module: null,
    labels: [],
    estimateHours: null,
    startDate: null,
    dueDate: null,
    affectedScope: null,
    fixVersion: null,
    version: '1',
    closedAt: null,
    createdAt: ISO,
    updatedAt: ISO,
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

function setupDefaultMocks(type: WorkItemType = 'REQUIREMENT'): void {
  mocks.fetchWorkItem.mockResolvedValue(makeItem(type))
  mocks.fetchProjectRole.mockResolvedValue({ role: 'OWNER' })
  mocks.listMembers.mockResolvedValue([
    {
      userId: '1',
      username: 'tester',
      displayName: 'Tester',
      role: 'OWNER',
      joinedAt: ISO,
    },
  ])
  mocks.listStates.mockResolvedValue([
    { id: 's1', name: '待办', category: 'todo', sort: 1, active: true, verification: false },
  ])
  mocks.listIterations.mockResolvedValue([])
  mocks.listMilestones.mockResolvedValue([])
  mocks.listWorkItemEvents.mockResolvedValue({ list: [], total: 0, page: 1, size: 20 })
  mocks.listWorkItemFacets.mockResolvedValue({ modules: [], labels: [] })
  mocks.listWorkItems.mockResolvedValue({ list: [], total: 0, page: 1, size: 20 })
  mocks.listVerifications.mockResolvedValue({ list: [], total: 0, page: 1, size: 50 })
  mocks.getExternalLinks.mockResolvedValue([])
  mocks.fetchWorkItemReleaseSummary.mockResolvedValue({
    workItemId: '101',
    itemKey: 'PAY-1',
    candidate: null,
    activeJointIterationId: null,
    activeJointIterationKey: null,
    activeJointIterationTitle: null,
    activeStatus: null,
    currentRevision: null,
    currentRevisionStatus: null,
    memberStatus: null,
    latestReleaseTag: null,
    latestReleaseCommitSha: null,
    latestPublishedAt: null,
  } satisfies WorkItemReleaseSummaryResponse)
  mocks.listJointIterations.mockResolvedValue({ list: [], total: 0, page: 1, size: 50 })
}

async function settle(): Promise<void> {
  await flushPromises()
  await nextTick()
  await flushPromises()
  await nextTick()
}

const elStubs = {
  'el-skeleton': true,
  'el-alert': true,
  'el-button': true,
  'el-option': true,
  'el-select': true,
  'el-date-picker': true,
  'el-input-number': true,
  'el-popover': true,
  'el-radio': true,
  'el-radio-group': true,
  'el-form-item': true,
  'el-input': true,
  'el-form': true,
  'el-dialog': true,
  'el-tag': { template: '<span class="el-tag"><slot /></span>' },
  RouterLink: {
    props: ['to'],
    template: '<a :data-to="typeof to === \'string\' ? to : JSON.stringify(to)"><slot /></a>',
  },
  CreateReleaseDialog: {
    name: 'CreateReleaseDialog',
    props: ['modelValue', 'mode', 'projectKey', 'selectedCandidates', 'joinableReleases'],
    emits: ['update:modelValue', 'completed'],
    template:
      '<div v-if="modelValue" data-test="create-release-dialog-stub" :data-mode="mode" :data-candidate-count="selectedCandidates?.length ?? 0" />',
  },
  ManualCandidateDialog: {
    name: 'ManualCandidateDialog',
    props: ['modelValue', 'projectKey', 'defaultItemKey'],
    emits: ['update:modelValue', 'registered'],
    template:
      '<div v-if="modelValue" data-test="manual-candidate-dialog-stub" :data-default-item-key="defaultItemKey" />',
  },
}

const wrappers: Array<{ unmount: () => void }> = []

afterEach(() => {
  for (const wrapper of wrappers.splice(0)) {
    wrapper.unmount()
  }
})

function mountView() {
  const queryClient = new QueryClient({
    defaultOptions: { queries: { retry: false, gcTime: Infinity }, mutations: { retry: false } },
  })
  const wrapper = shallowMount(ItemDetailView, {
    global: {
      plugins: [[VueQueryPlugin, { queryClient }]],
      stubs: elStubs,
    },
  })
  wrappers.push(wrapper)
  return { wrapper, queryClient }
}

function savedSpyFor(queryClient: QueryClient) {
  return vi.spyOn(queryClient, 'invalidateQueries')
}

describe('ItemDetailView STEADTRACK-33 外部链接', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    setupDefaultMocks()
  })

  it.each<WorkItemType>(['REQUIREMENT', 'BUG', 'TASK'])(
    '对 %s 类型的工作项渲染外部链接区',
    async (type) => {
      setupDefaultMocks(type)
      const { wrapper } = mountView()
      await settle()

      const section = wrapper.findComponent({ name: 'ExternalLinksSection' })
      expect(section.exists()).toBe(true)
      expect(section.props('itemKey')).toBe('PAY-1')
    },
  )

  it('描述保存后失效外部链接缓存，仅标题变化不触发', async () => {
    const { wrapper, queryClient } = mountView()
    await settle()

    const dialog = wrapper.findComponent({ name: 'ItemFormDialog' })
    expect(dialog.exists()).toBe(true)
    const spy = savedSpyFor(queryClient)
    const externalKey = qk.itemExternalLinks('PAY-1')

    dialog.vm.$emit(
      'saved',
      makeItem('REQUIREMENT', {
        title: '修改描述后的标题',
        description: '新描述\nhttps://docmost.example.com/p/design-12345678',
        version: '2',
      }),
    )
    await settle()

    expect(spy).toHaveBeenCalledWith({ queryKey: externalKey })
    expect(wrapper.find('h1').text()).toBe('修改描述后的标题')

    spy.mockClear()
    dialog.vm.$emit(
      'saved',
      makeItem('REQUIREMENT', {
        title: '只改标题',
        description: '新描述\nhttps://docmost.example.com/p/design-12345678',
        version: '3',
      }),
    )
    await settle()

    expect(spy).not.toHaveBeenCalledWith({ queryKey: externalKey })
    expect(wrapper.find('h1').text()).toBe('只改标题')
  })
})

describe('ItemDetailView 交付与发布信息卡', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    setupDefaultMocks()
  })

  function makeCandidate(
    overrides: Partial<DeliveryCandidateResponse> = {},
  ): DeliveryCandidateResponse {
    return {
      id: 'cand-1',
      projectId: 'p1',
      projectKey: 'PAY',
      workItemId: '101',
      itemKey: 'PAY-1',
      itemTitle: '测试工作项',
      itemType: 'REQUIREMENT',
      producerType: 'AI',
      producerRef: 'job:88',
      sourceBranch: 'refs/heads/agent/PAY-1',
      sourceSha: 'abcdef1234567890abcdef1234567890abcdef12',
      changedFiles: ['src/App.vue'],
      acceptanceTestCommands: ['npm test'],
      acceptanceTestsRef: null,
      requirementSpecRef: null,
      sourceUpdated: false,
      status: 'AVAILABLE',
      activeJointIterationId: null,
      registeredBy: '1',
      createdAt: ISO,
      updatedAt: ISO,
      ...overrides,
    }
  }

  it('无交付记录时展示空态与发布台跳转链接', async () => {
    const { wrapper } = mountView()
    await settle()

    const section = wrapper.get('[data-test="workitem-release-section"]')
    expect(section.text()).toContain('交付与发布')
    expect(wrapper.find('[data-test="workitem-release-empty"]').exists()).toBe(true)
    expect(wrapper.get('[data-test="workitem-release-console-link"]').attributes('data-to')).toBe(
      JSON.stringify({ name: 'project-releases', params: { projectKey: 'PAY' } }),
    )
    await wrapper.get('[data-test="workitem-release-manual-register-btn"]').trigger('click')
    await settle()
    expect(
      wrapper.get('[data-test="manual-candidate-dialog-stub"]').attributes('data-default-item-key'),
    ).toBe('PAY-1')
  })

  it('已入联合迭代集时展示源分支、sourceSha 与联合迭代集徽标直达链接', async () => {
    mocks.fetchWorkItemReleaseSummary.mockResolvedValue({
      workItemId: '101',
      itemKey: 'PAY-1',
      candidate: makeCandidate({ status: 'IN_RELEASE', activeJointIterationId: 'rel-12' }),
      activeJointIterationId: 'rel-12',
      activeJointIterationKey: 'JI-12',
      activeJointIterationTitle: '支付联合发布',
      activeStatus: 'ACTIVE',
      currentRevision: 3,
      currentRevisionStatus: 'READY',
      memberStatus: 'PRECHECK_OK',
      latestReleaseTag: 'release/JI-10-r1',
      latestReleaseCommitSha: '9988776655443322',
      latestPublishedAt: ISO,
    } satisfies WorkItemReleaseSummaryResponse)

    const { wrapper } = mountView()
    await settle()

    expect(wrapper.get('[data-test="workitem-release-source-branch"]').text()).toBe('agent/PAY-1')
    expect(wrapper.get('[data-test="workitem-release-source-sha"]').text()).toBe('abcdef123456')

    const activeLink = wrapper.get('[data-test="workitem-release-active-link"]')
    expect(activeLink.text()).toContain('JI-12')
    expect(activeLink.text()).toContain('r3')
    expect(activeLink.text()).not.toContain('(READY)')
    expect(activeLink.attributes('data-to')).toBe(
      JSON.stringify({
        name: 'project-release-detail',
        params: { projectKey: 'PAY', releaseId: 'rel-12' },
      }),
    )
    expect(wrapper.get('[data-test="workitem-release-latest"]').text()).toContain('release/JI-10-r1')
    expect(wrapper.find('[data-test="workitem-release-pending-actions"]').exists()).toBe(false)
  })

  it('已存在候选且尚未入集时提供去发布台创建及弹窗创建联合迭代集入口', async () => {
    mocks.fetchWorkItemReleaseSummary.mockResolvedValue({
      workItemId: '101',
      itemKey: 'PAY-1',
      candidate: makeCandidate({ status: 'AVAILABLE', activeJointIterationId: null }),
      activeJointIterationId: null,
      activeJointIterationKey: null,
      activeJointIterationTitle: null,
      activeStatus: null,
      currentRevision: null,
      currentRevisionStatus: null,
      memberStatus: null,
      latestReleaseTag: null,
      latestReleaseCommitSha: null,
      latestPublishedAt: null,
    } satisfies WorkItemReleaseSummaryResponse)

    const { wrapper } = mountView()
    await settle()

    expect(wrapper.find('[data-test="workitem-release-pending-actions"]').exists()).toBe(true)
    // 管理员不重复展示冗余的「去发布台创建」按钮（右上角已有「前往项目发布台 →」）
    expect(wrapper.find('[data-test="workitem-release-go-candidates-btn"]').exists()).toBe(false)

    await wrapper.get('[data-test="workitem-release-create-btn"]').trigger('click')
    await settle()
    const dialog = wrapper.get('[data-test="create-release-dialog-stub"]')
    expect(dialog.attributes('data-mode')).toBe('create')
    expect(dialog.attributes('data-candidate-count')).toBe('1')

    wrapper
      .findComponent({ name: 'CreateReleaseDialog' })
      .vm.$emit('completed', { id: 'rel-99' } as JointIterationDetailResponse)
    await settle()
    expect(mocks.routerPush).toHaveBeenCalledWith({
      name: 'project-release-detail',
      params: { projectKey: 'PAY', releaseId: 'rel-99' },
    })
  })
})
