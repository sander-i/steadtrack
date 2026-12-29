// SPDX-License-Identifier: MIT
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { nextTick } from 'vue'
import { QueryClient, VueQueryPlugin } from '@tanstack/vue-query'
import type {
  WorkItemCreatePayload,
  WorkItemPatchPayload,
  WorkItemResponse,
} from '@/api/workitems'
import { REQUIREMENT_ESTIMATE_HINT, REQUIREMENT_ESTIMATE_TOOLTIP } from './stageEffortValidation'

const mocks = vi.hoisted(() => ({
  createWorkItem: vi.fn(),
  patchWorkItem: vi.fn(),
  listWorkItemFacets: vi.fn(),
  listIterations: vi.fn(),
  listMilestones: vi.fn(),
  success: vi.fn(),
  error: vi.fn(),
}))

vi.mock('@/api/workitems', () => ({
  createWorkItem: mocks.createWorkItem,
  patchWorkItem: mocks.patchWorkItem,
  listWorkItemFacets: mocks.listWorkItemFacets,
}))

vi.mock('@/api/iterations', () => ({
  listIterations: mocks.listIterations,
  listMilestones: mocks.listMilestones,
}))

vi.mock('element-plus', async () => {
  const actual = await vi.importActual<typeof import('element-plus')>('element-plus')
  return {
    ...actual,
    ElMessage: { success: mocks.success, warning: vi.fn(), error: mocks.error },
  }
})

import ItemFormDialog from './ItemFormDialog.vue'

interface RuleLike {
  required?: boolean
  message?: string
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
      '<div v-if="modelValue" class="dialog"><div class="dialog-title">{{ title }}</div><slot /><slot name="footer" /></div>',
  },
  'el-alert': { template: '<div class="alert" />' },
  'el-form': {
    props: ['model', 'rules'],
    methods: {
      validate(): Promise<boolean> {
        const model = (this as unknown as { model: Record<string, unknown> }).model
        const rules = (this as unknown as { rules: Record<string, RuleLike[]> }).rules
        for (const [field, fieldRules] of Object.entries(rules)) {
          for (const rule of fieldRules) {
            if (
              rule.required &&
              (model[field] === undefined || model[field] === null || model[field] === '')
            ) {
              return Promise.reject(new Error(rule.message || 'required'))
            }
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
    inheritAttrs: false,
    props: ['label'],
    template: '<div class="form-item" v-bind="$attrs" :data-label="label"><slot /></div>',
  },
  'el-input': {
    name: 'ElInput',
    inheritAttrs: false,
    props: ['modelValue', 'type'],
    emits: ['update:modelValue'],
    template: '<input class="text-input" :value="modelValue" v-bind="$attrs" readonly />',
  },
  'el-input-number': {
    name: 'ElInputNumber',
    inheritAttrs: false,
    props: ['modelValue'],
    emits: ['update:modelValue'],
    template: '<input class="number-input" :value="modelValue" v-bind="$attrs" readonly />',
  },
  'el-select': {
    name: 'ElSelect',
    props: ['modelValue'],
    template: '<div class="select"><slot /></div>',
  },
  'el-option': { template: '<div class="option" />' },
  'el-date-picker': {
    props: ['modelValue'],
    template: '<input class="date-picker" :value="modelValue" readonly />',
  },
  'el-button': {
    name: 'ElButton',
    props: ['loading', 'disabled'],
    emits: ['click'],
    template:
      '<button :disabled="disabled || loading" @click="$emit(\'click\')"><slot /></button>',
  },
  ItemPerson: { template: '<span />' },
  ItemTypeTag: { props: ['type'], template: '<span class="type-tag">{{ type }}</span>' },
}

function item(overrides: Partial<WorkItemResponse> = {}): WorkItemResponse {
  return {
    id: '10',
    itemKey: 'PAY-12',
    projectKey: 'PAY',
    seq: '12',
    type: 'REQUIREMENT',
    title: '支付回调幂等',
    description: '',
    stateId: 's1',
    stateName: '待处理',
    stateCategory: 'todo',
    stateVerification: false,
    priority: 'P2',
    severity: null,
    assigneeId: null,
    assigneeName: null,
    assigneeAvatarUrl: null,
    reporterId: 'u1',
    reporterName: '张三',
    module: null,
    labels: [],
    estimateHours: 21.5,
    startDate: null,
    dueDate: null,
    affectedScope: null,
    fixVersion: null,
    version: '5',
    closedAt: null,
    createdAt: '',
    updatedAt: '',
    deletedAt: null,
    parentId: null,
    parentKey: null,
    parentTitle: null,
    parentChain: [],
    childDone: 0,
    childTotal: 0,
    childPercent: 0,
    commentCount: 0,
    iterationId: null,
    iterationName: null,
    milestoneId: null,
    milestoneName: null,
    worklogHours: 0,
    ...overrides,
  }
}

async function settle(): Promise<void> {
  await flushPromises()
  await nextTick()
}

async function mountDialog(props: {
  mode: 'create' | 'edit'
  item?: WorkItemResponse | null
  disabled?: boolean
}): Promise<ReturnType<typeof mount>> {
  const queryClient = new QueryClient({
    defaultOptions: { queries: { retry: false }, mutations: { retry: false } },
  })
  const wrapper = mount(ItemFormDialog, {
    props: { modelValue: false, projectKey: 'PAY', ...props },
    global: {
      plugins: [[VueQueryPlugin, { queryClient }]],
      stubs,
    },
  })
  // 实际使用中弹窗由关闭变为打开时 resetForm / 拉取候选项。
  await wrapper.setProps({ modelValue: true })
  await settle()
  return wrapper
}

function submit(wrapper: ReturnType<typeof mount>): Promise<void> {
  const button = wrapper
    .findAll('button')
    .find((entry) => ['创建', '保存修改'].includes(entry.text()))
  if (!button) {
    throw new Error('submit button not found')
  }
  return button.trigger('click')
}

describe('ItemFormDialog · REQUIREMENT 预估工时只读汇总（STEADTRACK-32）', () => {
  beforeEach(() => {
    mocks.createWorkItem.mockReset()
    mocks.patchWorkItem.mockReset()
    mocks.listWorkItemFacets.mockReset()
    mocks.listIterations.mockReset()
    mocks.listMilestones.mockReset()
    mocks.success.mockReset()
    mocks.error.mockReset()
    mocks.listWorkItemFacets.mockResolvedValue({ modules: [], labels: [] })
    mocks.listIterations.mockResolvedValue([])
    mocks.listMilestones.mockResolvedValue([])
    mocks.patchWorkItem.mockResolvedValue(item({ version: '6' }))
    mocks.createWorkItem.mockResolvedValue(item({ itemKey: 'PAY-13' }))
  })

  it('编辑 REQUIREMENT：预估工时显示只读自动汇总（无输入框），保存 PATCH 不发送 estimateHours', async () => {
    const wrapper = await mountDialog({ mode: 'edit', item: item() })

    const field = wrapper.find('[data-label="预估工时"]')
    expect(field.find('[data-test="requirement-estimate-summary"]').exists()).toBe(true)
    expect(field.find('[data-test="requirement-estimate-value"]').text()).toBe('21.5 小时')
    const badge = field.find('[data-test="requirement-estimate-auto"]')
    expect(badge.text()).toBe('自动汇总')
    expect(badge.attributes('title')).toBe(REQUIREMENT_ESTIMATE_TOOLTIP)
    expect(field.find('[data-test="requirement-estimate-hint"]').text()).toBe(
      REQUIREMENT_ESTIMATE_HINT,
    )
    expect(wrapper.findComponent({ name: 'ElInputNumber' }).exists()).toBe(false)

    await submit(wrapper)
    await settle()

    expect(mocks.patchWorkItem).toHaveBeenCalledTimes(1)
    const [itemKey, payload, version] = mocks.patchWorkItem.mock.calls[0] as [
      string,
      WorkItemPatchPayload,
      string,
    ]
    expect(itemKey).toBe('PAY-12')
    expect(version).toBe('5')
    expect('estimateHours' in payload).toBe(false)
    expect(payload.title).toBe('支付回调幂等')
    expect(mocks.success).toHaveBeenCalledWith('工作项「PAY-12」已保存')
  })

  it('编辑 REQUIREMENT 时预估为空展示占位符，不发送 null 覆盖', async () => {
    const wrapper = await mountDialog({
      mode: 'edit',
      item: item({ estimateHours: null }),
    })
    expect(wrapper.find('[data-test="requirement-estimate-value"]').text()).toBe('—')

    await submit(wrapper)
    await settle()
    const payload = mocks.patchWorkItem.mock.calls[0]?.[1] as WorkItemPatchPayload
    expect('estimateHours' in payload).toBe(false)
  })

  it('编辑 BUG：保留手工预估输入框，PATCH 发送 estimateHours', async () => {
    const wrapper = await mountDialog({
      mode: 'edit',
      item: item({ type: 'BUG', estimateHours: 8, severity: 'major' }),
    })

    expect(wrapper.find('[data-test="requirement-estimate-summary"]').exists()).toBe(false)
    const estimateField = wrapper.find('[data-label="预估工时"]')
    const input = estimateField.findComponent({ name: 'ElInputNumber' })
    expect(input.exists()).toBe(true)
    expect(input.props('modelValue')).toBe(8)

    input.vm.$emit('update:modelValue', 9)
    await settle()
    await submit(wrapper)
    await settle()

    const payload = mocks.patchWorkItem.mock.calls[0]?.[1] as WorkItemPatchPayload
    expect(payload.estimateHours).toBe(9)
  })

  it('编辑 TASK：预估工时仍为手工输入', async () => {
    const wrapper = await mountDialog({
      mode: 'edit',
      item: item({ type: 'TASK', estimateHours: 3 }),
    })

    expect(wrapper.find('[data-test="requirement-estimate-summary"]').exists()).toBe(false)
    expect(
      wrapper.find('[data-label="预估工时"]').findComponent({ name: 'ElInputNumber' }).exists(),
    ).toBe(true)
  })

  it('新建 REQUIREMENT 仍可填写初始预估，创建请求携带 estimateHours', async () => {
    const wrapper = await mountDialog({ mode: 'create' })

    expect(wrapper.find('[data-test="requirement-estimate-summary"]').exists()).toBe(false)
    const titleInput = wrapper
      .find('[data-label="标题"]')
      .findComponent({ name: 'ElInput' })
    titleInput.vm.$emit('update:modelValue', '新增需求')
    const estimateInput = wrapper
      .find('[data-label="预估工时"]')
      .findComponent({ name: 'ElInputNumber' })
    estimateInput.vm.$emit('update:modelValue', 4)
    await settle()

    await submit(wrapper)
    await settle()

    expect(mocks.createWorkItem).toHaveBeenCalledTimes(1)
    const [projectKey, payload] = mocks.createWorkItem.mock.calls[0] as [
      string,
      WorkItemCreatePayload,
    ]
    expect(projectKey).toBe('PAY')
    expect(payload.title).toBe('新增需求')
    expect(payload.type).toBe('REQUIREMENT')
    expect(payload.estimateHours).toBe(4)
    expect(mocks.patchWorkItem).not.toHaveBeenCalled()
  })
})
