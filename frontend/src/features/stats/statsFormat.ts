// SPDX-License-Identifier: MIT
/**
 * 统计展示格式化与 KPI 推导（UI 说明 §7.4 / §8）。
 *
 * 缺失值统一显示「—」；比率入参为 0..1，展示时乘 100。
 */
import type {
  AnnualStatsResponse,
  CycleStatsResponse,
  OverdueStatsResponse,
} from '@/api/stats'

const COUNT_FORMATTER = new Intl.NumberFormat('zh-CN')

/** 计数：千分位；≥ 10000 用「万」；缺失显示「—」。 */
export function formatStatCount(value: number | null | undefined): string {
  if (value === null || value === undefined || !Number.isFinite(value)) {
    return '—'
  }
  if (Math.abs(value) >= 10_000) {
    const scaled = (value / 10_000).toFixed(1).replace(/\.0$/, '')
    return `${scaled} 万`
  }
  return COUNT_FORMATTER.format(value)
}

/** 比率（0..1）→ 百分比；null 显示「—」。 */
export function formatPercent(rate: number | null | undefined, digits = 1): string {
  if (rate === null || rate === undefined || !Number.isFinite(rate)) {
    return '—'
  }
  return `${(rate * 100).toFixed(digits)}%`
}

/** 已是百分数（0..100）→ 带 % 文本；null 显示「—」。 */
export function formatPercentPoints(value: number | null | undefined, digits = 1): string {
  if (value === null || value === undefined || !Number.isFinite(value)) {
    return '—'
  }
  return `${value.toFixed(digits)}%`
}

/** 去掉小数末尾多余的 0：`7.0` → `7`，`1.5` → `1.5`。 */
function trimFixed(value: number, digits = 1): string {
  return value
    .toFixed(digits)
    .replace(/\.0+$/, '')
    .replace(/(\.\d*?)0+$/, '$1')
    .replace(/\.$/, '')
}

export interface DurationParts {
  value: string
  unit: string
}

/**
 * 小时数 → 天 / 小时（≥ 24 小时换算为天）。
 * 例：36.5 → 1.5 天；168 → 7 天；22 → 22 小时；null → —。
 */
export function durationParts(hours: number | null | undefined): DurationParts {
  if (hours === null || hours === undefined || !Number.isFinite(hours)) {
    return { value: '—', unit: '' }
  }
  const safeHours = Math.max(0, hours)
  if (safeHours >= 24) {
    return { value: trimFixed(safeHours / 24), unit: '天' }
  }
  return { value: trimFixed(safeHours), unit: '小时' }
}

/** 小时数 → `1.5 天` / `22 小时`；缺失显示「—」。 */
export function formatDuration(hours: number | null | undefined): string {
  const parts = durationParts(hours)
  return parts.unit ? `${parts.value} ${parts.unit}` : parts.value
}

/** 原样小时数（最多 2 位小数，不换算为天）：`8.75 小时`；缺失显示「—」。 */
export function formatHours(hours: number | null | undefined): string {
  if (hours === null || hours === undefined || !Number.isFinite(hours)) {
    return '—'
  }
  return `${trimFixed(Math.max(0, hours), 2)} 小时`
}

/** 完成率（0..100）：分子分母缺失或分母 ≤ 0 时返回 null。 */
export function calcRatePercent(
  done: number | null | undefined,
  total: number | null | undefined,
): number | null {
  if (
    done === null ||
    done === undefined ||
    total === null ||
    total === undefined ||
    !Number.isFinite(done) ||
    !Number.isFinite(total) ||
    total <= 0
  ) {
    return null
  }
  return Math.min(100, Math.max(0, (done / total) * 100))
}

/** 完成率文本：分子分母缺失或分母为 0 时显示「—」。 */
export function formatRatePercent(
  done: number | null | undefined,
  total: number | null | undefined,
): string {
  return formatPercentPoints(calcRatePercent(done, total))
}

/** `2026-01` → `1月`；格式异常时原样返回。 */
export function formatMonthLabel(month: string | null | undefined): string {
  if (!month) {
    return '—'
  }
  const match = /^\d{4}-(\d{2})$/.exec(month)
  return match ? `${Number(match[1])}月` : month
}

export interface StatsKpis {
  doneCnt: number | null
  newCnt: number | null
  doneRate: number | null
  medianCycleHours: number | null
  overdueCount: number | null
  overdueRate: number | null
  overdueOpenTotal: number | null
}

/** 从年度 / 周期 / 逾期响应推导 5 个 KPI；任一响应缺失时对应值为 null。 */
export function deriveKpis(
  annual: AnnualStatsResponse | null | undefined,
  cycle: CycleStatsResponse | null | undefined,
  overdue: OverdueStatsResponse | null | undefined,
): StatsKpis {
  return {
    doneCnt: annual?.totals.doneCnt ?? null,
    newCnt: annual?.totals.newCnt ?? null,
    doneRate: annual?.totals.doneRate ?? null,
    medianCycleHours: cycle?.overall.medianHours ?? null,
    overdueCount: overdue?.count ?? null,
    overdueRate: overdue?.rate ?? null,
    overdueOpenTotal: overdue?.openTotal ?? null,
  }
}