// SPDX-License-Identifier: MIT
/**
 * 列表列配置（FR-LIST-01 / UI 说明 §5.2）。
 *
 * 服务端偏好格式：`listColumns = { hidden: string[] }`。
 * 本地兜底与合并逻辑保持为纯函数，便于测试。
 */
export type ItemColumnKey =
  | 'itemKey'
  | 'title'
  | 'type'
  | 'state'
  | 'priority'
  | 'assignee'
  | 'dueDate'
  | 'updatedAt'
  | 'children'
  | 'comments'

export interface ItemColumnDef {
  key: ItemColumnKey
  label: string
  defaultHidden?: boolean
}

export const ITEM_COLUMNS: ReadonlyArray<ItemColumnDef> = [
  { key: 'itemKey', label: '编号' },
  { key: 'title', label: '标题' },
  { key: 'type', label: '类型', defaultHidden: true },
  { key: 'state', label: '状态' },
  { key: 'priority', label: '优先级' },
  { key: 'assignee', label: '负责人' },
  { key: 'dueDate', label: '截止日' },
  { key: 'updatedAt', label: '更新时间' },
  { key: 'children', label: '父子进度' },
  { key: 'comments', label: '评论数' },
]

const COLUMN_KEYS = new Set<string>(ITEM_COLUMNS.map((column) => column.key))

export function defaultHiddenColumns(): ItemColumnKey[] {
  return ITEM_COLUMNS.filter((column) => column.defaultHidden).map((column) => column.key)
}

/** 合法化 hidden 数组：去未知列、去重，并按列定义顺序输出。 */
export function normalizeHiddenColumns(value: unknown): ItemColumnKey[] | null {
  if (!Array.isArray(value)) {
    return null
  }
  const hidden = new Set(
    value.filter((entry): entry is string => typeof entry === 'string' && COLUMN_KEYS.has(entry)),
  )
  return ITEM_COLUMNS.filter((column) => hidden.has(column.key)).map((column) => column.key)
}

/**
 * 合并服务端 / 本地偏好：
 * - 缺失或格式非法 → 默认隐藏列；
 * - `{ hidden: [] }` 是合法值（全部显示），不能回退到默认。
 */
export function mergeColumnPreferences(listColumns: unknown): ItemColumnKey[] {
  if (typeof listColumns !== 'object' || listColumns === null) {
    return defaultHiddenColumns()
  }
  const hidden = normalizeHiddenColumns((listColumns as Record<string, unknown>).hidden)
  return hidden ?? defaultHiddenColumns()
}

export function isColumnVisible(key: ItemColumnKey, hidden: readonly ItemColumnKey[]): boolean {
  return !hidden.includes(key)
}

/** 勾选 / 取消勾选一列，返回新的 hidden 数组。 */
export function toggleColumnVisibility(
  hidden: readonly ItemColumnKey[],
  key: ItemColumnKey,
  visible: boolean,
): ItemColumnKey[] {
  const next = new Set(hidden)
  if (visible) {
    next.delete(key)
  } else {
    next.add(key)
  }
  return ITEM_COLUMNS.filter((column) => next.has(column.key)).map((column) => column.key)
}