// SPDX-License-Identifier: MIT
import { describe, expect, it, vi, beforeEach } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { nextTick } from 'vue'
import { QueryClient, VueQueryPlugin } from '@tanstack/vue-query'

const mocks = vi.hoisted(() => ({
  fetchPreferences: vi.fn(),
  updatePreferences: vi.fn(),
  updateExtraPreferences: vi.fn(),
}))

vi.mock('@/api/preferences', () => ({
  fetchPreferences: mocks.fetchPreferences,
  updatePreferences: mocks.updatePreferences,
  updateExtraPreferences: mocks.updateExtraPreferences,
}))

import NotificationPrefs from './NotificationPrefs.vue'

const stubs = {
  'el-card': { template: '<div class="card"><slot name="header" /><slot /></div>' },
  'el-skeleton': { template: '<div class="skeleton" />' },
  'el-switch': {
    props: ['modelValue', 'disabled'],
    emits: ['update:modelValue'],
    template:
      '<button class="switch" :disabled="disabled" :data-checked="String(modelValue)" :data-disabled="String(disabled)" @click="$emit(\'update:modelValue\', !modelValue)" />',
  },
  'el-button': {
    props: ['loading'],
    emits: ['click'],
    template: '<button :data-loading="String(loading)" @click="$emit(\'click\')"><slot /></button>',
  },
}

function mountPrefs(): ReturnType<typeof mount> {
  const queryClient = new QueryClient({
    defaultOptions: { queries: { retry: false }, mutations: { retry: false } },
  })
  return mount(NotificationPrefs, {
    global: {
      plugins: [[VueQueryPlugin, { queryClient }]],
      stubs,
    },
  })
}

describe('NotificationPrefs', () => {
  beforeEach(() => {
    mocks.fetchPreferences.mockReset()
    mocks.updatePreferences.mockReset()
    mocks.updateExtraPreferences.mockReset()
    mocks.fetchPreferences.mockResolvedValue({
      listColumns: {},
      boardSettings: {},
      extra: null,
      updatedAt: null,
    })
    mocks.updatePreferences.mockResolvedValue({ listColumns: {}, boardSettings: {}, updatedAt: null })
    mocks.updateExtraPreferences.mockResolvedValue({
      listColumns: {},
      boardSettings: {},
      extra: {},
      updatedAt: null,
    })
  })

  async function settle(): Promise<void> {
    await flushPromises()
    await nextTick()
  }

  it('站内 @ 提醒开关禁用且恒开，邮件 @ 提醒可独立关闭', async () => {
    const wrapper = mountPrefs()
    await settle()
    const mention = wrapper.find('[data-test="switch-MENTIONED"]')
    expect(mention.exists()).toBe(true)
    expect((mention.element as HTMLButtonElement).disabled).toBe(true)
    expect(mention.attributes('data-checked')).toBe('true')

    const mailMention = wrapper.find('[data-test="email-switch-MENTIONED"]')
    expect(mailMention.exists()).toBe(true)
    expect((mailMention.element as HTMLButtonElement).disabled).toBe(false)
    expect(mailMention.attributes('data-checked')).toBe('true')
  })

  it('保存同时提交站内 notifications 与邮件 emailNotifications 键', async () => {
    const wrapper = mountPrefs()
    await settle()

    // 关闭站内「被指派给我」以及邮件「@提醒我」。
    await wrapper.find('[data-test="switch-ASSIGNED"]').trigger('click')
    await wrapper.find('[data-test="email-switch-MENTIONED"]').trigger('click')
    await settle()

    const saveButton = wrapper.findAll('button').find((button) => button.text() === '保存通知设置')
    expect(saveButton).toBeTruthy()
    await saveButton!.trigger('click')
    await settle()

    expect(mocks.updateExtraPreferences).toHaveBeenCalledTimes(1)
    const payload = mocks.updateExtraPreferences.mock.calls[0]?.[0] as Record<string, unknown>
    expect(Object.keys(payload)).toEqual(['notifications', 'emailNotifications'])
    expect(payload.notifications).toEqual({
      ASSIGNED: false,
      STATE_CHANGED: true,
      COMMENTED: true,
      MENTIONED: true,
      RESTORED: true,
      VERIFICATION: true,
    })
    expect(payload.emailNotifications).toEqual({
      enabled: true,
      ASSIGNED: true,
      STATE_CHANGED: true,
      COMMENTED: true,
      MENTIONED: false,
      RESTORED: true,
      VERIFICATION: true,
    })
  })

  it('关闭邮件总开关后禁用各类型邮件开关，站内开关不受影响', async () => {
    const wrapper = mountPrefs()
    await settle()

    await wrapper.find('[data-test="email-switch-enabled"]').trigger('click')
    await settle()

    const mailAssigned = wrapper.find('[data-test="email-switch-ASSIGNED"]')
    expect((mailAssigned.element as HTMLButtonElement).disabled).toBe(true)
    const inAppAssigned = wrapper.find('[data-test="switch-ASSIGNED"]')
    expect((inAppAssigned.element as HTMLButtonElement).disabled).toBe(false)
  })

  it('读取服务端已有站内与邮件偏好', async () => {
    mocks.fetchPreferences.mockResolvedValue({
      listColumns: {},
      boardSettings: {},
      extra: {
        notifications: { ASSIGNED: false, RESTORED: false },
        emailNotifications: { enabled: true, COMMENTED: false, MENTIONED: false },
      },
      updatedAt: null,
    })
    const wrapper = mountPrefs()
    await settle()
    expect(wrapper.find('[data-test="switch-ASSIGNED"]').attributes('data-checked')).toBe('false')
    expect(wrapper.find('[data-test="switch-RESTORED"]').attributes('data-checked')).toBe('false')
    expect(wrapper.find('[data-test="switch-COMMENTED"]').attributes('data-checked')).toBe('true')
    expect(wrapper.find('[data-test="email-switch-COMMENTED"]').attributes('data-checked')).toBe('false')
    expect(wrapper.find('[data-test="email-switch-MENTIONED"]').attributes('data-checked')).toBe('false')
    expect(wrapper.find('[data-test="email-switch-ASSIGNED"]').attributes('data-checked')).toBe('true')
  })
})
