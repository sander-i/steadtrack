// SPDX-License-Identifier: MIT
/**
 * 统计报表 API（P5 / FR-STAT-01~08）。
 *
 * - 接口前缀 `/api/v1`；`project` 可选，未指定时表示聚合全部进行中项目。
 * - 每个响应都带 `calcVersion`，前端在口径说明区展示。
 * - 统计值可能缺失（例如无样本的周期），统一用 `null` 表达，由展示层显示「—」。
 */
import { request } from '@/api/client'
import type { VerificationStatsResponse, WorkItemType } from '@/api/workitems'

/** 按工作项类型分组的计数（后端保证三类，缺失时按 0 处理）。 */
export type StatsByType = Partial<Record<WorkItemType, number>>

export interface StatsRangeParams {
  /** null / undefined 表示全部进行中项目（请求中不发送 project 参数）。 */
  projectKey?: string | null
  from: string
  to: string
}

export interface StatsAnnualParams {
  projectKey?: string | null
  year: number
}

export interface StatsProjectParams {
  projectKey?: string | null
}

export interface MonthlyStatsPoint {
  /** `YYYY-MM`（Asia/Shanghai）。 */
  month: string
  /** 当月完成次数，按类型拆分。 */
  byType: StatsByType
  newCnt: number
  /** 完成次数（重开后再完成计两次）。 */
  doneCnt: number
  /** 去重完成工作项数（完成率分子）。 */
  doneItemCnt: number
  /** 期初未完成数（上月最后一日 todo/doing）。 */
  openingCnt: number
  /** 0..1；分母为 0 时为 null。 */
  doneRate: number | null
  reopenCnt: number
  canceledCnt: number
  avgCycleHours: number | null
  medianCycleHours: number | null
  overdueCnt: number
}

export interface MonthlyStatsResponse {
  projectKey: string | null
  from: string
  to: string
  calcVersion: number
  months: MonthlyStatsPoint[]
  totals: {
    newCnt: number
    doneCnt: number
    doneItemCnt: number
  }
}

export interface AnnualStatsYear {
  year: number
  newCnt: number
  doneCnt: number
  doneByType: StatsByType
}

export interface AnnualStatsResponse {
  projectKey: string | null
  year: number
  calcVersion: number
  /** 最近 5 年，升序。 */
  years: AnnualStatsYear[]
  totals: {
    year: number
    newCnt: number
    doneCnt: number
    doneItemCnt: number
    doneRate: number | null
  }
}

export interface CycleTypeStats {
  type: WorkItemType
  medianHours: number | null
  p90Hours: number | null
  count: number
}

export interface CycleStatsResponse {
  projectKey: string | null
  from: string
  to: string
  calcVersion: number
  types: CycleTypeStats[]
  overall: {
    medianHours: number | null
    p90Hours: number | null
    count: number
  }
  reopens: {
    count: number
    rate: number | null
    redone: number
  }
}

export interface OverdueByType {
  type: WorkItemType
  count: number
}

export interface OverdueByProject {
  projectKey: string
  projectName: string
  count: number
  openTotal: number
  rate: number | null
}

export interface OverdueStatsResponse {
  projectKey: string | null
  calcVersion: number
  count: number
  openTotal: number
  rate: number | null
  avgDays: number | null
  byType: OverdueByType[]
  byProject: OverdueByProject[]
}

export interface WorklogStatsParams {
  projectKey?: string | null
  year: number
}

export interface WorklogMonthStats {
  /** `YYYY-MM`。 */
  month: string
  hours: number
  worklogCount: number
  itemCount: number
  userCount: number
}

export interface WorklogUserStats {
  userId: number
  userName: string
  hours: number
  worklogCount: number
  itemCount: number
  /** 占总工时比例 0..1；总工时为 0 时为 null。 */
  share: number | null
}

export interface WorklogProjectStats {
  projectKey: string
  projectName: string
  hours: number
  worklogCount: number
  itemCount: number
  userCount: number
  share: number | null
}

export interface WorklogStatsResponse {
  projectKey: string | null
  year: number
  calcVersion: number
  totals: {
    totalHours: number
    worklogCount: number
    itemCount: number
    userCount: number
    estimatedItemCount: number
    estimateHours: number
    /** 实际 - 预估；无已估工作项时为 null。 */
    estimateVarianceHours: number | null
    estimateVarianceRate: number | null
  }
  /** 固定 12 个月，无记录补 0。 */
  months: WorklogMonthStats[]
  byUser: WorklogUserStats[]
  byProject: WorklogProjectStats[]
}

export interface StatsRebuildPayload {
  /** 省略时重建全部进行中项目。 */
  projectKey?: string
}

export interface StatsRebuildProjectResult {
  projectKey: string
  projectName: string
  intervalRows: number
  durationMs: number
  status: string
}

export interface StatsRebuildResponse {
  calcVersion: number
  projects: StatsRebuildProjectResult[]
}

/** 未指定项目时不发送 project，避免后端把 `project=null` 当作筛选值。 */
function projectParam(projectKey: string | null | undefined): Record<string, string> {
  return projectKey ? { project: projectKey } : {}
}

export function fetchMonthlyStats(params: StatsRangeParams): Promise<MonthlyStatsResponse> {
  return request<MonthlyStatsResponse>({
    url: '/stats/monthly',
    method: 'GET',
    params: {
      ...projectParam(params.projectKey),
      from: params.from,
      to: params.to,
    },
  }).then((res) => res.data)
}

export function fetchAnnualStats(params: StatsAnnualParams): Promise<AnnualStatsResponse> {
  return request<AnnualStatsResponse>({
    url: '/stats/annual',
    method: 'GET',
    params: {
      ...projectParam(params.projectKey),
      year: params.year,
    },
  }).then((res) => res.data)
}

export function fetchCycleStats(params: StatsRangeParams): Promise<CycleStatsResponse> {
  return request<CycleStatsResponse>({
    url: '/stats/cycle',
    method: 'GET',
    params: {
      ...projectParam(params.projectKey),
      from: params.from,
      to: params.to,
    },
  }).then((res) => res.data)
}

export function fetchOverdueStats(params: StatsProjectParams): Promise<OverdueStatsResponse> {
  return request<OverdueStatsResponse>({
    url: '/stats/overdue',
    method: 'GET',
    params: projectParam(params.projectKey),
  }).then((res) => res.data)
}

/** 工时统计（STEADTRACK-25）：按自然年实时汇总工时登记，含成员/项目分布与预估对比。 */
export function fetchWorklogStats(params: WorklogStatsParams): Promise<WorklogStatsResponse> {
  return request<WorklogStatsResponse>({
    url: '/stats/worklogs',
    method: 'GET',
    params: {
      ...projectParam(params.projectKey),
      year: params.year,
    },
  }).then((res) => res.data)
}

/** BUG 验收统计（STEADTRACK-20）：通过率与平均验收时长，按提交时间区间过滤。 */
export function fetchVerificationStats(
  projectKey: string,
  params: { from?: string; to?: string } = {},
): Promise<VerificationStatsResponse> {
  return request<VerificationStatsResponse>({
    url: `/projects/${encodeURIComponent(projectKey)}/verification-stats`,
    method: 'GET',
    params,
  }).then((res) => res.data)
}

/**
 * 手动重建是同步接口：后端逐项目重建完成后才响应，项目上千时远超实例默认的 15s。
 * 单独放宽超时；409/5020 与超时由调用方用 `silentError` 接管，避免误报「网络异常」。
 */
const STATS_REBUILD_TIMEOUT_MS = 600_000

/** 系统管理员手动重建；锁占用由后端返回 409/5020，提示文案由调用方选择。 */
export function rebuildStats(payload: StatsRebuildPayload = {}): Promise<StatsRebuildResponse> {
  return request<StatsRebuildResponse>({
    url: '/admin/stats/rebuild',
    method: 'POST',
    data: payload,
    timeout: STATS_REBUILD_TIMEOUT_MS,
    silentError: true,
  }).then((res) => res.data)
}