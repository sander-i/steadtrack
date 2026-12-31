// SPDX-License-Identifier: MIT
import { beforeEach, describe, expect, it, vi } from 'vitest'
/* eslint-disable vue/one-component-per-file -- 测试用的 Element Plus 最小 stub */
import { flushPromises, mount } from '@vue/test-utils'
import { defineComponent, h, nextTick } from 'vue'
import { QueryClient, VueQueryPlugin } from '@tanstack/vue-query'
import { ApiError } from '@/api/types'
import { makePolicy } from './releaseFixtures'

const apiMocks = vi.hoisted(() => ({
  fetchProjectReleasePolicy: vi.fn(),
  listReleaseBranches: vi.fn(),
  updateProjectReleasePolicy: vi.fn(),
}))

vi.mock('@/api/releases', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@/api/releases')>()
  return {
    ...actual,
    fetchProjectReleasePolicy: apiMocks.fetchProjectReleasePolicy,
    listReleaseBranches: apiMocks.listReleaseBranches,
    updateProjectReleasePolicy: apiMocks.updateProjectReleasePolicy,
  }
})

vi.mock('element-plus', async () => {
  const actual = await vi.importActual<typeof import('element-plus')>('element-plus')
  return {
    ...actual,
    ElMessage: { success: vi.fn(), warning: vi.fn(), error: vi.fn() },
  }
})

import ProjectReleasePolicyPanel from './ProjectReleasePolicyPanel.vue'

const ElInputStub = defineComponent({
  name: 'ElInputStub',
  props: {
    modelValue: { type: String, default: '' },
    disabled: { type: Boolean, default: false },
    placeholder: { type: String, default: '' },
  },
  emits: ['update:modelValue'],
  setup(props, { emit }) {
    return () =>
      h('input', {
        class: 'el-input-stub',
        value: props.modelValue,
        disabled: props.disabled,
        placeholder: props.placeholder,
        onInput: (event: Event) =>
          emit('update:modelValue', (event.target as HTMLInputElement).value),
      })
  },
})

const ElSelectStub = defineComponent({
  name: 'ElSelectStub',
  props: {
    options: { type: Array<{ label: string; value: string }>, default: () => [] },
    allowCreate: Boolean,
    modelValue: { type: String, default: '' },
    disabled: { type: Boolean, default: false },
  },
  emits: ['update:modelValue'],
  setup(props, { slots, emit }) {
    return () =>
      h(
        'div',
        {
          class: 'el-select-stub',
          'data-value': props.modelValue,
          'data-disabled': props.disabled ? 'true' : 'false',
          onClick: () => emit('update:modelValue', props.modelValue),
        },
        slots.default?.() ?? props.options.map(({ label, value }) =>
          h('div', { class: 'el-option-stub', 'data-value': value }, label),
        ),
      )
  },
})

const ElOptionStub = defineComponent({
  name: 'ElOptionStub',
  props: {
    label: { type: String, default: '' },
    value: { type: String, default: '' },
  },
  setup(props) {
    return () => h('div', { class: 'el-option-stub', 'data-value': props.value }, props.label)
  },
})

const ElSwitchStub = defineComponent({
  name: 'ElSwitchStub',
  props: {
    modelValue: { type: Boolean, default: false },
    disabled: { type: Boolean, default: false },
  },
  emits: ['update:modelValue'],
  setup(props, { emit }) {
    return () =>
      h('input', {
        type: 'checkbox',
        class: 'el-switch-stub',
        checked: props.modelValue,
        disabled: props.disabled,
        onChange: (event: Event) =>
          emit('update:modelValue', (event.target as HTMLInputElement).checked),
      })
  },
})

const ElInputNumberStub = defineComponent({
  name: 'ElInputNumberStub',
  props: {
    modelValue: { type: Number, default: 0 },
    disabled: { type: Boolean, default: false },
  },
  emits: ['update:modelValue'],
  setup(props, { emit }) {
    return () =>
      h('input', {
        type: 'number',
        class: 'el-input-number-stub',
        value: String(props.modelValue),
        disabled: props.disabled,
        onInput: (event: Event) =>
          emit('update:modelValue', Number((event.target as HTMLInputElement).value)),
      })
  },
})

const ElButtonStub = defineComponent({
  name: 'ElButtonStub',
  props: {
    disabled: { type: Boolean, default: false },
    loading: { type: Boolean, default: false },
  },
  emits: ['click'],
  setup(props, { slots, emit }) {
    return () =>
      h('button', { disabled: props.disabled, onClick: () => emit('click') }, slots.default?.())
  },
})

const ElTagStub = defineComponent({
  name: 'ElTagStub',
  props: { closable: { type: Boolean, default: false } },
  emits: ['close'],
  setup(props, { slots, emit }) {
    return () =>
      h('span', { class: 'el-tag-stub' }, [
        slots.default?.(),
        props.closable
          ? h(
              'button',
              { type: 'button', class: 'el-tag-close', onClick: () => emit('close') },
              '×',
            )
          : null,
      ])
  },
})

const ElAlertStub = defineComponent({
  name: 'ElAlertStub',
  props: { title: { type: String, default: '' }, description: { type: String, default: '' } },
  setup(props) {
    return () => h('div', { class: 'el-alert-stub' }, `${props.title} ${props.description}`.trim())
  },
})

const stubs = {
  'el-alert': ElAlertStub,
  'el-button': ElButtonStub,
  'el-input': ElInputStub,
  'el-input-number': ElInputNumberStub,
  'el-select': ElSelectStub,
  'el-select-v2': ElSelectStub,
  'el-option': ElOptionStub,
  'el-switch': ElSwitchStub,
  'el-tag': ElTagStub,
  'el-skeleton': { template: '<div class="el-skeleton-stub" />' },
}

function mountPanel(props: { projectKey: string; canManage?: boolean }) {
  const queryClient = new QueryClient({
    defaultOptions: {
      queries: { retry: false, gcTime: Infinity },
      mutations: { retry: false },
    },
  })
  return mount(ProjectReleasePolicyPanel, {
    props,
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

describe('ProjectReleasePolicyPanel', () => {
  beforeEach(() => {
    apiMocks.fetchProjectReleasePolicy.mockReset()
    apiMocks.listReleaseBranches.mockReset().mockResolvedValue({
      defaultBranch: 'trunk',
      branches: ['release/v2', 'trunk'],
    })
    apiMocks.updateProjectReleasePolicy.mockReset()
    apiMocks.fetchProjectReleasePolicy.mockResolvedValue(makePolicy({ defaultBaseRef: 'refs/heads/main' }))
    apiMocks.updateProjectReleasePolicy.mockImplementation(
      async (_key: string, _ver: string, payload: Record<string, unknown>) =>
        makePolicy({
          version: '8',
          ...payload,
        }),
    )
  })

  it('加载并回显发布策略，支持新增高风险路径规则并携带 version 保存', async () => {
    const wrapper = mountPanel({ projectKey: 'STEADTRACK', canManage: true })
    await settle()

    expect(apiMocks.fetchProjectReleasePolicy).toHaveBeenCalledWith('STEADTRACK', { silentError: true })
    expect(wrapper.get('[data-test="policy-meta"]').text()).toContain('7')
    // 初始未改动时保存按钮禁用且不显示脏态标签
    expect(wrapper.get('[data-test="policy-save-btn"]').attributes('disabled')).toBeDefined()
    expect(wrapper.find('[data-test="policy-dirty-badge"]').exists()).toBe(false)

    const baseRefInput = wrapper.getComponent(ElSelectStub)
    expect(baseRefInput.props('modelValue')).toBe('main')
    expect(baseRefInput.props('allowCreate')).toBe(true)
    expect(baseRefInput.props('options').map((item) => item.value)).toEqual(['trunk', 'release/v2', 'main'])
    baseRefInput.vm.$emit('update:modelValue', 'release/v2')
    await nextTick()
    expect(wrapper.find('[data-test="policy-dirty-badge"]').exists()).toBe(true)
    expect(wrapper.get('[data-test="policy-save-btn"]').attributes('disabled')).toBeUndefined()

    // 支持放弃修改并还原至基线
    await wrapper.get('[data-test="policy-reset-btn"]').trigger('click')
    await nextTick()
    expect(wrapper.find('[data-test="policy-dirty-badge"]').exists()).toBe(false)
    baseRefInput.vm.$emit('update:modelValue', 'refs/heads/release/v2')
    await nextTick()

    const highRiskInput = wrapper.get('[data-test="policy-high-risk-input"]')
    await highRiskInput.setValue('payment/**')
    await wrapper.get('[data-test="policy-high-risk-add-btn"]').trigger('click')
    await nextTick()

    const tags = wrapper.findAll('[data-test="policy-high-risk-tag"]')
    expect(tags.map((t) => t.text())).toContain('payment/**×')

    await wrapper.get('[data-test="policy-save-btn"]').trigger('click')
    await settle()

    expect(apiMocks.updateProjectReleasePolicy).toHaveBeenCalledWith(
      'STEADTRACK',
      '7',
      expect.objectContaining({
        defaultBaseRef: 'release/v2',
        highRiskPathPatterns: ['db/migration/**', 'auth/**', 'payment/**'],
      }),
      { silentError: true },
    )
    expect(wrapper.emitted('saved')).toBeTruthy()
  })

  it('遇到 9016 ETag 并发冲突时保留用户输入并提示刷新最新策略', async () => {
    apiMocks.listReleaseBranches.mockRejectedValueOnce(new Error('unavailable'))
    apiMocks.updateProjectReleasePolicy.mockRejectedValueOnce(
      new ApiError({ code: 9016, message: '版本冲突' }),
    )
    const wrapper = mountPanel({ projectKey: 'STEADTRACK', canManage: true })
    await settle()

    expect(wrapper.get('[data-test="release-branches-error"]').text()).toContain('远程分支获取失败')
    const baseRefInput = wrapper.getComponent(ElSelectStub)
    baseRefInput.vm.$emit('update:modelValue', 'refs/heads/main-next')
    await nextTick()
    await wrapper.get('[data-test="policy-save-btn"]').trigger('click')
    await settle()

    const alert = wrapper.get('[data-test="policy-conflict-alert"]')
    expect(alert.text()).toContain('ETag 版本冲突')
    expect(baseRefInput.props('modelValue')).toBe('main-next')

    apiMocks.fetchProjectReleasePolicy.mockResolvedValueOnce(
      makePolicy({ version: '9', defaultBaseRef: 'main-server' }),
    )
    await wrapper.get('[data-test="policy-conflict-refresh-btn"]').trigger('click')
    await settle()
    expect(baseRefInput.props('modelValue')).toBe('main-server')
    expect(wrapper.find('[data-test="release-branches-error"]').exists()).toBe(false)
  })

  it('canManage 为 false 时整页进入只读态并隐藏保存与增删操作', async () => {
    const wrapper = mountPanel({ projectKey: 'STEADTRACK', canManage: false })
    await settle()

    expect(wrapper.find('[data-test="policy-readonly-alert"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="policy-save-btn"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="policy-high-risk-add-btn"]').exists()).toBe(false)
    expect(
      wrapper.get('[data-test="policy-default-base-ref"]').attributes('data-disabled'),
    ).toBe('true')
  })
})
