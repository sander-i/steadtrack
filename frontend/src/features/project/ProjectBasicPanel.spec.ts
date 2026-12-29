// SPDX-License-Identifier: MIT
import { beforeEach, describe, expect, it, vi } from 'vitest'
/* eslint-disable vue/one-component-per-file -- 测试用的 Element Plus 最小 stub */
import { flushPromises, mount } from '@vue/test-utils'
import { computed, defineComponent, h, nextTick } from 'vue'
import { QueryClient, VueQueryPlugin } from '@tanstack/vue-query'
import type { MemberResponse } from '@/api/projects'

const mocks = vi.hoisted(() => ({
  listMembers: vi.fn(),
  updateProject: vi.fn(),
  archiveProject: vi.fn(),
  confirm: vi.fn(),
}))

vi.mock('@/api/projects', () => ({
  listMembers: mocks.listMembers,
  updateProject: mocks.updateProject,
  archiveProject: mocks.archiveProject,
}))

vi.mock('@/features/project/useProjectContext', () => ({
  useProjectContext: () => ({
    projectKey: computed(() => 'PAY'),
    project: computed(() => ({
      id: '1',
      key: 'PAY',
      name: '支付',
      description: '',
      ownerId: 'u1',
      ownerName: '甲',
      status: 'ACTIVE',
      createdAt: '',
      updatedAt: '',
    })),
    isFetching: computed(() => false),
  }),
}))

vi.mock('element-plus', async () => {
  const actual = await vi.importActual<typeof import('element-plus')>('element-plus')
  return {
    ...actual,
    ElMessage: { success: vi.fn(), warning: vi.fn(), error: vi.fn() },
    ElMessageBox: { confirm: mocks.confirm },
  }
})

import ProjectBasicPanel, { buildOwnerChangeConfirmation } from './ProjectBasicPanel.vue'

const ElSelectStub = defineComponent({
  name: 'ElSelectStub',
  props: {
    modelValue: { type: String, default: '' },
    filterable: { type: Boolean, default: false },
    disabled: { type: Boolean, default: false },
  },
  emits: ['update:modelValue'],
  setup(_props, { slots }) {
    return () => h('div', { class: 'el-select-stub' }, slots.default?.())
  },
})

const ElOptionStub = defineComponent({
  name: 'ElOptionStub',
  props: {
    label: { type: String, default: '' },
    value: { type: String, default: '' },
  },
  setup(props) {
    return () => h('div', { class: 'el-option-stub' }, props.label)
  },
})

const ElInputStub = defineComponent({
  name: 'ElInputStub',
  props: {
    modelValue: { type: String, default: '' },
    disabled: { type: Boolean, default: false },
  },
  emits: ['update:modelValue'],
  setup(props, { emit }) {
    return () =>
      h('input', {
        class: 'el-input-stub',
        value: props.modelValue,
        disabled: props.disabled,
        onInput: (event: Event) =>
          emit('update:modelValue', (event.target as HTMLInputElement).value),
      })
  },
})

const ElFormStub = defineComponent({
  name: 'ElFormStub',
  setup(_props, { slots }) {
    return () => h('form', slots.default?.())
  },
  methods: {
    validate: () => Promise.resolve(true),
  },
})

const ElFormItemStub = defineComponent({
  name: 'ElFormItemStub',
  props: { label: { type: String, default: '' } },
  setup(props, { slots }) {
    return () =>
      h('div', { class: 'el-form-item-stub', 'data-label': props.label }, slots.default?.())
  },
})

const ElButtonStub = defineComponent({
  name: 'ElButtonStub',
  props: {
    disabled: { type: Boolean, default: false },
    loading: { type: Boolean, default: false },
    type: { type: String, default: '' },
    size: { type: String, default: '' },
    plain: { type: Boolean, default: false },
  },
  emits: ['click'],
  setup(props, { slots, emit }) {
    return () =>
      h('button', { disabled: props.disabled, onClick: () => emit('click') }, slots.default?.())
  },
})

const stubs = {
  'el-alert': { template: '<div class="el-alert-stub" />' },
  'el-button': ElButtonStub,
  'el-tag': { template: '<span class="el-tag-stub"><slot /></span>' },
  'el-form': ElFormStub,
  'el-form-item': ElFormItemStub,
  'el-input': ElInputStub,
  'el-select': ElSelectStub,
  'el-option': ElOptionStub,
}

function member(overrides: Partial<MemberResponse> = {}): MemberResponse {
  return {
    userId: 'u1',
    username: 'jia',
    displayName: '甲',
    role: 'OWNER',
    joinedAt: '',
    ...overrides,
  }
}

function mountPanel(): ReturnType<typeof mount> {
  const queryClient = new QueryClient({
    defaultOptions: {
      queries: { retry: false, gcTime: Infinity },
      mutations: { retry: false },
    },
  })
  return mount(ProjectBasicPanel, {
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

function ownerSelect(wrapper: ReturnType<typeof mount>) {
  return wrapper.findComponent({ name: 'ElSelectStub' })
}

function saveButton(wrapper: ReturnType<typeof mount>) {
  const button = wrapper.findAll('button').find((entry) => entry.text() === '保存')
  expect(button).toBeTruthy()
  return button!
}

const OWNER_CHANGE_MESSAGE =
  '将由「乙」接任项目负责人，原负责人「甲」将降为普通成员并失去成员 / 状态 / 迭代管理权限。确定继续？'

describe('buildOwnerChangeConfirmation', () => {
  it('负责人未变化时不需要确认', () => {
    expect(
      buildOwnerChangeConfirmation({
        previousOwnerId: 'u1',
        previousOwnerName: '甲',
        nextOwnerId: 'u1',
        nextOwnerName: '甲',
      }),
    ).toBeNull()
  })

  it('负责人变化时给出包含降级后果的确认文案', () => {
    expect(
      buildOwnerChangeConfirmation({
        previousOwnerId: 'u1',
        previousOwnerName: '甲',
        nextOwnerId: 'u2',
        nextOwnerName: '乙',
      }),
    ).toEqual({
      title: '变更项目负责人？',
      message: OWNER_CHANGE_MESSAGE,
    })
  })

  it('名称为空时回退到用户 ID', () => {
    const confirmation = buildOwnerChangeConfirmation({
      previousOwnerId: 'u1',
      previousOwnerName: '',
      nextOwnerId: 'u2',
      nextOwnerName: '',
    })
    expect(confirmation?.message).toContain('「u2」')
    expect(confirmation?.message).toContain('「u1」')
  })

  it('缺少任一侧负责人时不触发确认', () => {
    expect(
      buildOwnerChangeConfirmation({
        previousOwnerId: '',
        previousOwnerName: '',
        nextOwnerId: 'u2',
        nextOwnerName: '乙',
      }),
    ).toBeNull()
    expect(
      buildOwnerChangeConfirmation({
        previousOwnerId: 'u1',
        previousOwnerName: '甲',
        nextOwnerId: '',
        nextOwnerName: '',
      }),
    ).toBeNull()
  })
})

describe('ProjectBasicPanel 负责人变更', () => {
  beforeEach(() => {
    for (const mock of Object.values(mocks)) {
      mock.mockReset()
    }
    mocks.listMembers.mockResolvedValue([
      member(),
      member({ userId: 'u2', username: 'yi', displayName: '乙', role: 'MEMBER' }),
    ])
    mocks.updateProject.mockResolvedValue({
      id: '1',
      key: 'PAY',
      name: '支付',
      description: '',
      ownerId: 'u2',
      ownerName: '乙',
      status: 'ACTIVE',
      createdAt: '',
      updatedAt: '',
    })
    mocks.confirm.mockResolvedValue('confirm')
  })

  it('更换负责人后保存：先弹二次确认，确认后提交新负责人', async () => {
    const wrapper = mountPanel()
    await settle()

    ownerSelect(wrapper).vm.$emit('update:modelValue', 'u2')
    await nextTick()
    await saveButton(wrapper).trigger('click')
    await settle()

    expect(mocks.confirm).toHaveBeenCalledWith(OWNER_CHANGE_MESSAGE, '变更项目负责人？', {
      type: 'warning',
      confirmButtonText: '确认变更',
      cancelButtonText: '取消',
    })
    expect(mocks.updateProject).toHaveBeenCalledWith('PAY', {
      name: '支付',
      description: '',
      ownerId: 'u2',
      bugVerificationFourEyes: true,
    })
  })

  it('取消确认：不提交，下拉回滚到原负责人', async () => {
    mocks.confirm.mockRejectedValue('cancel')
    const wrapper = mountPanel()
    await settle()

    ownerSelect(wrapper).vm.$emit('update:modelValue', 'u2')
    await nextTick()
    await saveButton(wrapper).trigger('click')
    await settle()

    expect(mocks.updateProject).not.toHaveBeenCalled()
    expect(ownerSelect(wrapper).props('modelValue')).toBe('u1')
  })

  it('负责人未变化：不弹确认，直接保存', async () => {
    const wrapper = mountPanel()
    await settle()

    await saveButton(wrapper).trigger('click')
    await settle()

    expect(mocks.confirm).not.toHaveBeenCalled()
    expect(mocks.updateProject).toHaveBeenCalledWith('PAY', {
      name: '支付',
      description: '',
      ownerId: 'u1',
      bugVerificationFourEyes: true,
    })
  })
})
