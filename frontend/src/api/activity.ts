// SPDX-License-Identifier: MIT
/**
 * 项目 / 跨项目动态（M6）：最近工作项事件，用于工作台与项目概览。
 */
import { request } from '@/api/client'

export interface ActivityRecord {
  id: string
  itemKey: string
  itemTitle: string
  projectKey: string
  projectName: string
  field: string
  oldValue?: string | null
  newValue?: string | null
  actorId?: string | null
  actorName?: string | null
  at: string
}

export function listProjectActivity(projectKey: string, limit = 10): Promise<ActivityRecord[]> {
  return request<ActivityRecord[]>({
    url: `/projects/${encodeURIComponent(projectKey)}/activity`,
    method: 'GET',
    params: { limit },
  }).then((res) => res.data)
}

export function listMyActivity(limit = 8): Promise<ActivityRecord[]> {
  return request<ActivityRecord[]>({
    url: '/me/activity',
    method: 'GET',
    params: { limit },
  }).then((res) => res.data)
}
