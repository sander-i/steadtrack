// SPDX-License-Identifier: MIT
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { defineComponent, h } from 'vue'
import type { AiExecutorNode } from '@/api/ai'
import { makeExecutorNode } from './aiTestFixtures'
import AiExecutorNodeManager from './AiExecutorNodeManager.vue'

const mocks = vi.hoisted(() => ({
  createAiExecutorNode: vi.fn(),
  updateAiExecutorNode: vi.fn(),
  deleteAiExecutorNode: vi.fn(),
  createAiExecutorEnrollCode: vi.fn(),
  listAiExecutorEnrollCodes: vi.fn(),
  revokeAiExecutorEnrollCode: vi.fn(),
  rotateAiExecutorNodeToken: vi.fn(),
  confirm: vi.fn(),
  success: vi.fn(),
  error: vi.fn(),
  warning: vi.fn(),
}))

vi.mock('@/api/ai', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@/api/ai')>()
  return {
    ...actual,
    createAiExecutorNode: mocks.createAiExecutorNode,
    updateAiExecutorNode: mocks.updateAiExecutorNode,
    deleteAiExecutorNode: mocks.deleteAiExecutorNode,
    createAiExecutorEnrollCode: mocks.createAiExecutorEnrollCode,
    listAiExecutorEnrollCodes: mocks.listAiExecutorEnrollCodes,
    revokeAiExecutorEnrollCode: mocks.revokeAiExecutorEnrollCode,
    rotateAiExecutorNodeToken: mocks.rotateAiExecutorNodeToken,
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
    template:
      '<span class="el-tag" :data-type="type" :data-effect="effect"><slot /></span>',
  },
  'el-select': {
    props: ['modelValue', 'disabled', 'clearable', 'filterable', 'placeholder'],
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
      '<input type="number" :value="modelValue" :data-min="min" :data-max="max" :disabled="disabled" @input="$emit(\'update:modelValue\', Number($event.target.value))" />',
  },
  'el-dialog': {
    props: ['modelValue', 'title', 'width', 'appendToBody'],
    emits: ['update:modelValue'],
    template:
      '<div v-if="modelValue" class="el-dialog-stub" :data-title="title"><slot /></div>',
  },
  'el-radio-group': {
    props: ['modelValue', 'size'],
    template: '<div class="el-radio-group-stub"><slot /></div>',
  },
  'el-radio-button': {
    props: ['value'],
    template: '<button type="button" class="el-radio-button-stub"><slot /></button>',
  },
  'el-pagination': {
    props: ['currentPage', 'pageSize', 'total', 'layout', 'small', 'background'],
    template: '<div class="el-pagination-stub" />',
  },
}

async function settle(): Promise<void> {
  await flushPromises()
}

function mountManager(nodes: AiExecutorNode[], editable = true) {
  return mount(AiExecutorNodeManager, {
    props: { nodes, editable, title: '执行器节点配置' },
    global: { stubs },
  })
}

describe('AiExecutorNodeManager', () => {
  beforeEach(() => {
    mocks.createAiExecutorNode.mockReset()
    mocks.updateAiExecutorNode.mockReset()
    mocks.deleteAiExecutorNode.mockReset()
    mocks.createAiExecutorEnrollCode.mockReset()
    mocks.listAiExecutorEnrollCodes.mockReset()
    mocks.revokeAiExecutorEnrollCode.mockReset()
    mocks.rotateAiExecutorNodeToken.mockReset()
    mocks.confirm.mockReset()
    mocks.success.mockReset()
    mocks.error.mockReset()
    mocks.warning.mockReset()
    mocks.listAiExecutorEnrollCodes.mockResolvedValue([])
  })

  it('节点表格展示协议徽标、agentClass、模型/上下文/思考等级（agents 优先、capabilities 回退）、有效并发与最近领取时间', async () => {
    const nodes: AiExecutorNode[] = [
      makeExecutorNode({
        id: 'node-regent',
        name: 'regent-runner',
        apiProtocol: 'REGENT',
        agentClass: 'main',
        agents: [
          {
            agentId: 'main-agent',
            model: 'claude-opus-5',
            contextWindow: 200000,
            thinkingLevels: ['low', 'medium', 'high'],
            defaultThinkingLevel: 'high',
            agentClass: 'main',
            adapter: 'cli',
            transport: 'http',
            stages: ['CODING', 'TESTING'],
            maxConcurrency: 2,
            version: '2.0.0',
            status: 'ACTIVE',
          },
        ],
        effectiveMaxConcurrency: 2,
        lastClaimAt: '2026-12-18T02:05:00Z',
      }),
      makeExecutorNode({
        id: 'node-legacy',
        name: 'legacy-runner',
        apiProtocol: 'LEGACY',
        agentClass: null,
        agents: [],
        capabilities: {
          stages: ['CODING'],
          model: 'gemini-2.5-pro',
          contextWindow: 1000000,
          thinkingLevels: ['low', 'medium'],
          defaultThinkingLevel: 'low',
        },
        effectiveMaxConcurrency: 3,
        lastClaimAt: null,
      }),
    ]
    const wrapper = mountManager(nodes)
    await settle()

    const regentRow = wrapper.get('[data-test="ai-node-manager-row"][data-node-id="node-regent"]')
    const protocol = regentRow.get('[data-test="ai-node-manager-protocol"]')
    expect(protocol.text()).toBe('REGENT')
    expect(protocol.attributes('data-protocol')).toBe('REGENT')
    expect(protocol.attributes('data-type')).toBe('primary')
    expect(regentRow.get('[data-test="ai-node-manager-agent-class-value"]').text()).toContain(
      'main',
    )
    const agentText = regentRow.get('[data-test="ai-node-manager-agent"]').text()
    expect(agentText).toContain('main-agent')
    expect(agentText).toContain('claude-opus-5')
    expect(agentText).toContain('200000')
    expect(agentText).toContain('low/medium/high')
    expect(agentText).toContain('默认 high')
    expect(regentRow.get('[data-test="ai-node-manager-effective-concurrency"]').text()).toBe('2')
    expect(regentRow.get('[data-test="ai-node-manager-last-claim"]').text()).toContain(
      '2026-12-18 10:05',
    )

    const legacyRow = wrapper.get('[data-test="ai-node-manager-row"][data-node-id="node-legacy"]')
    expect(legacyRow.attributes('data-kind')).toBe('LEGACY')
    expect(legacyRow.attributes('style')).toContain('var(--v3-ink-3)')
    expect(legacyRow.find('[data-test="ai-node-manager-regent-mode"]').exists()).toBe(false)
    expect(legacyRow.get('[data-test="ai-node-manager-protocol"]').attributes('data-type')).toBe(
      'info',
    )
    expect(legacyRow.get('[data-test="ai-node-manager-protocol"]').text()).toBe('LEGACY')
    expect(legacyRow.get('[data-test="ai-node-manager-protocol"]').attributes('data-protocol')).toBe(
      'LEGACY',
    )
    expect(legacyRow.get('[data-test="ai-node-manager-agent-class-value"]').text()).toContain('—')
    // agents[] 为空时回退节点顶层 capabilities
    const fallbackText = legacyRow.get('[data-test="ai-node-manager-agent"]').text()
    expect(fallbackText).toContain('gemini-2.5-pro')
    expect(fallbackText).toContain('1000000')
    expect(fallbackText).toContain('low/medium')
    expect(fallbackText).toContain('默认 low')
    expect(legacyRow.get('[data-test="ai-node-manager-effective-concurrency"]').text()).toBe('3')
    expect(legacyRow.get('[data-test="ai-node-manager-last-claim"]').text()).toContain('—')

    // 无任何模型能力时展示占位
    const emptyWrapper = mountManager([
      makeExecutorNode({ id: 'node-empty', name: 'empty', agents: [], capabilities: {} }),
    ])
    await settle()
    expect(
      emptyWrapper.get('[data-test="ai-node-manager-agent-empty"]').text(),
    ).toContain('未上报模型能力')
  })

  it('编辑表单支持 apiProtocol / agentClass 下拉，仅变更时提交', async () => {
    const node = makeExecutorNode({
      id: 'node-1',
      name: 'runner-1',
      apiProtocol: 'LEGACY',
      agentClass: null,
    })
    const updated = makeExecutorNode({
      ...node,
      apiProtocol: 'REGENT',
      agentClass: 'subagent',
    })
    mocks.updateAiExecutorNode.mockResolvedValueOnce(updated)
    const wrapper = mountManager([node])
    await settle()

    await wrapper
      .get('[data-test="ai-node-manager-row"][data-node-id="node-1"] [data-test="ai-node-manager-edit"]')
      .trigger('click')
    expect(
      (wrapper.get('[data-test="ai-node-manager-api-protocol"]').element as HTMLSelectElement)
        .value,
    ).toBe('LEGACY')
    expect(
      (wrapper.get('[data-test="ai-node-manager-agent-class"]').element as HTMLSelectElement)
        .value,
    ).toBe('')

    await wrapper.get('[data-test="ai-node-manager-api-protocol"]').setValue('REGENT')
    await wrapper.get('[data-test="ai-node-manager-agent-class"]').setValue('subagent')
    await wrapper.get('[data-test="ai-node-manager-submit"]').trigger('click')
    await settle()

    expect(mocks.updateAiExecutorNode).toHaveBeenCalledWith('node-1', {
      name: 'runner-1',
      apiProtocol: 'REGENT',
      agentClass: 'subagent',
    })
    expect(wrapper.get('[data-test="ai-node-manager-protocol"]').text()).toBe('REGENT')

    // 清除 agentClass 覆盖 => 提交 null
    mocks.updateAiExecutorNode.mockResolvedValueOnce({ ...updated, agentClass: null })
    await wrapper
      .get('[data-test="ai-node-manager-row"][data-node-id="node-1"] [data-test="ai-node-manager-edit"]')
      .trigger('click')
    await wrapper.get('[data-test="ai-node-manager-agent-class"]').setValue('')
    await wrapper.get('[data-test="ai-node-manager-submit"]').trigger('click')
    await settle()
    expect(mocks.updateAiExecutorNode).toHaveBeenLastCalledWith('node-1', {
      name: 'runner-1',
      agentClass: null,
    })
  })

  it('轮换 Token：确认后调用 rotate-token，一次性展示新 Token 并支持复制与收起', async () => {
    const writeText = vi.fn().mockResolvedValue(undefined)
    Object.defineProperty(navigator, 'clipboard', {
      value: { writeText },
      configurable: true,
    })
    const node = makeExecutorNode({
      id: 'node-9',
      name: 'regent-runner',
      apiProtocol: 'REGENT',
    })
    const wrapper = mountManager([node])
    await settle()

    // 取消确认不调用接口
    mocks.confirm.mockRejectedValueOnce('cancel')
    await wrapper
      .get('[data-test="ai-node-manager-row"][data-node-id="node-9"] [data-test="ai-node-manager-rotate-token"]')
      .trigger('click')
    await settle()
    expect(mocks.rotateAiExecutorNodeToken).not.toHaveBeenCalled()
    expect(wrapper.find('[data-test="ai-node-rotated-token"]').exists()).toBe(false)

    mocks.confirm.mockResolvedValueOnce('confirm')
    mocks.rotateAiExecutorNodeToken.mockResolvedValueOnce({
      nodeId: 9,
      nodeName: 'regent-runner',
      token: 'new-onetime-token-0123456789',
      issuedAt: '2026-12-18T02:00:00Z',
      previousTokenExpiresAt: '2026-12-18T02:05:00Z',
    })
    await wrapper
      .get('[data-test="ai-node-manager-row"][data-node-id="node-9"] [data-test="ai-node-manager-rotate-token"]')
      .trigger('click')
    await settle()

    expect(String(mocks.confirm.mock.calls.at(-1)?.[0])).toContain('regent-runner')
    expect(String(mocks.confirm.mock.calls.at(-1)?.[0])).toContain('5 分钟')
    expect(mocks.rotateAiExecutorNodeToken).toHaveBeenCalledWith('node-9')
    const result = wrapper.get('[data-test="ai-node-rotated-token"]')
    expect(result.text()).toContain('仅此次显示')
    expect(result.text()).toContain('5 分钟')
    expect(wrapper.get('[data-test="ai-node-rotated-token-value"]').text()).toBe(
      'new-onetime-token-0123456789',
    )
    // token 不写入节点表格行内文本
    expect(wrapper.get('[data-test="ai-node-manager-row"]').text()).not.toContain(
      'new-onetime-token-0123456789',
    )

    await wrapper.get('[data-test="ai-node-rotated-token-copy"]').trigger('click')
    await settle()
    expect(writeText).toHaveBeenCalledWith('new-onetime-token-0123456789')

    await wrapper.get('[data-test="ai-node-rotated-token-close"]').trigger('click')
    expect(wrapper.find('[data-test="ai-node-rotated-token"]').exists()).toBe(false)
    expect(wrapper.text()).not.toContain('new-onetime-token-0123456789')
  })

  it('接入码创建默认 maxUses=64（上限 64）并提示一个接入码可注册多个节点', async () => {
    mocks.createAiExecutorEnrollCode.mockResolvedValueOnce({
      id: 'enroll-1',
      code: 'STEADTRACK-ABCD-EFGH-JKLM-NPQR',
      codePrefix: 'STEADTRACK-ABCD…',
      defaultNodeName: null,
      status: 'ACTIVE',
      maxUses: 64,
      usedCount: 0,
      expiresAt: '2026-12-22T07:00:00Z',
      createdAt: '2026-12-22T06:30:00Z',
      steadtrackBaseUrl: 'https://steadtrack.example.com',
      enrollUrl: 'https://steadtrack.example.com/api/v1/ai/executor/enroll',
      guideUrl: 'https://steadtrack.example.com/api/v1/ai/executor/enroll/guide',
      promptText: 'prompt',
    })
    const wrapper = mountManager([])
    await settle()

    await wrapper.get('[data-test="ai-node-enroll-open"]').trigger('click')
    const formText = wrapper.get('[data-test="ai-node-enroll-form"]').text()
    expect(formText).toContain('一个接入码可注册多个节点')
    expect(formText).toContain('默认上限 64')

    const maxUses = wrapper.get('[data-test="ai-node-enroll-max-uses"]')
    expect((maxUses.element as HTMLInputElement).value).toBe('64')
    expect(maxUses.attributes('data-max')).toBe('64')

    await wrapper.get('[data-test="ai-node-enroll-submit"]').trigger('click')
    await settle()
    expect(mocks.createAiExecutorEnrollCode).toHaveBeenCalledWith({
      nodeName: null,
      ttlMinutes: 30,
      maxUses: 64,
    })
  })

  it('创建节点选择 REGENT 时请求体携带 apiProtocol', async () => {
    mocks.createAiExecutorNode.mockResolvedValueOnce(
      makeExecutorNode({ id: 'node-new', name: 'regent-01', apiProtocol: 'REGENT' }),
    )
    const wrapper = mountManager([])
    await settle()
    await wrapper.get('[data-test="ai-node-manager-create"]').trigger('click')
    await wrapper.get('[data-test="ai-node-manager-name"]').setValue('regent-01')
    await wrapper.get('[data-test="ai-node-manager-token"]').setValue('0123456789abcdef')
    await wrapper.get('[data-test="ai-node-manager-api-protocol"]').setValue('REGENT')
    await wrapper.get('[data-test="ai-node-manager-agent-class"]').setValue('main')
    await wrapper.get('[data-test="ai-node-manager-submit"]').trigger('click')
    await settle()

    expect(mocks.createAiExecutorNode).toHaveBeenCalledWith({
      name: 'regent-01',
      token: '0123456789abcdef',
      runtimeConfig: { reasoningEffort: 'auto' },
      apiProtocol: 'REGENT',
      agentClass: 'main',
    })
  })

  it('aggregate 节点使用独立色标与 aggregate 形态标签，per-agent 节点保持 primary 协议徽标', async () => {
    const nodes: AiExecutorNode[] = [
      makeExecutorNode({
        id: 'node-per-agent',
        name: 'regent-win-7f3a9c2e-claude',
        apiProtocol: 'REGENT',
        capabilities: { agentId: 'claude', stages: ['CODING'], platform: 'win32', agents: [] },
        agents: [],
      }),
      makeExecutorNode({
        id: 'node-aggregate',
        name: 'regent-win-9c04ab71',
        apiProtocol: 'REGENT',
        capabilities: {
          stages: ['CODING', 'TESTING'],
          platform: 'win32',
          agents: [
            { agentId: 'claude', model: 'claude-sonnet-4-5', agentClass: 'main' },
            { agentId: 'dsh', model: 'deepseek-v4', agentClass: 'subagent' },
          ],
        },
        agents: [
          {
            agentId: 'claude',
            model: 'claude-sonnet-4-5',
            contextWindow: 200000,
            thinkingLevels: ['low'],
            defaultThinkingLevel: 'low',
            agentClass: 'main',
            adapter: 'cli',
            transport: 'pipe',
            stages: ['CODING'],
            maxConcurrency: 2,
            version: '2.1.44',
            status: 'ACTIVE',
          },
          {
            agentId: 'dsh',
            model: 'deepseek-v4',
            contextWindow: 128000,
            thinkingLevels: ['low'],
            defaultThinkingLevel: 'low',
            agentClass: 'subagent',
            adapter: 'cli',
            transport: 'pipe',
            stages: ['TESTING'],
            maxConcurrency: 1,
            version: '2.1.44',
            status: 'ACTIVE',
          },
        ],
      }),
    ]
    const wrapper = mountManager(nodes)
    await settle()

    const perRow = wrapper.get('[data-test="ai-node-manager-row"][data-node-id="node-per-agent"]')
    const perProtocol = perRow.get('[data-test="ai-node-manager-protocol"]')
    expect(perRow.attributes('style')).toContain('var(--v3-brand)')
    expect(perProtocol.attributes('data-type')).toBe('primary')
    expect(perProtocol.classes()).toContain('protocol-tag--per-agent')
    expect(perProtocol.attributes('data-protocol')).toBe('REGENT')
    expect(perProtocol.attributes('data-kind')).toBe('PER_AGENT')
    expect(perProtocol.classes()).not.toContain('protocol-tag--aggregate')
    expect(perRow.get('[data-test="ai-node-manager-regent-mode"]').text()).toBe('per-agent')

    const aggRow = wrapper.get('[data-test="ai-node-manager-row"][data-node-id="node-aggregate"]')
    const aggProtocol = aggRow.get('[data-test="ai-node-manager-protocol"]')
    expect(aggRow.attributes('style')).toContain('#0F766E')
    expect(aggProtocol.attributes('data-protocol')).toBe('REGENT')
    expect(aggProtocol.attributes('data-type')).toBe('primary')
    expect(aggProtocol.text()).toBe('REGENT')
    expect(aggProtocol.attributes('data-kind')).toBe('AGGREGATE')
    expect(aggProtocol.classes()).toContain('protocol-tag--aggregate')
    const aggMode = aggRow.get('[data-test="ai-node-manager-regent-mode"]')
    expect(aggMode.text()).toBe('aggregate')
    expect(aggMode.classes()).toContain('is-aggregate')
  })
})
