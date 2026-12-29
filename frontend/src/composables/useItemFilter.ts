// SPDX-License-Identifier: MIT
/**
 * 列表筛选 ↔ URL 同步（架构 §7.7 / FR-ITEM-09）。
 *
 * URL 是筛选条件的唯一事实来源：
 * - `filter` 只包含 URL 中显式出现的值；
 * - `effective` 在请求前补默认值（sort / page / size），不回写 URL；
 * - `update` 使用 `router.replace`，改筛选时 page 归 1，默认值不写入 URL；
 * - 多值参数用重复 key（`?type=BUG&type=TASK`），`none` 保留字面量。
 */
import { computed } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import type {
  ItemFilter,
  ItemSort,
  ItemSortField,
  WorkItemPriority,
  WorkItemType,
} from '@/api/workitems'

export const ITEM_FILTER_KEYS = [
  'type',
  'state',
  'assignee',
  'module',
  'priority',
  'label',
  'q',
  'createdFrom',
  'createdTo',
  'dueFrom',
  'dueTo',
  'overdue',
  'pendingVerification',
  'sort',
  'page',
  'size',
] as const

export const ITEM_PAGE_SIZES = [10, 20, 50, 100] as const

/** 列表排序字段（表头 prop 与 URL / 后端字段同名）。 */
export const ITEM_SORT_FIELDS: ReadonlyArray<ItemSortField> = [
  'itemKey',
  'state',
  'priority',
  'dueDate',
  'updatedAt',
  'createdAt',
]

/**
 * 工具栏排序下拉。表头点击可产生任意「字段 + 方向」组合，
 * 因此下拉列出全部组合，保证下拉值与 URL 的 sort 始终一致（同源）。
 */
export const ITEM_SORT_OPTIONS: ReadonlyArray<{ value: ItemSort; label: string }> = [
  { value: 'updatedAt,desc', label: '按更新时间倒序' },
  { value: 'updatedAt,asc', label: '按更新时间正序' },
  { value: 'createdAt,desc', label: '按创建时间倒序' },
  { value: 'createdAt,asc', label: '按创建时间正序' },
  { value: 'priority,asc', label: '按优先级从高到低' },
  { value: 'priority,desc', label: '按优先级从低到高' },
  { value: 'dueDate,asc', label: '按截止日期从早到晚' },
  { value: 'dueDate,desc', label: '按截止日期从晚到早' },
  { value: 'itemKey,asc', label: '按编号升序' },
  { value: 'itemKey,desc', label: '按编号降序' },
  { value: 'state,asc', label: '按状态顺序' },
  { value: 'state,desc', label: '按状态倒序' },
]

export const DEFAULT_ITEM_FILTER = {
  sort: 'updatedAt,desc',
  page: 1,
  size: 20,
} as const

/** Element Plus 表头排序状态（`sortable="custom"` 时为受控状态）。 */
export type TableSortOrder = 'ascending' | 'descending' | null

export interface TableSortState {
  prop: ItemSortField
  order: Exclude<TableSortOrder, null>
}

function isItemSortField(value: unknown): value is ItemSortField {
  return typeof value === 'string' && (ITEM_SORT_FIELDS as readonly string[]).includes(value)
}

/** URL 排序值 → 表头受控状态；用于 default-sort 与 URL 变化后同步排序箭头。 */
export function itemSortToTableState(sort: ItemSort): TableSortState {
  const [prop, direction] = sort.split(',') as [ItemSortField, 'asc' | 'desc']
  return { prop, order: direction === 'asc' ? 'ascending' : 'descending' }
}

/** 表头 sort-change → URL 排序值；取消排序（order 为 null）回退默认排序。 */
export function itemSortFromTableChange(
  prop: string | null | undefined,
  order: TableSortOrder,
): ItemSort {
  if (!order || !isItemSortField(prop)) {
    return DEFAULT_ITEM_FILTER.sort
  }
  return `${prop},${order === 'ascending' ? 'asc' : 'desc'}`
}

/** 「未指派 / 未指派模块」的保留字面量（后端约定）。 */
export const FILTER_NONE = 'none'

const MULTI_VALUE_KEYS = [
  'type',
  'state',
  'assignee',
  'module',
  'priority',
  'label',
  'iteration',
  'milestone',
] as const
const DATE_KEYS = ['createdFrom', 'createdTo', 'dueFrom', 'dueTo'] as const
const VALID_SORTS = new Set<ItemSort>(ITEM_SORT_OPTIONS.map((option) => option.value))
const VALID_PAGE_SIZES = new Set<number>(ITEM_PAGE_SIZES)
const VALID_TYPES = new Set<string>(['REQUIREMENT', 'BUG', 'TASK'])
const VALID_PRIORITIES = new Set<string>(['P0', 'P1', 'P2', 'P3'])

type QueryLike = Record<string, unknown>

function firstString(value: unknown): string | undefined {
  if (Array.isArray(value)) {
    const first = value[0]
    return typeof first === 'string' ? first : undefined
  }
  return typeof value === 'string' ? value : undefined
}

function readStringArray(value: unknown): string[] {
  const raw = Array.isArray(value) ? value : [value]
  const seen = new Set<string>()
  const result: string[] = []
  for (const entry of raw) {
    if (typeof entry !== 'string') {
      continue
    }
    for (const part of entry.split(',')) {
      const text = part.trim()
      if (text && !seen.has(text)) {
        seen.add(text)
        result.push(text)
      }
    }
  }
  return result
}

function readPositiveInt(value: unknown): number | undefined {
  const text = firstString(value)
  if (!text) {
    return undefined
  }
  const parsed = Number(text)
  return Number.isInteger(parsed) && parsed > 0 ? parsed : undefined
}

function readBoolean(value: unknown): boolean | undefined {
  const text = firstString(value)
  if (text === 'true' || text === '1') {
    return true
  }
  if (text === 'false' || text === '0') {
    return false
  }
  return undefined
}

/** 从 route.query 解析筛选条件；非法值丢弃，留给 effective 补默认。 */
export function parseItemFilter(query: QueryLike): ItemFilter {
  const filter: ItemFilter = {}

  for (const key of MULTI_VALUE_KEYS) {
    const values = readStringArray(query[key])
    if (values.length > 0) {
      if (key === 'type') {
        const valid = values.filter((value) => VALID_TYPES.has(value)) as WorkItemType[]
        if (valid.length > 0) {
          filter.type = valid
        }
      } else if (key === 'priority') {
        const valid = values.filter((value) => VALID_PRIORITIES.has(value)) as WorkItemPriority[]
        if (valid.length > 0) {
          filter.priority = valid
        }
      } else {
        filter[key] = values
      }
    }
  }

  const keyword = firstString(query.q)?.trim()
  if (keyword) {
    filter.q = keyword
  }

  for (const key of DATE_KEYS) {
    const value = firstString(query[key])?.trim()
    if (value) {
      filter[key] = value
    }
  }

  // overdue=false 等价于未筛选，不写入 filter。
  if (readBoolean(query.overdue) === true) {
    filter.overdue = true
  }

  // pendingVerification=false 等价于未筛选；只有 true 需要写回 URL。
  if (readBoolean(query.pendingVerification) === true) {
    filter.pendingVerification = true
  }

  const sort = firstString(query.sort)
  if (sort && VALID_SORTS.has(sort as ItemSort)) {
    filter.sort = sort as ItemSort
  }

  const page = readPositiveInt(query.page)
  if (page !== undefined) {
    filter.page = page
  }

  const size = readPositiveInt(query.size)
  if (size !== undefined && VALID_PAGE_SIZES.has(size)) {
    filter.size = size
  }

  return filter
}

/** 过滤 + 归一化：去空、去重；默认值不写入 URL。 */
export function serializeItemFilter(filter: ItemFilter): Record<string, string | string[]> {
  const query: Record<string, string | string[]> = {}

  for (const key of MULTI_VALUE_KEYS) {
    const values = filter[key]
    if (!Array.isArray(values)) {
      continue
    }
    const cleaned = [...new Set(values.filter((value) => value !== ''))]
    if (cleaned.length > 0) {
      query[key] = cleaned
    }
  }

  if (filter.q?.trim()) {
    query.q = filter.q.trim()
  }

  for (const key of DATE_KEYS) {
    if (filter[key]) {
      query[key] = filter[key] as string
    }
  }

  if (filter.overdue === true) {
    query.overdue = 'true'
  }

  if (filter.pendingVerification === true) {
    query.pendingVerification = 'true'
  }

  if (filter.sort && filter.sort !== DEFAULT_ITEM_FILTER.sort) {
    query.sort = filter.sort
  }

  if (filter.page !== undefined && filter.page !== DEFAULT_ITEM_FILTER.page) {
    query.page = String(filter.page)
  }

  if (filter.size !== undefined && filter.size !== DEFAULT_ITEM_FILTER.size) {
    query.size = String(filter.size)
  }

  return query
}

/** 请求前补默认值；不修改 URL。 */
export function toEffectiveFilter(filter: ItemFilter): ItemFilter {
  return {
    ...filter,
    sort: filter.sort ?? DEFAULT_ITEM_FILTER.sort,
    page: filter.page ?? DEFAULT_ITEM_FILTER.page,
    size: filter.size ?? DEFAULT_ITEM_FILTER.size,
  }
}

// ---------------------------------------------------------------------------
// 列表 ↔ 详情返回路径（FR-ITEM-09 补充）
// ---------------------------------------------------------------------------

/** 详情路由中记录「从哪个列表 URL 进入」的 query key；不参与筛选解析。 */
export const ITEM_LIST_BACK_KEY = 'back'

/**
 * 构造详情路由的 query：把当前列表的完整路径放进 `back`。
 *
 * - 旧的 `back` 会被剔除，避免从详情返回列表后再进详情时层层嵌套；
 * - 列表处于默认状态（无筛选 / 排序 / 分页、无其它参数）时返回空对象，
 *   此时详情页回退到项目列表的结果与之一致，没必要污染详情 URL。
 *
 * 纯函数，便于单测；非法输入不应导致异常。
 */
export function buildItemDetailBackQuery(fullPath: string): Record<string, string> {
  const hashIndex = fullPath.indexOf('#')
  const hash = hashIndex >= 0 ? fullPath.slice(hashIndex + 1) : ''
  const withoutHash = hashIndex >= 0 ? fullPath.slice(0, hashIndex) : fullPath
  const queryIndex = withoutHash.indexOf('?')
  const path = queryIndex >= 0 ? withoutHash.slice(0, queryIndex) : withoutHash
  const params = new URLSearchParams(queryIndex >= 0 ? withoutHash.slice(queryIndex + 1) : '')
  params.delete(ITEM_LIST_BACK_KEY)
  // peek 是临时预览状态，返回列表时不应再次自动打开。
  params.delete('peek')
  const search = params.toString()
  if (!search && !hash) {
    return {}
  }
  return {
    [ITEM_LIST_BACK_KEY]: `${path}${search ? `?${search}` : ''}${hash ? `#${hash}` : ''}`,
  }
}

/**
 * 还原详情页「返回列表」的目标 URL。
 *
 * 只接受站内、当前项目的 `/projects/<projectKey>/items` 路径；其余情况返回 null，
 * 由调用方回退到项目列表。查询串原样保留（含筛选 / 排序 / 分页），
 * 因此不会把 `back` 等非白名单参数带进 `parseItemFilter` 的解析结果。
 */
export function resolveItemListBackTarget(
  back: unknown,
  projectKey: string,
): string | null {
  const raw = firstString(back)?.trim()
  // 拒绝空值、相对路径与协议相对 URL（//host）。
  if (!raw || !raw.startsWith('/') || raw.startsWith('//')) {
    return null
  }
  let url: URL
  try {
    url = new URL(raw, 'http://steadtrack.local')
  } catch {
    return null
  }
  let pathname: string
  try {
    pathname = decodeURIComponent(url.pathname)
  } catch {
    return null
  }
  if (pathname !== `/projects/${projectKey}/items`) {
    return null
  }
  return `${url.pathname}${url.search}${url.hash}`
}

/** 是否存在「筛选」类条件（不含排序与分页），用于空状态与计数。 */
export function hasActiveItemFilters(filter: ItemFilter): boolean {
  return (
    Boolean(filter.type?.length) ||
    Boolean(filter.state?.length) ||
    Boolean(filter.assignee?.length) ||
    Boolean(filter.module?.length) ||
    Boolean(filter.priority?.length) ||
    Boolean(filter.label?.length) ||
    Boolean(filter.iteration?.length) ||
    Boolean(filter.milestone?.length) ||
    Boolean(filter.q) ||
    Boolean(filter.createdFrom) ||
    Boolean(filter.createdTo) ||
    Boolean(filter.dueFrom) ||
    Boolean(filter.dueTo) ||
    filter.overdue === true ||
    filter.pendingVerification === true
  )
}

function isBlank(value: unknown): boolean {
  return (
    value === undefined ||
    value === null ||
    value === '' ||
    (Array.isArray(value) && value.length === 0)
  )
}

export function useItemFilter() {
  const route = useRoute()
  const router = useRouter()

  const filter = computed<ItemFilter>(() =>
    parseItemFilter(route.query as unknown as QueryLike),
  )

  const effective = computed<ItemFilter>(() => toEffectiveFilter(filter.value))

  const hasActiveFilters = computed<boolean>(() => hasActiveItemFilters(filter.value))

  /** 合并 patch 并写回 URL；未显式传 page 时回到第 1 页。 */
  function update(patch: Partial<ItemFilter>): void {
    const next: ItemFilter = { ...filter.value }
    for (const [key, value] of Object.entries(patch) as [keyof ItemFilter, unknown][]) {
      if (isBlank(value)) {
        delete next[key]
      } else {
        ;(next as Record<string, unknown>)[key] = value
      }
    }
    if (!('page' in patch)) {
      delete next.page
    }
    void router.replace({ query: serializeItemFilter(next) })
  }

  function reset(): void {
    void router.replace({ query: {} })
  }

  return { filter, effective, hasActiveFilters, update, reset }
}