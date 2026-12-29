// SPDX-License-Identifier: MIT
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { nextTick } from 'vue'
import { QueryClient, VueQueryPlugin } from '@tanstack/vue-query'

const mocks = vi.hoisted(() => ({
  listWorklogs: vi.fn(),
  deleteWorklog: vi.fn(),
  confirm: vi.fn(),
}))

vi.mock('@/api/worklogs', () => ({
  listWorklogs: mocks.listWorklogs,
  deleteWorklog: mocks.deleteWorklog,
}))

vi.mock('element-plus', async () => {
  const actual = await vi.importActual<typeof import('element-plus')>('element-plus')
  return {
    ...actual,
    ElMessage: { success: vi.fn(), warning: vi.fn(), error: vi.fn() },
    ElMessageBox: { confirm: mocks.confirm },
  }
})

import WorklogSection from './WorklogSection.vue'

const stubs = {
  'el-skeleton': { template: '<div class="skeleton" />' },
  'el-button': {
    props: ['disabled', 'loading'],
    emits: ['click'],
    template: '<button :disabled="disabled" @click="$emit(\'click\')"><slot /></button>',
  },
  // 弹窗单独测，这里只保留 v-model 占位。
  WorklogDialog: { template: '<div class="worklog-dialog" />' },
}

function mountSection(props: Record<string, unknown>): ReturnType<typeof mount> {
  const queryClient = new QueryClient({
    defaultOptions: { queries: { retry: false }, mutations: { retry: false } },
  })
  return mount(WorklogSection, {
    props: { itemKey: 'PAY-12', ...props },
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

function makeWorklog(index: number): Record<string, unknown> {
  return {
    id: String(index),
    itemKey: 'PAY-12',
    userId: `u${index}`,
    userName: `成员${index}`,
    workDate: `2026-12-${String(index).padStart(2, '0')}`,
    hours: 1,
    note: null,
    editable: true,
    createdAt: '',
    updatedAt: '',
  }
}

describe('WorklogSection', () => {
  beforeEach(() => {
    mocks.listWorklogs.mockReset()
    mocks.deleteWorklog.mockReset()
    mocks.confirm.mockReset()
  })

  it('合计展示「已登记 / 预估」', async () => {
    mocks.listWorklogs.mockResolvedValue({
      list: [
        {
          id: '1',
          itemKey: 'PAY-12',
          userId: 'u1',
          userName: '张三',
          workDate: '2026-12-07',
          hours: 2.5,
          note: '联调',
          editable: true,
          createdAt: '',
          updatedAt: '',
        },
      ],
      totalHours: 11.75,
      estimateHours: 20,
    })
    const wrapper = mountSection({ role: 'MEMBER' })
    await settle()
    expect(wrapper.find('[data-test="worklog-total"]').text()).toBe(
      '已登记 11.75 小时 / 预估 20 小时',
    )
    expect(wrapper.findAll('[data-test="worklog-row"]')).toHaveLength(1)
  })

  it('预估为空时只显示已登记', async () => {
    mocks.listWorklogs.mockResolvedValue({ list: [], totalHours: 3, estimateHours: null })
    const wrapper = mountSection({ role: 'VIEWER', estimateHours: null })
    await settle()
    expect(wrapper.find('[data-test="worklog-total"]').text()).toBe('已登记 3 小时')
    expect(wrapper.find('[data-test="worklog-empty"]').exists()).toBe(true)
  })

  it('默认只显示最近 5 条，可展开全部并收起', async () => {
    const list = Array.from({ length: 8 }, (_, index) => makeWorklog(index + 1))
    mocks.listWorklogs.mockResolvedValue({ list, totalHours: 8, estimateHours: 40 })
    const wrapper = mountSection({ role: 'MEMBER' })
    await settle()

    expect(wrapper.findAll('[data-test="worklog-row"]')).toHaveLength(5)
    const expand = wrapper.find('[data-test="worklog-expand"]')
    expect(expand.exists()).toBe(true)
    expect(expand.text()).toBe('展开全部（8 条）')
    expect(wrapper.find('[data-test="worklog-collapse"]').exists()).toBe(false)

    await expand.trigger('click')
    await settle()
    expect(wrapper.findAll('[data-test="worklog-row"]')).toHaveLength(8)
    expect(wrapper.find('[data-test="worklog-expand"]').exists()).toBe(false)

    const collapse = wrapper.find('[data-test="worklog-collapse"]')
    expect(collapse.exists()).toBe(true)
    await collapse.trigger('click')
    await settle()
    expect(wrapper.findAll('[data-test="worklog-row"]')).toHaveLength(5)
    expect(wrapper.find('[data-test="worklog-expand"]').exists()).toBe(true)
  })

  it('不超过 5 条时不显示展开 / 收起', async () => {
    const list = Array.from({ length: 5 }, (_, index) => makeWorklog(index + 1))
    mocks.listWorklogs.mockResolvedValue({ list, totalHours: 5, estimateHours: null })
    const wrapper = mountSection({ role: 'MEMBER' })
    await settle()
    expect(wrapper.findAll('[data-test="worklog-row"]')).toHaveLength(5)
    expect(wrapper.find('[data-test="worklog-expand"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="worklog-collapse"]').exists()).toBe(false)
  })

  it('editable=false 不显示编辑 / 删除；editable=true 显示', async () => {
    mocks.listWorklogs.mockResolvedValue({
      list: [
        {
          id: '1',
          itemKey: 'PAY-12',
          userId: 'u1',
          userName: '张三',
          workDate: '2026-12-07',
          hours: 2,
          note: null,
          editable: false,
          createdAt: '',
          updatedAt: '',
        },
        {
          id: '2',
          itemKey: 'PAY-12',
          userId: 'u2',
          userName: '李四',
          workDate: '2026-12-06',
          hours: 1,
          note: '评审',
          editable: true,
          createdAt: '',
          updatedAt: '',
        },
      ],
      totalHours: 3,
      estimateHours: 8,
    })
    const wrapper = mountSection({ role: 'MEMBER' })
    await settle()
    const rows = wrapper.findAll('[data-test="worklog-row"]')
    expect(rows).toHaveLength(2)
    expect(rows[0]?.find('[data-test="worklog-edit"]').exists()).toBe(false)
    expect(rows[1]?.find('[data-test="worklog-edit"]').exists()).toBe(true)
  })

  it('无 EDIT_OWN / EDIT_ANY 时隐藏登记按钮', async () => {
    mocks.listWorklogs.mockResolvedValue({ list: [], totalHours: 0, estimateHours: null })
    const viewer = mountSection({ role: 'VIEWER' })
    await settle()
    expect(viewer.find('[data-test="worklog-create"]').exists()).toBe(false)
  })

  it('有 EDIT_OWN 时显示登记按钮，归档项目隐藏', async () => {
    mocks.listWorklogs.mockResolvedValue({ list: [], totalHours: 0, estimateHours: null })
    const member = mountSection({ role: 'MEMBER' })
    await settle()
    expect(member.find('[data-test="worklog-create"]').exists()).toBe(true)

    const archived = mountSection({ role: 'MEMBER', projectArchived: true })
    await settle()
    expect(archived.find('[data-test="worklog-create"]').exists()).toBe(false)
  })

  it('删除前确认，确认后调用 deleteWorklog', async () => {
    mocks.listWorklogs.mockResolvedValue({
      list: [
        {
          id: '9',
          itemKey: 'PAY-12',
          userId: 'u1',
          userName: '张三',
          workDate: '2026-12-07',
          hours: 2,
          note: null,
          editable: true,
          createdAt: '',
          updatedAt: '',
        },
      ],
      totalHours: 2,
      estimateHours: 8,
    })
    mocks.confirm.mockResolvedValue(true)
    mocks.deleteWorklog.mockResolvedValue(undefined)
    const wrapper = mountSection({ role: 'MEMBER' })
    await settle()
    await wrapper.find('[data-test="worklog-delete"]').trigger('click')
    await settle()
    expect(mocks.confirm).toHaveBeenCalledTimes(1)
    expect(mocks.deleteWorklog).toHaveBeenCalledWith('9')
  })
})
