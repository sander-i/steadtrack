// SPDX-License-Identifier: MIT
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { nextTick } from 'vue'
import { QueryClient, VueQueryPlugin } from '@tanstack/vue-query'
import type { MemberResponse } from '@/api/projects'
import { ApiError } from '@/api/types'

const mocks = vi.hoisted(() => ({
  assignStageMembers: vi.fn(),
  success: vi.fn(),
}))

vi.mock('@/api/stageEfforts', () => ({
  assignStageMembers: mocks.assignStageMembers,
}))

vi.mock('element-plus', async () => {
  const actual = await vi.importActual<typeof import('element-plus')>('element-plus')
  return {
    ...actual,
    ElMessage: { success: mocks.success, warning: vi.fn(), error: vi.fn() },
  }
})

import StageAssignDialog from './StageAssignDialog.vue'

const stubs = {
  'el-dialog': {
    props: ['modelValue', 'title'],
    template:
      '<div v-if="modelValue" class="dialog" data-test="dialog"><div class="dialog-title">{{ title }}</div><slot /><slot name="footer" /></div>',
  },
  'el-checkbox-group': {
    name: 'ElCheckboxGroup',
    props: ['modelValue'],
    emits: ['update:modelValue'],
    template: '<div class="checkbox-group"><slot /></div>',
  },
  'el-checkbox': {
    name: 'ElCheckbox',
    props: ['value', 'disabled', 'modelValue'],
    template: '<label class="checkbox" :data-disabled="disabled" :data-value="value"><slot /></label>',
  },
  'el-button': {
    name: 'ElButton',
    props: ['loading', 'disabled'],
    emits: ['click'],
    template: '<button :disabled="disabled || loading" @click="$emit(\'click\')"><slot /></button>',
  },
}

function member(overrides: Partial<MemberResponse> = {}): MemberResponse {
  return {
    userId: 'u1',
    username: 'alice',
    displayName: '爱丽丝',
    role: 'MEMBER',
    joinedAt: '2026-01-01T00:00:00Z',
    ...overrides,
  }
}

const members: MemberResponse[] = [
  member(),
  member({ userId: 'u2', username: 'bob', displayName: '鲍勃' }),
  member({ userId: 'u3', username: 'carol', displayName: '卡罗尔' }),
]

function mountDialog(props: Record<string, unknown> = {}): ReturnType<typeof mount> {
  const queryClient = new QueryClient({ defaultOptions: { mutations: { retry: false } } })
  return mount(StageAssignDialog, {
    props: {
      modelValue: true,
      itemKey: 'PAY-12',
      stage: 'DEVELOPMENT',
      stageLabel: '开发',
      members,
      existingUserIds: ['u2'],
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

function confirmButton(wrapper: ReturnType<typeof mount>) {
  const button = wrapper.find('[data-test="stage-assign-confirm"]')
  if (!button.exists()) {
    throw new Error('confirm button not found')
  }
  return button
}

function select(wrapper: ReturnType<typeof mount>, userIds: string[]): void {
  wrapper.findComponent({ name: 'ElCheckboxGroup' }).vm.$emit('update:modelValue', userIds)
}

describe('StageAssignDialog', () => {
  beforeEach(() => {
    mocks.assignStageMembers.mockReset()
    mocks.success.mockReset()
    mocks.assignStageMembers.mockResolvedValue([{ id: '1', userId: 'u1' }])
  })

  it('展示全部项目成员；已指派成员禁选并标记「已指派」', async () => {
    const wrapper = mountDialog()
    await settle()

    expect(wrapper.find('[data-test="stage-assign-dialog"]').text()).toContain(
      '指派阶段成员 · 开发',
    )
    const existing = wrapper.find('[data-test="stage-assign-option-u2"]')
    expect(existing.attributes('data-disabled')).toBe('true')
    expect(existing.text()).toContain('已指派')
    expect(wrapper.find('[data-test="stage-assign-option-u1"]').attributes('data-disabled')).toBe(
      'false',
    )
    expect(wrapper.findAll('[data-test="stage-assign-option-u1"], [data-test="stage-assign-option-u2"], [data-test="stage-assign-option-u3"]')).toHaveLength(3)
  })

  it('未选择成员提交：内联提示且不调用接口', async () => {
    const wrapper = mountDialog()
    await settle()

    await confirmButton(wrapper).trigger('click')
    await settle()

    expect(mocks.assignStageMembers).not.toHaveBeenCalled()
    expect(wrapper.find('[data-test="stage-assign-error"]').text()).toContain(
      '请选择至少一名尚未指派的项目成员',
    )
  })

  it('多选去重并排除已指派成员后提交，成功关闭并回传记录', async () => {
    const wrapper = mountDialog()
    await settle()

    // 即使误传入已指派成员或重复成员，提交前也会清理。
    select(wrapper, ['u1', 'u1', 'u3', 'u2', 'u3'])
    await settle()
    await confirmButton(wrapper).trigger('click')
    await settle()

    expect(mocks.assignStageMembers).toHaveBeenCalledTimes(1)
    expect(mocks.assignStageMembers).toHaveBeenCalledWith('PAY-12', 'DEVELOPMENT', ['u1', 'u3'])
    expect(mocks.success).toHaveBeenCalledWith('已指派阶段成员')
    expect(wrapper.emitted('update:modelValue')).toEqual([[false]])
    expect(wrapper.emitted('assigned')).toEqual([
      [[{ id: '1', userId: 'u1' }]],
    ])
  })

  it('8007 整批失败：内联提示、不关闭、不发射 assigned', async () => {
    mocks.assignStageMembers.mockRejectedValue(
      new ApiError({ code: 8007, message: '被指派人非法', status: 400 }),
    )
    const wrapper = mountDialog()
    await settle()

    select(wrapper, ['u1'])
    await settle()
    await confirmButton(wrapper).trigger('click')
    await settle()

    expect(wrapper.find('[data-test="stage-assign-error"]').text()).toContain(
      '被指派人不存在或不是项目成员，本次指派未生效',
    )
    expect(wrapper.emitted('update:modelValue')).toBeUndefined()
    expect(wrapper.emitted('assigned')).toBeUndefined()
    expect(mocks.success).not.toHaveBeenCalled()
  })

  it.each([
    [4002, '需求已删除，无法指派阶段成员。'],
    [3003, '项目已归档，阶段工时与指派只读。'],
  ])('业务码 %s 展示对应内联提示', async (code, text) => {
    mocks.assignStageMembers.mockRejectedValue(
      new ApiError({ code, message: 'business error', status: 400 }),
    )
    const wrapper = mountDialog()
    await settle()

    select(wrapper, ['u1'])
    await settle()
    await confirmButton(wrapper).trigger('click')
    await settle()

    expect(wrapper.find('[data-test="stage-assign-error"]').text()).toContain(text)
  })

  it('无可指派成员时展示空态，提交被拦截', async () => {
    const wrapper = mountDialog({ members: [], existingUserIds: [] })
    await settle()

    expect(wrapper.find('[data-test="stage-assign-empty"]').text()).toContain('暂无可指派成员')
    await confirmButton(wrapper).trigger('click')
    await settle()
    expect(mocks.assignStageMembers).not.toHaveBeenCalled()
  })

  it('重新打开弹窗会清空上次选择与错误', async () => {
    const wrapper = mountDialog()
    await settle()

    await confirmButton(wrapper).trigger('click')
    await settle()
    expect(wrapper.find('[data-test="stage-assign-error"]').exists()).toBe(true)

    await wrapper.setProps({ modelValue: false })
    await settle()
    await wrapper.setProps({ modelValue: true })
    await settle()

    expect(wrapper.find('[data-test="stage-assign-error"]').exists()).toBe(false)
    select(wrapper, ['u3'])
    await settle()
    await confirmButton(wrapper).trigger('click')
    await settle()
    expect(mocks.assignStageMembers).toHaveBeenCalledWith('PAY-12', 'DEVELOPMENT', ['u3'])
  })
})
