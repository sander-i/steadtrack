// SPDX-License-Identifier: MIT
/**
 * 工时表单校验（M3-2 / 设计 §4.4，与后端 WorklogService 对齐）。
 *
 * - 日期必填，且不能晚于今天（Asia/Shanghai）；
 * - 小时必填，0 < x ≤ 24，最多 2 位小数；
 * - 备注可空，≤512。
 *
 * 纯函数，供 WorklogDialog 与 Vitest 直接复用。
 */
export const WORKLOG_MAX_HOURS = 24
export const WORKLOG_NOTE_MAX_LENGTH = 512
export const WORKLOG_HOURS_PRECISION = 2

/** 按 Asia/Shanghai 取「今天」的 YYYY-MM-DD。 */
export function todayInShanghai(now: Date = new Date()): string {
  const parts = new Intl.DateTimeFormat('en-CA', {
    timeZone: 'Asia/Shanghai',
    year: 'numeric',
    month: '2-digit',
    day: '2-digit',
  }).formatToParts(now)
  const record = Object.fromEntries(parts.map((part) => [part.type, part.value]))
  return `${record.year}-${record.month}-${record.day}`
}

/** 日期校验：必填，且不得晚于今天；返回错误文案或 null。 */
export function validateWorklogDate(
  value: string | null | undefined,
  now: Date = new Date(),
): string | null {
  if (!value) {
    return '请选择工时日期'
  }
  if (value > todayInShanghai(now)) {
    return '工时日期不能晚于今天'
  }
  return null
}

/** 小时校验：必填，0 < x ≤ 24，最多 2 位小数；返回错误文案或 null。 */
export function validateWorklogHours(value: number | null | undefined): string | null {
  if (value === null || value === undefined || Number.isNaN(value)) {
    return '请输入工时小时数'
  }
  if (value <= 0 || value > WORKLOG_MAX_HOURS) {
    return `工时需大于 0 且不超过 ${WORKLOG_MAX_HOURS} 小时`
  }
  const factor = 10 ** WORKLOG_HOURS_PRECISION
  if (Math.abs(Math.round(value * factor) - value * factor) > 1e-9) {
    return `工时最多 ${WORKLOG_HOURS_PRECISION} 位小数`
  }
  return null
}

/** 备注校验：可空，≤512。 */
export function validateWorklogNote(value: string | null | undefined): string | null {
  if ((value ?? '').length > WORKLOG_NOTE_MAX_LENGTH) {
    return `备注最多 ${WORKLOG_NOTE_MAX_LENGTH} 个字符`
  }
  return null
}
