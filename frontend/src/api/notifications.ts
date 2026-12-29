// SPDX-License-Identifier: MIT
/**
 * 站内通知 API（M3 / 设计 §4.6）。
 *
 * 后端 Long 一律序列化为字符串：id / actorId 按 string 处理。
 * 分页 total / page / size 为 number；`type` 多值为逗号分隔字符串。
 */
import { request } from '@/api/client'
import type { PageResult } from '@/api/types'

export type NotificationType =
  | 'ASSIGNED'
  | 'STATE_CHANGED'
  | 'COMMENTED'
  | 'MENTIONED'
  | 'RESTORED'
  | 'VERIFICATION'
  | 'AI_AUTOMATION'

/** 通知记录（NotificationResponse）。 */
export interface NotificationRecord {
  id: string
  type: NotificationType
  title: string
  body?: string | null
  /** 前端跳转路径，如 `/projects/PAY/items/PAY-12#comment-88`。 */
  link: string
  projectKey?: string | null
  itemKey?: string | null
  actorId?: string | null
  actorName?: string | null
  read: boolean
  readAt?: string | null
  createdAt: string
}

/** 列表查询参数（设计 §4.6）。 */
export interface NotificationQuery {
  /** `unread` 只看未读；默认 `all`。 */
  status?: 'unread' | 'all'
  /** 1 起。 */
  page?: number
  /** 上限 100。 */
  size?: number
  /** 项目 key 筛选。 */
  project?: string
  /** 逗号分隔的多值类型（OR 语义）。 */
  type?: string
}

export interface UnreadCountResponse {
  unread: number
}

export interface MarkAllReadResponse {
  updated: number
}

function buildNotificationParams(query: NotificationQuery): Record<string, unknown> {
  const params: Record<string, unknown> = {}
  for (const [key, value] of Object.entries(query)) {
    if (value === undefined || value === null || value === '') {
      continue
    }
    params[key] = value
  }
  return params
}

export function listNotifications(
  query: NotificationQuery = {},
): Promise<PageResult<NotificationRecord>> {
  return request<PageResult<NotificationRecord>>({
    url: '/notifications',
    method: 'GET',
    params: buildNotificationParams(query),
  }).then((res) => res.data)
}

export function fetchUnreadCount(): Promise<UnreadCountResponse> {
  return request<UnreadCountResponse>({
    url: '/notifications/unread-count',
    method: 'GET',
  }).then((res) => res.data)
}

/** 幂等：已读返回当前记录；不存在 404 / 非本人 403。 */
export function markRead(id: string): Promise<NotificationRecord> {
  return request<NotificationRecord>({
    url: `/notifications/${encodeURIComponent(id)}/read`,
    method: 'POST',
  }).then((res) => res.data)
}

/** 不带 project 时全部已读；返回受影响条数。 */
export function markAllRead(project?: string): Promise<MarkAllReadResponse> {
  return request<MarkAllReadResponse>({
    url: '/notifications/read-all',
    method: 'POST',
    params: project ? { project } : undefined,
  }).then((res) => res.data)
}

/** 物理删除；不存在也返回 204（幂等）。 */
export function deleteNotification(id: string): Promise<void> {
  return request<void>({
    url: `/notifications/${encodeURIComponent(id)}`,
    method: 'DELETE',
  }).then(() => undefined)
}
