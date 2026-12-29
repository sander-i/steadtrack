// SPDX-License-Identifier: MIT
/**
 * 保存视图（M6 / 设计 §8.3）：条件 + 排序 + 布局，存于
 * `user_preference.extra.savedViews`。
 *
 * 第一阶段只做个人视图（跨设备可用），共享视图留待后端表。
 */
import type { ItemFilter } from '@/api/workitems'

export type SavedViewLayout = 'list' | 'board'

export interface SavedView {
  id: string
  name: string
  layout: SavedViewLayout
  filter: ItemFilter
  createdAt: string
}

export interface ViewPreset {
  key: string
  label: string
  filter: ItemFilter
  layout: SavedViewLayout
}

const MAX_VIEWS = 10
const MAX_NAME_LENGTH = 24

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value)
}

/** 只保留列表/看板认识的筛选键；page / size 不随视图保存。 */
export function sanitizeViewFilter(value: unknown): ItemFilter {
  if (!isRecord(value)) {
    return {}
  }
  const allowed = [
    'type',
    'state',
    'assignee',
    'module',
    'priority',
    'label',
    'iteration',
    'milestone',
    'q',
    'createdFrom',
    'createdTo',
    'dueFrom',
    'dueTo',
    'overdue',
    'sort',
  ] as const
  const result: Record<string, unknown> = {}
  for (const key of allowed) {
    const raw = value[key]
    if (raw === undefined || raw === null || raw === '') {
      continue
    }
    if (Array.isArray(raw)) {
      const list = raw.filter((entry): entry is string => typeof entry === 'string' && entry !== '')
      if (list.length > 0) {
        result[key] = [...new Set(list)]
      }
      continue
    }
    result[key] = raw
  }
  return result as ItemFilter
}

export function normalizeSavedViews(value: unknown): SavedView[] {
  if (!Array.isArray(value)) {
    return []
  }
  return value
    .filter((entry): entry is Record<string, unknown> => isRecord(entry))
    .map((entry) => ({
      id: typeof entry.id === 'string' ? entry.id : '',
      name: typeof entry.name === 'string' ? entry.name.trim().slice(0, MAX_NAME_LENGTH) : '',
      layout: entry.layout === 'board' ? ('board' as const) : ('list' as const),
      filter: sanitizeViewFilter(entry.filter),
      createdAt: typeof entry.createdAt === 'string' ? entry.createdAt : new Date().toISOString(),
    }))
    .filter((view) => view.id && view.name)
    .slice(0, MAX_VIEWS)
}

export function createSavedView(name: string, layout: SavedViewLayout, filter: ItemFilter): SavedView {
  return {
    id: `view-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 7)}`,
    name: name.trim().slice(0, MAX_NAME_LENGTH),
    layout,
    filter: sanitizeViewFilter({ ...filter, page: undefined, size: undefined }),
    createdAt: new Date().toISOString(),
  }
}

/** 两个筛选条件是否等价（忽略 page / size / sort 之外的键顺序）。 */
export function sameViewFilter(left: ItemFilter, right: ItemFilter): boolean {
  const normalize = (filter: ItemFilter): string =>
    JSON.stringify(sanitizeViewFilter({ ...filter, sort: undefined }), (_key, value) =>
      Array.isArray(value) ? [...value].sort() : value,
    )
  return normalize(left) === normalize(right)
}
