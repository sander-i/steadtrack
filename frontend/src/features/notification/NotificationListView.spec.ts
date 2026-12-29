// SPDX-License-Identifier: MIT
import { describe, expect, it, vi, beforeEach } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { nextTick } from 'vue'
import { QueryClient, VueQueryPlugin } from '@tanstack/vue-query'

const mocks = vi.hoisted(() => ({
  listNotifications: vi.fn(),
  fetchUnreadCount: vi.fn(),
  markAllRead: vi.fn(),
  markRead: vi.fn(),
  deleteNotification: vi.fn(),
  listProjects: vi.fn(),
  routerPush: vi.fn(),
  routerReplace: vi.fn(),
  routeQuery: {} as Record<string, unknown>,
}))

vi.mock('@/api/notifications', () => ({
  listNotifications: mocks.listNotifications,
  fetchUnreadCount: mocks.fetchUnreadCount,
  markAllRead: mocks.markAllRead,
  markRead: mocks.markRead,
  deleteNotification: mocks.deleteNotification,
}))

vi.mock('@/api/projects', () => ({
  listProjects: mocks.listProjects,
}))

vi.mock('vue-router', () => ({
  useRouter: () => ({ push: mocks.routerPush, replace: mocks.routerReplace }),
  useRoute: () => ({ query: mocks.routeQuery }),
}))

import NotificationListView from './NotificationListView.vue'

const stubs = {
  'el-select': {
    name: 'ElSelect',
    props: ['modelValue'],
    emits: ['update:modelValue', 'change'],
    template: '<div class="select"><slot /></div>',
  },
  'el-option': { template: '<div />' },
  'el-button': {
    props: ['disabled', 'loading'],
    emits: ['click'],
    template: '<button :disabled="disabled" @click="$emit(\'click\')"><slot /></button>',
  },
  'el-skeleton': { template: '<div class="skeleton" />' },
  'el-empty': {
    props: ['description'],
    template: '<div class="empty">{{ description }}</div>',
  },
  'el-alert': {
    props: ['title', 'description'],
    template: '<div class="alert">{{ title }} {{ description }}</div>',
  },
  'el-pagination': {
    name: 'ElPagination',
    props: ['currentPage', 'pageSize', 'total'],
    emits: ['current-change', 'size-change'],
    template: '<div class="pagination" />',
  },
}

function mountView(): ReturnType<typeof mount> {
  const queryClient = new QueryClient({
    defaultOptions: { queries: { retry: false }, mutations: { retry: false } },
  })
  return mount(NotificationListView, {
    global: {
      plugins: [[VueQueryPlugin, { queryClient }]],
      stubs,
    },
  })
}

function notificationRow(overrides: Record<string, unknown> = {}): Record<string, unknown> {
  return {
    id: '1',
    type: 'MENTIONED',
    title: '张三 提到了你',
    body: '请确认',
    link: '/projects/PAY/items/PAY-1',
    read: false,
    createdAt: '2026-12-07T10:00:00Z',
    ...overrides,
  }
}

describe('NotificationListView', () => {
  beforeEach(() => {
    mocks.listNotifications.mockReset()
    mocks.fetchUnreadCount.mockReset()
    mocks.fetchUnreadCount.mockResolvedValue({ unread: 0 })
    mocks.markAllRead.mockReset()
    mocks.markRead.mockReset()
    mocks.deleteNotification.mockReset()
    mocks.listProjects.mockReset()
    mocks.routerPush.mockReset()
    mocks.routerReplace.mockReset()
    mocks.routeQuery = {}
    mocks.listProjects.mockResolvedValue({ list: [], total: 0, page: 1, size: 100 })
    mocks.markAllRead.mockResolvedValue({ updated: 3 })
  })

  async function settle(): Promise<void> {
    await flushPromises()
    await nextTick()
  }

  it('空态显示提示', async () => {
    mocks.listNotifications.mockResolvedValue({ list: [], total: 0, page: 1, size: 20 })
    const wrapper = mountView()
    await settle()
    expect(wrapper.find('.empty').text()).toBe('收件箱是空的')
  })

  it('有数据时渲染通知行', async () => {
    mocks.listNotifications.mockResolvedValue({
      list: [notificationRow()],
      total: 1,
      page: 1,
      size: 20,
    })
    const wrapper = mountView()
    await settle()
    expect(wrapper.findAll('[data-test="notification-row"]')).toHaveLength(1)
    expect(wrapper.text()).toContain('张三 提到了你')
  })

  it('AI 失败通知展示语义徽标与友好异常摘要', async () => {
    mocks.listNotifications.mockResolvedValue({
      list: [
        notificationRow({
          id: 'ai-1',
          type: 'AI_AUTOMATION',
          title: 'AI 自动化执行失败 · STEADTRACK-51',
          body: 'Exception calling executor endpoint: status code 500',
          projectKey: 'STEADTRACK',
          itemKey: 'STEADTRACK-51',
        }),
      ],
      total: 1,
      page: 1,
      size: 20,
    })
    const wrapper = mountView()
    await settle()
    expect(wrapper.find('.notif-status-badge.is-err').text()).toBe('执行失败')
    expect(wrapper.find('.notif-error-pill').text()).toContain('异常详情')
    expect(wrapper.text()).not.toContain('Exception calling')
  })

  it('全部已读调用 markAllRead', async () => {
    mocks.listNotifications.mockResolvedValue({
      list: [notificationRow({ type: 'COMMENTED', title: '新评论', link: '/x' })],
      total: 1,
      page: 1,
      size: 20,
    })
    const wrapper = mountView()
    await settle()
    const buttons = wrapper.findAll('button')
    const markAllButton = buttons.find((button) => button.text() === '全部已读')
    expect(markAllButton).toBeTruthy()
    await markAllButton!.trigger('click')
    await settle()
    expect(mocks.markAllRead).toHaveBeenCalledTimes(1)
  })

  it('从 URL 还原筛选、页码与页大小', async () => {
    mocks.routeQuery = {
      status: 'unread',
      project: 'PAY',
      type: 'MENTIONED,COMMENTED',
      page: '2',
      size: '50',
    }
    mocks.listNotifications.mockResolvedValue({
      list: [notificationRow()],
      total: 120,
      page: 2,
      size: 50,
    })
    const wrapper = mountView()
    await settle()

    expect(mocks.listNotifications).toHaveBeenCalledWith({
      status: 'unread',
      project: 'PAY',
      type: 'MENTIONED,COMMENTED',
      page: 2,
      size: 50,
    })
    expect(wrapper.find('[data-test="inbox-tab-unread"]').classes()).toContain('is-active')
    const pagination = wrapper.findComponent({ name: 'ElPagination' })
    expect(pagination.props('currentPage')).toBe(2)
    expect(pagination.props('pageSize')).toBe(50)
  })

  it('切换未读与 AI 自动化视图写回 URL 并重置页码', async () => {
    mocks.routeQuery = { status: 'all', page: '3' }
    mocks.listNotifications.mockResolvedValue({
      list: [],
      total: 60,
      page: 3,
      size: 20,
    })
    const wrapper = mountView()
    await settle()

    await wrapper.find('[data-test="inbox-tab-unread"]').trigger('click')
    await settle()
    expect(mocks.routerReplace).toHaveBeenCalledWith({ query: { status: 'unread' } })

    await wrapper.find('[data-test="inbox-tab-ai"]').trigger('click')
    await settle()
    expect(mocks.routerReplace).toHaveBeenLastCalledWith({ query: { type: 'AI_AUTOMATION' } })
  })

  it('翻页与页大小变更分别写回 URL', async () => {
    mocks.routeQuery = { page: '2' }
    mocks.listNotifications.mockResolvedValue({
      list: [notificationRow()],
      total: 100,
      page: 2,
      size: 20,
    })
    const wrapper = mountView()
    await settle()

    const pagination = wrapper.findComponent({ name: 'ElPagination' })
    pagination.vm.$emit('current-change', 3)
    await settle()
    expect(mocks.routerReplace).toHaveBeenCalledWith({ query: { page: '3' } })

    pagination.vm.$emit('size-change', 50)
    await settle()
    // 页大小变化回到第 1 页（默认值不写入 URL）。
    expect(mocks.routerReplace).toHaveBeenLastCalledWith({ query: { size: '50' } })
  })

  it('列表加载失败时显示错误提示并隐藏底部分页，点击重试可重新拉取', async () => {
    mocks.listNotifications.mockRejectedValueOnce(new Error('network error'))
    const wrapper = mountView()
    await settle()

    expect(wrapper.find('[data-test="inbox-error"]').exists()).toBe(true)
    expect(wrapper.find('.notif-foot').exists()).toBe(false)

    mocks.listNotifications.mockResolvedValueOnce({
      list: [notificationRow()],
      total: 1,
      page: 1,
      size: 20,
    })
    await wrapper.find('[data-test="inbox-retry"]').trigger('click')
    await settle()

    expect(wrapper.find('[data-test="inbox-error"]').exists()).toBe(false)
    expect(wrapper.findAll('[data-test="notification-row"]')).toHaveLength(1)
  })

  it('存在附加筛选条件时显示重置按钮，点击清空全部筛选', async () => {
    mocks.routeQuery = { status: 'unread', project: 'PAY', type: 'AI_AUTOMATION' }
    mocks.listNotifications.mockResolvedValue({
      list: [notificationRow()],
      total: 1,
      page: 1,
      size: 20,
    })
    const wrapper = mountView()
    await settle()

    const resetBtn = wrapper.find('[data-test="inbox-reset-filters"]')
    expect(resetBtn.exists()).toBe(true)
    await resetBtn.trigger('click')
    await settle()
    expect(mocks.routerReplace).toHaveBeenCalledWith({ query: {} })
  })
})
