// SPDX-License-Identifier: MIT
/**
 * 联合迭代发布域 TanStack Query queryKey 工厂（对齐 queryKeys.ts 规范）。
 *
 * 统一层级：`['projects', projectKey, 'releases', ...]` 与 `['work-items', itemKey, 'release-summary']`。
 * 所有查询参数先做空值剔除、对象键排序与数组去重排序，确保同一筛选条件命中同一缓存键。
 */
import { reactive } from 'vue'
import type {
  JointIterationListQuery,
  PublishQueueQuery,
  ReleaseCandidateQuery,
} from '@/api/releases'

/** 轻量响应式缓存：将 releaseId 映射为业务编号（如 JI-12），供面包屑等跨组件展示。 */
const releaseKeyCache = reactive<Record<string, string>>({})

export function rememberReleaseKey(
  releaseId: string | null | undefined,
  jointIterationKey: string | null | undefined,
): void {
  const id = releaseId?.trim()
  const key = jointIterationKey?.trim()
  if (id && key) {
    releaseKeyCache[id] = key
  }
}

export function getRememberedReleaseKey(releaseId: string | null | undefined): string | undefined {
  const id = releaseId?.trim()
  return id ? releaseKeyCache[id] : undefined
}

function normalizeScopeKey(scope: string | null | undefined): string {
  const key = scope?.trim()
  return key ? key : 'ALL'
}

function normalizeCandidateQuery(query: ReleaseCandidateQuery): Record<string, string> {
  const normalized: Record<string, string> = {}
  const keys = (Object.keys(query) as (keyof ReleaseCandidateQuery)[]).sort((left, right) =>
    left.localeCompare(right),
  )
  for (const key of keys) {
    const raw = query[key]
    if (typeof raw !== 'string') {
      continue
    }
    const trimmed = raw.trim()
    if (trimmed) {
      normalized[key] = trimmed
    }
  }
  return normalized
}

function normalizeIterationListQuery(
  query: JointIterationListQuery,
): Record<string, string | number | readonly string[]> {
  const normalized: Record<string, string | number | readonly string[]> = {}
  const keys = (Object.keys(query) as (keyof JointIterationListQuery)[]).sort((left, right) =>
    left.localeCompare(right),
  )
  for (const key of keys) {
    const value = query[key]
    if (value === undefined || value === null || value === '') {
      continue
    }
    if (Array.isArray(value)) {
      const cleaned = [...new Set(value.map((entry) => String(entry).trim()).filter(Boolean))].sort(
        (left, right) => left.localeCompare(right),
      )
      if (cleaned.length > 0) {
        normalized[key] = cleaned
      }
      continue
    }
    if (typeof value === 'string') {
      const trimmed = value.trim()
      if (trimmed) {
        normalized[key] = trimmed
      }
      continue
    }
    if (typeof value === 'number' && Number.isFinite(value)) {
      normalized[key] = value
    }
  }
  return normalized
}

function normalizeQueueQuery(query: PublishQueueQuery): Record<string, string> {
  const baseRef = query.baseRef?.trim()
  return baseRef ? { baseRef } : {}
}

export const releaseKeys = {
  /** 项目级联合迭代发布缓存根前缀：任意写操作后可按项目整组失效。 */
  all: (projectKey: string) => ['projects', normalizeScopeKey(projectKey), 'releases'] as const,

  branches: (projectKey: string, keyword?: string) =>
    [...releaseKeys.all(projectKey), 'branches', keyword?.trim() || ''] as const,

  /** 待集成候选池列表缓存键。 */
  candidatesRoot: (projectKey: string) =>
    [...releaseKeys.all(projectKey), 'candidates'] as const,
  candidates: (projectKey: string, query: ReleaseCandidateQuery = {}) =>
    [...releaseKeys.candidatesRoot(projectKey), normalizeCandidateQuery(query)] as const,

  /** 联合迭代集列表缓存键。 */
  listRoot: (projectKey: string) => [...releaseKeys.all(projectKey), 'list'] as const,
  list: (projectKey: string, query: JointIterationListQuery = {}) =>
    [...releaseKeys.listRoot(projectKey), normalizeIterationListQuery(query)] as const,

  /** 联合迭代集详情（含版本切换维度）。 */
  detailRoot: (projectKey: string, releaseId: string) =>
    [...releaseKeys.all(projectKey), 'detail', normalizeScopeKey(releaseId)] as const,
  detail: (projectKey: string, releaseId: string, revision?: number | null) =>
    typeof revision === 'number' && Number.isFinite(revision)
      ? ([...releaseKeys.detailRoot(projectKey, releaseId), { revision }] as const)
      : ([...releaseKeys.detailRoot(projectKey, releaseId), { revision: 'current' }] as const),

  /** 串行发布队列缓存键。 */
  queueRoot: (projectKey: string) => [...releaseKeys.all(projectKey), 'queue'] as const,
  queue: (projectKey: string, query: PublishQueueQuery = {}) =>
    [...releaseKeys.queueRoot(projectKey), normalizeQueueQuery(query)] as const,

  /** 项目发布策略缓存键。 */
  policy: (projectKey: string) => [...releaseKeys.all(projectKey), 'policy'] as const,

  /** 工作项详情「交付与发布」摘要缓存键。 */
  workItemSummary: (itemKey: string) =>
    ['work-items', normalizeScopeKey(itemKey), 'release-summary'] as const,
}
