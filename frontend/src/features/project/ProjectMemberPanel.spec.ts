// SPDX-License-Identifier: MIT
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import {
  computed,
  defineComponent,
  h,
  nextTick,
  type PropType,
} from 'vue'
import { QueryClient, VueQueryPlugin } from '@tanstack/vue-query'
import type { InviteCandidate, MemberResponse } from '@/api/projects'

const mocks = vi.hoisted(() => ({
  listMembers: vi.fn(),
  addMember: vi.fn(),
  updateMember: vi.fn(),
  removeMember: vi.fn(),
  listInviteCandidates: vi.fn(),
  confirm: vi.fn(),
}))

vi.mock('@/api/projects', () => ({
  listMembers: mocks.listMembers,
  addMember: mocks.addMember,
  updateMember: mocks.updateMember,
  removeMember: mocks.removeMember,
  listInviteCandidates: mocks.listInviteCandidates,
}))

vi.mock('@/features/project/useProjectContext', () => ({
  useProjectContext: () => ({
    projectKey: computed(() => 'PAY'),
    project: computed(() => ({
      id: '1',
      key: 'PAY',
      name: '支付',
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

import ProjectMemberPanel from './ProjectMemberPanel.vue'

/* eslint-disable vue/one-component-per-file -- 测试用的 Element Plus 最小 stub */

const ElSelectStub = defineComponent({
  name: 'ElSelectStub',
  props: {
    modelValue: { type: String, default: '' },
    remoteMethod: { type: Function as PropType<(keyword: string) => void>, default: undefined },
    loading: { type: Boolean, default: false },
    filterable: { type: Boolean, default: false },
    remote: { type: Boolean, default: false },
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
  setup(props, { slots }) {
    return () => h('div', { class: 'el-option-stub' }, slots.default?.() ?? props.label)
  },
})

const ElAvatarStub = defineComponent({
  name: 'ElAvatarStub',
  props: { src: { type: String, default: '' }, size: { type: Number, default: 0 } },
  setup(props, { slots }) {
    return () => h('span', { class: 'el-avatar-stub', 'data-src': props.src }, slots.default?.())
  },
})

const ElInputStub = defineComponent({
  name: 'ElInputStub',
  props: { modelValue: { type: String, default: '' } },
  emits: ['update:modelValue'],
  setup(props, { emit }) {
    return () =>
      h('input', {
        class: 'el-input-stub',
        value: props.modelValue,
        onInput: (event: Event) =>
          emit('update:modelValue', (event.target as HTMLInputElement).value),
      })
  },
})

const ElDialogStub = defineComponent({
  name: 'ElDialogStub',
  props: { modelValue: { type: Boolean, default: false } },
  setup(props, { slots }) {
    return () =>
      props.modelValue
        ? h('div', { class: 'el-dialog-stub' }, [slots.default?.(), slots.footer?.()])
        : null
  },
})

const ElFormStub = defineComponent({
  name: 'ElFormStub',
  setup(_props, { slots }) {
    return () => h('form', slots.default?.())
  },
  methods: {
    validate: () => Promise.resolve(true),
    clearValidate: () => undefined,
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
    link: { type: Boolean, default: false },
    type: { type: String, default: '' },
    size: { type: String, default: '' },
  },
  emits: ['click'],
  setup(props, { slots, emit }) {
    return () =>
      h(
        'button',
        { disabled: props.disabled, onClick: () => emit('click') },
        slots.default?.(),
      )
  },
})

const ElAlertStub = defineComponent({
  name: 'ElAlertStub',
  props: { title: { type: String, default: '' } },
  setup(props) {
    return () => h('div', { class: 'el-alert-stub' }, props.title)
  },
})

const stubs = {
  'el-table': {
    props: { data: { type: Array as PropType<unknown[]>, default: () => [] } },
    template: '<div class="el-table-stub"><slot /></div>',
  },
  'el-table-column': { template: '<div />' },
  'el-alert': ElAlertStub,
  'el-button': ElButtonStub,
  'el-tag': { template: '<span class="el-tag-stub"><slot /></span>' },
  'el-dialog': ElDialogStub,
  'el-form': ElFormStub,
  'el-form-item': ElFormItemStub,
  'el-input': ElInputStub,
  'el-select': ElSelectStub,
  'el-option': ElOptionStub,
  'el-avatar': ElAvatarStub,
}

function candidate(overrides: Partial<InviteCandidate> = {}): InviteCandidate {
  return {
    userId: 'u2',
    username: 'zhangsan',
    displayName: '张三',
    avatarUrl: null,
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
  return mount(ProjectMemberPanel, {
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

async function openInviteDialog(wrapper: ReturnType<typeof mount>): Promise<void> {
  const trigger = wrapper.findAll('button').find((button) => button.text().includes('邀请成员'))
  expect(trigger).toBeTruthy()
  await trigger!.trigger('click')
  await settle()
}

function inviteSelect(wrapper: ReturnType<typeof mount>) {
  return wrapper.findAllComponents({ name: 'ElSelectStub' })[0]!
}

function candidateOptions(wrapper: ReturnType<typeof mount>) {
  return wrapper
    .findAllComponents({ name: 'ElOptionStub' })
    .filter((option) => option.attributes('data-test') === 'invite-candidate-option')
}

function wait(ms: number): Promise<void> {
  return new Promise((resolve) => setTimeout(resolve, ms))
}

describe('ProjectMemberPanel 邀请成员', () => {
  beforeEach(() => {
    for (const mock of Object.values(mocks)) {
      mock.mockReset()
    }
    mocks.listMembers.mockResolvedValue([])
    mocks.addMember.mockImplementation((_key: string, payload: { userId: string; role: string }) =>
      Promise.resolve<MemberResponse>({
        userId: payload.userId,
        username: 'invited',
        displayName: '被邀请人',
        role: payload.role as MemberResponse['role'],
        joinedAt: '',
      }),
    )
    mocks.listInviteCandidates.mockResolvedValue([
      candidate({ avatarUrl: 'https://cdn.example.com/a.png' }),
      candidate({ userId: 'u3', username: 'lisi', displayName: '李四' }),
    ])
  })

  it('打开弹窗先加载默认候选，选项展示 displayName（username）并映射 userId', async () => {
    const wrapper = mountPanel()
    await settle()
    await openInviteDialog(wrapper)

    expect(mocks.listInviteCandidates).toHaveBeenCalledWith('PAY', {
      keyword: undefined,
      limit: 20,
    })
    const options = candidateOptions(wrapper)
    expect(options).toHaveLength(2)
    expect(options[0]!.props('value')).toBe('u2')
    expect(options[0]!.props('label')).toBe('张三（zhangsan）')
    expect(options[1]!.props('value')).toBe('u3')
    expect(options[1]!.props('label')).toBe('李四（lisi）')
  })

  it('选中候选后展示该用户头像，提交仍调用 addMember(key, { userId, role })', async () => {
    const wrapper = mountPanel()
    await settle()
    await openInviteDialog(wrapper)

    inviteSelect(wrapper).vm.$emit('update:modelValue', 'u2')
    await nextTick()

    const selected = wrapper.find('[data-test="invite-selected"]')
    expect(selected.exists()).toBe(true)
    expect(selected.text()).toContain('张三')
    expect(selected.text()).toContain('zhangsan')
    expect(selected.find('.el-avatar-stub').attributes('data-src')).toBe(
      'https://cdn.example.com/a.png',
    )

    const inviteButton = wrapper.findAll('button').find((button) => button.text() === '邀请')
    await inviteButton!.trigger('click')
    await settle()

    expect(mocks.addMember).toHaveBeenCalledWith('PAY', { userId: 'u2', role: 'MEMBER' })
  })

  it('候选加载期间 loading 为 true，返回后填充选项', async () => {
    let resolveCandidates!: (rows: InviteCandidate[]) => void
    mocks.listInviteCandidates.mockImplementation(
      () =>
        new Promise<InviteCandidate[]>((resolve) => {
          resolveCandidates = resolve
        }),
    )
    const wrapper = mountPanel()
    await settle()
    await openInviteDialog(wrapper)

    expect(inviteSelect(wrapper).props('loading')).toBe(true)

    resolveCandidates([candidate()])
    await settle()

    expect(inviteSelect(wrapper).props('loading')).toBe(false)
    expect(candidateOptions(wrapper)).toHaveLength(1)
  })

  it('远程搜索 300ms 防抖：连续输入只发最后一次，结果值映射到 userId', async () => {
    const wrapper = mountPanel()
    await settle()
    await openInviteDialog(wrapper)

    mocks.listInviteCandidates.mockClear()
    mocks.listInviteCandidates.mockResolvedValue([
      candidate({ userId: 'u9', username: 'wangwu', displayName: '王五' }),
    ])

    const remoteMethod = inviteSelect(wrapper).props('remoteMethod') as (
      keyword: string,
    ) => void

    remoteMethod('w')
    await wait(100)
    remoteMethod('wang')
    expect(mocks.listInviteCandidates).not.toHaveBeenCalled()

    await wait(220)
    expect(mocks.listInviteCandidates).not.toHaveBeenCalled()

    await wait(200)
    expect(mocks.listInviteCandidates).toHaveBeenCalledTimes(1)
    expect(mocks.listInviteCandidates).toHaveBeenCalledWith('PAY', {
      keyword: 'wang',
      limit: 20,
    })
    await settle()

    const options = candidateOptions(wrapper)
    expect(options).toHaveLength(1)
    expect(options[0]!.props('value')).toBe('u9')

    inviteSelect(wrapper).vm.$emit('update:modelValue', 'u9')
    await nextTick()
    const inviteButton = wrapper.findAll('button').find((button) => button.text() === '邀请')
    await inviteButton!.trigger('click')
    await settle()

    expect(mocks.addMember).toHaveBeenCalledWith('PAY', { userId: 'u9', role: 'MEMBER' })
  })

  it('手动输入 ID 兜底可直接提交', async () => {
    const wrapper = mountPanel()
    await settle()
    await openInviteDialog(wrapper)

    await wrapper.find('[data-test="invite-mode-manual"]').trigger('click')
    await nextTick()

    expect(wrapper.find('[data-test="invite-user-select"]').exists()).toBe(false)
    const input = wrapper.find('[data-test="invite-manual-input"]')
    expect(input.exists()).toBe(true)
    await input.setValue('42')

    const inviteButton = wrapper.findAll('button').find((button) => button.text() === '邀请')
    await inviteButton!.trigger('click')
    await settle()

    expect(mocks.addMember).toHaveBeenCalledWith('PAY', { userId: '42', role: 'MEMBER' })
  })

  it('手动模式可切回搜索并重新加载默认候选', async () => {
    const wrapper = mountPanel()
    await settle()
    await openInviteDialog(wrapper)

    await wrapper.find('[data-test="invite-mode-manual"]').trigger('click')
    await nextTick()
    expect(wrapper.find('[data-test="invite-manual-input"]').exists()).toBe(true)

    mocks.listInviteCandidates.mockClear()
    await wrapper.find('[data-test="invite-mode-search"]').trigger('click')
    await settle()

    expect(wrapper.find('[data-test="invite-user-select"]').exists()).toBe(true)
    expect(mocks.listInviteCandidates).toHaveBeenCalledWith('PAY', {
      keyword: undefined,
      limit: 20,
    })
  })
})
