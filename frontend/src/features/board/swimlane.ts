// SPDX-License-Identifier: MIT
/**
 * 看板泳道排序与折叠（P3）。
 *
 * 服务端按泳道返回数据，但顺序不保证适合浏览；这里统一做客户端排序与
 * 默认折叠，纯函数便于单测。折叠状态按「项目 + 泳道模式」维护，组件负责持久化。
 */
import type { BoardLane } from '@/api/workitems'

/** 默认展开的泳道数：前 3 条展开，其余折叠。 */
export const DEFAULT_EXPANDED_LANES = 3

/** 泳道折叠只需要 key / name / total 三个字段，便于测试构造最小对象。 */
export type SwimlaneLike = Pick<BoardLane, 'key' | 'name' | 'total'>

export interface LaneCollapseState {
  /** 已折叠泳道的稳定 key（见 `laneCollapseKey`）。 */
  collapsed: Set<string>
  /** 已出现过的泳道 key；用于区分「用户展开过」与「新出现的泳道」。 */
  known: Set<string>
}

/** `BoardLane.key` 在 `swimlane=none` 时为 null，统一映射成稳定字符串。 */
export function laneCollapseKey(key: string | null): string {
  return key ?? 'none'
}

/** 未指派负责人 / 未归属模块在 URL 与后端都用保留字面量 `none`。 */
export function isUnassignedLane(key: string | null): boolean {
  return key === null || key === 'none'
}

/**
 * 泳道排序：`total` 倒序（工作项多的在前），未指派泳道固定末尾。
 *
 * 未指派放末尾的理由：它是兜底聚合桶而非真实的负责人 / 模块，固定末尾可让
 * 有主泳道优先占据默认展开的前 3 席，避免默认视图被「未指派」占位。
 * 数量相同时按名称升序，保证刷新与拖拽后顺序稳定。
 */
export function sortSwimlanes<T extends SwimlaneLike>(lanes: readonly T[]): T[] {
  return [...lanes].sort((left, right) => {
    const leftUnassigned = isUnassignedLane(left.key)
    const rightUnassigned = isUnassignedLane(right.key)
    if (leftUnassigned !== rightUnassigned) {
      return leftUnassigned ? 1 : -1
    }
    if (left.total !== right.total) {
      return right.total - left.total
    }
    return left.name.localeCompare(right.name, 'zh-CN')
  })
}

/** 按已排序泳道计算默认折叠集合：第 `DEFAULT_EXPANDED_LANES + 1` 条起折叠。 */
export function defaultCollapsedLaneKeys<T extends SwimlaneLike>(
  sortedLanes: readonly T[],
  maxExpanded: number = DEFAULT_EXPANDED_LANES,
): Set<string> {
  const collapsed = new Set<string>()
  sortedLanes.forEach((lane, index) => {
    if (index >= maxExpanded) {
      collapsed.add(laneCollapseKey(lane.key))
    }
  })
  return collapsed
}

/**
 * 合并折叠状态：
 * - 已出现过的泳道保留用户当前的展开 / 折叠选择（即使排序后位置变化）；
 * - 新出现的泳道按当前位置套用默认规则（前 3 条展开，其余折叠）；
 * - 已消失的泳道从 collapsed / known 中移除。
 */
export function reconcileCollapsedLaneKeys<T extends SwimlaneLike>(
  previous: LaneCollapseState | null,
  sortedLanes: readonly T[],
  maxExpanded: number = DEFAULT_EXPANDED_LANES,
): LaneCollapseState {
  const collapsed = new Set<string>()
  const known = new Set<string>()
  sortedLanes.forEach((lane, index) => {
    const key = laneCollapseKey(lane.key)
    known.add(key)
    if (previous?.known.has(key)) {
      if (previous.collapsed.has(key)) {
        collapsed.add(key)
      }
    } else if (index >= maxExpanded) {
      collapsed.add(key)
    }
  })
  return { collapsed, known }
}

export function isLaneCollapsed(state: LaneCollapseState, laneKey: string | null): boolean {
  return state.collapsed.has(laneCollapseKey(laneKey))
}

/** 切换单条泳道；返回新对象，避免直接改动画布依赖之外的 Set。 */
export function toggleLaneCollapse(
  state: LaneCollapseState,
  laneKey: string | null,
): LaneCollapseState {
  const key = laneCollapseKey(laneKey)
  const collapsed = new Set(state.collapsed)
  if (collapsed.has(key)) {
    collapsed.delete(key)
  } else {
    collapsed.add(key)
  }
  return { collapsed, known: new Set(state.known) }
}

export function expandAllLanes(state: LaneCollapseState): LaneCollapseState {
  return { collapsed: new Set(), known: new Set(state.known) }
}

export function collapseAllLanes<T extends SwimlaneLike>(
  state: LaneCollapseState,
  sortedLanes: readonly T[],
): LaneCollapseState {
  const collapsed = new Set(state.collapsed)
  const known = new Set(state.known)
  for (const lane of sortedLanes) {
    const key = laneCollapseKey(lane.key)
    collapsed.add(key)
    known.add(key)
  }
  return { collapsed, known }
}

export function allLanesCollapsed<T extends SwimlaneLike>(
  state: LaneCollapseState,
  sortedLanes: readonly T[],
): boolean {
  return (
    sortedLanes.length > 0 &&
    sortedLanes.every((lane) => state.collapsed.has(laneCollapseKey(lane.key)))
  )
}

// ---------------------------------------------------------------------------
// 折叠状态持久化（boardSettings.laneCollapse）
// ---------------------------------------------------------------------------

/** `boardSettings` 中承载泳道折叠的字段名。 */
export const LANE_COLLAPSE_SETTINGS_KEY = 'laneCollapse'

/**
 * 服务端存储结构：`{ "<projectKey>:<swimlane>": ["已折叠的泳道 key", ...] }`。
 * 只存已折叠项，空数组表示「该 scope 全部展开」，与「从未保存」区分。
 */
export type LaneCollapseMap = Record<string, string[]>

function toStringArray(value: unknown): string[] | null {
  if (!Array.isArray(value)) {
    return null
  }
  return value.filter((entry): entry is string => typeof entry === 'string')
}

/** 从 `boardSettings` 读取 `laneCollapse`，忽略非法 scope / 非字符串数组值。 */
export function readLaneCollapseMap(settings: Record<string, unknown>): LaneCollapseMap {
  const raw = settings[LANE_COLLAPSE_SETTINGS_KEY]
  if (typeof raw !== 'object' || raw === null || Array.isArray(raw)) {
    return {}
  }
  const map: LaneCollapseMap = {}
  for (const [scope, value] of Object.entries(raw)) {
    const keys = toStringArray(value)
    if (keys) {
      map[scope] = keys
    }
  }
  return map
}

/**
 * 读取单个 scope 的已折叠 key。
 *
 * 返回 `null` 表示没有可用值；返回 `[]` 表示用户显式保存过「全部展开」。
 */
export function readLaneCollapseEntry(
  settings: Record<string, unknown>,
  scope: string,
): string[] | null {
  return readLaneCollapseMap(settings)[scope] ?? null
}

/** 序列化：稳定排序，便于比较与断言。 */
export function serializeCollapsedLaneKeys(state: LaneCollapseState): string[] {
  return [...state.collapsed].sort()
}

/**
 * 反序列化：持久化只记录已折叠项，因此把当前泳道全部标记为 known，
 * 避免把用户显式展开过的泳道重新套用「前 3 条展开」默认规则。
 */
export function deserializeLaneCollapse(
  collapsed: readonly string[],
  lanes: readonly SwimlaneLike[],
): LaneCollapseState {
  return {
    collapsed: new Set(collapsed),
    known: new Set(lanes.map((lane) => laneCollapseKey(lane.key))),
  }
}

/** 旧 localStorage 结构：`{ collapsed: string[], known: string[] }`。 */
export function parseLegacyLaneCollapse(raw: string | null): LaneCollapseState | null {
  if (!raw) {
    return null
  }
  try {
    const parsed: unknown = JSON.parse(raw)
    if (typeof parsed !== 'object' || parsed === null) {
      return null
    }
    const record = parsed as { collapsed?: unknown; known?: unknown }
    const known = toStringArray(record.known)
    if (!known || known.length === 0) {
      return null
    }
    const collapsed = toStringArray(record.collapsed) ?? []
    return { collapsed: new Set(collapsed), known: new Set(known) }
  } catch {
    return null
  }
}

export interface LaneCollapseResolutionInput {
  /** `boardSettings` 原始 JSON（服务端已加载时即服务端值）。 */
  settings: Record<string, unknown>
  /** 当前「项目 + 泳道模式」scope。 */
  scope: string
  /** 当前已排序泳道。 */
  lanes: readonly SwimlaneLike[]
  /** 旧 localStorage 原始 JSON；没有则为 null。 */
  legacyRaw: string | null
  /** preferences 是否已完成加载；未完成时只读兜底，不做迁移写回。 */
  preferencesLoaded: boolean
  maxExpanded?: number
}

export interface LaneCollapseResolution {
  state: LaneCollapseState
  /** 需要写入 `boardSettings.laneCollapse[scope]` 的折叠 key；null 表示无需写回。 */
  migratedCollapsed: string[] | null
  /** 是否应删除旧 localStorage（迁移完成，或旧值已过期 / 无效）。 */
  clearLegacy: boolean
}

/**
 * 折叠状态来源优先级：服务端 / 本地偏好 → 旧 localStorage → 默认前 3 条。
 *
 * 旧 localStorage 只在 preferences 完成加载后迁移并清理：
 * - 服务端已有该 scope 时以服务端为准，旧值直接清理，避免双源覆盖；
 * - 迁移结果通过 `migratedCollapsed` 交给调用方写回 store（防抖 PUT）；
 * - preferences 尚未加载时仅用于展示，不删除、不写回。
 */
export function resolveLaneCollapseState(
  input: LaneCollapseResolutionInput,
): LaneCollapseResolution {
  const maxExpanded = input.maxExpanded ?? DEFAULT_EXPANDED_LANES
  const stored = readLaneCollapseEntry(input.settings, input.scope)
  if (stored) {
    return {
      state: deserializeLaneCollapse(stored, input.lanes),
      migratedCollapsed: null,
      clearLegacy: input.legacyRaw !== null,
    }
  }

  const legacy = parseLegacyLaneCollapse(input.legacyRaw)
  if (!input.preferencesLoaded) {
    return {
      state: reconcileCollapsedLaneKeys(legacy, input.lanes, maxExpanded),
      migratedCollapsed: null,
      clearLegacy: false,
    }
  }

  if (legacy) {
    const state = reconcileCollapsedLaneKeys(legacy, input.lanes, maxExpanded)
    return {
      state,
      migratedCollapsed: serializeCollapsedLaneKeys(state),
      clearLegacy: true,
    }
  }

  return {
    state: reconcileCollapsedLaneKeys(null, input.lanes, maxExpanded),
    migratedCollapsed: null,
    clearLegacy: input.legacyRaw !== null,
  }
}

// ---------------------------------------------------------------------------
// 负责人快捷筛选
// ---------------------------------------------------------------------------

/**
 * 快捷筛选当前态：
 * - `all`：URL 无 assignee 参数；
 * - `mine` / `unassigned`：与快捷项完全一致；
 * - `custom`：URL 上是其他人 / 多值组合，不误报成「全部」。
 */
export type QuickAssigneeFilter = 'all' | 'mine' | 'unassigned' | 'custom'

export function resolveQuickAssigneeFilter(
  assignees: readonly string[] | undefined,
  currentUserId: string | null,
): QuickAssigneeFilter {
  if (!assignees || assignees.length === 0) {
    return 'all'
  }
  if (assignees.length !== 1) {
    return 'custom'
  }
  const [value] = assignees
  if (value === 'none') {
    return 'unassigned'
  }
  if (currentUserId && value === currentUserId) {
    return 'mine'
  }
  return 'custom'
}
