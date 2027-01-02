// SPDX-License-Identifier: MIT
/**
 * TanStack Query queryKey 工厂（架构 §7.4.1）。
 *
 * 统一层级：`[domain, scope, params]`；params 必须可序列化、无 undefined，
 * 且对象键排序后再入 key，避免同一筛选条件生成两份缓存。
 */
import type { ProjectStatus } from '@/api/types'
import type { NotificationQuery } from '@/api/notifications'
import type { MyWorkQuery } from '@/api/me'
import type { BoardSort, BoardSwimlane, ItemFilter } from '@/api/workitems'

export interface ProjectListQueryKey {
  /** `ALL` 表示不按状态过滤（后端支持）。 */
  status?: ProjectStatus | 'ALL'
  keyword?: string
  page?: number
  size?: number
}

/** 工作项分页键：page / size 必填，保证 key 中不出现 undefined。 */
export interface ItemPageQueryKey {
  page: number
  size: number
}

function normalizeProjectListQuery(query: ProjectListQueryKey): Record<string, string | number> {
  const entries = Object.entries(query)
    .filter(([, value]) => value !== undefined && value !== null && value !== '')
    .sort(([left], [right]) => left.localeCompare(right))
  return Object.fromEntries(entries) as Record<string, string | number>
}

function normalizeItemPageQuery(query: ItemPageQueryKey): ItemPageQueryKey {
  // 兜底：即使调用方在运行时漏传，也不让 undefined 进入 queryKey。
  return {
    page: Number.isFinite(query.page) ? query.page : 1,
    size: Number.isFinite(query.size) ? query.size : 20,
  }
}

/** 统计作用域：null 表示全部项目；key 固定为字符串，避免 undefined 进入缓存键。 */
function normalizeStatsProject(projectKey: string | null | undefined): string {
  const key = projectKey?.trim()
  return key ? key : 'ALL'
}

function normalizeStatsRange(from: string, to: string): { from: string; to: string } {
  return { from: from ?? '', to: to ?? '' }
}

/** 通知查询归一化：去 undefined / 空串、对象键排序，保证同一筛选命中同一缓存。 */
export function normalizeNotificationQuery(
  query: NotificationQuery,
): Record<string, string | number> {
  const entries = Object.entries(query)
    .filter(([, value]) => value !== undefined && value !== null && value !== '')
    .sort(([left], [right]) => left.localeCompare(right))
  return Object.fromEntries(entries) as Record<string, string | number>
}

/** 「我的工作」查询归一化：数组去重排序，空值剔除。 */
export function normalizeMyWorkQuery(query: MyWorkQuery): Record<string, unknown> {
  const normalized: Record<string, unknown> = {}
  for (const key of (Object.keys(query) as (keyof MyWorkQuery)[]).sort((left, right) =>
    left.localeCompare(right),
  )) {
    const value = query[key]
    if (value === undefined || value === null || value === '') {
      continue
    }
    if (Array.isArray(value)) {
      const cleaned = [...new Set(value)].sort((left, right) => left.localeCompare(right))
      if (cleaned.length > 0) {
        normalized[key] = cleaned
      }
      continue
    }
    normalized[key] = value
  }
  return normalized
}

/**
 * 筛选条件归一化：去空值、对象键排序、多值数组去重后排序。
 * 导出供测试与其他 queryKey 复用；不修改入参。
 */
export function normalizeItemFilter(filter: ItemFilter): Record<string, unknown> {
  const normalized: Record<string, unknown> = {}
  const keys = (Object.keys(filter) as (keyof ItemFilter)[]).sort((left, right) =>
    left.localeCompare(right),
  )
  for (const key of keys) {
    const value = filter[key]
    if (value === undefined || value === null || value === '') {
      continue
    }
    if (Array.isArray(value)) {
      const cleaned = [...new Set(value.filter((entry) => entry !== ''))].sort((left, right) =>
        left.localeCompare(right),
      )
      if (cleaned.length > 0) {
        normalized[key] = cleaned
      }
      continue
    }
    normalized[key] = value
  }
  return normalized
}

export const qk = {
  me: ['me'] as const,
  preferences: () => ['me', 'preferences'] as const,
  /** 跨项目「我的工作项」：筛选条件归一化后作为 key。 */
  meWork: (query: MyWorkQuery) =>
    ['me', 'work-items', normalizeMyWorkQuery(query)] as const,
  meSummary: () => ['me', 'summary'] as const,
  meActivity: () => ['me', 'activity'] as const,
  projectActivity: (projectKey: string) => ['projects', projectKey, 'activity'] as const,
  /** 全局搜索（命令面板）。 */
  search: (q: string, limit: number) => ['search', q, limit] as const,
  /** 无参 = 侧栏切换器共享的「当前可参与项目」缓存。 */
  projects: (query?: ProjectListQueryKey) =>
    query
      ? (['projects', 'list', normalizeProjectListQuery(query)] as const)
      : (['projects'] as const),
  project: (key: string) => ['projects', key] as const,
  projectRole: (key: string) => ['projects', key, 'my-role'] as const,
  members: (key: string) => ['projects', key, 'members'] as const,
  states: (key: string) => ['projects', key, 'states'] as const,
  /** 项目内工作项列表；以 ['projects', key, 'items'] 为前缀可整组失效。 */
  items: (projectKey: string, filter: ItemFilter) =>
    ['projects', projectKey, 'items', normalizeItemFilter(filter)] as const,
  /** 模块 / 标签候选（facets）；与 items 同前缀，工作项写操作后随列表一起失效。 */
  itemFacets: (projectKey: string) => ['projects', projectKey, 'items', 'facets'] as const,
  /** 单个工作项详情（itemKey 全局唯一）。 */
  item: (itemKey: string) => ['work-items', itemKey] as const,
  /** 单个工作项的变更事件分页。 */
  itemEvents: (itemKey: string, query: ItemPageQueryKey) =>
    ['work-items', itemKey, 'events', normalizeItemPageQuery(query)] as const,
  /** 父子关系（父项进度 + 子项列表）。 */
  children: (itemKey: string) => ['work-items', itemKey, 'children'] as const,
  /** BUG 验收记录（STEADTRACK-20）；前缀与详情一致，验收后整组失效。 */
  itemVerifications: (itemKey: string) =>
    ['work-items', itemKey, 'verifications'] as const,
  /** 外部链接（STEADTRACK-33）；描述保存后按 itemKey 独立失效。 */
  itemExternalLinks: (itemKey: string) =>
    ['work-items', itemKey, 'external-links'] as const,
  /** 工作项自身及后代挂载的迭代聚合。 */
  itemIterations: (itemKey: string) => ['work-items', itemKey, 'iterations'] as const,
  /** 评论分页（created_at 倒序：第 1 页为最新，前端渲染时按时间正序重排）。 */
  comments: (itemKey: string, query: ItemPageQueryKey) =>
    ['work-items', itemKey, 'comments', normalizeItemPageQuery(query)] as const,
  /** 看板：筛选、泳道与排序共同决定缓存。 */
  board: (projectKey: string, filter: ItemFilter, swimlane: BoardSwimlane, sort: BoardSort) =>
    ['projects', projectKey, 'board', normalizeItemFilter(filter), swimlane, sort] as const,
  /** 统计缓存根前缀：重建后整组失效。 */
  statsRoot: ['stats'] as const,
  statsMonthly: (projectKey: string | null, from: string, to: string) =>
    ['stats', 'monthly', normalizeStatsProject(projectKey), normalizeStatsRange(from, to)] as const,
  statsAnnual: (projectKey: string | null, year: number) =>
    [
      'stats',
      'annual',
      normalizeStatsProject(projectKey),
      { year: Number.isFinite(year) ? year : 0 },
    ] as const,
  statsCycle: (projectKey: string | null, from: string, to: string) =>
    ['stats', 'cycle', normalizeStatsProject(projectKey), normalizeStatsRange(from, to)] as const,
  statsOverdue: (projectKey: string | null) =>
    ['stats', 'overdue', normalizeStatsProject(projectKey)] as const,
  /** 工时统计（STEADTRACK-25）：按项目范围 + 年份。 */
  statsWorklogs: (projectKey: string | null, year: number) =>
    [
      'stats',
      'worklogs',
      normalizeStatsProject(projectKey),
      { year: Number.isFinite(year) ? year : 0 },
    ] as const,
  /** 项目验收统计（STEADTRACK-20）：通过率 / 平均验收时长。 */
  statsVerification: (projectKey: string, from: string, to: string) =>
    ['stats', 'verification', normalizeStatsProject(projectKey), normalizeStatsRange(from, to)] as const,
}

/** 通知查询键（M3 / 设计 §5.4）：`all` 为整组前缀，便于一次性失效。 */
export const notificationKeys = {
  all: ['notifications'] as const,
  list: (query: NotificationQuery) =>
    [...notificationKeys.all, 'list', normalizeNotificationQuery(query)] as const,
  unreadCount: () => [...notificationKeys.all, 'unread-count'] as const,
}

/** 作用域 key 归一化：去空白，空值统一为占位符，避免 undefined 进入缓存键。 */
function normalizeScopeKey(scope: string | null | undefined): string {
  const key = scope?.trim()
  return key ? key : 'ALL'
}

/** 迭代（M3-2 / 设计 §5.6）：`all` 为整组前缀，便于按项目失效。 */
export const iterationKeys = {
  all: (projectKey: string) => ['projects', normalizeScopeKey(projectKey), 'iterations'] as const,
  list: (projectKey: string) => [...iterationKeys.all(projectKey), 'list'] as const,
}

/** 迭代阶段设置（项目设置 · 迭代阶段）。 */
export const iterationStageKeys = {
  all: (projectKey: string) =>
    ['projects', normalizeScopeKey(projectKey), 'settings', 'iteration-stages'] as const,
  settings: (projectKey: string) => [...iterationStageKeys.all(projectKey), 'detail'] as const,
}

/** 里程碑（M3-2 / 设计 §5.6）。 */
export const milestoneKeys = {
  all: (projectKey: string) => ['projects', normalizeScopeKey(projectKey), 'milestones'] as const,
  list: (projectKey: string) => [...milestoneKeys.all(projectKey), 'list'] as const,
}

/** 工时（M3-2 / 设计 §5.6）：按工作项分组，前缀与详情缓存区分开。 */
export const worklogKeys = {
  all: (itemKey: string) => ['work-items', normalizeScopeKey(itemKey), 'worklogs'] as const,
  list: (itemKey: string) => [...worklogKeys.all(itemKey), 'list'] as const,
}

/** 阶段工时（STEADTRACK-32）：按工作项分组，位于详情前缀下便于整项失效。 */
export const stageEffortKeys = {
  all: (itemKey: string) =>
    ['work-items', normalizeScopeKey(itemKey), 'stage-efforts'] as const,
  list: (itemKey: string) => [...stageEffortKeys.all(itemKey), 'list'] as const,
}