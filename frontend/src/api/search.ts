// SPDX-License-Identifier: MIT
/**
 * 全局搜索 API（M6 / 设计 §8.1）：工作项 + 项目，供命令面板使用。
 */
import { request } from '@/api/client'
import type { WorkItemResponse } from '@/api/workitems'

export interface SearchProjectItem {
  key: string
  name: string
  status: string
}

export interface SearchResponse {
  workItems: WorkItemResponse[]
  projects: SearchProjectItem[]
}

export function globalSearch(q: string, limit = 8): Promise<SearchResponse> {
  return request<SearchResponse>({
    url: '/search',
    method: 'GET',
    params: { q, limit },
  }).then((res) => res.data)
}
