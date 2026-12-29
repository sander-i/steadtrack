// SPDX-License-Identifier: MIT
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { nextTick } from 'vue'
import { QueryClient, VueQueryPlugin } from '@tanstack/vue-query'
import type { WorklogRecord } from '@/api/worklogs'
import { todayInShanghai } from './worklogValidation'

const mocks = vi.hoisted(() => ({
  createWorklog: vi.fn(),
  updateWorklog: vi.fn(),
}))

vi.mock('@/api/worklogs', () => ({
  createWorklog: mocks.createWorklog,
  updateWorklog: mocks.updateWorklog,
}))

vi.mock('element-plus', async () => {
  const actual = await vi.importActual<typeof import('element-plus')>('element-plus')
  return {
    ...actual,
    ElMessage: { success: vi.fn(), warning: vi.fn(), error: vi.fn() },
  }
})

import WorklogDialog from './WorklogDialog.vue'

/**
 * el-form stub 会真正执行 rules 里的 validator，
 * 这样小时 / 日期校验可以在组件层面被覆盖，而不是只测纯函数。
 */
interface RuleLike {
  validator?: (
    rule: unknown,
    value: unknown,
    callback: (error?: Error) => void,
  ) => void
}

const stubs = {
  'el-dialog': {
    props: ['modelValue'],
    template: '<div class="dialog" v-if="modelValue"><slot /><slot name="footer" /></div>',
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
      clearValidate() {
        return undefined
      },
    },
    template: '<form><slot /></form>',
  },
  'el-form-item': {
    props: ['label'],
    template: '<div class="form-item" :data-label="label"><slot /></div>',
  },
  'el-date-picker': {
    props: ['modelValue'],
    template: '<input class="date-picker" :value="modelValue" readonly />',
  },
  'el-input-number': {
    name: 'ElInputNumber',
    props: ['modelValue'],
    emits: ['update:modelValue'],
    template: '<input class="number-input" :value="modelValue" readonly />',
  },
  'el-input': {
    props: ['modelValue'],
    template: '<textarea class="note-input" :value="modelValue" readonly />',
  },
  'el-button': {
    props: ['disabled', 'loading'],
    emits: ['click'],
    template: '<button :disabled="disabled" @click="$emit(\'click\')"><slot /></button>',
  },
}

function worklog(overrides: Partial<WorklogRecord> = {}): WorklogRecord {
  return {
    id: '8',
    itemKey: 'PAY-12',
    userId: 'u1',
    userName: '张三',
    workDate: '2026-12-06',
    hours: 3,
    note: '联调',
    editable: true,
    createdAt: '',
    updatedAt: '',
    ...overrides,
  }
}

function mountDialog(props: Record<string, unknown> = {}): ReturnType<typeof mount> {
  const queryClient = new QueryClient({ defaultOptions: { mutations: { retry: false } } })
  return mount(WorklogDialog, {
    props: { modelValue: true, itemKey: 'PAY-12', ...props },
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

function submitButton(wrapper: ReturnType<typeof mount>) {
  const button = wrapper
    .findAll('button')
    .find((entry) => ['登记', '保存修改'].includes(entry.text()))
  if (!button) {
    throw new Error('submit button not found')
  }
  return button
}

describe('WorklogDialog', () => {
  beforeEach(() => {
    mocks.createWorklog.mockReset()
    mocks.updateWorklog.mockReset()
    mocks.createWorklog.mockResolvedValue({ id: '1', hours: 2 })
    mocks.updateWorklog.mockResolvedValue({ id: '1', hours: 2 })
  })

  it('新建：填写小时后提交调用 createWorklog，日期不晚于今天', async () => {
    const wrapper = mountDialog()
    await settle()
    // 新建时 hours 默认空，先模拟用户输入 2 小时。
    wrapper.findComponent({ name: 'ElInputNumber' }).vm.$emit('update:modelValue', 2)
    await settle()
    await submitButton(wrapper).trigger('click')
    await settle()
    expect(mocks.createWorklog).toHaveBeenCalledTimes(1)
    const [itemKey, payload] = mocks.createWorklog.mock.calls[0] as [
      string,
      { workDate: string; hours: number },
    ]
    expect(itemKey).toBe('PAY-12')
    expect(payload.hours).toBe(2)
    // 默认日期按 Asia/Shanghai 计算，不能用 toISOString()（UTC）比较：
    // 本地 00:00–08:00 期间 UTC 还停在前一天，会误判为「晚于今天」。
    expect(payload.workDate <= todayInShanghai()).toBe(true)
  })

  it('新建：未填小时时不发起请求', async () => {
    const wrapper = mountDialog()
    await settle()
    await submitButton(wrapper).trigger('click')
    await settle()
    expect(mocks.createWorklog).not.toHaveBeenCalled()
  })

  it('编辑：提交调用 updateWorklog 并携带已有 id 与字段', async () => {
    const wrapper = mountDialog({ worklog: worklog() })
    await settle()
    await submitButton(wrapper).trigger('click')
    await settle()
    expect(mocks.updateWorklog).toHaveBeenCalledWith('8', {
      workDate: '2026-12-06',
      hours: 3,
      note: '联调',
    })
  })

  it('小时 0 拒绝：不发起请求', async () => {
    const wrapper = mountDialog({ worklog: worklog({ hours: 0 }) })
    await settle()
    await submitButton(wrapper).trigger('click')
    await settle()
    expect(mocks.updateWorklog).not.toHaveBeenCalled()
  })

  it('小时 25 拒绝：不发起请求', async () => {
    const wrapper = mountDialog({ worklog: worklog({ hours: 25 }) })
    await settle()
    await submitButton(wrapper).trigger('click')
    await settle()
    expect(mocks.updateWorklog).not.toHaveBeenCalled()
  })

  it('小时 0.5 与 24 允许', async () => {
    const half = mountDialog({ worklog: worklog({ hours: 0.5 }) })
    await settle()
    await submitButton(half).trigger('click')
    await settle()
    expect(mocks.updateWorklog).toHaveBeenCalledTimes(1)

    mocks.updateWorklog.mockClear()
    const full = mountDialog({ worklog: worklog({ hours: 24 }) })
    await settle()
    await submitButton(full).trigger('click')
    await settle()
    expect(mocks.updateWorklog).toHaveBeenCalledTimes(1)
  })

  it('未来日期拒绝：不发起请求', async () => {
    const wrapper = mountDialog({ worklog: worklog({ workDate: '2999-01-01' }) })
    await settle()
    await submitButton(wrapper).trigger('click')
    await settle()
    expect(mocks.updateWorklog).not.toHaveBeenCalled()
  })

  it('归档项目：不发请求', async () => {
    const wrapper = mountDialog({ worklog: worklog(), disabled: true })
    await settle()
    await submitButton(wrapper).trigger('click')
    await settle()
    expect(mocks.updateWorklog).not.toHaveBeenCalled()
    expect(wrapper.find('[data-test="worklog-error"]').exists()).toBe(true)
  })
})
