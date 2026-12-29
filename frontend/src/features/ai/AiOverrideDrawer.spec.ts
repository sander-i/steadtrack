// SPDX-License-Identifier: MIT
import { beforeEach, describe, expect, it, vi } from 'vitest'
/* eslint-disable vue/one-component-per-file -- 测试用的 Element Plus 最小 stub */
import { flushPromises, mount } from '@vue/test-utils'
import { defineComponent, h, nextTick } from 'vue'
import { ApiError } from '@/api/types'
import type { AiItemConfig } from '@/api/ai'
import { makeEffective, makeItemConfig, makeItemOverride } from './aiTestFixtures'

const mocks = vi.hoisted(() => ({
  updateItemAiConfig: vi.fn(),
  success: vi.fn(),
}))

vi.mock('@/api/ai', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@/api/ai')>()
  return {
    ...actual,
    updateItemAiConfig: mocks.updateItemAiConfig,
  }
})

vi.mock('element-plus', async () => {
  const actual = await vi.importActual<typeof import('element-plus')>('element-plus')
  return {
    ...actual,
    ElMessage: { success: mocks.success, error: vi.fn(), warning: vi.fn() },
  }
})

import AiOverrideDrawer from './AiOverrideDrawer.vue'

const DrawerStub = defineComponent({
  name: 'ElDrawer',
  props: {
    modelValue: { type: Boolean, default: false },
    title: { type: String, default: '' },
  },
  emits: ['update:modelValue'],
  setup(props, { slots }) {
    return () =>
      props.modelValue
        ? h('div', { class: 'el-drawer' }, [slots.default?.(), slots.footer?.()])
        : null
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
          onChange: (event: Event) => {
            const value = (event.target as HTMLSelectElement).value
            emit('update:modelValue', value)
            emit('change', value)
          },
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
  'el-drawer': DrawerStub,
  'el-select': SelectStub,
  'el-option': OptionStub,
  'el-button': {
    props: ['disabled', 'loading', 'type', 'size', 'plain'],
    emits: ['click'],
    template: '<button :disabled="disabled" @click="$emit(\'click\')"><slot /></button>',
  },
  'el-alert': {
    props: ['title', 'type', 'description'],
    template: '<div class="el-alert">{{ title }} {{ description }}</div>',
  },
}

function overrideConfig(overrides: Partial<AiItemConfig> = {}): AiItemConfig {
  return makeItemConfig({
    version: '7',
    projectVersion: '3',
    effective: makeEffective({ source: 'ITEM_OVERRIDE' }),
    itemOverride: makeItemOverride({
      hasOverride: true,
      enabled: true,
      stages: { CODING: 'DISABLED' },
      reason: '试点',
      version: '7',
    }),
    ...overrides,
  })
}

function mountDrawer(config: AiItemConfig = overrideConfig(), props: Record<string, unknown> = {}) {
  return mount(AiOverrideDrawer, {
    props: { modelValue: true, itemKey: 'PAY-12', config, ...props },
    global: { stubs },
  })
}

describe('AiOverrideDrawer', () => {
  beforeEach(() => {
    mocks.updateItemAiConfig.mockReset()
    mocks.success.mockReset()
    mocks.updateItemAiConfig.mockResolvedValue(overrideConfig())
  })

  it('打开时按已有需求级覆盖初始化三态、阶段与原因并展示预览', async () => {
    const wrapper = mountDrawer()
    await nextTick()

    expect(wrapper.find('[data-test="ai-override-drawer"]').exists()).toBe(true)
    expect((wrapper.find('[data-test="ai-override-enabled"]').element as HTMLSelectElement).value).toBe(
      'ENABLED',
    )
    expect((wrapper.find('[data-test="ai-override-stage-CODING"]').element as HTMLSelectElement).value).toBe(
      'DISABLED',
    )
    expect((wrapper.find('[data-test="ai-override-stage-TESTING"]').element as HTMLSelectElement).value).toBe(
      'INHERIT',
    )
    expect(wrapper.find('[data-test="ai-override-stage-row"]').exists()).toBe(true)
    expect(wrapper.findAll('[data-test="ai-override-stage-row"]')).toHaveLength(4)
    expect((wrapper.find('[data-test="ai-override-reason"]').element as HTMLTextAreaElement).value).toBe(
      '试点',
    )
    expect(wrapper.find('[data-test="ai-override-preview"]').text()).toContain('总开关 启用')
    expect(wrapper.find('[data-test="ai-override-preview"]').text()).toContain('AI 开发禁用')
    expect(wrapper.find('[data-test="ai-override-drawer"]').text()).toContain('当前生效来源：需求级覆盖')
    expect(wrapper.find('[data-test="ai-override-drawer"]').text()).toContain('需求覆盖版本：7')
  })

  it('保存时按三态生成 payload，使用需求覆盖版本作为 If-Match 并通知父组件', async () => {
    const saved = overrideConfig({
      version: '8',
      itemOverride: makeItemOverride({
        hasOverride: true,
        enabled: false,
        stages: { TESTING: 'ENABLED', ACCEPTANCE: 'DISABLED' },
        reason: '新的原因',
        version: '8',
      }),
      effective: makeEffective({ source: 'ITEM_OVERRIDE', enabled: false }),
    })
    mocks.updateItemAiConfig.mockResolvedValueOnce(saved)
    const wrapper = mountDrawer()
    await nextTick()

    await wrapper.find('[data-test="ai-override-enabled"]').setValue('DISABLED')
    await wrapper.find('[data-test="ai-override-stage-CODING"]').setValue('INHERIT')
    await wrapper.find('[data-test="ai-override-stage-TESTING"]').setValue('ENABLED')
    await wrapper.find('[data-test="ai-override-stage-ACCEPTANCE"]').setValue('DISABLED')
    await wrapper.find('[data-test="ai-override-reason"]').setValue('  新的原因  ')
    await nextTick()

    const preview = wrapper.find('[data-test="ai-override-preview"]').text()
    expect(preview).toContain('总开关 禁用')
    expect(preview).toContain('AI 测试启用、AI 验收禁用')
    expect(preview).not.toContain('AI 开发')

    await wrapper.find('[data-test="ai-override-save"]').trigger('click')
    await flushPromises()

    expect(mocks.updateItemAiConfig).toHaveBeenCalledWith('PAY-12', '7', {
      enabled: false,
      stages: { TESTING: 'ENABLED', ACCEPTANCE: 'DISABLED' },
      reason: '新的原因',
    })
    expect(mocks.success).toHaveBeenCalledWith('需求级 AI 自动化覆盖已保存')
    expect(wrapper.emitted('updated')?.[0]?.[0]).toEqual(saved)
    expect(wrapper.emitted('update:modelValue')?.at(-1)).toEqual([false])
  })

  it('启用 / 继承 / 空原因的正确 payload 与预览', async () => {
    const config = makeItemConfig({
      version: '2',
      projectVersion: '4',
      itemOverride: makeItemOverride({ hasOverride: false, version: '2' }),
    })
    const wrapper = mountDrawer(config)
    await nextTick()

    expect((wrapper.find('[data-test="ai-override-enabled"]').element as HTMLSelectElement).value).toBe(
      'INHERIT',
    )
    expect(wrapper.find('[data-test="ai-override-preview"]').text()).toContain(
      '阶段全部继承项目默认',
    )

    await wrapper.find('[data-test="ai-override-enabled"]').setValue('ENABLED')
    await wrapper.find('[data-test="ai-override-reason"]').setValue('   ')
    await nextTick()
    expect(wrapper.find('[data-test="ai-override-preview"]').text()).toContain('总开关 启用')

    await wrapper.find('[data-test="ai-override-save"]').trigger('click')
    await flushPromises()
    expect(mocks.updateItemAiConfig).toHaveBeenCalledWith('PAY-12', '2', {
      enabled: true,
      stages: {},
      reason: null,
    })
  })

  it('覆盖原因超过 500 字时不提交并提示', async () => {
    const wrapper = mountDrawer()
    await nextTick()
    await wrapper.find('[data-test="ai-override-reason"]').setValue('x'.repeat(501))
    await wrapper.find('[data-test="ai-override-save"]').trigger('click')
    await nextTick()

    expect(wrapper.find('[data-test="ai-override-error"]').text()).toBe('覆盖原因不能超过 500 字')
    expect(mocks.updateItemAiConfig).not.toHaveBeenCalled()
  })

  it('7010 冲突：保留输入并提示刷新；刷新后新版本到达重置为服务端值', async () => {
    mocks.updateItemAiConfig.mockRejectedValueOnce(
      new ApiError({
        code: 7010,
        message: 'conflict',
        details: { currentVersion: '9', expectedVersion: '7' },
      }),
    )
    const wrapper = mountDrawer()
    await nextTick()

    await wrapper.find('[data-test="ai-override-enabled"]').setValue('DISABLED')
    await wrapper.find('[data-test="ai-override-stage-TESTING"]').setValue('ENABLED')
    await wrapper.find('[data-test="ai-override-reason"]').setValue('本地修改')
    await wrapper.find('[data-test="ai-override-save"]').trigger('click')
    await flushPromises()

    expect(wrapper.find('[data-test="ai-override-conflict"]').text()).toContain(
      'AI 配置已被他人修改（当前版本 9，你基于版本 7 编辑），请刷新后重新编辑。',
    )
    expect(
      (wrapper.find('[data-test="ai-override-enabled"]').element as HTMLSelectElement).value,
    ).toBe('DISABLED')
    expect(
      (wrapper.find('[data-test="ai-override-reason"]').element as HTMLTextAreaElement).value,
    ).toBe('本地修改')
    expect(wrapper.find('[data-test="ai-override-error"]').exists()).toBe(false)

    await wrapper.find('[data-test="ai-override-reload"]').trigger('click')
    await nextTick()
    expect(wrapper.emitted('reload')).toHaveLength(1)
    expect(wrapper.find('[data-test="ai-override-conflict"]').exists()).toBe(false)
    expect(
      (wrapper.find('[data-test="ai-override-enabled"]').element as HTMLSelectElement).value,
    ).toBe('DISABLED')

    const refreshed = overrideConfig({
      version: '9',
      itemOverride: makeItemOverride({
        hasOverride: true,
        enabled: false,
        stages: { TESTING: 'DISABLED' },
        reason: '服务端最新',
        version: '9',
      }),
    })
    await wrapper.setProps({ config: refreshed })
    await nextTick()

    expect(
      (wrapper.find('[data-test="ai-override-enabled"]').element as HTMLSelectElement).value,
    ).toBe('DISABLED')
    expect(
      (wrapper.find('[data-test="ai-override-stage-TESTING"]').element as HTMLSelectElement).value,
    ).toBe('DISABLED')
    expect(
      (wrapper.find('[data-test="ai-override-stage-CODING"]').element as HTMLSelectElement).value,
    ).toBe('INHERIT')
    expect(
      (wrapper.find('[data-test="ai-override-reason"]').element as HTMLTextAreaElement).value,
    ).toBe('服务端最新')
    expect(wrapper.find('[data-test="ai-override-conflict"]').exists()).toBe(false)
  })

  it('冲突后未点击刷新时版本变化也会重置；普通错误内联展示并保留输入', async () => {
    mocks.updateItemAiConfig.mockRejectedValueOnce(
      new ApiError({ code: 7010, message: 'conflict' }),
    )
    const conflictWrapper = mountDrawer()
    await nextTick()
    await conflictWrapper.find('[data-test="ai-override-reason"]').setValue('冲突前输入')
    await conflictWrapper.find('[data-test="ai-override-save"]').trigger('click')
    await flushPromises()
    expect(conflictWrapper.find('[data-test="ai-override-conflict"]').text()).toContain(
      'AI 配置已被他人修改，请刷新后重新编辑。',
    )
    await conflictWrapper.setProps({
      config: overrideConfig({
        version: '10',
        itemOverride: makeItemOverride({
          hasOverride: true,
          enabled: true,
          stages: {},
          reason: '外部更新',
          version: '10',
        }),
      }),
    })
    await nextTick()
    expect(
      (conflictWrapper.find('[data-test="ai-override-reason"]').element as HTMLTextAreaElement).value,
    ).toBe('外部更新')
    conflictWrapper.unmount()

    mocks.updateItemAiConfig.mockRejectedValueOnce(new Error('boom'))
    const errorWrapper = mountDrawer()
    await nextTick()
    await errorWrapper.find('[data-test="ai-override-reason"]').setValue('保留输入')
    await errorWrapper.find('[data-test="ai-override-save"]').trigger('click')
    await flushPromises()
    expect(errorWrapper.find('[data-test="ai-override-error"]').text()).toBe('boom')
    expect(
      (errorWrapper.find('[data-test="ai-override-reason"]').element as HTMLTextAreaElement).value,
    ).toBe('保留输入')
  })

  it('保存中禁用按钮与输入、阻止重复提交；取消关闭抽屉', async () => {
    let resolveSave!: (value: AiItemConfig) => void
    mocks.updateItemAiConfig.mockReturnValueOnce(
      new Promise<AiItemConfig>((resolve) => {
        resolveSave = resolve
      }),
    )
    const wrapper = mountDrawer()
    await nextTick()

    await wrapper.find('[data-test="ai-override-save"]').trigger('click')
    await nextTick()
    expect(wrapper.find('[data-test="ai-override-save"]').attributes('disabled')).toBeDefined()
    expect(wrapper.find('[data-test="ai-override-cancel"]').attributes('disabled')).toBeDefined()
    expect(wrapper.find('[data-test="ai-override-enabled"]').attributes('disabled')).toBeDefined()
    await wrapper.find('[data-test="ai-override-save"]').trigger('click')
    expect(mocks.updateItemAiConfig).toHaveBeenCalledTimes(1)

    resolveSave(overrideConfig())
    await flushPromises()
    expect(wrapper.emitted('updated')).toHaveLength(1)
    wrapper.unmount()

    const cancelWrapper = mountDrawer()
    await nextTick()
    await cancelWrapper.find('[data-test="ai-override-cancel"]').trigger('click')
    expect(cancelWrapper.emitted('update:modelValue')?.[0]).toEqual([false])
  })
})
