// SPDX-License-Identifier: MIT
/**
 * 项目域展示格式化（UI 说明 §7.4）。
 *
 * 时间统一按 Asia/Shanghai 展示；缺失的统计值显示「—」而不是 0。
 */

const COUNT_FORMATTER = new Intl.NumberFormat('zh-CN')

function dateParts(value: string | null | undefined): Record<string, string> | null {
  if (!value) {
    return null
  }
  const date = new Date(value)
  if (Number.isNaN(date.getTime())) {
    return null
  }
  const parts = new Intl.DateTimeFormat('en-CA', {
    timeZone: 'Asia/Shanghai',
    year: 'numeric',
    month: '2-digit',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
    hour12: false,
  }).formatToParts(date)
  return Object.fromEntries(parts.map((part) => [part.type, part.value]))
}

/** 计数：千分位；≥ 10000 用「万」，保留 1 位小数。 */
export function formatCount(value: number | null | undefined): string {
  if (value === null || value === undefined) {
    return '—'
  }
  if (value >= 10_000) {
    return `${(value / 10_000).toFixed(1)} 万`
  }
  return COUNT_FORMATTER.format(value)
}

/** 完成率：一位小数；工作项总数缺失或为 0 时显示「—」。 */
export function formatCompletionRate(
  done: number | null | undefined,
  total: number | null | undefined,
): string {
  if (done === null || done === undefined || total === null || total === undefined || total <= 0) {
    return '—'
  }
  const rate = Math.min(100, Math.max(0, (done / total) * 100))
  return `${rate.toFixed(1)}%`
}

/** 日期时间：`YYYY-MM-DD HH:mm`（Asia/Shanghai）。 */
export function formatDateTime(value: string | null | undefined): string {
  const parts = dateParts(value)
  if (!parts) {
    return '—'
  }
  return `${parts.year ?? ''}-${parts.month ?? ''}-${parts.day ?? ''} ${parts.hour ?? ''}:${parts.minute ?? ''}`
}

/** 日期：当年 `M月D日`，跨年 `YYYY-MM-DD`（Asia/Shanghai）。 */
export function formatDate(value: string | null | undefined): string {
  const parts = dateParts(value)
  if (!parts) {
    return '—'
  }
  const nowParts = dateParts(new Date().toISOString())
  if (nowParts && parts.year === nowParts.year) {
    return `${Number(parts.month ?? 0)}月${Number(parts.day ?? 0)}日`
  }
  return `${parts.year ?? ''}-${parts.month ?? ''}-${parts.day ?? ''}`
}

/** 取名称首字作为头像降级文案。 */
export function initialOf(value: string | null | undefined): string {
  const text = (value ?? '').trim()
  return text.slice(0, 1) || '?'
}

const DEFAULT_PROJECT_GRADIENT = 'linear-gradient(145deg, #7B6BF2, #5442C8)'

const PROJECT_KEY_GRADIENTS: ReadonlyArray<string> = [
  DEFAULT_PROJECT_GRADIENT,
  'linear-gradient(145deg, #4B8CF5, #2962C7)',
  'linear-gradient(145deg, #21A68D, #0D7A67)',
  'linear-gradient(145deg, #E38B37, #BE631B)',
  'linear-gradient(145deg, #D95E8B, #AC3A66)',
  'linear-gradient(145deg, #5A96C8, #356B9A)',
]

/** 根据项目 key 稳定映射柔和双色渐变，便于在列表与概览中快速辨识项目。 */
export function projectKeyGradient(key: string | null | undefined): string {
  const text = (key ?? '').trim().toUpperCase()
  if (!text) {
    return DEFAULT_PROJECT_GRADIENT
  }
  let hash = 0
  for (let i = 0; i < text.length; i += 1) {
    hash = (hash * 31 + text.charCodeAt(i)) >>> 0
  }
  return PROJECT_KEY_GRADIENTS[hash % PROJECT_KEY_GRADIENTS.length] ?? DEFAULT_PROJECT_GRADIENT
}
