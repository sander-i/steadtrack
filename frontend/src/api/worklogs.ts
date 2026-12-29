// SPDX-License-Identifier: MIT
/**
 * 工时 API（M3-2 W-01，设计 §4.4）。
 *
 * 查看需 VIEW；登记需 EDIT_OWN / EDIT_ANY；编辑 / 删除本人记录无需额外权限，
 * 他人记录需 EDIT_ANY（403 + 3031）。日期不能晚于今天（400 + 3032），
 * 小时满足 0 < x ≤ 24 且最多 2 位小数。
 * 后端 Long 一律序列化为字符串：id / userId 按 string 处理；hours 为 number。
 */
import { request } from '@/api/client'

/** 工时记录（WorklogResponse）。 */
export interface WorklogRecord {
  id: string
  itemKey: string
  userId: string
  userName: string
  workDate: string
  hours: number
  note: string | null
  /** 当前用户是否可编辑本条（本人或 EDIT_ANY）。 */
  editable: boolean
  createdAt: string
  updatedAt: string
}

/** 列表 + 合计（WorklogListResponse）。 */
export interface WorklogListResponse {
  list: WorklogRecord[]
  totalHours: number
  estimateHours: number | null
}

export interface WorklogPayload {
  workDate: string
  hours: number
  note?: string | null
}

function itemWorklogsPath(itemKey: string): string {
  return `/work-items/${encodeURIComponent(itemKey)}/worklogs`
}

export function listWorklogs(itemKey: string): Promise<WorklogListResponse> {
  return request<WorklogListResponse>({
    url: itemWorklogsPath(itemKey),
    method: 'GET',
  }).then((res) => res.data)
}

export function createWorklog(itemKey: string, payload: WorklogPayload): Promise<WorklogRecord> {
  return request<WorklogRecord>({
    url: itemWorklogsPath(itemKey),
    method: 'POST',
    data: payload,
  }).then((res) => res.data)
}

export function updateWorklog(id: string, payload: WorklogPayload): Promise<WorklogRecord> {
  return request<WorklogRecord>({
    url: `/worklogs/${encodeURIComponent(id)}`,
    method: 'PATCH',
    data: payload,
  }).then((res) => res.data)
}

export function deleteWorklog(id: string): Promise<void> {
  return request<void>({
    url: `/worklogs/${encodeURIComponent(id)}`,
    method: 'DELETE',
  }).then(() => undefined)
}
