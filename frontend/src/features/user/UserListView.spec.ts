// SPDX-License-Identifier: MIT
/* eslint-disable vue/one-component-per-file, vue/order-in-components -- 单测内以局部桩组件替代 Element Plus */
import { describe, expect, it, vi, beforeEach } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import {
  computed,
  defineComponent,
  h,
  inject,
  nextTick,
  provide,
  type ComputedRef,
  type PropType,
} from 'vue'
import { QueryClient, VueQueryPlugin } from '@tanstack/vue-query'
import { createPinia, setActivePinia } from 'pinia'

const mocks = vi.hoisted(() => ({
  listUsers: vi.fn(),
  createUser: vi.fn(),
  updateUser: vi.fn(),
}))

vi.mock('@/api/users', () => ({
  listUsers: mocks.listUsers,
  createUser: mocks.createUser,
  updateUser: mocks.updateUser,
}))

vi.mock('element-plus', () => ({
  ElMessage: { success: vi.fn(), error: vi.fn() },
  ElMessageBox: { confirm: vi.fn(), prompt: vi.fn() },
}))

import { ApiError } from '@/api/types'
import { useAuthStore } from '@/stores/auth'
import type { UserRecord } from '@/api/users'
import UserListView from './UserListView.vue'

/** `el-table` 桩：把 rows 通过 provide 交给列桩，列桩逐行渲染自己的 slot。 */
const tableRowsKey = Symbol('tableRows')

const ElTableStub = defineComponent({
  props: {
    data: { type: Array as PropType<Record<string, unknown>[]>, default: () => [] },
  },
  setup(props, { slots }) {
    provide(
      tableRowsKey,
      computed(() => props.data),
    )
    return () => h('div', { class: 'table' }, slots.default?.())
  },
})

const ElTableColumnStub = defineComponent({
  props: { label: { type: String, default: '' } },
  setup(props, { slots }) {
    const rows = inject<ComputedRef<Record<string, unknown>[]>>(tableRowsKey)
    return () =>
      h(
        'div',
        { class: 'column', 'data-label': props.label },
        (rows?.value ?? []).map((row) =>
          h(
            'div',
            { class: 'cell', 'data-row-id': String(row.id ?? '') },
            slots.default?.({ row }),
          ),
        ),
      )
  },
})

const ElDialogStub = defineComponent({
  props: {
    modelValue: { type: Boolean, default: false },
    title: { type: String, default: '' },
  },
  emits: ['update:modelValue', 'closed'],
  setup(props, { slots }) {
    return () =>
      props.modelValue
        ? h('div', { class: 'dialog', 'data-title': props.title }, [
            slots.default?.(),
            slots.footer?.(),
          ])
        : null
  },
})

const ElFormStub = defineComponent({
  methods: {
    validate: () => Promise.resolve(true),
  },
  setup(_, { slots }) {
    return () => h('form', slots.default?.())
  },
})

const ElSwitchStub = defineComponent({
  props: {
    modelValue: { type: Boolean, default: false },
    disabled: { type: Boolean, default: false },
  },
  emits: ['update:modelValue'],
  setup(props, { emit }) {
    return () =>
      h('button', {
        class: 'switch',
        disabled: props.disabled,
        'data-checked': String(props.modelValue),
        onClick: () => {
          if (!props.disabled) {
            emit('update:modelValue', !props.modelValue)
          }
        },
      })
  },
})

const stubs = {
  'el-table': ElTableStub,
  'el-table-column': ElTableColumnStub,
  'el-card': { template: '<div class="card"><slot /></div>' },
  'el-tag': { template: '<span class="tag"><slot /></span>' },
  'el-button': {
    props: ['loading', 'disabled'],
    emits: ['click'],
    template: '<button :disabled="disabled" @click="$emit(\'click\')"><slot /></button>',
  },
  'el-input': {
    props: ['modelValue'],
    emits: ['update:modelValue'],
    template: '<input :value="modelValue" />',
  },
  'el-select': { template: '<div class="select"><slot /></div>' },
  'el-option': { template: '<div class="option" />' },
  'el-checkbox': { template: '<input type="checkbox" class="checkbox" />' },
  'el-pagination': {
    name: 'ElPagination',
    props: ['currentPage', 'pageSize', 'pageSizes', 'size', 'layout', 'total'],
    emits: ['update:current-page', 'size-change'],
    template: '<div class="pagination" />',
  },
  'el-dropdown': { template: '<div class="dropdown"><slot /><slot name="dropdown" /></div>' },
  'el-dropdown-menu': { template: '<div class="dropdown-menu"><slot /></div>' },
  'el-dropdown-item': {
    emits: ['click'],
    template: '<button class="dropdown-item" @click="$emit(\'click\')"><slot /></button>',
  },
  'el-dialog': ElDialogStub,
  'el-form': ElFormStub,
  'el-form-item': {
    props: ['label'],
    template:
      '<div class="form-item"><span class="form-item__label">{{ label }}</span><slot /></div>',
  },
  'el-switch': ElSwitchStub,
  'el-alert': {
    props: ['title', 'type'],
    template: '<div class="alert" role="alert">{{ title }}</div>',
  },
}

const ADMIN_ROW: UserRecord = {
  id: '1',
  username: 'admin',
  displayName: '管理员',
  email: 'admin@example.com',
  status: 'ACTIVE',
  systemAdmin: true,
  lastLoginAt: null,
  createdAt: null,
}

const ALICE_ROW: UserRecord = {
  id: '2',
  username: 'alice',
  displayName: '爱丽丝',
  email: 'alice@example.com',
  status: 'ACTIVE',
  systemAdmin: false,
  lastLoginAt: null,
  createdAt: null,
}

function mountView(): { wrapper: ReturnType<typeof mount>; queryClient: QueryClient } {
  const queryClient = new QueryClient({
    defaultOptions: { queries: { retry: false }, mutations: { retry: false } },
  })
  const pinia = createPinia()
  setActivePinia(pinia)
  useAuthStore().user = {
    id: '1',
    username: 'admin',
    displayName: '管理员',
    systemAdmin: true,
  }
  const wrapper = mount(UserListView, {
    global: {
      plugins: [pinia, [VueQueryPlugin, { queryClient }]],
      stubs,
      directives: { loading: {} },
    },
  })
  return { wrapper, queryClient }
}

async function settle(): Promise<void> {
  await flushPromises()
  await nextTick()
}

/** 通过行 id 找到「更多操作」里的编辑按钮并打开弹窗。 */
async function openEdit(wrapper: ReturnType<typeof mount>, id: string): Promise<void> {
  const button = wrapper
    .findAll(`[data-row-id="${id}"]`)
    .flatMap((cell) => cell.findAll('button'))
    .find((candidate) => candidate.text() === '编辑资料')
  expect(button).toBeTruthy()
  await button!.trigger('click')
  await settle()
}

async function clickSave(wrapper: ReturnType<typeof mount>): Promise<void> {
  const button = wrapper.findAll('button').find((candidate) => candidate.text() === '保存')
  expect(button).toBeTruthy()
  await button!.trigger('click')
  await settle()
}

describe('UserListView 管理员标记', () => {
  beforeEach(() => {
    mocks.listUsers.mockReset()
    mocks.createUser.mockReset()
    mocks.updateUser.mockReset()
    mocks.listUsers.mockResolvedValue({
      list: [ADMIN_ROW, ALICE_ROW],
      total: 2,
      page: 1,
      size: 20,
    })
  })

  it('编辑弹窗开关初始值为该用户当前管理员标记', async () => {
    const { wrapper } = mountView()
    await settle()
    await openEdit(wrapper, '2')

    const toggle = wrapper.find('[data-test="edit-system-admin"]')
    expect(toggle.exists()).toBe(true)
    expect(toggle.attributes('data-checked')).toBe('false')
    expect(toggle.attributes('disabled')).toBeUndefined()
  })

  it('不能修改自己的管理员标记', async () => {
    const { wrapper } = mountView()
    await settle()
    await openEdit(wrapper, '1')

    const toggle = wrapper.find('[data-test="edit-system-admin"]')
    expect(toggle.attributes('data-checked')).toBe('true')
    expect(toggle.attributes('disabled')).toBeDefined()
    expect(wrapper.text()).toContain('不能修改自己的管理员标记')

    await toggle.trigger('click')
    expect(
      wrapper.find('[data-test="edit-system-admin"]').attributes('data-checked'),
    ).toBe('true')
  })

  it('提交时随 UserUpdateRequest 发送 systemAdmin', async () => {
    mocks.updateUser.mockImplementation((id: string, body: Record<string, unknown>) =>
      Promise.resolve({ ...(id === '2' ? ALICE_ROW : ADMIN_ROW), ...body }),
    )
    const { wrapper } = mountView()
    await settle()
    await openEdit(wrapper, '2')

    await wrapper.find('[data-test="edit-system-admin"]').trigger('click')
    await settle()
    expect(wrapper.find('[data-test="edit-system-admin"]').attributes('data-checked')).toBe(
      'true',
    )

    await clickSave(wrapper)

    expect(mocks.updateUser).toHaveBeenCalledTimes(1)
    expect(mocks.updateUser).toHaveBeenCalledWith('2', {
      displayName: '爱丽丝',
      email: 'alice@example.com',
      systemAdmin: true,
    })
    expect(wrapper.find('.dialog').exists()).toBe(false)
  })

  it('后端 2022 时在弹窗内显示错误且保持打开', async () => {
    mocks.updateUser.mockRejectedValue(
      new ApiError({ code: 2022, message: 'LAST_ADMIN_PROTECTED' }),
    )
    const { wrapper } = mountView()
    await settle()
    await openEdit(wrapper, '2')

    await clickSave(wrapper)

    expect(mocks.updateUser).toHaveBeenCalledTimes(1)
    expect(wrapper.find('.dialog').exists()).toBe(true)
    expect(wrapper.find('.alert').text()).toBe('至少保留一个系统管理员，该操作被拒绝')
  })

  it('不暴露内部编号，支持 KPI 与分段控件筛选状态及分页 size 切换', async () => {
    const { wrapper } = mountView()
    await settle()

    expect(wrapper.text()).not.toContain('FR-USER-01')
    expect(wrapper.find('[data-test="user-kpi-strip"]').exists()).toBe(true)

    const pagination = wrapper.findComponent({ name: 'ElPagination' })
    expect(pagination.props('size')).toBe('small')
    expect(pagination.props('layout')).toContain('sizes')

    await wrapper.find('[data-test="user-status-disabled"]').trigger('click')
    await settle()
    expect(mocks.listUsers).toHaveBeenLastCalledWith({
      keyword: undefined,
      status: 'DISABLED',
      page: 1,
      size: 10,
    })

    pagination.vm.$emit('size-change', 20)
    await settle()
    expect(mocks.listUsers).toHaveBeenLastCalledWith({
      keyword: undefined,
      status: 'DISABLED',
      page: 1,
      size: 20,
    })

    // 点击 KPI 卡片可快速切换状态筛选
    await wrapper.find('[data-test="kpi-active"]').trigger('click')
    await settle()
    expect(mocks.listUsers).toHaveBeenLastCalledWith({
      keyword: undefined,
      status: 'ACTIVE',
      page: 1,
      size: 20,
    })
  })

  it('空列表时区间显示 0–0 且展示本人徽标与缺省邮箱文案', async () => {
    mocks.listUsers.mockResolvedValueOnce({
      list: [{ ...ADMIN_ROW, email: null }],
      total: 1,
      page: 1,
      size: 10,
    })
    const { wrapper } = mountView()
    await settle()

    expect(wrapper.find('.self-pill').text()).toBe('我')
    expect(wrapper.text()).toContain('未填写')

    // 切换到停用且返回空列表时，区间应为 0–0
    mocks.listUsers.mockResolvedValueOnce({
      list: [],
      total: 0,
      page: 1,
      size: 10,
    })
    await wrapper.find('[data-test="user-status-disabled"]').trigger('click')
    await settle()
    expect(wrapper.find('.table-foot__info').text()).toContain('0–0')
  })
})
