// SPDX-License-Identifier: MIT
import { beforeEach, describe, expect, it, vi } from 'vitest'
/* eslint-disable vue/one-component-per-file -- 测试用的 Element Plus 最小 stub */
import { flushPromises, mount } from '@vue/test-utils'
import { defineComponent, h, onMounted, ref, watch } from 'vue'
import { QueryClient, VueQueryPlugin } from '@tanstack/vue-query'
import { ApiError } from '@/api/types'
import type { AiGlobalConfig } from '@/api/ai'
import AiDispatchConfigPanel from './AiDispatchConfigPanel.vue'
import {
  makeExecutorRuntimeConfig,
  makeGlobalConfig,
  makeProjectWorkspace,
} from './aiTestFixtures'

const mocks = vi.hoisted(() => ({
  updateGlobalAiConfig: vi.fn(),
  updateProjectWorkspace: vi.fn(),
  success: vi.fn(),
  error: vi.fn(),
  warning: vi.fn(),
}))

vi.mock('@/api/ai', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@/api/ai')>()
  return {
    ...actual,
    updateGlobalAiConfig: mocks.updateGlobalAiConfig,
    updateProjectWorkspace: mocks.updateProjectWorkspace,
  }
})

vi.mock('element-plus', () => ({
  ElMessage: { success: mocks.success, error: mocks.error, warning: mocks.warning },
}))

const InputNumberStub = defineComponent({
  name: 'ElInputNumber',
  props: {
    modelValue: { type: Number, default: 0 },
    min: { type: Number, default: undefined },
    max: { type: Number, default: undefined },
    step: { type: Number, default: 1 },
    disabled: { type: Boolean, default: false },
  },
  emits: ['update:modelValue'],
  setup(props, { emit }) {
    return () =>
      h('input', {
        type: 'number',
        class: 'el-input-number-stub',
        value: props.modelValue,
        disabled: props.disabled,
        'data-min': props.min,
        'data-max': props.max,
        onInput: (event: Event) => {
          emit('update:modelValue', Number((event.target as HTMLInputElement).value))
        },
      })
  },
})

const SwitchStub = defineComponent({
  name: 'ElSwitch',
  props: {
    modelValue: { type: Boolean, default: false },
    disabled: { type: Boolean, default: false },
  },
  emits: ['update:modelValue'],
  setup(props, { emit }) {
    return () =>
      h(
        'button',
        {
          type: 'button',
          class: 'el-switch-stub',
          disabled: props.disabled,
          'data-checked': props.modelValue ? 'true' : 'false',
          onClick: () => emit('update:modelValue', !props.modelValue),
        },
        props.modelValue ? '开' : '关',
      )
  },
})

const InputStub = defineComponent({
  name: 'ElInput',
  props: {
    modelValue: { type: [String, Number], default: '' },
    type: { type: String, default: 'text' },
    disabled: { type: Boolean, default: false },
    placeholder: { type: String, default: '' },
    maxlength: { type: [Number, String], default: undefined },
  },
  emits: ['update:modelValue'],
  setup(props, { emit }) {
    return () => {
      const shared = {
        value: props.modelValue,
        disabled: props.disabled,
        placeholder: props.placeholder,
        maxlength: props.maxlength,
        onInput: (event: Event) =>
          emit('update:modelValue', (event.target as HTMLInputElement).value),
      }
      if (props.type === 'textarea') {
        return h('textarea', shared)
      }
      return h('input', { ...shared, type: props.type })
    }
  },
})

const SelectStub = defineComponent({
  name: 'ElSelect',
  props: {
    modelValue: { type: [String, Number], default: '' },
    disabled: { type: Boolean, default: false },
  },
  emits: ['update:modelValue'],
  setup(props, { slots, emit }) {
    const selectRef = ref<HTMLSelectElement | null>(null)
    function syncValue(): void {
      if (selectRef.value) {
        selectRef.value.value = String(props.modelValue ?? '')
      }
    }
    onMounted(syncValue)
    watch(() => props.modelValue, syncValue, { flush: 'post' })
    return () =>
      h(
        'select',
        {
          ref: (el: unknown) => {
            selectRef.value = el as HTMLSelectElement | null
            syncValue()
          },
          disabled: props.disabled,
          value: props.modelValue,
          onChange: (event: Event) =>
            emit('update:modelValue', (event.target as HTMLSelectElement).value),
        },
        slots.default?.(),
      )
  },
})

const OptionStub = defineComponent({
  name: 'ElOption',
  props: {
    label: { type: String, default: '' },
    value: { type: [String, Number], default: '' },
  },
  setup(props) {
    return () => h('option', { value: props.value }, props.label)
  },
})

const stubs = {
  'el-button': {
    props: ['disabled', 'loading', 'type', 'size'],
    emits: ['click'],
    template:
      '<button :disabled="disabled" @click="$emit(\'click\')"><slot /></button>',
  },
  'el-alert': {
    props: ['title', 'type', 'description'],
    template: '<div class="el-alert">{{ title }} {{ description }}</div>',
  },
  'el-skeleton': { template: '<div class="el-skeleton" />' },
  'el-empty': {
    props: ['description', 'imageSize'],
    template: '<div class="el-empty">{{ description }}</div>',
  },
  'el-tag': {
    props: ['type', 'size', 'effect'],
    template: '<span class="el-tag" :data-type="type"><slot /></span>',
  },
  'el-input-number': InputNumberStub,
  'el-switch': SwitchStub,
  'el-input': InputStub,
  'el-select': SelectStub,
  'el-dialog': {
    props: ['modelValue', 'title', 'width'],
    emits: ['update:modelValue'],
    template: '<div class="el-dialog"><slot /></div>',
  },
  'el-radio-group': {
    props: ['modelValue', 'size'],
    emits: ['update:modelValue'],
    template: '<div class="el-radio-group"><slot /></div>',
  },
  'el-radio-button': {
    props: ['value'],
    template: '<button type="button" class="el-radio-button"><slot /></button>',
  },
  'el-pagination': {
    props: ['currentPage', 'pageSize', 'total'],
    template: '<div class="el-pagination" />',
  },
  'el-option': OptionStub,
}

interface PanelProps {
  config: ReturnType<typeof makeGlobalConfig> | null
  loading?: boolean
  loadError?: string
  featureDisabled?: boolean
}

function mountPanel(overrides: Partial<PanelProps> = {}) {
  const queryClient = new QueryClient({
    defaultOptions: { queries: { retry: false }, mutations: { retry: false } },
  })
  return mount(AiDispatchConfigPanel, {
    props: {
      config: makeGlobalConfig(),
      loading: false,
      loadError: '',
      featureDisabled: false,
      ...overrides,
    },
    global: { stubs, plugins: [[VueQueryPlugin, { queryClient }]] },
  })
}

async function settle(): Promise<void> {
  await flushPromises()
}

describe('AiDispatchConfigPanel', () => {
  beforeEach(() => {
    mocks.updateGlobalAiConfig.mockReset()
    mocks.updateProjectWorkspace.mockReset()
    mocks.success.mockReset()
    mocks.error.mockReset()
    mocks.warning.mockReset()
  })

  it('正常渲染只读调度与执行配置及可读格式化', () => {
    const config = makeGlobalConfig({
      executorConfig: makeExecutorRuntimeConfig({
        mode: 'REMOTE_AGENT',
        defaultNodeName: 'runner-1',
        serviceTokenConfigured: true,
        configuredNodeCount: 2,
        leaseSeconds: 60,
        heartbeatIntervalSeconds: 15,
        executorHeartbeatTimeoutSeconds: 45,
        pollIntervalMs: 3000,
        maxGlobalConcurrency: 4,
        scheduleEnabled: true,
        scheduleTickMs: 30000,
        scheduleMaxSlotsPerProject: 10,
        localMock: false,
      }),
    })
    const wrapper = mountPanel({ config })

    expect(wrapper.get('[data-test="ai-dispatch-title"]').text()).toBe('调度与执行配置')
    expect(wrapper.find('[data-test="ai-dispatch-loading"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="ai-dispatch-body"]').exists()).toBe(true)

    const mode = wrapper.get('[data-test="ai-dispatch-mode"]')
    expect(mode.text()).toBe('远程 Agent（REMOTE_AGENT）')
    expect(mode.attributes('data-mode')).toBe('REMOTE_AGENT')

    const token = wrapper.get('[data-test="ai-dispatch-service-token"]')
    expect(token.text()).toBe('已配置')
    expect(token.attributes('data-configured')).toBe('true')

    const schedule = wrapper.get('[data-test="ai-dispatch-schedule-enabled"]')
    expect(schedule.text()).toBe('已开启')
    expect(schedule.attributes('data-enabled')).toBe('true')

    expect(wrapper.get('[data-test="ai-dispatch-local-mock"]').text()).toBe('否')
    expect(wrapper.find('[data-test="ai-dispatch-local-mock-hint"]').exists()).toBe(false)

    expect(wrapper.get('[data-test="ai-dispatch-default-node"]').text()).toBe('runner-1')
    expect(wrapper.get('[data-test="ai-dispatch-configured-node-count"]').text()).toBe('2')
    expect(wrapper.get('[data-test="ai-dispatch-lease-seconds"]').text()).toBe('1 分钟（60 秒）')
    expect(wrapper.get('[data-test="ai-dispatch-heartbeat-interval"]').text()).toBe('15 秒')
    expect(wrapper.get('[data-test="ai-dispatch-heartbeat-timeout"]').text()).toBe('45 秒')
    expect(wrapper.get('[data-test="ai-dispatch-poll-interval"]').text()).toBe('3 秒（3000 ms）')
    expect(wrapper.get('[data-test="ai-dispatch-max-global-concurrency"]').text()).toBe('4')
    expect(wrapper.get('[data-test="ai-dispatch-schedule-tick"]').text()).toBe('30 秒（30000 ms）')
    expect(wrapper.get('[data-test="ai-dispatch-max-slots-per-project"]').text()).toBe('10')
  })

  it('本地模拟 / 未配置 token / 关闭调度与边界毫秒、秒格式化', () => {
    const config = makeGlobalConfig({
      executorConfig: makeExecutorRuntimeConfig({
        mode: 'LOCAL_MOCK',
        defaultNodeName: '',
        serviceTokenConfigured: false,
        configuredNodeCount: 0,
        leaseSeconds: 90,
        heartbeatIntervalSeconds: 45,
        executorHeartbeatTimeoutSeconds: 0,
        pollIntervalMs: 500,
        maxGlobalConcurrency: 1,
        scheduleEnabled: false,
        scheduleTickMs: 1500,
        scheduleMaxSlotsPerProject: 3,
        localMock: true,
      }),
    })
    const wrapper = mountPanel({ config })

    expect(wrapper.get('[data-test="ai-dispatch-mode"]').text()).toBe('本地模拟（LOCAL_MOCK）')
    expect(wrapper.get('[data-test="ai-dispatch-default-node"]').text()).toBe('—')

    const token = wrapper.get('[data-test="ai-dispatch-service-token"]')
    expect(token.text()).toBe('未配置')
    expect(token.attributes('data-configured')).toBe('false')

    const schedule = wrapper.get('[data-test="ai-dispatch-schedule-enabled"]')
    expect(schedule.text()).toBe('未开启')
    expect(schedule.attributes('data-enabled')).toBe('false')

    const localMock = wrapper.get('[data-test="ai-dispatch-local-mock"]')
    expect(localMock.text()).toBe('是')
    expect(localMock.attributes('data-local-mock')).toBe('true')
    expect(wrapper.get('[data-test="ai-dispatch-local-mock-hint"]').text()).toContain(
      '当前为本地模拟模式',
    )

    expect(wrapper.get('[data-test="ai-dispatch-lease-seconds"]').text()).toBe(
      '1 分 30 秒（90 秒）',
    )
    expect(wrapper.get('[data-test="ai-dispatch-heartbeat-interval"]').text()).toBe('45 秒')
    expect(wrapper.get('[data-test="ai-dispatch-heartbeat-timeout"]').text()).toBe('0 秒')
    expect(wrapper.get('[data-test="ai-dispatch-poll-interval"]').text()).toBe('500 ms')
    expect(wrapper.get('[data-test="ai-dispatch-schedule-tick"]').text()).toBe(
      '1.5 秒（1500 ms）',
    )
  })

  it('未知执行器模式保留原始值展示', () => {
    const config = makeGlobalConfig({
      executorConfig: makeExecutorRuntimeConfig({ mode: 'CUSTOM_RUNNER' }),
    })
    const wrapper = mountPanel({ config })
    expect(wrapper.get('[data-test="ai-dispatch-mode"]').text()).toBe('CUSTOM_RUNNER')
    expect(wrapper.get('[data-test="ai-dispatch-mode"]').attributes('data-mode')).toBe(
      'CUSTOM_RUNNER',
    )
  })

  it('加载中展示骨架并禁用刷新按钮', () => {
    const wrapper = mountPanel({ config: null, loading: true })
    expect(wrapper.find('[data-test="ai-dispatch-loading"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="ai-dispatch-body"]').exists()).toBe(false)
    expect(wrapper.get('[data-test="ai-dispatch-reload"]').attributes('disabled')).toBeDefined()
  })

  it('功能未启用时展示占位，不渲染配置内容', () => {
    const wrapper = mountPanel({ featureDisabled: true })
    expect(wrapper.get('[data-test="ai-dispatch-feature-disabled"]').text()).toContain(
      'AI 自动化功能未启用',
    )
    expect(wrapper.find('[data-test="ai-dispatch-body"]').exists()).toBe(false)
  })

  it('加载失败展示错误与重试，并触发 retry', async () => {
    const wrapper = mountPanel({ config: null, loadError: '调度配置加载失败' })
    expect(wrapper.get('[data-test="ai-dispatch-load-error"]').text()).toContain(
      '调度配置加载失败',
    )
    await wrapper.get('[data-test="ai-dispatch-retry"]').trigger('click')
    expect(wrapper.emitted('retry')).toHaveLength(1)

    await wrapper.get('[data-test="ai-dispatch-reload"]').trigger('click')
    expect(wrapper.emitted('retry')).toHaveLength(2)
  })

  it('config 为空时展示空态', () => {
    const wrapper = mountPanel({ config: null })
    expect(wrapper.get('[data-test="ai-dispatch-empty"]').text()).toContain('暂无调度与执行配置')
    expect(wrapper.find('[data-test="ai-dispatch-body"]').exists()).toBe(false)
  })

  it('管理员可见可编辑表单，表单初始值来自 executorConfig 且包含全部 8 个运行时字段', () => {
    const config = makeGlobalConfig({
      executorConfig: makeExecutorRuntimeConfig({
        leaseSeconds: 90,
        heartbeatIntervalSeconds: 20,
        executorHeartbeatTimeoutSeconds: 50,
        pollIntervalMs: 3000,
        maxGlobalConcurrency: 4,
        scheduleEnabled: false,
        scheduleTickMs: 5000,
        scheduleMaxSlotsPerProject: 3,
      }),
    })
    const wrapper = mountPanel({ config })

    expect(wrapper.find('[data-test="ai-dispatch-readonly"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="ai-dispatch-edit-form"]').exists()).toBe(true)
    expect(
      (wrapper.get('[data-test="ai-dispatch-input-lease-seconds"]').element as HTMLInputElement)
        .value,
    ).toBe('90')
    expect(
      (wrapper.get('[data-test="ai-dispatch-input-heartbeat-interval"]').element as HTMLInputElement)
        .value,
    ).toBe('20')
    expect(
      (
        wrapper.get('[data-test="ai-dispatch-input-heartbeat-timeout"]')
          .element as HTMLInputElement
      ).value,
    ).toBe('50')
    expect(
      (wrapper.get('[data-test="ai-dispatch-input-poll-interval"]').element as HTMLInputElement)
        .value,
    ).toBe('3000')
    expect(
      (
        wrapper.get('[data-test="ai-dispatch-input-max-global-concurrency"]')
          .element as HTMLInputElement
      ).value,
    ).toBe('4')
    expect(
      (wrapper.get('[data-test="ai-dispatch-input-schedule-tick"]').element as HTMLInputElement)
        .value,
    ).toBe('5000')
    expect(
      (
        wrapper.get('[data-test="ai-dispatch-input-max-slots-per-project"]')
          .element as HTMLInputElement
      ).value,
    ).toBe('3')
    expect(
      wrapper.get('[data-test="ai-dispatch-input-schedule-enabled"]').attributes('data-checked'),
    ).toBe('false')
    expect(wrapper.get('[data-test="ai-dispatch-save"]').attributes('disabled')).toBeUndefined()
  })

  it('非管理员或服务端 editable=false 仅只读展示，不渲染编辑表单且保存按钮禁用', async () => {
    const nonAdmin = mountPanel({
      config: makeGlobalConfig({ editable: false }),
    })
    expect(nonAdmin.find('[data-test="ai-dispatch-readonly"]').exists()).toBe(true)
    expect(nonAdmin.find('[data-test="ai-dispatch-edit-form"]').exists()).toBe(false)
    expect(nonAdmin.find('[data-test="ai-dispatch-mode-select"]').exists()).toBe(false)
    expect(nonAdmin.find('[data-test="ai-node-manager"]').exists()).toBe(false)
    expect(nonAdmin.find('[data-test="ai-dispatch-goto-agents"]').exists()).toBe(true)
    expect(nonAdmin.find('[data-test="ai-workspace-edit"]').exists()).toBe(false)
    expect(nonAdmin.get('[data-test="ai-dispatch-save"]').attributes('disabled')).toBeDefined()
    expect(nonAdmin.get('[data-test="ai-dispatch-reset"]').attributes('disabled')).toBeDefined()

    await nonAdmin.get('[data-test="ai-dispatch-goto-agents"]').trigger('click')
    expect(nonAdmin.emitted('open-agents')).toHaveLength(1)

    const serverReadonly = mountPanel({
      config: makeGlobalConfig({
        editable: true,
        executorConfig: makeExecutorRuntimeConfig({ editable: false }),
      }),
    })
    expect(serverReadonly.find('[data-test="ai-dispatch-readonly"]').exists()).toBe(true)
    expect(serverReadonly.find('[data-test="ai-dispatch-edit-form"]').exists()).toBe(false)
    expect(serverReadonly.find('[data-test="ai-node-manager"]').exists()).toBe(false)
    expect(serverReadonly.find('[data-test="ai-dispatch-goto-agents"]').exists()).toBe(true)
  })

  it('保存：提交仅 8 个运行时字段、带当前 version，成功提示并 emit saved 且回填表单', async () => {
    const config = makeGlobalConfig({
      version: '7',
      executorConfig: makeExecutorRuntimeConfig({
        leaseSeconds: 60,
        heartbeatIntervalSeconds: 15,
        executorHeartbeatTimeoutSeconds: 45,
        pollIntervalMs: 3000,
        maxGlobalConcurrency: 4,
        scheduleEnabled: true,
        scheduleTickMs: 30000,
        scheduleMaxSlotsPerProject: 10,
      }),
    })
    const saved: AiGlobalConfig = makeGlobalConfig({
      version: '8',
      executorConfig: makeExecutorRuntimeConfig({
        leaseSeconds: 120,
        heartbeatIntervalSeconds: 20,
        executorHeartbeatTimeoutSeconds: 60,
        pollIntervalMs: 1500,
        maxGlobalConcurrency: 6,
        scheduleEnabled: false,
        scheduleTickMs: 2500,
        scheduleMaxSlotsPerProject: 5,
      }),
    })
    mocks.updateGlobalAiConfig.mockResolvedValueOnce(saved)
    const wrapper = mountPanel({ config })

    await wrapper.get('[data-test="ai-dispatch-input-lease-seconds"]').setValue('120')
    await wrapper.get('[data-test="ai-dispatch-input-heartbeat-interval"]').setValue('20')
    await wrapper.get('[data-test="ai-dispatch-input-heartbeat-timeout"]').setValue('60')
    await wrapper.get('[data-test="ai-dispatch-input-poll-interval"]').setValue('1500')
    await wrapper.get('[data-test="ai-dispatch-input-max-global-concurrency"]').setValue('6')
    await wrapper.get('[data-test="ai-dispatch-input-schedule-tick"]').setValue('2500')
    await wrapper.get('[data-test="ai-dispatch-input-max-slots-per-project"]').setValue('5')
    await wrapper.get('[data-test="ai-dispatch-input-schedule-enabled"]').trigger('click')

    await wrapper.get('[data-test="ai-dispatch-save"]').trigger('click')
    await settle()

    expect(mocks.updateGlobalAiConfig).toHaveBeenCalledTimes(1)
    expect(mocks.updateGlobalAiConfig).toHaveBeenCalledWith('7', {
      executorMode: 'REMOTE_AGENT',
      leaseSeconds: 120,
      heartbeatIntervalSeconds: 20,
      executorHeartbeatTimeoutSeconds: 60,
      pollIntervalMs: 1500,
      maxGlobalConcurrency: 6,
      scheduleEnabled: false,
      scheduleTickMs: 2500,
      scheduleMaxSlotsPerProject: 5,
    })
    expect(mocks.success).toHaveBeenCalledWith('调度与执行配置已保存')
    expect(wrapper.emitted('saved')).toHaveLength(1)
    expect(wrapper.emitted('saved')?.[0]?.[0]).toEqual(saved)

    // 表单回填为服务端返回值
    expect(
      (wrapper.get('[data-test="ai-dispatch-input-lease-seconds"]').element as HTMLInputElement)
        .value,
    ).toBe('120')
    expect(wrapper.find('[data-test="ai-dispatch-save-error"]').exists()).toBe(false)
  })

  it('校验失败阻止保存并展示错误；修改后重置恢复服务端值', async () => {
    const config = makeGlobalConfig({
      executorConfig: makeExecutorRuntimeConfig({ leaseSeconds: 60 }),
    })
    const wrapper = mountPanel({ config })

    await wrapper.get('[data-test="ai-dispatch-input-lease-seconds"]').setValue('4')
    await wrapper.get('[data-test="ai-dispatch-save"]').trigger('click')
    await settle()

    expect(mocks.updateGlobalAiConfig).not.toHaveBeenCalled()
    expect(wrapper.get('[data-test="ai-dispatch-save-error"]').text()).toContain('租约时长')
    expect(wrapper.get('[data-test="ai-dispatch-save-error"]').text()).toContain('需在 5–3600')

    await wrapper.get('[data-test="ai-dispatch-reset-form"]').trigger('click')
    expect(
      (wrapper.get('[data-test="ai-dispatch-input-lease-seconds"]').element as HTMLInputElement)
        .value,
    ).toBe('60')
    expect(wrapper.find('[data-test="ai-dispatch-save-error"]').exists()).toBe(false)

    await wrapper.get('[data-test="ai-dispatch-input-poll-interval"]').setValue('1000')
    await wrapper.get('[data-test="ai-dispatch-reset"]').trigger('click')
    expect(
      (wrapper.get('[data-test="ai-dispatch-input-poll-interval"]').element as HTMLInputElement)
        .value,
    ).toBe('3000')
  })

  it('保存冲突 7010：展示冲突提示并保留表单，刷新按钮触发 retry 并清空提示', async () => {
    const config = makeGlobalConfig({
      version: '5',
      executorConfig: makeExecutorRuntimeConfig({ pollIntervalMs: 3000 }),
    })
    mocks.updateGlobalAiConfig.mockRejectedValueOnce(
      new ApiError({
        code: 7010,
        message: '版本冲突',
        details: { currentVersion: '9', expectedVersion: '5' },
      }),
    )
    const wrapper = mountPanel({ config })

    await wrapper.get('[data-test="ai-dispatch-input-poll-interval"]').setValue('2500')
    await wrapper.get('[data-test="ai-dispatch-save-form"]').trigger('click')
    await settle()

    expect(wrapper.get('[data-test="ai-dispatch-conflict"]').text()).toContain(
      '当前版本 9，你基于版本 5 编辑',
    )
    expect(
      (wrapper.get('[data-test="ai-dispatch-input-poll-interval"]').element as HTMLInputElement)
        .value,
    ).toBe('2500')
    expect(mocks.success).not.toHaveBeenCalled()
    expect(wrapper.emitted('saved')).toBeUndefined()

    await wrapper.get('[data-test="ai-dispatch-refresh"]').trigger('click')
    expect(wrapper.emitted('retry')).toHaveLength(1)
    expect(wrapper.find('[data-test="ai-dispatch-conflict"]').exists()).toBe(false)
  })

  it('保存返回 7001 时降级为功能未启用占位', async () => {
    mocks.updateGlobalAiConfig.mockRejectedValueOnce(
      new ApiError({ code: 7001, message: 'feature disabled' }),
    )
    const wrapper = mountPanel()

    await wrapper.get('[data-test="ai-dispatch-save"]').trigger('click')
    await settle()

    expect(wrapper.find('[data-test="ai-dispatch-feature-disabled"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="ai-dispatch-body"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="ai-dispatch-save-error"]').exists()).toBe(false)
  })

  it('保存普通失败展示内联错误，不 emit saved', async () => {
    mocks.updateGlobalAiConfig.mockRejectedValueOnce(
      new ApiError({ code: 5000, message: '调度配置保存失败' }),
    )
    const wrapper = mountPanel()

    await wrapper.get('[data-test="ai-dispatch-save"]').trigger('click')
    await settle()

    expect(wrapper.get('[data-test="ai-dispatch-save-error"]').text()).toContain('调度配置保存失败')
    expect(wrapper.emitted('saved')).toBeUndefined()
    expect(mocks.success).not.toHaveBeenCalled()
  })

  it('执行模式 select 初始来自执行器配置，切换后随运行时字段一并保存', async () => {
    const config = makeGlobalConfig({
      version: '7',
      executorConfig: makeExecutorRuntimeConfig({ mode: 'REMOTE_AGENT' }),
    })
    const saved: AiGlobalConfig = makeGlobalConfig({
      version: '8',
      executorConfig: makeExecutorRuntimeConfig({ mode: 'LOCAL_MOCK', localMock: true }),
    })
    mocks.updateGlobalAiConfig.mockResolvedValueOnce(saved)
    const wrapper = mountPanel({ config })

    const select = wrapper.get('[data-test="ai-dispatch-mode-select"]')
    expect(select.element).toHaveProperty('value', 'REMOTE_AGENT')
    expect(select.findAll('option')).toHaveLength(2)

    await select.setValue('LOCAL_MOCK')
    await wrapper.get('[data-test="ai-dispatch-save"]').trigger('click')
    await settle()

    expect(mocks.updateGlobalAiConfig).toHaveBeenCalledWith('7', {
      executorMode: 'LOCAL_MOCK',
      leaseSeconds: 60,
      heartbeatIntervalSeconds: 15,
      executorHeartbeatTimeoutSeconds: 45,
      pollIntervalMs: 3000,
      maxGlobalConcurrency: 4,
      scheduleEnabled: true,
      scheduleTickMs: 30000,
      scheduleMaxSlotsPerProject: 10,
    })
    expect(mocks.success).toHaveBeenCalledWith('调度与执行配置已保存')
    expect(wrapper.emitted('saved')).toHaveLength(1)
    expect(wrapper.get('[data-test="ai-dispatch-mode-select"]').element).toHaveProperty(
      'value',
      'LOCAL_MOCK',
    )
  })

  it('不再重复渲染节点管理与接入码面板，提供前往 Agent 池的跳转入口并触发 open-agents', async () => {
    for (const modeCase of [
      { mode: 'REMOTE_AGENT', localMock: false, configuredNodeCount: 2 },
      { mode: 'LOCAL_MOCK', localMock: true, configuredNodeCount: 3 },
    ]) {
      const config = makeGlobalConfig({
        executorConfig: makeExecutorRuntimeConfig(modeCase),
      })
      const wrapper = mountPanel({ config })

      expect(wrapper.get('[data-test="ai-dispatch-mode"]').attributes('data-mode')).toBe(
        modeCase.mode,
      )
      expect(wrapper.find('[data-test="ai-dispatch-nodes-section"]').exists()).toBe(false)
      expect(wrapper.find('[data-test="ai-node-manager"]').exists()).toBe(false)
      expect(wrapper.find('[data-test="ai-node-manager-row"]').exists()).toBe(false)
      expect(wrapper.find('[data-test="ai-node-enroll-open"]').exists()).toBe(false)
      expect(wrapper.find('[data-test="ai-node-enroll-records-open"]').exists()).toBe(false)

      const entry = wrapper.get('[data-test="ai-dispatch-agent-pool-entry"]')
      expect(entry.text()).toContain(`当前已配置 ${modeCase.configuredNodeCount} 个节点`)
      expect(entry.text()).toContain('强制下线')
      expect(entry.text()).not.toMatch(/强制上线|上\/下线/)
      const button = wrapper.get('[data-test="ai-dispatch-goto-agents"]')
      expect(button.text()).toContain('前往 Agent 池管理节点')

      await button.trigger('click')
      expect(wrapper.emitted('open-agents')).toHaveLength(1)
    }
  })

  it('项目工作空间列表展示项目信息、仓库关联与映射完整性状态', () => {
    const config = makeGlobalConfig({
      projectWorkspaces: [
        makeProjectWorkspace(),
        makeProjectWorkspace({
          projectId: '2',
          projectKey: 'NAV',
          projectName: '导航站',
          name: '导航站工作空间',
          workspacePath: '',
          repositoryUrl: '',
          gitlabProjectId: '',
          defaultBranch: '',
          previewUrlTemplate: '',
          hasRepositoryLink: false,
          hasPreviewTemplate: false,
          repositoryMappingComplete: false,
          updatedByName: null,
          updatedAt: null,
        }),
      ],
    })
    const wrapper = mountPanel({ config })

    expect(wrapper.find('[data-test="ai-dispatch-workspace-section"]').exists()).toBe(true)
    expect(wrapper.get('[data-test="ai-dispatch-workspace-hint"]').text()).toContain(
      '代码仓库地址与 GitLab 项目标识必须成对填写',
    )
    const rows = wrapper.findAll('[data-test="ai-workspace-row"]')
    expect(rows).toHaveLength(2)

    const pay = rows[0]!
    expect(pay.attributes('data-project-key')).toBe('PAY')
    expect(pay.text()).toContain('支付网关')
    expect(pay.text()).toContain('支付网关主工作空间')
    expect(pay.get('[data-test="ai-workspace-path"]').text()).toBe('/opt/steadtrack/workspace/pay')
    expect(pay.get('[data-test="ai-workspace-repository-url"]').text()).toBe(
      'https://git.example.com/team/repo.git',
    )
    expect(pay.get('[data-test="ai-workspace-gitlab-project-id"]').text()).toBe('12345')
    expect(pay.get('[data-test="ai-workspace-default-branch"]').text()).toBe('main')
    expect(pay.get('[data-test="ai-workspace-preview-template"]').text()).toBe(
      'https://preview.example.com/{itemKey}',
    )
    expect(pay.get('[data-test="ai-workspace-updated-at"]').text()).toContain('张三')
    expect(pay.get('[data-test="ai-workspace-repository-status"]').attributes('data-linked')).toBe(
      'true',
    )
    expect(pay.get('[data-test="ai-workspace-repository-status"]').text()).toBe('已关联')
    expect(pay.find('[data-test="ai-workspace-mapping-incomplete"]').exists()).toBe(false)
    expect(pay.find('[data-test="ai-workspace-mapping-warning"]').exists()).toBe(false)

    const nav = rows[1]!
    expect(nav.attributes('data-project-key')).toBe('NAV')
    expect(nav.get('[data-test="ai-workspace-path"]').text()).toBe('—')
    expect(nav.get('[data-test="ai-workspace-updated-at"]').text()).toBe('—')
    expect(nav.get('[data-test="ai-workspace-repository-status"]').attributes('data-linked')).toBe(
      'false',
    )
    expect(nav.get('[data-test="ai-workspace-repository-status"]').text()).toBe('未关联')
    expect(nav.find('[data-test="ai-workspace-mapping-incomplete"]').exists()).toBe(true)
    expect(nav.get('[data-test="ai-workspace-mapping-warning"]').text()).toContain('仓库映射未完整')
  })

  it('项目工作空间为空时展示空态', () => {
    const wrapper = mountPanel({ config: makeGlobalConfig({ projectWorkspaces: undefined }) })
    expect(wrapper.get('[data-test="ai-workspace-empty"]').text()).toContain('暂无项目工作空间配置')
    expect(wrapper.findAll('[data-test="ai-workspace-row"]')).toHaveLength(0)
  })

  it('管理员编辑项目工作空间：校验、调用 API、成功提示并 emit retry', async () => {
    const config = makeGlobalConfig({ projectWorkspaces: [makeProjectWorkspace()] })
    const saved = makeProjectWorkspace({
      name: '支付网关新工作空间',
      workspacePath: '/srv/workspace/pay',
      repositoryUrl: '',
      gitlabProjectId: '',
      defaultBranch: 'develop',
      previewUrlTemplate: '',
      hasRepositoryLink: false,
      hasPreviewTemplate: false,
      repositoryMappingComplete: false,
      version: '3',
    })
    mocks.updateProjectWorkspace.mockResolvedValueOnce(saved)
    const wrapper = mountPanel({ config })

    await wrapper.get('[data-test="ai-workspace-edit"]').trigger('click')
    const editor = wrapper.get('[data-test="ai-workspace-editor"]')
    expect(editor.text()).toContain('编辑项目工作空间 · PAY')
    expect(wrapper.get('[data-test="ai-workspace-input-name"]').element).toHaveProperty(
      'value',
      '支付网关主工作空间',
    )

    await wrapper.get('[data-test="ai-workspace-input-name"]').setValue('')
    await wrapper.get('[data-test="ai-workspace-save"]').trigger('click')
    await settle()
    expect(mocks.updateProjectWorkspace).not.toHaveBeenCalled()
    expect(wrapper.get('[data-test="ai-workspace-form-error"]').text()).toContain(
      '请输入工作空间名称',
    )

    await wrapper.get('[data-test="ai-workspace-input-name"]').setValue('  支付网关新工作空间  ')
    await wrapper.get('[data-test="ai-workspace-input-workspace-path"]').setValue('/srv/workspace/pay')
    await wrapper.get('[data-test="ai-workspace-input-repository-url"]').setValue('')
    await wrapper.get('[data-test="ai-workspace-input-gitlab-project-id"]').setValue('')
    await wrapper.get('[data-test="ai-workspace-input-default-branch"]').setValue('develop')
    await wrapper.get('[data-test="ai-workspace-input-preview-template"]').setValue('')
    await wrapper.get('[data-test="ai-workspace-save"]').trigger('click')
    await settle()

    expect(mocks.updateProjectWorkspace).toHaveBeenCalledWith('PAY', '2', {
      name: '支付网关新工作空间',
      workspacePath: '/srv/workspace/pay',
      repositoryUrl: '',
      gitlabProjectId: '',
      defaultBranch: 'develop',
      previewUrlTemplate: '',
    })
    expect(mocks.success).toHaveBeenCalledWith('项目工作空间配置已保存')
    expect(wrapper.emitted('retry')).toHaveLength(1)
    expect(wrapper.find('[data-test="ai-workspace-editor"]').exists()).toBe(false)
    const row = wrapper.get('[data-test="ai-workspace-row"][data-project-key="PAY"]')
    expect(row.text()).toContain('支付网关新工作空间')
    expect(row.get('[data-test="ai-workspace-path"]').text()).toBe('/srv/workspace/pay')
    expect(row.find('[data-test="ai-workspace-mapping-incomplete"]').exists()).toBe(true)
  })

  it('项目工作空间保存 7010 冲突保留表单并可刷新，7001 降级为功能未启用', async () => {
    const config = makeGlobalConfig({ projectWorkspaces: [makeProjectWorkspace()] })
    mocks.updateProjectWorkspace.mockRejectedValueOnce(
      new ApiError({
        code: 7010,
        message: '版本冲突',
        details: { currentVersion: '5', expectedVersion: '2' },
      }),
    )
    const wrapper = mountPanel({ config })

    await wrapper.get('[data-test="ai-workspace-edit"]').trigger('click')
    await wrapper.get('[data-test="ai-workspace-input-name"]').setValue('本地编辑名称')
    await wrapper.get('[data-test="ai-workspace-save"]').trigger('click')
    await settle()

    expect(wrapper.get('[data-test="ai-workspace-conflict"]').text()).toContain(
      '当前版本 5，你基于版本 2 编辑',
    )
    expect(wrapper.get('[data-test="ai-workspace-input-name"]').element).toHaveProperty(
      'value',
      '本地编辑名称',
    )
    await wrapper.get('[data-test="ai-workspace-refresh"]').trigger('click')
    expect(wrapper.emitted('retry')).toHaveLength(1)
    expect(wrapper.find('[data-test="ai-workspace-conflict"]').exists()).toBe(false)

    mocks.updateProjectWorkspace.mockRejectedValueOnce(
      new ApiError({ code: 7001, message: 'feature disabled' }),
    )
    await wrapper.get('[data-test="ai-workspace-save"]').trigger('click')
    await settle()
    expect(wrapper.find('[data-test="ai-dispatch-feature-disabled"]').exists()).toBe(true)
  })

  it('项目工作空间普通保存失败展示内联错误', async () => {
    const config = makeGlobalConfig({ projectWorkspaces: [makeProjectWorkspace()] })
    mocks.updateProjectWorkspace.mockRejectedValueOnce(
      new ApiError({ code: 5000, message: '工作空间保存失败' }),
    )
    const wrapper = mountPanel({ config })

    await wrapper.get('[data-test="ai-workspace-edit"]').trigger('click')
    await wrapper.get('[data-test="ai-workspace-save"]').trigger('click')
    await settle()

    expect(wrapper.get('[data-test="ai-workspace-save-error"]').text()).toContain(
      '工作空间保存失败',
    )
    expect(wrapper.emitted('retry')).toBeUndefined()
  })
  it('左侧导航点击切换右侧视图面板，只读模式默认选中当前生效值', async () => {
    const editableWrapper = mountPanel({ config: makeGlobalConfig() })
    expect(
      (editableWrapper.get('[data-test="ai-dispatch-presets"]').element as HTMLElement).style
        .display,
    ).toBe('')
    expect(
      (editableWrapper.get('[data-test="ai-dispatch-workspace-section"]').element as HTMLElement)
        .style.display,
    ).toBe('none')

    await editableWrapper.get('[data-test="ai-dispatch-nav-dispatch-ws"]').trigger('click')
    expect(
      (editableWrapper.get('[data-test="ai-dispatch-presets"]').element as HTMLElement).style
        .display,
    ).toBe('none')
    expect(
      (editableWrapper.get('[data-test="ai-dispatch-workspace-section"]').element as HTMLElement)
        .style.display,
    ).toBe('')
    expect(
      editableWrapper.get('[data-test="ai-dispatch-nav-dispatch-ws"]').attributes('aria-selected'),
    ).toBe('true')

    const readonlyWrapper = mountPanel({ config: makeGlobalConfig({ editable: false }) })
    expect(
      readonlyWrapper.get('[data-test="ai-dispatch-nav-dispatch-summary"]').attributes('aria-selected'),
    ).toBe('true')
    expect(
      (readonlyWrapper.get('#dispatch-summary').element as HTMLElement).style.display,
    ).toBe('')
    expect(
      (readonlyWrapper.get('[data-test="ai-dispatch-workspace-section"]').element as HTMLElement)
        .style.display,
    ).toBe('none')
  })
})
