// SPDX-License-Identifier: MIT
import { beforeEach, describe, expect, it, vi } from 'vitest'
/* eslint-disable vue/one-component-per-file -- 测试用 Element Plus 最小 stub */
import { flushPromises, mount } from '@vue/test-utils'
import { computed, defineComponent, h, nextTick } from 'vue'
import { createMemoryHistory, createRouter, type Router } from 'vue-router'
import { QueryClient, VueQueryPlugin } from '@tanstack/vue-query'
import {
  SHA_BASE,
  SHA_SRC_2,
  makeCandidate,
  makeDetail,
  makePolicy,
  makeQueue,
  makeSnapshot,
  makeSummary,
} from './releaseFixtures'

const apiMocks = vi.hoisted(() => ({
  fetchProjectRole: vi.fn(),
  fetchProjectReleasePolicy: vi.fn(),
  listReleaseBranches: vi.fn(),
  fetchPublishQueue: vi.fn(),
  listReleaseCandidates: vi.fn(),
  listJointIterations: vi.fn(),
  fetchJointIteration: vi.fn(),
  registerManualReleaseCandidate: vi.fn(),
  createJointIteration: vi.fn(),
  updateJointIterationMembers: vi.fn(),
  cancelJointIteration: vi.fn(),
  rollbackJointIteration: vi.fn(),
  listWorkItems: vi.fn(),
  listIterations: vi.fn(),
  listIterationStageSettings: vi.fn(),
  prompt: vi.fn(),
}))

vi.mock('@/api/projects', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@/api/projects')>()
  return { ...actual, fetchProjectRole: apiMocks.fetchProjectRole }
})

vi.mock('@/api/releases', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@/api/releases')>()
  return {
    ...actual,
    fetchProjectReleasePolicy: apiMocks.fetchProjectReleasePolicy,
    listReleaseBranches: apiMocks.listReleaseBranches,
    fetchPublishQueue: apiMocks.fetchPublishQueue,
    listReleaseCandidates: apiMocks.listReleaseCandidates,
    listJointIterations: apiMocks.listJointIterations,
    fetchJointIteration: apiMocks.fetchJointIteration,
    registerManualReleaseCandidate: apiMocks.registerManualReleaseCandidate,
    createJointIteration: apiMocks.createJointIteration,
    updateJointIterationMembers: apiMocks.updateJointIterationMembers,
    cancelJointIteration: apiMocks.cancelJointIteration,
    rollbackJointIteration: apiMocks.rollbackJointIteration,
  }
})

vi.mock('@/api/workitems', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@/api/workitems')>()
  return { ...actual, listWorkItems: apiMocks.listWorkItems }
})

vi.mock('@/api/iterations', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@/api/iterations')>()
  return {
    ...actual,
    listIterations: apiMocks.listIterations,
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
    ElMessageBox: { prompt: apiMocks.prompt, confirm: vi.fn() },
  }
})

import ProjectReleasesView from './ProjectReleasesView.vue'

const ElButtonStub = defineComponent({
  name: 'ElButtonStub',
  props: {
    disabled: { type: Boolean, default: false },
    loading: { type: Boolean, default: false },
    type: { type: String, default: '' },
    size: { type: String, default: '' },
    plain: { type: Boolean, default: false },
    link: { type: Boolean, default: false },
  },
  emits: ['click'],
  setup(props, { slots, emit }) {
    return () =>
      h('button', { disabled: props.disabled, onClick: () => emit('click') }, slots.default?.())
  },
})

const ElSelectStub = defineComponent({
  name: 'ElSelectStub',
  props: {
    modelValue: { type: [String, Number], default: '' },
    options: { type: Array<{ label: string; value: string }>, default: () => [] },
    allowCreate: Boolean,
    disabled: { type: Boolean, default: false },
  },
  emits: ['update:modelValue', 'change'],
  setup(props, { slots, emit }) {
    return () =>
      h(
        'div',
        {
          class: 'el-select-stub',
          'data-value': String(props.modelValue ?? ''),
          'data-creatable': String(props.allowCreate),
          onClick: () => {
            emit('update:modelValue', props.modelValue)
          },
        },
        slots.default?.() ?? props.options.map(({ label, value }) =>
          h('div', { class: 'el-option-stub', 'data-value': value }, label),
        ),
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
  props: {
    modelValue: { type: String, default: '' },
    disabled: { type: Boolean, default: false },
    placeholder: { type: String, default: '' },
  },
  emits: ['update:modelValue', 'change'],
  setup(props, { emit }) {
    return () =>
      h('input', {
        class: 'el-input-stub',
        value: props.modelValue,
        disabled: props.disabled,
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
            h('div', { class: 'el-dialog-stub__body' }, slots.default?.()),
            h('div', { class: 'el-dialog-stub__foot' }, slots.footer?.()),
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
      h('label', { class: 'el-checkbox-stub' }, [
        h('input', {
          type: 'checkbox',
          checked: props.modelValue,
          onChange: (e: Event) => emit('update:modelValue', (e.target as HTMLInputElement).checked),
        }),
        slots.default?.(),
      ])
  },
})

const ElSwitchStub = defineComponent({
  name: 'ElSwitchStub',
  props: { modelValue: { type: Boolean, default: false } },
  emits: ['update:modelValue'],
  setup(props, { emit }) {
    return () =>
      h('input', {
        type: 'checkbox',
        class: 'el-switch-stub',
        checked: props.modelValue,
        onChange: (e: Event) => emit('update:modelValue', (e.target as HTMLInputElement).checked),
      })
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
  setup(props, { slots }) {
    return () => h('div', { class: 'el-empty-stub' }, [props.description, slots.default?.()])
  },
})

const stubs = {
  'el-alert': ElAlertStub,
  'el-button': ElButtonStub,
  'el-checkbox': ElCheckboxStub,
  'el-dialog': ElDialogStub,
  'el-dropdown': { template: '<div class="el-dropdown-stub"><slot /><slot name="dropdown" /></div>' },
  'el-dropdown-menu': { template: '<div class="el-dropdown-menu-stub"><slot /></div>' },
  'el-dropdown-item': { emits: ['click'], template: '<button type="button" class="el-dropdown-item-stub" @click="$emit(\'click\')"><slot /></button>' },
  'el-empty': ElEmptyStub,
  'el-form': { template: '<form><slot /></form>' },
  'el-form-item': { props: ['label'], template: '<div><slot /></div>' },
  'el-input': ElInputStub,
  'el-option': ElOptionStub,
  'el-pagination': { template: '<div class="el-pagination-stub" />' },
  'el-select': ElSelectStub,
  'el-select-v2': ElSelectStub,
  'el-skeleton': { template: '<div class="el-skeleton-stub" />' },
  'el-switch': ElSwitchStub,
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
      { path: '/projects/:projectKey/settings', name: 'project-settings', component: EmptyView },
    ],
  })
}

async function mountView(initialPath = '/projects/STEADTRACK/releases') {
  const router = createTestRouter()
  await router.push(initialPath)
  await router.isReady()
  const queryClient = new QueryClient({
    defaultOptions: { queries: { retry: false, gcTime: Infinity }, mutations: { retry: false } },
  })
  const wrapper = mount(ProjectReleasesView, {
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

describe('ProjectReleasesView', () => {
  beforeEach(() => {
    Object.values(apiMocks).forEach((fn) => fn.mockReset())
    apiMocks.fetchProjectRole.mockResolvedValue({ role: 'OWNER' })
    apiMocks.fetchProjectReleasePolicy.mockResolvedValue(makePolicy())
    apiMocks.listReleaseBranches.mockResolvedValue({
      defaultBranch: 'refs/heads/trunk',
      branches: ['zeta', 'refs/heads/trunk', 'release/v2', 'refs/heads/alpha', 'alpha'],
    })
    apiMocks.fetchPublishQueue.mockResolvedValue(
      makeQueue({
        publishing: {
          jointIterationId: '10',
          jointIterationKey: 'JI-10',
          title: '支付限流修复',
          status: 'PUBLISHING',
          currentRevision: 2,
          frozenRevision: 2,
          queuePosition: 0,
          riskLevel: 'LOW',
          baseDrifted: false,
          currentRevisionStatus: 'FROZEN',
          enqueuedAt: '2026-12-28T03:00:00Z',
        },
        queued: [
          {
            jointIterationId: '11',
            jointIterationKey: 'JI-11',
            title: '权限审计导出',
            status: 'QUEUED',
            currentRevision: 4,
            frozenRevision: 3,
            queuePosition: 1,
            riskLevel: 'MEDIUM',
            baseDrifted: true,
            currentRevisionStatus: 'VALIDATING',
            enqueuedAt: '2026-12-28T03:10:00Z',
          },
        ],
      }),
    )
    apiMocks.listReleaseCandidates.mockResolvedValue([
      makeCandidate(),
      makeCandidate({
        id: '102',
        workItemId: '402',
        itemKey: 'STEADTRACK-44',
        itemTitle: '权限校验重构',
        producerType: 'HUMAN',
        sourceBranch: 'feat/STEADTRACK-44',
        sourceSha: SHA_SRC_2,
        changedFiles: ['backend/src/SecurityConfig.java', 'backend/src/RoleFilter.java'],
      }),
    ])
    apiMocks.listJointIterations.mockImplementation(
      async (_key: string, query: { status?: unknown }) => {
        const statuses = Array.isArray(query.status) ? query.status : []
        if (statuses.includes('PUBLISHED')) {
          return {
            list: [
              makeSummary({
                id: '9',
                jointIterationKey: 'JI-9',
                title: '基础登录加固',
                status: 'PUBLISHED',
                baseRef: 'refs/heads/old/v1',
                currentRevision: 2,
                frozenRevision: 2,
                releaseTag: 'release/JI-9-r2',
                releaseArtifactRef: 'registry.example.com/steadtrack:rc-ji9-r2',
                publishedAt: '2026-12-27T10:00:00Z',
              }),
            ],
            total: 1,
            page: 1,
            size: 20,
          }
        }
        return {
          list: [
            makeSummary({
              id: '12',
              jointIterationKey: 'JI-12',
              status: 'ACTIVE',
              baseRef: 'refs/heads/active',
              currentRevision: 3,
              riskLevel: 'HIGH',
              baseDrifted: true,
              unresolvedConflictCount: 1,
            }),
          ],
          total: 1,
          page: 1,
          size: 50,
        }
      },
    )
    apiMocks.listWorkItems.mockResolvedValue({ list: [], total: 0, page: 1, size: 100 })
    apiMocks.listIterations.mockResolvedValue([])
    apiMocks.listIterationStageSettings.mockResolvedValue({ version: '1', stages: [] })
    apiMocks.createJointIteration.mockResolvedValue(makeDetail())
    apiMocks.registerManualReleaseCandidate.mockResolvedValue(
      makeCandidate({
        id: '103',
        workItemId: '405',
        itemKey: 'STEADTRACK-45',
        producerType: 'HUMAN',
        sourceBranch: 'feat/STEADTRACK-45',
      }),
    )
    apiMocks.fetchJointIteration.mockResolvedValue(
      makeDetail({
        id: '9',
        jointIterationKey: 'JI-9',
        status: 'PUBLISHED',
        releaseSnapshot: makeSnapshot({
          releaseTag: 'release/JI-9-r2',
          releaseArtifactRef: 'registry.example.com/steadtrack:rc-ji9-r2',
          rollbackMode: 'STANDARD_REVERT',
        }),
      }),
    )
    apiMocks.rollbackJointIteration.mockResolvedValue(
      makeDetail({ id: '9', jointIterationKey: 'JI-9', status: 'ROLLED_BACK' }),
    )
  })

  it('顶部串行发布队列条展示当前基线 SHA、PUBLISHING 与基线漂移排队条目', async () => {
    const { wrapper } = await mountView()
    const queueBar = wrapper.get('[data-test="release-queue-bar"]')
    expect(queueBar.get('[data-test="queue-base-sha"]').text()).toContain(SHA_BASE.slice(0, 7))
    expect(queueBar.get('[data-test="queue-publishing-entry"]').text()).toContain('JI-10')
    const queued = queueBar.get('[data-test="queue-queued-entry"]')
    expect(queued.text()).toContain('JI-11')
    expect(queued.get('[data-test="queue-entry-drift"]').text()).toContain('基于新基线 r4 重验')

    // 切换目标分支触发重新查询队列
    const select = queueBar.findComponent({ name: 'ElSelectStub' })
    select.vm.$emit('update:modelValue', 'release/v2')
    await flushPromises()
    expect(apiMocks.fetchPublishQueue).toHaveBeenCalledWith(
      'STEADTRACK',
      { baseRef: 'release/v2' },
      { silentError: true },
    )
  })

  it('远程默认分支置顶，按短名排序去重并追加策略、活跃、历史分支及兜底项', async () => {
    apiMocks.fetchProjectReleasePolicy.mockResolvedValue(makePolicy({ defaultBaseRef: 'refs/heads/stable' }))
    const { wrapper } = await mountView()
    expect(apiMocks.listReleaseBranches).toHaveBeenCalledWith('STEADTRACK', undefined, { silentError: true })
    const select = wrapper.get('[data-test="queue-branch-select"]')
    expect(select.attributes('data-value')).toBe('stable')
    const names = ['trunk', 'alpha', 'release/v2', 'zeta', 'stable', 'active', 'old/v1', 'main']
    const options = select.findAll('.el-option-stub')
    expect(options.map((item) => item.text())).toEqual(names)
    expect(options.map((item) => item.attributes('data-value'))).toEqual(names)
    expect(apiMocks.fetchPublishQueue).toHaveBeenCalledTimes(1)
    expect(apiMocks.fetchPublishQueue).toHaveBeenCalledWith(
      'STEADTRACK', { baseRef: 'stable' }, { silentError: true },
    )

    await wrapper.get('[data-test="candidate-quick-create-btn"]').trigger('click')
    await flushPromises()
    const dialog = wrapper.get('[data-test="create-release-dialog"]')
    const baseRef = dialog.get('[data-test="create-release-base-ref"]')
    expect(baseRef.attributes('data-value')).toBe('stable')
    expect(baseRef.findAll('.el-option-stub').map((item) => item.text())).toEqual(names)
    expect(apiMocks.listReleaseBranches).toHaveBeenCalledTimes(1)
    dialog.getComponent({ name: 'ElSelectStub' }).vm.$emit('update:modelValue', 'refs/heads/release/v2')
    await dialog.get('[data-test="create-release-submit"]').trigger('click')
    await flushPromises()
    expect(apiMocks.createJointIteration).toHaveBeenCalledWith(
      'STEADTRACK', expect.objectContaining({ baseRef: 'release/v2' }), { silentError: true },
    )
  })

  it('分支请求失败时保留手动输入，刷新恢复后不覆盖用户选择', async () => {
    apiMocks.listReleaseBranches.mockRejectedValueOnce(new Error('unavailable'))
    const { wrapper } = await mountView()
    expect(wrapper.get('[data-test="release-branches-error"]').text()).toContain('远程分支获取失败')
    const select = wrapper.get('[data-test="queue-branch-select"]')
    expect(select.attributes('data-creatable')).toBe('true')
    expect(select.text()).toContain('main')
    wrapper.getComponent({ name: 'ElSelectStub' }).vm.$emit('update:modelValue', ' refs/heads/hotfix/one ')
    await flushPromises()
    expect(apiMocks.fetchPublishQueue).toHaveBeenLastCalledWith(
      'STEADTRACK', { baseRef: 'hotfix/one' }, { silentError: true },
    )
    await wrapper.get('[data-test="releases-refresh-btn"]').trigger('click')
    await flushPromises()
    expect(apiMocks.listReleaseBranches).toHaveBeenCalledTimes(2)
    expect(wrapper.find('[data-test="release-branches-error"]').exists()).toBe(false)
    expect(select.attributes('data-value')).toBe('hotfix/one')
    expect(select.text()).toContain('release/v2')
    await wrapper.get('[data-test="queue-refresh-btn"]').trigger('click')
    await flushPromises()
    expect(apiMocks.listReleaseBranches).toHaveBeenCalledTimes(3)
  })

  it('页签 A 候选池支持勾选并发起「创建联合迭代集」与「登记人工分支」', async () => {
    const { wrapper, router } = await mountView()
    const rows = wrapper.findAll('[data-test="candidate-row"]')
    expect(rows).toHaveLength(2)
    expect(rows[0]?.text()).toContain('AI 交付')
    expect(rows[1]?.text()).toContain('人工分支')

    // 勾选两项待集成交付单元（el-checkbox）
    const checkboxes = wrapper.findAll('[data-test="candidate-checkbox"] input')
    await checkboxes[0]?.setValue(true)
    await checkboxes[1]?.setValue(true)
    await nextTick()

    const createBtn = wrapper.get('[data-test="candidates-create-release-btn"]')
    expect(createBtn.text()).toContain('（2）')
    await createBtn.trigger('click')
    await nextTick()

    const dialog = wrapper.get('[data-test="create-release-dialog"]')
    await dialog.get('[data-test="create-release-title"]').setValue('双分支联合发布')
    await dialog.get('[data-test="create-release-submit"]').trigger('click')
    await flushPromises()

    expect(apiMocks.createJointIteration).toHaveBeenCalledWith(
      'STEADTRACK',
      expect.objectContaining({
        title: '双分支联合发布',
        baseRef: 'main',
        workItemIds: ['401', '402'],
        autoPrecheck: true,
      }),
      { silentError: true },
    )
    expect(router.currentRoute.value.name).toBe('project-release-detail')
  })

  it('候选池支持单行快捷「单独发布」并可切换顶部自动刷新开关', async () => {
    const { wrapper } = await mountView()
    const toggle = wrapper.get('[data-test="releases-auto-refresh-toggle"]')
    expect(toggle.text()).toContain('自动刷新：开')
    await toggle.trigger('click')
    await nextTick()
    expect(toggle.text()).toContain('自动刷新：关')

    const quickBtns = wrapper.findAll('[data-test="candidate-quick-create-btn"]')
    expect(quickBtns.length).toBeGreaterThanOrEqual(1)
    await quickBtns[0]?.trigger('click')
    await nextTick()
    const dialog = wrapper.get('[data-test="create-release-dialog"]')
    expect(dialog.text()).toContain('STEADTRACK-43')
  })

  it('支持在候选池打开登记人工分支弹窗并提交', async () => {
    const { wrapper } = await mountView()
    await wrapper.get('[data-test="candidates-manual-register-btn"]').trigger('click')
    await nextTick()

    const dialog = wrapper.get('[data-test="manual-candidate-dialog"]')
    await dialog.get('[data-test="manual-candidate-item-key"]').setValue('STEADTRACK-45')
    await dialog.get('[data-test="manual-candidate-branch"]').setValue('feat/STEADTRACK-45')
    await dialog.get('[data-test="manual-candidate-sha"]').setValue(SHA_SRC_2)
    await dialog.get('[data-test="manual-candidate-submit"]').trigger('click')
    await flushPromises()

    expect(apiMocks.registerManualReleaseCandidate).toHaveBeenCalledWith(
      'STEADTRACK',
      expect.objectContaining({
        itemKey: 'STEADTRACK-45',
        sourceBranch: 'feat/STEADTRACK-45',
        sourceSha: SHA_SRC_2,
      }),
      { silentError: true },
    )
  })

  it('页签 B 展示进行中的联合迭代集卡片与 5 步进度条，点击可跳转详情页', async () => {
    const { wrapper, router } = await mountView('/projects/STEADTRACK/releases?tab=active')
    const card = wrapper.get('[data-test="active-release-card"]')
    expect(card.get('[data-test="active-release-key"]').text()).toBe('JI-12')
    expect(card.get('[data-test="active-release-rev"]').text()).toContain('r3')
    expect(card.get('[data-test="active-release-risk"]').text()).toBe('高风险')
    expect(card.find('[data-test="active-release-drift"]').exists()).toBe(true)
    expect(card.find('[data-test="release-pipeline-stepper"]').exists()).toBe(true)

    await card.get('[data-test="active-release-detail-btn"]').trigger('click')
    await flushPromises()
    expect(router.currentRoute.value.name).toBe('project-release-detail')
    expect(router.currentRoute.value.params.releaseId).toBe('12')
  })

  it('页签 C 发布历史展示标签与制品并支持整体回滚二次确认', async () => {
    const { wrapper } = await mountView('/projects/STEADTRACK/releases?tab=history')
    const row = wrapper.get('[data-test="history-release-row"]')
    expect(row.get('[data-test="history-release-tag"]').text()).toBe('release/JI-9-r2')
    expect(row.get('[data-test="history-artifact-ref"]').text()).toBe('registry.example.com/steadtrack:rc-ji9-r2')

    await row.get('[data-test="history-rollback-btn"]').trigger('click')
    await flushPromises()
    await nextTick()

    expect(apiMocks.fetchJointIteration).toHaveBeenCalledWith(
      'STEADTRACK',
      '9',
      {},
      { silentError: true },
    )
    const dialog = wrapper.get('[data-test="rollback-confirm-dialog"]')
    expect(dialog.text()).toContain('JI-9')
    await dialog.get('[data-test="rollback-reason-input"]').setValue('线上接口 500 告警')
    await dialog.get('[data-test="rollback-submit-btn"]').trigger('click')
    await flushPromises()

    expect(apiMocks.rollbackJointIteration).toHaveBeenCalledWith(
      'STEADTRACK',
      '9',
      expect.objectContaining({
        reason: '线上接口 500 告警',
        artifactOnly: false,
      }),
      { silentError: true },
    )
  })

  it('进行中卡片按启用环境分组，显示环境标签与 GitLab MR/分支外链', async () => {
    const { wrapper } = await mountView('/projects/STEADTRACK/releases?tab=active')
    const group = wrapper.get('[data-test="release-env-group-sit"]')
    expect(group.get('[data-test="release-env-group-title"]').text()).toContain('集成测试 sit')
    const card = group.get('[data-test="active-release-card"]')
    expect(card.get('[data-test="active-release-env"]').text()).toBe('集成测试 sit')
    const mrLink = card.get('[data-test="active-release-mr-link"]')
    expect(mrLink.attributes('href')).toBe(
      'https://gitlab.example.com/team/steadtrack/-/merge_requests/215',
    )
    expect(mrLink.attributes('target')).toBe('_blank')
    expect(mrLink.attributes('rel')).toBe('noopener noreferrer')
    expect(card.get('[data-test="active-release-branch-link"]').attributes('href')).toBe(
      'https://gitlab.example.com/team/steadtrack/-/tree/integration/ji-12/r3',
    )
  })

  it('项目禁用迭代阶段后对应环境分组不渲染，记录不丢失并落入未关联环境分组', async () => {
    apiMocks.listIterationStageSettings.mockResolvedValue({
      version: '1',
      stages: [
        { stageCode: 'INTEGRATION_TEST', label: '集成测试', order: 3, enabled: false },
      ],
    })
    const { wrapper } = await mountView('/projects/STEADTRACK/releases?tab=active')
    expect(wrapper.find('[data-test="release-env-group-sit"]').exists()).toBe(false)
    const group = wrapper.get('[data-test="release-env-group-unassigned"]')
    expect(group.get('[data-test="release-env-group-title"]').text()).toContain('未关联环境')
    const card = group.get('[data-test="active-release-card"]')
    expect(card.get('[data-test="active-release-env"]').text()).toBe('集成测试（已禁用）')
  })

  it('阶段不在四环境映射内（DEV）时归入未关联环境且显示阶段名而非环境', async () => {
    apiMocks.listJointIterations.mockImplementation(
      async (_key: string, query: { status?: unknown }) => {
        const statuses = Array.isArray(query.status) ? query.status : []
        if (statuses.includes('PUBLISHED')) {
          return { list: [], total: 0, page: 1, size: 20 }
        }
        return {
          list: [
            makeSummary({
              iterationId: null,
              iterationName: null,
              iterationStage: 'DEV',
              currentRevisionMrUrl: null,
              currentRevisionIntegrationBranch: null,
            }),
          ],
          total: 1,
          page: 1,
          size: 50,
        }
      },
    )
    const { wrapper } = await mountView('/projects/STEADTRACK/releases?tab=active')
    const group = wrapper.get('[data-test="release-env-group-unassigned"]')
    const card = group.get('[data-test="active-release-card"]')
    expect(card.get('[data-test="active-release-env"]').text()).toBe('阶段：开发')
    expect(card.find('[data-test="active-release-mr-link"]').exists()).toBe(false)
    expect(card.find('[data-test="active-release-branch-link"]').exists()).toBe(false)
  })
})
