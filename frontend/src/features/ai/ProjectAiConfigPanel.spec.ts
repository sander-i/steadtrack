// SPDX-License-Identifier: MIT
import { beforeEach, describe, expect, it, vi } from 'vitest'
/* eslint-disable vue/one-component-per-file -- 测试用的 Element Plus 最小 stub */
import { flushPromises, mount } from '@vue/test-utils'
import { defineComponent, h, inject, nextTick, provide } from 'vue'
import { QueryClient, VueQueryPlugin } from '@tanstack/vue-query'
import { ApiError } from '@/api/types'
import type { AiProjectConfig } from '@/api/ai'
import { makeCustomConfig, makeGlobalConfig, makeProjectConfig } from './aiTestFixtures'

const mocks = vi.hoisted(() => ({
  fetchProjectAiConfig: vi.fn(),
  updateProjectAiConfig: vi.fn(),
  fetchGlobalAiConfig: vi.fn(),
  success: vi.fn(),
}))

const contextState = vi.hoisted(() => ({ projectKey: 'PAY', status: 'ACTIVE' }))

vi.mock('@/features/project/useProjectContext', async () => {
  const { computed, ref } = await import('vue')
  return {
    useProjectContext: () => ({
      projectKey: computed(() => contextState.projectKey),
      project: computed(() => ({ status: contextState.status })),
      isFetching: ref(false),
    }),
  }
})

vi.mock('@/api/ai', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@/api/ai')>()
  return {
    ...actual,
    fetchProjectAiConfig: mocks.fetchProjectAiConfig,
    updateProjectAiConfig: mocks.updateProjectAiConfig,
    fetchGlobalAiConfig: mocks.fetchGlobalAiConfig,
  }
})

vi.mock('element-plus', async () => {
  const actual = await vi.importActual<typeof import('element-plus')>('element-plus')
  return {
    ...actual,
    ElMessage: { success: mocks.success, error: vi.fn(), warning: vi.fn() },
  }
})

import ProjectAiConfigPanel from './ProjectAiConfigPanel.vue'

interface CheckboxGroupApi {
  isChecked: (value: unknown) => boolean
  toggle: (value: unknown) => void
  isDisabled: () => boolean
}

const CHECKBOX_GROUP: symbol = Symbol('checkbox-group')

const CheckboxGroupStub = defineComponent({
  name: 'ElCheckboxGroup',
  props: {
    modelValue: { type: Array, default: () => [] },
    disabled: { type: Boolean, default: false },
  },
  emits: ['update:modelValue'],
  setup(props, { slots, emit }) {
    provide(CHECKBOX_GROUP, {
      isChecked: (value: unknown) => (props.modelValue as unknown[]).includes(value),
      toggle: (value: unknown) => {
        const next = [...(props.modelValue as unknown[])]
        const index = next.indexOf(value)
        if (index >= 0) {
          next.splice(index, 1)
        } else {
          next.push(value)
        }
        emit('update:modelValue', next)
      },
      isDisabled: () => props.disabled,
    } satisfies CheckboxGroupApi)
    return () => h('div', { class: 'el-checkbox-group' }, slots.default?.())
  },
})

const CheckboxStub = defineComponent({
  name: 'ElCheckbox',
  props: {
    value: { type: [String, Number, Boolean], default: undefined },
    disabled: { type: Boolean, default: false },
  },
  setup(props, { slots }) {
    const group = inject<CheckboxGroupApi | null>(CHECKBOX_GROUP, null)
    return () =>
      h('label', { class: 'el-checkbox' }, [
        h('input', {
          type: 'checkbox',
          checked: group ? group.isChecked(props.value) : false,
          disabled: props.disabled || (group?.isDisabled() ?? false),
          onChange: () => group?.toggle(props.value),
        }),
        h('span', slots.default?.()),
      ])
  },
})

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

const InputNumberStub = defineComponent({
  name: 'ElInputNumber',
  props: {
    modelValue: { type: Number, default: 0 },
    disabled: { type: Boolean, default: false },
    min: { type: [Number, String], default: undefined },
    max: { type: [Number, String], default: undefined },
    step: { type: [Number, String], default: undefined },
  },
  emits: ['update:modelValue'],
  setup(props, { emit }) {
    return () =>
      h('input', {
        type: 'number',
        value: props.modelValue,
        disabled: props.disabled,
        min: props.min,
        max: props.max,
        step: props.step,
        onInput: (event: Event) =>
          emit('update:modelValue', Number((event.target as HTMLInputElement).value)),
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
  'el-button': {
    props: ['disabled', 'loading', 'type', 'size', 'plain'],
    emits: ['click'],
    template: '<button :disabled="disabled" @click="$emit(\'click\')"><slot /></button>',
  },
  'el-select': SelectStub,
  'el-option': OptionStub,
  'el-alert': {
    props: ['title', 'type', 'description'],
    template: '<div class="el-alert">{{ title }} {{ description }}</div>',
  },
  'el-skeleton': { template: '<div class="el-skeleton" />' },
  'el-switch': {
    props: ['modelValue', 'disabled'],
    emits: ['update:modelValue'],
    template:
      '<button type="button" :disabled="disabled" :data-checked="String(modelValue)" @click="$emit(\'update:modelValue\', !modelValue)"><slot /></button>',
  },
  'el-checkbox-group': CheckboxGroupStub,
  'el-checkbox': CheckboxStub,
  'el-input': InputStub,
  'el-input-number': InputNumberStub,
  'el-tag': {
    props: {
      closable: { type: Boolean, default: false },
      type: { type: String, default: '' },
      size: { type: String, default: '' },
    },
    emits: ['close'],
    template:
      '<span class="el-tag" @click="closable && $emit(\'close\')"><slot /></span>',
  },
}

function mountPanel() {
  const queryClient = new QueryClient({
    defaultOptions: {
      queries: { retry: false, gcTime: Infinity },
      mutations: { retry: false },
    },
  })
  return mount(ProjectAiConfigPanel, {
    global: {
      plugins: [[VueQueryPlugin, { queryClient }]],
      stubs,
    },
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

describe('ProjectAiConfigPanel', () => {
  beforeEach(() => {
    contextState.projectKey = 'PAY'
    contextState.status = 'ACTIVE'
    mocks.fetchProjectAiConfig.mockReset()
    mocks.updateProjectAiConfig.mockReset()
    mocks.fetchGlobalAiConfig.mockReset()
    mocks.success.mockReset()
    mocks.fetchProjectAiConfig.mockResolvedValue(makeProjectConfig())
    mocks.updateProjectAiConfig.mockResolvedValue(makeProjectConfig({ version: '5' }))
    mocks.fetchGlobalAiConfig.mockResolvedValue(makeGlobalConfig({ editable: false }))
  })

  it('加载中展示骨架与禁用保存；加载后回填配置、执行器与最近变更', async () => {
    const pending = deferred<AiProjectConfig>()
    mocks.fetchProjectAiConfig.mockReturnValueOnce(pending.promise)
    const wrapper = mountPanel()
    await nextTick()

    expect(wrapper.find('[data-test="ai-config-loading"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="ai-config-save"]').attributes('disabled')).toBeDefined()
    expect(wrapper.find('[data-test="ai-config-reload"]').attributes('disabled')).toBeDefined()

    pending.resolve(makeProjectConfig())
    await settle()

    expect(wrapper.find('[data-test="ai-config-loading"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="ai-enabled-switch"]').attributes('data-checked')).toBe('true')
    const stageInputs = wrapper.findAll('[data-test="ai-stage-checkbox"] input')
    expect(stageInputs).toHaveLength(3)
    stageInputs.forEach((input) => expect((input.element as HTMLInputElement).checked).toBe(true))
    expect(wrapper.find('[data-test="ai-release-policy-migration"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="ai-release-approval-switch"]').exists()).toBe(false)
    expect(
      (wrapper.find('[data-test="ai-max-concurrency"]').element as HTMLInputElement).value,
    ).toBe('1')
    expect(
      (wrapper.find('[data-test="ai-stage-timeout"]').element as HTMLInputElement).value,
    ).toBe('7200')
    expect((wrapper.find('[data-test="ai-max-retries"]').element as HTMLInputElement).value).toBe('2')
    expect(
      (wrapper.find('[data-test="ai-estimate-threshold"]').element as HTMLInputElement).value,
    ).toBe('16')
    expect(
      (wrapper.find('[data-test="ai-child-threshold"]').element as HTMLInputElement).value,
    ).toBe('5')
    expect(
      (wrapper.find('[data-test="ai-repository-url"]').element as HTMLInputElement).value,
    ).toBe('https://git.example.com/team/repo.git')
    expect(
      (wrapper.find('[data-test="ai-gitlab-project-id"]').element as HTMLInputElement).value,
    ).toBe('team/repo')
    expect(
      (wrapper.find('[data-test="ai-preview-url-template"]').element as HTMLInputElement).value,
    ).toBe('https://preview.example.com/{itemKey}')

    const allowedTypes = wrapper.findAll('[data-test="ai-allowed-types-group"] input')
    expect(allowedTypes).toHaveLength(2)
    allowedTypes.forEach((input) => expect((input.element as HTMLInputElement).checked).toBe(true))
    const categories = wrapper.findAll('[data-test="ai-categories-group"] input')
    expect(categories).toHaveLength(3)
    categories.forEach((input) => expect((input.element as HTMLInputElement).checked).toBe(true))

    const keywords = wrapper.findAll('[data-test="ai-keyword-tag"]')
    expect(keywords.map((tag) => tag.text())).toEqual(['支付', '认证'])

    const executor = wrapper.find('[data-test="ai-executor-node"]')
    expect(executor.text()).toContain('runner-1')
    expect(executor.text()).toContain('在线')
    expect(executor.text()).toContain('当前任务数：1')
    expect(executor.text()).toContain('能力：stages')

    expect(wrapper.find('[data-test="ai-config-change"]').text()).toContain('更新项目 AI 配置')
    expect(wrapper.find('[data-test="ai-config-panel"]').text()).toContain('当前版本：4')
    expect(wrapper.find('[data-test="ai-config-panel"]').text()).toContain(
      '已启用阶段：AI 开发、AI 测试、AI 验收、AI 发布',
    )
  })

  it('7001：展示功能未启用占位，不展示错误', async () => {
    mocks.fetchProjectAiConfig.mockRejectedValueOnce(new ApiError({ code: 7001, message: 'disabled' }))
    const wrapper = mountPanel()
    await settle()

    expect(wrapper.find('[data-test="ai-config-feature-disabled"]').text()).toContain(
      'AI 自动化功能未启用',
    )
    expect(wrapper.find('[data-test="ai-config-load-error"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="ai-config-save"]').attributes('disabled')).toBeDefined()
    expect(wrapper.find('[data-test="ai-config-loading"]').exists()).toBe(false)
  })

  it('加载失败展示错误并可重试；归档项目只读', async () => {
    mocks.fetchProjectAiConfig
      .mockRejectedValueOnce(new Error('加载失败'))
      .mockResolvedValueOnce(makeProjectConfig())
    const wrapper = mountPanel()
    await settle()

    expect(wrapper.find('[data-test="ai-config-load-error"]').text()).toContain('加载失败')
    await wrapper.find('[data-test="ai-config-retry"]').trigger('click')
    await settle()
    expect(mocks.fetchProjectAiConfig).toHaveBeenCalledTimes(2)
    expect(wrapper.find('[data-test="ai-config-load-error"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="ai-config-panel"]').text()).toContain('当前版本：4')
    wrapper.unmount()

    contextState.status = 'ARCHIVED'
    const archived = mountPanel()
    await settle()
    expect(archived.find('[data-test="ai-config-panel"]').text()).toContain(
      '项目已归档，AI 自动化配置只读',
    )
    expect(archived.find('[data-test="ai-config-save"]').attributes('disabled')).toBeDefined()
    expect(archived.find('[data-test="ai-enabled-switch"]').attributes('disabled')).toBeDefined()
    expect(archived.find('[data-test="ai-max-concurrency"]').attributes('disabled')).toBeDefined()
    expect(archived.find('[data-test="ai-keyword-add"]').attributes('disabled')).toBeDefined()
    expect(
      archived.findAll('[data-test="ai-stage-checkbox"] input').every(
        (input) => (input.element as HTMLInputElement).disabled,
      ),
    ).toBe(true)
  })

  it('保存：裁剪后的表单与旧版本号作为 If-Match，成功后写回缓存并更新表单', async () => {
    const saved = makeProjectConfig({
      version: '5',
      enabled: false,
      maxConcurrency: 3,
      stages: ['CODING', 'TESTING', 'ACCEPTANCE', 'RELEASE'],
      precheckRules: {
        ...makeProjectConfig().precheckRules,
        highRiskKeywords: ['支付', '认证'],
      },
      updatedByName: '李四',
    })
    mocks.updateProjectAiConfig.mockResolvedValueOnce(saved)
    const wrapper = mountPanel()
    await settle()

    await wrapper.find('[data-test="ai-enabled-switch"]').trigger('click')
    await wrapper.find('[data-test="ai-max-concurrency"]').setValue('3')
    await nextTick()
    expect(wrapper.find('[data-test="ai-enabled-switch"]').attributes('data-checked')).toBe('false')

    await wrapper.find('[data-test="ai-config-save"]').trigger('click')
    await settle()

    expect(mocks.updateProjectAiConfig).toHaveBeenCalledTimes(1)
    const call = mocks.updateProjectAiConfig.mock.calls[0]
    expect(call).toBeDefined()
    const [projectKey, version, payload] = call!
    expect(projectKey).toBe('PAY')
    expect(version).toBe('4')
    expect(payload).toMatchObject({
      enabled: false,
      stages: ['CODING', 'TESTING', 'ACCEPTANCE', 'RELEASE'],
      autoAdvance: true,
      releaseRequireApproval: true,
      maxConcurrency: 3,
      stageTimeoutSeconds: 7200,
      maxRetries: 2,
      precheckRules: {
        allowedTypes: ['REQUIREMENT', 'BUG'],
        estimateThresholdHours: 16,
        childThreshold: 5,
        highRiskKeywords: ['支付', '认证'],
        allowedChangeCategories: ['ADD_FIELD', 'PAGE_ADJUST', 'NEW_FEATURE_LOW_RISK'],
        repositoryUrl: 'https://git.example.com/team/repo.git',
        gitlabProjectId: 'team/repo',
        previewUrlTemplate: 'https://preview.example.com/{itemKey}',
      },
    })
    expect(mocks.success).toHaveBeenCalledWith('AI 自动化配置已保存')
    expect(wrapper.find('[data-test="ai-config-panel"]').text()).toContain('当前版本：5')
    expect(wrapper.find('[data-test="ai-enabled-switch"]').attributes('data-checked')).toBe('false')
    expect(
      (wrapper.find('[data-test="ai-max-concurrency"]').element as HTMLInputElement).value,
    ).toBe('3')
    expect(wrapper.find('[data-test="ai-config-conflict"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="ai-config-error"]').exists()).toBe(false)
  })

  it('保存校验失败不调用接口；保存中禁用保存且阻止重复提交', async () => {
    const wrapper = mountPanel()
    await settle()

    await wrapper.find('[data-test="ai-max-concurrency"]').setValue('0')
    await wrapper.find('[data-test="ai-config-save"]').trigger('click')
    await nextTick()
    expect(wrapper.find('[data-test="ai-config-error"]').text()).toBe(
      '最大并发数需为 1–50 的整数',
    )
    expect(mocks.updateProjectAiConfig).not.toHaveBeenCalled()

    await wrapper.find('[data-test="ai-max-concurrency"]').setValue('2')
    const pending = deferred<AiProjectConfig>()
    mocks.updateProjectAiConfig.mockReturnValueOnce(pending.promise)
    await wrapper.find('[data-test="ai-config-save"]').trigger('click')
    await nextTick()
    expect(wrapper.find('[data-test="ai-config-save"]').attributes('disabled')).toBeDefined()
    expect(wrapper.find('[data-test="ai-config-reload"]').attributes('disabled')).toBeDefined()
    expect(wrapper.find('[data-test="ai-config-error"]').exists()).toBe(false)
    await wrapper.find('[data-test="ai-config-save"]').trigger('click')
    expect(mocks.updateProjectAiConfig).toHaveBeenCalledTimes(1)

    pending.resolve(makeProjectConfig({ version: '5', maxConcurrency: 2 }))
    await settle()
    expect(wrapper.find('[data-test="ai-config-save"]').attributes('disabled')).toBeUndefined()
  })

  it('7010 冲突：保留表单并提示版本；刷新后拉取并应用最新配置', async () => {
    mocks.updateProjectAiConfig.mockRejectedValueOnce(
      new ApiError({
        code: 7010,
        message: 'conflict',
        details: { currentVersion: '8', expectedVersion: '4' },
      }),
    )
    const wrapper = mountPanel()
    await settle()

    await wrapper.find('[data-test="ai-enabled-switch"]').trigger('click')
    await wrapper.find('[data-test="ai-config-save"]').trigger('click')
    await settle()

    expect(wrapper.find('[data-test="ai-config-conflict"]').text()).toContain(
      'AI 配置已被他人修改（当前版本 8，你基于版本 4 编辑），请刷新后重新编辑。',
    )
    expect(wrapper.find('[data-test="ai-enabled-switch"]').attributes('data-checked')).toBe('false')
    expect(wrapper.find('[data-test="ai-config-error"]').exists()).toBe(false)

    mocks.fetchProjectAiConfig.mockResolvedValueOnce(
      makeProjectConfig({ version: '8', enabled: true, maxConcurrency: 4 }),
    )
    await wrapper.find('[data-test="ai-config-refresh"]').trigger('click')
    await settle()

    expect(mocks.fetchProjectAiConfig).toHaveBeenCalledTimes(2)
    expect(wrapper.find('[data-test="ai-config-conflict"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="ai-config-panel"]').text()).toContain('当前版本：8')
    expect(wrapper.find('[data-test="ai-enabled-switch"]').attributes('data-checked')).toBe('true')
    expect(
      (wrapper.find('[data-test="ai-max-concurrency"]').element as HTMLInputElement).value,
    ).toBe('4')
  })

  it('保存错误：7001 切换为功能未启用占位；普通错误内联展示且保留表单', async () => {
    mocks.updateProjectAiConfig.mockRejectedValueOnce(new ApiError({ code: 7001, message: 'disabled' }))
    const wrapper = mountPanel()
    await settle()
    await wrapper.find('[data-test="ai-config-save"]').trigger('click')
    await settle()
    expect(wrapper.find('[data-test="ai-config-feature-disabled"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="ai-config-save"]').attributes('disabled')).toBeDefined()
    wrapper.unmount()

    mocks.updateProjectAiConfig.mockRejectedValueOnce(new Error('保存失败'))
    const second = mountPanel()
    await settle()
    await second.find('[data-test="ai-enabled-switch"]').trigger('click')
    await second.find('[data-test="ai-config-save"]').trigger('click')
    await settle()
    expect(second.find('[data-test="ai-config-error"]').text()).toBe('保存失败')
    expect(second.find('[data-test="ai-enabled-switch"]').attributes('data-checked')).toBe('false')
    expect(second.find('[data-test="ai-config-panel"]').text()).toContain('当前版本：4')
  })

  it('高风险关键词：输入添加、重复提示、输入清除错误、点击标签删除与空输入禁用', async () => {
    const wrapper = mountPanel()
    await settle()

    expect(wrapper.find('[data-test="ai-keyword-add"]').attributes('disabled')).toBeDefined()
    await wrapper.find('[data-test="ai-keyword-input"]').setValue(' 新词 ')
    await nextTick()
    expect(wrapper.find('[data-test="ai-keyword-add"]').attributes('disabled')).toBeUndefined()
    await wrapper.find('[data-test="ai-keyword-add"]').trigger('click')
    await nextTick()

    expect(wrapper.findAll('[data-test="ai-keyword-tag"]').map((tag) => tag.text())).toEqual([
      '支付',
      '认证',
      '新词',
    ])
    expect((wrapper.find('[data-test="ai-keyword-input"]').element as HTMLInputElement).value).toBe('')

    await wrapper.find('[data-test="ai-keyword-input"]').setValue('支付')
    await wrapper.find('[data-test="ai-keyword-add"]').trigger('click')
    await nextTick()
    expect(wrapper.find('[data-test="ai-keyword-error"]').text()).toBe('关键词已存在')
    expect(wrapper.findAll('[data-test="ai-keyword-tag"]')).toHaveLength(3)

    await wrapper.find('[data-test="ai-keyword-input"]').setValue('另一个')
    await nextTick()
    expect(wrapper.find('[data-test="ai-keyword-error"]').exists()).toBe(false)

    const firstTag = wrapper.findAll('[data-test="ai-keyword-tag"]')[0]!
    await firstTag.trigger('click')
    await nextTick()
    expect(wrapper.findAll('[data-test="ai-keyword-tag"]').map((tag) => tag.text())).toEqual([
      '认证',
      '新词',
    ])
  })

  it('执行器与最近变更为空时展示空态；离线节点显示离线；未启用阶段汇总', async () => {
    mocks.fetchProjectAiConfig.mockResolvedValueOnce(
      makeProjectConfig({
        stages: [],
        executorNodes: [
          {
            id: 'node-2',
            name: 'runner-2',
            status: 'OFFLINE',
            online: false,
            lastHeartbeatAt: null,
            activeJobs: 0,
            capabilities: {},
            apiProtocol: 'LEGACY',
            agentClass: null,
            agents: [],
            effectiveMaxConcurrency: 1,
            lastClaimAt: null,
          },
        ],
        recentChanges: [],
      }),
    )
    const wrapper = mountPanel()
    await settle()

    expect(wrapper.find('[data-test="ai-config-panel"]').text()).toContain('已启用阶段：未启用任何阶段')
    expect(wrapper.find('[data-test="ai-executor-node"]').text()).toContain('runner-2')
    expect(wrapper.find('[data-test="ai-executor-node"]').text()).toContain('离线')
    expect(wrapper.find('[data-test="ai-executor-node"]').text()).toContain('能力：—')
    expect(wrapper.find('[data-test="ai-config-changes-empty"]').text()).toBe('暂无配置变更记录。')
    expect(
      wrapper.findAll('[data-test="ai-stage-checkbox"] input').every(
        (input) => !(input.element as HTMLInputElement).checked,
      ),
    ).toBe(true)
    wrapper.unmount()

    mocks.fetchProjectAiConfig.mockResolvedValueOnce(
      makeProjectConfig({ executorNodes: [], recentChanges: [] }),
    )
    const empty = mountPanel()
    await settle()
    expect(empty.find('[data-test="ai-executor-empty"]').text()).toContain('暂无执行器节点')
    empty.unmount()
  })

  it('刷新按钮重新拉取配置并清除冲突与错误状态', async () => {
    mocks.fetchProjectAiConfig.mockResolvedValueOnce(
      makeProjectConfig({ version: '4', enabled: true }),
    )
    const wrapper = mountPanel()
    await settle()

    await wrapper.find('[data-test="ai-config-reload"]').trigger('click')
    await settle()
    expect(mocks.fetchProjectAiConfig).toHaveBeenCalledTimes(2)
    expect(wrapper.find('[data-test="ai-config-loading"]').exists()).toBe(false)
  })

  it('GLOBAL 模式：展示全局只读策略与生效来源，仅总开关和仓库映射可编辑，保存提交完整 GLOBAL payload', async () => {
    const global = makeGlobalConfig({
      editable: false,
      stages: ['CODING', 'RELEASE'],
      autoAdvance: false,
      releaseRequireApproval: false,
      maxConcurrency: 2,
      stageTimeoutSeconds: 3600,
      maxRetries: 5,
      cronEnabled: true,
      cronExpression: '0 30 9 * * 1-5',
      defaultStage: 'RELEASE',
      defaultChangeCategory: 'ADD_FIELD',
      precheckRules: {
        ...makeGlobalConfig().precheckRules,
        allowedTypes: ['REQUIREMENT'],
        estimateThresholdHours: 20,
        childThreshold: 9,
        highRiskKeywords: ['全局关键词'],
        allowedChangeCategories: ['ADD_FIELD'],
        repositoryUrl: '',
        gitlabProjectId: '',
        previewUrlTemplate: '',
      },
    })
    mocks.fetchGlobalAiConfig.mockResolvedValueOnce(global)
    const project = makeProjectConfig({
      configMode: 'GLOBAL',
      effectiveSource: 'GLOBAL',
      enabled: true,
      stages: ['CODING', 'RELEASE'],
      autoAdvance: false,
      releaseRequireApproval: false,
      maxConcurrency: 2,
      stageTimeoutSeconds: 3600,
      maxRetries: 5,
      cronEnabled: true,
      cronExpression: '0 30 9 * * 1-5',
      defaultStage: 'RELEASE',
      defaultChangeCategory: 'ADD_FIELD',
      precheckRules: {
        ...global.precheckRules,
        repositoryUrl: 'https://project.git.example.com/repo.git',
        gitlabProjectId: 'project/repo',
        previewUrlTemplate: 'https://project.pre.example.com/{itemKey}',
      },
    })
    mocks.fetchProjectAiConfig.mockResolvedValueOnce(project)
    const saved = makeProjectConfig({
      ...project,
      version: '5',
      enabled: false,
      precheckRules: {
        ...project.precheckRules,
        repositoryUrl: 'https://edited.git.example.com/repo.git',
        gitlabProjectId: 'edited/repo',
        previewUrlTemplate: 'https://edited.pre.example.com/{itemKey}',
      },
    })
    mocks.updateProjectAiConfig.mockResolvedValueOnce(saved)
    const wrapper = mountPanel()
    await settle()

    expect(mocks.fetchGlobalAiConfig).toHaveBeenCalledTimes(1)
    expect(wrapper.get('[data-test="ai-config-mode"]').element).toHaveProperty('value', 'GLOBAL')
    expect(wrapper.get('[data-test="ai-config-mode-hint"]').text()).toContain('继承全局配置')
    expect(wrapper.get('[data-test="ai-global-inherited-hint"]').text()).toContain(
      '当前展示全局配置（只读）',
    )
    expect(wrapper.get('[data-test="ai-config-effective-source"]').text()).toBe(
      '生效来源：继承全局配置',
    )
    expect(wrapper.get('[data-test="ai-enabled-switch"]').attributes('disabled')).toBeUndefined()
    expect(wrapper.get('[data-test="ai-repository-url"]').attributes('disabled')).toBeUndefined()
    expect(wrapper.get('[data-test="ai-max-concurrency"]').attributes('disabled')).toBeDefined()
    expect(wrapper.get('[data-test="ai-cron-expression"]').attributes('disabled')).toBeDefined()
    expect(wrapper.get('[data-test="ai-default-stage"]').attributes('disabled')).toBeDefined()
    expect(
      wrapper.findAll('[data-test="ai-stage-checkbox"] input').every(
        (input) => (input.element as HTMLInputElement).disabled,
      ),
    ).toBe(true)

    expect(
      (wrapper.get('[data-test="ai-max-concurrency"]').element as HTMLInputElement).value,
    ).toBe('2')
    expect((wrapper.get('[data-test="ai-cron-expression"]').element as HTMLInputElement).value).toBe(
      '0 30 9 * * 1-5',
    )
    expect(wrapper.get('[data-test="ai-cron-preview"]').text()).toContain('工作日 09:30')
    expect(wrapper.get('[data-test="ai-default-stage"]').element).toHaveProperty('value', 'RELEASE')
    expect(wrapper.findAll('[data-test="ai-keyword-tag"]').map((tag) => tag.text())).toEqual([
      '全局关键词',
    ])
    expect(
      (wrapper.get('[data-test="ai-repository-url"]').element as HTMLInputElement).value,
    ).toBe('https://project.git.example.com/repo.git')
    expect(
      (wrapper.get('[data-test="ai-gitlab-project-id"]').element as HTMLInputElement).value,
    ).toBe('project/repo')
    expect(
      (wrapper.get('[data-test="ai-preview-url-template"]').element as HTMLInputElement).value,
    ).toBe('https://project.pre.example.com/{itemKey}')

    await wrapper.get('[data-test="ai-keyword-tag"]').trigger('click')
    expect(wrapper.findAll('[data-test="ai-keyword-tag"]')).toHaveLength(1)

    await wrapper.get('[data-test="ai-enabled-switch"]').trigger('click')
    await wrapper.get('[data-test="ai-repository-url"]').setValue('https://edited.git.example.com/repo.git')
    await wrapper.get('[data-test="ai-gitlab-project-id"]').setValue('edited/repo')
    await wrapper
      .get('[data-test="ai-preview-url-template"]')
      .setValue('https://edited.pre.example.com/{itemKey}')
    await wrapper.get('[data-test="ai-config-save"]').trigger('click')
    await settle()

    expect(mocks.updateProjectAiConfig).toHaveBeenCalledTimes(1)
    const [projectKey, version, payload] = mocks.updateProjectAiConfig.mock.calls[0]!
    expect(projectKey).toBe('PAY')
    expect(version).toBe('4')
    expect(payload).toMatchObject({
      enabled: false,
      configMode: 'GLOBAL',
      stages: ['CODING', 'RELEASE'],
      autoAdvance: false,
      releaseRequireApproval: false,
      maxConcurrency: 2,
      stageTimeoutSeconds: 3600,
      maxRetries: 5,
      cronEnabled: true,
      cronExpression: '0 30 9 * * 1-5',
      defaultStage: 'RELEASE',
      defaultChangeCategory: 'ADD_FIELD',
      precheckRules: {
        allowedTypes: ['REQUIREMENT'],
        estimateThresholdHours: 20,
        childThreshold: 9,
        highRiskKeywords: ['全局关键词'],
        allowedChangeCategories: ['ADD_FIELD'],
        repositoryUrl: 'https://edited.git.example.com/repo.git',
        gitlabProjectId: 'edited/repo',
        previewUrlTemplate: 'https://edited.pre.example.com/{itemKey}',
      },
    })
    expect(mocks.success).toHaveBeenCalledWith('AI 自动化配置已保存')
    expect(wrapper.get('[data-test="ai-config-panel"]').text()).toContain('当前版本：5')
  })

  it('GLOBAL → CUSTOM：从 customConfig 恢复项目自定义值（非当前全局值），保留仓库映射与总开关', async () => {
    const custom = makeCustomConfig({
      stages: ['CODING', 'TESTING', 'ACCEPTANCE', 'RELEASE'],
      autoAdvance: false,
      releaseRequireApproval: true,
      maxConcurrency: 5,
      stageTimeoutSeconds: 5400,
      maxRetries: 3,
      cronEnabled: true,
      cronExpression: '0 0 3 * * *',
      defaultStage: 'TESTING',
      defaultChangeCategory: 'PAGE_ADJUST',
      precheckRules: {
        allowedTypes: ['REQUIREMENT', 'BUG'],
        estimateThresholdHours: 8,
        childThreshold: 2,
        highRiskKeywords: ['项目关键词'],
        allowedChangeCategories: ['ADD_FIELD', 'PAGE_ADJUST', 'NEW_FEATURE_LOW_RISK'],
        repositoryUrl: 'https://custom.git.example.com/repo.git',
        gitlabProjectId: 'custom/repo',
        previewUrlTemplate: 'https://custom.pre.example.com/{itemKey}',
      },
    })
    const global = makeGlobalConfig({
      editable: false,
      stages: ['CODING'],
      autoAdvance: true,
      releaseRequireApproval: false,
      maxConcurrency: 2,
      stageTimeoutSeconds: 3600,
      maxRetries: 7,
      cronEnabled: true,
      cronExpression: '0 30 9 * * 1-5',
      defaultStage: 'CODING',
      defaultChangeCategory: 'ADD_FIELD',
      precheckRules: {
        ...makeGlobalConfig().precheckRules,
        allowedTypes: ['BUG'],
        estimateThresholdHours: 20,
        childThreshold: 9,
        highRiskKeywords: ['全局关键词'],
        allowedChangeCategories: ['ADD_FIELD'],
        repositoryUrl: '',
        gitlabProjectId: '',
        previewUrlTemplate: '',
      },
    })
    mocks.fetchGlobalAiConfig.mockResolvedValueOnce(global)
    const project = makeProjectConfig({
      configMode: 'GLOBAL',
      effectiveSource: 'GLOBAL',
      enabled: true,
      stages: ['CODING'],
      autoAdvance: true,
      releaseRequireApproval: false,
      maxConcurrency: 2,
      stageTimeoutSeconds: 3600,
      maxRetries: 7,
      cronEnabled: true,
      cronExpression: '0 30 9 * * 1-5',
      defaultStage: 'CODING',
      defaultChangeCategory: 'ADD_FIELD',
      precheckRules: {
        ...global.precheckRules,
        repositoryUrl: 'https://project.git.example.com/repo.git',
        gitlabProjectId: 'project/repo',
        previewUrlTemplate: 'https://project.pre.example.com/{itemKey}',
      },
      customConfig: custom,
    })
    mocks.fetchProjectAiConfig.mockResolvedValueOnce(project)
    const saved = makeProjectConfig({
      ...project,
      configMode: 'CUSTOM',
      effectiveSource: 'CUSTOM',
      enabled: false,
      stages: custom.stages,
      autoAdvance: custom.autoAdvance,
      releaseRequireApproval: custom.releaseRequireApproval,
      maxConcurrency: custom.maxConcurrency,
      stageTimeoutSeconds: custom.stageTimeoutSeconds,
      maxRetries: custom.maxRetries,
      cronEnabled: custom.cronEnabled,
      cronExpression: custom.cronExpression,
      defaultStage: custom.defaultStage,
      defaultChangeCategory: custom.defaultChangeCategory,
      precheckRules: {
        ...custom.precheckRules,
        repositoryUrl: 'https://edited.git.example.com/repo.git',
        gitlabProjectId: 'edited/repo',
        previewUrlTemplate: 'https://edited.pre.example.com/{itemKey}',
      },
      customConfig: custom,
      version: '5',
    })
    mocks.updateProjectAiConfig.mockResolvedValueOnce(saved)
    const wrapper = mountPanel()
    await settle()

    expect(
      (wrapper.get('[data-test="ai-max-concurrency"]').element as HTMLInputElement).value,
    ).toBe('2')
    expect(wrapper.findAll('[data-test="ai-keyword-tag"]').map((tag) => tag.text())).toEqual([
      '全局关键词',
    ])

    await wrapper.get('[data-test="ai-enabled-switch"]').trigger('click')
    await wrapper.get('[data-test="ai-repository-url"]').setValue('https://edited.git.example.com/repo.git')
    await wrapper.get('[data-test="ai-gitlab-project-id"]').setValue('edited/repo')
    await wrapper
      .get('[data-test="ai-preview-url-template"]')
      .setValue('https://edited.pre.example.com/{itemKey}')
    await wrapper.get('[data-test="ai-config-mode"]').setValue('CUSTOM')
    await nextTick()

    expect(wrapper.get('[data-test="ai-config-mode"]').element).toHaveProperty('value', 'CUSTOM')
    expect(
      (wrapper.get('[data-test="ai-max-concurrency"]').element as HTMLInputElement).value,
    ).toBe('5')
    expect(
      (wrapper.get('[data-test="ai-stage-timeout"]').element as HTMLInputElement).value,
    ).toBe('5400')
    expect((wrapper.get('[data-test="ai-max-retries"]').element as HTMLInputElement).value).toBe('3')
    expect(wrapper.findAll('[data-test="ai-keyword-tag"]').map((tag) => tag.text())).toEqual([
      '项目关键词',
    ])
    expect((wrapper.get('[data-test="ai-cron-expression"]').element as HTMLInputElement).value).toBe(
      '0 0 3 * * *',
    )
    expect(wrapper.get('[data-test="ai-cron-preview"]').text()).toContain('每天 03:00')
    expect(wrapper.get('[data-test="ai-default-stage"]').element).toHaveProperty('value', 'TESTING')
    expect(wrapper.get('[data-test="ai-default-change-category"]').element).toHaveProperty(
      'value',
      'PAGE_ADJUST',
    )
    expect(wrapper.get('[data-test="ai-default-stage"]').attributes('disabled')).toBeUndefined()
    expect(wrapper.get('[data-test="ai-max-concurrency"]').attributes('disabled')).toBeUndefined()
    expect(wrapper.get('[data-test="ai-enabled-switch"]').attributes('data-checked')).toBe('false')
    expect(
      (wrapper.get('[data-test="ai-repository-url"]').element as HTMLInputElement).value,
    ).toBe('https://edited.git.example.com/repo.git')
    expect(
      wrapper.findAll('[data-test="ai-stage-checkbox"] input').every(
        (input) => (input.element as HTMLInputElement).checked,
      ),
    ).toBe(true)

    await wrapper.get('[data-test="ai-config-save"]').trigger('click')
    await settle()

    expect(mocks.updateProjectAiConfig).toHaveBeenCalledTimes(1)
    const [, version, payload] = mocks.updateProjectAiConfig.mock.calls[0]!
    expect(version).toBe('4')
    expect(payload).toMatchObject({
      enabled: false,
      configMode: 'CUSTOM',
      stages: ['CODING', 'TESTING', 'ACCEPTANCE', 'RELEASE'],
      autoAdvance: false,
      releaseRequireApproval: true,
      maxConcurrency: 5,
      stageTimeoutSeconds: 5400,
      maxRetries: 3,
      cronEnabled: true,
      cronExpression: '0 0 3 * * *',
      defaultStage: 'TESTING',
      defaultChangeCategory: 'PAGE_ADJUST',
      precheckRules: {
        allowedTypes: ['REQUIREMENT', 'BUG'],
        estimateThresholdHours: 8,
        childThreshold: 2,
        highRiskKeywords: ['项目关键词'],
        allowedChangeCategories: ['ADD_FIELD', 'PAGE_ADJUST', 'NEW_FEATURE_LOW_RISK'],
        repositoryUrl: 'https://edited.git.example.com/repo.git',
        gitlabProjectId: 'edited/repo',
        previewUrlTemplate: 'https://edited.pre.example.com/{itemKey}',
      },
    })
    expect(wrapper.get('[data-test="ai-config-effective-source"]').text()).toBe(
      '生效来源：项目自定义',
    )
  })

  it('CUSTOM → GLOBAL：保留已编辑仓库映射与总开关，切换后只读跟随全局策略并提交 GLOBAL payload', async () => {
    const global = makeGlobalConfig({
      editable: false,
      stages: ['CODING'],
      autoAdvance: false,
      releaseRequireApproval: false,
      maxConcurrency: 2,
      stageTimeoutSeconds: 3600,
      maxRetries: 7,
      cronEnabled: true,
      cronExpression: '0 30 9 * * 1-5',
      defaultStage: 'CODING',
      defaultChangeCategory: 'ADD_FIELD',
      precheckRules: {
        ...makeGlobalConfig().precheckRules,
        allowedTypes: ['REQUIREMENT'],
        estimateThresholdHours: 20,
        childThreshold: 9,
        highRiskKeywords: ['全局关键词'],
        allowedChangeCategories: ['ADD_FIELD'],
        repositoryUrl: '',
        gitlabProjectId: '',
        previewUrlTemplate: '',
      },
    })
    mocks.fetchGlobalAiConfig.mockResolvedValue(global)
    const project = makeProjectConfig({
      configMode: 'CUSTOM',
      effectiveSource: 'CUSTOM',
      enabled: true,
      customConfig: makeCustomConfig(),
    })
    mocks.fetchProjectAiConfig.mockResolvedValueOnce(project)
    const saved = makeProjectConfig({
      ...project,
      configMode: 'GLOBAL',
      effectiveSource: 'GLOBAL',
      enabled: false,
      stages: global.stages,
      autoAdvance: global.autoAdvance,
      releaseRequireApproval: global.releaseRequireApproval,
      maxConcurrency: global.maxConcurrency,
      stageTimeoutSeconds: global.stageTimeoutSeconds,
      maxRetries: global.maxRetries,
      cronEnabled: global.cronEnabled,
      cronExpression: global.cronExpression,
      defaultStage: global.defaultStage,
      defaultChangeCategory: global.defaultChangeCategory,
      precheckRules: {
        ...global.precheckRules,
        repositoryUrl: 'https://edited.git.example.com/repo.git',
        gitlabProjectId: 'edited/repo',
        previewUrlTemplate: 'https://edited.pre.example.com/{itemKey}',
      },
      version: '5',
    })
    mocks.updateProjectAiConfig.mockResolvedValueOnce(saved)
    const wrapper = mountPanel()
    await settle()

    expect(wrapper.get('[data-test="ai-config-effective-source"]').text()).toBe(
      '生效来源：项目自定义',
    )
    expect(
      (wrapper.get('[data-test="ai-max-concurrency"]').element as HTMLInputElement).value,
    ).toBe('1')
    expect(wrapper.findAll('[data-test="ai-keyword-tag"]').map((tag) => tag.text())).toEqual([
      '支付',
      '认证',
    ])

    await wrapper.get('[data-test="ai-enabled-switch"]').trigger('click')
    await wrapper.get('[data-test="ai-repository-url"]').setValue('https://edited.git.example.com/repo.git')
    await wrapper.get('[data-test="ai-gitlab-project-id"]').setValue('edited/repo')
    await wrapper
      .get('[data-test="ai-preview-url-template"]')
      .setValue('https://edited.pre.example.com/{itemKey}')
    await wrapper.get('[data-test="ai-config-mode"]').setValue('GLOBAL')
    await settle()

    expect(mocks.fetchGlobalAiConfig).toHaveBeenCalled()
    expect(
      (wrapper.get('[data-test="ai-max-concurrency"]').element as HTMLInputElement).value,
    ).toBe('2')
    expect(wrapper.findAll('[data-test="ai-keyword-tag"]').map((tag) => tag.text())).toEqual([
      '全局关键词',
    ])
    expect(wrapper.get('[data-test="ai-cron-expression"]').element).toHaveProperty(
      'value',
      '0 30 9 * * 1-5',
    )
    expect(wrapper.get('[data-test="ai-default-stage"]').element).toHaveProperty('value', 'CODING')
    expect(wrapper.get('[data-test="ai-default-change-category"]').element).toHaveProperty(
      'value',
      'ADD_FIELD',
    )
    expect(wrapper.findAll('[data-test="ai-stage-checkbox"] input')[0]!.element).toHaveProperty(
      'checked',
      true,
    )
    expect(wrapper.findAll('[data-test="ai-stage-checkbox"] input')[1]!.element).toHaveProperty(
      'checked',
      false,
    )
    expect(wrapper.get('[data-test="ai-max-concurrency"]').attributes('disabled')).toBeDefined()
    expect(wrapper.get('[data-test="ai-cron-expression"]').attributes('disabled')).toBeDefined()
    expect(wrapper.get('[data-test="ai-default-stage"]').attributes('disabled')).toBeDefined()
    expect(wrapper.get('[data-test="ai-enabled-switch"]').attributes('disabled')).toBeUndefined()
    expect(wrapper.get('[data-test="ai-enabled-switch"]').attributes('data-checked')).toBe('false')
    expect(wrapper.get('[data-test="ai-repository-url"]').attributes('disabled')).toBeUndefined()
    expect(
      (wrapper.get('[data-test="ai-repository-url"]').element as HTMLInputElement).value,
    ).toBe('https://edited.git.example.com/repo.git')
    expect(
      (wrapper.get('[data-test="ai-gitlab-project-id"]').element as HTMLInputElement).value,
    ).toBe('edited/repo')
    expect(
      (wrapper.get('[data-test="ai-preview-url-template"]').element as HTMLInputElement).value,
    ).toBe('https://edited.pre.example.com/{itemKey}')

    await wrapper.get('[data-test="ai-config-save"]').trigger('click')
    await settle()

    expect(mocks.updateProjectAiConfig).toHaveBeenCalledTimes(1)
    const [, version, payload] = mocks.updateProjectAiConfig.mock.calls[0]!
    expect(version).toBe('4')
    expect(payload).toMatchObject({
      enabled: false,
      configMode: 'GLOBAL',
      stages: ['CODING'],
      autoAdvance: false,
      releaseRequireApproval: false,
      maxConcurrency: 2,
      stageTimeoutSeconds: 3600,
      maxRetries: 7,
      cronEnabled: true,
      cronExpression: '0 30 9 * * 1-5',
      defaultStage: 'CODING',
      defaultChangeCategory: 'ADD_FIELD',
      precheckRules: {
        allowedTypes: ['REQUIREMENT'],
        estimateThresholdHours: 20,
        childThreshold: 9,
        highRiskKeywords: ['全局关键词'],
        allowedChangeCategories: ['ADD_FIELD'],
        repositoryUrl: 'https://edited.git.example.com/repo.git',
        gitlabProjectId: 'edited/repo',
        previewUrlTemplate: 'https://edited.pre.example.com/{itemKey}',
      },
    })
    expect(wrapper.get('[data-test="ai-config-effective-source"]').text()).toBe(
      '生效来源：继承全局配置',
    )
  })

  it('GLOBAL 模式全局配置加载失败展示错误可重试；7001 静默忽略', async () => {
    mocks.fetchGlobalAiConfig
      .mockRejectedValueOnce(new Error('全局配置读取失败'))
      .mockResolvedValueOnce(makeGlobalConfig({ editable: false, maxConcurrency: 2 }))
    mocks.fetchProjectAiConfig.mockResolvedValueOnce(
      makeProjectConfig({
        configMode: 'GLOBAL',
        effectiveSource: 'GLOBAL',
        maxConcurrency: 2,
      }),
    )
    const wrapper = mountPanel()
    await settle()

    expect(wrapper.find('[data-test="ai-global-config-error"]').text()).toContain(
      '全局配置读取失败',
    )
    await wrapper.get('[data-test="ai-global-config-retry"]').trigger('click')
    await settle()
    expect(mocks.fetchGlobalAiConfig).toHaveBeenCalledTimes(2)
    expect(wrapper.find('[data-test="ai-global-config-error"]').exists()).toBe(false)
    wrapper.unmount()

    mocks.fetchGlobalAiConfig.mockRejectedValueOnce(new ApiError({ code: 7001, message: 'disabled' }))
    mocks.fetchProjectAiConfig.mockResolvedValueOnce(
      makeProjectConfig({
        configMode: 'GLOBAL',
        effectiveSource: 'GLOBAL',
        maxConcurrency: 2,
      }),
    )
    const silent = mountPanel()
    await settle()
    expect(silent.find('[data-test="ai-global-config-error"]').exists()).toBe(false)
    expect(silent.find('[data-test="ai-config-basic-section"]').exists()).toBe(true)
  })

  it('CUSTOM 模式可编辑定时与默认值，cron 预览校验并随保存提交；默认选项仅含已启用 / 允许项', async () => {
    mocks.updateProjectAiConfig.mockResolvedValueOnce(makeProjectConfig({ version: '5' }))
    const wrapper = mountPanel()
    await settle()

    const stageOptions = wrapper
      .findAll('[data-test="ai-default-stage"] option')
      .map((option) => option.text())
    expect(stageOptions).toEqual([
      '不指定（使用首个启用阶段）',
      'AI 开发',
      'AI 测试',
      'AI 验收',
      'AI 发布',
    ])
    const categoryOptions = wrapper
      .findAll('[data-test="ai-default-change-category"] option')
      .map((option) => option.text())
    expect(categoryOptions).toEqual([
      '不指定（触发时手动选择）',
      '新增字段',
      '页面调整',
      '新增功能（低风险）',
    ])
    expect(wrapper.get('[data-test="ai-default-stage"]').attributes('disabled')).toBeUndefined()
    expect(wrapper.get('[data-test="ai-cron-enabled-switch"]').attributes('disabled')).toBeUndefined()
    expect(wrapper.get('[data-test="ai-cron-preview"]').text()).toContain('当前描述：每天 02:00')

    // 取消勾选当前默认阶段（CODING），默认阶段被清空且选项收窄
    await wrapper.findAll('[data-test="ai-stage-checkbox"] input')[0]!.setValue(false)
    await nextTick()
    expect(wrapper.get('[data-test="ai-default-stage"]').element).toHaveProperty('value', '')
    expect(wrapper.findAll('[data-test="ai-default-stage"] option').map((option) => option.text())).toEqual([
      '不指定（使用首个启用阶段）',
      'AI 测试',
      'AI 验收',
      'AI 发布',
    ])

    await wrapper.get('[data-test="ai-cron-expression"]').setValue('bad cron')
    await nextTick()
    expect(wrapper.get('[data-test="ai-cron-preview"]').text()).toContain('定时表达式需为 6 段')
    await wrapper.get('[data-test="ai-config-save"]').trigger('click')
    await nextTick()
    expect(wrapper.get('[data-test="ai-config-error"]').text()).toContain('定时表达式需为 6 段')
    expect(mocks.updateProjectAiConfig).not.toHaveBeenCalled()

    await wrapper.get('[data-test="ai-cron-expression"]').setValue('0 30 9 * * 1-5')
    await wrapper.get('[data-test="ai-cron-enabled-switch"]').trigger('click')
    await wrapper.get('[data-test="ai-default-stage"]').setValue('TESTING')
    await wrapper
      .get('[data-test="ai-default-change-category"]')
      .setValue('PAGE_ADJUST')
    await nextTick()
    expect(wrapper.get('[data-test="ai-cron-preview"]').text()).toContain('当前描述：工作日 09:30')

    await wrapper.get('[data-test="ai-config-save"]').trigger('click')
    await settle()
    expect(mocks.updateProjectAiConfig).toHaveBeenCalledTimes(1)
    const [, , payload] = mocks.updateProjectAiConfig.mock.calls[0]!
    expect(payload).toMatchObject({
      configMode: 'CUSTOM',
      cronEnabled: true,
      cronExpression: '0 30 9 * * 1-5',
      defaultStage: 'TESTING',
      defaultChangeCategory: 'PAGE_ADJUST',
    })
  })

  it('项目最大并发数说明清晰区分本项目并发、单节点并发与全局最大并发数', async () => {
    const wrapper = mountPanel()
    await settle()
    const hint = wrapper.get('[data-test="ai-max-concurrency-hint"]').text()
    expect(hint).toContain('本项目同时运行的 AI 任务上限（1–50）')
    expect(hint).toContain('「Agent 池」各节点配置中调整（1–10）')
    expect(hint).toContain('「全局最大并发数」')
    expect(hint).not.toContain('同一执行器')
  })
})
