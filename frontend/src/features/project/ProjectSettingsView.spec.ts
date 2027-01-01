// SPDX-License-Identifier: MIT
import { beforeEach, describe, expect, it, vi } from 'vitest'
/* eslint-disable vue/one-component-per-file -- 测试用的 Element Plus / 面板最小 stub */
import { flushPromises, mount } from '@vue/test-utils'
import { defineComponent, h, nextTick } from 'vue'
import { createMemoryHistory, createRouter, type Router } from 'vue-router'
import { QueryClient, VueQueryPlugin } from '@tanstack/vue-query'
import type { ProjectRole } from '@/api/types'

const mocks = vi.hoisted(() => ({
  fetchProjectRole: vi.fn(),
}))

vi.mock('@/api/projects', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@/api/projects')>()
  return { ...actual, fetchProjectRole: mocks.fetchProjectRole }
})

vi.mock('@/features/project/useProjectContext', async () => {
  const { computed: vueComputed } = await import('vue')
  return {
    useProjectContext: () => ({
      projectKey: vueComputed(() => 'PAY'),
      project: vueComputed(() => ({
        id: '1',
        key: 'PAY',
        name: '支付网关',
        description: '支付网关重构',
        ownerId: 'u1',
        ownerName: '张三',
        status: 'ACTIVE',
        createdAt: '',
        updatedAt: '',
      })),
      isFetching: vueComputed(() => false),
    }),
  }
})

import ProjectSettingsView from './ProjectSettingsView.vue'

const ElTabsStub = defineComponent({
  name: 'ElTabsStub',
  props: { modelValue: { type: String, default: '' } },
  emits: ['update:modelValue'],
  setup(props, { slots }) {
    return () =>
      h(
        'div',
        { class: 'el-tabs-stub', 'data-active': props.modelValue },
        slots.default?.(),
      )
  },
})

const ElTabPaneStub = defineComponent({
  name: 'ElTabPaneStub',
  props: {
    label: { type: String, default: '' },
    name: { type: String, default: '' },
  },
  setup(props, { slots }) {
    return () =>
      h(
        'section',
        { class: 'el-tab-pane-stub', 'data-tab': props.name, 'data-label': props.label },
        slots.default?.(),
      )
  },
})

const ElAlertStub = defineComponent({
  name: 'ElAlertStub',
  props: { title: { type: String, default: '' } },
  setup(props) {
    return () => h('div', { class: 'el-alert-stub' }, props.title)
  },
})

function panelStub(name: string, testId: string) {
  return defineComponent({
    name,
    setup: () => () => h('div', { 'data-test': testId }),
  })
}

const stubs = {
  'el-tabs': ElTabsStub,
  'el-tab-pane': ElTabPaneStub,
  'el-alert': ElAlertStub,
  'el-skeleton': defineComponent({
    name: 'ElSkeletonStub',
    setup: () => () => h('div', { class: 'el-skeleton-stub' }),
  }),
  ProjectBasicPanel: panelStub('ProjectBasicPanel', 'basic-panel'),
  ProjectMemberPanel: panelStub('ProjectMemberPanel', 'member-panel'),
  ProjectStatePanel: panelStub('ProjectStatePanel', 'state-panel'),
  IterationPanel: panelStub('IterationPanel', 'iteration-panel'),
  IterationStageSettingsPanel: defineComponent({
    name: 'IterationStageSettingsPanel',
    props: {
      canManage: { type: Boolean, default: false },
    },
    setup(props) {
      return () =>
        h('div', {
          'data-test': 'iteration-stage-panel',
          'data-can-manage': String(props.canManage),
        })
    },
  }),
  ProjectRoleMatrix: panelStub('ProjectRoleMatrix', 'role-matrix'),
  ProjectAiConfigPanel: panelStub('ProjectAiConfigPanel', 'ai-config-panel'),
  ProjectWorkspacePanel: panelStub('ProjectWorkspacePanel', 'workspace-panel'),
  ProjectReleasePolicyPanel: defineComponent({
    name: 'ProjectReleasePolicyPanel',
    props: {
      projectKey: { type: String, default: '' },
      canManage: { type: Boolean, default: false },
    },
    setup(props) {
      return () =>
        h('div', {
          'data-test': 'release-policy-panel',
          'data-project-key': props.projectKey,
          'data-can-manage': String(props.canManage),
        })
    },
  }),
}

function createTestRouter(): Router {
  const EmptyView = defineComponent({ setup: () => () => h('div') })
  return createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/projects/:projectKey/settings', name: 'project-settings', component: EmptyView },
      { path: '/projects', name: 'project-list', component: EmptyView },
    ],
  })
}

async function settle(): Promise<void> {
  await flushPromises()
  await nextTick()
  await flushPromises()
}

interface MountOptions {
  tab?: string
  role?: ProjectRole
}

async function mountView(options: MountOptions = {}) {
  mocks.fetchProjectRole.mockResolvedValue({ role: options.role ?? 'OWNER' })

  const router = createTestRouter()
  const path =
    options.tab === undefined
      ? '/projects/PAY/settings'
      : `/projects/PAY/settings?tab=${encodeURIComponent(options.tab)}`
  await router.push(path)
  await router.isReady()
  const replaceSpy = vi.spyOn(router, 'replace')

  const queryClient = new QueryClient({
    defaultOptions: {
      queries: { retry: false, gcTime: Infinity },
      mutations: { retry: false },
    },
  })
  const wrapper = mount(ProjectSettingsView, {
    global: {
      plugins: [router, [VueQueryPlugin, { queryClient }]],
      stubs,
    },
  })
  await settle()
  return { wrapper, router, replaceSpy }
}

type Wrapper = Awaited<ReturnType<typeof mountView>>['wrapper']

function tabsVm(wrapper: Wrapper) {
  const tabs = wrapper.findComponent(ElTabsStub)
  expect(tabs.exists()).toBe(true)
  return tabs
}

function paneNames(wrapper: Wrapper): string[] {
  return wrapper.findAllComponents(ElTabPaneStub).map((pane) => String(pane.props('name')))
}

describe('ProjectSettingsView 页签与权限', () => {
  beforeEach(() => {
    mocks.fetchProjectRole.mockReset()
  })

  it('无 tab 时落在基本信息，且不写入 URL', async () => {
    const { wrapper, router, replaceSpy } = await mountView({ role: 'OWNER' })

    expect(tabsVm(wrapper).props('modelValue')).toBe('basic')
    expect(router.currentRoute.value.query.tab).toBeUndefined()
    expect(replaceSpy).not.toHaveBeenCalled()
    expect(wrapper.find('[data-test="basic-panel"]').exists()).toBe(true)
  })

  it('合法 tab=roles 直接打开角色权限页签并保留 URL', async () => {
    const { wrapper, router } = await mountView({ role: 'MEMBER', tab: 'roles' })

    expect(tabsVm(wrapper).props('modelValue')).toBe('roles')
    expect(router.currentRoute.value.query.tab).toBe('roles')
    expect(wrapper.find('[data-test="role-matrix"]').exists()).toBe(true)
  })

  it('非法 tab 回退基本信息并清理 URL', async () => {
    const { wrapper, router } = await mountView({ role: 'OWNER', tab: 'nope' })

    expect(tabsVm(wrapper).props('modelValue')).toBe('basic')
    expect(router.currentRoute.value.query.tab).toBeUndefined()
    expect(wrapper.find('[data-test="basic-panel"]').exists()).toBe(true)
  })

  it('MEMBER 打开 members 页签：无权限，回退基本信息并清理 URL', async () => {
    const { wrapper, router } = await mountView({ role: 'MEMBER', tab: 'members' })

    expect(tabsVm(wrapper).props('modelValue')).toBe('basic')
    expect(router.currentRoute.value.query.tab).toBeUndefined()
    expect(paneNames(wrapper)).not.toContain('members')
    expect(wrapper.text()).toContain('当前角色只读')
  })

  it('MEMBER 页签可见性：隐藏成员 / 状态 / AI / 项目工作空间，保留迭代、迭代阶段（只读）、发布策略（只读）与角色权限，基本信息只读', async () => {
    const { wrapper } = await mountView({ role: 'MEMBER' })

    expect(paneNames(wrapper)).toEqual([
      'basic',
      'iterations',
      'iteration-stages',
      'release',
      'roles',
    ])
    expect(wrapper.find('[data-test="basic-panel"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="member-panel"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="state-panel"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="ai-config-panel"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="workspace-panel"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="iteration-panel"]').exists()).toBe(true)
    expect(wrapper.get('[data-test="iteration-stage-panel"]').attributes('data-can-manage')).toBe(
      'false',
    )
    expect(wrapper.get('[data-test="release-policy-panel"]').attributes('data-can-manage')).toBe(
      'false',
    )
    expect(wrapper.find('[data-test="role-matrix"]').exists()).toBe(true)
    expect(wrapper.text()).toContain('当前角色只读')
  })

  it('OWNER 九个页签全部可见且含迭代阶段、发布策略、AI 自动化与项目工作空间页签', async () => {
    const { wrapper } = await mountView({ role: 'OWNER', tab: 'ai' })

    expect(paneNames(wrapper)).toEqual([
      'basic',
      'members',
      'states',
      'iterations',
      'iteration-stages',
      'release',
      'roles',
      'ai',
      'workspace',
    ])
    expect(wrapper.find('[data-test="ai-config-panel"]').exists()).toBe(true)
  })

  it('OWNER 打开 tab=release 显示发布策略面板并传入 projectKey 与 canManage', async () => {
    const { wrapper, router } = await mountView({ role: 'OWNER', tab: 'release' })

    expect(router.currentRoute.value.query.tab).toBe('release')
    expect(tabsVm(wrapper).props('modelValue')).toBe('release')
    const panel = wrapper.get('[data-test="release-policy-panel"]')
    expect(panel.attributes('data-project-key')).toBe('PAY')
    expect(panel.attributes('data-can-manage')).toBe('true')
  })

  it('OWNER 打开 tab=workspace 显示项目工作空间面板', async () => {
    const { wrapper, router } = await mountView({ role: 'OWNER', tab: 'workspace' })

    expect(router.currentRoute.value.query.tab).toBe('workspace')
    expect(tabsVm(wrapper).props('modelValue')).toBe('workspace')
    expect(wrapper.find('[data-test="workspace-panel"]').exists()).toBe(true)
  })

  it('MEMBER 打开 tab=release：只读展示发布策略面板（canManage=false）并保留 URL', async () => {
    const { wrapper, router } = await mountView({ role: 'MEMBER', tab: 'release' })

    expect(tabsVm(wrapper).props('modelValue')).toBe('release')
    expect(router.currentRoute.value.query.tab).toBe('release')
    const panel = wrapper.get('[data-test="release-policy-panel"]')
    expect(panel.attributes('data-project-key')).toBe('PAY')
    expect(panel.attributes('data-can-manage')).toBe('false')
  })

  it('MEMBER 打开 tab=ai：无权限，回退基本信息并清理 URL', async () => {
    const { wrapper, router } = await mountView({ role: 'MEMBER', tab: 'ai' })

    expect(tabsVm(wrapper).props('modelValue')).toBe('basic')
    expect(router.currentRoute.value.query.tab).toBeUndefined()
    expect(wrapper.find('[data-test="ai-config-panel"]').exists()).toBe(false)
  })

  it('MEMBER 打开 tab=workspace：无权限，回退基本信息并清理 URL', async () => {
    const { wrapper, router } = await mountView({ role: 'MEMBER', tab: 'workspace' })

    expect(tabsVm(wrapper).props('modelValue')).toBe('basic')
    expect(router.currentRoute.value.query.tab).toBeUndefined()
    expect(wrapper.find('[data-test="workspace-panel"]').exists()).toBe(false)
  })

  it('MEMBER 打开 tab=iterations 保留页签，由迭代面板自行只读', async () => {
    const { wrapper, router } = await mountView({ role: 'MEMBER', tab: 'iterations' })

    expect(router.currentRoute.value.query.tab).toBe('iterations')
    expect(tabsVm(wrapper).props('modelValue')).toBe('iterations')
    expect(wrapper.find('[data-test="iteration-panel"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="basic-panel"]').exists()).toBe(false)
  })

  it('OWNER 打开 tab=iteration-stages 显示迭代阶段面板并传入 canManage', async () => {
    const { wrapper, router } = await mountView({ role: 'OWNER', tab: 'iteration-stages' })

    expect(router.currentRoute.value.query.tab).toBe('iteration-stages')
    expect(tabsVm(wrapper).props('modelValue')).toBe('iteration-stages')
    expect(wrapper.get('[data-test="iteration-stage-panel"]').attributes('data-can-manage')).toBe(
      'true',
    )
  })

  it('OWNER 九个页签全部可见且基本信息为可编辑面板', async () => {
    const { wrapper } = await mountView({ role: 'OWNER' })

    expect(paneNames(wrapper)).toEqual([
      'basic',
      'members',
      'states',
      'iterations',
      'iteration-stages',
      'release',
      'roles',
      'ai',
      'workspace',
    ])
    expect(wrapper.find('[data-test="basic-panel"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="member-panel"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="state-panel"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="iteration-panel"]').exists()).toBe(true)
    expect(wrapper.get('[data-test="iteration-stage-panel"]').attributes('data-can-manage')).toBe(
      'true',
    )
    expect(wrapper.find('[data-test="release-policy-panel"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="role-matrix"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="ai-config-panel"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="workspace-panel"]').exists()).toBe(true)
    expect(wrapper.text()).not.toContain('当前角色只读')
  })

  it('切换页签写入 tab，切回基本信息时从 URL 移除', async () => {
    const { wrapper, router, replaceSpy } = await mountView({ role: 'OWNER' })

    tabsVm(wrapper).vm.$emit('update:modelValue', 'roles')
    await settle()
    expect(router.currentRoute.value.query.tab).toBe('roles')
    expect(tabsVm(wrapper).props('modelValue')).toBe('roles')

    tabsVm(wrapper).vm.$emit('update:modelValue', 'basic')
    await settle()
    expect(router.currentRoute.value.query.tab).toBeUndefined()
    expect(tabsVm(wrapper).props('modelValue')).toBe('basic')
    expect(replaceSpy).toHaveBeenCalledTimes(2)
  })

  it('MEMBER 主动切到 members 会降级为基本信息', async () => {
    const { wrapper, router } = await mountView({ role: 'MEMBER' })

    tabsVm(wrapper).vm.$emit('update:modelValue', 'members')
    await settle()

    expect(router.currentRoute.value.query.tab).toBeUndefined()
    expect(tabsVm(wrapper).props('modelValue')).toBe('basic')
  })
})
