// SPDX-License-Identifier: MIT
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { defineComponent, h, nextTick } from 'vue'
import { QueryClient, VueQueryPlugin } from '@tanstack/vue-query'
import { ApiError } from '@/api/types'
import type { AiProjectWorkspace } from '@/api/ai'
import { makeProjectWorkspace } from './aiTestFixtures'

const mocks = vi.hoisted(() => ({
  fetchProjectWorkspace: vi.fn(),
  updateProjectWorkspace: vi.fn(),
  fetchProjectRole: vi.fn(),
  success: vi.fn(),
}))

const contextState = vi.hoisted(() => ({ projectKey: 'PAY', status: 'ACTIVE' }))

vi.mock('@/features/project/useProjectContext', async () => {
  const { computed } = await import('vue')
  return {
    useProjectContext: () => ({
      projectKey: computed(() => contextState.projectKey),
      project: computed(() => ({ status: contextState.status })),
      isFetching: computed(() => false),
    }),
  }
})

vi.mock('@/api/projects', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@/api/projects')>()
  return { ...actual, fetchProjectRole: mocks.fetchProjectRole }
})

vi.mock('@/api/ai', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@/api/ai')>()
  return {
    ...actual,
    fetchProjectWorkspace: mocks.fetchProjectWorkspace,
    updateProjectWorkspace: mocks.updateProjectWorkspace,
  }
})

vi.mock('element-plus', async () => {
  const actual = await vi.importActual<typeof import('element-plus')>('element-plus')
  return {
    ...actual,
    ElMessage: { success: mocks.success, error: vi.fn(), warning: vi.fn() },
  }
})

import ProjectWorkspacePanel from './ProjectWorkspacePanel.vue'

const InputStub = defineComponent({
  name: 'ElInput',
  props: {
    modelValue: { type: [String, Number], default: '' },
    disabled: { type: Boolean, default: false },
    placeholder: { type: String, default: '' },
    maxlength: { type: [Number, String], default: undefined },
  },
  emits: ['update:modelValue'],
  setup(props, { emit }) {
    return () =>
      h('input', {
        value: props.modelValue,
        disabled: props.disabled,
        placeholder: props.placeholder,
        maxlength: props.maxlength,
        onInput: (event: Event) =>
          emit('update:modelValue', (event.target as HTMLInputElement).value),
      })
  },
})

const stubs = {
  'el-button': {
    props: ['disabled', 'loading', 'type', 'size', 'plain'],
    emits: ['click'],
    template: '<button :disabled="disabled" @click="$emit(\'click\')"><slot /></button>',
  },
  'el-alert': {
    props: ['title', 'type', 'description'],
    template: '<div class="el-alert">{{ title }} {{ description }}</div>',
  },
  'el-skeleton': { template: '<div class="el-skeleton" />' },
  'el-input': InputStub,
  'el-tag': {
    props: {
      type: { type: String, default: '' },
      size: { type: String, default: '' },
    },
    template: '<span class="el-tag"><slot /></span>',
  },
  'el-empty': {
    props: ['description'],
    template: '<div class="el-empty">{{ description }}</div>',
  },
}

async function settle(): Promise<void> {
  await flushPromises()
  await nextTick()
  await flushPromises()
}

interface MountOptions {
  role?: string
  status?: string
  workspace?: AiProjectWorkspace | null
}

async function mountPanel(options: MountOptions = {}) {
  contextState.projectKey = 'PAY'
  contextState.status = options.status ?? 'ACTIVE'
  mocks.fetchProjectRole.mockResolvedValue({ role: options.role ?? 'OWNER' })
  if (options.workspace === null) {
    mocks.fetchProjectWorkspace.mockResolvedValue(null)
  } else {
    mocks.fetchProjectWorkspace.mockResolvedValue(options.workspace ?? makeProjectWorkspace())
  }

  const queryClient = new QueryClient({
    defaultOptions: {
      queries: { retry: false, gcTime: Infinity },
      mutations: { retry: false },
    },
  })
  const wrapper = mount(ProjectWorkspacePanel, {
    global: {
      plugins: [[VueQueryPlugin, { queryClient }]],
      stubs,
    },
  })
  await settle()
  return { wrapper }
}

type Wrapper = Awaited<ReturnType<typeof mountPanel>>['wrapper']

function input(wrapper: Wrapper, testId: string) {
  return wrapper.find(`[data-test="${testId}"]`)
}

describe('ProjectWorkspacePanel 项目工作空间配置', () => {
  beforeEach(() => {
    mocks.fetchProjectWorkspace.mockReset()
    mocks.updateProjectWorkspace.mockReset()
    mocks.fetchProjectRole.mockReset()
    mocks.success.mockReset()
    contextState.projectKey = 'PAY'
    contextState.status = 'ACTIVE'
  })

  it('加载后展示 6 个字段与仓库关联、映射完整性状态', async () => {
    const { wrapper } = await mountPanel()

    expect(wrapper.find('[data-test="project-workspace-body"]').exists()).toBe(true)
    expect(input(wrapper, 'project-workspace-name').element).toHaveProperty(
      'value',
      '支付网关主工作空间',
    )
    expect(input(wrapper, 'project-workspace-path').element).toHaveProperty(
      'value',
      '/opt/steadtrack/workspace/pay',
    )
    expect(input(wrapper, 'project-workspace-repository-url').element).toHaveProperty(
      'value',
      'https://git.example.com/team/repo.git',
    )
    expect(input(wrapper, 'project-workspace-gitlab-project-id').element).toHaveProperty(
      'value',
      '12345',
    )
    expect(input(wrapper, 'project-workspace-default-branch').element).toHaveProperty(
      'value',
      'main',
    )
    expect(input(wrapper, 'project-workspace-preview-template').element).toHaveProperty(
      'value',
      'https://preview.example.com/{itemKey}',
    )

    const repoStatus = wrapper.find('[data-test="project-workspace-repository-status"]')
    expect(repoStatus.attributes('data-linked')).toBe('true')
    expect(repoStatus.text()).toContain('仓库已关联')
    const mappingStatus = wrapper.find('[data-test="project-workspace-mapping-status"]')
    expect(mappingStatus.attributes('data-complete')).toBe('true')
    expect(mappingStatus.text()).toContain('仓库映射已完整')
    expect(wrapper.find('[data-test="project-workspace-preview-status"]').text()).toContain(
      '预览模板已配置',
    )
    expect(wrapper.find('[data-test="project-workspace-mapping-hint"]').exists()).toBe(false)
    expect(wrapper.text()).toContain('覆盖')
    expect(wrapper.text()).toContain('同时填写或同时留空')
    expect(wrapper.find('[data-test="project-workspace-updated"]').text()).toContain('张三')
  })

  it('仓库未关联且映射不完整时展示状态与提示', async () => {
    const { wrapper } = await mountPanel({
      workspace: makeProjectWorkspace({
        repositoryUrl: '',
        gitlabProjectId: '',
        hasRepositoryLink: false,
        hasPreviewTemplate: false,
        repositoryMappingComplete: false,
      }),
    })

    const repoStatus = wrapper.find('[data-test="project-workspace-repository-status"]')
    expect(repoStatus.attributes('data-linked')).toBe('false')
    expect(repoStatus.text()).toContain('仓库未关联')
    const mappingStatus = wrapper.find('[data-test="project-workspace-mapping-status"]')
    expect(mappingStatus.attributes('data-complete')).toBe('false')
    expect(mappingStatus.text()).toContain('仓库映射未完整')
    expect(wrapper.find('[data-test="project-workspace-preview-status"]').text()).toContain(
      '预览模板未配置',
    )
    expect(wrapper.find('[data-test="project-workspace-mapping-hint"]').exists()).toBe(true)
  })

  it('加载失败展示错误并可重试', async () => {
    mocks.fetchProjectRole.mockResolvedValue({ role: 'OWNER' })
    mocks.fetchProjectWorkspace
      .mockRejectedValueOnce(new Error('工作空间加载失败'))
      .mockResolvedValueOnce(makeProjectWorkspace())

    const queryClient = new QueryClient({
      defaultOptions: {
        queries: { retry: false, gcTime: Infinity },
        mutations: { retry: false },
      },
    })
    const wrapper = mount(ProjectWorkspacePanel, {
      global: { plugins: [[VueQueryPlugin, { queryClient }]], stubs },
    })
    await settle()

    expect(wrapper.find('[data-test="project-workspace-load-error"]').text()).toContain(
      '工作空间加载失败',
    )
    await wrapper.find('[data-test="project-workspace-retry"]').trigger('click')
    await settle()
    expect(wrapper.find('[data-test="project-workspace-body"]').exists()).toBe(true)
    expect(mocks.fetchProjectWorkspace).toHaveBeenCalledTimes(2)
  })

  it('功能开关关闭（7001）时展示占位说明', async () => {
    mocks.fetchProjectRole.mockResolvedValue({ role: 'OWNER' })
    mocks.fetchProjectWorkspace.mockRejectedValue(
      new ApiError({ code: 7001, message: 'AI 自动化功能未启用' }),
    )

    const queryClient = new QueryClient({
      defaultOptions: {
        queries: { retry: false, gcTime: Infinity },
        mutations: { retry: false },
      },
    })
    const wrapper = mount(ProjectWorkspacePanel, {
      global: { plugins: [[VueQueryPlugin, { queryClient }]], stubs },
    })
    await settle()

    expect(wrapper.find('[data-test="project-workspace-feature-disabled"]').exists()).toBe(true)
    expect(wrapper.text()).toContain('AI 自动化功能未启用')
    expect(wrapper.find('[data-test="project-workspace-load-error"]').exists()).toBe(false)
  })

  it('保存时携带当前版本与 6 个业务字段，成功后提示并刷新数据', async () => {
    const saved = makeProjectWorkspace({
      name: '支付网关新工作空间',
      workspacePath: '/srv/workspace/pay-v2',
      defaultBranch: 'develop',
      version: '3',
      updatedByName: '李四',
      updatedAt: '2026-12-19T03:00:00Z',
    })
    mocks.updateProjectWorkspace.mockResolvedValue(saved)
    const { wrapper } = await mountPanel()

    await input(wrapper, 'project-workspace-name').setValue('  支付网关新工作空间  ')
    await input(wrapper, 'project-workspace-path').setValue('/srv/workspace/pay-v2')
    await input(wrapper, 'project-workspace-default-branch').setValue('develop')
    await wrapper.find('[data-test="project-workspace-save"]').trigger('click')
    await settle()

    expect(mocks.updateProjectWorkspace).toHaveBeenCalledWith('PAY', '2', {
      name: '支付网关新工作空间',
      workspacePath: '/srv/workspace/pay-v2',
      repositoryUrl: 'https://git.example.com/team/repo.git',
      gitlabProjectId: '12345',
      defaultBranch: 'develop',
      previewUrlTemplate: 'https://preview.example.com/{itemKey}',
    })
    expect(mocks.success).toHaveBeenCalledWith('项目工作空间配置已保存')
    expect(wrapper.find('[data-test="project-workspace-updated"]').text()).toContain('李四')
    expect(wrapper.find('[data-test="project-workspace-body"]').text()).toContain('版本：3')
    expect(input(wrapper, 'project-workspace-name').element).toHaveProperty(
      'value',
      '支付网关新工作空间',
    )
  })

  it('表单校验失败时不发起请求并展示错误', async () => {
    const { wrapper } = await mountPanel()

    await input(wrapper, 'project-workspace-name').setValue('')
    await wrapper.find('[data-test="project-workspace-save"]').trigger('click')
    await settle()

    expect(mocks.updateProjectWorkspace).not.toHaveBeenCalled()
    expect(wrapper.find('[data-test="project-workspace-save-error"]').text()).toContain(
      '请输入工作空间名称',
    )

    await input(wrapper, 'project-workspace-name').setValue('新名称')
    await input(wrapper, 'project-workspace-gitlab-project-id').setValue('')
    await wrapper.find('[data-test="project-workspace-save"]').trigger('click')
    await settle()

    expect(mocks.updateProjectWorkspace).not.toHaveBeenCalled()
    expect(wrapper.find('[data-test="project-workspace-save-error"]').text()).toContain(
      '同时填写或同时留空',
    )
  })

  it('7010 冲突时保留表单，并可刷新获取最新版本', async () => {
    const updated = makeProjectWorkspace({ version: '4', name: '服务端最新名称' })
    mocks.fetchProjectWorkspace
      .mockResolvedValueOnce(makeProjectWorkspace({ version: '2' }))
      .mockResolvedValueOnce(updated)
    mocks.updateProjectWorkspace.mockRejectedValue(
      new ApiError({
        code: 7010,
        message: '配置版本冲突',
        details: { currentVersion: 4, expectedVersion: 2 },
      }),
    )
    const queryClient = new QueryClient({
      defaultOptions: {
        queries: { retry: false, gcTime: Infinity },
        mutations: { retry: false },
      },
    })
    mocks.fetchProjectRole.mockResolvedValue({ role: 'OWNER' })
    const wrapper = mount(ProjectWorkspacePanel, {
      global: { plugins: [[VueQueryPlugin, { queryClient }]], stubs },
    })
    await settle()

    await input(wrapper, 'project-workspace-name').setValue('本地编辑名称')
    await wrapper.find('[data-test="project-workspace-save"]').trigger('click')
    await settle()

    const conflict = wrapper.find('[data-test="project-workspace-conflict"]')
    expect(conflict.exists()).toBe(true)
    expect(conflict.text()).toContain('当前版本 4')
    expect(conflict.text()).toContain('版本 2')
    expect(input(wrapper, 'project-workspace-name').element).toHaveProperty(
      'value',
      '本地编辑名称',
    )

    await wrapper.find('[data-test="project-workspace-refresh"]').trigger('click')
    await settle()

    expect(wrapper.find('[data-test="project-workspace-conflict"]').exists()).toBe(false)
    expect(input(wrapper, 'project-workspace-name').element).toHaveProperty(
      'value',
      '服务端最新名称',
    )
    expect(wrapper.find('[data-test="project-workspace-body"]').text()).toContain('版本：4')
  })

  it('保存返回 7001 时切换为功能未启用占位', async () => {
    mocks.updateProjectWorkspace.mockRejectedValue(
      new ApiError({ code: 7001, message: 'AI 自动化功能未启用' }),
    )
    const { wrapper } = await mountPanel()

    await wrapper.find('[data-test="project-workspace-save"]').trigger('click')
    await settle()

    expect(wrapper.find('[data-test="project-workspace-feature-disabled"]').exists()).toBe(true)
  })

  it('归档项目只读：展示归档提示、输入禁用且不可保存', async () => {
    const { wrapper } = await mountPanel({ status: 'ARCHIVED' })

    expect(wrapper.find('[data-test="project-workspace-archived"]').exists()).toBe(true)
    expect(input(wrapper, 'project-workspace-name').attributes('disabled')).toBeDefined()
    expect(wrapper.find('[data-test="project-workspace-save"]').attributes('disabled')).toBeDefined()
    await wrapper.find('[data-test="project-workspace-save"]').trigger('click')
    await settle()
    expect(mocks.updateProjectWorkspace).not.toHaveBeenCalled()
  })

  it('无 MANAGE_PROJECT 角色只读：展示只读提示且不可保存', async () => {
    const { wrapper } = await mountPanel({ role: 'MEMBER' })

    expect(wrapper.find('[data-test="project-workspace-readonly"]').exists()).toBe(true)
    expect(wrapper.text()).toContain('当前角色只读')
    expect(input(wrapper, 'project-workspace-name').attributes('disabled')).toBeDefined()
    expect(wrapper.find('[data-test="project-workspace-save"]').attributes('disabled')).toBeDefined()
    expect(wrapper.find('[data-test="project-workspace-reset"]').attributes('disabled')).toBeDefined()
    await wrapper.find('[data-test="project-workspace-save"]').trigger('click')
    await settle()
    expect(mocks.updateProjectWorkspace).not.toHaveBeenCalled()
  })

  it('无工作空间数据时展示空状态', async () => {
    const { wrapper } = await mountPanel({ workspace: null })

    expect(wrapper.find('[data-test="project-workspace-empty"]').exists()).toBe(true)
    expect(wrapper.text()).toContain('暂无项目工作空间配置')
  })
})
