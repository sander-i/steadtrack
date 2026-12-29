// SPDX-License-Identifier: MIT
/* eslint-disable vue/one-component-per-file */
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createMemoryHistory, createRouter } from 'vue-router'
import { defineComponent, h, nextTick } from 'vue'
import { makeExecutorNode, makeGlobalConfig, makeJob } from './aiTestFixtures'

const {
  assignAiJobNodeMock,
  unassignAiJobNodeMock,
  transferAiJobNodeMock,
  msgSuccessMock,
  msgErrorMock,
  msgWarningMock,
  msgInfoMock,
} = vi.hoisted(() => ({
  assignAiJobNodeMock: vi.fn(),
  unassignAiJobNodeMock: vi.fn(),
  transferAiJobNodeMock: vi.fn(),
  msgSuccessMock: vi.fn(),
  msgErrorMock: vi.fn(),
  msgWarningMock: vi.fn(),
  msgInfoMock: vi.fn(),
}))

vi.mock('@/api/ai', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@/api/ai')>()
  return {
    ...actual,
    assignAiJobNode: assignAiJobNodeMock,
    unassignAiJobNode: unassignAiJobNodeMock,
    transferAiJobNode: transferAiJobNodeMock,
  }
})

vi.mock('element-plus', async (importOriginal) => {
  const actual = await importOriginal<typeof import('element-plus')>()
  return {
    ...actual,
    ElMessage: {
      success: msgSuccessMock,
      error: msgErrorMock,
      warning: msgWarningMock,
      info: msgInfoMock,
    },
  }
})

import AiTopologyPanel from './AiTopologyPanel.vue'

const SelectStub = defineComponent({
  name: 'ElSelect',
  props: {
    modelValue: { type: [String, Number], default: '' },
    disabled: { type: Boolean, default: false },
    clearable: { type: Boolean, default: false },
    filterable: { type: Boolean, default: false },
    placeholder: { type: String, default: '' },
    noMatchText: { type: String, default: '' },
  },
  emits: ['update:modelValue', 'change'],
  setup(props, { slots, emit }) {
    return () =>
      h(
        'select',
        {
          value: props.modelValue ?? '',
          disabled: props.disabled,
          'data-filterable': props.filterable ? 'true' : 'false',
          'data-clearable': props.clearable ? 'true' : 'false',
          'data-no-match-text': props.noMatchText,
          onChange: (event: Event) => {
            const value = (event.target as HTMLSelectElement).value
            emit('update:modelValue', value)
            emit('change', value)
          },
        },
        [
          ...(props.clearable ? [h('option', { value: '' }, props.placeholder)] : []),
          ...(slots.default?.() ?? []),
        ],
      )
  },
})

const OptionStub = defineComponent({
  name: 'ElOption',
  props: {
    label: { type: String, default: '' },
    value: { type: [String, Number], default: '' },
    disabled: { type: Boolean, default: false },
  },
  setup(props, { slots }) {
    return () =>
      h(
        'option',
        { value: props.value, disabled: props.disabled },
        slots.default ? slots.default() : props.label,
      )
  },
})

function makeRect(left: number, top: number, width: number, height: number): DOMRect {
  return {
    x: left,
    y: top,
    left,
    top,
    right: left + width,
    bottom: top + height,
    width,
    height,
    toJSON: () => ({}),
  } as DOMRect
}

/** 为拓扑容器、任务卡片、锚点与执行器节点注入稳定几何尺寸，驱动 SVG 连线与拖拽命中测试。 */
function mockTopologyGeometry(wrapper: VueWrapper): void {
  const bodyEl = wrapper.get('.topo-body').element as HTMLElement
  Object.defineProperty(bodyEl, 'offsetWidth', { configurable: true, value: 800 })
  Object.defineProperty(bodyEl, 'offsetHeight', { configurable: true, value: 420 })
  vi.spyOn(bodyEl, 'getBoundingClientRect').mockReturnValue(makeRect(0, 0, 800, 420))

  const taskEls = wrapper.findAll('[data-test="ai-topo-task-node"]')
  taskEls.forEach((node, idx) => {
    const el = node.element as HTMLElement
    const top = 30 + idx * 100
    vi.spyOn(el, 'getBoundingClientRect').mockReturnValue(makeRect(20, top, 280, 72))
    const anchor = node.find('[data-test="ai-topo-task-anchor"]')
    if (anchor.exists()) {
      vi.spyOn(anchor.element as HTMLElement, 'getBoundingClientRect').mockReturnValue(
        makeRect(289, top + 25, 22, 22),
      )
    }
  })

  const execEls = wrapper.findAll('[data-test="ai-topo-exec-node"]')
  execEls.forEach((node, idx) => {
    const el = node.element as HTMLElement
    const top = 30 + idx * 110
    vi.spyOn(el, 'getBoundingClientRect').mockReturnValue(makeRect(500, top, 260, 84))
  })
}

async function mountTopology(
  props: Partial<InstanceType<typeof AiTopologyPanel>['$props']> = {},
  withGeometry = false,
) {
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/home', name: 'home', component: { render: () => null } },
      { path: '/ai-automation', name: 'ai-automation', component: { render: () => null } },
    ],
  })
  await router.push('/ai-automation')
  await router.isReady()

  const wrapper = mount(AiTopologyPanel, {
    attachTo: document.body,
    props: {
      config: makeGlobalConfig({
        maxConcurrency: 3,
        executorNodes: [
          makeExecutorNode({ id: 'n1', name: 'exec-01', online: true, status: 'ONLINE', activeJobs: 1 }),
          makeExecutorNode({ id: 'n2', name: 'exec-02', online: true, status: 'ONLINE', activeJobs: 0 }),
          makeExecutorNode({ id: 'n3', name: 'exec-03', online: false, status: 'OFFLINE', activeJobs: 0 }),
          makeExecutorNode({ id: 'n4', name: 'exec-04', online: false, status: 'DISABLED', activeJobs: 0 }),
        ],
      }),
      jobs: [
        makeJob({
          id: 'j1',
          itemKey: 'STEADTRACK-59',
          status: 'RUNNING',
          stage: 'CODING',
          leaseOwner: 'exec-01',
          elapsedSeconds: '180',
        }),
        makeJob({
          id: 'j2',
          itemKey: 'STEADTRACK-60',
          status: 'QUEUED',
          stage: 'CODING',
          leaseOwner: null,
          targetNode: null,
        }),
      ],
      loading: false,
      error: null,
      featureDisabled: false,
      ...props,
    },
    global: {
      plugins: [router],
      stubs: {
        ElDialog: {
          name: 'ElDialog',
          props: ['modelValue', 'title'],
          template:
            '<div v-if="modelValue" class="el-dialog-stub" v-bind="$attrs"><header>{{ title }}</header><slot /><slot name="footer" /></div>',
        },
        ElAlert: {
          props: ['title', 'description', 'type'],
          template: '<div class="el-alert-stub"><strong>{{ title }}</strong><p>{{ description }}</p></div>',
        },
        ElButton: {
          props: ['disabled', 'loading', 'type'],
          template: '<button type="button" :disabled="disabled || loading" v-bind="$attrs"><slot /></button>',
        },
        'el-select': SelectStub,
        'el-option': OptionStub,
      },
    },
  })

  if (withGeometry) {
    mockTopologyGeometry(wrapper)
    // 触发一次 props 更新或重新计算以生成连线
    await wrapper.setProps({ jobs: [...(wrapper.props('jobs') ?? [])] })
    await nextTick()
  }

  return wrapper
}

/** 注入可控的 ResizeObserver 替身，便于在测试中触发拓扑连线重算。 */
function installMockResizeObserver(): { trigger: () => void } {
  let callback: ResizeObserverCallback | null = null
  class MockResizeObserver implements ResizeObserver {
    constructor(cb: ResizeObserverCallback) {
      callback = cb
    }
    observe(): void {}
    unobserve(): void {}
    disconnect(): void {}
  }
  vi.stubGlobal('ResizeObserver', MockResizeObserver)
  return {
    trigger() {
      callback?.([], {} as ResizeObserver)
    },
  }
}

/** 为拓扑容器、任务节点与执行器节点注入可预测的矩形坐标，用于在 happy-dom 下测试 SVG 连线计算。 */
function stubTopologyLayout(
  wrapper: VueWrapper,
  options: { width?: number; height?: number; execLeft?: number } = {},
): void {
  const width = options.width ?? 900
  const height = options.height ?? 420
  const execLeft = options.execLeft ?? 560

  const body = wrapper.find('.topo-body').element as HTMLElement
  Object.defineProperty(body, 'offsetWidth', { configurable: true, value: width })
  Object.defineProperty(body, 'offsetHeight', { configurable: true, value: height })
  vi.spyOn(body, 'getBoundingClientRect').mockReturnValue(makeRect(0, 0, width, height))

  wrapper.findAll('[data-test="ai-topo-task-node"]').forEach((node, index) => {
    vi.spyOn(node.element, 'getBoundingClientRect').mockReturnValue(
      makeRect(16, 36 + index * 96, 340, 72),
    )
  })

  wrapper.findAll('[data-test="ai-topo-exec-node"]').forEach((node, index) => {
    vi.spyOn(node.element, 'getBoundingClientRect').mockReturnValue(
      makeRect(execLeft, 36 + index * 116, 320, 88),
    )
  })
}

describe('AiTopologyPanel', () => {
  const mountedWrappers: VueWrapper[] = []

  beforeEach(() => {
    assignAiJobNodeMock.mockReset()
    unassignAiJobNodeMock.mockReset()
    transferAiJobNodeMock.mockReset()
    msgSuccessMock.mockReset()
    msgErrorMock.mockReset()
    msgWarningMock.mockReset()
    msgInfoMock.mockReset()
  })

  afterEach(() => {
    while (mountedWrappers.length > 0) {
      mountedWrappers.pop()?.unmount()
    }
    vi.restoreAllMocks()
    vi.unstubAllGlobals()
  })

  it('展示 4 张运维 KPI、拓扑卡头部无独立主题切换按钮且保留图例与 LIVE 徽标', async () => {
    const wrapper = await mountTopology()
    mountedWrappers.push(wrapper)

    expect(wrapper.find('[data-test="ai-topo-move-tip"]').text()).toContain('工作台 Dashboard')
    expect(wrapper.find('[data-test="ai-topo-kpi-executors"]').text()).toContain('2')
    expect(wrapper.find('[data-test="ai-topo-kpi-slots"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="ai-topo-kpi-duration"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="ai-topo-kpi-queued"]').text()).toContain('1')

    const topoCard = wrapper.get('[data-test="ai-topology-card"]')
    // 强制要求：拓扑卡右上角头部无独立深/浅色切换按钮，仅保留图例
    expect(topoCard.get('.topo-head').findAll('button')).toHaveLength(0)
    expect(topoCard.get('[data-test="ai-topology-legend"]').text()).toContain('执行中')
    expect(topoCard.get('[data-test="ai-topology-legend"]').text()).toContain('等待派发')
    expect(topoCard.get('[data-test="ai-topology-legend"]').text()).toContain('离线')

    const liveBadge = wrapper.get('[data-test="ai-topo-live-badge"]')
    expect(liveBadge.text()).toContain('LIVE')
    expect(liveBadge.classes()).toContain('v3-live-badge')
    expect(liveBadge.classes()).not.toContain('dot')

    await wrapper.get('[data-test="ai-topo-view-queue"]').trigger('click')
    expect(wrapper.emitted('open-queued')).toHaveLength(1)
  })

  it('加载 / 失败（含错误码与请求 ID）/ 7001 未启用 / 空态正确渲染', async () => {
    const loading = await mountTopology({ loading: true })
    mountedWrappers.push(loading)
    expect(loading.find('[data-test="ai-topology-loading"]').exists()).toBe(true)

    const disabled = await mountTopology({ featureDisabled: true })
    mountedWrappers.push(disabled)
    expect(disabled.find('[data-test="ai-topology-feature-disabled"]').exists()).toBe(true)

    const errored = await mountTopology({
      error: { message: '服务异常', code: 5001, traceId: 'req-abc' },
    })
    mountedWrappers.push(errored)
    expect(errored.get('[data-test="ai-topology-error"]').text()).toContain('错误码 5001')
    expect(errored.get('[data-test="ai-topology-error"]').text()).toContain('请求 ID req-abc')

    const empty = await mountTopology({
      config: makeGlobalConfig({ executorNodes: [] }),
      jobs: [],
    })
    mountedWrappers.push(empty)
    expect(empty.find('[data-test="ai-topology-empty"]').exists()).toBe(true)
    await empty.get('[data-test="ai-topology-empty"] button').trigger('click')
    expect(empty.emitted('open-agents')).toHaveLength(1)
  })

  it('支持任务悬停高亮、点击打开时间线、阶段瓶颈高亮与实时事件流渲染', async () => {
    const wrapper = await mountTopology({
      jobs: [
        makeJob({
          id: 'j1',
          itemKey: 'STEADTRACK-59',
          status: 'RUNNING',
          stage: 'CODING',
          leaseOwner: 'exec-01',
          elapsedSeconds: '180',
          eventSummary: '正在重构工作台',
        }),
        makeJob({
          id: 'j3',
          itemKey: 'STEADTRACK-61',
          status: 'SUCCEEDED',
          stage: 'TESTING',
          leaseOwner: 'exec-01',
          elapsedSeconds: '600',
          eventSummary: '测试全部通过',
        }),
      ],
    })
    mountedWrappers.push(wrapper)

    const taskNodes = wrapper.findAll('[data-test="ai-topo-task-node"]')
    expect(taskNodes).toHaveLength(1)

    await taskNodes[0]!.trigger('mouseenter')
    expect(taskNodes[0]!.classes()).toContain('is-hl')
    await taskNodes[0]!.trigger('mouseleave')
    expect(taskNodes[0]!.classes()).not.toContain('is-hl')

    await taskNodes[0]!.trigger('click')
    expect(wrapper.emitted('select-job')?.[0]?.[0]).toMatchObject({ id: 'j1' })

    expect(wrapper.get('[data-test="ai-topo-stage-durations"]').text()).toContain('瓶颈：AI 测试')
    expect(wrapper.get('[data-test="ai-topo-realtime-feed"]').text()).toContain('STEADTRACK-59 正在重构工作台')
  })

  it('点击排队任务右侧锚点弹出节点菜单（含状态与槽位），选中在线节点完成指派且不误触时间线', async () => {
    assignAiJobNodeMock.mockResolvedValue(
      makeJob({ id: 'j2', itemKey: 'STEADTRACK-60', status: 'QUEUED', targetNode: 'exec-02' }),
    )
    const wrapper = await mountTopology({}, true)
    mountedWrappers.push(wrapper)

    // 初始仅 RUNNING 任务 j1 有连线，未指派的 QUEUED 任务 j2 无连线
    expect(wrapper.findAll('[data-test="ai-topo-line-hit"]')).toHaveLength(1)

    const anchor = wrapper.get('[data-test="ai-topo-task-anchor"][data-job-id="j2"]')
    await anchor.trigger('click')
    expect(wrapper.emitted('select-job')).toBeUndefined()

    const menu = wrapper.get('[data-test="ai-topo-anchor-menu"]')
    expect(menu.text()).toContain('exec-01')
    expect(menu.text()).toContain('1/3')
    expect(menu.text()).toContain('exec-02')
    expect(menu.text()).toContain('0/3')
    expect(menu.text()).toContain('离线')
    expect(menu.text()).toContain('已禁用')

    // 离线与禁用节点选项不可点击
    expect(
      menu.get('[data-test="ai-topo-anchor-option"][data-node-name="exec-03"]').attributes('disabled'),
    ).toBeDefined()
    expect(
      menu.get('[data-test="ai-topo-anchor-option"][data-node-name="exec-04"]').attributes('disabled'),
    ).toBeDefined()

    // 选中在线节点 exec-02 完成指派
    await menu.get('[data-test="ai-topo-anchor-option"][data-node-name="exec-02"]').trigger('click')
    await flushPromises()
    await nextTick()

    expect(assignAiJobNodeMock).toHaveBeenCalledTimes(1)
    expect(assignAiJobNodeMock).toHaveBeenCalledWith(
      'j2',
      expect.objectContaining({ targetNode: 'exec-02' }),
    )
    expect(wrapper.emitted('jobs-changed')).toHaveLength(1)
    expect(msgSuccessMock).toHaveBeenCalled()
    expect(wrapper.find('[data-test="ai-topo-anchor-menu"]').exists()).toBe(false)
    // 连线已实时刷新为 2 条（j1 -> exec-01, j2 -> exec-02）
    expect(wrapper.findAll('[data-test="ai-topo-line-hit"]')).toHaveLength(2)
    expect(wrapper.get('[data-test="ai-topo-task-assign-label"]').text()).toContain('已指派：exec-02')
  })

  it('支持从排队任务右侧锚点拖动连线至在线执行器释放指派，拖至离线/禁用或空白处不发请求', async () => {
    assignAiJobNodeMock.mockResolvedValue(
      makeJob({ id: 'j2', itemKey: 'STEADTRACK-60', status: 'QUEUED', targetNode: 'exec-02' }),
    )
    const wrapper = await mountTopology({}, true)
    mountedWrappers.push(wrapper)

    const anchor = wrapper.get('[data-test="ai-topo-task-anchor"][data-job-id="j2"]')

    // 1. 拖到空白处松手 -> 不发请求
    await anchor.trigger('mousedown', { button: 0, clientX: 300, clientY: 160 })
    window.dispatchEvent(new MouseEvent('mousemove', { clientX: 380, clientY: 160 }))
    await nextTick()
    expect(wrapper.find('[data-test="ai-topo-drag-preview"]').exists()).toBe(true)
    window.dispatchEvent(new MouseEvent('mouseup', { clientX: 380, clientY: 160 }))
    await nextTick()
    expect(wrapper.find('[data-test="ai-topo-drag-preview"]').exists()).toBe(false)
    expect(assignAiJobNodeMock).not.toHaveBeenCalled()

    // 2. 拖到离线节点 exec-03 (top=250, left=500..760, height=84) -> 显示禁止放置，松手警告不发请求
    await anchor.trigger('mousedown', { button: 0, clientX: 300, clientY: 160 })
    window.dispatchEvent(new MouseEvent('mousemove', { clientX: 560, clientY: 280 }))
    await nextTick()
    const offlineCard = wrapper.get('[data-test="ai-topo-exec-node"][data-node-name="exec-03"]')
    expect(offlineCard.classes()).toContain('is-drop-invalid')
    expect(offlineCard.get('[data-test="ai-topo-drop-hint"]').text()).toContain('禁止放置')
    window.dispatchEvent(new MouseEvent('mouseup', { clientX: 560, clientY: 280 }))
    await nextTick()
    expect(assignAiJobNodeMock).not.toHaveBeenCalled()
    expect(msgWarningMock).toHaveBeenCalledWith(expect.stringContaining('离线'))

    // 3. 拖到禁用节点 exec-04 (top=360) -> 禁止放置，不发请求
    await anchor.trigger('mousedown', { button: 0, clientX: 300, clientY: 160 })
    window.dispatchEvent(new MouseEvent('mousemove', { clientX: 560, clientY: 390 }))
    await nextTick()
    const disabledCard = wrapper.get('[data-test="ai-topo-exec-node"][data-node-name="exec-04"]')
    expect(disabledCard.classes()).toContain('is-drop-invalid')
    window.dispatchEvent(new MouseEvent('mouseup', { clientX: 560, clientY: 390 }))
    await nextTick()
    expect(assignAiJobNodeMock).not.toHaveBeenCalled()
    expect(msgWarningMock).toHaveBeenCalledWith(expect.stringContaining('已禁用'))

    // 4. 拖到在线节点 exec-02 (top=140, left=500..760, height=84) -> 可放置高亮，松手调用指派接口
    await anchor.trigger('mousedown', { button: 0, clientX: 300, clientY: 160 })
    window.dispatchEvent(new MouseEvent('mousemove', { clientX: 560, clientY: 170 }))
    await nextTick()
    const onlineCard = wrapper.get('[data-test="ai-topo-exec-node"][data-node-name="exec-02"]')
    expect(onlineCard.classes()).toContain('is-drop-valid')
    expect(onlineCard.get('[data-test="ai-topo-drop-hint"]').text()).toContain('松手即可指派')
    window.dispatchEvent(new MouseEvent('mouseup', { clientX: 560, clientY: 170 }))
    await flushPromises()
    await nextTick()

    expect(assignAiJobNodeMock).toHaveBeenCalledTimes(1)
    expect(assignAiJobNodeMock).toHaveBeenCalledWith(
      'j2',
      expect.objectContaining({ targetNode: 'exec-02' }),
    )
    expect(wrapper.emitted('jobs-changed')).toHaveLength(1)
  })

  it('点击 QUEUED 已指派连线可取消指派（清空 targetNode）或改派其他节点', async () => {
    unassignAiJobNodeMock.mockResolvedValue(
      makeJob({ id: 'j2', itemKey: 'STEADTRACK-60', status: 'QUEUED', targetNode: null }),
    )
    assignAiJobNodeMock.mockResolvedValue(
      makeJob({ id: 'j2', itemKey: 'STEADTRACK-60', status: 'QUEUED', targetNode: 'exec-02' }),
    )

    const wrapper = await mountTopology(
      {
        jobs: [
          makeJob({
            id: 'j1',
            itemKey: 'STEADTRACK-59',
            status: 'RUNNING',
            stage: 'CODING',
            leaseOwner: 'exec-01',
          }),
          makeJob({
            id: 'j2',
            itemKey: 'STEADTRACK-60',
            status: 'QUEUED',
            stage: 'CODING',
            targetNode: 'exec-01',
          }),
        ],
      },
      true,
    )
    mountedWrappers.push(wrapper)

    // 先测键盘 Enter 打开连线菜单并改派到 exec-02
    const queuedLine = wrapper.get('[data-test="ai-topo-line-hit"][data-job-id="j2"]')
    await queuedLine.trigger('keydown.enter')
    await nextTick()

    const lineMenu = wrapper.get('[data-test="ai-topo-line-menu"]')
    expect(lineMenu.text()).toContain('STEADTRACK-60 → exec-01')
    await lineMenu.get('[data-test="ai-topo-line-reassign"][data-node-name="exec-02"]').trigger('click')
    await flushPromises()
    await nextTick()

    expect(assignAiJobNodeMock).toHaveBeenCalledWith(
      'j2',
      expect.objectContaining({ targetNode: 'exec-02' }),
    )

    // 再点击改派后的连线，选择「取消指派」
    const reassignedLine = wrapper.get('[data-test="ai-topo-line-hit"][data-job-id="j2"]')
    await reassignedLine.trigger('click')
    await nextTick()
    await wrapper.get('[data-test="ai-topo-line-unassign"]').trigger('click')
    await flushPromises()
    await nextTick()

    expect(unassignAiJobNodeMock).toHaveBeenCalledWith('j2', expect.any(String))
    expect(wrapper.find('[data-test="ai-topo-line-hit"][data-job-id="j2"]').exists()).toBe(false)
    expect(wrapper.emitted('jobs-changed')).toHaveLength(2)
  })

  it('点击 RUNNING 连线弹出风险提醒二次确认弹窗，可选择目标节点与原因并调用转移接口', async () => {
    transferAiJobNodeMock.mockResolvedValue(
      makeJob({ id: 'j99', itemKey: 'STEADTRACK-59', status: 'QUEUED', targetNode: 'exec-02' }),
    )
    const wrapper = await mountTopology({}, true)
    mountedWrappers.push(wrapper)

    const runningLine = wrapper.get('[data-test="ai-topo-line-hit"][data-job-id="j1"]')
    await runningLine.trigger('click')
    await nextTick()

    const dialog = wrapper.get('[data-test="ai-topo-transfer-dialog"]')
    expect(dialog.text()).toContain('停止原执行器任务并转移')
    expect(dialog.text()).toContain('额度用完')

    // 候选下拉应排除当前执行器 exec-01 以及离线/禁用节点，仅保留 exec-02
    const select = dialog.get('[data-test="ai-topo-transfer-target"]')
    const options = select.findAll('option').map((opt) => opt.attributes('value'))
    expect(options).toContain('exec-02')
    expect(options).not.toContain('exec-01')
    expect(options).not.toContain('exec-03')
    expect(options).not.toContain('exec-04')

    await select.setValue('exec-02')
    await dialog.get('[data-test="ai-topo-transfer-reason"]').setValue('原节点额度已用完')
    await dialog.get('[data-test="ai-topo-transfer-confirm"]').trigger('click')
    await flushPromises()

    expect(transferAiJobNodeMock).toHaveBeenCalledTimes(1)
    expect(transferAiJobNodeMock).toHaveBeenCalledWith(
      'j1',
      expect.objectContaining({
        targetNode: 'exec-02',
        reason: '原节点额度已用完',
      }),
    )
    expect(wrapper.emitted('jobs-changed')).toHaveLength(1)
    expect(msgSuccessMock).toHaveBeenCalled()
  })

  it('操作失败时清晰提示错误原因并自动回滚恢复原连线状态', async () => {
    assignAiJobNodeMock.mockRejectedValue(new Error('目标节点配额已满'))
    unassignAiJobNodeMock.mockRejectedValue(new Error('任务已被领取，无法取消指派'))
    transferAiJobNodeMock.mockRejectedValue(new Error('转移失败：目标节点不可达'))

    const wrapper = await mountTopology(
      {
        jobs: [
          makeJob({
            id: 'j1',
            itemKey: 'STEADTRACK-59',
            status: 'RUNNING',
            stage: 'CODING',
            leaseOwner: 'exec-01',
          }),
          makeJob({
            id: 'j2',
            itemKey: 'STEADTRACK-60',
            status: 'QUEUED',
            stage: 'CODING',
            targetNode: 'exec-01',
          }),
        ],
      },
      true,
    )
    mountedWrappers.push(wrapper)

    // 1. 改派失败 -> 回滚回 exec-01 并展示错误
    await wrapper.get('[data-test="ai-topo-task-anchor"][data-job-id="j2"]').trigger('click')
    await wrapper
      .get('[data-test="ai-topo-anchor-option"][data-node-name="exec-02"]')
      .trigger('click')
    await flushPromises()
    await nextTick()

    expect(wrapper.get('[data-test="ai-topo-action-error"]').text()).toContain('目标节点配额已满')
    expect(msgErrorMock).toHaveBeenCalled()
    expect(
      wrapper.get('[data-test="ai-topo-line-hit"][data-job-id="j2"]').attributes('data-exec-name'),
    ).toBe('exec-01')

    // 2. 取消指派失败 -> 原连线保持存在并展示错误
    await wrapper.get('[data-test="ai-topo-line-hit"][data-job-id="j2"]').trigger('click')
    await nextTick()
    await wrapper.get('[data-test="ai-topo-line-unassign"]').trigger('click')
    await flushPromises()
    await nextTick()

    expect(wrapper.get('[data-test="ai-topo-action-error"]').text()).toContain('任务已被领取')
    expect(wrapper.find('[data-test="ai-topo-line-hit"][data-job-id="j2"]').exists()).toBe(true)

    // 3. 运行中转移失败 -> 弹窗内显示错误并保留表单
    await wrapper.get('[data-test="ai-topo-line-hit"][data-job-id="j1"]').trigger('click')
    await nextTick()
    await wrapper.get('[data-test="ai-topo-transfer-confirm"]').trigger('click')
    await flushPromises()
    await nextTick()

    expect(wrapper.get('[data-test="ai-topo-transfer-error"]').text()).toContain('目标节点不可达')
    expect(wrapper.find('[data-test="ai-topo-transfer-dialog"]').exists()).toBe(true)
  })

  it('QUEUED 指定 targetNode 准确连向目标节点，未指派任务不画虚假连线并展示未指派提示', async () => {
    const mockResize = installMockResizeObserver()

    const wrapper = await mountTopology({
      config: makeGlobalConfig({
        executorNodes: [
          makeExecutorNode({ id: 'n-phub', name: 'worker-02', online: true, activeJobs: 0 }),
          makeExecutorNode({ id: 'n-win16', name: 'win-runner-01', online: true, activeJobs: 1 }),
          makeExecutorNode({ id: 'n-gemini', name: 'win-gemini', online: true, activeJobs: 0 }),
        ],
      }),
      jobs: [
        makeJob({
          id: 'j-run',
          itemKey: 'STEADTRACK-70',
          status: 'RUNNING',
          leaseOwner: 'win-runner-01',
          targetNode: 'worker-02',
        }),
        makeJob({
          id: 'j-queued-gemini',
          itemKey: 'STEADTRACK-71',
          status: 'QUEUED',
          leaseOwner: null,
          targetNode: 'win-gemini',
        }),
        makeJob({
          id: 'j-queued-none',
          itemKey: 'STEADTRACK-81',
          status: 'QUEUED',
          leaseOwner: null,
          targetNode: null,
        }),
        makeJob({
          id: 'j-queued-ghost',
          itemKey: 'STEADTRACK-82',
          status: 'QUEUED',
          leaseOwner: null,
          targetNode: 'ghost-node',
        }),
      ],
    })
    mountedWrappers.push(wrapper)

    stubTopologyLayout(wrapper)
    mockResize.trigger()
    await nextTick()

    // 仅 j-run -> win-runner-01 与 j-queued-gemini -> win-gemini 两条线，未指派与未知目标均不产生虚假连线
    const branches = wrapper.findAll('[data-test="ai-topo-branch"]')
    expect(branches).toHaveLength(2)

    const runBranch = wrapper.get('[data-test="ai-topo-branch"][data-job-id="j-run"]')
    expect(runBranch.attributes('data-exec-key')).toBe('n-win16')
    expect(runBranch.attributes('data-mode')).toBe('running')

    const queuedBranch = wrapper.get('[data-test="ai-topo-branch"][data-job-id="j-queued-gemini"]')
    expect(queuedBranch.attributes('data-exec-key')).toBe('n-gemini')
    expect(queuedBranch.attributes('data-mode')).toBe('waiting')

    expect(
      wrapper.find('[data-test="ai-topo-branch"][data-job-id="j-queued-none"]').exists(),
    ).toBe(false)
    expect(
      wrapper.find('[data-test="ai-topo-branch"][data-job-id="j-queued-ghost"]').exists(),
    ).toBe(false)
    // worker-02 没有任何连线误连
    expect(wrapper.find('[data-test="ai-topo-branch"][data-exec-key="n-phub"]').exists()).toBe(false)

    // 未指派任务卡片展示「未指派」标识与未连接状态
    const unassignedCard = wrapper.get('[data-test="ai-topo-task-node"][data-job-id="j-queued-none"]')
    expect(unassignedCard.classes()).toContain('is-unassigned')
    expect(unassignedCard.get('[data-test="ai-topo-task-unassigned"]').text()).toBe('未指派')
    expect(unassignedCard.get('[data-test="ai-topo-task-target"]').text()).toBe('未指派')

    // 指定了不存在节点的任务卡片提示「目标未知」且不画虚假连线
    const ghostCard = wrapper.get('[data-test="ai-topo-task-node"][data-job-id="j-queued-ghost"]')
    expect(ghostCard.classes()).toContain('is-unassigned')
    expect(ghostCard.get('[data-test="ai-topo-task-unassigned"]').text()).toBe('目标未知')
    expect(ghostCard.get('[data-test="ai-topo-task-target"]').text()).toBe('ghost-node（未找到）')

    // 已指派排队任务展示目标节点名称
    const assignedQueuedCard = wrapper.get(
      '[data-test="ai-topo-task-node"][data-job-id="j-queued-gemini"]',
    )
    expect(assignedQueuedCard.classes()).not.toContain('is-unassigned')
    expect(assignedQueuedCard.find('[data-test="ai-topo-task-unassigned"]').exists()).toBe(false)
    expect(assignedQueuedCard.get('[data-test="ai-topo-task-target"]').text()).toBe('win-gemini')
  })

  it('3 个任务指向同一执行器时中间汇流合并，支持分支+主干高亮联动与 ResizeObserver 重算', async () => {
    const mockResize = installMockResizeObserver()

    const wrapper = await mountTopology({
      config: makeGlobalConfig({
        executorNodes: [
          makeExecutorNode({ id: 'n-phub', name: 'worker-02', online: true, activeJobs: 0 }),
          makeExecutorNode({ id: 'n-gemini', name: 'win-gemini', online: true, activeJobs: 1 }),
        ],
      }),
      jobs: [
        makeJob({
          id: 'j-run-1',
          itemKey: 'STEADTRACK-81A',
          status: 'RUNNING',
          leaseOwner: 'win-gemini',
          targetNode: 'win-gemini',
        }),
        makeJob({
          id: 'j-wait-1',
          itemKey: 'STEADTRACK-81B',
          status: 'QUEUED',
          leaseOwner: null,
          targetNode: 'win-gemini',
        }),
        makeJob({
          id: 'j-wait-2',
          itemKey: 'STEADTRACK-81C',
          status: 'QUEUED',
          leaseOwner: null,
          targetNode: 'win-gemini',
        }),
      ],
    })
    mountedWrappers.push(wrapper)

    stubTopologyLayout(wrapper, { width: 900, execLeft: 560 })
    mockResize.trigger()
    await nextTick()

    // 3 条分支全部汇流到 1 个公共汇流点与 1 组混合主干（含实线轨 + 虚线轨）
    const branches = wrapper.findAll('[data-test="ai-topo-branch"]')
    expect(branches).toHaveLength(3)
    expect(branches.every((b) => b.attributes('data-merged') === 'true')).toBe(true)
    expect(branches.every((b) => b.attributes('data-exec-key') === 'n-gemini')).toBe(true)

    const hub = wrapper.get('[data-test="ai-topo-hub"][data-exec-key="n-gemini"]')
    expect(hub.attributes('data-count')).toBe('3')
    const initialHubX = Number(hub.attributes('cx'))

    const runningTrunk = wrapper.get('[data-test="ai-topo-trunk"][data-track="running"]')
    const waitingTrunk = wrapper.get('[data-test="ai-topo-trunk"][data-track="waiting"]')
    const packet = wrapper.get('[data-test="ai-topo-packet"][data-job-id="j-run-1"]')

    // 悬停运行中任务：仅高亮运行中分支 + 汇流点 + 运行中主干实线 + 流动圆点 + 目标执行器
    const runCard = wrapper.get('[data-test="ai-topo-task-node"][data-job-id="j-run-1"]')
    const waitCard1 = wrapper.get('[data-test="ai-topo-task-node"][data-job-id="j-wait-1"]')
    const geminiExec = wrapper.get('[data-test="ai-topo-exec-node"][data-exec-id="n-gemini"]')

    await runCard.trigger('mouseenter')
    expect(
      wrapper.get('[data-test="ai-topo-branch"][data-job-id="j-run-1"]').classes(),
    ).toContain('is-hl')
    expect(
      wrapper.get('[data-test="ai-topo-branch"][data-job-id="j-wait-1"]').classes(),
    ).not.toContain('is-hl')
    expect(runningTrunk.classes()).toContain('is-hl')
    expect(waitingTrunk.classes()).not.toContain('is-hl')
    expect(hub.classes()).toContain('is-hl')
    expect(packet.classes()).toContain('is-hl')
    expect(geminiExec.classes()).toContain('is-hl')
    await runCard.trigger('mouseleave')

    // 悬停排队任务：高亮该排队分支 + 汇流点 + 排队主干虚线，运行中主干实线不高亮
    await waitCard1.trigger('mouseenter')
    expect(
      wrapper.get('[data-test="ai-topo-branch"][data-job-id="j-wait-1"]').classes(),
    ).toContain('is-hl')
    expect(waitingTrunk.classes()).toContain('is-hl')
    expect(runningTrunk.classes()).not.toContain('is-hl')
    expect(hub.classes()).toContain('is-hl')
    await waitCard1.trigger('mouseleave')

    // 悬停执行器节点：联动高亮所有 3 条分支、双轨主干、汇流点与 3 张任务卡片
    await geminiExec.trigger('mouseenter')
    expect(branches.every((b) => b.classes().includes('is-hl'))).toBe(true)
    expect(runningTrunk.classes()).toContain('is-hl')
    expect(waitingTrunk.classes()).toContain('is-hl')
    expect(hub.classes()).toContain('is-hl')
    expect(runCard.classes()).toContain('is-hl')
    expect(waitCard1.classes()).toContain('is-hl')
    await geminiExec.trigger('mouseleave')

    // 窗口缩放触发 ResizeObserver：重新计算 viewBox、汇流点坐标与流动圆点轨迹
    const initialPacketPath = wrapper
      .get('[data-test="ai-topo-packet"][data-job-id="j-run-1"] animateMotion')
      .attributes('path')
    stubTopologyLayout(wrapper, { width: 1200, execLeft: 820 })
    mockResize.trigger()
    await nextTick()

    expect(wrapper.get('[data-test="ai-topo-svg"]').attributes('viewBox')).toBe('0 0 1200 420')
    const resizedHubX = Number(wrapper.get('[data-test="ai-topo-hub"]').attributes('cx'))
    expect(resizedHubX).toBeGreaterThan(initialHubX)
    const resizedPacketPath = wrapper
      .get('[data-test="ai-topo-packet"][data-job-id="j-run-1"] animateMotion')
      .attributes('path')
    expect(resizedPacketPath).not.toBe(initialPacketPath)
    expect(resizedPacketPath?.endsWith(',816.0 196.0')).toBe(true)
  })

  it('3 个纯排队任务汇流合并仅渲染等待主干，悬停未指派任务不误高亮执行器，指定离线节点仍准确连线', async () => {
    const mockResize = installMockResizeObserver()

    const wrapper = await mountTopology({
      config: makeGlobalConfig({
        executorNodes: [
          makeExecutorNode({ id: 'n-phub', name: 'worker-02', online: true, activeJobs: 0 }),
          makeExecutorNode({ id: 'n-gemini', name: 'win-gemini', online: false, activeJobs: 0 }),
        ],
      }),
      jobs: [
        makeJob({
          id: 'q-1',
          itemKey: 'STEADTRACK-81-1',
          status: 'QUEUED',
          leaseOwner: null,
          targetNode: 'win-gemini',
        }),
        makeJob({
          id: 'q-2',
          itemKey: 'STEADTRACK-81-2',
          status: 'QUEUED',
          leaseOwner: null,
          targetNode: 'win-gemini',
        }),
        makeJob({
          id: 'q-3',
          itemKey: 'STEADTRACK-81-3',
          status: 'QUEUED',
          leaseOwner: null,
          targetNode: 'win-gemini',
        }),
        makeJob({
          id: 'r-unassigned',
          itemKey: 'STEADTRACK-81-4',
          status: 'RUNNING',
          leaseOwner: 'removed-node',
          targetNode: 'worker-02',
        }),
      ],
    })
    mountedWrappers.push(wrapper)

    stubTopologyLayout(wrapper, { width: 920, execLeft: 580 })
    mockResize.trigger()
    await nextTick()

    // 3 个排队任务全部汇入离线节点 win-gemini；worker-02 与未知持租节点任务不产生虚假连线
    const branches = wrapper.findAll('[data-test="ai-topo-branch"]')
    expect(branches).toHaveLength(3)
    expect(branches.every((b) => b.attributes('data-exec-key') === 'n-gemini')).toBe(true)
    expect(branches.every((b) => b.attributes('data-mode') === 'waiting')).toBe(true)
    expect(wrapper.find('[data-test="ai-topo-branch"][data-exec-key="n-phub"]').exists()).toBe(false)

    const trunkGroup = wrapper.get('[data-test="ai-topo-trunk-group"][data-exec-key="n-gemini"]')
    expect(trunkGroup.attributes('data-mode')).toBe('waiting')
    expect(trunkGroup.attributes('data-count')).toBe('3')
    expect(wrapper.findAll('[data-test="ai-topo-trunk"][data-track="waiting"]')).toHaveLength(1)
    expect(wrapper.findAll('[data-test="ai-topo-trunk"][data-track="running"]')).toHaveLength(0)
    expect(wrapper.findAll('[data-test="ai-topo-packet"]')).toHaveLength(0)

    // 持租节点不存在的任务标记为「目标未知」，悬停时不误高亮任何执行器
    const unknownLeaseCard = wrapper.get(
      '[data-test="ai-topo-task-node"][data-job-id="r-unassigned"]',
    )
    expect(unknownLeaseCard.get('[data-test="ai-topo-task-unassigned"]').text()).toBe('目标未知')
    expect(unknownLeaseCard.get('[data-test="ai-topo-task-target"]').text()).toBe(
      'removed-node（未找到）',
    )

    await unknownLeaseCard.trigger('mouseenter')
    expect(unknownLeaseCard.classes()).toContain('is-hl')
    expect(wrapper.get('[data-test="ai-topo-svg"]').classes()).toContain('is-focus')
    expect(
      wrapper.findAll('[data-test="ai-topo-exec-node"]').every((node) => !node.classes().includes('is-hl')),
    ).toBe(true)
    await unknownLeaseCard.trigger('mouseleave')
  })

  it('3 个全运行中任务指向同一执行器时仅渲染运行中主干与 3 个流动圆点', async () => {
    const mockResize = installMockResizeObserver()

    const wrapper = await mountTopology({
      config: makeGlobalConfig({
        executorNodes: [
          makeExecutorNode({ id: 'n-phub', name: 'worker-02', online: true, activeJobs: 0 }),
          makeExecutorNode({ id: 'n-gemini', name: 'win-gemini', online: true, activeJobs: 3 }),
        ],
      }),
      jobs: [
        makeJob({ id: 'r1', itemKey: 'STEADTRACK-91', status: 'RUNNING', leaseOwner: 'win-gemini' }),
        makeJob({ id: 'r2', itemKey: 'STEADTRACK-92', status: 'RUNNING', leaseOwner: 'win-gemini' }),
        makeJob({ id: 'r3', itemKey: 'STEADTRACK-93', status: 'RUNNING', leaseOwner: 'win-gemini' }),
      ],
    })
    mountedWrappers.push(wrapper)

    stubTopologyLayout(wrapper, { width: 920, execLeft: 580 })
    mockResize.trigger()
    await nextTick()

    const trunkGroup = wrapper.get('[data-test="ai-topo-trunk-group"][data-exec-key="n-gemini"]')
    expect(trunkGroup.attributes('data-mode')).toBe('running')
    expect(trunkGroup.attributes('data-count')).toBe('3')
    expect(wrapper.findAll('[data-test="ai-topo-trunk"][data-track="running"]')).toHaveLength(1)
    expect(wrapper.findAll('[data-test="ai-topo-trunk"][data-track="waiting"]')).toHaveLength(0)
    expect(wrapper.findAll('[data-test="ai-topo-packet"]')).toHaveLength(3)
  })

  it('拓扑卡深浅主题完全通过全局 tokens.css 令牌驱动，不在 scoped 样式中混用 :global()，且锚点列层叠高于连线层', () => {
    const sfcSource = readFileSync(resolve(__dirname, './AiTopologyPanel.vue'), 'utf8')
    const tokensSource = readFileSync(resolve(__dirname, '../../styles/tokens.css'), 'utf8')

    expect(sfcSource).not.toContain(':global(')
    expect(sfcSource).toContain('.topo-exec.is-off.is-hl')
    expect(sfcSource).toContain('var(--v3-topo-bg)')
    expect(sfcSource).toContain('var(--v3-topo-hub-run)')
    expect(sfcSource).toContain('var(--v3-topo-pill-unassigned-bg)')
    expect(sfcSource).toContain(':key="line.path"')
    expect(sfcSource).toMatch(/\.topo-col\s*\{[\s\S]*z-index:\s*3;/)
    expect(sfcSource).toMatch(/\.topo-body\.is-dragging\s+\.topo-svg\s*\{[\s\S]*z-index:\s*4;/)
    expect(tokensSource).toContain('--v3-topo-bg:')
    expect(tokensSource).toContain('--v3-topo-hub-run:')
    expect(tokensSource).toContain('--v3-topo-pill-unassigned-bg:')
    expect(tokensSource).toMatch(/\[data-theme='dark'\][\s\S]*--v3-topo-bg:[\s\S]*linear-gradient/)
    expect(tokensSource).toMatch(/\[data-theme='dark'\][\s\S]*--v3-topo-hub-run:/)
    expect(tokensSource).toMatch(/\[data-theme='dark'\][\s\S]*--v3-topo-pill-unassigned-bg:/)
  })

  it('锚点菜单点击当前已指派节点不发冗余请求，按 Escape 关闭菜单并恢复焦点，拖拽中按 Escape 可安全取消', async () => {
    const wrapper = await mountTopology(
      {
        jobs: [
          makeJob({
            id: 'j2',
            itemKey: 'STEADTRACK-60',
            status: 'QUEUED',
            stage: 'CODING',
            targetNode: 'exec-01',
          }),
        ],
      },
      true,
    )
    mountedWrappers.push(wrapper)

    const anchor = wrapper.get('[data-test="ai-topo-task-anchor"][data-job-id="j2"]')
    await anchor.trigger('click')
    await nextTick()

    // 点击当前已指派节点 exec-01 -> 轻提示并关闭菜单，不发写请求
    await wrapper
      .get('[data-test="ai-topo-anchor-option"][data-node-name="exec-01"]')
      .trigger('click')
    await flushPromises()
    expect(assignAiJobNodeMock).not.toHaveBeenCalled()
    expect(msgInfoMock).toHaveBeenCalledWith(expect.stringContaining('已指派给节点 exec-01'))
    expect(wrapper.find('[data-test="ai-topo-anchor-menu"]').exists()).toBe(false)

    // 再次打开锚点菜单后按 Escape 关闭，并将焦点还回锚点按钮
    await anchor.trigger('click')
    await nextTick()
    expect(wrapper.find('[data-test="ai-topo-anchor-menu"]').exists()).toBe(true)
    document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape' }))
    await nextTick()
    expect(wrapper.find('[data-test="ai-topo-anchor-menu"]').exists()).toBe(false)
    expect(document.activeElement).toBe(anchor.element)

    // 拖拽途中按 Escape 立即中止预览且不发请求
    await anchor.trigger('mousedown', { button: 0, clientX: 300, clientY: 160 })
    window.dispatchEvent(new MouseEvent('mousemove', { clientX: 560, clientY: 170 }))
    await nextTick()
    expect(wrapper.find('[data-test="ai-topo-drag-preview"]').exists()).toBe(true)
    window.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape' }))
    await nextTick()
    expect(wrapper.find('[data-test="ai-topo-drag-preview"]').exists()).toBe(false)
    window.dispatchEvent(new MouseEvent('mouseup', { clientX: 560, clientY: 170 }))
    await flushPromises()
    expect(assignAiJobNodeMock).not.toHaveBeenCalled()
  })

  it('单节点场景点击 QUEUED 连线显示无其他节点空态，RUNNING 转移弹窗实时校验候选节点离线变化', async () => {
    const wrapper = await mountTopology(
      {
        config: makeGlobalConfig({
          maxConcurrency: 2,
          executorNodes: [
            makeExecutorNode({ id: 'n1', name: 'exec-01', online: true, status: 'ONLINE', activeJobs: 1 }),
          ],
        }),
        jobs: [
          makeJob({
            id: 'j2',
            itemKey: 'STEADTRACK-60',
            status: 'QUEUED',
            stage: 'CODING',
            targetNode: 'exec-01',
          }),
        ],
      },
      true,
    )
    mountedWrappers.push(wrapper)

    await wrapper.get('[data-test="ai-topo-line-hit"][data-job-id="j2"]').trigger('click')
    await nextTick()
    expect(wrapper.get('[data-test="ai-topo-line-menu"]').text()).toContain('暂无其他执行器节点可供改派')

    // 切换为两节点 RUNNING 场景并打开转移弹窗，弹窗开启后候选节点离线，提交应被拦截
    const multiWrapper = await mountTopology({}, true)
    mountedWrappers.push(multiWrapper)

    await multiWrapper.get('[data-test="ai-topo-line-hit"][data-job-id="j1"]').trigger('click')
    await nextTick()
    expect(
      (multiWrapper.get('[data-test="ai-topo-transfer-target"]').element as HTMLSelectElement).value,
    ).toBe('exec-02')

    // 模拟轮询刷新后 exec-02 离线，候选列表变空
    await multiWrapper.setProps({
      config: makeGlobalConfig({
        maxConcurrency: 3,
        executorNodes: [
          makeExecutorNode({ id: 'n1', name: 'exec-01', online: true, status: 'ONLINE', activeJobs: 1 }),
          makeExecutorNode({ id: 'n2', name: 'exec-02', online: false, status: 'OFFLINE', activeJobs: 0 }),
        ],
      }),
    })
    await nextTick()

    expect(
      multiWrapper.get('[data-test="ai-topo-transfer-confirm"]').attributes('disabled'),
    ).toBeDefined()
    expect(multiWrapper.get('[data-test="ai-topo-transfer-dialog"]').text()).toContain(
      '没有其他在线且未禁用的执行器节点',
    )
    expect(transferAiJobNodeMock).not.toHaveBeenCalled()
  })

  it('首屏 loading 切正常态后能动态绑定 ResizeObserver 并自动重算连线', async () => {
    const observedTargets: Element[] = []
    const callbacks = new Map<Element, ResizeObserverCallback>()
    const originalResizeObserver = globalThis.ResizeObserver
    class MockResizeObserver {
      private cb: ResizeObserverCallback
      constructor(cb: ResizeObserverCallback) {
        this.cb = cb
      }
      observe = (target: Element) => {
        observedTargets.push(target)
        callbacks.set(target, this.cb)
      }
      unobserve = vi.fn()
      disconnect = vi.fn()
    }
    vi.stubGlobal('ResizeObserver', MockResizeObserver)
    try {
      const wrapper = await mountTopology({ loading: true }, false)
      mountedWrappers.push(wrapper)
      expect(observedTargets).toHaveLength(0)

      await wrapper.setProps({ loading: false })
      await nextTick()
      const topoBodyEl = wrapper.get('.topo-body').element
      expect(observedTargets).toContain(topoBodyEl)

      mockTopologyGeometry(wrapper)
      callbacks.get(topoBodyEl)?.([], {} as ResizeObserver)
      await nextTick()

      expect(wrapper.findAll('[data-test="ai-topo-line-hit"]')).toHaveLength(1)
    } finally {
      vi.stubGlobal('ResizeObserver', originalResizeObserver)
    }
  })

  it('键盘打开锚点/连线菜单后自动聚焦菜单项，支持方向键导航与 Esc 恢复连线焦点，拖拽后不误触卡片详情', async () => {
    const wrapper = await mountTopology(
      {
        jobs: [
          makeJob({
            id: 'j1',
            itemKey: 'STEADTRACK-59',
            status: 'RUNNING',
            stage: 'CODING',
            leaseOwner: 'exec-01',
          }),
          makeJob({
            id: 'j2',
            itemKey: 'STEADTRACK-60',
            status: 'QUEUED',
            stage: 'CODING',
            targetNode: 'exec-01',
          }),
        ],
      },
      true,
    )
    mountedWrappers.push(wrapper)

    // 1. 打开锚点菜单自动聚焦首个可用节点选项，ArrowDown 切换至下一可用选项
    const anchor = wrapper.get('[data-test="ai-topo-task-anchor"][data-job-id="j2"]')
    await anchor.trigger('click')
    await nextTick()
    const firstOpt = wrapper.get('[data-test="ai-topo-anchor-option"][data-node-name="exec-01"]')
    const secondOpt = wrapper.get('[data-test="ai-topo-anchor-option"][data-node-name="exec-02"]')
    expect(document.activeElement).toBe(firstOpt.element)

    await wrapper.get('[data-test="ai-topo-anchor-menu"]').trigger('keydown', { key: 'ArrowDown' })
    expect(document.activeElement).toBe(secondOpt.element)

    document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape' }))
    await nextTick()
    expect(document.activeElement).toBe(anchor.element)

    // 2. 键盘打开 QUEUED 连线菜单后自动聚焦「取消指派」操作，ArrowDown 可切到改派节点，Esc 关闭并恢复焦点到连线命中区
    const queuedLine = wrapper.get('[data-test="ai-topo-line-hit"][data-job-id="j2"]')
    await queuedLine.trigger('keydown.enter')
    await nextTick()
    const lineUnassign = wrapper.get('[data-test="ai-topo-line-unassign"]')
    const lineReassign = wrapper.get('[data-test="ai-topo-line-reassign"][data-node-name="exec-02"]')
    expect(document.activeElement).toBe(lineUnassign.element)
    await wrapper.get('[data-test="ai-topo-line-menu"]').trigger('keydown', { key: 'ArrowDown' })
    expect(document.activeElement).toBe(lineReassign.element)

    document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape' }))
    await nextTick()
    expect(wrapper.find('[data-test="ai-topo-line-menu"]').exists()).toBe(false)
    expect(document.activeElement).toBe(queuedLine.element)

    // 3. 拖拽中途退回任务卡片松手后，浏览器派发到卡片上的 click 不应误触 select-job
    const queuedTaskCard = wrapper.get('[data-test="ai-topo-task-node"][data-job-id="j2"]')
    await anchor.trigger('mousedown', { button: 0, clientX: 300, clientY: 160 })
    window.dispatchEvent(new MouseEvent('mousemove', { clientX: 360, clientY: 160 }))
    await nextTick()
    window.dispatchEvent(new MouseEvent('mouseup', { clientX: 120, clientY: 160 }))
    await queuedTaskCard.trigger('click')
    await nextTick()
    expect(wrapper.emitted('select-job')).toBeUndefined()
  })
})
