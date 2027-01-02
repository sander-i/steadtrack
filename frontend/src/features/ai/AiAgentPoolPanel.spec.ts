// SPDX-License-Identifier: MIT
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { defineComponent, h } from 'vue'
import { ApiError } from '@/api/types'
import AiAgentPoolPanel from './AiAgentPoolPanel.vue'
import {
  makeAgentPoolSummary,
  makeExecutorNode,
  makeExecutorNodes,
  makeGlobalConfig,
} from './aiTestFixtures'

const mocks = vi.hoisted(() => ({
  setAiExecutorNodeManualOverride: vi.fn(),
  clearAiExecutorNodeManualOverride: vi.fn(),
  createAiExecutorNode: vi.fn(),
  updateAiExecutorNode: vi.fn(),
  deleteAiExecutorNode: vi.fn(),
  createAiExecutorEnrollCode: vi.fn(),
  listAiExecutorEnrollCodes: vi.fn(),
  revokeAiExecutorEnrollCode: vi.fn(),
  confirm: vi.fn(),
  success: vi.fn(),
  error: vi.fn(),
  warning: vi.fn(),
}))

vi.mock('@/api/ai', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@/api/ai')>()
  return {
    ...actual,
    setAiExecutorNodeManualOverride: mocks.setAiExecutorNodeManualOverride,
    clearAiExecutorNodeManualOverride: mocks.clearAiExecutorNodeManualOverride,
    createAiExecutorNode: mocks.createAiExecutorNode,
    updateAiExecutorNode: mocks.updateAiExecutorNode,
    deleteAiExecutorNode: mocks.deleteAiExecutorNode,
    createAiExecutorEnrollCode: mocks.createAiExecutorEnrollCode,
    listAiExecutorEnrollCodes: mocks.listAiExecutorEnrollCodes,
    revokeAiExecutorEnrollCode: mocks.revokeAiExecutorEnrollCode,
  }
})

vi.mock('element-plus', () => ({
  ElMessage: { success: mocks.success, error: mocks.error, warning: mocks.warning },
  ElMessageBox: { confirm: mocks.confirm },
}))

const InputStub = defineComponent({
  name: 'ElInput',
  props: {
    modelValue: { type: [String, Number], default: '' },
    type: { type: String, default: 'text' },
    disabled: { type: Boolean, default: false },
    placeholder: { type: String, default: '' },
    maxlength: { type: [Number, String], default: undefined },
    rows: { type: [Number, String], default: undefined },
    autocomplete: { type: String, default: undefined },
  },
  emits: ['update:modelValue'],
  setup(props, { emit }) {
    return () => {
      const onInput = (event: Event) =>
        emit('update:modelValue', (event.target as HTMLInputElement | HTMLTextAreaElement).value)
      if (props.type === 'textarea') {
        return h('textarea', {
          value: props.modelValue,
          disabled: props.disabled,
          placeholder: props.placeholder,
          rows: props.rows,
          onInput,
        })
      }
      return h('input', {
        type: props.type,
        value: props.modelValue,
        disabled: props.disabled,
        placeholder: props.placeholder,
        maxlength: props.maxlength,
        autocomplete: props.autocomplete,
        onInput,
      })
    }
  },
})

const stubs = {
  'el-button': {
    props: ['disabled', 'loading', 'type', 'size', 'plain', 'text'],
    emits: ['click'],
    template:
      '<button :disabled="disabled" :data-loading="loading ? \'true\' : \'false\'" @click="$emit(\'click\')"><slot /></button>',
  },
  'el-alert': {
    props: ['title', 'type', 'description'],
    template: '<div class="el-alert">{{ title }} {{ description }}</div>',
  },
  'el-skeleton': { template: '<div class="el-skeleton" />' },
  'el-input': InputStub,
  'el-empty': {
    props: ['description', 'imageSize'],
    template: '<div class="el-empty">{{ description }}</div>',
  },
  'el-tag': {
    props: ['type', 'size', 'effect'],
    template: '<span class="el-tag" :data-type="type"><slot /></span>',
  },
  'el-select': {
    props: ['modelValue', 'disabled'],
    emits: ['update:modelValue'],
    template:
      '<select :value="modelValue" :disabled="disabled" @change="$emit(\'update:modelValue\', $event.target.value)"><slot /></select>',
  },
  'el-option': {
    props: ['label', 'value'],
    template: '<option :value="value">{{ label }}</option>',
  },
  'el-input-number': {
    props: ['modelValue', 'min', 'max', 'disabled'],
    emits: ['update:modelValue'],
    template:
      '<input type="number" :value="modelValue" :disabled="disabled" @input="$emit(\'update:modelValue\', Number($event.target.value))" />',
  },
  'el-dialog': {
    props: ['modelValue', 'title', 'width', 'appendToBody'],
    emits: ['update:modelValue'],
    template:
      '<div v-if="modelValue" class="el-dialog-stub" :data-title="title"><slot /></div>',
  },
  'el-radio-group': {
    props: ['modelValue', 'size'],
    emits: ['update:modelValue'],
    template: '<div class="el-radio-group-stub" :data-value="modelValue"><slot /></div>',
  },
  'el-radio-button': {
    props: ['value', 'label'],
    template:
      '<button type="button" class="el-radio-button-stub" :data-value="value ?? label" @click="$parent?.$emit?.(\'update:modelValue\', value ?? label)"><slot /></button>',
  },
  'el-pagination': {
    props: ['currentPage', 'pageSize', 'total', 'layout', 'small', 'background'],
    emits: ['update:currentPage'],
    template: '<div class="el-pagination-stub" :data-total="total" />',
  },
}

interface PanelProps {
  config: ReturnType<typeof makeGlobalConfig> | null
  loading?: boolean
  loadError?: string
  featureDisabled?: boolean
}

function mountPanel(overrides: Partial<PanelProps> = {}) {
  return mount(AiAgentPoolPanel, {
    props: {
      config: makeGlobalConfig(),
      loading: false,
      loadError: '',
      featureDisabled: false,
      ...overrides,
    },
    global: { stubs },
  })
}

async function settle(): Promise<void> {
  await flushPromises()
}

describe('AiAgentPoolPanel', () => {
  beforeEach(() => {
    mocks.setAiExecutorNodeManualOverride.mockReset()
    mocks.clearAiExecutorNodeManualOverride.mockReset()
    mocks.createAiExecutorNode.mockReset()
    mocks.updateAiExecutorNode.mockReset()
    mocks.deleteAiExecutorNode.mockReset()
    mocks.createAiExecutorEnrollCode.mockReset()
    mocks.listAiExecutorEnrollCodes.mockReset()
    mocks.revokeAiExecutorEnrollCode.mockReset()
    mocks.listAiExecutorEnrollCodes.mockResolvedValue([])
    mocks.confirm.mockReset()
    mocks.success.mockReset()
    mocks.error.mockReset()
    mocks.warning.mockReset()
  })

  it('正常渲染汇总卡与多节点列表（状态、心跳、活跃任务、能力）', () => {
    const config = makeGlobalConfig({
      executorNodes: [
        makeExecutorNode({
          id: 'node-1',
          name: 'runner-1',
          status: 'ONLINE',
          online: true,
          lastHeartbeatAt: '2026-12-18T01:59:00Z',
          activeJobs: 2,
          capabilities: { stages: ['CODING', 'TESTING'], docker: true },
        }),
        makeExecutorNode({
          id: 'node-2',
          name: 'runner-2',
          status: 'OFFLINE',
          online: false,
          lastHeartbeatAt: null,
          activeJobs: 0,
          capabilities: {},
          heartbeatStatus: 'OFFLINE',
        }),
      ],
      agentPoolSummary: makeAgentPoolSummary({
        total: 2,
        online: 1,
        offline: 1,
        activeJobs: 2,
      }),
    })
    const wrapper = mountPanel({ config })

    expect(wrapper.get('[data-test="ai-agent-pool-title"]').text()).toBe('Agent 池')
    expect(wrapper.get('[data-test="ai-agent-pool-stat-total"] .stat-card__value').text()).toBe(
      '2',
    )
    expect(wrapper.get('[data-test="ai-agent-pool-stat-online"] .stat-card__value').text()).toBe(
      '1',
    )
    expect(wrapper.get('[data-test="ai-agent-pool-stat-offline"] .stat-card__value').text()).toBe(
      '1',
    )
    expect(
      wrapper.get('[data-test="ai-agent-pool-stat-active-jobs"] .stat-card__value').text(),
    ).toBe('2')
    expect(wrapper.get('[data-test="ai-agent-pool-stat-total"]').text()).toContain('节点总数')
    expect(wrapper.get('[data-test="ai-agent-pool-stat-online"]').text()).toContain('在线')
    expect(wrapper.get('[data-test="ai-agent-pool-stat-offline"]').text()).toContain('离线')
    expect(wrapper.get('[data-test="ai-agent-pool-stat-active-jobs"]').text()).toContain(
      '活跃任务',
    )

    const rows = wrapper.findAll('[data-test="ai-agent-pool-row"]')
    expect(rows).toHaveLength(2)
    expect(wrapper.find('[data-test="ai-agent-pool-empty"]').exists()).toBe(false)

    const online = rows[0]!
    expect(online.attributes('data-node-id')).toBe('node-1')
    expect(online.get('[data-test="ai-agent-pool-node-name"]').text()).toBe('runner-1')
    expect(online.get('[data-test="ai-agent-pool-node-id"]').text()).toBe('node-1')
    const onlineStatus = online.get('[data-test="ai-agent-pool-node-status"]')
    expect(onlineStatus.text()).toBe('在线')
    expect(onlineStatus.attributes('data-online')).toBe('true')
    expect(onlineStatus.attributes('data-status')).toBe('ONLINE')
    expect(online.get('[data-test="ai-agent-pool-node-raw-status"]').text()).toBe('ONLINE')
    const onlineHeartbeat = online.get('[data-test="ai-agent-pool-node-heartbeat"]')
    expect(onlineHeartbeat.text()).toBe('2026-12-18 09:59')
    expect(onlineHeartbeat.attributes('data-empty')).toBe('false')
    expect(online.get('[data-test="ai-agent-pool-node-heartbeat-status"]').text()).toBe(
      '心跳自检：在线',
    )
    expect(online.get('[data-test="ai-agent-pool-node-active-jobs"]').text()).toBe('2')
    const onlineCapabilities = online.get('[data-test="ai-agent-pool-node-capabilities"]')
    expect(onlineCapabilities.text()).toContain('stages：CODING、TESTING')
    expect(onlineCapabilities.text()).toContain('docker：true')

    const offline = rows[1]!
    expect(offline.attributes('data-node-id')).toBe('node-2')
    expect(offline.get('[data-test="ai-agent-pool-node-name"]').text()).toBe('runner-2')
    expect(offline.get('[data-test="ai-agent-pool-node-id"]').text()).toBe('node-2')
    const offlineStatus = offline.get('[data-test="ai-agent-pool-node-status"]')
    expect(offlineStatus.text()).toBe('离线')
    expect(offlineStatus.attributes('data-online')).toBe('false')
    expect(offlineStatus.attributes('data-status')).toBe('OFFLINE')
    expect(offline.get('[data-test="ai-agent-pool-node-raw-status"]').text()).toBe('OFFLINE')
    const offlineHeartbeat = offline.get('[data-test="ai-agent-pool-node-heartbeat"]')
    expect(offlineHeartbeat.text()).toBe('—')
    expect(offlineHeartbeat.attributes('data-empty')).toBe('true')
    expect(offline.get('[data-test="ai-agent-pool-node-heartbeat-status"]').text()).toBe(
      '心跳自检：离线',
    )
    expect(offline.get('[data-test="ai-agent-pool-node-active-jobs"]').text()).toBe('0')
    expect(offline.get('[data-test="ai-agent-pool-node-capabilities"]').text()).toBe('—')
  })

  it('能力信息：隐藏敏感 key / 嵌套脱敏、长内容截断换行安全、空能力显示 —', () => {
    const longValue = 'x'.repeat(220)
    const config = makeGlobalConfig({
      executorNodes: [
        makeExecutorNode({
          id: 'node-a',
          name: 'runner-a',
          capabilities: {
            serviceToken: 'should-not-render-token',
            apiKey: 'also-hidden-key',
            region: 'cn-east',
            stages: ['CODING', 'TESTING'],
            nested: { token: 'nested-hidden-value', zone: 'a' },
            long: longValue,
          },
        }),
        makeExecutorNode({
          id: 'node-b',
          name: 'runner-b',
          capabilities: { password: 'hidden-password-value', authorization: 'hidden-auth-value' },
        }),
        makeExecutorNode({
          id: 'node-c',
          name: 'runner-c',
          capabilities: {},
        }),
        makeExecutorNode({
          id: 'node-d',
          name: 'runner-d',
          capabilities: Object.fromEntries(
            Array.from({ length: 10 }, (_, index) => [`cap${index + 1}`, index + 1]),
          ),
        }),
      ],
    })
    const wrapper = mountPanel({ config })
    const rows = wrapper.findAll('[data-test="ai-agent-pool-row"]')

    const rich = rows[0]!.get('[data-test="ai-agent-pool-node-capabilities"]')
    expect(rich.text()).toContain('region：cn-east')
    expect(rich.text()).toContain('stages：CODING、TESTING')
    expect(rich.text()).toContain('nested：{"zone":"a"}')
    expect(rich.text()).toContain('…')
    expect(rich.text()).not.toContain(longValue)
    for (const hidden of [
      'should-not-render-token',
      'also-hidden-key',
      'nested-hidden-value',
      'serviceToken：',
      'apiKey：',
    ]) {
      expect(wrapper.text()).not.toContain(hidden)
    }

    expect(rows[1]!.get('[data-test="ai-agent-pool-node-capabilities"]').text()).toBe('—')
    expect(wrapper.text()).not.toContain('hidden-password-value')
    expect(wrapper.text()).not.toContain('hidden-auth-value')

    expect(rows[2]!.get('[data-test="ai-agent-pool-node-capabilities"]').text()).toBe('—')

    const many = rows[3]!.get('[data-test="ai-agent-pool-node-capabilities"]').text()
    expect(many).toContain('cap1：1')
    expect(many).toContain('等 10 项')

    const managerRows = wrapper.findAll('[data-test="ai-node-manager-row"]')
    expect(managerRows).toHaveLength(4)
    expect(managerRows[0]!.text()).toContain('serviceToken（已脱敏）')
    expect(managerRows[0]!.text()).toContain('apiKey（已脱敏）')
    expect(managerRows[0]!.text()).not.toContain('should-not-render-token')
    expect(managerRows[1]!.text()).toContain('password（已脱敏）')
    expect(managerRows[1]!.text()).toContain('authorization（已脱敏）')
  })

  it('无节点时展示汇总 0 与空态', () => {
    const config = makeGlobalConfig({
      executorNodes: [],
      agentPoolSummary: makeAgentPoolSummary({
        total: 0,
        online: 0,
        offline: 0,
        activeJobs: 0,
      }),
    })
    const wrapper = mountPanel({ config })
    expect(wrapper.get('[data-test="ai-agent-pool-stat-total"] .stat-card__value').text()).toBe(
      '0',
    )
    expect(wrapper.get('[data-test="ai-agent-pool-stat-online"] .stat-card__value').text()).toBe(
      '0',
    )
    expect(wrapper.get('[data-test="ai-agent-pool-stat-offline"] .stat-card__value').text()).toBe(
      '0',
    )
    expect(
      wrapper.get('[data-test="ai-agent-pool-stat-active-jobs"] .stat-card__value').text(),
    ).toBe('0')
    expect(wrapper.get('[data-test="ai-agent-pool-empty"]').text()).toContain('暂无 Agent 节点')
    expect(wrapper.find('[data-test="ai-agent-pool-list"]').exists()).toBe(false)
  })

  it('加载中展示骨架并禁用刷新按钮', () => {
    const wrapper = mountPanel({ config: null, loading: true })
    expect(wrapper.find('[data-test="ai-agent-pool-loading"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="ai-agent-pool-body"]').exists()).toBe(false)
    expect(wrapper.get('[data-test="ai-agent-pool-reload"]').attributes('disabled')).toBeDefined()
  })

  it('功能未启用时展示占位，不渲染列表', () => {
    const wrapper = mountPanel({ featureDisabled: true })
    expect(wrapper.get('[data-test="ai-agent-pool-feature-disabled"]').text()).toContain(
      'AI 自动化功能未启用',
    )
    expect(wrapper.find('[data-test="ai-agent-pool-body"]').exists()).toBe(false)
  })

  it('加载失败展示错误与重试，并触发 retry', async () => {
    const wrapper = mountPanel({ config: null, loadError: 'Agent 池加载失败' })
    expect(wrapper.get('[data-test="ai-agent-pool-load-error"]').text()).toContain(
      'Agent 池加载失败',
    )
    await wrapper.get('[data-test="ai-agent-pool-retry"]').trigger('click')
    expect(wrapper.emitted('retry')).toHaveLength(1)

    await wrapper.get('[data-test="ai-agent-pool-reload"]').trigger('click')
    expect(wrapper.emitted('retry')).toHaveLength(2)
  })

  it('config 为空时展示空态', () => {
    const wrapper = mountPanel({ config: null })
    expect(wrapper.get('[data-test="ai-agent-pool-empty-data"]').text()).toContain(
      '暂无 Agent 池数据',
    )
    expect(wrapper.find('[data-test="ai-agent-pool-body"]').exists()).toBe(false)
  })

  it('分开展示生效状态与心跳，历史 ONLINE 覆盖可查看和取消', async () => {
    const config = makeGlobalConfig({
      executorNodes: [
        makeExecutorNode({
          id: 'node-1',
          name: 'win-runner-01',
          status: 'ONLINE',
          online: false,
          heartbeatStatus: 'OFFLINE',
          manualOverride: 'OFFLINE',
          manualOverrideBy: 'u1',
          manualOverrideAt: '2026-12-18T03:00:00Z',
          manualOverrideReason: '维护窗口',
        }),
        makeExecutorNode({
          id: 'node-2',
          name: 'worker-02',
          status: 'OFFLINE',
          online: true,
          heartbeatStatus: 'OFFLINE',
          manualOverride: 'ONLINE',
          manualOverrideBy: 'u1',
          manualOverrideAt: '2026-12-18T03:05:00Z',
          manualOverrideReason: null,
        }),
      ],
      agentPoolSummary: makeAgentPoolSummary({ total: 2, online: 1, offline: 1, activeJobs: 1 }),
    })
    const wrapper = mountPanel({ config })
    const rows = wrapper.findAll('[data-test="ai-agent-pool-row"]')

    const row1 = rows[0]!
    expect(row1.get('[data-test="ai-agent-pool-node-status"]').text()).toBe('离线')
    expect(row1.get('[data-test="ai-agent-pool-node-status"]').attributes('data-online')).toBe(
      'false',
    )
    expect(row1.get('[data-test="ai-agent-pool-node-raw-status"]').text()).toBe('ONLINE')
    expect(row1.get('[data-test="ai-agent-pool-node-heartbeat-status"]').text()).toBe(
      '心跳自检：离线',
    )
    const override1 = row1.get('[data-test="ai-agent-pool-node-override"]')
    expect(override1.text()).toBe('手动覆盖：强制下线')
    expect(override1.attributes('data-override')).toBe('OFFLINE')
    expect(override1.attributes('data-override-by')).toBe('u1')
    expect(row1.get('[data-test="ai-agent-pool-node-override-reason"]').text()).toContain('维护窗口')
    expect(row1.get('[data-test="ai-agent-pool-node-override-at"]').text()).toContain(
      '2026-12-18 11:00',
    )
    expect(row1.find('[data-test="ai-agent-pool-force-online"]').exists()).toBe(false)
    expect(row1.find('[data-test="ai-agent-pool-force-offline"]').exists()).toBe(false)
    expect(row1.find('[data-test="ai-agent-pool-cancel-override"]').exists()).toBe(true)

    const row2 = rows[1]!
    expect(row2.get('[data-test="ai-agent-pool-node-status"]').text()).toBe('在线')
    expect(row2.get('[data-test="ai-agent-pool-node-override"]').text()).toBe('手动覆盖：强制上线')
    expect(row2.find('[data-test="ai-agent-pool-node-override-reason"]').exists()).toBe(false)
    expect(row2.find('[data-test="ai-agent-pool-force-online"]').exists()).toBe(false)
    expect(row2.find('[data-test="ai-agent-pool-force-offline"]').exists()).toBe(true)
    mocks.clearAiExecutorNodeManualOverride.mockResolvedValueOnce(
      makeExecutorNode({ id: 'node-2', name: 'worker-02', status: 'OFFLINE', online: false }),
    )
    await row2.get('[data-test="ai-agent-pool-cancel-override"]').trigger('click')
    await settle()
    expect(mocks.clearAiExecutorNodeManualOverride).toHaveBeenCalledWith('node-2')
    expect(mocks.setAiExecutorNodeManualOverride).not.toHaveBeenCalled()
    expect(row2.find('[data-test="ai-agent-pool-node-override"]').exists()).toBe(false)
    expect(row2.get('[data-test="ai-agent-pool-node-status"]').text()).toBe('离线')
  })

  it('已移除强制上线：即使节点离线且无覆盖也不渲染强制上线按钮', () => {
    const config = makeGlobalConfig({
      executorNodes: makeExecutorNodes(),
      agentPoolSummary: makeAgentPoolSummary({ total: 2, online: 1, offline: 1, activeJobs: 1 }),
    })
    const wrapper = mountPanel({ config })
    expect(wrapper.get('.panel__sub').text()).toContain('强制下线')
    expect(wrapper.text()).not.toMatch(/强制上线|上\/下线/)
    const offlineRow = wrapper.get('[data-test="ai-agent-pool-row"][data-node-id="node-2"]')
    expect(offlineRow.find('[data-test="ai-agent-pool-force-online"]').exists()).toBe(false)
    expect(offlineRow.find('[data-test="ai-agent-pool-force-offline"]').exists()).toBe(true)
  })

  it('管理员强制下线与取消覆盖：调用对应 API 并 emit changed', async () => {
    const config = makeGlobalConfig({
      executorNodes: [
        makeExecutorNode({
          id: 'node-1',
          name: 'runner-1',
          status: 'ONLINE',
          online: true,
          activeJobs: 2,
        }),
      ],
      agentPoolSummary: makeAgentPoolSummary({ total: 1, online: 1, offline: 0, activeJobs: 2 }),
    })
    const forcedOffline = makeExecutorNode({
      id: 'node-1',
      name: 'runner-1',
      status: 'ONLINE',
      online: false,
      activeJobs: 2,
      manualOverride: 'OFFLINE',
      manualOverrideBy: 'u1',
    })
    const restored = makeExecutorNode({
      id: 'node-1',
      name: 'runner-1',
      status: 'OFFLINE',
      online: false,
      activeJobs: 2,
      heartbeatStatus: 'OFFLINE',
      manualOverride: null,
    })
    mocks.setAiExecutorNodeManualOverride.mockResolvedValueOnce(forcedOffline)
    mocks.clearAiExecutorNodeManualOverride.mockResolvedValueOnce(restored)
    const wrapper = mountPanel({ config })

    await wrapper.get('[data-test="ai-agent-pool-force-offline"]').trigger('click')
    await settle()

    expect(mocks.setAiExecutorNodeManualOverride).toHaveBeenCalledWith('node-1', 'OFFLINE')
    expect(mocks.success).toHaveBeenLastCalledWith('已将节点「runner-1」强制下线')
    expect(wrapper.get('[data-test="ai-agent-pool-stat-offline"] .stat-card__value').text()).toBe(
      '1',
    )
    expect(wrapper.get('[data-test="ai-agent-pool-node-override"]').text()).toBe(
      '手动覆盖：强制下线',
    )

    await wrapper.get('[data-test="ai-agent-pool-cancel-override"]').trigger('click')
    await settle()

    expect(mocks.clearAiExecutorNodeManualOverride).toHaveBeenCalledWith('node-1')
    expect(mocks.success).toHaveBeenLastCalledWith(
      '已取消节点「runner-1」手动覆盖，恢复心跳自检',
    )
    expect(wrapper.find('[data-test="ai-agent-pool-node-override"]').exists()).toBe(false)
    expect(wrapper.get('[data-test="ai-agent-pool-node-heartbeat-status"]').text()).toBe(
      '心跳自检：离线',
    )
    expect(wrapper.emitted('changed')).toHaveLength(2)
    expect(wrapper.emitted('changed')?.[1]?.[0]).toEqual(restored)
  })

  it.each([
    {
      override: null,
      action: 'force-offline',
      request: mocks.setAiExecutorNodeManualOverride,
      message: '强制下线失败，请稍后重试',
    },
    {
      override: 'OFFLINE' as const,
      action: 'cancel-override',
      request: mocks.clearAiExecutorNodeManualOverride,
      message: '取消手动覆盖失败，请稍后重试',
    },
  ])('接口未返回错误详情时提示「$message」并保留原覆盖', async ({
    override,
    action,
    request,
    message,
  }) => {
    const config = makeGlobalConfig({
      executorNodes: [makeExecutorNode({ manualOverride: override })],
    })
    request.mockRejectedValueOnce(new Error())
    const wrapper = mountPanel({ config })
    await wrapper.get(`[data-test="ai-agent-pool-${action}"]`).trigger('click')
    await settle()

    expect(wrapper.get('[data-test="ai-agent-pool-action-error"]').text()).toBe(message)
    expect(wrapper.find('[data-test="ai-agent-pool-node-override"]').exists()).toBe(override !== null)
    expect(wrapper.emitted('changed')).toBeUndefined()
    expect(mocks.success).not.toHaveBeenCalled()
  })

  it('操作失败展示节点内联错误，不更新本地节点；7001 降级为未启用占位', async () => {
    const config = makeGlobalConfig({
      executorNodes: makeExecutorNodes(),
      agentPoolSummary: makeAgentPoolSummary({ total: 2, online: 1, offline: 1, activeJobs: 1 }),
    })
    mocks.setAiExecutorNodeManualOverride.mockRejectedValueOnce(
      new ApiError({ code: 5000, message: '节点覆盖失败' }),
    )
    const wrapper = mountPanel({ config })

    await wrapper
      .get(
        '[data-test="ai-agent-pool-row"][data-node-id="node-2"] [data-test="ai-agent-pool-force-offline"]',
      )
      .trigger('click')
    await settle()

    const row = wrapper.get('[data-test="ai-agent-pool-row"][data-node-id="node-2"]')
    expect(row.get('[data-test="ai-agent-pool-action-error"]').text()).toContain('节点覆盖失败')
    expect(row.get('[data-test="ai-agent-pool-node-status"]').text()).toBe('离线')
    expect(wrapper.emitted('changed')).toBeUndefined()
    expect(mocks.success).not.toHaveBeenCalled()
    expect(
      row.get('[data-test="ai-agent-pool-force-offline"]').attributes('disabled'),
    ).toBeUndefined()

    mocks.setAiExecutorNodeManualOverride.mockRejectedValueOnce(
      new ApiError({ code: 7001, message: 'feature disabled' }),
    )
    await row.get('[data-test="ai-agent-pool-force-offline"]').trigger('click')
    await settle()
    expect(wrapper.find('[data-test="ai-agent-pool-feature-disabled"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="ai-agent-pool-body"]').exists()).toBe(false)
  })

  it('非管理员或 editable=false 时只读：无操作按钮、展示只读提示，节点管理不可维护', () => {
    const nonAdmin = mountPanel({ config: makeGlobalConfig({ editable: false }) })
    const hint = nonAdmin.get('[data-test="ai-agent-pool-readonly"]').text()
    expect(hint).toContain('强制下线')
    expect(hint).toContain('取消手动覆盖')
    expect(hint).not.toMatch(/强制上线|上\/下线/)
    expect(nonAdmin.find('[data-test="ai-agent-pool-force-online"]').exists()).toBe(false)
    expect(nonAdmin.find('[data-test="ai-agent-pool-force-offline"]').exists()).toBe(false)
    expect(nonAdmin.find('[data-test="ai-agent-pool-cancel-override"]').exists()).toBe(false)
    expect(nonAdmin.findAll('[data-test="ai-agent-pool-node-actions-readonly"]')).toHaveLength(2)
    expect(nonAdmin.find('[data-test="ai-node-manager-readonly"]').exists()).toBe(true)
    expect(nonAdmin.find('[data-test="ai-node-manager-create"]').exists()).toBe(false)
    expect(nonAdmin.find('[data-test="ai-node-manager-edit"]').exists()).toBe(false)
    expect(nonAdmin.find('[data-test="ai-node-manager-disable"]').exists()).toBe(false)
    expect(nonAdmin.find('[data-test="ai-node-manager-delete"]').exists()).toBe(false)
    expect(nonAdmin.findAll('[data-test="ai-node-manager-row"]')).toHaveLength(2)

    const serverReadonly = mountPanel({
      config: makeGlobalConfig({
        editable: true,
        executorConfig: {
          ...makeGlobalConfig().executorConfig,
          editable: false,
        },
      }),
    })
    expect(serverReadonly.find('[data-test="ai-agent-pool-readonly"]').exists()).toBe(true)
    expect(serverReadonly.find('[data-test="ai-agent-pool-force-online"]').exists()).toBe(false)
    expect(serverReadonly.find('[data-test="ai-node-manager-create"]').exists()).toBe(false)
  })

  it('原始状态 DISABLED 的节点无法强制下线，不渲染强制按钮', () => {
    const config = makeGlobalConfig({
      executorNodes: [
        makeExecutorNode({
          id: 'node-disabled',
          name: 'disabled-node',
          status: 'DISABLED',
          online: false,
          heartbeatStatus: 'DISABLED',
          manualOverride: null,
        }),
      ],
      agentPoolSummary: makeAgentPoolSummary({ total: 1, online: 0, offline: 1, activeJobs: 0 }),
    })
    const wrapper = mountPanel({ config })
    expect(wrapper.find('[data-test="ai-agent-pool-force-online"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="ai-agent-pool-force-offline"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="ai-agent-pool-cancel-override"]').exists()).toBe(false)
    expect(wrapper.get('[data-test="ai-agent-pool-node-disabled-hint"]').text()).toContain(
      '节点已禁用，无法强制下线',
    )
    expect(wrapper.get('[data-test="ai-agent-pool-node-heartbeat-status"]').text()).toBe(
      '心跳自检：已禁用',
    )
  })

  it('管理员新增节点：校验名称 / Token / 能力 JSON，成功后本地同步池与汇总且不回显 Token', async () => {
    const config = makeGlobalConfig({
      executorNodes: makeExecutorNodes(),
      agentPoolSummary: makeAgentPoolSummary({ total: 2, online: 1, offline: 1, activeJobs: 1 }),
    })
    const created = makeExecutorNode({
      id: 'node-3',
      name: 'runner-3',
      status: 'OFFLINE',
      online: false,
      activeJobs: 0,
      capabilities: { stages: ['CODING'] },
    })
    const token = '0123456789abcdef'
    mocks.createAiExecutorNode.mockResolvedValueOnce(created)
    const wrapper = mountPanel({ config })

    await wrapper.get('[data-test="ai-node-manager-create"]').trigger('click')
    expect(wrapper.find('[data-test="ai-node-manager-form"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="ai-node-manager-token"]').attributes('type')).toBe('password')

    await wrapper.get('[data-test="ai-node-manager-submit"]').trigger('click')
    await settle()
    expect(mocks.createAiExecutorNode).not.toHaveBeenCalled()
    expect(wrapper.get('[data-test="ai-node-manager-form-error"]').text()).toContain(
      '请输入节点名称',
    )

    await wrapper.get('[data-test="ai-node-manager-name"]').setValue('x'.repeat(65))
    await wrapper.get('[data-test="ai-node-manager-token"]').setValue(token)
    await wrapper.get('[data-test="ai-node-manager-submit"]').trigger('click')
    await settle()
    expect(wrapper.get('[data-test="ai-node-manager-form-error"]').text()).toContain(
      '1–64 个字符',
    )

    await wrapper.get('[data-test="ai-node-manager-name"]').setValue('  runner-3  ')
    await wrapper.get('[data-test="ai-node-manager-token"]').setValue('short')
    await wrapper.get('[data-test="ai-node-manager-submit"]').trigger('click')
    await settle()
    expect(wrapper.get('[data-test="ai-node-manager-form-error"]').text()).toContain(
      '16–256 个字符',
    )

    await wrapper.get('[data-test="ai-node-manager-token"]').setValue(token)
    await wrapper.get('[data-test="ai-node-manager-capabilities"]').setValue('{')
    await wrapper.get('[data-test="ai-node-manager-submit"]').trigger('click')
    await settle()
    expect(wrapper.get('[data-test="ai-node-manager-form-error"]').text()).toContain(
      '不是合法 JSON',
    )

    await wrapper.get('[data-test="ai-node-manager-capabilities"]').setValue('[]')
    await wrapper.get('[data-test="ai-node-manager-submit"]').trigger('click')
    await settle()
    expect(wrapper.get('[data-test="ai-node-manager-form-error"]').text()).toContain(
      '必须是 JSON 对象',
    )

    await wrapper
      .get('[data-test="ai-node-manager-capabilities"]')
      .setValue('{"stages":["CODING"]}')
    await wrapper.get('[data-test="ai-node-manager-submit"]').trigger('click')
    await settle()

    expect(mocks.createAiExecutorNode).toHaveBeenCalledWith({
      name: 'runner-3',
      token,
      capabilities: { stages: ['CODING'] },
      runtimeConfig: { reasoningEffort: 'auto' },
    })
    expect(mocks.success).toHaveBeenCalledWith('节点「runner-3」已创建')
    expect(wrapper.find('[data-test="ai-node-manager-form"]').exists()).toBe(false)
    expect(wrapper.text()).not.toContain(token)
    expect(wrapper.find('[data-test="ai-node-manager-row"][data-node-id="node-3"]').exists()).toBe(
      true,
    )
    expect(wrapper.find('[data-test="ai-agent-pool-row"][data-node-id="node-3"]').exists()).toBe(
      true,
    )
    expect(wrapper.get('[data-test="ai-agent-pool-stat-total"] .stat-card__value').text()).toBe('3')
    expect(wrapper.get('[data-test="ai-agent-pool-stat-online"] .stat-card__value').text()).toBe(
      '1',
    )
    expect(wrapper.emitted('changed')).toHaveLength(1)
    expect(wrapper.emitted('changed')?.[0]?.[0]).toEqual(created)
  })

  it('管理员编辑节点：Token 不回填，留空不改 Token，填写与修改能力时随请求提交', async () => {
    const config = makeGlobalConfig({
      executorNodes: [
        makeExecutorNode({
          id: 'node-1',
          name: 'runner-1',
          status: 'ONLINE',
          online: true,
          capabilities: { stages: ['CODING'], docker: true },
        }),
      ],
      agentPoolSummary: makeAgentPoolSummary({ total: 1, online: 1, offline: 0, activeJobs: 0 }),
    })
    const renamed = makeExecutorNode({
      id: 'node-1',
      name: 'runner-1b',
      status: 'ONLINE',
      online: true,
      capabilities: { stages: ['CODING'], docker: true },
    })
    const reset = makeExecutorNode({
      id: 'node-1',
      name: 'runner-1b',
      status: 'ONLINE',
      online: true,
      capabilities: { stages: ['TESTING'] },
    })
    const newToken = 'fedcba9876543210'
    mocks.updateAiExecutorNode.mockResolvedValueOnce(renamed).mockResolvedValueOnce(reset)
    const wrapper = mountPanel({ config })
    const editButton = () =>
      wrapper.get(
        '[data-test="ai-node-manager-row"][data-node-id="node-1"] [data-test="ai-node-manager-edit"]',
      )

    await editButton().trigger('click')
    expect(wrapper.find('[data-test="ai-node-manager-form"]').text()).toContain('编辑执行器节点')
    expect(wrapper.get('[data-test="ai-node-manager-name"]').element).toHaveProperty(
      'value',
      'runner-1',
    )
    expect(wrapper.get('[data-test="ai-node-manager-token"]').element).toHaveProperty('value', '')
    expect(wrapper.get('[data-test="ai-node-manager-capabilities"]').element).toHaveProperty(
      'value',
      JSON.stringify({ stages: ['CODING'], docker: true }, null, 2),
    )

    await wrapper.get('[data-test="ai-node-manager-name"]').setValue('runner-1b')
    await wrapper.get('[data-test="ai-node-manager-submit"]').trigger('click')
    await settle()
    expect(mocks.updateAiExecutorNode).toHaveBeenLastCalledWith('node-1', { name: 'runner-1b' })
    expect(mocks.success).toHaveBeenLastCalledWith('节点「runner-1b」已更新')
    expect(
      wrapper.get('[data-test="ai-node-manager-row"][data-node-id="node-1"]').text(),
    ).toContain('runner-1b')
    expect(wrapper.emitted('changed')).toHaveLength(1)

    await editButton().trigger('click')
    expect(wrapper.get('[data-test="ai-node-manager-token"]').element).toHaveProperty('value', '')
    await wrapper.get('[data-test="ai-node-manager-token"]').setValue(newToken)
    await wrapper
      .get('[data-test="ai-node-manager-capabilities"]')
      .setValue('{"stages":["TESTING"]}')
    await wrapper.get('[data-test="ai-node-manager-submit"]').trigger('click')
    await settle()

    expect(mocks.updateAiExecutorNode).toHaveBeenLastCalledWith('node-1', {
      name: 'runner-1b',
      token: newToken,
      capabilities: { stages: ['TESTING'] },
    })
    expect(wrapper.text()).not.toContain(newToken)
    expect(
      wrapper.get('[data-test="ai-node-manager-row"][data-node-id="node-1"]').text(),
    ).toContain('阶段: TESTING')
    expect(wrapper.emitted('changed')).toHaveLength(2)
  })

  it('展示主动接入（Pull）入口端点、主机/平台/心跳信息并支持复制 config.env 模板', async () => {
    const writeText = vi.fn().mockResolvedValue(undefined)
    Object.defineProperty(navigator, 'clipboard', {
      value: { writeText },
      configurable: true,
    })

    const config = makeGlobalConfig({
      executorNodes: [
        makeExecutorNode({
          id: 'node-win',
          name: 'win-runner-01',
          status: 'ONLINE',
          online: true,
          activeJobs: 0,
          capabilities: {
            claude: true,
            client: 'steadtrack-ai-executor',
            stages: ['CODING', 'TESTING', 'ACCEPTANCE', 'RELEASE'],
            version: '1.0.0',
            hostname: 'DISKTOP-W1',
            platform: 'win32',
            supportsCancel: true,
          },
        }),
      ],
      agentPoolSummary: makeAgentPoolSummary({ total: 1, online: 1, offline: 0, activeJobs: 0 }),
    })

    const wrapper = mountPanel({ config })
    const accessText = wrapper.get('[data-test="ai-node-manager-access"]').text()
    expect(accessText).toContain('STEADTRACK_BASE_URL')
    expect(accessText).toContain('/api/v1/ai/executor/heartbeat')
    expect(accessText).toContain('/api/v1/ai/executor/claim')

    const row = wrapper.get('[data-test="ai-node-manager-row"][data-node-id="node-win"]')
    expect(row.get('[data-test="ai-node-manager-host"]').text()).toContain('DISKTOP-W1 · win32')
    expect(row.get('[data-test="ai-node-manager-host"]').text()).toContain('steadtrack-ai-executor · v1.0.0')
    expect(row.text()).toContain('阶段: CODING / TESTING / ACCEPTANCE / RELEASE')
    expect(row.text()).toContain('Claude CLI')
    expect(row.text()).toContain('支持取消')
    expect(row.get('[data-test="ai-node-manager-heartbeat"]').text()).toContain('运行中 0')

    await row.get('[data-test="ai-node-manager-copy-node-config"]').trigger('click')
    expect(writeText).toHaveBeenCalledTimes(1)
    const copied = writeText.mock.calls[0]?.[0] as string
    expect(copied).toContain('STEADTRACK_BASE_URL=')
    expect(copied).toContain('STEADTRACK_EXECUTOR_NODE_NAME=win-runner-01')
    expect(copied).toContain('STEADTRACK_EXECUTOR_TOKEN=<创建或重置节点时填写的 Token>')
  })

  it('禁用需二次确认并提示影响，取消不改动；启用无需确认', async () => {
    const config = makeGlobalConfig({
      executorNodes: [
        makeExecutorNode({ id: 'node-1', name: 'runner-1', status: 'ONLINE', online: true }),
        makeExecutorNode({
          id: 'node-2',
          name: 'runner-2',
          status: 'DISABLED',
          online: false,
          heartbeatStatus: 'DISABLED',
        }),
      ],
      agentPoolSummary: makeAgentPoolSummary({ total: 2, online: 1, offline: 1, activeJobs: 0 }),
    })
    const disabled = makeExecutorNode({
      id: 'node-1',
      name: 'runner-1',
      status: 'DISABLED',
      online: false,
      heartbeatStatus: 'DISABLED',
    })
    const enabled = makeExecutorNode({
      id: 'node-2',
      name: 'runner-2',
      status: 'ONLINE',
      online: true,
      heartbeatStatus: 'ONLINE',
    })
    mocks.updateAiExecutorNode.mockResolvedValueOnce(disabled).mockResolvedValueOnce(enabled)
    const wrapper = mountPanel({ config })
    const disableButton = () =>
      wrapper.get(
        '[data-test="ai-node-manager-row"][data-node-id="node-1"] [data-test="ai-node-manager-disable"]',
      )

    mocks.confirm.mockRejectedValueOnce(new Error('cancel'))
    await disableButton().trigger('click')
    await settle()
    expect(mocks.confirm).toHaveBeenCalledTimes(1)
    expect(String(mocks.confirm.mock.calls[0]?.[0])).toContain('禁用节点「runner-1」')
    expect(String(mocks.confirm.mock.calls[0]?.[0])).toContain('调度器将不再向该节点派发新任务')
    expect(mocks.confirm.mock.calls[0]?.[1]).toBe('禁用执行器节点？')
    expect(mocks.confirm.mock.calls[0]?.[2]).toEqual({
      type: 'warning',
      confirmButtonText: '确认禁用',
      cancelButtonText: '取消',
    })
    expect(mocks.updateAiExecutorNode).not.toHaveBeenCalled()

    mocks.confirm.mockResolvedValueOnce('confirm')
    await disableButton().trigger('click')
    await settle()
    expect(mocks.updateAiExecutorNode).toHaveBeenCalledWith('node-1', { enabled: false })
    expect(mocks.success).toHaveBeenCalledWith('节点「runner-1」已禁用')
    expect(
      wrapper.get('[data-test="ai-node-manager-row"][data-node-id="node-1"]').text(),
    ).toContain('已禁用')
    expect(wrapper.find('[data-test="ai-agent-pool-force-offline"]').exists()).toBe(false)

    await wrapper
      .get(
        '[data-test="ai-node-manager-row"][data-node-id="node-2"] [data-test="ai-node-manager-enable"]',
      )
      .trigger('click')
    await settle()
    expect(mocks.confirm).toHaveBeenCalledTimes(2)
    expect(mocks.updateAiExecutorNode).toHaveBeenLastCalledWith('node-2', { enabled: true })
    expect(mocks.success).toHaveBeenLastCalledWith('节点「runner-2」已启用')
    expect(
      wrapper.get('[data-test="ai-agent-pool-row"][data-node-id="node-2"] [data-test="ai-agent-pool-node-status"]').text(),
    ).toBe('在线')
    expect(wrapper.emitted('changed')).toHaveLength(2)
  })

  it('删除需二次确认并提示不可恢复，成功后本地移除并 emit retry；普通失败展示内联错误', async () => {
    const config = makeGlobalConfig({
      executorNodes: makeExecutorNodes(),
      agentPoolSummary: makeAgentPoolSummary({ total: 2, online: 1, offline: 1, activeJobs: 1 }),
    })
    const deletion = { code: 0, message: 'ok', data: null, traceId: 't-1' }
    mocks.deleteAiExecutorNode.mockResolvedValueOnce(deletion)
    const wrapper = mountPanel({ config })
    const deleteButton = (nodeId: string) =>
      wrapper.get(
        `[data-test="ai-node-manager-row"][data-node-id="${nodeId}"] [data-test="ai-node-manager-delete"]`,
      )

    mocks.confirm.mockRejectedValueOnce(new Error('cancel'))
    await deleteButton('node-2').trigger('click')
    await settle()
    expect(mocks.deleteAiExecutorNode).not.toHaveBeenCalled()

    mocks.confirm.mockResolvedValueOnce('confirm')
    await deleteButton('node-2').trigger('click')
    await settle()
    expect(String(mocks.confirm.mock.calls[1]?.[0])).toContain('删除节点「runner-2」')
    expect(String(mocks.confirm.mock.calls[1]?.[0])).toContain('不可恢复')
    expect(mocks.confirm.mock.calls[1]?.[1]).toBe('删除执行器节点？')
    expect(mocks.deleteAiExecutorNode).toHaveBeenCalledWith('node-2')
    expect(mocks.success).toHaveBeenCalledWith('节点「runner-2」已删除')
    expect(wrapper.find('[data-test="ai-node-manager-row"][data-node-id="node-2"]').exists()).toBe(
      false,
    )
    expect(wrapper.find('[data-test="ai-agent-pool-row"][data-node-id="node-2"]').exists()).toBe(
      false,
    )
    expect(wrapper.emitted('retry')).toHaveLength(1)
    expect(wrapper.get('[data-test="ai-agent-pool-stat-total"] .stat-card__value').text()).toBe('1')

    mocks.confirm.mockResolvedValueOnce('confirm')
    mocks.deleteAiExecutorNode.mockRejectedValueOnce(
      new ApiError({ code: 5000, message: '删除节点失败' }),
    )
    await deleteButton('node-1').trigger('click')
    await settle()
    expect(wrapper.get('[data-test="ai-node-manager-error"]').text()).toContain('删除节点失败')
    expect(wrapper.find('[data-test="ai-node-manager-row"][data-node-id="node-1"]').exists()).toBe(
      true,
    )
    expect(wrapper.emitted('retry')).toHaveLength(1)
  })

  it('节点创建 / 删除返回 7001 时降级为功能未启用占位', async () => {
    const config = makeGlobalConfig({
      executorNodes: makeExecutorNodes(),
      agentPoolSummary: makeAgentPoolSummary({ total: 2, online: 1, offline: 1, activeJobs: 1 }),
    })
    mocks.createAiExecutorNode.mockRejectedValueOnce(
      new ApiError({ code: 7001, message: 'feature disabled' }),
    )
    const wrapper = mountPanel({ config })

    await wrapper.get('[data-test="ai-node-manager-create"]').trigger('click')
    await wrapper.get('[data-test="ai-node-manager-name"]').setValue('runner-3')
    await wrapper.get('[data-test="ai-node-manager-token"]').setValue('0123456789abcdef')
    await wrapper.get('[data-test="ai-node-manager-submit"]').trigger('click')
    await settle()

    expect(wrapper.find('[data-test="ai-agent-pool-feature-disabled"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="ai-agent-pool-body"]').exists()).toBe(false)
  })

  it('管理员可一键生成随机接入码、在接入码记录弹窗中查看筛选并撤销', async () => {
    const created = {
      id: 'enroll-1',
      code: 'STEADTRACK-ABCD-EFGH-JKLM-NPQR',
      codePrefix: 'STEADTRACK-ABCD…',
      defaultNodeName: 'claude-win',
      status: 'ACTIVE',
      maxUses: 1,
      usedCount: 0,
      expiresAt: '2026-12-22T07:00:00Z',
      createdAt: '2026-12-22T06:30:00Z',
      steadtrackBaseUrl: 'https://steadtrack.example.com',
      enrollUrl: 'https://steadtrack.example.com/api/v1/ai/executor/enroll',
      guideUrl: 'https://steadtrack.example.com/api/v1/ai/executor/enroll/guide',
      promptText: '请帮我将当前环境自动接入到 SteadTrack：STEADTRACK-ABCD-EFGH-JKLM-NPQR',
    }
    mocks.createAiExecutorEnrollCode.mockResolvedValueOnce(created)
    mocks.revokeAiExecutorEnrollCode.mockResolvedValueOnce({
      id: 'enroll-1',
      codePrefix: 'STEADTRACK-ABCD…',
      defaultNodeName: 'claude-win',
      status: 'REVOKED',
      maxUses: 1,
      usedCount: 0,
      usedByNodeId: null,
      usedByNodeName: null,
      usedAt: null,
      expiresAt: created.expiresAt,
      createdBy: '1',
      createdAt: created.createdAt,
    })
    mocks.confirm.mockResolvedValueOnce('confirm')

    const wrapper = mountPanel({ config: makeGlobalConfig({ editable: true }) })
    await settle()

    expect(wrapper.get('[data-test="ai-node-manager-enroll-url"]').text()).toContain(
      '/api/v1/ai/executor/enroll',
    )
    expect(wrapper.find('[data-test="ai-node-enroll-dialog"]').exists()).toBe(false)

    await wrapper.get('[data-test="ai-node-enroll-open"]').trigger('click')
    await wrapper.get('[data-test="ai-node-enroll-name"]').setValue('claude-win')
    await wrapper.get('[data-test="ai-node-enroll-submit"]').trigger('click')
    await settle()

    expect(mocks.createAiExecutorEnrollCode).toHaveBeenCalledWith({
      nodeName: 'claude-win',
      ttlMinutes: 30,
      maxUses: 64,
    })
    expect(wrapper.get('[data-test="ai-node-enroll-code"]').text()).toBe(created.code)
    expect(wrapper.get('[data-test="ai-node-enroll-records-open"]').text()).toContain('接入码记录（1）')
    expect(wrapper.get('[data-test="ai-node-enroll-records-open"]').text()).toContain('生效中 1')

    await wrapper.get('[data-test="ai-node-enroll-records-open"]').trigger('click')
    expect(wrapper.find('[data-test="ai-node-enroll-dialog"]').exists()).toBe(true)
    expect(wrapper.get('[data-test="ai-node-enroll-list"]').text()).toContain('STEADTRACK-ABCD…')
    expect(wrapper.get('[data-test="ai-node-enroll-list"]').text()).toContain('生效中')

    await wrapper.get('[data-test="ai-node-enroll-revoke"]').trigger('click')
    await settle()

    expect(mocks.revokeAiExecutorEnrollCode).toHaveBeenCalledWith('enroll-1')
    expect(wrapper.get('[data-test="ai-node-enroll-list"]').text()).toContain('已撤销')
    expect(wrapper.find('[data-test="ai-node-enroll-result"]').exists()).toBe(false)

    // 在弹窗中按「生效中」筛选应无记录，按「已撤销」筛选可见该条记录
    await wrapper.get('.el-radio-button-stub[data-value="ACTIVE"]').trigger('click')
    expect(wrapper.find('[data-test="ai-node-enroll-list"]').exists()).toBe(false)
    await wrapper.get('.el-radio-button-stub[data-value="REVOKED"]').trigger('click')
    expect(wrapper.get('[data-test="ai-node-enroll-list"]').text()).toContain('STEADTRACK-ABCD…')
  })

  it('展示节点并发上限、夜间执行窗口与配置热同步回显，并支持编辑与一键排空', async () => {
    const config = makeGlobalConfig({
      executorNodes: [
        makeExecutorNode({
          id: 'node-gem',
          name: 'win-gemini',
          status: 'ONLINE',
          online: true,
          activeJobs: 1,
          maxConcurrency: 3,
          scheduleWindow: '22:00-08:00',
          scheduleTimezone: 'Asia/Shanghai',
          withinScheduleWindow: true,
          nightAutoAdvance: true,
          drainMode: false,
          runtimeConfig: {
            cliEngine: 'agy',
            reasoningEffort: 'high',
            deliveryStrategy: 'CREATE_MR',
          },
          configVersion: '4',
          configEtag: '"node-gem-v4"',
          appliedConfigVersion: '4',
          appliedConfig: { maxConcurrency: 3, scheduleWindow: '22:00-08:00', cliEngine: 'agy' },
          configSynced: true,
        }),
      ],
      agentPoolSummary: makeAgentPoolSummary({ total: 1, online: 1, offline: 0, activeJobs: 1 }),
    })

    const updated = makeExecutorNode({
      id: 'node-gem',
      name: 'win-gemini',
      status: 'ONLINE',
      online: true,
      activeJobs: 1,
      maxConcurrency: 5,
      scheduleWindow: '20:00-07:00',
      scheduleTimezone: 'Asia/Shanghai',
      withinScheduleWindow: false,
      nightAutoAdvance: true,
      drainMode: false,
      runtimeConfig: {
        cliEngine: 'agy',
        reasoningEffort: 'high',
        deliveryStrategy: 'AUTO_MERGE_PREVIEW',
        credentialRef: 'GITLAB_DEV_TOKEN',
      },
      configVersion: '5',
      appliedConfigVersion: '4',
      configSynced: false,
    })
    const drained = { ...updated, drainMode: true, configVersion: '6' }
    mocks.updateAiExecutorNode.mockResolvedValueOnce(updated).mockResolvedValueOnce(drained)

    const wrapper = mountPanel({ config })
    await settle()

    // 上方 Agent 池列表展示并发上限、时段与已同步状态
    const poolRow = wrapper.get('[data-test="ai-agent-pool-row"][data-node-id="node-gem"]')
    expect(poolRow.get('[data-test="ai-agent-pool-node-active-jobs"]').text()).toBe('1')
    expect(poolRow.get('[data-test="ai-agent-pool-node-concurrency"]').text()).toContain('/ 3')
    expect(poolRow.get('[data-test="ai-agent-pool-node-window"]').text()).toContain('22:00-08:00')
    expect(poolRow.get('[data-test="ai-agent-pool-node-window"]').text()).toContain('窗口内')
    expect(poolRow.get('[data-test="ai-agent-pool-node-night-auto"]').text()).toContain('夜间自动推进')
    expect(poolRow.get('[data-test="ai-agent-pool-node-config-sync"]').text()).toContain('v4 已同步')

    // 节点管理表格展示运行中 / 上限与热生效回显
    const mgrRow = wrapper.get('[data-test="ai-node-manager-row"][data-node-id="node-gem"]')
    expect(mgrRow.get('[data-test="ai-node-manager-heartbeat"]').text()).toContain('运行中 1 / 上限 3')
    expect(mgrRow.get('[data-test="ai-node-manager-config-sync"]').text()).toContain('v4 已热生效')
    expect(mgrRow.get('[data-test="ai-node-manager-config-sync"]').text()).toContain('引擎 agy')
    expect(mgrRow.get('[data-test="ai-node-manager-policy"]').text()).toContain('引擎 agy')

    // 编辑节点：先拦截明文凭据，再修正后成功提交并发与执行窗口配置
    await mgrRow.get('[data-test="ai-node-manager-edit"]').trigger('click')
    await wrapper.get('[data-test="ai-node-manager-max-concurrency"]').setValue('5')
    await wrapper.get('[data-test="ai-node-window-preset-20:00-07:00"]').trigger('click')
    await wrapper.get('[data-test="ai-node-manager-delivery"]').setValue('AUTO_MERGE_PREVIEW')
    await wrapper.get('[data-test="ai-node-manager-credential-ref"]').setValue('glpat-plaintext-bad')
    await wrapper.get('[data-test="ai-node-manager-submit"]').trigger('click')
    await settle()
    expect(mocks.updateAiExecutorNode).not.toHaveBeenCalled()
    expect(wrapper.get('[data-test="ai-node-manager-form-error"]').text()).toContain('严禁填写明文密钥')

    await wrapper.get('[data-test="ai-node-manager-credential-ref"]').setValue('GITLAB_DEV_TOKEN')
    await wrapper.get('[data-test="ai-node-manager-submit"]').trigger('click')
    await settle()
    expect(mocks.updateAiExecutorNode).toHaveBeenCalledWith('node-gem', {
      name: 'win-gemini',
      maxConcurrency: 5,
      scheduleWindow: '20:00-07:00',
      runtimeConfig: {
        cliEngine: 'agy',
        reasoningEffort: 'high',
        deliveryStrategy: 'AUTO_MERGE_PREVIEW',
        credentialRef: 'GITLAB_DEV_TOKEN',
      },
    })
    expect(
      wrapper
        .get('[data-test="ai-node-manager-row"][data-node-id="node-gem"] [data-test="ai-node-manager-config-sync"]')
        .text(),
    ).toContain('期望 v5 / 已生效 v4')

    // 行内一键切换排空模式
    await wrapper
      .get('[data-test="ai-node-manager-row"][data-node-id="node-gem"] [data-test="ai-node-manager-drain"]')
      .trigger('click')
    await settle()
    expect(mocks.updateAiExecutorNode).toHaveBeenLastCalledWith('node-gem', { drainMode: true })
    expect(
      wrapper.get('[data-test="ai-agent-pool-row"][data-node-id="node-gem"] [data-test="ai-agent-pool-node-drain"]').text(),
    ).toContain('排空中')
  })

  it('校验并发上限、非法执行时段、超时重试边界，并支持清空时段恢复全天与新建带平台策略节点', async () => {
    const config = makeGlobalConfig({
      executorNodes: [
        makeExecutorNode({
          id: 'node-gem',
          name: 'win-gemini',
          status: 'ONLINE',
          online: true,
          maxConcurrency: 2,
          scheduleWindow: '22:00-08:00',
          scheduleTimezone: 'Asia/Shanghai',
          nightAutoAdvance: true,
        }),
      ],
      agentPoolSummary: makeAgentPoolSummary({ total: 1, online: 1, offline: 0, activeJobs: 0 }),
    })
    const clearedWindowNode = makeExecutorNode({
      id: 'node-gem',
      name: 'win-gemini',
      status: 'ONLINE',
      online: true,
      maxConcurrency: 2,
      scheduleWindow: null,
      scheduleTimezone: 'Asia/Shanghai',
      nightAutoAdvance: true,
      runtimeConfig: {
        allowedStages: ['CODING', 'TESTING'],
        projectTags: ['STEADTRACK', 'PAY'],
        qualityGates: ['typecheck', 'build'],
      },
      configVersion: '2',
    })
    const createdNode = makeExecutorNode({
      id: 'node-night',
      name: 'night-runner',
      status: 'OFFLINE',
      online: false,
      maxConcurrency: 4,
      scheduleWindow: '22:00-08:00',
      nightAutoAdvance: true,
      runtimeConfig: {
        cliEngine: 'claude',
        jobTimeoutMinutes: 25,
        maxRetries: 2,
        retryBackoffSeconds: 30,
      },
    })
    mocks.updateAiExecutorNode.mockResolvedValueOnce(clearedWindowNode)
    mocks.createAiExecutorNode.mockResolvedValueOnce(createdNode)

    const wrapper = mountPanel({ config })
    await settle()

    await wrapper
      .get('[data-test="ai-node-manager-row"][data-node-id="node-gem"] [data-test="ai-node-manager-edit"]')
      .trigger('click')

    // 1. 并发上限越界拦截
    await wrapper.get('[data-test="ai-node-manager-max-concurrency"]').setValue('11')
    await wrapper.get('[data-test="ai-node-manager-submit"]').trigger('click')
    await settle()
    expect(wrapper.get('[data-test="ai-node-manager-form-error"]').text()).toContain('1–10 之间')

    // 2. 非法执行时段格式与同起止时间拦截
    await wrapper.get('[data-test="ai-node-manager-max-concurrency"]').setValue('2')
    await wrapper.get('[data-test="ai-node-manager-schedule-window"]').setValue('25:00-08:00')
    await wrapper.get('[data-test="ai-node-manager-submit"]').trigger('click')
    await settle()
    expect(wrapper.get('[data-test="ai-node-manager-form-error"]').text()).toContain('超出合法范围')

    await wrapper.get('[data-test="ai-node-manager-schedule-window"]').setValue('10:00-10:00')
    await wrapper.get('[data-test="ai-node-manager-submit"]').trigger('click')
    await settle()
    expect(wrapper.get('[data-test="ai-node-manager-form-error"]').text()).toContain('不能相同')

    // 3. 超时与重试边界拦截
    await wrapper.get('[data-test="ai-node-window-preset-all"]').trigger('click')
    await wrapper.get('[data-test="ai-node-manager-timeout"]').setValue('0')
    await wrapper.get('[data-test="ai-node-manager-submit"]').trigger('click')
    await settle()
    expect(wrapper.get('[data-test="ai-node-manager-form-error"]').text()).toContain('1–1440')

    await wrapper.get('[data-test="ai-node-manager-timeout"]').setValue('')
    await wrapper.get('[data-test="ai-node-manager-retries"]').setValue('12')
    await wrapper.get('[data-test="ai-node-manager-submit"]').trigger('click')
    await settle()
    expect(wrapper.get('[data-test="ai-node-manager-form-error"]').text()).toContain('0–10')

    // 4. 清空时段恢复全天 + 勾选阶段白名单 + 项目标签/门禁提交
    await wrapper.get('[data-test="ai-node-manager-retries"]').setValue('')
    await wrapper.get('[data-test="ai-node-stage-CODING"]').trigger('change')
    await wrapper.get('[data-test="ai-node-stage-TESTING"]').trigger('change')
    await wrapper.get('[data-test="ai-node-manager-project-tags"]').setValue('steadtrack, pay')
    await wrapper.get('[data-test="ai-node-manager-quality-gates"]').setValue('typecheck, build')
    await wrapper.get('[data-test="ai-node-manager-submit"]').trigger('click')
    await settle()

    expect(mocks.updateAiExecutorNode).toHaveBeenCalledWith('node-gem', {
      name: 'win-gemini',
      scheduleWindow: '',
      runtimeConfig: {
        reasoningEffort: 'auto',
        allowedStages: ['CODING', 'TESTING'],
        projectTags: ['STEADTRACK', 'PAY'],
        qualityGates: ['typecheck', 'build'],
      },
    })

    // 5. 手动新增节点携带完整并发、夜间窗口与执行参数
    await wrapper.get('[data-test="ai-node-manager-create"]').trigger('click')
    await wrapper.get('[data-test="ai-node-manager-name"]').setValue('night-runner')
    await wrapper.get('[data-test="ai-node-manager-token"]').setValue('0123456789abcdef')
    await wrapper.get('[data-test="ai-node-manager-max-concurrency"]').setValue('4')
    await wrapper.get('[data-test="ai-node-window-preset-22:00-08:00"]').trigger('click')
    await wrapper.get('[data-test="ai-node-manager-night-auto"]').setValue(true)
    await wrapper.get('[data-test="ai-node-manager-cli-engine"]').setValue('claude')
    await wrapper.get('[data-test="ai-node-manager-timeout"]').setValue('25')
    await wrapper.get('[data-test="ai-node-manager-retries"]').setValue('2')
    await wrapper.get('[data-test="ai-node-manager-backoff"]').setValue('30')
    await wrapper.get('[data-test="ai-node-manager-submit"]').trigger('click')
    await settle()

    expect(mocks.createAiExecutorNode).toHaveBeenCalledWith({
      name: 'night-runner',
      token: '0123456789abcdef',
      maxConcurrency: 4,
      scheduleWindow: '22:00-08:00',
      nightAutoAdvance: true,
      runtimeConfig: {
        cliEngine: 'claude',
        reasoningEffort: 'auto',
        jobTimeoutMinutes: 25,
        maxRetries: 2,
        retryBackoffSeconds: 30,
      },
    })
  })

  it('禁止领取发布运行时同步提交 allowReleaseRuns=false 与 runtimeConfig.releaseRunsEnabled=false', async () => {
    const existing = makeExecutorNode({
      id: 'node-pub',
      name: 'pub-runner',
      allowReleaseRuns: true,
      runtimeConfig: {},
    })
    const createdNode = makeExecutorNode({
      id: 'node-dev-only',
      name: 'dev-only-runner',
      allowReleaseRuns: false,
      runtimeConfig: { releaseRunsEnabled: false },
    })
    const updatedNode = makeExecutorNode({
      id: 'node-pub',
      name: 'pub-runner',
      allowReleaseRuns: false,
      runtimeConfig: { releaseRunsEnabled: false },
    })
    mocks.createAiExecutorNode.mockResolvedValueOnce(createdNode)
    mocks.updateAiExecutorNode.mockResolvedValueOnce(updatedNode)

    const wrapper = mountPanel({
      config: makeGlobalConfig({ editable: true, executorNodes: [existing] }),
    })
    await settle()

    // 1. 新增节点选择禁止发布运行
    await wrapper.get('[data-test="ai-node-manager-create"]').trigger('click')
    await wrapper.get('[data-test="ai-node-manager-name"]').setValue('dev-only-runner')
    await wrapper.get('[data-test="ai-node-manager-token"]').setValue('0123456789abcdef')
    await wrapper.get('[data-test="ai-node-manager-merge-runs"]').setValue('false')
    await wrapper.get('[data-test="ai-node-manager-submit"]').trigger('click')
    await settle()

    expect(mocks.createAiExecutorNode).toHaveBeenCalledWith({
      name: 'dev-only-runner',
      token: '0123456789abcdef',
      allowReleaseRuns: false,
      runtimeConfig: {
        reasoningEffort: 'auto',
        releaseRunsEnabled: false,
      },
    })

    // 2. 编辑已有节点切换为禁止发布运行
    await wrapper.get('[data-node-id="node-pub"] [data-test="ai-node-manager-edit"]').trigger('click')
    await wrapper.get('[data-test="ai-node-manager-merge-runs"]').setValue('false')
    await wrapper.get('[data-test="ai-node-manager-submit"]').trigger('click')
    await settle()

    expect(mocks.updateAiExecutorNode).toHaveBeenCalledWith('node-pub', {
      name: 'pub-runner',
      allowReleaseRuns: false,
      runtimeConfig: {
        reasoningEffort: 'auto',
        releaseRunsEnabled: false,
      },
    })
  })

  it('接入码精简区块默认只展生效中凭证，历史凭证支持折叠展开', async () => {
    mocks.listAiExecutorEnrollCodes.mockResolvedValueOnce([
      {
        id: 'e-active',
        codePrefix: 'STEADTRACK-ACTV…',
        defaultNodeName: 'node-active',
        status: 'ACTIVE',
        maxUses: 1,
        usedCount: 0,
        usedByNodeId: null,
        usedByNodeName: null,
        usedAt: null,
        expiresAt: '2026-12-23T07:00:00Z',
        createdBy: '1',
        createdAt: '2026-12-23T06:00:00Z',
      },
      {
        id: 'e-used',
        codePrefix: 'STEADTRACK-USED…',
        defaultNodeName: 'node-used',
        status: 'USED',
        maxUses: 1,
        usedCount: 1,
        usedByNodeId: 'n1',
        usedByNodeName: 'runner-1',
        usedAt: '2026-12-22T06:10:00Z',
        expiresAt: '2026-12-22T07:00:00Z',
        createdBy: '1',
        createdAt: '2026-12-22T06:00:00Z',
      },
    ])

    const wrapper = mountPanel({ config: makeGlobalConfig({ editable: true }) })
    await settle()

    expect(wrapper.findAll('[data-test="ai-node-enroll-inline-row"]')).toHaveLength(1)
    expect(wrapper.get('[data-test="ai-node-enroll-inline"]').text()).toContain('STEADTRACK-ACTV…')
    expect(wrapper.get('[data-test="ai-node-enroll-inline"]').text()).not.toContain('STEADTRACK-USED…')

    await wrapper.get('[data-test="ai-node-enroll-history-toggle"]').trigger('click')
    expect(wrapper.findAll('[data-test="ai-node-enroll-inline-row"]')).toHaveLength(2)
    expect(wrapper.get('[data-test="ai-node-enroll-inline"]').text()).toContain('STEADTRACK-USED…')
  })

  it('仅展示非空分组，空 agents 数组与单 agent 节点在同一组并保留原顺序', () => {
    const config = makeGlobalConfig({
      executorNodes: [
        makeExecutorNode({ id: 'empty', apiProtocol: 'REGENT', capabilities: { agents: [] } }),
        makeExecutorNode({ id: 'solo', apiProtocol: 'REGENT', capabilities: { agentId: 'a' } }),
      ],
    })
    const wrapper = mountPanel({ config })
    expect(wrapper.findAll('.agent-group')).toHaveLength(1)
    const group = wrapper.get('[data-test="ai-agent-pool-group-per-agent"]')
    expect(group.get('.agent-group__count').text()).toBe('2 个节点')
    const rows = group.findAll('[data-test="ai-agent-pool-row"]')
    expect(rows.map((row) => row.attributes('data-node-id'))).toEqual(['empty', 'solo'])
  })

  it('Agent 池按 LEGACY / per-agent / aggregate 分组展示，并用不同色标区分 REGENT 形态', () => {
    const config = makeGlobalConfig({
      executorNodes: [
        makeExecutorNode({
          id: 'node-legacy',
          name: 'legacy-runner',
          apiProtocol: 'LEGACY',
        }),
        makeExecutorNode({
          id: 'node-per-agent',
          name: 'regent-win-7f3a9c2e-claude',
          apiProtocol: 'REGENT',
          capabilities: {
            agentId: 'claude',
            model: 'claude-sonnet-4-5',
            stages: ['CODING'],
            platform: 'win32',
            hostname: 'win',
          },
        }),
        makeExecutorNode({
          id: 'node-aggregate',
          name: 'regent-win-9c04ab71',
          apiProtocol: 'REGENT',
          activeJobs: 4,
          capabilities: {
            maxConcurrency: 4,
            stages: ['CODING', 'TESTING'],
            platform: 'win32',
            hostname: 'win',
            agents: [
              { agentId: 'claude', model: 'claude-sonnet-4-5', agentClass: 'main' },
              { agentId: 'dsh', model: 'deepseek-v4', agentClass: 'subagent' },
            ],
          },
        }),
      ].reverse(),
      agentPoolSummary: makeAgentPoolSummary({ total: 3, online: 3, offline: 0, activeJobs: 0 }),
    })
    const wrapper = mountPanel({ config })

    const groups = wrapper.findAll('.agent-group')
    expect(groups.map((g) => g.attributes('data-kind'))).toEqual([
      'LEGACY',
      'PER_AGENT',
      'AGGREGATE',
    ])
    expect(groups[0]!.get('[data-test="ai-agent-pool-group-title"]').text()).toBe('LEGACY')
    expect(groups[1]!.get('[data-test="ai-agent-pool-group-title"]').text()).toBe('per-agent')
    expect(groups[2]!.get('[data-test="ai-agent-pool-group-title"]').text()).toBe('aggregate')
    const colors = ['var(--v3-ink-3)', 'var(--v3-brand)', '#0F766E']
    groups.forEach((group, index) => {
      expect(group.get('.agent-group__count').text()).toBe('1 个节点')
      expect(group.get('.agent-group__desc').text()).not.toBe('')
      expect(group.findAll('[data-test="ai-agent-pool-row"]')).toHaveLength(1)
      const row = group.get('[data-test="ai-agent-pool-row"]')
      const chip = row.get('[data-test="ai-agent-pool-node-kind"]')
      expect(chip.attributes('data-kind')).toBe(group.attributes('data-kind'))
      expect(group.get('[data-test="ai-agent-pool-group-title"]').classes()).toEqual(chip.classes())
      expect(group.attributes('style')).toContain(colors[index])
      expect(row.get('.slot-ring circle[stroke]').attributes('stroke')).toBe(colors[index])
    })
    expect(groups[2]!.text()).toContain('单个节点聚合多个 agent')
    expect(groups[2]!.get('.slot-ring__pct.is-busy').text()).toBe('100%')

    const legacyKind = wrapper.get(
      '[data-test="ai-agent-pool-row"][data-node-id="node-legacy"] [data-test="ai-agent-pool-node-kind"]',
    )
    expect(legacyKind.text()).toBe('LEGACY')
    expect(legacyKind.classes()).toContain('kind-chip--legacy')
    const perAgentKind = wrapper.get(
      '[data-test="ai-agent-pool-row"][data-node-id="node-per-agent"] [data-test="ai-agent-pool-node-kind"]',
    )
    expect(perAgentKind.text()).toBe('per-agent')
    expect(perAgentKind.classes()).toContain('kind-chip--per-agent')
    const aggregateKind = wrapper.get(
      '[data-test="ai-agent-pool-row"][data-node-id="node-aggregate"] [data-test="ai-agent-pool-node-kind"]',
    )
    expect(aggregateKind.text()).toBe('aggregate')
    expect(aggregateKind.classes()).toContain('kind-chip--aggregate')
  })
})
