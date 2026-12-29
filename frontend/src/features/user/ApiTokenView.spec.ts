// SPDX-License-Identifier: MIT
/* eslint-disable vue/one-component-per-file -- 单测内以局部桩组件替代 Element Plus */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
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

const mocks = vi.hoisted(() => ({
  listApiTokens: vi.fn(),
  listApiTokenScopes: vi.fn(),
  createApiToken: vi.fn(),
  revokeApiToken: vi.fn(),
  deleteApiToken: vi.fn(),
  revealApiToken: vi.fn(),
  messageSuccess: vi.fn(),
  messageInfo: vi.fn(),
  messageError: vi.fn(),
  confirm: vi.fn(),
}))

vi.mock('@/api/apiTokens', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@/api/apiTokens')>()
  return {
    ...actual,
    listApiTokens: mocks.listApiTokens,
    listApiTokenScopes: mocks.listApiTokenScopes,
    createApiToken: mocks.createApiToken,
    revokeApiToken: mocks.revokeApiToken,
    deleteApiToken: mocks.deleteApiToken,
    revealApiToken: mocks.revealApiToken,
  }
})

vi.mock('element-plus', () => ({
  ElMessage: {
    success: mocks.messageSuccess,
    info: mocks.messageInfo,
    error: mocks.messageError,
  },
  ElMessageBox: {
    confirm: mocks.confirm,
  },
}))

import { ApiError } from '@/api/types'
import type { ApiTokenRecord } from '@/api/apiTokens'
import {
  DELETE_ENDPOINT_UNAVAILABLE_TIP,
  NON_COPYABLE_TOKEN_TIP,
  REVEAL_ENDPOINT_UNAVAILABLE_TIP,
} from './apiTokenState'
import ApiTokenView from './ApiTokenView.vue'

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
    return () =>
      h('div', { class: 'el-table-stub', 'data-row-count': String(props.data.length) }, slots.default?.())
  },
})

const ElTableColumnStub = defineComponent({
  props: {
    label: { type: String, default: '' },
    prop: { type: String, default: '' },
  },
  setup(props, { slots }) {
    const rows = inject<ComputedRef<Record<string, unknown>[]>>(tableRowsKey)
    return () =>
      h(
        'div',
        { class: 'el-table-column-stub', 'data-label': props.label },
        (rows?.value ?? []).map((row) =>
          h(
            'div',
            { class: 'el-table-cell-stub', 'data-row-id': String(row.id ?? '') },
            slots.default ? slots.default({ row }) : String(row[props.prop] ?? ''),
          ),
        ),
      )
  },
})

const ElTooltipStub = defineComponent({
  props: {
    content: { type: String, default: '' },
    disabled: { type: Boolean, default: false },
  },
  setup(props, { slots }) {
    return () =>
      h(
        'span',
        {
          class: 'el-tooltip-stub',
          'data-tooltip-content': props.content,
          'data-tooltip-disabled': String(props.disabled),
        },
        slots.default?.(),
      )
  },
})

const stubs = {
  'el-card': { template: '<div class="el-card-stub"><slot name="header" /><slot /></div>' },
  'el-form': { template: '<form><slot /></form>' },
  'el-form-item': { template: '<div class="form-item"><slot /></div>' },
  'el-input': { props: ['modelValue'], template: '<input :value="modelValue" />' },
  'el-skeleton': { template: '<div class="skeleton" />' },
  'el-checkbox-group': { template: '<div><slot /></div>' },
  'el-checkbox': { template: '<label><slot /></label>' },
  'el-select': { template: '<div><slot /></div>' },
  'el-option': { template: '<div />' },
  'el-dialog': {
    props: ['modelValue'],
    template: '<div v-if="modelValue" class="dialog"><slot /><slot name="footer" /></div>',
  },
  'el-table': ElTableStub,
  'el-table-column': ElTableColumnStub,
  'el-tooltip': ElTooltipStub,
  'el-tag': {
    props: ['type', 'effect'],
    template: '<span class="el-tag-stub" :data-type="type" :data-effect="effect"><slot /></span>',
  },
  'el-button': {
    props: ['disabled', 'loading'],
    emits: ['click'],
    template: '<button :disabled="disabled" @click="$emit(\'click\')"><slot /></button>',
  },
}

const FIXED_NOW = new Date('2026-12-23T12:00:00.000Z')

const ACTIVE_LEGACY_TOKEN: ApiTokenRecord = {
  id: 'tok-active-legacy',
  name: '在用旧令牌',
  tokenPrefix: 'steadtrack_pat_act1',
  scopes: ['workitem:read'],
  expiresAt: '2027-02-01T00:00:00.000Z',
  lastUsedAt: '2026-12-22T10:00:00.000Z',
  revokedAt: null,
  createdAt: '2026-12-01T00:00:00.000Z',
}

const ACTIVE_COPYABLE_TOKEN: ApiTokenRecord = {
  id: 'tok-active-copy',
  name: '在用可复制令牌',
  tokenPrefix: 'steadtrack_pat_act2',
  scopes: ['workitem:read', 'workitem:write'],
  expiresAt: '2027-03-01T00:00:00.000Z',
  lastUsedAt: null,
  revokedAt: null,
  createdAt: '2026-12-20T00:00:00.000Z',
  copyable: true,
}

const ACTIVE_FALSE_COPYABLE_TOKEN: ApiTokenRecord = {
  id: 'tok-active-false-copy',
  name: '在用不可复制令牌',
  tokenPrefix: 'steadtrack_pat_act3',
  scopes: ['project:read'],
  expiresAt: null,
  lastUsedAt: null,
  revokedAt: null,
  createdAt: '2026-12-10T00:00:00.000Z',
  copyable: false,
}

const EXPIRED_TOKEN: ApiTokenRecord = {
  id: 'tok-expired',
  name: '过期令牌',
  tokenPrefix: 'steadtrack_pat_exp1',
  scopes: ['project:read'],
  expiresAt: '2026-12-10T00:00:00.000Z',
  lastUsedAt: '2026-12-05T08:00:00.000Z',
  revokedAt: null,
  createdAt: '2026-11-01T00:00:00.000Z',
}

const REVOKED_TOKEN: ApiTokenRecord = {
  id: 'tok-revoked',
  name: '已吊销令牌',
  tokenPrefix: 'steadtrack_pat_rev1',
  scopes: ['comment:write'],
  expiresAt: '2027-06-01T00:00:00.000Z',
  lastUsedAt: null,
  revokedAt: '2026-12-15T09:00:00.000Z',
  createdAt: '2026-11-15T00:00:00.000Z',
}

function mountView() {
  const queryClient = new QueryClient({
    defaultOptions: { queries: { retry: false }, mutations: { retry: false } },
  })
  const wrapper = mount(ApiTokenView, {
    global: {
      plugins: [[VueQueryPlugin, { queryClient }]],
      stubs,
    },
  })
  return { wrapper, queryClient }
}

async function settle(): Promise<void> {
  await flushPromises()
  await nextTick()
}

describe('ApiTokenView 分区展示、状态判定与交互', () => {
  beforeEach(() => {
    vi.useFakeTimers()
    vi.setSystemTime(FIXED_NOW)

    mocks.listApiTokens.mockReset()
    mocks.listApiTokenScopes.mockReset()
    mocks.createApiToken.mockReset()
    mocks.revokeApiToken.mockReset()
    mocks.deleteApiToken.mockReset()
    mocks.revealApiToken.mockReset()
    mocks.messageSuccess.mockReset()
    mocks.messageInfo.mockReset()
    mocks.messageError.mockReset()
    mocks.confirm.mockReset()

    mocks.listApiTokenScopes.mockResolvedValue([{ code: 'workitem:read', label: '工作项只读' }])
    mocks.listApiTokens.mockResolvedValue([
      ACTIVE_LEGACY_TOKEN,
      ACTIVE_COPYABLE_TOKEN,
      EXPIRED_TOKEN,
      REVOKED_TOKEN,
    ])
  })

  afterEach(() => {
    vi.useRealTimers()
  })

  it('将在用、已过期、已吊销准确分入对应分区并展示正确数量角标与默认折叠状态', async () => {
    const { wrapper } = mountView()
    await settle()

    expect(wrapper.find('[data-test="active-tokens-count"]').text()).toBe('2')
    expect(wrapper.find('[data-test="inactive-tokens-count"]').text()).toBe('2')

    const activeSection = wrapper.find('[data-test="active-tokens-section"]')
    expect(activeSection.find('[data-test="active-tokens-table"]').attributes('data-row-count')).toBe(
      '2',
    )
    expect(activeSection.text()).toContain('在用旧令牌')
    expect(activeSection.text()).toContain('在用可复制令牌')
    expect(activeSection.text()).not.toContain('过期令牌')
    expect(activeSection.text()).not.toContain('已吊销令牌')

    // 不可用区默认折叠
    const toggleBtn = wrapper.find('[data-test="inactive-tokens-toggle"]')
    expect(toggleBtn.attributes('aria-expanded')).toBe('false')
    expect(wrapper.find('[data-test="inactive-tokens-body"]').exists()).toBe(false)

    // 展开不可用区后可见已过期与已吊销记录
    await toggleBtn.trigger('click')
    await settle()

    expect(toggleBtn.attributes('aria-expanded')).toBe('true')
    const inactiveTable = wrapper.find('[data-test="inactive-tokens-table"]')
    expect(inactiveTable.exists()).toBe(true)
    expect(inactiveTable.attributes('data-row-count')).toBe('2')

    // 核对三类状态徽标：已过期不再误判为有效
    const expiredStatusTag = inactiveTable
      .find('[data-label="状态"] [data-row-id="tok-expired"] .el-tag-stub')
    expect(expiredStatusTag.text()).toBe('已过期')
    expect(expiredStatusTag.attributes('data-type')).toBe('warning')

    const revokedStatusTag = inactiveTable
      .find('[data-label="状态"] [data-row-id="tok-revoked"] .el-tag-stub')
    expect(revokedStatusTag.text()).toBe('已吊销')
    expect(revokedStatusTag.attributes('data-type')).toBe('info')

    const activeStatusTag = activeSection
      .find('[data-label="状态"] [data-row-id="tok-active-legacy"] .el-tag-stub')
    expect(activeStatusTag.text()).toBe('有效')
    expect(activeStatusTag.attributes('data-type')).toBe('success')
  })

  it('当前可用区仅显示复制与吊销按钮（无删除按钮），且 copyable 缺省/false 时禁用并提示', async () => {
    mocks.listApiTokens.mockResolvedValueOnce([
      ACTIVE_LEGACY_TOKEN,
      ACTIVE_FALSE_COPYABLE_TOKEN,
      ACTIVE_COPYABLE_TOKEN,
      EXPIRED_TOKEN,
      REVOKED_TOKEN,
    ])
    const writeTextMock = vi.fn().mockResolvedValue(undefined)
    Object.defineProperty(navigator, 'clipboard', {
      configurable: true,
      value: { writeText: writeTextMock },
    })

    const { wrapper } = mountView()
    await settle()

    const activeSection = wrapper.find('[data-test="active-tokens-section"]')
    expect(activeSection.find('[data-test="delete-token-btn"]').exists()).toBe(false)

    // copyable 缺省时禁用并展示提示
    const legacyActionCell = activeSection.find(
      '[data-label="操作"] [data-row-id="tok-active-legacy"]',
    )
    const legacyCopyBtn = legacyActionCell.find('[data-test="copy-token-btn"]')
    expect(legacyCopyBtn.exists()).toBe(true)
    expect(legacyCopyBtn.attributes('disabled')).toBeDefined()
    expect(legacyActionCell.find('.el-tooltip-stub').attributes('data-tooltip-content')).toBe(
      NON_COPYABLE_TOKEN_TIP,
    )
    expect(legacyActionCell.find('.el-tooltip-stub').attributes('data-tooltip-disabled')).toBe(
      'false',
    )
    expect(legacyActionCell.find('[data-test="revoke-token-btn"]').exists()).toBe(true)

    // copyable 显式为 false 时同样禁用并展示提示
    const falseCopyActionCell = activeSection.find(
      '[data-label="操作"] [data-row-id="tok-active-false-copy"]',
    )
    const falseCopyBtn = falseCopyActionCell.find('[data-test="copy-token-btn"]')
    expect(falseCopyBtn.attributes('disabled')).toBeDefined()
    expect(falseCopyActionCell.find('.el-tooltip-stub').attributes('data-tooltip-content')).toBe(
      NON_COPYABLE_TOKEN_TIP,
    )
    expect(falseCopyActionCell.find('.el-tooltip-stub').attributes('data-tooltip-disabled')).toBe(
      'false',
    )

    const copyableActionCell = activeSection.find(
      '[data-label="操作"] [data-row-id="tok-active-copy"]',
    )
    const copyableBtn = copyableActionCell.find('[data-test="copy-token-btn"]')
    expect(copyableBtn.attributes('disabled')).toBeUndefined()
    expect(copyableActionCell.find('.el-tooltip-stub').attributes('data-tooltip-disabled')).toBe(
      'true',
    )

    // 点击可复制按钮，后端返回完整明文时成功复制
    mocks.revealApiToken.mockResolvedValueOnce({ status: 'ready', token: 'steadtrack_pat_secret_123' })
    await copyableBtn.trigger('click')
    await settle()
    expect(mocks.revealApiToken).toHaveBeenCalledWith('tok-active-copy')
    expect(writeTextMock).toHaveBeenCalledWith('steadtrack_pat_secret_123')
    expect(mocks.messageSuccess).toHaveBeenCalledWith('令牌已复制')

    // 点击可复制按钮，接口未上线时友好提示
    mocks.revealApiToken.mockResolvedValueOnce({ status: 'unavailable' })
    await copyableBtn.trigger('click')
    await settle()
    expect(mocks.messageInfo).toHaveBeenCalledWith(REVEAL_ENDPOINT_UNAVAILABLE_TIP)

    // 点击可复制按钮，直接抛 405 时友好提示
    mocks.revealApiToken.mockRejectedValueOnce(
      new ApiError({ code: 405, status: 405, message: 'Method Not Allowed' }),
    )
    await copyableBtn.trigger('click')
    await settle()
    expect(mocks.messageInfo).toHaveBeenCalledTimes(2)

    // 取消吊销确认时不触发吊销接口
    mocks.confirm.mockRejectedValueOnce('cancel')
    await legacyActionCell.find('[data-test="revoke-token-btn"]').trigger('click')
    await settle()
    expect(mocks.revokeApiToken).not.toHaveBeenCalled()

    // 确认吊销后触发吊销接口并刷新列表（该令牌转入不可用区）
    mocks.confirm.mockResolvedValueOnce('confirm')
    mocks.revokeApiToken.mockResolvedValueOnce(undefined)
    mocks.listApiTokens.mockResolvedValueOnce([
      { ...ACTIVE_LEGACY_TOKEN, revokedAt: '2026-12-23T12:00:00.000Z' },
      ACTIVE_FALSE_COPYABLE_TOKEN,
      ACTIVE_COPYABLE_TOKEN,
      EXPIRED_TOKEN,
      REVOKED_TOKEN,
    ])
    await legacyActionCell.find('[data-test="revoke-token-btn"]').trigger('click')
    await settle()
    expect(mocks.revokeApiToken).toHaveBeenCalledWith('tok-active-legacy')
    expect(mocks.messageSuccess).toHaveBeenCalledWith('令牌已吊销')
    expect(wrapper.find('[data-test="active-tokens-count"]').text()).toBe('2')
    expect(wrapper.find('[data-test="inactive-tokens-count"]').text()).toBe('3')
  })

  it('不可用区显示删除按钮与二次确认框，并在接口未就绪（404/405）时友好提示不崩溃', async () => {
    const { wrapper } = mountView()
    await settle()

    const toggleBtn = wrapper.find('[data-test="inactive-tokens-toggle"]')
    await toggleBtn.trigger('click')
    await settle()

    const inactiveSection = wrapper.find('[data-test="inactive-tokens-section"]')
    expect(inactiveSection.find('[data-test="revoke-token-btn"]').exists()).toBe(false)
    expect(inactiveSection.find('[data-test="copy-token-btn"]').exists()).toBe(false)

    const expiredDeleteBtn = inactiveSection.find(
      '[data-label="操作"] [data-row-id="tok-expired"] [data-test="delete-token-btn"]',
    )
    const revokedDeleteBtn = inactiveSection.find(
      '[data-label="操作"] [data-row-id="tok-revoked"] [data-test="delete-token-btn"]',
    )
    expect(expiredDeleteBtn.exists()).toBe(true)
    expect(revokedDeleteBtn.exists()).toBe(true)

    // 取消确认时不发删除请求
    mocks.confirm.mockRejectedValueOnce('cancel')
    await expiredDeleteBtn.trigger('click')
    await settle()
    expect(mocks.confirm).toHaveBeenCalledTimes(1)
    expect(mocks.deleteApiToken).not.toHaveBeenCalled()

    // 确认后后端返回 unavailable -> 友好提示「后端删除接口待上线」
    mocks.confirm.mockResolvedValueOnce('confirm')
    mocks.deleteApiToken.mockResolvedValueOnce({ status: 'unavailable' })
    await expiredDeleteBtn.trigger('click')
    await settle()
    expect(mocks.deleteApiToken).toHaveBeenCalledWith('tok-expired')
    expect(mocks.messageInfo).toHaveBeenCalledWith(DELETE_ENDPOINT_UNAVAILABLE_TIP)
    expect(mocks.messageError).not.toHaveBeenCalled()

    // 确认后直接抛 404 / 405 ApiError 时也兜底提示「后端删除接口待上线」
    mocks.confirm.mockResolvedValueOnce('confirm')
    mocks.deleteApiToken.mockRejectedValueOnce(
      new ApiError({ code: 404, status: 404, message: 'Not Found' }),
    )
    await expiredDeleteBtn.trigger('click')
    await settle()
    expect(mocks.messageInfo).toHaveBeenCalledTimes(2)
    expect(mocks.messageInfo).toHaveBeenLastCalledWith(DELETE_ENDPOINT_UNAVAILABLE_TIP)

    mocks.confirm.mockResolvedValueOnce('confirm')
    mocks.deleteApiToken.mockRejectedValueOnce(
      new ApiError({ code: 405, status: 405, message: 'Method Not Allowed' }),
    )
    await revokedDeleteBtn.trigger('click')
    await settle()
    expect(mocks.deleteApiToken).toHaveBeenLastCalledWith('tok-revoked')
    expect(mocks.messageInfo).toHaveBeenCalledTimes(3)
    expect(mocks.messageInfo).toHaveBeenLastCalledWith(DELETE_ENDPOINT_UNAVAILABLE_TIP)

    // 后端返回 500 业务异常时提示错误且页面保持稳定
    mocks.confirm.mockResolvedValueOnce('confirm')
    mocks.deleteApiToken.mockRejectedValueOnce(
      new ApiError({ code: 500, status: 500, message: '服务暂不可用' }),
    )
    await revokedDeleteBtn.trigger('click')
    await settle()
    expect(mocks.messageError).toHaveBeenCalledWith('服务暂不可用')

    // 确认后删除成功时提示成功并刷新列表
    mocks.confirm.mockResolvedValueOnce('confirm')
    mocks.deleteApiToken.mockResolvedValueOnce({ status: 'deleted' })
    mocks.listApiTokens.mockResolvedValueOnce([
      ACTIVE_LEGACY_TOKEN,
      ACTIVE_COPYABLE_TOKEN,
      REVOKED_TOKEN,
    ])
    await expiredDeleteBtn.trigger('click')
    await settle()
    expect(mocks.messageSuccess).toHaveBeenCalledWith('令牌记录已删除')
    expect(wrapper.find('[data-test="inactive-tokens-count"]').text()).toBe('1')

    // 再次点击折叠按钮可收起不可用区
    await toggleBtn.trigger('click')
    await settle()
    expect(toggleBtn.attributes('aria-expanded')).toBe('false')
    expect(wrapper.find('[data-test="inactive-tokens-body"]').exists()).toBe(false)
  })

  it('空态场景：双空、仅不可用、仅可用时均展示准确计数与空态说明', async () => {
    mocks.listApiTokens.mockResolvedValueOnce([])
    const { wrapper } = mountView()
    await settle()

    expect(wrapper.find('[data-test="active-tokens-count"]').text()).toBe('0')
    expect(wrapper.find('[data-test="inactive-tokens-count"]').text()).toBe('0')
    expect(wrapper.find('[data-test="active-tokens-empty"]').text()).toContain('暂无可用令牌')

    await wrapper.find('[data-test="inactive-tokens-toggle"]').trigger('click')
    await settle()
    expect(wrapper.find('[data-test="inactive-tokens-empty"]').text()).toContain(
      '暂无已过期或已吊销的历史令牌',
    )

    // 仅存在不可用记录时，当前可用区为空态，不可用区可展开查看记录
    mocks.listApiTokens.mockResolvedValueOnce([EXPIRED_TOKEN])
    const onlyInactive = mountView()
    await settle()
    expect(onlyInactive.wrapper.find('[data-test="active-tokens-count"]').text()).toBe('0')
    expect(onlyInactive.wrapper.find('[data-test="inactive-tokens-count"]').text()).toBe('1')
    expect(onlyInactive.wrapper.find('[data-test="active-tokens-empty"]').exists()).toBe(true)
    await onlyInactive.wrapper.find('[data-test="inactive-tokens-toggle"]').trigger('click')
    await settle()
    expect(
      onlyInactive.wrapper.find('[data-test="inactive-tokens-table"]').attributes('data-row-count'),
    ).toBe('1')

    // 仅存在可用记录时，不可用区展开后展示空态说明
    mocks.listApiTokens.mockResolvedValueOnce([ACTIVE_LEGACY_TOKEN])
    const onlyActive = mountView()
    await settle()
    expect(onlyActive.wrapper.find('[data-test="active-tokens-count"]').text()).toBe('1')
    expect(onlyActive.wrapper.find('[data-test="inactive-tokens-count"]').text()).toBe('0')
    await onlyActive.wrapper.find('[data-test="inactive-tokens-toggle"]').trigger('click')
    await settle()
    expect(onlyActive.wrapper.find('[data-test="inactive-tokens-empty"]').exists()).toBe(true)
  })
})
