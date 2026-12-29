// SPDX-License-Identifier: MIT
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { nextTick } from 'vue'
import { QueryClient, VueQueryPlugin } from '@tanstack/vue-query'
import type { StageEffortRecord, StageHumanUpdatePayload } from '@/api/stageEfforts'
import { ApiError } from '@/api/types'

const mocks = vi.hoisted(() => ({
  updateStageHuman: vi.fn(),
  success: vi.fn(),
}))

vi.mock('@/api/stageEfforts', () => ({
  updateStageHuman: mocks.updateStageHuman,
}))

vi.mock('element-plus', async () => {
  const actual = await vi.importActual<typeof import('element-plus')>('element-plus')
  return {
    ...actual,
    ElMessage: { success: mocks.success, warning: vi.fn(), error: vi.fn() },
  }
})

import StageEffortDialog from './StageEffortDialog.vue'

interface RuleLike {
  validator?: (
    rule: unknown,
    value: unknown,
    callback: (error?: Error) => void,
  ) => void
}

const stubs = {
  'el-dialog': {
    props: ['modelValue', 'title'],
    template:
      '<div class="dialog" v-if="modelValue"><div class="dialog-title">{{ title }}</div><slot /><slot name="footer" /></div>',
  },
  'el-form': {
    props: ['model', 'rules'],
    methods: {
      validate(): Promise<boolean> {
        const model = (this as unknown as { model: Record<string, unknown> }).model
        const rules = (this as unknown as { rules: Record<string, RuleLike[]> }).rules
        for (const [field, fieldRules] of Object.entries(rules)) {
          for (const rule of fieldRules) {
            let error: Error | undefined
            rule.validator?.(rule, model[field], (next?: Error) => {
              error = next
            })
            if (error) {
              return Promise.reject(error)
            }
          }
        }
        return Promise.resolve(true)
      },
    },
    template: '<form><slot /></form>',
  },
  'el-form-item': {
    props: ['label'],
    template: '<div class="form-item" :data-label="label"><slot /></div>',
  },
  'el-input-number': {
    name: 'ElInputNumber',
    inheritAttrs: false,
    props: ['modelValue'],
    emits: ['update:modelValue', 'change'],
    template: '<input class="number-input" :value="modelValue" v-bind="$attrs" readonly />',
  },
  'el-input': {
    name: 'ElInput',
    inheritAttrs: false,
    props: ['modelValue'],
    emits: ['update:modelValue'],
    template: '<textarea class="note-input" :value="modelValue" v-bind="$attrs" readonly />',
  },
  'el-button': {
    name: 'ElButton',
    inheritAttrs: false,
    props: ['loading', 'disabled'],
    emits: ['click'],
    template:
      '<button :disabled="disabled || loading" v-bind="$attrs" @click="$emit(\'click\')"><slot /></button>',
  },
}

function record(overrides: Partial<StageEffortRecord> = {}): StageEffortRecord {
  return {
    id: '1',
    assigneeType: 'HUMAN',
    userId: 'u1',
    userName: '张三',
    executorName: null,
    baseEstimatedHours: 10,
    bufferHours: 3,
    estimatedHours: 13,
    actualHours: 12,
    source: 'MANUAL',
    aiJobId: null,
    note: '联调',
    editable: true,
    version: '3',
    createdAt: '2026-12-01T00:00:00Z',
    updatedAt: '2026-12-02T00:00:00Z',
    ...overrides,
  }
}

function mountDialog(props: Record<string, unknown> = {}): ReturnType<typeof mount> {
  const queryClient = new QueryClient({ defaultOptions: { mutations: { retry: false } } })
  return mount(StageEffortDialog, {
    props: {
      modelValue: true,
      itemKey: 'PAY-12',
      stage: 'DEVELOPMENT',
      stageLabel: '开发',
      record: record(),
      ...props,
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
}

function numberInputs(wrapper: ReturnType<typeof mount>) {
  return wrapper.findAllComponents({ name: 'ElInputNumber' })
}

function noteInput(wrapper: ReturnType<typeof mount>) {
  return wrapper.findComponent({ name: 'ElInput' })
}

async function setNumber(
  wrapper: ReturnType<typeof mount>,
  index: number,
  value: number | null,
  withChange = false,
): Promise<void> {
  const input = numberInputs(wrapper)[index]
  if (!input) {
    throw new Error(`number input ${index} not found`)
  }
  input.vm.$emit('update:modelValue', value)
  if (withChange) {
    input.vm.$emit('change', value)
  }
  await settle()
}

async function save(wrapper: ReturnType<typeof mount>): Promise<void> {
  await wrapper.find('[data-test="stage-effort-save"]').trigger('click')
  await settle()
}

describe('StageEffortDialog', () => {
  beforeEach(() => {
    mocks.updateStageHuman.mockReset()
    mocks.success.mockReset()
    mocks.updateStageHuman.mockResolvedValue(record({ version: '4' }))
  })

  it('回填已有记录并展示上下文与总预估，保存携带 If-Match 版本号', async () => {
    const wrapper = mountDialog()
    await settle()

    expect(wrapper.text()).toContain('编辑阶段工时 · 开发')
    expect(wrapper.find('[data-test="stage-effort-context"]').text()).toContain('执行人：张三')
    expect(wrapper.find('[data-test="stage-total-preview"]').text()).toContain('13 小时')
    expect(numberInputs(wrapper).map((input) => input.props('modelValue'))).toEqual([10, 3, 12])

    await save(wrapper)

    expect(mocks.updateStageHuman).toHaveBeenCalledWith(
      'PAY-12',
      'DEVELOPMENT',
      'u1',
      {
        baseEstimatedHours: 10,
        bufferHours: 3,
        actualHours: 12,
        note: '联调',
      },
      '3',
    )
    expect(mocks.success).toHaveBeenCalledWith('阶段工时已保存')
    expect(wrapper.emitted('saved')).toEqual([[record({ version: '4' })]])
    expect(wrapper.emitted('update:modelValue')).toEqual([[false]])
  })

  it('未填缓冲时基础按 30% 自动生成缓冲；手工改缓冲后不再自动覆盖', async () => {
    const wrapper = mountDialog({ record: record({ baseEstimatedHours: null, bufferHours: null }) })
    await settle()

    await setNumber(wrapper, 0, 100, true)
    expect(numberInputs(wrapper)[1]?.props('modelValue')).toBe(30)
    expect(wrapper.find('[data-test="stage-total-preview"]').text()).toContain('130 小时')

    // 手工修改缓冲后，再改基础不会自动覆盖用户输入。
    await setNumber(wrapper, 1, 25, true)
    await setNumber(wrapper, 0, 200, true)
    expect(numberInputs(wrapper)[1]?.props('modelValue')).toBe(25)
    expect(wrapper.find('[data-test="stage-total-preview"]').text()).toContain('225 小时')
  })

  it('已有缓冲的编辑记录默认不自动重算缓冲', async () => {
    const wrapper = mountDialog()
    await settle()

    await setNumber(wrapper, 0, 100, true)
    expect(numberInputs(wrapper)[1]?.props('modelValue')).toBe(3)
  })

  it('缓冲 20% 边界：恰好 20% 可保存，低于 20% 拦截', async () => {
    const wrapper = mountDialog({
      record: record({ baseEstimatedHours: 100, bufferHours: 19.99 }),
    })
    await settle()
    await save(wrapper)
    expect(mocks.updateStageHuman).not.toHaveBeenCalled()

    await setNumber(wrapper, 1, 20)
    await save(wrapper)
    expect(mocks.updateStageHuman).toHaveBeenCalledTimes(1)
    expect(mocks.updateStageHuman.mock.calls[0]?.[3]).toEqual({
      baseEstimatedHours: 100,
      bufferHours: 20,
      actualHours: 12,
      note: '联调',
    })
  })

  it('基础与缓冲必须成对填写', async () => {
    const missingBuffer = mountDialog({
      record: record({ baseEstimatedHours: 10, bufferHours: null }),
    })
    await settle()
    await save(missingBuffer)
    expect(mocks.updateStageHuman).not.toHaveBeenCalled()

    const missingBase = mountDialog({
      record: record({ baseEstimatedHours: null, bufferHours: 2 }),
    })
    await settle()
    await save(missingBase)
    expect(mocks.updateStageHuman).not.toHaveBeenCalled()
  })

  it('总预估超过 9999.99、实际工时越界、备注超长均拦截', async () => {
    const over = mountDialog({
      record: record({ baseEstimatedHours: 8000, bufferHours: 2000.01 }),
    })
    await settle()
    await save(over)
    expect(mocks.updateStageHuman).not.toHaveBeenCalled()

    const actual = mountDialog({ record: record({ actualHours: 10000 }) })
    await settle()
    await save(actual)
    expect(mocks.updateStageHuman).not.toHaveBeenCalled()

    const note = mountDialog({ record: record({ note: 'a'.repeat(513) }) })
    await settle()
    await save(note)
    expect(mocks.updateStageHuman).not.toHaveBeenCalled()
  })

  it('清空基础/缓冲/实际并清空备注：提交全 null，备注前后空白去掉', async () => {
    const wrapper = mountDialog()
    await settle()

    await setNumber(wrapper, 0, null)
    await setNumber(wrapper, 1, null)
    await setNumber(wrapper, 2, null)
    noteInput(wrapper).vm.$emit('update:modelValue', '  ')
    await settle()
    await save(wrapper)

    expect(mocks.updateStageHuman).toHaveBeenCalledWith(
      'PAY-12',
      'DEVELOPMENT',
      'u1',
      {
        baseEstimatedHours: null,
        bufferHours: null,
        actualHours: null,
        note: null,
      },
      '3',
    )
  })

  it('备注去掉首尾空白后提交', async () => {
    const wrapper = mountDialog()
    await settle()
    noteInput(wrapper).vm.$emit('update:modelValue', '  需要联调  ')
    await settle()
    await save(wrapper)

    const payload = mocks.updateStageHuman.mock.calls[0]?.[3] as StageHumanUpdatePayload
    expect(payload.note).toBe('需要联调')
  })

  it('409 + 8006 版本冲突：内联展示双方版本、发射 conflict、不关闭', async () => {
    const details = {
      itemKey: 'PAY-12',
      stage: 'DEVELOPMENT',
      userId: 'u1',
      yourVersion: 3,
      currentVersion: 4,
      lastModifiedAt: '2026-12-02T01:00:00Z',
    }
    mocks.updateStageHuman.mockRejectedValue(
      new ApiError({ code: 8006, message: 'conflict', status: 409, details }),
    )
    const wrapper = mountDialog()
    await settle()
    await save(wrapper)

    expect(wrapper.find('[data-test="stage-effort-conflict"]').text()).toContain(
      '你的版本 v3，当前版本 v4',
    )
    expect(wrapper.emitted('conflict')).toEqual([[details]])
    expect(wrapper.emitted('update:modelValue')).toBeUndefined()
    expect(wrapper.emitted('saved')).toBeUndefined()
    expect(mocks.success).not.toHaveBeenCalled()
  })

  it('8006 但 details 非法时仍提示冲突且不崩溃', async () => {
    mocks.updateStageHuman.mockRejectedValue(
      new ApiError({ code: 8006, message: 'conflict', status: 409, details: null }),
    )
    const wrapper = mountDialog()
    await settle()
    await save(wrapper)

    expect(wrapper.find('[data-test="stage-effort-conflict"]').text()).toContain(
      '阶段工时已被他人修改，请刷新后重试。',
    )
    expect(wrapper.emitted('conflict')).toBeUndefined()
  })

  it('其他业务错误内联展示（8008 / 8005），不关闭弹窗', async () => {
    mocks.updateStageHuman.mockRejectedValue(
      new ApiError({ code: 8008, message: 'not assigned', status: 409 }),
    )
    const wrapper = mountDialog()
    await settle()
    await save(wrapper)

    expect(wrapper.find('[data-test="stage-effort-error"]').text()).toContain(
      '该成员尚未被指派到当前阶段',
    )
    expect(wrapper.emitted('update:modelValue')).toBeUndefined()

    mocks.updateStageHuman.mockRejectedValue(
      new ApiError({ code: 8005, message: 'AI read only', status: 403 }),
    )
    await save(wrapper)
    expect(wrapper.find('[data-test="stage-effort-error"]').text()).toContain(
      'AI 阶段工时由系统自动统计，不可手工修改或移除',
    )
  })

  it('缺少当前记录时提交给出错误且不调用接口', async () => {
    const wrapper = mountDialog({ record: null })
    await settle()
    await save(wrapper)

    expect(mocks.updateStageHuman).not.toHaveBeenCalled()
    expect(wrapper.find('[data-test="stage-effort-error"]').text()).toContain('缺少阶段工时记录')
  })
})
