// SPDX-License-Identifier: MIT
/**
 * 项目列表筛选 ↔ URL query（P1 分页）。
 *
 * URL 是筛选条件的唯一事实来源：
 * - 只认白名单参数 `status` / `keyword` / `page` / `size`，非法值回退默认；
 * - `status` 大小写不敏感，缺省 ACTIVE；
 * - 默认值（ACTIVE / 1 / 20 / 空关键字）不写入 URL，保持分享链接简洁。
 *
 * 与工作项专用的 `useItemFilter` 相互独立，不复用其类型与多值逻辑。
 */
import type { ProjectStatus } from '@/api/types'

/** 列表状态筛选：`ALL` 表示不按状态过滤（后端支持）。 */
export type ProjectStatusFilter = ProjectStatus | 'ALL'

export const PROJECT_STATUS_FILTERS: readonly ProjectStatusFilter[] = ['ALL', 'ACTIVE', 'ARCHIVED']

export const PROJECT_PAGE_SIZES = [10, 20, 50, 100] as const

/** 项目列表视图页签：全部 / 我参与的 / 已收藏 / 已归档。 */
export type ProjectTab = 'all' | 'mine' | 'starred' | 'archived'

export const PROJECT_TABS: ReadonlyArray<{ key: ProjectTab; label: string }> = [
  { key: 'all', label: '全部项目' },
  { key: 'mine', label: '我参与的' },
  { key: 'starred', label: '已收藏' },
  { key: 'archived', label: '已归档' },
]

/** 后端允许的项目排序白名单。 */
export const PROJECT_SORTS = ['updatedAt,desc', 'updatedAt,asc', 'name,asc', 'name,desc', 'key,asc', 'key,desc'] as const

export interface ProjectListFilter {
  status: ProjectStatusFilter
  keyword?: string
  /** 视图页签；`all` 不写入 URL。 */
  tab?: ProjectTab
  /** updatedAt / name / key + asc|desc；默认 updatedAt,desc 不写入 URL。 */
  sort?: string
  page: number
  size: number
}

export const DEFAULT_PROJECT_LIST_FILTER = {
  status: 'ACTIVE',
  page: 1,
  size: 10,
} as const satisfies ProjectListFilter

type QueryLike = Record<string, unknown>

function firstString(value: unknown): string | undefined {
  if (Array.isArray(value)) {
    const first = value[0]
    return typeof first === 'string' ? first : undefined
  }
  return typeof value === 'string' ? value : undefined
}

function readPositiveInt(value: unknown): number | undefined {
  const text = firstString(value)
  if (!text) {
    return undefined
  }
  const parsed = Number(text)
  return Number.isInteger(parsed) && parsed > 0 ? parsed : undefined
}

/** 从 route.query 解析项目列表条件；非法值丢弃并回退默认。 */
export function parseProjectListQuery(query: QueryLike): ProjectListFilter {
  const rawStatus = firstString(query.status)?.trim().toUpperCase()
  const status = PROJECT_STATUS_FILTERS.includes(rawStatus as ProjectStatusFilter)
    ? (rawStatus as ProjectStatusFilter)
    : DEFAULT_PROJECT_LIST_FILTER.status

  const keyword = firstString(query.keyword)?.trim()

  const rawTab = firstString(query.tab)
  const tab = (['all', 'mine', 'starred', 'archived'] as const).find(
    (entry) => entry === rawTab,
  )

  const rawSort = firstString(query.sort)
  const sort = (PROJECT_SORTS as readonly string[]).includes(rawSort ?? '') ? rawSort : undefined

  const page = readPositiveInt(query.page) ?? DEFAULT_PROJECT_LIST_FILTER.page

  const rawSize = readPositiveInt(query.size)
  const size =
    rawSize !== undefined && (PROJECT_PAGE_SIZES as readonly number[]).includes(rawSize)
      ? rawSize
      : DEFAULT_PROJECT_LIST_FILTER.size

  return {
    status,
    ...(keyword ? { keyword } : {}),
    ...(tab && tab !== 'all' ? { tab } : {}),
    ...(sort ? { sort } : {}),
    page,
    size,
  }
}

/** 序列化为 URL query：去空白、默认值不写入。 */
export function serializeProjectListQuery(filter: ProjectListFilter): Record<string, string> {
  const query: Record<string, string> = {}

  if (filter.status !== DEFAULT_PROJECT_LIST_FILTER.status) {
    query.status = filter.status
  }

  const keyword = filter.keyword?.trim()
  if (keyword) {
    query.keyword = keyword
  }

  if (filter.tab && filter.tab !== 'all') {
    query.tab = filter.tab
  }

  if (filter.sort && filter.sort !== 'updatedAt,desc') {
    query.sort = filter.sort
  }

  if (filter.page !== DEFAULT_PROJECT_LIST_FILTER.page) {
    query.page = String(filter.page)
  }

  if (filter.size !== DEFAULT_PROJECT_LIST_FILTER.size) {
    query.size = String(filter.size)
  }

  return query
}
