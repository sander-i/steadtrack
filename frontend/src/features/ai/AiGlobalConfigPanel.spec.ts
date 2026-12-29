// SPDX-License-Identifier: MIT
import { beforeEach, describe, expect, it, vi } from 'vitest'
/* eslint-disable vue/one-component-per-file -- 测试用的 Element Plus 最小 stub */
import { flushPromises, mount } from '@vue/test-utils'
import { defineComponent, h, inject, nextTick, provide } from 'vue'
import { QueryClient, VueQueryPlugin } from '@tanstack/vue-query'
import { ApiError } from '@/api/types'
import type { AiGlobalConfig } from '@/api/ai'
import { makeGlobalConfig } from './aiTestFixtures'

const mocks = vi.hoisted(() => ({
  updateGlobalAiConfig: vi.fn(),
  success: vi.fn(),
}))

vi.mock('@/api/ai', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@/api/ai')>()
  return {
    ...actual,
    updateGlobalAiConfig: mocks.updateGlobalAiConfig,
  }
})

vi.mock('element-plus', async () => {
  const actual = await vi.importActual<typeof import('element-plus')>('element-plus')
  return {
    ...actual,
    ElMessage: { success: mocks.success, error: vi.fn(), warning: vi.fn() },
  }
})

import AiGlobalConfigPanel from './AiGlobalConfigPanel.vue'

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
          value: props.value,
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
  emits: ['update:modelValue', 'keyup'],
  setup(props, { emit, attrs }) {
    return () =>
      h('input', {
        ...attrs,
        value: props.modelValue,
        disabled: props.disabled,
        placeholder: props.placeholder,
        onInput: (event: Event) => {
          const value = (event.target as HTMLInputElement).value
          emit('update:modelValue', value)
          emit('keyup', event)
        },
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
  setup(props, { emit, attrs }) {
    return () =>
      h('input', {
        ...attrs,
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
    valueOnClear: { type: [String, Number], default: undefined },
  },
  emits: ['update:modelValue'],
  setup(props, { slots, emit, attrs }) {
    return () =>
      h(
        'select',
        {
          ...attrs,
          value: props.modelValue,
          disabled: props.disabled,
          'data-filterable': props.filterable ? 'true' : 'false',
          'data-clearable': props.clearable ? 'true' : 'false',
          'data-no-match-text': props.noMatchText,
          'data-value-on-clear': props.valueOnClear ?? '',
          onChange: (event: Event) =>
            emit('update:modelValue', (event.target as HTMLSelectElement).value),
        },
        [h('option', { value: '' }, props.placeholder || '请选择'), slots.default?.()],
      )
  },
})

const OptionStub = defineComponent({
  name: 'ElOption',
  props: {
    value: { type: [String, Number], default: '' },
    label: { type: String, default: '' },
  },
  setup(props) {
    return () => h('option', { value: props.value }, props.label)
  },
})

const stubs = {
  'el-button': {
    props: ['disabled', 'loading', 'type', 'size', 'plain'],
    emits: ['click'],
    template:
      '<button :disabled="disabled" :title="title" @click="$emit(\'click\')"><slot /></button>',
  },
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
  'el-select': SelectStub,
  'el-option': OptionStub,
  'el-tag': {
    props: {
      closable: { type: Boolean, default: false },
      type: { type: String, default: '' },
      size: { type: String, default: '' },
    },
    emits: ['close'],
    template:
      '<span class="el-tag" :data-closable="String(closable)" @click="closable && $emit(\'close\')"><slot /></span>',
  },
}

interface PanelProps {
  config: AiGlobalConfig | null
  loading?: boolean
  loadError?: string
  featureDisabled?: boolean
}

function mountPanel(overrides: Partial<PanelProps> = {}) {
  const queryClient = new QueryClient({
    defaultOptions: {
      queries: { retry: false, gcTime: Infinity },
      mutations: { retry: false },
    },
  })
  return mount(AiGlobalConfigPanel, {
    props: {
      config: makeGlobalConfig(),
      loading: false,
      loadError: '',
      featureDisabled: false,
      ...overrides,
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
  await flushPromises()
}

describe('AiGlobalConfigPanel', () => {
  beforeEach(() => {
    mocks.updateGlobalAiConfig.mockReset()
    mocks.success.mockReset()
  })

  it('加载中展示骨架并禁用刷新 / 保存', () => {
    const wrapper = mountPanel({ config: null, loading: true })
    expect(wrapper.find('[data-test="ai-global-loading"]').exists()).toBe(true)
    expect(wrapper.get('[data-test="ai-global-reload"]').attributes('disabled')).toBeDefined()
    expect(wrapper.get('[data-test="ai-global-save"]').attributes('disabled')).toBeDefined()
  })

  it('功能未启用时展示占位，不渲染表单', () => {
    const wrapper = mountPanel({ featureDisabled: true })
    expect(wrapper.find('[data-test="ai-global-feature-disabled"]').text()).toContain(
      'AI 自动化功能未启用',
    )
    expect(wrapper.find('[data-test="ai-global-basic-section"]').exists()).toBe(false)
  })

  it('加载失败展示错误与重试，并触发 retry', async () => {
    const wrapper = mountPanel({ config: null, loadError: '全局配置加载失败' })
    expect(wrapper.find('[data-test="ai-global-load-error"]').text()).toContain('全局配置加载失败')
    await wrapper.get('[data-test="ai-global-retry"]').trigger('click')
    expect(wrapper.emitted('retry')).toHaveLength(1)
  })

  it('无可展示数据时显示空态', () => {
    const wrapper = mountPanel({ config: null })
    expect(wrapper.find('[data-test="ai-global-empty"]').exists()).toBe(true)
  })

  it('可编辑时回填全局策略、定时与默认值，并展示版本信息', async () => {
    mocks.updateGlobalAiConfig.mockResolvedValue(makeGlobalConfig())
    const config = makeGlobalConfig({
      editable: true,
      version: '7',
      maxConcurrency: 4,
      updatedByName: '李四',
      updatedAt: '2026-12-17T02:00:00Z',
      cronEnabled: true,
      cronExpression: '0 30 9 * * 1-5',
      defaultStage: 'TESTING',
      defaultChangeCategory: 'ADD_FIELD',
    })
    const wrapper = mountPanel({ config })

    expect(wrapper.find('[data-test="ai-global-readonly"]').exists()).toBe(false)
    expect(wrapper.text()).toContain('当前版本：7')
    expect(wrapper.text()).toContain('李四')
    expect(wrapper.text()).toContain('2026-12-17 10:00')
    expect(wrapper.text()).toContain('已启用阶段：AI 开发、AI 测试、AI 验收、AI 发布')
    expect((wrapper.get('[data-test="ai-global-max-concurrency"]').element as HTMLInputElement).value).toBe(
      '4',
    )
    expect((wrapper.get('[data-test="ai-global-cron-expression"]').element as HTMLInputElement).value).toBe(
      '0 30 9 * * 1-5',
    )
    expect(wrapper.get('[data-test="ai-global-cron-preview"]').text()).toContain(
      '当前描述：工作日 09:30',
    )
    expect(wrapper.get('[data-test="ai-global-default-stage"]').element as HTMLSelectElement).toHaveProperty(
      'value',
      'TESTING',
    )
    expect(
      wrapper.get('[data-test="ai-global-default-change-category"]').element as HTMLSelectElement,
    ).toHaveProperty('value', 'ADD_FIELD')
    expect(wrapper.findAll('[data-test="ai-global-keyword-tag"]')).toHaveLength(2)
    expect(wrapper.get('[data-test="ai-global-save"]').attributes('disabled')).toBeUndefined()
  })

  it('只读账号可查看但所有控件禁用，不能移除关键词', async () => {
    const wrapper = mountPanel({ config: makeGlobalConfig({ editable: false }) })
    expect(wrapper.find('[data-test="ai-global-readonly"]').text()).toContain(
      '当前账号仅可查看全局配置',
    )
    expect(wrapper.get('[data-test="ai-global-save"]').attributes('disabled')).toBeDefined()
    expect(wrapper.get('[data-test="ai-global-save"]').attributes('title')).toBe(
      '仅系统管理员可编辑全局配置',
    )
    expect(
      wrapper.get('[data-test="ai-global-cron-expression"]').attributes('disabled'),
    ).toBeDefined()
    expect(wrapper.get('[data-test="ai-global-max-concurrency"]').attributes('disabled')).toBeDefined()
    expect(wrapper.get('[data-test="ai-global-cron-enabled"]').attributes('disabled')).toBeDefined()
    expect(wrapper.get('[data-test="ai-global-default-stage"]').attributes('disabled')).toBeDefined()
    expect(wrapper.get('[data-test="ai-global-keyword-input"]').attributes('disabled')).toBeDefined()

    const before = wrapper.findAll('[data-test="ai-global-keyword-tag"]').length
    await wrapper.get('[data-test="ai-global-keyword-tag"]').trigger('click')
    expect(wrapper.findAll('[data-test="ai-global-keyword-tag"]')).toHaveLength(before)
    expect(wrapper.find('[data-test="ai-global-keyword-tag"]').attributes('data-closable')).toBe(
      'false',
    )
  })

  it('保存提交 If-Match 版本与全局 payload（无 enabled/configMode，仓库字段为空），成功后回填响应', async () => {
    const saved = makeGlobalConfig({
      version: '4',
      maxConcurrency: 5,
      updatedByName: '王五',
      updatedAt: '2026-12-18T03:00:00Z',
    })
    mocks.updateGlobalAiConfig.mockResolvedValue(saved)
    const wrapper = mountPanel({ config: makeGlobalConfig({ version: '3', editable: true }) })

    await wrapper.get('[data-test="ai-global-max-concurrency"]').setValue('5')
    await wrapper.get('[data-test="ai-global-cron-enabled"]').trigger('click')
    await wrapper.get('[data-test="ai-global-cron-expression"]').setValue(' 0 0 3 * * * ')
    await wrapper.get('[data-test="ai-global-auto-advance"]').trigger('click')
    await wrapper.get('[data-test="ai-global-save"]').trigger('click')
    await settle()

    expect(mocks.updateGlobalAiConfig).toHaveBeenCalledTimes(1)
    const [version, payload] = mocks.updateGlobalAiConfig.mock.calls[0]!
    expect(version).toBe('3')
    expect(payload).not.toHaveProperty('enabled')
    expect(payload).not.toHaveProperty('configMode')
    expect(payload).toMatchObject({
      maxConcurrency: 5,
      autoAdvance: false,
      cronEnabled: true,
      cronExpression: '0 0 3 * * *',
      defaultStage: 'CODING',
      defaultChangeCategory: 'ADD_FIELD',
      precheckRules: {
        repositoryUrl: '',
        gitlabProjectId: '',
        previewUrlTemplate: '',
        highRiskKeywords: ['支付', '认证'],
      },
    })
    expect(mocks.success).toHaveBeenCalledWith('全局 AI 自动化配置已保存')
    expect((wrapper.get('[data-test="ai-global-max-concurrency"]').element as HTMLInputElement).value).toBe(
      '5',
    )
    expect(wrapper.get('[data-test="ai-global-cron-expression"]').element).toHaveProperty(
      'value',
      '0 0 2 * * *',
    )
    expect(wrapper.emitted('saved')).toHaveLength(1)
    expect(wrapper.emitted('saved')![0]![0]).toEqual(saved)
  })

  it('客户端校验：并发、cron、默认阶段与默认类别非法时不发请求', async () => {
    const wrapper = mountPanel({ config: makeGlobalConfig({ editable: true }) })

    await wrapper.get('[data-test="ai-global-max-concurrency"]').setValue('0')
    await wrapper.get('[data-test="ai-global-save"]').trigger('click')
    expect(wrapper.get('[data-test="ai-global-error"]').text()).toContain('最大并发数')
    expect(mocks.updateGlobalAiConfig).not.toHaveBeenCalled()

    await wrapper.get('[data-test="ai-global-max-concurrency"]').setValue('2')
    await wrapper.get('[data-test="ai-global-cron-expression"]').setValue('0 0 2 * *')
    await wrapper.get('[data-test="ai-global-save"]').trigger('click')
    expect(wrapper.get('[data-test="ai-global-error"]').text()).toContain('定时表达式需为 6 段')
    expect(mocks.updateGlobalAiConfig).not.toHaveBeenCalled()

    await wrapper.get('[data-test="ai-global-cron-expression"]').setValue('0 0 2 * * *')
    // 默认阶段为 CODING，取消勾选后触发 watcher 清空，不再提交非法值
    const checkboxes = wrapper.findAll('[data-test="ai-global-stage-checkbox"] input')
    await checkboxes[0]!.setValue(false)
    await wrapper.get('[data-test="ai-global-save"]').trigger('click')
    expect(mocks.updateGlobalAiConfig).toHaveBeenCalledTimes(1)
    expect(mocks.updateGlobalAiConfig.mock.calls[0]![1].defaultStage).toBeNull()
  })

  it('7010 冲突展示冲突提示与刷新按钮，保留表单且可触发 retry', async () => {
    mocks.updateGlobalAiConfig.mockRejectedValue(
      new ApiError({
        code: 7010,
        message: 'conflict',
        details: { currentVersion: '9', expectedVersion: '3' },
        status: 409,
      }),
    )
    const wrapper = mountPanel({ config: makeGlobalConfig({ editable: true }) })
    await wrapper.get('[data-test="ai-global-max-concurrency"]').setValue('6')
    await wrapper.get('[data-test="ai-global-save"]').trigger('click')
    await settle()

    expect(wrapper.get('[data-test="ai-global-conflict"]').text()).toContain('当前版本 9')
    expect(wrapper.get('[data-test="ai-global-conflict"]').text()).toContain('版本 3')
    expect(
      (wrapper.get('[data-test="ai-global-max-concurrency"]').element as HTMLInputElement).value,
    ).toBe('6')
    expect(wrapper.emitted('saved')).toBeUndefined()
    await wrapper.get('[data-test="ai-global-refresh"]').trigger('click')
    expect(wrapper.emitted('retry')).toHaveLength(1)
  })

  it('保存返回 7001 时降级为功能未启用', async () => {
    mocks.updateGlobalAiConfig.mockRejectedValue(
      new ApiError({ code: 7001, message: 'AI 未启用', status: 403 }),
    )
    const wrapper = mountPanel({ config: makeGlobalConfig({ editable: true }) })
    await wrapper.get('[data-test="ai-global-save"]').trigger('click')
    await settle()
    expect(wrapper.find('[data-test="ai-global-feature-disabled"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="ai-global-basic-section"]').exists()).toBe(false)
  })

  it('普通保存失败展示错误提示', async () => {
    mocks.updateGlobalAiConfig.mockRejectedValue(
      new ApiError({ code: 5000, message: '保存失败', status: 500 }),
    )
    const wrapper = mountPanel({ config: makeGlobalConfig({ editable: true }) })
    await wrapper.get('[data-test="ai-global-save"]').trigger('click')
    await settle()
    expect(wrapper.get('[data-test="ai-global-error"]').text()).toContain('保存失败')
  })

  it('关键词添加校验、去重与移除', async () => {
    const wrapper = mountPanel({ config: makeGlobalConfig({ editable: true }) })
    const input = wrapper.get('[data-test="ai-global-keyword-input"]')

    await input.setValue('   ')
    await wrapper.get('[data-test="ai-global-keyword-add"]').trigger('click')
    expect(wrapper.find('[data-test="ai-global-keyword-error"]').exists()).toBe(false)

    await input.setValue('支付')
    await wrapper.get('[data-test="ai-global-keyword-add"]').trigger('click')
    expect(wrapper.get('[data-test="ai-global-keyword-error"]').text()).toContain('已存在')

    await input.setValue('新关键词')
    await wrapper.get('[data-test="ai-global-keyword-add"]').trigger('click')
    expect(wrapper.findAll('[data-test="ai-global-keyword-tag"]').map((tag) => tag.text())).toEqual([
      '支付',
      '认证',
      '新关键词',
    ])
    expect(wrapper.find('[data-test="ai-global-keyword-error"]').exists()).toBe(false)

    await wrapper.findAll('[data-test="ai-global-keyword-tag"]')[0]!.trigger('click')
    expect(wrapper.findAll('[data-test="ai-global-keyword-tag"]').map((tag) => tag.text())).toEqual([
      '认证',
      '新关键词',
    ])
  })

  it('左侧导航点击切换右侧视图面板', async () => {
    const wrapper = mountPanel({ config: makeGlobalConfig({ editable: true }) })
    expect(
      (wrapper.get('[data-test="ai-global-basic-section"]').element as HTMLElement).style.display,
    ).toBe('')
    expect(
      (wrapper.get('[data-test="ai-global-precheck-section"]').element as HTMLElement).style
        .display,
    ).toBe('none')
    expect(
      (wrapper.get('[data-test="ai-global-schedule-section"]').element as HTMLElement).style
        .display,
    ).toBe('none')

    await wrapper.get('[data-test="ai-global-nav-global-safe"]').trigger('click')
    expect(
      (wrapper.get('[data-test="ai-global-basic-section"]').element as HTMLElement).style.display,
    ).toBe('none')
    expect(
      (wrapper.get('[data-test="ai-global-precheck-section"]').element as HTMLElement).style
        .display,
    ).toBe('')
    expect(wrapper.get('[data-test="ai-global-nav-global-safe"]').attributes('aria-selected')).toBe(
      'true',
    )

    await wrapper.get('[data-test="ai-global-nav-global-cron"]').trigger('click')
    expect(
      (wrapper.get('[data-test="ai-global-precheck-section"]').element as HTMLElement).style
        .display,
    ).toBe('none')
    expect(
      (wrapper.get('[data-test="ai-global-schedule-section"]').element as HTMLElement).style
        .display,
    ).toBe('')
  })

  it('默认启动阶段与默认改动类别下拉框支持搜索、清空与中文无匹配提示', () => {
    const wrapper = mountPanel({ config: makeGlobalConfig({ editable: true }) })
    const stageSelect = wrapper.get('[data-test="ai-global-default-stage"]')
    const categorySelect = wrapper.get('[data-test="ai-global-default-change-category"]')

    expect(stageSelect.attributes('data-filterable')).toBe('true')
    expect(stageSelect.attributes('data-clearable')).toBe('true')
    expect(stageSelect.attributes('data-no-match-text')).toBe('无匹配项')
    expect(stageSelect.attributes('data-value-on-clear')).toBe('')

    expect(categorySelect.attributes('data-filterable')).toBe('true')
    expect(categorySelect.attributes('data-clearable')).toBe('true')
    expect(categorySelect.attributes('data-no-match-text')).toBe('无匹配项')
    expect(categorySelect.attributes('data-value-on-clear')).toBe('')
  })

  it('最大并发数说明清晰区分项目级默认并发、单节点并发与全局最大并发数', () => {
    const wrapper = mountPanel({ config: makeGlobalConfig({ editable: true }) })
    const hint = wrapper.get('[data-test="ai-global-max-concurrency-hint"]').text()
    expect(hint).toContain('默认项目级最大并发任务数（1–50）')
    expect(hint).toContain('「Agent 池」各节点配置中调整（1–10）')
    expect(hint).toContain('「全局最大并发数」')
    expect(hint).not.toContain('同一执行器')
  })
})
