// SPDX-License-Identifier: MIT
import { beforeEach, describe, expect, it, vi } from 'vitest'
/* eslint-disable vue/one-component-per-file -- 测试用的 Element Plus 最小 stub */
import { flushPromises, mount } from '@vue/test-utils'
import { defineComponent, h, nextTick } from 'vue'
import { ApiError } from '@/api/types'
import type { AiJob, AiPrecheckResultRecord } from '@/api/ai'
import {
  makeEffective,
  makeExecutorNode,
  makeItemConfig,
  makeJob,
  makePrecheck,
  makeProjectConfig,
} from './aiTestFixtures'

const mocks = vi.hoisted(() => ({
  runAiPrecheck: vi.fn(),
  triggerAiJob: vi.fn(),
}))

vi.mock('@/api/ai', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@/api/ai')>()
  return {
    ...actual,
    runAiPrecheck: mocks.runAiPrecheck,
    triggerAiJob: mocks.triggerAiJob,
  }
})

import AiTriggerDialog from './AiTriggerDialog.vue'

const DialogStub = defineComponent({
  name: 'ElDialog',
  props: {
    modelValue: { type: Boolean, default: false },
    title: { type: String, default: '' },
  },
  emits: ['update:modelValue'],
  setup(props, { slots }) {
    return () =>
      props.modelValue
        ? h('div', { class: 'el-dialog' }, [slots.default?.(), slots.footer?.()])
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
          'data-filterable': props.filterable ? 'true' : 'false',
          'data-no-match-text': props.noMatchText,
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
  'el-dialog': DialogStub,
  'el-select': SelectStub,
  'el-option': OptionStub,
  'el-button': {
    props: ['disabled', 'loading', 'type', 'size'],
    emits: ['click'],
    template: '<button :disabled="disabled" @click="$emit(\'click\')"><slot /></button>',
  },
  'el-alert': {
    props: ['title', 'type', 'description'],
    template: '<div class="el-alert">{{ title }} {{ description }}</div>',
  },
  'el-tag': {
    props: ['type', 'size'],
    template: '<span class="el-tag"><slot /></span>',
  },
}

async function settle(): Promise<void> {
  await flushPromises()
  await nextTick()
  await flushPromises()
}

function mountDialog(props: Record<string, unknown> = {}) {
  return mount(AiTriggerDialog, {
    props: {
      modelValue: true,
      itemKey: 'PAY-12',
      itemType: 'REQUIREMENT',
      config: makeItemConfig(),
      initialStage: null,
      ...props,
    },
    global: { stubs },
  })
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

describe('AiTriggerDialog', () => {
  beforeEach(() => {
    mocks.runAiPrecheck.mockReset()
    mocks.triggerAiJob.mockReset()
    mocks.runAiPrecheck.mockResolvedValue(makePrecheck())
    mocks.triggerAiJob.mockResolvedValue(makeJob({ id: '301' }))
  })

  it('REQUIREMENT：未选类别不可确认；预检通过后触发并携带正确 payload', async () => {
    const wrapper = mountDialog()
    await nextTick()

    expect((wrapper.find('[data-test="ai-trigger-stage"]').element as HTMLSelectElement).value).toBe(
      'CODING',
    )
    expect(wrapper.find('[data-test="ai-trigger-confirm"]').attributes('disabled')).toBeDefined()
    expect(wrapper.find('[data-test="ai-trigger-input-hint"]').text()).toContain(
      '请先选择改动类别',
    )
    expect(wrapper.find('[data-test="ai-trigger-precheck-placeholder"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="ai-bug-safe-confirm"]').exists()).toBe(false)
    expect(wrapper.findAll('[data-test^="ai-trigger-category-"]').length).toBeGreaterThan(0)

    await wrapper.find('[data-test="ai-trigger-category-ADD_FIELD"]').setValue(true)
    await nextTick()
    expect(wrapper.find('[data-test="ai-trigger-input-hint"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="ai-trigger-confirm"]').attributes('disabled')).toBeDefined()

    await wrapper.find('[data-test="ai-trigger-precheck"]').trigger('click')
    await settle()
    expect(mocks.runAiPrecheck).toHaveBeenCalledWith('PAY-12', {
      stage: 'CODING',
      changeCategory: 'ADD_FIELD',
    })
    expect(wrapper.find('[data-test="ai-precheck-summary"]').text()).toBe(
      '预检通过，可以触发 AI 自动化',
    )
    expect(wrapper.find('[data-test="ai-trigger-precheck"]').text()).toBe('重新预检')
    expect(wrapper.find('[data-test="ai-trigger-confirm"]').attributes('disabled')).toBeUndefined()

    await wrapper.find('[data-test="ai-trigger-confirm"]').trigger('click')
    await settle()

    expect(mocks.triggerAiJob).toHaveBeenCalledWith('PAY-12', {
      stage: 'CODING',
      changeCategory: 'ADD_FIELD',
      bugSafeConfirmed: undefined,
      idempotencyKey: expect.stringMatching(/^start-.+-CODING-ADD_FIELD-na$/),
      skipPrerequisites: false,
    })
    expect(wrapper.emitted('triggered')?.[0]?.[0]).toMatchObject({ id: '301' })
    expect(wrapper.emitted('update:modelValue')?.at(-1)).toEqual([false])
  })

  it('输入变化后预检失效、确认重新禁用，新触发使用不同幂等键', async () => {
    const wrapper = mountDialog()
    await nextTick()
    await wrapper.find('[data-test="ai-trigger-category-ADD_FIELD"]').setValue(true)
    await wrapper.find('[data-test="ai-trigger-precheck"]').trigger('click')
    await settle()
    await wrapper.find('[data-test="ai-trigger-confirm"]').trigger('click')
    await settle()

    const firstKey = mocks.triggerAiJob.mock.calls[0]![1].idempotencyKey as string

    await wrapper.find('[data-test="ai-trigger-category-PAGE_ADJUST"]').setValue(true)
    await nextTick()
    expect(wrapper.find('[data-test="ai-trigger-precheck-placeholder"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="ai-trigger-confirm"]').attributes('disabled')).toBeDefined()

    await wrapper.find('[data-test="ai-trigger-precheck"]').trigger('click')
    await settle()
    await wrapper.find('[data-test="ai-trigger-confirm"]').trigger('click')
    await settle()

    expect(mocks.runAiPrecheck).toHaveBeenLastCalledWith('PAY-12', {
      stage: 'CODING',
      changeCategory: 'PAGE_ADJUST',
    })
    const secondKey = mocks.triggerAiJob.mock.calls[1]![1].idempotencyKey as string
    expect(secondKey).toMatch(/-CODING-PAGE_ADJUST-na$/)
    expect(secondKey).not.toBe(firstKey)
  })

  it('BUG：必须勾选安全确认；预检与触发携带 bugSafeConfirmed，类别可为空', async () => {
    mocks.runAiPrecheck.mockResolvedValueOnce(
      makePrecheck({
        result: 'BLOCK',
        checks: [{ ruleKey: 'bug_safe', status: 'BLOCK', message: 'BUG 未确认修复安全', evidence: {} }],
      }),
    )
    const wrapper = mountDialog({ itemType: 'BUG' })
    await nextTick()

    expect(wrapper.find('[data-test="ai-bug-safe-confirm"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="ai-trigger-input-hint"]').text()).toContain(
      '本次修复不影响正常业务',
    )

    await wrapper.find('[data-test="ai-trigger-precheck"]').trigger('click')
    await settle()
    expect(mocks.runAiPrecheck).toHaveBeenCalledWith('PAY-12', {
      stage: 'CODING',
      bugSafeConfirmed: false,
    })
    expect(wrapper.find('[data-test="ai-precheck-check"][data-status="BLOCK"]').text()).toContain(
      'BUG 未确认修复安全',
    )
    expect(wrapper.find('[data-test="ai-trigger-confirm"]').attributes('disabled')).toBeDefined()

    await wrapper.find('[data-test="ai-bug-safe-confirm"]').setValue(true)
    await nextTick()
    expect(wrapper.find('[data-test="ai-trigger-precheck-placeholder"]').exists()).toBe(true)

    mocks.runAiPrecheck.mockResolvedValueOnce(makePrecheck())
    await wrapper.find('[data-test="ai-trigger-precheck"]').trigger('click')
    await settle()
    expect(mocks.runAiPrecheck).toHaveBeenLastCalledWith('PAY-12', {
      stage: 'CODING',
      bugSafeConfirmed: true,
    })
    await wrapper.find('[data-test="ai-trigger-confirm"]').trigger('click')
    await settle()

    expect(mocks.triggerAiJob).toHaveBeenCalledWith('PAY-12', {
      stage: 'CODING',
      changeCategory: null,
      bugSafeConfirmed: true,
      idempotencyKey: expect.stringMatching(/-CODING-none-safe$/),
      skipPrerequisites: false,
    })
  })

  it('BUG：已保存安全确认时弹窗初始勾选，可直接预检触发；取消勾选后预检失效并阻断', async () => {
    const config = makeItemConfig({ itemType: 'BUG', bugSafeConfirmed: true })
    const wrapper = mountDialog({ itemType: 'BUG', config })
    await nextTick()

    const checkbox = wrapper.find('[data-test="ai-bug-safe-confirm"]')
    expect(checkbox.exists()).toBe(true)
    expect((checkbox.element as HTMLInputElement).checked).toBe(true)
    expect(wrapper.find('[data-test="ai-trigger-input-hint"]').exists()).toBe(false)

    await wrapper.find('[data-test="ai-trigger-precheck"]').trigger('click')
    await settle()
    expect(mocks.runAiPrecheck).toHaveBeenCalledWith('PAY-12', {
      stage: 'CODING',
      bugSafeConfirmed: true,
    })
    expect(wrapper.find('[data-test="ai-trigger-confirm"]').attributes('disabled')).toBeUndefined()

    await wrapper.find('[data-test="ai-trigger-confirm"]').trigger('click')
    await settle()
    expect(mocks.triggerAiJob).toHaveBeenCalledWith('PAY-12', {
      stage: 'CODING',
      changeCategory: null,
      bugSafeConfirmed: true,
      idempotencyKey: expect.stringMatching(/-CODING-none-safe$/),
      skipPrerequisites: false,
    })
    wrapper.unmount()

    const second = mountDialog({ itemType: 'BUG', config })
    await nextTick()
    await second.find('[data-test="ai-trigger-precheck"]').trigger('click')
    await settle()
    expect(second.find('[data-test="ai-precheck-summary"]').exists()).toBe(true)

    await second.find('[data-test="ai-bug-safe-confirm"]').setValue(false)
    await nextTick()
    expect(second.find('[data-test="ai-trigger-input-hint"]').text()).toContain(
      '本次修复不影响正常业务',
    )
    expect(second.find('[data-test="ai-trigger-precheck-placeholder"]').exists()).toBe(true)
    expect(second.find('[data-test="ai-trigger-confirm"]').attributes('disabled')).toBeDefined()
    await second.find('[data-test="ai-trigger-precheck"]').trigger('click')
    await settle()
    expect(mocks.runAiPrecheck).toHaveBeenLastCalledWith('PAY-12', {
      stage: 'CODING',
      bugSafeConfirmed: false,
    })
    second.unmount()

    const requirement = mountDialog({
      config: makeItemConfig({ itemType: 'REQUIREMENT', bugSafeConfirmed: true }),
    })
    await nextTick()
    expect(requirement.find('[data-test="ai-bug-safe-confirm"]').exists()).toBe(false)
  })

  it('前置阶段缺失：展示警告；需勾选跳过且切换阶段后重置；已完成或等待人工不阻断', async () => {
    const config = makeItemConfig({
      effective: makeEffective({ stages: ['CODING', 'TESTING', 'ACCEPTANCE'] }),
      latestByStage: {},
    })
    const wrapper = mountDialog({ config, initialStage: 'TESTING' })
    await nextTick()

    expect((wrapper.find('[data-test="ai-trigger-stage"]').element as HTMLSelectElement).value).toBe(
      'TESTING',
    )
    expect(wrapper.find('[data-test="ai-prereq-warning"]').text()).toContain('前置阶段尚未成功：AI 开发')

    await wrapper.find('[data-test="ai-trigger-category-ADD_FIELD"]').setValue(true)
    await nextTick()
    expect(wrapper.find('[data-test="ai-trigger-prereq-hint"]').text()).toBe(
      '请先勾选确认跳过前置阶段校验。',
    )

    await wrapper.find('[data-test="ai-trigger-precheck"]').trigger('click')
    await settle()
    expect(wrapper.find('[data-test="ai-trigger-confirm"]').attributes('disabled')).toBeDefined()

    await wrapper.find('[data-test="ai-skip-prerequisites"]').setValue(true)
    await nextTick()
    expect(wrapper.find('[data-test="ai-trigger-confirm"]').attributes('disabled')).toBeUndefined()

    await wrapper.find('[data-test="ai-trigger-stage"]').setValue('ACCEPTANCE')
    await nextTick()
    expect((wrapper.find('[data-test="ai-skip-prerequisites"]').element as HTMLInputElement).checked).toBe(
      false,
    )
    expect(wrapper.find('[data-test="ai-prereq-warning"]').text()).toContain(
      'AI 开发、AI 测试',
    )
    expect(wrapper.find('[data-test="ai-trigger-precheck-placeholder"]').exists()).toBe(true)

    await wrapper.find('[data-test="ai-trigger-stage"]').setValue('TESTING')
    await nextTick()
    await wrapper.find('[data-test="ai-skip-prerequisites"]').setValue(true)
    await nextTick()
    await wrapper.find('[data-test="ai-trigger-precheck"]').trigger('click')
    await settle()
    await wrapper.find('[data-test="ai-trigger-confirm"]').trigger('click')
    await settle()
    expect(mocks.triggerAiJob).toHaveBeenCalledWith(
      'PAY-12',
      expect.objectContaining({ stage: 'TESTING', skipPrerequisites: true }),
    )
    wrapper.unmount()

    for (const status of ['SUCCEEDED', 'WAITING_HUMAN'] as const) {
      const noWarning = mountDialog({
        config: makeItemConfig({
          effective: makeEffective({ stages: ['CODING', 'TESTING'] }),
          latestByStage: { CODING: makeJob({ status }) },
        }),
        initialStage: 'TESTING',
      })
      await nextTick()
      expect(noWarning.find('[data-test="ai-prereq-warning"]').exists()).toBe(false)
      noWarning.unmount()
    }

    const disabledPrior = mountDialog({
      config: makeItemConfig({
        effective: makeEffective({ stages: ['ACCEPTANCE'] }),
        latestByStage: {},
      }),
      initialStage: 'ACCEPTANCE',
    })
    await nextTick()
    expect(disabledPrior.find('[data-test="ai-prereq-warning"]').exists()).toBe(false)

    // 已废弃的 RELEASE 阶段不应出现在可触发选项中
    const noRelease = mountDialog({
      config: makeItemConfig({
        effective: makeEffective({ stages: ['CODING', 'TESTING', 'ACCEPTANCE', 'RELEASE'] }),
        latestByStage: {},
      }),
      initialStage: 'CODING',
    })
    await nextTick()
    const options = noRelease.findAll('[data-test="ai-trigger-stage"] option').map((opt) => opt.attributes('value'))
    expect(options).toEqual(['CODING', 'TESTING', 'ACCEPTANCE'])
    noRelease.unmount()
  })

  it('预检 7002 还原阻断 checks；其它预检错误展示错误提示', async () => {
    mocks.runAiPrecheck.mockRejectedValueOnce(
      new ApiError({
        code: 7002,
        message: 'blocked',
        details: {
          precheckId: 9,
          result: 'BLOCK',
          ruleVersion: 'v2',
          stage: 'CODING',
          changeCategory: 'ADD_FIELD',
          checks: [
            { ruleKey: 'risk', status: 'BLOCK', message: '命中高风险关键词：支付', evidence: {} },
          ],
        },
      }),
    )
    const wrapper = mountDialog()
    await nextTick()
    await wrapper.find('[data-test="ai-trigger-category-ADD_FIELD"]').setValue(true)
    await wrapper.find('[data-test="ai-trigger-precheck"]').trigger('click')
    await settle()

    expect(wrapper.find('[data-test="ai-precheck-summary"]').text()).toBe(
      '预检阻断：共 1 条阻断原因',
    )
    expect(wrapper.find('[data-test="ai-precheck-check"]').text()).toContain(
      '命中高风险关键词：支付',
    )
    expect(wrapper.find('[data-test="ai-trigger-blocked-hint"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="ai-trigger-confirm"]').attributes('disabled')).toBeDefined()
    wrapper.unmount()

    mocks.runAiPrecheck.mockRejectedValueOnce(new ApiError({ code: 7007, message: 'down' }))
    const second = mountDialog()
    await nextTick()
    await second.find('[data-test="ai-trigger-precheck"]').trigger('click')
    await settle()
    expect(second.find('[data-test="ai-precheck-error"]').text()).toContain(
      'AI 执行器暂不可用，请确认执行器在线后重试',
    )
    expect(second.find('[data-test="ai-trigger-precheck-placeholder"]').exists()).toBe(true)
    expect(second.find('[data-test="ai-precheck-details"]').exists()).toBe(false)
  })

  it('触发 7002 还原 checks 并展示错误；其它触发错误展示错误且不关闭', async () => {
    const blocked: AiPrecheckResultRecord = makePrecheck({
      result: 'BLOCK',
      checks: [{ ruleKey: 'risk', status: 'BLOCK', message: '触发时重新预检阻断', evidence: {} }],
    })
    mocks.triggerAiJob.mockRejectedValueOnce(
      new ApiError({
        code: 7002,
        message: 'blocked',
        details: {
          precheckId: 10,
          result: 'BLOCK',
          ruleVersion: 'v2',
          stage: 'CODING',
          changeCategory: 'ADD_FIELD',
          checks: blocked.checks,
        },
      }),
    )
    const wrapper = mountDialog()
    await nextTick()
    await wrapper.find('[data-test="ai-trigger-category-ADD_FIELD"]').setValue(true)
    await wrapper.find('[data-test="ai-trigger-precheck"]').trigger('click')
    await settle()
    await wrapper.find('[data-test="ai-trigger-confirm"]').trigger('click')
    await settle()

    expect(wrapper.find('[data-test="ai-trigger-error"]').text()).toContain(
      'AI 预检未通过，请根据阻断原因调整后重试',
    )
    expect(wrapper.find('[data-test="ai-precheck-summary"]').text()).toBe(
      '预检阻断：共 1 条阻断原因',
    )
    expect(wrapper.find('[data-test="ai-precheck-check"]').text()).toContain('触发时重新预检阻断')
    expect(wrapper.emitted('triggered')).toBeUndefined()
    expect(wrapper.emitted('update:modelValue')).toBeUndefined()

    mocks.triggerAiJob.mockRejectedValueOnce(new ApiError({ code: 7004, message: 'active' }))
    mocks.runAiPrecheck.mockResolvedValueOnce(makePrecheck())
    await wrapper.find('[data-test="ai-trigger-precheck"]').trigger('click')
    await settle()
    expect(wrapper.find('[data-test="ai-trigger-error"]').exists()).toBe(false)
    await wrapper.find('[data-test="ai-trigger-confirm"]').trigger('click')
    await settle()
    expect(wrapper.find('[data-test="ai-trigger-error"]').text()).toContain(
      '该需求已有进行中的 AI 任务，请先等待或取消',
    )
  })

  it('无启用阶段：提示无法触发且按钮禁用；未启用初始阶段回退到默认阶段', async () => {
    const empty = mountDialog({
      config: makeItemConfig({ effective: makeEffective({ stages: [] }) }),
      initialStage: 'CODING',
    })
    await nextTick()
    expect(empty.find('[data-test="ai-trigger-no-stage"]').text()).toContain(
      '项目未启用任何 AI 阶段，无法触发',
    )
    expect(empty.find('[data-test="ai-trigger-precheck"]').attributes('disabled')).toBeDefined()
    expect(empty.find('[data-test="ai-trigger-confirm"]').attributes('disabled')).toBeDefined()
    empty.unmount()

    const fallback = mountDialog({
      config: makeItemConfig({ effective: makeEffective({ stages: ['TESTING', 'RELEASE'] }) }),
      initialStage: 'CODING',
    })
    await nextTick()
    expect((fallback.find('[data-test="ai-trigger-stage"]').element as HTMLSelectElement).value).toBe(
      'TESTING',
    )
  })

  it('未允许任何改动类别时提示；取消关闭弹窗；触发中禁用取消并阻止重复提交', async () => {
    const noCategory = mountDialog({
      config: makeItemConfig({
        effective: makeEffective({
          precheckRules: { ...makeEffective().precheckRules, allowedChangeCategories: [] },
        }),
      }),
    })
    await nextTick()
    expect(noCategory.find('[data-test="ai-trigger-no-category"]').text()).toContain(
      '项目预检规则未允许任何改动类别',
    )
    expect(noCategory.findAll('[data-test^="ai-trigger-category-"]')).toHaveLength(0)
    await noCategory.find('[data-test="ai-trigger-cancel"]').trigger('click')
    expect(noCategory.emitted('update:modelValue')?.[0]).toEqual([false])
    noCategory.unmount()

    const pending = deferred<AiJob>()
    mocks.triggerAiJob.mockReturnValueOnce(pending.promise)
    const wrapper = mountDialog()
    await nextTick()
    await wrapper.find('[data-test="ai-trigger-category-ADD_FIELD"]').setValue(true)
    await wrapper.find('[data-test="ai-trigger-precheck"]').trigger('click')
    await settle()
    await wrapper.find('[data-test="ai-trigger-confirm"]').trigger('click')
    await nextTick()

    expect(wrapper.find('[data-test="ai-trigger-cancel"]').attributes('disabled')).toBeDefined()
    expect(wrapper.find('[data-test="ai-trigger-confirm"]').attributes('disabled')).toBeDefined()
    await wrapper.find('[data-test="ai-trigger-confirm"]').trigger('click')
    expect(mocks.triggerAiJob).toHaveBeenCalledTimes(1)

    pending.resolve(makeJob({ id: '401' }))
    await settle()
    expect(wrapper.emitted('triggered')?.[0]?.[0]).toMatchObject({ id: '401' })
    expect(wrapper.emitted('update:modelValue')?.at(-1)).toEqual([false])
  })

  it('目标 Agent 下拉仅聚合 ACTIVE agentId 并去重；选择后触发携带 targetAgent/thinkingLevel', async () => {
    const makeAgent = (
      agentId: string,
      status: string,
      model: string | null = 'model-x',
    ) => ({
      agentId,
      model,
      contextWindow: 200000,
      thinkingLevels: ['low', 'medium', 'high'],
      defaultThinkingLevel: 'medium',
      agentClass: 'main',
      adapter: null,
      transport: null,
      stages: ['CODING', 'TESTING'],
      maxConcurrency: 1,
      version: '1.0.0',
      status,
    })
    const config = makeItemConfig({
      projectConfig: makeProjectConfig({
        executorNodes: [
          makeExecutorNode({
            id: 'node-1',
            name: 'runner-1',
            agents: [
              makeAgent('agent-b', 'ACTIVE'),
              makeAgent('agent-off', 'OFFLINE'),
              makeAgent('agent-stale', 'STALE'),
            ],
          }),
          makeExecutorNode({
            id: 'node-2',
            name: 'runner-2',
            agents: [makeAgent('agent-a', 'ACTIVE'), makeAgent('agent-b', 'ACTIVE')],
          }),
          makeExecutorNode({
            id: 'node-3',
            name: 'runner-3',
            online: true,
            agents: [],
            capabilities: { agentId: 'agent-legacy' },
          }),
          makeExecutorNode({
            id: 'node-4',
            name: 'runner-disabled',
            status: 'DISABLED',
            agents: [makeAgent('agent-disabled', 'ACTIVE')],
          }),
        ],
      }),
    })
    const wrapper = mountDialog({ config })
    await nextTick()

    const targetSelect = wrapper.find('[data-test="ai-trigger-target-agent"]')
    const optionValues = targetSelect
      .findAll('option')
      .map((option) => option.attributes('value'))
    expect(optionValues).toEqual(['agent-a', 'agent-b', 'agent-legacy'])
    expect(wrapper.find('[data-test="ai-trigger-thinking-level"]').exists()).toBe(true)

    await wrapper.find('[data-test="ai-trigger-category-ADD_FIELD"]').setValue(true)
    await targetSelect.setValue('agent-b')
    await wrapper.find('[data-test="ai-trigger-thinking-level"]').setValue('high')
    await nextTick()
    expect(wrapper.find('[data-test="ai-trigger-precheck-placeholder"]').exists()).toBe(true)

    await wrapper.find('[data-test="ai-trigger-precheck"]').trigger('click')
    await settle()
    await wrapper.find('[data-test="ai-trigger-confirm"]').trigger('click')
    await settle()

    expect(mocks.triggerAiJob).toHaveBeenCalledWith('PAY-12', {
      stage: 'CODING',
      changeCategory: 'ADD_FIELD',
      bugSafeConfirmed: undefined,
      idempotencyKey: expect.stringMatching(
        /-CODING-ADD_FIELD-na-agent-agent-b-think-high$/,
      ),
      skipPrerequisites: false,
      targetAgent: 'agent-b',
      thinkingLevel: 'high',
    })
  })
})
