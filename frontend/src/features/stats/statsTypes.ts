// SPDX-License-Identifier: MIT
/** 统计页组件间的只读视图类型（不放业务逻辑）。 */

export interface KpiCardItem {
  key: string
  label: string
  value: string
  unit?: string
  sub?: string
  /** 口径 tooltip（UI 说明 §8）。 */
  tooltip?: string
  /** danger 用于逾期计数。 */
  tone?: 'default' | 'danger'
  /** KPI 右下角迷你折线的 SVG points。 */
  spark?: string
  /** 迷你折线颜色，默认 --chart-1。 */
  sparkColor?: string
}