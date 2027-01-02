// SPDX-License-Identifier: MIT
import { beforeEach, describe, expect, it, vi } from 'vitest'
/* eslint-disable vue/one-component-per-file -- 测试用 Element Plus 最小 stub */
import { flushPromises, mount } from '@vue/test-utils'
import { computed, defineComponent, h, nextTick } from 'vue'
import { createMemoryHistory, createRouter, type Router } from 'vue-router'
import { QueryClient, VueQueryPlugin } from '@tanstack/vue-query'
import {
  SHA_BASE,
  SHA_BASE_NEXT,
  SHA_SRC_2,
  makeDetail,
  makeEvent,
  makeMember,
  makeResolution,
  makeRevisionDetail,
  makeSnapshot,
} from './releaseFixtures'

const apiMocks = vi.hoisted(() => ({
  fetchJointIteration: vi.fn(),
  rebaseJointIterationBase: vi.fn(),
  precheckJointIteration: vi.fn(),
  resolveJointIterationConflicts: vi.fn(),
  approveConflictResolution: vi.fn(),
  freezeJointIteration: vi.fn(),
  unfreezeJointIteration: vi.fn(),
  updateJointIterationMembers: vi.fn(),
  listReleaseCandidates: vi.fn(),
  listIterationStageSettings: vi.fn(),
  rollbackJointIteration: vi.fn(),
  cancelJointIteration: vi.fn(),
  confirm: vi.fn(),
  prompt: vi.fn(),
}))

vi.mock('@/api/releases', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@/api/releases')>()
  return {
    ...actual,
    fetchJointIteration: apiMocks.fetchJointIteration,
    rebaseJointIterationBase: apiMocks.rebaseJointIterationBase,
    precheckJointIteration: apiMocks.precheckJointIteration,
    resolveJointIterationConflicts: apiMocks.resolveJointIterationConflicts,
    approveConflictResolution: apiMocks.approveConflictResolution,
    freezeJointIteration: apiMocks.freezeJointIteration,
    unfreezeJointIteration: apiMocks.unfreezeJointIteration,
    updateJointIterationMembers: apiMocks.updateJointIterationMembers,
    listReleaseCandidates: apiMocks.listReleaseCandidates,
    rollbackJointIteration: apiMocks.rollbackJointIteration,
    cancelJointIteration: apiMocks.cancelJointIteration,
  }
})

vi.mock('@/api/iterations', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@/api/iterations')>()
  return {
    ...actual,
    listIterationStageSettings: apiMocks.listIterationStageSettings,
  }
})

vi.mock('@/features/project/useProjectContext', () => ({
  useProjectContext: () => ({
    projectKey: computed(() => 'STEADTRACK'),
    project: computed(() => ({
      id: '1',
      key: 'STEADTRACK',
      name: 'SteadTrack研发平台',
      description: '',
      ownerId: 'u1',
      ownerName: '张三',
      status: 'ACTIVE' as const,
      bugVerificationFourEyes: true,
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
    ElMessage: { success: vi.fn(), warning: vi.fn(), error: vi.fn() },
    ElMessageBox: { confirm: apiMocks.confirm, prompt: apiMocks.prompt },
  }
})

import ReleaseDetailView from './ReleaseDetailView.vue'

const ElButtonStub = defineComponent({
  name: 'ElButtonStub',
  props: {
    disabled: { type: Boolean, default: false },
    loading: { type: Boolean, default: false },
    type: { type: String, default: '' },
    size: { type: String, default: '' },
    plain: { type: Boolean, default: false },
    text: { type: Boolean, default: false },
  },
  emits: ['click'],
  setup(props, { slots, emit }) {
    return () =>
      h('button', { disabled: props.disabled, onClick: () => emit('click') }, slots.default?.())
  },
})

const ElSelectStub = defineComponent({
  name: 'ElSelectStub',
  props: { modelValue: { type: [String, Number], default: '' } },
  emits: ['update:modelValue', 'change'],
  setup(props, { slots }) {
    return () =>
      h(
        'div',
        { class: 'el-select-stub', 'data-value': String(props.modelValue ?? '') },
        slots.default?.(),
      )
  },
})

const ElOptionStub = defineComponent({
  name: 'ElOptionStub',
  props: { label: { type: String, default: '' }, value: { type: [String, Number], default: '' } },
  setup(props) {
    return () => h('div', { class: 'el-option-stub', 'data-value': String(props.value) }, props.label)
  },
})

const ElInputStub = defineComponent({
  name: 'ElInputStub',
  props: { modelValue: { type: String, default: '' }, placeholder: { type: String, default: '' } },
  emits: ['update:modelValue'],
  setup(props, { emit }) {
    return () =>
      h('input', {
        class: 'el-input-stub',
        value: props.modelValue,
        placeholder: props.placeholder,
        onInput: (e: Event) => emit('update:modelValue', (e.target as HTMLInputElement).value),
      })
  },
})

const ElDialogStub = defineComponent({
  name: 'ElDialogStub',
  props: { modelValue: { type: Boolean, default: false }, title: { type: String, default: '' } },
  emits: ['close', 'update:modelValue'],
  setup(props, { slots }) {
    return () =>
      props.modelValue
        ? h('div', { class: 'el-dialog-stub', 'data-title': props.title }, [
            h('div', slots.default?.()),
            h('div', slots.footer?.()),
          ])
        : null
  },
})

const ElCheckboxStub = defineComponent({
  name: 'ElCheckboxStub',
  props: { modelValue: { type: Boolean, default: false } },
  emits: ['update:modelValue'],
  setup(props, { slots, emit }) {
    return () =>
      h('label', [
        h('input', {
          type: 'checkbox',
          checked: props.modelValue,
          onChange: (e: Event) => emit('update:modelValue', (e.target as HTMLInputElement).checked),
        }),
        slots.default?.(),
      ])
  },
})

const ElAlertStub = defineComponent({
  name: 'ElAlertStub',
  props: { title: { type: String, default: '' }, description: { type: String, default: '' } },
  setup(props, { slots }) {
    return () =>
      h('div', { class: 'el-alert-stub' }, [props.title, props.description, slots.default?.()])
  },
})

const ElEmptyStub = defineComponent({
  name: 'ElEmptyStub',
  props: { description: { type: String, default: '' } },
  setup(props) {
    return () => h('div', { class: 'el-empty-stub' }, props.description)
  },
})

const stubs = {
  'el-alert': ElAlertStub,
  'el-button': ElButtonStub,
  'el-checkbox': ElCheckboxStub,
  'el-dialog': ElDialogStub,
  'el-empty': ElEmptyStub,
  'el-form': { template: '<form><slot /></form>' },
  'el-form-item': { props: ['label'], template: '<div><slot /></div>' },
  'el-input': ElInputStub,
  'el-option': ElOptionStub,
  'el-select': ElSelectStub,
  'el-skeleton': { template: '<div class="el-skeleton-stub" />' },
  'el-tag': { template: '<span class="el-tag-stub"><slot /></span>' },
}

function createTestRouter(): Router {
  const EmptyView = defineComponent({ setup: () => () => h('div') })
  return createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/projects/:projectKey/releases', name: 'project-releases', component: EmptyView },
      {
        path: '/projects/:projectKey/releases/:releaseId',
        name: 'project-release-detail',
        component: EmptyView,
      },
      {
        path: '/projects/:projectKey/items/:itemKey',
        name: 'project-item-detail',
        component: EmptyView,
      },
    ],
  })
}

async function mountDetail(path = '/projects/STEADTRACK/releases/12') {
  const router = createTestRouter()
  await router.push(path)
  await router.isReady()
  const queryClient = new QueryClient({
    defaultOptions: { queries: { retry: false, gcTime: Infinity }, mutations: { retry: false } },
  })
  const wrapper = mount(ReleaseDetailView, {
    global: {
      plugins: [router, [VueQueryPlugin, { queryClient }]],
      stubs,
    },
  })
  await flushPromises()
  await nextTick()
  await flushPromises()
  return { wrapper, router }
}

describe('ReleaseDetailView', () => {
  beforeEach(() => {
    Object.values(apiMocks).forEach((fn) => fn.mockReset())
    apiMocks.confirm.mockResolvedValue('confirm')
    apiMocks.fetchJointIteration.mockResolvedValue(makeDetail())
    apiMocks.rebaseJointIterationBase.mockResolvedValue(
      makeDetail({
        currentRevision: 4,
        baseDrifted: false,
        selectedRevision: makeRevisionDetail({ revision: 4, baseSha: SHA_BASE_NEXT }),
      }),
    )
    apiMocks.approveConflictResolution.mockResolvedValue(
      makeDetail({
        selectedRevision: makeRevisionDetail({
          conflictResolutions: [makeResolution({ approvalStatus: 'APPROVED', approvedBy: '张三' })],
        }),
      }),
    )
    apiMocks.freezeJointIteration.mockResolvedValue(
      makeDetail({ status: 'QUEUED', frozenRevision: 3, queuePosition: 1 }),
    )
    apiMocks.updateJointIterationMembers.mockResolvedValue(makeDetail({ currentRevision: 4 }))
    apiMocks.listReleaseCandidates.mockResolvedValue([])
    apiMocks.listIterationStageSettings.mockResolvedValue({ version: '1', stages: [] })
    apiMocks.rollbackJointIteration.mockResolvedValue(makeDetail({ status: 'ROLLED_BACK' }))
  })

  it('Revision 切换至历史 SUPERSEDED 版本时进入只读审计模式，并可切回当前版本', async () => {
    apiMocks.fetchJointIteration.mockImplementation(
      async (_key: string, _id: string, query: { revision?: number }) => {
        if (query.revision === 2) {
          return makeDetail({
            currentRevision: 3,
            selectedRevision: makeRevisionDetail({
              revision: 2,
              status: 'SUPERSEDED',
              supersededByRevision: 3,
            }),
          })
        }
        return makeDetail()
      },
    )

    const { wrapper } = await mountDetail()
    expect(wrapper.find('[data-test="historical-readonly-banner"]').exists()).toBe(false)

    const switcher = wrapper.findComponent({ name: 'ElSelectStub' })
    switcher.vm.$emit('change', 2)
    await flushPromises()
    await nextTick()
    await flushPromises()

    expect(wrapper.get('[data-test="historical-readonly-banner"]').text()).toContain('只读审计模式')
    expect(wrapper.find('[data-test="detail-primary-action-btn"]').exists()).toBe(false)
    expect(wrapper.get('[data-test="detail-historical-tag"]').text()).toContain('r2')
    expect(wrapper.get('[data-test="stepper-historical-note"]').text()).toContain('历史版本')
    expect(wrapper.find('[data-test="member-remove-btn"]').exists()).toBe(false)

    await wrapper.get('[data-test="switch-to-current-rev-btn"]').trigger('click')
    await flushPromises()
    await nextTick()
    await flushPromises()
    expect(wrapper.find('[data-test="historical-readonly-banner"]').exists()).toBe(false)
  })

  it('基线前进横幅展示前后 SHA，点击「基于最新基线生成 r+1」调用 rebase 接口', async () => {
    apiMocks.fetchJointIteration.mockResolvedValue(
      makeDetail({
        baseDrifted: true,
        latestRemoteBaseSha: SHA_BASE_NEXT,
      }),
    )
    const { wrapper } = await mountDetail()

    const banner = wrapper.get('[data-test="base-drift-banner"]')
    expect(banner.text()).toContain(SHA_BASE.slice(0, 7))
    expect(banner.text()).toContain(SHA_BASE_NEXT.slice(0, 7))

    await banner.get('[data-test="rebase-base-btn"]').trigger('click')
    await flushPromises()

    expect(apiMocks.rebaseJointIterationBase).toHaveBeenCalledWith(
      'STEADTRACK',
      '12',
      { targetBaseSha: SHA_BASE_NEXT },
      { silentError: true },
    )
  })

  it('成员清单支持 DRAFT 排序、SOURCE_UPDATED 同步、INVALIDATED 提示与剔除阻塞成员', async () => {
    apiMocks.fetchJointIteration.mockResolvedValue(
      makeDetail({
        status: 'DRAFT',
        selectedRevision: makeRevisionDetail({
          status: 'CREATED',
          members: [
            makeMember({
              id: '501',
              workItemId: '401',
              itemKey: 'STEADTRACK-43',
              mergeOrder: 1,
              sourceUpdated: true,
              memberStatus: 'SOURCE_UPDATED',
              latestSourceSha: SHA_SRC_2,
            }),
            makeMember({
              id: '502',
              workItemId: '402',
              itemKey: 'STEADTRACK-44',
              mergeOrder: 2,
              memberStatus: 'INVALIDATED',
              sourceSha: SHA_SRC_2,
              effectiveSha: SHA_SRC_2,
            }),
          ],
        }),
      }),
    )

    const { wrapper } = await mountDetail()
    const rows = wrapper.findAll('[data-test="release-member-row"]')
    expect(rows).toHaveLength(2)
    expect(rows[0]?.find('[data-test="member-source-updated-hint"]').exists()).toBe(true)
    expect(rows[1]?.get('[data-test="member-invalidated-hint"]').text()).toContain(
      '冲突解决依赖失效',
    )

    // 批量调序：点击「调整顺序」→ 下移 → 保存顺序并生成新版本（仅发 1 次 REORDER）
    await wrapper.get('[data-test="members-reorder-toggle"]').trigger('click')
    await nextTick()
    const editRows = wrapper.findAll('[data-test="release-member-row"]')
    await editRows[0]?.get('[data-test="member-move-down"]').trigger('click')
    await nextTick()
    expect(apiMocks.updateJointIterationMembers).not.toHaveBeenCalled()
    await wrapper.get('[data-test="members-reorder-save"]').trigger('click')
    await flushPromises()
    expect(apiMocks.updateJointIterationMembers).toHaveBeenCalledWith(
      'STEADTRACK',
      '12',
      expect.objectContaining({
        action: 'REORDER',
        workItemIds: ['402', '401'],
      }),
      { silentError: true },
    )

    // 同步第一个成员最新提交
    const afterRows = wrapper.findAll('[data-test="release-member-row"]')
    await afterRows[0]?.get('[data-test="member-sync-btn"]').trigger('click')
    await flushPromises()
    expect(apiMocks.updateJointIterationMembers).toHaveBeenCalledWith(
      'STEADTRACK',
      '12',
      expect.objectContaining({
        action: 'SYNC_SOURCE',
        targetWorkItemId: '401',
      }),
      { silentError: true },
    )

    // 剔除第二个阻塞成员
    await afterRows[1]?.get('[data-test="member-remove-btn"]').trigger('click')
    await flushPromises()
    expect(apiMocks.confirm).toHaveBeenCalled()
    expect(apiMocks.updateJointIterationMembers).toHaveBeenCalledWith(
      'STEADTRACK',
      '12',
      expect.objectContaining({
        action: 'REMOVE',
        targetWorkItemId: '402',
      }),
      { silentError: true },
    )

    // 详情页直接追加候选成员
    apiMocks.listReleaseCandidates.mockResolvedValueOnce([
      {
        id: '105',
        projectId: '1',
        projectKey: 'STEADTRACK',
        workItemId: '405',
        itemKey: 'STEADTRACK-45',
        itemTitle: '补充报表字段',
        itemType: 'REQUIREMENT',
        producerType: 'AI',
        producerRef: null,
        sourceBranch: 'agent/STEADTRACK-45',
        sourceSha: SHA_SRC_2,
        changedFiles: [],
        acceptanceTestCommands: [],
        acceptanceTestsRef: null,
        requirementSpecRef: null,
        sourceUpdated: false,
        status: 'AVAILABLE',
        activeJointIterationId: null,
        registeredBy: 'u1',
        createdAt: '',
        updatedAt: '',
      },
    ])
    await wrapper.get('[data-test="members-add-btn"]').trigger('click')
    await flushPromises()
    await nextTick()
    await wrapper.get('[data-test="add-member-checkbox"] input').setValue(true)
    await nextTick()
    await wrapper.get('[data-test="add-members-submit-btn"]').trigger('click')
    await flushPromises()
    expect(apiMocks.updateJointIterationMembers).toHaveBeenCalledWith(
      'STEADTRACK',
      '12',
      expect.objectContaining({
        action: 'ADD',
        workItemIds: ['405'],
      }),
      { silentError: true },
    )
  })

  it('命中高风险未审批冲突解决时禁用冻结入队，批准后解锁并支持冻结', async () => {
    apiMocks.fetchJointIteration.mockResolvedValue(
      makeDetail({
        selectedRevision: makeRevisionDetail({
          status: 'READY',
          conflictResolutions: [
            makeResolution({
              finalRiskLevel: 'HIGH',
              approvalStatus: 'PENDING',
              testResults: {
                results: [
                  {
                    workItemId: '401',
                    itemKey: 'STEADTRACK-43',
                    passed: true,
                    commands: ['mvn test'],
                    durationMs: 1200,
                    logTail: 'Tests run: 5, Failures: 0',
                  },
                ],
              },
            }),
          ],
        }),
      }),
    )
    const { wrapper } = await mountDetail()

    expect(wrapper.find('[data-test="high-risk-approval-blocker-alert"]').exists()).toBe(true)
    expect(wrapper.get('[data-test="resolution-test-log"]').text()).toContain(
      'Tests run: 5, Failures: 0',
    )
    expect(wrapper.find('[data-test="scroll-to-conflict-btn"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="primary-action-disabled-hint"]').exists()).toBe(false)
    const primaryBtn = wrapper.get('[data-test="detail-primary-action-btn"]')
    expect(primaryBtn.text()).toBe('审批并冻结入队')
    expect(primaryBtn.attributes('disabled')).toBeDefined()

    // 验证只读集成分支、MR、制品、预览地址展示
    expect(wrapper.get('[data-test="integration-branch-link"]').text()).toBe('integration/ji-12/r3')
    expect(wrapper.get('[data-test="integration-mr-link"]').text()).toBe('MR !215')
    expect(wrapper.get('[data-test="revision-artifact-ref"]').text()).toBe(
      'registry.example.com/steadtrack:rc-ji12-r3-eeeeeeeeee',
    )
    expect(wrapper.get('[data-test="revision-preview-url"]').text()).toBe(
      'https://preview-ji12-r3.steadtrack.example.com',
    )

    // 批准高风险冲突解决（服务端持久化后刷新详情）
    const approvedDetail = makeDetail({
      selectedRevision: makeRevisionDetail({
        status: 'READY',
        conflictResolutions: [
          makeResolution({
            finalRiskLevel: 'HIGH',
            approvalStatus: 'APPROVED',
            approvedBy: '张三',
          }),
        ],
      }),
    })
    apiMocks.approveConflictResolution.mockResolvedValueOnce(approvedDetail)
    apiMocks.fetchJointIteration.mockResolvedValue(approvedDetail)

    await wrapper.get('[data-test="resolution-approval-note"]').setValue('已逐行复核鉴权逻辑')
    await wrapper.get('[data-test="resolution-approve-btn"]').trigger('click')
    await flushPromises()
    await nextTick()
    await flushPromises()

    expect(apiMocks.approveConflictResolution).toHaveBeenCalledWith(
      'STEADTRACK',
      '12',
      '901',
      { approved: true, note: '已逐行复核鉴权逻辑' },
      { silentError: true },
    )

    // 批准后主按钮解锁，点击弹出冻结确认弹窗并提交
    const unlockedPrimary = wrapper.get('[data-test="detail-primary-action-btn"]')
    expect(unlockedPrimary.attributes('disabled')).toBeUndefined()
    await unlockedPrimary.trigger('click')
    await nextTick()

    await wrapper.get('[data-test="freeze-submit-btn"]').trigger('click')
    await flushPromises()
    expect(apiMocks.freezeJointIteration).toHaveBeenCalledWith(
      'STEADTRACK',
      '12',
      expect.objectContaining({ revision: 3, enqueueImmediately: true }),
      { silentError: true },
    )
  })

  it('已发布集合展示快照与审计时间线，FORWARD_FIX_ONLY 模式禁止提交代码回滚并引导向前修复', async () => {
    apiMocks.fetchJointIteration.mockResolvedValue(
      makeDetail({
        status: 'PUBLISHED',
        frozenRevision: 3,
        selectedRevision: makeRevisionDetail({ status: 'PUBLISHED' }),
        releaseSnapshot: makeSnapshot({ rollbackMode: 'FORWARD_FIX_ONLY' }),
        events: [
          makeEvent({ seq: 1, eventType: 'JI_CREATED', message: '创建 JI-12' }),
          makeEvent({ id: '702', seq: 2, eventType: 'PUBLISHED', message: '原子发布成功' }),
        ],
      }),
    )

    const { wrapper } = await mountDetail()
    expect(wrapper.get('[data-test="snapshot-release-tag"]').text()).toBe('release/JI-12-r3')
    expect(wrapper.findAll('[data-test="release-timeline-event"]')).toHaveLength(2)

    await wrapper.get('[data-test="detail-primary-action-btn"]').trigger('click')
    await nextTick()

    const dialog = wrapper.get('[data-test="rollback-confirm-dialog"]')
    expect(dialog.find('[data-test="rollback-forward-fix-alert"]').exists()).toBe(true)
    expect(dialog.find('[data-test="rollback-submit-btn"]').exists()).toBe(false)
    expect(dialog.find('[data-test="rollback-go-forward-fix-btn"]').exists()).toBe(true)
    expect(apiMocks.rollbackJointIteration).not.toHaveBeenCalled()
  })

  it('STANDARD_REVERT 模式正常提交回滚，QUEUED 状态解冻退出队列需二次确认', async () => {
    apiMocks.fetchJointIteration.mockResolvedValueOnce(
      makeDetail({
        status: 'PUBLISHED',
        frozenRevision: 3,
        selectedRevision: makeRevisionDetail({ status: 'PUBLISHED' }),
        releaseSnapshot: makeSnapshot({ rollbackMode: 'STANDARD_REVERT' }),
      }),
    )
    apiMocks.rollbackJointIteration.mockResolvedValueOnce(
      makeDetail({ status: 'ROLLED_BACK', selectedRevision: makeRevisionDetail({ status: 'PUBLISHED' }) }),
    )
    const { wrapper } = await mountDetail()
    await wrapper.get('[data-test="detail-primary-action-btn"]').trigger('click')
    await nextTick()

    const dialog = wrapper.get('[data-test="rollback-confirm-dialog"]')
    expect(dialog.find('[data-test="rollback-standard-alert"]').exists()).toBe(true)
    await dialog.get('[data-test="rollback-reason-input"]').setValue('线上异常')
    await dialog.get('[data-test="rollback-submit-btn"]').trigger('click')
    await flushPromises()
    expect(apiMocks.rollbackJointIteration).toHaveBeenCalledWith(
      'STEADTRACK',
      '12',
      { reason: '线上异常', artifactOnly: false },
      { silentError: true },
    )
    wrapper.unmount()

    apiMocks.fetchJointIteration.mockResolvedValue(
      makeDetail({
        status: 'QUEUED',
        frozenRevision: 3,
        selectedRevision: makeRevisionDetail({ status: 'FROZEN' }),
      }),
    )
    apiMocks.unfreezeJointIteration.mockResolvedValueOnce(makeDetail({ status: 'ACTIVE' }))
    apiMocks.prompt.mockResolvedValueOnce({ value: '临时插单' })
    const queued = await mountDetail()
    await queued.wrapper.get('[data-test="detail-primary-action-btn"]').trigger('click')
    await flushPromises()
    expect(apiMocks.prompt).toHaveBeenCalled()
    expect(apiMocks.unfreezeJointIteration).toHaveBeenCalledWith(
      'STEADTRACK',
      '12',
      { reason: '临时插单' },
      { silentError: true },
    )
    queued.wrapper.unmount()
  })

  it('详情页展示所属环境徽标，失败现场直达 GitLab 优先 MR，并展示真实流水线链接', async () => {
    apiMocks.fetchJointIteration.mockResolvedValue(
      makeDetail({
        iterationStage: 'INTEGRATION_TEST',
        selectedRevision: makeRevisionDetail({
          status: 'VALIDATION_FAILED',
          failureReason: '单元测试失败',
          validationReport: {
            summary: '流水线失败',
            pipeline: {
              status: 'failed',
              url: 'https://gitlab.example.com/team/steadtrack/-/pipelines/9',
            },
          },
        }),
      }),
    )
    const { wrapper } = await mountDetail()
    expect(wrapper.get('[data-test="detail-env-tag"]').text()).toBe('集成测试 sit')
    const jump = wrapper.get('[data-test="failure-gitlab-link"]')
    expect(jump.attributes('href')).toBe(
      'https://gitlab.example.com/team/steadtrack/-/merge_requests/215',
    )
    expect(jump.attributes('target')).toBe('_blank')
    expect(jump.attributes('rel')).toBe('noopener noreferrer')
    const pipeline = wrapper.get('[data-test="integration-pipeline-link"]')
    expect(pipeline.attributes('href')).toBe(
      'https://gitlab.example.com/team/steadtrack/-/pipelines/9',
    )
    expect(pipeline.text()).toContain('查看流水线（failed）')
  })

  it('无 MR/分支/流水线 URL 时不渲染死链，仅展示状态与占位', async () => {
    apiMocks.fetchJointIteration.mockResolvedValue(
      makeDetail({
        iterationStage: 'DEV',
        selectedRevision: makeRevisionDetail({
          status: 'VALIDATION_FAILED',
          failureReason: '构建失败',
          mrIid: null,
          mrUrl: null,
          integrationBranch: null,
          validationReport: {},
        }),
      }),
    )
    const { wrapper } = await mountDetail()
    expect(wrapper.get('[data-test="detail-env-tag"]').text()).toBe('阶段：开发')
    expect(wrapper.find('[data-test="failure-gitlab-link"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="integration-mr-link"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="integration-no-mr"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="integration-pipeline-link"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="integration-no-pipeline"]').exists()).toBe(true)
  })

  it('项目禁用迭代阶段后详情页环境徽标显示已禁用，不冒充环境', async () => {
    apiMocks.listIterationStageSettings.mockResolvedValue({
      version: '1',
      stages: [{ stageCode: 'INTEGRATION_TEST', label: '集成测试', order: 3, enabled: false }],
    })
    apiMocks.fetchJointIteration.mockResolvedValue(
      makeDetail({ iterationStage: 'INTEGRATION_TEST' }),
    )
    const { wrapper } = await mountDetail()
    expect(wrapper.get('[data-test="detail-env-tag"]').text()).toBe('集成测试（已禁用）')
  })
})
