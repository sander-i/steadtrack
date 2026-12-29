// SPDX-License-Identifier: MIT
/**
 * 工作项表单校验（与 P3 后端约束对齐）。
 *
 * - 标题 1..256，去首尾空白后不得为空；
 * - 截止日期不得早于开始日期（两者都可单独留空）；
 * - 预估工时 0..9999.99；
 * - Bug 必填 severity；非 Bug 不校验该字段。
 */
import type { WorkItemSeverity, WorkItemType } from '@/api/workitems'

export const ITEM_TITLE_MIN_LENGTH = 1
export const ITEM_TITLE_MAX_LENGTH = 256
export const ITEM_ESTIMATE_MIN = 0
export const ITEM_ESTIMATE_MAX = 9999.99
export const ITEM_LABEL_MAX_LENGTH = 32
export const ITEM_LABEL_MAX_COUNT = 10

export interface ItemFormValidationInput {
  type: WorkItemType
  title: string
  startDate?: string | null
  dueDate?: string | null
  estimateHours?: number | null
  severity?: WorkItemSeverity | null
  labels?: readonly string[] | null
}

export interface ItemFormValidationErrors {
  title?: string
  dueDate?: string
  estimateHours?: string
  severity?: string
  labels?: string
}

export function validateItemTitle(value: string | null | undefined): string | null {
  const title = (value ?? '').trim()
  if (title.length < ITEM_TITLE_MIN_LENGTH) {
    return '请输入标题'
  }
  if (title.length > ITEM_TITLE_MAX_LENGTH) {
    return `标题最多 ${ITEM_TITLE_MAX_LENGTH} 个字符`
  }
  return null
}

/** 日期比较使用 YYYY-MM-DD 字典序，避免时区偏移。 */
export function validateItemDates(
  startDate: string | null | undefined,
  dueDate: string | null | undefined,
): string | null {
  if (!startDate || !dueDate) {
    return null
  }
  if (dueDate < startDate) {
    return '截止日期不能早于开始日期'
  }
  return null
}

export function validateEstimateHours(value: number | null | undefined): string | null {
  if (value === null || value === undefined) {
    return null
  }
  if (Number.isNaN(value) || value < ITEM_ESTIMATE_MIN || value > ITEM_ESTIMATE_MAX) {
    return `预估工时需在 ${ITEM_ESTIMATE_MIN}–${ITEM_ESTIMATE_MAX} 之间`
  }
  return null
}

/** 标签去首尾空白、去空值、去重（保留首次出现顺序）。 */
export function normalizeLabels(labels: readonly string[] | null | undefined): string[] {
  const seen = new Set<string>()
  const normalized: string[] = []
  for (const raw of labels ?? []) {
    const label = raw.trim()
    if (!label || seen.has(label)) {
      continue
    }
    seen.add(label)
    normalized.push(label)
  }
  return normalized
}

/** 与后端一致：单个标签 ≤32 字，去重后 ≤10 个。 */
export function validateLabels(labels: readonly string[] | null | undefined): string | null {
  const normalized = normalizeLabels(labels)
  if (normalized.length > ITEM_LABEL_MAX_COUNT) {
    return `标签最多 ${ITEM_LABEL_MAX_COUNT} 个`
  }
  if (normalized.some((label) => label.length > ITEM_LABEL_MAX_LENGTH)) {
    return `单个标签最多 ${ITEM_LABEL_MAX_LENGTH} 个字符`
  }
  return null
}

export function validateItemForm(input: ItemFormValidationInput): ItemFormValidationErrors {
  const errors: ItemFormValidationErrors = {}

  const titleError = validateItemTitle(input.title)
  if (titleError) {
    errors.title = titleError
  }

  const dateError = validateItemDates(input.startDate, input.dueDate)
  if (dateError) {
    errors.dueDate = dateError
  }

  const estimateError = validateEstimateHours(input.estimateHours)
  if (estimateError) {
    errors.estimateHours = estimateError
  }

  const labelsError = validateLabels(input.labels)
  if (labelsError) {
    errors.labels = labelsError
  }

  if (input.type === 'BUG' && !input.severity) {
    errors.severity = 'Bug 必须选择严重程度'
  }

  return errors
}
