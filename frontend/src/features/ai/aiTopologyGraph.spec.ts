// SPDX-License-Identifier: MIT
import { describe, expect, it } from 'vitest'
import {
  buildTopologyGraph,
  resolveTargetExecutorKey,
  type TopologyRect,
} from './aiTopologyGraph'
import { makeExecutorNode, makeJob } from './aiTestFixtures'

function rect(left: number, top: number, width: number, height: number): TopologyRect {
  return { left, top, right: left + width, width, height }
}

describe('aiTopologyGraph', () => {
  const orderedNodes = [
    makeExecutorNode({ id: 'node-worker-02', name: 'worker-02', online: true }),
    makeExecutorNode({ id: 'node-win-runner-01', name: 'win-runner-01', online: true }),
    makeExecutorNode({ id: 'node-win-gemini', name: 'win-gemini', online: true }),
  ]

  it('QUEUED 且指定 targetNode 时准确匹配目标节点，不再兜底连向首个节点 worker-02', () => {
    const queuedWinGemini = makeJob({
      id: '62',
      itemKey: 'STEADTRACK-71',
      status: 'QUEUED',
      leaseOwner: null,
      targetNode: 'win-gemini',
    })

    expect(resolveTargetExecutorKey(queuedWinGemini, orderedNodes)).toBe('node-win-gemini')
  })

  it('QUEUED 且未指定 targetNode 时返回 null，不兜底指向任意在线节点', () => {
    const unassignedJob = makeJob({
      id: '63',
      itemKey: 'STEADTRACK-81',
      status: 'QUEUED',
      leaseOwner: null,
      targetNode: null,
    })

    expect(resolveTargetExecutorKey(unassignedJob, orderedNodes)).toBeNull()
  })

  it('兼容按节点 ID 匹配 targetNode 与 payload.targetNode，且 RUNNING 优先匹配 leaseOwner', () => {
    const byId = makeJob({
      id: 'j-id',
      status: 'QUEUED',
      leaseOwner: null,
      targetNode: 'node-win-gemini',
    })
    expect(resolveTargetExecutorKey(byId, orderedNodes)).toBe('node-win-gemini')

    const byPayload = makeJob({
      id: 'j-payload',
      status: 'QUEUED',
      leaseOwner: null,
      targetNode: null,
      payload: { targetNode: 'win-runner-01' },
    })
    expect(resolveTargetExecutorKey(byPayload, orderedNodes)).toBe('node-win-runner-01')

    const runningOverride = makeJob({
      id: 'j-run',
      status: 'RUNNING',
      leaseOwner: 'win-runner-01',
      targetNode: 'win-gemini',
    })
    expect(resolveTargetExecutorKey(runningOverride, orderedNodes)).toBe('node-win-runner-01')

    const unknownTarget = makeJob({
      id: 'j-unknown',
      status: 'QUEUED',
      leaseOwner: null,
      targetNode: 'ghost-node',
    })
    expect(resolveTargetExecutorKey(unknownTarget, orderedNodes)).toBeNull()

    // 持租节点非空但不在节点列表中时，严格返回 null，绝不误回退连向 targetNode
    const missingLeaseOwner = makeJob({
      id: 'j-missing-lease',
      status: 'RUNNING',
      leaseOwner: 'removed-node',
      targetNode: 'win-gemini',
    })
    expect(resolveTargetExecutorKey(missingLeaseOwner, orderedNodes)).toBeNull()

    // 前后空格自动清理，纯空白视为未指派
    const trimmedTarget = makeJob({
      id: 'j-trimmed',
      status: 'QUEUED',
      leaseOwner: '   ',
      targetNode: '  win-gemini  ',
    })
    expect(resolveTargetExecutorKey(trimmedTarget, orderedNodes)).toBe('node-win-gemini')

    const blankTarget = makeJob({
      id: 'j-blank',
      status: 'QUEUED',
      leaseOwner: '   ',
      targetNode: '   ',
    })
    expect(resolveTargetExecutorKey(blankTarget, orderedNodes)).toBeNull()
  })

  it('指向离线节点的 QUEUED 任务准确匹配该离线节点，不误连首个在线节点 worker-02', () => {
    const mixedStatusNodes = [
      makeExecutorNode({ id: 'node-worker-02', name: 'worker-02', online: true }),
      makeExecutorNode({ id: 'node-win-gemini', name: 'win-gemini', online: false }),
    ]
    const queuedOfflineTarget = makeJob({
      id: 'j-offline',
      status: 'QUEUED',
      leaseOwner: null,
      targetNode: 'win-gemini',
    })

    expect(resolveTargetExecutorKey(queuedOfflineTarget, mixedStatusNodes)).toBe('node-win-gemini')
  })

  it('单任务指向执行器时生成直连平滑曲线，不生成汇流主干', () => {
    const job = makeJob({
      id: 'j1',
      status: 'QUEUED',
      leaseOwner: null,
      targetNode: 'win-gemini',
    })

    const graph = buildTopologyGraph({
      containerRect: rect(0, 0, 900, 400),
      jobs: [job],
      nodes: orderedNodes,
      taskRects: new Map([['j1', rect(20, 60, 320, 80)]]),
      execRects: new Map([
        ['node-worker-02', rect(560, 40, 300, 90)],
        ['node-win-gemini', rect(560, 220, 300, 90)],
      ]),
    })

    expect(graph.trunks).toHaveLength(0)
    expect(graph.branches).toHaveLength(1)
    expect(graph.branches[0]).toMatchObject({
      jobId: 'j1',
      execKey: 'node-win-gemini',
      mode: 'waiting',
      merged: false,
    })
    // 起点 (344.0, 100.0)，终点精准指向 win-gemini 左侧中心锚点 (556.0, 265.0)
    expect(graph.branches[0]!.path.startsWith('M344.0 100.0 ')).toBe(true)
    expect(graph.branches[0]!.path.endsWith(',556.0 265.0')).toBe(true)
    expect(graph.branches[0]!.motionPath).toBe(graph.branches[0]!.path)
  })

  it('3 个任务指向同一执行器时在中间汇流合并为一条主干线，并支持运行中与排队混合态', () => {
    const jobs = [
      makeJob({ id: 'j1', status: 'RUNNING', leaseOwner: 'win-gemini', targetNode: 'win-gemini' }),
      makeJob({ id: 'j2', status: 'QUEUED', leaseOwner: null, targetNode: 'win-gemini' }),
      makeJob({ id: 'j3', status: 'QUEUED', leaseOwner: null, targetNode: 'win-gemini' }),
      makeJob({ id: 'j4', status: 'QUEUED', leaseOwner: null, targetNode: null }),
    ]

    const graph = buildTopologyGraph({
      containerRect: rect(0, 0, 900, 420),
      jobs,
      nodes: orderedNodes,
      taskRects: new Map([
        ['j1', rect(20, 40, 320, 72)],
        ['j2', rect(20, 140, 320, 72)],
        ['j3', rect(20, 240, 320, 72)],
        ['j4', rect(20, 340, 320, 72)],
      ]),
      execRects: new Map([
        ['node-worker-02', rect(560, 40, 300, 90)],
        ['node-win-gemini', rect(560, 180, 300, 90)],
      ]),
    })

    // 未指派任务 j4 不产生连线，其余 3 个任务均汇入 win-gemini
    expect(graph.branches).toHaveLength(3)
    expect(graph.branches.every((b) => b.execKey === 'node-win-gemini')).toBe(true)
    expect(graph.branches.every((b) => b.merged)).toBe(true)

    expect(graph.trunks).toHaveLength(1)
    const trunk = graph.trunks[0]!
    expect(trunk).toMatchObject({
      execKey: 'node-win-gemini',
      mode: 'mixed',
      hasRunning: true,
      hasWaiting: true,
      taskCount: 3,
      jobIds: ['j1', 'j2', 'j3'],
    })

    // 3 条分支终点均汇合到同一个公共汇流点 (hubX, hubY)
    const hubSuffix = `,${trunk.hubX.toFixed(1)} ${trunk.hubY.toFixed(1)}`
    for (const branch of graph.branches) {
      expect(branch.path.endsWith(hubSuffix)).toBe(true)
    }
    // 主干起点为汇流点，终点精准指向 win-gemini 左侧中心锚点 (556.0, 225.0)
    expect(trunk.path.startsWith(`M${trunk.hubX.toFixed(1)} ${trunk.hubY.toFixed(1)} `)).toBe(true)
    expect(trunk.path.endsWith(',556.0 225.0')).toBe(true)

    // 运行中任务 j1 的流动圆点路径无缝拼接分支与主干直抵目标锚点
    const runningBranch = graph.branches.find((b) => b.jobId === 'j1')!
    expect(runningBranch.mode).toBe('running')
    expect(runningBranch.motionPath.startsWith(runningBranch.path)).toBe(true)
    expect(runningBranch.motionPath.endsWith(',556.0 225.0')).toBe(true)
  })

  it('多个执行器同时存在汇流点且纵坐标接近时自动错开横坐标避免重叠', () => {
    const jobs = [
      makeJob({ id: 'a1', status: 'RUNNING', leaseOwner: 'worker-02' }),
      makeJob({ id: 'a2', status: 'QUEUED', targetNode: 'worker-02' }),
      makeJob({ id: 'b1', status: 'RUNNING', leaseOwner: 'win-runner-01' }),
      makeJob({ id: 'b2', status: 'QUEUED', targetNode: 'win-runner-01' }),
    ]

    const graph = buildTopologyGraph({
      containerRect: rect(0, 0, 900, 400),
      jobs,
      nodes: orderedNodes,
      taskRects: new Map([
        ['a1', rect(20, 60, 320, 60)],
        ['a2', rect(20, 140, 320, 60)],
        ['b1', rect(20, 80, 320, 60)],
        ['b2', rect(20, 160, 320, 60)],
      ]),
      execRects: new Map([
        ['node-worker-02', rect(560, 90, 300, 80)],
        ['node-win-runner-01', rect(560, 100, 300, 80)],
      ]),
    })

    expect(graph.trunks).toHaveLength(2)
    expect(graph.trunks[0]!.hubX).not.toBe(graph.trunks[1]!.hubX)
  })

  it('3 个纯排队任务与 3 个纯运行中任务指向同一节点时分别生成纯 waiting 与纯 running 主干', () => {
    const queuedOnly = [
      makeJob({ id: 'q1', status: 'QUEUED', leaseOwner: null, targetNode: 'win-gemini' }),
      makeJob({ id: 'q2', status: 'QUEUED', leaseOwner: null, targetNode: 'win-gemini' }),
      makeJob({ id: 'q3', status: 'QUEUED', leaseOwner: null, targetNode: 'win-gemini' }),
    ]
    const queuedGraph = buildTopologyGraph({
      containerRect: rect(0, 0, 900, 400),
      jobs: queuedOnly,
      nodes: orderedNodes,
      taskRects: new Map([
        ['q1', rect(20, 40, 320, 70)],
        ['q2', rect(20, 140, 320, 70)],
        ['q3', rect(20, 240, 320, 70)],
      ]),
      execRects: new Map([['node-win-gemini', rect(560, 140, 300, 90)]]),
    })

    expect(queuedGraph.branches).toHaveLength(3)
    expect(queuedGraph.branches.every((b) => b.mode === 'waiting' && b.merged)).toBe(true)
    expect(queuedGraph.trunks).toHaveLength(1)
    expect(queuedGraph.trunks[0]).toMatchObject({
      execKey: 'node-win-gemini',
      mode: 'waiting',
      hasRunning: false,
      hasWaiting: true,
      taskCount: 3,
    })

    const runningOnly = [
      makeJob({ id: 'r1', status: 'RUNNING', leaseOwner: 'win-runner-01', targetNode: 'win-runner-01' }),
      makeJob({ id: 'r2', status: 'RUNNING', leaseOwner: 'win-runner-01', targetNode: 'win-runner-01' }),
      makeJob({ id: 'r3', status: 'PRECHECKING', leaseOwner: null, targetNode: 'win-runner-01' }),
    ]
    const runningGraph = buildTopologyGraph({
      containerRect: rect(0, 0, 900, 400),
      jobs: runningOnly,
      nodes: orderedNodes,
      taskRects: new Map([
        ['r1', rect(20, 40, 320, 70)],
        ['r2', rect(20, 140, 320, 70)],
        ['r3', rect(20, 240, 320, 70)],
      ]),
      execRects: new Map([['node-win-runner-01', rect(560, 140, 300, 90)]]),
    })

    expect(runningGraph.branches).toHaveLength(3)
    expect(runningGraph.branches.every((b) => b.mode === 'running' && b.merged)).toBe(true)
    expect(runningGraph.branches.every((b) => b.motionPath.endsWith(',556.0 185.0'))).toBe(true)
    expect(runningGraph.trunks).toHaveLength(1)
    expect(runningGraph.trunks[0]).toMatchObject({
      execKey: 'node-win-runner-01',
      mode: 'running',
      hasRunning: true,
      hasWaiting: false,
      taskCount: 3,
    })
  })
})
