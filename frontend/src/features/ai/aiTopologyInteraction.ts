// SPDX-License-Identifier: MIT
import type { AiExecutorNode, AiJob } from '@/api/ai'

/** 简化版矩形几何结构，兼容 DOMRect 与单元测试夹具。 */
export interface TopologyBoxRect {
  left: number
  top: number
  right: number
  bottom: number
  width: number
  height: number
}

export interface TopologyPoint {
  x: number
  y: number
}

/** 标准化节点标识：去除首尾空白，空串视为 null。 */
export function normalizeNodeIdentifier(value: unknown): string | null {
  if (typeof value !== 'string') {
    return null
  }
  const trimmed = value.trim()
  return trimmed.length > 0 ? trimmed : null
}

/** 读取任务持久化的目标节点（优先 targetNode 一等字段，兼容 payload.targetNode）。 */
export function resolvePersistedTargetNode(
  job: Pick<AiJob, 'targetNode' | 'payload'>,
): string | null {
  return normalizeNodeIdentifier(job.targetNode) ?? normalizeNodeIdentifier(job.payload?.targetNode)
}

/** 结合本地乐观覆盖表解析任务当前应展示的目标节点名称（null 表示未指派）。 */
export function resolveEffectiveTargetNode(
  job: Pick<AiJob, 'id' | 'targetNode' | 'payload'>,
  optimisticOverrides: Readonly<Record<string, string | null>>,
): string | null {
  if (Object.prototype.hasOwnProperty.call(optimisticOverrides, job.id)) {
    return normalizeNodeIdentifier(optimisticOverrides[job.id])
  }
  return resolvePersistedTargetNode(job)
}

/** 根据节点名称或 ID 查找执行器节点。 */
export function findExecutorNodeByToken(
  nodes: readonly AiExecutorNode[],
  token: string | null | undefined,
): AiExecutorNode | null {
  const normalized = normalizeNodeIdentifier(token)
  if (!normalized) {
    return null
  }
  return nodes.find((node) => node.name === normalized || node.id === normalized) ?? null
}

/**
 * 解析任务当前连线指向的执行器节点：
 * - 持租执行中任务（存在 leaseOwner）：严格匹配 leaseOwner 对应节点；
 * - 排队任务（未持租）：匹配生效的 targetNode（含本地乐观覆盖）；未指派时返回 null，不兜底连线。
 */
export function resolveLinkedExecutorNode(
  job: Pick<AiJob, 'id' | 'status' | 'leaseOwner' | 'targetNode' | 'payload'>,
  nodes: readonly AiExecutorNode[],
  optimisticOverrides: Readonly<Record<string, string | null>> = {},
): AiExecutorNode | null {
  const leaseOwner = normalizeNodeIdentifier(job.leaseOwner)
  if (leaseOwner && (job.status === 'RUNNING' || job.status === 'PRECHECKING')) {
    return findExecutorNodeByToken(nodes, leaseOwner)
  }
  const target = resolveEffectiveTargetNode(job, optimisticOverrides)
  return findExecutorNodeByToken(nodes, target)
}

/** 判断执行器节点是否已禁用。 */
export function isExecutorNodeDisabled(node: Pick<AiExecutorNode, 'status'>): boolean {
  return (node.status ?? '').trim().toUpperCase() === 'DISABLED'
}

/** 判断执行器节点是否允许作为手动指派 / 拖拽 / 转移的目标（必须在线且未禁用）。 */
export function isExecutorNodeAssignable(node: Pick<AiExecutorNode, 'online' | 'status'>): boolean {
  return Boolean(node.online) && !isExecutorNodeDisabled(node)
}

/** 获取不可指派节点的明确中文提示原因；可用时返回 null。 */
export function executorNodeRejectReason(
  node: Pick<AiExecutorNode, 'id' | 'name' | 'online' | 'status'>,
): string | null {
  const label = node.name || node.id
  if (isExecutorNodeDisabled(node)) {
    return `执行器节点 ${label} 已禁用，无法指派任务`
  }
  if (!node.online) {
    return `执行器节点 ${label} 当前离线，无法指派任务`
  }
  return null
}

/** 获取执行器节点状态短标签。 */
export function executorNodeStatusLabel(node: Pick<AiExecutorNode, 'online' | 'status'>): string {
  if (isExecutorNodeDisabled(node)) {
    return '已禁用'
  }
  return node.online ? '在线' : '离线'
}

/** 构造平滑水平切入三次贝塞尔曲线路径。 */
export function buildCubicBezierPath(x1: number, y1: number, x2: number, y2: number): string {
  const dx = x2 - x1
  const c = Math.max(Math.abs(dx) * 0.5, 36) * (dx >= 0 ? 1 : -1)
  return `M${x1.toFixed(1)} ${y1.toFixed(1)} C${(x1 + c).toFixed(1)} ${y1.toFixed(1)},${(x2 - c).toFixed(1)} ${y2.toFixed(1)},${x2.toFixed(1)} ${y2.toFixed(1)}`
}

/** 计算三次贝塞尔曲线中点坐标（t = 0.5），用于浮层定位。 */
export function bezierMidpoint(x1: number, y1: number, x2: number, y2: number): TopologyPoint {
  return {
    x: (x1 + x2) / 2,
    y: (y1 + y2) / 2,
  }
}

/** 根据客户端视口坐标命中测试右侧执行器节点卡片。 */
export function hitTestExecutorNodeId(
  clientX: number,
  clientY: number,
  execRects: ReadonlyMap<string, TopologyBoxRect>,
): string | null {
  for (const [execId, rect] of execRects.entries()) {
    if (
      clientX >= rect.left &&
      clientX <= rect.right &&
      clientY >= rect.top &&
      clientY <= rect.bottom
    ) {
      return execId
    }
  }
  return null
}
