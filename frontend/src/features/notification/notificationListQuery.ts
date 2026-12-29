// SPDX-License-Identifier: MIT
/**
 * 通知列表筛选 ↔ URL query（M3 / 设计 §5.5）。
 *
 * URL 是筛选与分页的唯一事实来源：
 * - 只认白名单参数 `status` / `project` / `type` / `page` / `size`，非法值回退默认；
 * - `status` 只接受 `all` / `unread`（大小写不敏感，其余回退 all）；
 * - `type` 支持重复 key 或逗号分隔，未知类型丢弃；
 * - 默认值（all / 空项目 / 空类型 / 1 / 20）不写入 URL，保持分享链接简洁。
 *
 * 与工作项专用的 `useItemFilter` 相互独立，不复用其类型与多值逻辑。
 */
import type { NotificationType } from '@/api/notifications'
import { NOTIFICATION_TYPE_META } from '@/features/notification/notificationFormat'

export const NOTIFICATION_PAGE_SIZES = [6, 10, 20, 50, 100] as const

export type NotificationStatusFilter = 'all' | 'unread'

export interface NotificationListState {
  status: NotificationStatusFilter
  /** 项目 key；空串表示全部项目。 */
  project: string
  /** 多选类型；空数组表示全部类型。 */
  types: NotificationType[]
  /** 1 起。 */
  page: number
  size: number
}

export const DEFAULT_NOTIFICATION_LIST_STATE = {
  status: 'all',
  project: '',
  types: [],
  page: 1,
  size: 6,
} as const satisfies NotificationListState

type QueryLike = Record<string, unknown>

function firstString(value: unknown): string | undefined {
  if (Array.isArray(value)) {
    const first = value[0]
    return typeof first === 'string' ? first : undefined
  }
  return typeof value === 'string' ? value : undefined
}

/** 重复 key 与逗号分隔（后端 `type` 约定）都接受；去空、去重。 */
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

/** 运行时收窄：只接受通知类型白名单。 */
export function isNotificationType(value: string): value is NotificationType {
  return Object.hasOwn(NOTIFICATION_TYPE_META, value)
}

/** 从 route.query 解析通知列表条件；非法值回退默认，不修改 URL。 */
export function parseNotificationListQuery(query: QueryLike): NotificationListState {
  const status: NotificationStatusFilter =
    firstString(query.status)?.trim().toLowerCase() === 'unread' ? 'unread' : 'all'

  const project = firstString(query.project)?.trim() ?? ''

  const types = readStringArray(query.type).filter(isNotificationType)

  const page = readPositiveInt(query.page) ?? DEFAULT_NOTIFICATION_LIST_STATE.page

  const rawSize = readPositiveInt(query.size)
  const size =
    rawSize !== undefined &&
    (NOTIFICATION_PAGE_SIZES as readonly number[]).includes(rawSize)
      ? rawSize
      : DEFAULT_NOTIFICATION_LIST_STATE.size

  return { status, project, types, page, size }
}

/** 序列化为 URL query：去空白、去重，默认值不写入。 */
export function serializeNotificationListQuery(
  state: NotificationListState,
): Record<string, string> {
  const query: Record<string, string> = {}

  if (state.status === 'unread') {
    query.status = 'unread'
  }

  const project = state.project.trim()
  if (project) {
    query.project = project
  }

  const types = [...new Set(state.types)]
  if (types.length > 0) {
    query.type = types.join(',')
  }

  if (state.page !== DEFAULT_NOTIFICATION_LIST_STATE.page) {
    query.page = String(state.page)
  }

  if (state.size !== DEFAULT_NOTIFICATION_LIST_STATE.size) {
    query.size = String(state.size)
  }

  return query
}
