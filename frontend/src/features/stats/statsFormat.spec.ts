// SPDX-License-Identifier: MIT
import { describe, expect, it } from 'vitest'
import type { AnnualStatsResponse, CycleStatsResponse, OverdueStatsResponse } from '@/api/stats'
import {
  calcRatePercent,
  deriveKpis,
  durationParts,
  formatDuration,
  formatHours,
  formatMonthLabel,
  formatPercent,
  formatPercentPoints,
  formatRatePercent,
  formatStatCount,
} from './statsFormat'

const annual: AnnualStatsResponse = {
  projectKey: 'PAY',
  year: 2026,
  calcVersion: 1,
  years: [],
  totals: { year: 2026, newCnt: 256, doneCnt: 182, doneItemCnt: 176, doneRate: 0.569 },
}

const cycle: CycleStatsResponse = {
  projectKey: 'PAY',
  from: '2026-01',
  to: '2026-12',
  calcVersion: 1,
  types: [],
  overall: { medianHours: 36, p90Hours: 96, count: 308 },
  reopens: { count: 14, rate: 0.0769, redone: 11 },
}

const overdue: OverdueStatsResponse = {
  projectKey: null,
  calcVersion: 1,
  count: 17,
  openTotal: 138,
  rate: 0.1232,
  avgDays: 4.6,
  byType: [],
  byProject: [],
}

describe('statsFormat 数字与百分比', () => {
  it('计数缺失显示「—」，大数用万', () => {
    expect(formatStatCount(1234)).toBe('1,234')
    expect(formatStatCount(12_345)).toBe('1.2 万')
    expect(formatStatCount(null)).toBe('—')
    expect(formatStatCount(Number.NaN)).toBe('—')
  })

  it('0..1 比率与百分数格式化', () => {
    expect(formatPercent(0.4688)).toBe('46.9%')
    expect(formatPercent(0)).toBe('0.0%')
    expect(formatPercent(null)).toBe('—')
    expect(formatPercentPoints(67.1875)).toBe('67.2%')
    expect(formatPercentPoints(null)).toBe('—')
  })

  it('完成率计算：分母为 0 / 缺失返回 null，结果限制在 0..100', () => {
    expect(calcRatePercent(86, 128)).toBeCloseTo(67.1875)
    expect(calcRatePercent(5, 0)).toBeNull()
    expect(calcRatePercent(null, 10)).toBeNull()
    expect(calcRatePercent(120, 100)).toBe(100)
    expect(calcRatePercent(-1, 100)).toBe(0)
    expect(formatRatePercent(86, 128)).toBe('67.2%')
    expect(formatRatePercent(1, 0)).toBe('—')
  })
})

describe('statsFormat 小时 → 天 / 小时', () => {
  it('≥ 24 小时换算为天并去掉多余小数 0', () => {
    expect(durationParts(36.5)).toEqual({ value: '1.5', unit: '天' })
    expect(durationParts(168)).toEqual({ value: '7', unit: '天' })
    expect(durationParts(24)).toEqual({ value: '1', unit: '天' })
    expect(formatDuration(36.5)).toBe('1.5 天')
  })

  it('不足 24 小时保留小时，缺失显示「—」', () => {
    expect(durationParts(22)).toEqual({ value: '22', unit: '小时' })
    expect(durationParts(0)).toEqual({ value: '0', unit: '小时' })
    expect(durationParts(null)).toEqual({ value: '—', unit: '' })
    expect(formatDuration(null)).toBe('—')
  })

  it('工时原样小时数最多两位小数，不换算为天', () => {
    expect(formatHours(8.75)).toBe('8.75 小时')
    expect(formatHours(30)).toBe('30 小时')
    expect(formatHours(0)).toBe('0 小时')
    expect(formatHours(-2)).toBe('0 小时')
    expect(formatHours(null)).toBe('—')
    expect(formatHours(Number.NaN)).toBe('—')
  })
})

describe('statsFormat 月份与 KPI', () => {
  it('月份标签取 1 月起的中文月', () => {
    expect(formatMonthLabel('2026-01')).toBe('1月')
    expect(formatMonthLabel('2026-12')).toBe('12月')
    expect(formatMonthLabel('')).toBe('—')
  })

  it('从年度 / 周期 / 逾期响应推导 KPI', () => {
    expect(deriveKpis(annual, cycle, overdue)).toEqual({
      doneCnt: 182,
      newCnt: 256,
      doneRate: 0.569,
      medianCycleHours: 36,
      overdueCount: 17,
      overdueRate: 0.1232,
      overdueOpenTotal: 138,
    })
  })

  it('响应缺失时 KPI 为 null，不伪造 0', () => {
    expect(deriveKpis(null, null, null)).toEqual({
      doneCnt: null,
      newCnt: null,
      doneRate: null,
      medianCycleHours: null,
      overdueCount: null,
      overdueRate: null,
      overdueOpenTotal: null,
    })
    const emptyRate: AnnualStatsResponse = {
      ...annual,
      totals: { ...annual.totals, doneRate: null },
    }
    expect(deriveKpis(emptyRate, undefined, undefined).doneRate).toBeNull()
  })
})