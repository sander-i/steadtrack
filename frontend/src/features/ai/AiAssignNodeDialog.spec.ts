// SPDX-License-Identifier: MIT
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { nextTick } from 'vue'
import { ApiError } from '@/api/types'
import type { AiExecutorNode, AiJob } from '@/api/ai'
import { makeExecutorNode, makeJob } from './aiTestFixtures'

const mocks = vi.hoisted(() => ({
  assignAiJobNode: vi.fn(),
}))

vi.mock('@/api/ai', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@/api/ai')>()
  return {
    ...actual,
    assignAiJobNode: mocks.assignAiJobNode,
  }
})

import AiAssignNodeDialog from './AiAssignNodeDialog.vue'

const stubs = {
  'el-dialog': {
    props: ['modelValue', 'title', 'width'],
    emits: ['update:modelValue'],
    template:
      '<div v-if="modelValue" class="el-dialog"><div class="el-dialog__title">{{ title }}</div><slot /><div class="el-dialog__footer"><slot name="footer" /></div></div>',
  },
  'el-button': {
    props: ['disabled', 'loading', 'type'],
    emits: ['click'],
    template:
      '<button :disabled="disabled" :data-loading="loading ? \'true\' : \'false\'" @click="$emit(\'click\')"><slot /></button>',
  },
  'el-tag': {
    props: ['type', 'size'],
    template: '<span class="el-tag" :data-type="type"><slot /></span>',
  },
  'el-alert': {
    props: ['title', 'type'],
    template: '<div class="el-alert">{{ title }}</div>',
  },
}

function makeNodes(): AiExecutorNode[] {
  return [
    makeExecutorNode({
      id: 'n1',
      name: 'offline-mac',
      status: 'OFFLINE',
      online: false,
      activeJobs: 0,
      capabilities: { client: 'claude-code-cli', platform: 'darwin-arm64', hostname: 'mac-mini' },
    }),
    makeExecutorNode({
      id: 'n2',
      name: 'win-gemini',
      status: 'ONLINE',
      online: true,
      activeJobs: 1,
      capabilities: { client: 'antigravity', platform: 'windows-amd64', hostname: 'WIN-DEV' },
    }),
    makeExecutorNode({
      id: 'n3',
      name: 'disabled-runner',
      status: 'DISABLED',
      online: false,
      activeJobs: 0,
      capabilities: { client: 'zcode', platform: 'linux-amd64' },
    }),
  ]
}

function mountDialog(props: {
  modelValue?: boolean
  job?: AiJob | null
  nodes?: AiExecutorNode[]
  loadingNodes?: boolean
} = {}) {
  return mount(AiAssignNodeDialog, {
    props: {
      modelValue: true,
      job: makeJob({ id: '25', itemKey: 'STEADTRACK-44', status: 'QUEUED', targetNode: null }),
      nodes: makeNodes(),
      loadingNodes: false,
      ...props,
    },
    global: { stubs },
  })
}

describe('AiAssignNodeDialog', () => {
  beforeEach(() => {
    mocks.assignAiJobNode.mockReset()
  })

  it('兼容节点按在线优先排序，DISABLED 节点展示不兼容标签并禁止选中', async () => {
    const wrapper = mountDialog()
    await nextTick()

    const options = wrapper.findAll('[data-test="ai-assign-node-option"]')
    expect(options.map((node) => node.attributes('data-node-name'))).toEqual([
      'win-gemini',
      'offline-mac',
      'disabled-runner',
    ])
    expect(options[0]!.attributes('data-compatible')).toBe('true')
    expect(options[0]!.get('[data-test="ai-assign-node-online"]').text()).toBe('在线')
    expect(options[0]!.get('[data-test="ai-assign-node-meta"]').text()).toContain('客户端：antigravity')
    expect(options[0]!.get('[data-test="ai-assign-node-meta"]').text()).toContain('平台：windows-amd64')
    expect(options[0]!.get('[data-test="ai-assign-node-meta"]').text()).toContain('主机：WIN-DEV')
    expect(options[1]!.get('[data-test="ai-assign-node-online"]').text()).toBe('离线')
    expect(options[2]!.attributes('data-compatible')).toBe('false')
    expect(options[2]!.get('[data-test="ai-assign-node-incompatible-reasons"]').text()).toContain(
      '节点已禁用',
    )
    expect(
      wrapper.get('[data-test="ai-assign-node-radio-disabled-runner"]').attributes('disabled'),
    ).toBeDefined()

    // 默认选中第一个在线兼容节点
    expect(
      (wrapper.get('[data-test="ai-assign-node-radio-win-gemini"]').element as HTMLInputElement)
        .checked,
    ).toBe(true)
    expect(wrapper.find('[data-test="ai-assign-offline-notice"]').exists()).toBe(false)
    expect(wrapper.get('[data-test="ai-assign-mode-hint"]').text()).toContain('直接更新指定节点')

    // 切换到离线兼容节点时展示温和提示
    await wrapper.get('[data-test="ai-assign-node-radio-offline-mac"]').setValue()
    await nextTick()
    expect(wrapper.find('[data-test="ai-assign-offline-notice"]').exists()).toBe(true)
  })

  it('提交指派：带目标节点、备注与幂等键调用接口并 emit assigned 与关闭弹窗', async () => {
    const job = makeJob({ id: '30', itemKey: 'STEADTRACK-44', status: 'FAILED', targetNode: null })
    const created = makeJob({ id: '31', itemKey: 'STEADTRACK-44', status: 'QUEUED', targetNode: 'win-gemini' })
    mocks.assignAiJobNode.mockResolvedValue(created)

    const wrapper = mountDialog({ job })
    await nextTick()
    expect(wrapper.get('[data-test="ai-assign-mode-hint"]').text()).toContain('重新入队')

    await wrapper.get('[data-test="ai-assign-reason"]').setValue('  指定 Windows 节点处理  ')
    await wrapper.get('[data-test="ai-assign-confirm"]').trigger('click')
    await flushPromises()

    expect(mocks.assignAiJobNode).toHaveBeenCalledTimes(1)
    expect(mocks.assignAiJobNode).toHaveBeenCalledWith(
      '30',
      expect.objectContaining({
        targetNode: 'win-gemini',
        reason: '指定 Windows 节点处理',
        idempotencyKey: expect.stringMatching(/^assign-.*-30-win-gemini$/),
      }),
    )
    expect(wrapper.emitted('assigned')?.[0]).toEqual([created])
    expect(wrapper.emitted('update:modelValue')?.[0]).toEqual([false])
  })

  it('无兼容节点时禁用确认；接口报错展示错误信息；7001 通知功能关闭', async () => {
    const emptyWrapper = mountDialog({
      nodes: [makeExecutorNode({ id: 'd1', name: 'disabled-only', status: 'DISABLED', online: false })],
    })
    await nextTick()
    expect(emptyWrapper.find('[data-test="ai-assign-no-compatible"]').exists()).toBe(true)
    expect(emptyWrapper.get('[data-test="ai-assign-node-incompatible-reasons"]').text()).toContain(
      '节点已禁用',
    )
    expect(emptyWrapper.get('[data-test="ai-assign-confirm"]').attributes('disabled')).toBeDefined()
    emptyWrapper.unmount()

    const zeroWrapper = mountDialog({ nodes: [] })
    await nextTick()
    expect(zeroWrapper.find('[data-test="ai-assign-nodes-empty"]').exists()).toBe(true)
    expect(zeroWrapper.get('[data-test="ai-assign-confirm"]').attributes('disabled')).toBeDefined()
    zeroWrapper.unmount()

    mocks.assignAiJobNode.mockRejectedValueOnce(
      new ApiError({ code: 7005, message: '无权限：需要项目负责人' }),
    )
    const wrapper = mountDialog()
    await nextTick()
    await wrapper.get('[data-test="ai-assign-confirm"]').trigger('click')
    await flushPromises()
    expect(wrapper.get('[data-test="ai-assign-error"]').text()).toContain(
      '当前权限无法执行该 AI 操作',
    )
    expect(wrapper.emitted('assigned')).toBeUndefined()

    mocks.assignAiJobNode.mockRejectedValueOnce(new ApiError({ code: 7001, message: '功能未启用' }))
    await wrapper.get('[data-test="ai-assign-confirm"]').trigger('click')
    await flushPromises()
    expect(wrapper.emitted('feature-disabled')).toHaveLength(1)
    expect(wrapper.emitted('update:modelValue')?.[0]).toEqual([false])
  })

  it('已指定节点回显、备注超长阻断、加载态展示与幂等键 128 字符上限保护', async () => {
    const loadingWrapper = mountDialog({ nodes: [], loadingNodes: true })
    await nextTick()
    expect(loadingWrapper.find('[data-test="ai-assign-nodes-loading"]').exists()).toBe(true)
    expect(loadingWrapper.get('[data-test="ai-assign-confirm"]').attributes('disabled')).toBeDefined()
    loadingWrapper.unmount()

    const longNodeName = `win-${'a'.repeat(110)}`
    const nodes: AiExecutorNode[] = [
      ...makeNodes(),
      makeExecutorNode({
        id: 'n4',
        name: longNodeName,
        status: 'ONLINE',
        online: true,
        activeJobs: 0,
      }),
    ]
    const job = makeJob({
      id: '987654321012345',
      itemKey: 'STEADTRACK-44',
      status: 'QUEUED',
      targetNode: longNodeName,
    })
    mocks.assignAiJobNode.mockResolvedValueOnce(job)

    const wrapper = mountDialog({ job, nodes })
    await nextTick()

    // 默认选中当前已指定节点并展示「当前指定」标记
    expect(wrapper.get('[data-test="ai-assign-current-target"]').text()).toContain(longNodeName)
    expect(
      (wrapper.get(`[data-test="ai-assign-node-radio-${longNodeName}"]`).element as HTMLInputElement)
        .checked,
    ).toBe(true)
    expect(wrapper.find('[data-test="ai-assign-node-current"]').exists()).toBe(true)

    // 备注超过 500 字时提示错误并禁用确认按钮
    await wrapper.get('[data-test="ai-assign-reason"]').setValue('超'.repeat(501))
    await nextTick()
    expect(wrapper.find('[data-test="ai-assign-reason-error"]').exists()).toBe(true)
    expect(wrapper.get('[data-test="ai-assign-confirm"]').attributes('disabled')).toBeDefined()

    // 恢复合法备注后提交，幂等键不超过 128 字符
    await wrapper.get('[data-test="ai-assign-reason"]').setValue('')
    await nextTick()
    await wrapper.get('[data-test="ai-assign-confirm"]').trigger('click')
    await flushPromises()

    expect(mocks.assignAiJobNode).toHaveBeenCalledTimes(1)
    const sentPayload = mocks.assignAiJobNode.mock.calls[0]?.[1] as {
      targetNode: string
      reason: string | null
      idempotencyKey?: string
    }
    expect(sentPayload.targetNode).toBe(longNodeName)
    expect(sentPayload.reason).toBeNull()
    expect(sentPayload.idempotencyKey).toBeDefined()
    expect(sentPayload.idempotencyKey!.length).toBeLessThanOrEqual(128)
  })

  it('阶段不匹配（ACCEPTANCE 任务 vs 仅支持 CODING 的节点）标记不兼容并禁止选择提交', async () => {
    const acceptanceJob = makeJob({
      id: '41',
      itemKey: 'STEADTRACK-88',
      projectKey: 'STEADTRACK',
      stage: 'ACCEPTANCE',
      stageLabel: 'AI 验收',
      status: 'QUEUED',
      targetNode: 'coding-only-node',
    })
    const nodes: AiExecutorNode[] = [
      makeExecutorNode({
        id: 'n-coding',
        name: 'coding-only-node',
        status: 'ONLINE',
        online: true,
        runtimeConfig: { allowedStages: ['CODING'] },
      }),
      makeExecutorNode({
        id: 'n-accept',
        name: 'accept-ready-node',
        status: 'ONLINE',
        online: true,
        runtimeConfig: { allowedStages: ['ACCEPTANCE', 'TESTING'] },
      }),
    ]

    const wrapper = mountDialog({ job: acceptanceJob, nodes })
    await nextTick()

    const options = wrapper.findAll('[data-test="ai-assign-node-option"]')
    // 兼容节点优先排在前面，即使原 targetNode 指向了不兼容节点也不会默认选中不兼容节点
    expect(options.map((item) => item.attributes('data-node-name'))).toEqual([
      'accept-ready-node',
      'coding-only-node',
    ])
    expect(options[0]!.attributes('data-compatible')).toBe('true')
    expect(options[1]!.attributes('data-compatible')).toBe('false')
    expect(options[1]!.get('[data-test="ai-assign-node-incompatible-reasons"]').text()).toContain(
      '阶段不匹配（仅支持：AI 开发）',
    )
    expect(
      wrapper.get('[data-test="ai-assign-node-radio-coding-only-node"]').attributes('disabled'),
    ).toBeDefined()
    expect(
      (wrapper.get('[data-test="ai-assign-node-radio-accept-ready-node"]').element as HTMLInputElement)
        .checked,
    ).toBe(true)

    // 当仅存在阶段不兼容节点时，禁止提交
    const onlyIncompatible = mountDialog({
      job: acceptanceJob,
      nodes: [nodes[0]!],
    })
    await nextTick()
    expect(onlyIncompatible.find('[data-test="ai-assign-no-compatible"]').exists()).toBe(true)
    expect(onlyIncompatible.get('[data-test="ai-assign-confirm"]').attributes('disabled')).toBeDefined()
    await onlyIncompatible.get('[data-test="ai-assign-confirm"]').trigger('click')
    expect(mocks.assignAiJobNode).not.toHaveBeenCalled()
    onlyIncompatible.unmount()
  })

  it('项目标签不匹配与 drainMode / manualOverride=OFFLINE / inbox-queue 节点展示不兼容原因并禁止提交', async () => {
    const payJob = makeJob({
      id: '42',
      itemKey: 'PAY-100',
      projectKey: 'PAY',
      stage: 'CODING',
      status: 'QUEUED',
    })
    const nodes: AiExecutorNode[] = [
      makeExecutorNode({
        id: 'n-wrong-project',
        name: 'steadtrack-only-node',
        status: 'ONLINE',
        online: true,
        runtimeConfig: { projectTags: ['STEADTRACK'] },
      }),
      makeExecutorNode({
        id: 'n-drain',
        name: 'draining-node',
        status: 'ONLINE',
        online: true,
        drainMode: true,
      }),
      makeExecutorNode({
        id: 'n-manual-offline',
        name: 'forced-offline-node',
        status: 'ONLINE',
        online: false,
        manualOverride: 'OFFLINE',
      }),
      makeExecutorNode({
        id: 'n-inbox',
        name: 'inbox-node',
        status: 'ONLINE',
        online: true,
        runtimeConfig: { executionMode: 'inbox-queue' },
      }),
    ]

    const blockedWrapper = mountDialog({ job: payJob, nodes })
    await nextTick()

    expect(blockedWrapper.get('[data-test="ai-assign-project-key"]').text()).toContain('PAY')
    expect(blockedWrapper.find('[data-test="ai-assign-no-compatible"]').exists()).toBe(true)
    expect(blockedWrapper.get('[data-test="ai-assign-confirm"]').attributes('disabled')).toBeDefined()

    const byName = (name: string) =>
      blockedWrapper.get(`[data-test="ai-assign-node-option"][data-node-name="${name}"]`)
    expect(byName('steadtrack-only-node').get('[data-test="ai-assign-node-incompatible-reasons"]').text()).toContain(
      '项目不匹配（仅支持：STEADTRACK）',
    )
    expect(byName('draining-node').get('[data-test="ai-assign-node-incompatible-reasons"]').text()).toContain(
      '排空中（暂停领单）',
    )
    expect(byName('forced-offline-node').get('[data-test="ai-assign-node-incompatible-reasons"]').text()).toContain(
      '已手动强制下线',
    )
    expect(byName('inbox-node').get('[data-test="ai-assign-node-incompatible-reasons"]').text()).toContain(
      '仅人工收件箱模式',
    )
    blockedWrapper.unmount()

    // 项目标签匹配（忽略大小写）时允许选择并提交
    const matchedNode = makeExecutorNode({
      id: 'n-pay-ok',
      name: 'pay-runner',
      status: 'ONLINE',
      online: true,
      runtimeConfig: { projectTags: ['pay'], allowedStages: ['CODING'], executionMode: 'auto-exec' },
    })
    mocks.assignAiJobNode.mockResolvedValueOnce(makeJob({ id: '42', targetNode: 'pay-runner' }))
    const okWrapper = mountDialog({ job: payJob, nodes: [...nodes, matchedNode] })
    await nextTick()

    expect(okWrapper.find('[data-test="ai-assign-no-compatible"]').exists()).toBe(false)
    expect(okWrapper.get('[data-test="ai-assign-confirm"]').attributes('disabled')).toBeUndefined()
    await okWrapper.get('[data-test="ai-assign-confirm"]').trigger('click')
    await flushPromises()
    expect(mocks.assignAiJobNode).toHaveBeenCalledWith(
      '42',
      expect.objectContaining({ targetNode: 'pay-runner' }),
    )
    okWrapper.unmount()
  })
})
