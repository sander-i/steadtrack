// SPDX-License-Identifier: MIT
import { describe, expect, it, vi, beforeEach } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { nextTick } from 'vue'
import { QueryClient, VueQueryPlugin } from '@tanstack/vue-query'

const mocks = vi.hoisted(() => ({
  fetchUnreadCount: vi.fn(),
  listNotifications: vi.fn(),
  markRead: vi.fn(),
  routerPush: vi.fn(),
}))

vi.mock('@/api/notifications', () => ({
  fetchUnreadCount: mocks.fetchUnreadCount,
  listNotifications: mocks.listNotifications,
  markRead: mocks.markRead,
}))

vi.mock('vue-router', () => ({
  useRouter: () => ({ push: mocks.routerPush }),
}))

import NotificationBell from './NotificationBell.vue'

const stubs = {
  'el-popover': {
    props: ['visible'],
    emits: ['update:visible'],
    template: '<div class="popover"><slot name="reference" /><slot /></div>',
  },
  'el-skeleton': { template: '<div class="skeleton" />' },
  'el-button': {
    props: ['disabled'],
    emits: ['click'],
    template: '<button :disabled="disabled" @click="$emit(\'click\')"><slot /></button>',
  },
}

function mountBell(): ReturnType<typeof mount> {
  const queryClient = new QueryClient({
    defaultOptions: { queries: { retry: false }, mutations: { retry: false } },
  })
  return mount(NotificationBell, {
    global: {
      plugins: [[VueQueryPlugin, { queryClient }]],
      stubs,
    },
  })
}

describe('NotificationBell', () => {
  beforeEach(() => {
    mocks.fetchUnreadCount.mockReset()
    mocks.listNotifications.mockReset()
    mocks.markRead.mockReset()
    mocks.routerPush.mockReset()
    mocks.listNotifications.mockResolvedValue({ list: [], total: 0, page: 1, size: 5 })
  })

  async function settle(): Promise<void> {
    await flushPromises()
    await nextTick()
  }

  it('未读数渲染为角标', async () => {
    mocks.fetchUnreadCount.mockResolvedValue({ unread: 5 })
    const wrapper = mountBell()
    await settle()
    expect(wrapper.find('[data-test="unread-badge"]').text()).toBe('5')
  })

  it('超过 99 显示 99+', async () => {
    mocks.fetchUnreadCount.mockResolvedValue({ unread: 120 })
    const wrapper = mountBell()
    await settle()
    expect(wrapper.find('[data-test="unread-badge"]').text()).toBe('99+')
  })

  it('未读数为 0 时不渲染红点，按钮复用全局顶栏 icon-btn--top', async () => {
    mocks.fetchUnreadCount.mockResolvedValue({ unread: 0 })
    const wrapper = mountBell()
    await settle()
    expect(wrapper.find('[data-test="unread-badge"]').exists()).toBe(false)
    const trigger = wrapper.find('.bell-btn')
    expect(trigger.classes()).toContain('icon-btn')
    expect(trigger.classes()).toContain('icon-btn--top')
  })
})
