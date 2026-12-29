// SPDX-License-Identifier: MIT
/**
 * 项目切换面板的纯逻辑（可单测）。
 *
 * 设计背景：项目规模可达上千个，任何「一次性加载全部项目再本地过滤」的做法
 * 都会失效。面板分三段：
 *   1. 最近访问（本地记录，最多 5 个）
 *   2. 当前项目（保证总能看见自己在哪）
 *   3. 搜索结果（服务端 keyword 查询，防抖）
 */

/** 面板需要的最小项目字段。 */
export interface SwitchableProject {
  key: string
  name: string
  status?: string | null
}

/** 最近访问记录：只存 key / name，避免缓存过期数据。 */
export interface RecentProject {
  key: string
  name: string
  at: number
}

export const RECENT_LIMIT = 5
export const RECENT_STORAGE_PREFIX = 'steadtrack.recent-projects.'

/**
 * 记录一次访问，返回新的最近列表（新的在前，去重，截断）。
 */
export function pushRecent(
  recents: readonly RecentProject[],
  project: { key: string; name: string },
  at: number = Date.now(),
): RecentProject[] {
  const rest = recents.filter((item) => item.key !== project.key)
  return [{ key: project.key, name: project.name, at }, ...rest].slice(0, RECENT_LIMIT)
}

/**
 * 读取最近访问；损坏数据或不可用存储一律返回空数组，不影响主流程。
 */
export function readRecent(storage: Storage | undefined, userId: string): RecentProject[] {
  if (!storage || !userId) {
    return []
  }
  try {
    const raw = storage.getItem(RECENT_STORAGE_PREFIX + userId)
    if (!raw) {
      return []
    }
    const parsed: unknown = JSON.parse(raw)
    if (!Array.isArray(parsed)) {
      return []
    }
    return parsed
      .filter(
        (item): item is RecentProject =>
          typeof item === 'object' &&
          item !== null &&
          typeof (item as RecentProject).key === 'string' &&
          typeof (item as RecentProject).name === 'string',
      )
      .slice(0, RECENT_LIMIT)
  } catch {
    return []
  }
}

/** 写入最近访问；失败静默（隐私模式 / 配额）。 */
export function writeRecent(
  storage: Storage | undefined,
  userId: string,
  recents: readonly RecentProject[],
): void {
  if (!storage || !userId) {
    return
  }
  try {
    storage.setItem(RECENT_STORAGE_PREFIX + userId, JSON.stringify(recents))
  } catch {
    // 忽略
  }
}

/** 面板中的一个可选行。 */
export interface SwitchRow {
  key: string
  name: string
  /** 分组标题（最近 / 当前 / 搜索结果）。 */
  group: 'recent' | 'current' | 'search'
  archived: boolean
  current: boolean
}

/**
 * 组装面板行。
 *
 * <p>去重规则：同一 key 只出现一次，优先级 当前 > 最近 > 搜索。</p>
 */
export function buildRows(
  options: {
    recents: readonly RecentProject[]
    current?: SwitchableProject | null
    results: readonly SwitchableProject[]
    /** 是否已输入关键字；未输入时不展示搜索结果段。 */
    searching: boolean
  },
): SwitchRow[] {
  const seen = new Set<string>()
  const rows: SwitchRow[] = []

  const push = (
    key: string,
    name: string,
    group: SwitchRow['group'],
    archived: boolean,
    current: boolean,
  ): void => {
    if (seen.has(key)) {
      return
    }
    seen.add(key)
    rows.push({ key, name, group, archived, current })
  }

  if (options.current) {
    push(
      options.current.key,
      options.current.name,
      'current',
      options.current.status === 'ARCHIVED',
      true,
    )
  }
  for (const recent of options.recents) {
    push(recent.key, recent.name, 'recent', false, recent.key === options.current?.key)
  }
  if (options.searching) {
    for (const project of options.results) {
      push(
        project.key,
        project.name,
        'search',
        project.status === 'ARCHIVED',
        project.key === options.current?.key,
      )
    }
  }
  return rows
}

/** 键盘上下移动后的下标，循环回绕；空列表返回 0。 */
export function moveIndex(current: number, step: number, total: number): number {
  if (total <= 0) {
    return 0
  }
  return (current + step + total) % total
}

/**
 * 记录一次项目访问（切换器与项目布局共用的唯一写入入口）。
 *
 * <p>先置顶去重，再写回 localStorage；存储不可用时静默降级，返回值仍可用于内存状态。
 * 项目名称缺失时优先沿用该 key 已记录的名称，仍取不到则用 key 兜底，
 * 保证 `RecentProject.name` 始终可用且不会被 key 覆盖。</p>
 */
export function rememberRecentProject(
  storage: Storage | undefined,
  userId: string,
  recents: readonly RecentProject[],
  project: { key: string; name?: string | null },
  at: number = Date.now(),
): RecentProject[] {
  const knownName = recents.find((item) => item.key === project.key)?.name
  const name = project.name?.trim() || knownName || project.key
  const next = pushRecent(recents, { key: project.key, name }, at)
  writeRecent(storage, userId, next)
  return next
}

/** 切换项目时需要丢弃的 query：与旧项目绑定，切到新项目后不再有意义。 */
export const PROJECT_SWITCH_QUERY_DENYLIST: readonly string[] = ['back']

/**
 * 过滤切换项目后要携带的 query。
 *
 * <p>筛选 / 排序 / 统计年份（year）等与项目无关的参数保留；`back` 这类记录旧项目
 * 路径的参数丢弃。空值与空数组也一并剔除，避免生成 `?x=` 这类无意义地址。</p>
 */
export function filterProjectSwitchQuery(
  query: Record<string, unknown>,
): Record<string, string | string[]> {
  const result: Record<string, string | string[]> = {}
  for (const [key, value] of Object.entries(query)) {
    if (PROJECT_SWITCH_QUERY_DENYLIST.includes(key)) {
      continue
    }
    if (typeof value === 'string') {
      if (value !== '') {
        result[key] = value
      }
      continue
    }
    if (Array.isArray(value)) {
      const parts = value.filter((part): part is string => typeof part === 'string')
      if (parts.length > 0) {
        result[key] = parts
      }
    }
  }
  return result
}

/**
 * 切换项目后的目标路由：
 * - 当前在项目作用域的看板 / 统计 / 列表 / 设置时，保留同名 section；
 * - 工作项详情（itemKey 属于旧项目）降级到列表；
 * - 当前不在项目作用域（全局统计、项目列表等）时回落到列表。
 */
const SECTION_ROUTE_MAP = new Map<string, string>([
  ['project-board', 'project-board'],
  ['project-stats', 'project-stats'],
  ['project-items', 'project-items'],
  ['project-item-detail', 'project-items'],
  ['project-settings', 'project-settings'],
])

export interface ProjectSwitchTarget {
  name: string
  params: { projectKey: string }
  query: Record<string, string | string[]>
}

export function resolveProjectSwitchTarget(
  currentRouteName: unknown,
  currentQuery: Record<string, unknown>,
  projectKey: string,
): ProjectSwitchTarget {
  const routeName =
    typeof currentRouteName === 'string'
      ? (SECTION_ROUTE_MAP.get(currentRouteName) ?? 'project-items')
      : 'project-items'
  return {
    name: routeName,
    params: { projectKey },
    query: filterProjectSwitchQuery(currentQuery),
  }
}

/** 分组标题文案。 */
export const GROUP_LABELS: Record<SwitchRow['group'], string> = {
  recent: '最近访问',
  current: '当前项目',
  search: '搜索结果',
}
