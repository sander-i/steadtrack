// SPDX-License-Identifier: MIT
/**
 * 「我的工作」跨项目 API（M6 / 设计 §7.1、§7.2）。
 *
 * 后端可见性在 SQL 中按项目成员关系收敛（系统管理员例外）；
 * 分页 total / page / size 为 number，id 仍按字符串。
 */
import { request } from '@/api/client'
import type { PageResult, StateCategory } from '@/api/types'
import type { WorkItemResponse } from '@/api/workitems'

export interface MyWorkQuery {
  /** 状态类别（todo/doing/done/canceled）；空 = 不限。 */
  stateCategory?: StateCategory[]
  /** 仅未完成且已逾期。 */
  overdue?: boolean
  /** 仅今天到期（未完成）。 */
  due?: boolean
  /** 项目 key 过滤。 */
  project?: string
  q?: string
  /** updatedAt / priority / dueDate / itemKey + asc/desc。 */
  sort?: string
  page?: number
  size?: number
}

export interface MyWorkSummary {
  pending: number
  overdue: number
  dueToday: number
}

function buildParams(query: MyWorkQuery): Record<string, unknown> {
  const params: Record<string, unknown> = {}
  for (const [key, value] of Object.entries(query)) {
    if (value === undefined || value === null || value === '') {
      continue
    }
    if (Array.isArray(value)) {
      if (value.length > 0) {
        params[key] = value
      }
      continue
    }
    params[key] = value
  }
  return params
}

export function listMyWorkItems(
  query: MyWorkQuery = {},
): Promise<PageResult<WorkItemResponse>> {
  return request<PageResult<WorkItemResponse>>({
    url: '/me/work-items',
    method: 'GET',
    params: buildParams(query),
  }).then((res) => res.data)
}

export function fetchMyWorkSummary(): Promise<MyWorkSummary> {
  return request<MyWorkSummary>({
    url: '/me/summary',
    method: 'GET',
  }).then((res) => res.data)
}
