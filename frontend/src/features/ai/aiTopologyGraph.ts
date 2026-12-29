// SPDX-License-Identifier: MIT
import type { AiExecutorNode, AiJob } from '@/api/ai'

/** 简化版矩形几何描述，兼容 DOMRect 与单测夹具。 */
export interface TopologyRect {
  left: number
  top: number
  right: number
  width: number
  height: number
}

export type TopologyLinkMode = 'running' | 'waiting'
export type TopologyTrunkMode = 'running' | 'waiting' | 'mixed'

/** 拓扑单条分支连线（单任务直连执行器，或多任务汇入公共汇流点）。 */
export interface TopologyBranch {
  key: string
  jobId: string
  execKey: string
  /** SVG 路径：单任务直连为任务→执行器，多任务汇流为任务→汇流点。 */
  path: string
  /** 流动数据包完整路径：单任务与 path 相同，多任务为分支+主干无缝拼接。 */
  motionPath: string
  mode: TopologyLinkMode
  /** 是否属于汇流合并组（>= 2 个任务指向同一执行器）。 */
  merged: boolean
  durationSec: string
}

/** 多任务指向同一执行器时的公共汇流点与主干线。 */
export interface TopologyTrunk {
  key: string
  execKey: string
  /** SVG 路径：汇流点→目标执行器左侧中心锚点。 */
  path: string
  hubX: number
  hubY: number
  jobIds: string[]
  mode: TopologyTrunkMode
  hasRunning: boolean
  hasWaiting: boolean
  taskCount: number
}

export interface TopologyGraph {
  branches: TopologyBranch[]
  trunks: TopologyTrunk[]
}

export interface TopologyGraphInput {
  containerRect: TopologyRect
  jobs: readonly AiJob[]
  nodes: readonly AiExecutorNode[]
  taskRects: ReadonlyMap<string, TopologyRect>
  execRects: ReadonlyMap<string, TopologyRect>
}

interface PositionedTaskItem {
  job: AiJob
  x1: number
  y1: number
  mode: TopologyLinkMode
}

interface PendingHubGroup {
  execKey: string
  tx: number
  ty: number
  maxX1: number
  hubY: number
  items: PositionedTaskItem[]
}

const HUB_X_RATIOS: readonly number[] = [0.56, 0.48, 0.62, 0.42]

/** 标准化节点标识（去空白，空串视为无）。 */
export function normalizeNodeToken(value: unknown): string | null {
  if (typeof value !== 'string') {
    return null
  }
  const trimmed = value.trim()
  return trimmed.length > 0 ? trimmed : null
}

/** 读取任务指定的目标执行器名称（优先一等字段 targetNode，为空时兼容读取 payload.targetNode）。 */
export function resolveJobTargetNodeName(
  job: Pick<AiJob, 'targetNode' | 'payload'>,
): string | null {
  return normalizeNodeToken(job.targetNode) ?? normalizeNodeToken(job.payload?.targetNode)
}

/** 按节点名称或节点 ID 精确查找执行器节点。 */
export function findExecutorNode(
  nodes: readonly AiExecutorNode[],
  candidate: string | null | undefined,
): AiExecutorNode | null {
  const token = normalizeNodeToken(candidate)
  if (!token) {
    return null
  }
  return nodes.find((node) => node.name === token || node.id === token) ?? null
}

/**
 * 解析任务对应的目标执行器节点 ID：
 * 1. 若存在 job.leaseOwner（任务已持租执行），严格仅匹配 leaseOwner，未命中节点时返回 null（避免误连其他节点）；
 * 2. 若未持租，匹配 job.targetNode（兼容 payload.targetNode，以及节点 name 与 id）；
 * 3. 两者均为空或未命中任何节点时返回 null，不再兜底指向首个在线节点。
 */
export function resolveTargetExecutorKey(
  job: Pick<AiJob, 'leaseOwner' | 'targetNode' | 'payload'>,
  nodes: readonly AiExecutorNode[],
): string | null {
  const leaseToken = normalizeNodeToken(job.leaseOwner)
  if (leaseToken) {
    return findExecutorNode(nodes, leaseToken)?.id ?? null
  }
  return findExecutorNode(nodes, resolveJobTargetNodeName(job))?.id ?? null
}

function fmt(value: number): string {
  return value.toFixed(1)
}

function buildCubicSegment(
  x1: number,
  y1: number,
  x2: number,
  y2: number,
  c1Factor = 0.5,
  c2Factor = 0.5,
): string {
  const dx = x2 - x1
  const c1x = x1 + dx * c1Factor
  const c2x = x2 - dx * c2Factor
  return `C${fmt(c1x)} ${fmt(y1)},${fmt(c2x)} ${fmt(y2)},${fmt(x2)} ${fmt(y2)}`
}

function buildCubicPath(
  x1: number,
  y1: number,
  x2: number,
  y2: number,
  c1Factor = 0.5,
  c2Factor = 0.5,
): string {
  return `M${fmt(x1)} ${fmt(y1)} ${buildCubicSegment(x1, y1, x2, y2, c1Factor, c2Factor)}`
}

/**
 * 构建「任务 ⇄ 执行器」拓扑连线图：
 * - 单任务指向某执行器：平滑三次贝塞尔曲线直连执行器左侧中心锚点；
 * - 多任务指向同一执行器：各分支平滑汇入公共汇流点（hub），再由单一主干线连入目标执行器左侧中心锚点；
 * - 运行中任务的流动圆点沿分支+主干无缝拼接的完整路径连续运动。
 */
export function buildTopologyGraph(input: TopologyGraphInput): TopologyGraph {
  const { containerRect, jobs, nodes, taskRects, execRects } = input

  const grouped = new Map<string, AiJob[]>()
  for (const job of jobs) {
    const execKey = resolveTargetExecutorKey(job, nodes)
    if (!execKey) {
      continue
    }
    const list = grouped.get(execKey) ?? []
    list.push(job)
    grouped.set(execKey, list)
  }

  const branches: TopologyBranch[] = []
  const pendingHubs: PendingHubGroup[] = []

  for (const [execKey, list] of grouped.entries()) {
    const execRect = execRects.get(execKey)
    if (!execRect) {
      continue
    }
    const tx = execRect.left - containerRect.left - 4
    const ty = execRect.top - containerRect.top + execRect.height / 2

    const positioned: PositionedTaskItem[] = []
    for (const job of list) {
      const taskRect = taskRects.get(job.id)
      if (!taskRect) {
        continue
      }
      positioned.push({
        job,
        x1: taskRect.right - containerRect.left + 4,
        y1: taskRect.top - containerRect.top + taskRect.height / 2,
        mode: job.status === 'QUEUED' ? 'waiting' : 'running',
      })
    }

    if (positioned.length === 0) {
      continue
    }

    if (positioned.length === 1) {
      const only = positioned[0]!
      const directPath = buildCubicPath(only.x1, only.y1, tx, ty)
      branches.push({
        key: `${only.job.id}-${execKey}`,
        jobId: only.job.id,
        execKey,
        path: directPath,
        motionPath: directPath,
        mode: only.mode,
        merged: false,
        durationSec: '2.2s',
      })
      continue
    }

    const maxX1 = Math.max(...positioned.map((item) => item.x1))
    const avgY = positioned.reduce((sum, item) => sum + item.y1, 0) / positioned.length
    const hubY = avgY * 0.4 + ty * 0.6
    pendingHubs.push({
      execKey,
      tx,
      ty,
      maxX1,
      hubY,
      items: positioned,
    })
  }

  // 若多个执行器同时存在汇流点且纵坐标接近，错开横坐标避免重叠
  const placedHubYs: number[] = []
  const trunks: TopologyTrunk[] = []

  for (const group of pendingHubs) {
    let overlapCount = 0
    for (const prevY of placedHubYs) {
      if (Math.abs(prevY - group.hubY) < 18) {
        overlapCount += 1
      }
    }
    placedHubYs.push(group.hubY)

    const ratio = HUB_X_RATIOS[overlapCount % HUB_X_RATIOS.length]!
    const span = Math.max(0, group.tx - group.maxX1)
    const hubX = group.maxX1 + span * ratio
    const hubY = group.hubY

    const trunkSegment = buildCubicSegment(hubX, hubY, group.tx, group.ty, 0.5, 0.5)
    const trunkPath = `M${fmt(hubX)} ${fmt(hubY)} ${trunkSegment}`

    let hasRunning = false
    let hasWaiting = false
    const jobIds: string[] = []

    group.items.forEach((item, index) => {
      if (item.mode === 'running') {
        hasRunning = true
      } else {
        hasWaiting = true
      }
      jobIds.push(item.job.id)

      // 起点与汇流点均水平切入（G1 连续），保证多条分支自然汇拢至主干
      const branchPath = buildCubicPath(item.x1, item.y1, hubX, hubY, 0.55, 0.45)
      const motionPath = `${branchPath} ${trunkSegment}`
      branches.push({
        key: `${item.job.id}-${group.execKey}`,
        jobId: item.job.id,
        execKey: group.execKey,
        path: branchPath,
        motionPath,
        mode: item.mode,
        merged: true,
        durationSec: `${(2.2 + index * 0.45).toFixed(1)}s`,
      })
    })

    const trunkMode: TopologyTrunkMode =
      hasRunning && hasWaiting ? 'mixed' : hasRunning ? 'running' : 'waiting'

    trunks.push({
      key: `trunk-${group.execKey}`,
      execKey: group.execKey,
      path: trunkPath,
      hubX,
      hubY,
      jobIds,
      mode: trunkMode,
      hasRunning,
      hasWaiting,
      taskCount: group.items.length,
    })
  }

  return { branches, trunks }
}
