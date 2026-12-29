// SPDX-License-Identifier: MIT
import { describe, expect, it } from 'vitest'
import { makeExecutorNode, makeJob } from './aiTestFixtures'
import {
  bezierMidpoint,
  buildCubicBezierPath,
  executorNodeRejectReason,
  executorNodeStatusLabel,
  hitTestExecutorNodeId,
  isExecutorNodeAssignable,
  resolveEffectiveTargetNode,
  resolveLinkedExecutorNode,
} from './aiTopologyInteraction'

describe('aiTopologyInteraction', () => {
  const onlineNode = makeExecutorNode({ id: 'n1', name: 'exec-01', online: true, status: 'ONLINE' })
  const offlineNode = makeExecutorNode({ id: 'n2', name: 'exec-02', online: false, status: 'OFFLINE' })
  const disabledNode = makeExecutorNode({
    id: 'n3',
    name: 'exec-03',
    online: false,
    status: 'DISABLED',
  })

  it('精确解析任务连线目标：运行中按 leaseOwner，排队按 targetNode，未指派不兜底连线', () => {
    const running = makeJob({ id: 'j1', status: 'RUNNING', leaseOwner: 'exec-01', targetNode: null })
    const queuedAssigned = makeJob({ id: 'j2', status: 'QUEUED', targetNode: 'exec-01' })
    const queuedPayload = makeJob({
      id: 'j3',
      status: 'QUEUED',
      targetNode: '   ',
      payload: { targetNode: ' exec-02 ' },
    })
    const queuedUnassigned = makeJob({ id: 'j4', status: 'QUEUED', targetNode: null })
    const prechecking = makeJob({
      id: 'j5',
      status: 'PRECHECKING',
      leaseOwner: null,
      targetNode: 'exec-01',
    })

    const nodes = [onlineNode, offlineNode, disabledNode]
    expect(resolveLinkedExecutorNode(running, nodes)?.id).toBe('n1')
    expect(resolveLinkedExecutorNode(queuedAssigned, nodes)?.id).toBe('n1')
    expect(resolveLinkedExecutorNode(queuedPayload, nodes)?.id).toBe('n2')
    expect(resolveLinkedExecutorNode(queuedUnassigned, nodes)).toBeNull()
    expect(resolveLinkedExecutorNode(prechecking, nodes)?.id).toBe('n1')
  })

  it('支持乐观覆盖层：临时指派与临时取消指派立即生效', () => {
    const job = makeJob({ id: 'j2', status: 'QUEUED', targetNode: 'exec-01' })
    expect(resolveEffectiveTargetNode(job, {})).toBe('exec-01')
    expect(resolveEffectiveTargetNode(job, { j2: 'exec-02' })).toBe('exec-02')
    expect(resolveEffectiveTargetNode(job, { j2: null })).toBeNull()
    expect(resolveLinkedExecutorNode(job, [onlineNode, offlineNode], { j2: null })).toBeNull()
  })

  it('准确区分在线、离线、禁用节点的可指派性与中文提示原因', () => {
    expect(isExecutorNodeAssignable(onlineNode)).toBe(true)
    expect(isExecutorNodeAssignable(offlineNode)).toBe(false)
    expect(isExecutorNodeAssignable(disabledNode)).toBe(false)

    expect(executorNodeRejectReason(onlineNode)).toBeNull()
    expect(executorNodeRejectReason(offlineNode)).toContain('离线')
    expect(executorNodeRejectReason(disabledNode)).toContain('已禁用')

    expect(executorNodeStatusLabel(onlineNode)).toBe('在线')
    expect(executorNodeStatusLabel(offlineNode)).toBe('离线')
    expect(executorNodeStatusLabel(disabledNode)).toBe('已禁用')
  })

  it('构建贝塞尔路径、中点与执行器节点命中测试', () => {
    const path = buildCubicBezierPath(100, 50, 300, 150)
    expect(path).toBe('M100.0 50.0 C200.0 50.0,200.0 150.0,300.0 150.0')
    expect(bezierMidpoint(100, 50, 300, 150)).toEqual({ x: 200, y: 100 })

    const rects = new Map([
      ['n1', { left: 400, top: 20, right: 600, bottom: 100, width: 200, height: 80 }],
      ['n2', { left: 400, top: 120, right: 600, bottom: 200, width: 200, height: 80 }],
    ])
    expect(hitTestExecutorNodeId(450, 60, rects)).toBe('n1')
    expect(hitTestExecutorNodeId(450, 150, rects)).toBe('n2')
    expect(hitTestExecutorNodeId(250, 60, rects)).toBeNull()
  })
})
