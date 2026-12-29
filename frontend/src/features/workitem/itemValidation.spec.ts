// SPDX-License-Identifier: MIT
import { describe, expect, it } from 'vitest'
import {
  ITEM_ESTIMATE_MAX,
  ITEM_LABEL_MAX_COUNT,
  ITEM_LABEL_MAX_LENGTH,
  ITEM_TITLE_MAX_LENGTH,
  normalizeLabels,
  validateEstimateHours,
  validateItemDates,
  validateItemForm,
  validateItemTitle,
  validateLabels,
} from './itemValidation'

describe('validateItemTitle', () => {
  it('空标题与纯空白不合法', () => {
    expect(validateItemTitle('')).not.toBeNull()
    expect(validateItemTitle('   ')).not.toBeNull()
    expect(validateItemTitle(null)).not.toBeNull()
  })

  it('1–256 字符合法，257 字符不合法', () => {
    expect(validateItemTitle('a')).toBeNull()
    expect(validateItemTitle('a'.repeat(ITEM_TITLE_MAX_LENGTH))).toBeNull()
    expect(validateItemTitle('a'.repeat(ITEM_TITLE_MAX_LENGTH + 1))).not.toBeNull()
  })
})

describe('validateItemDates', () => {
  it('截止日早于开始日不合法', () => {
    expect(validateItemDates('2026-12-08', '2026-12-07')).not.toBeNull()
  })

  it('同日、晚于或任一为空合法', () => {
    expect(validateItemDates('2026-12-07', '2026-12-07')).toBeNull()
    expect(validateItemDates('2026-12-07', '2026-12-08')).toBeNull()
    expect(validateItemDates('2026-12-07', null)).toBeNull()
    expect(validateItemDates(null, '2026-12-07')).toBeNull()
  })
})

describe('validateEstimateHours', () => {
  it('0–9999.99 合法', () => {
    expect(validateEstimateHours(0)).toBeNull()
    expect(validateEstimateHours(ITEM_ESTIMATE_MAX)).toBeNull()
    expect(validateEstimateHours(null)).toBeNull()
    expect(validateEstimateHours(undefined)).toBeNull()
  })

  it('负数、超上限、NaN 不合法', () => {
    expect(validateEstimateHours(-0.01)).not.toBeNull()
    expect(validateEstimateHours(10_000)).not.toBeNull()
    expect(validateEstimateHours(Number.NaN)).not.toBeNull()
  })
})

describe('normalizeLabels', () => {
  it('去空白、去空值、去重且保留首次出现顺序', () => {
    expect(normalizeLabels([' 后端 ', '', '支付', '后端', '  '])).toEqual(['后端', '支付'])
  })

  it('空输入返回空数组', () => {
    expect(normalizeLabels(null)).toEqual([])
    expect(normalizeLabels(undefined)).toEqual([])
    expect(normalizeLabels([])).toEqual([])
  })
})

describe('validateLabels', () => {
  it('与后端一致：单个标签 ≤32 字、去重后 ≤10 个', () => {
    expect(validateLabels([])).toBeNull()
    expect(validateLabels(['后端', '支付'])).toBeNull()
    expect(validateLabels(['a'.repeat(ITEM_LABEL_MAX_LENGTH)])).toBeNull()
    expect(validateLabels(['a'.repeat(ITEM_LABEL_MAX_LENGTH + 1)])).not.toBeNull()
    expect(
      validateLabels(
        Array.from({ length: ITEM_LABEL_MAX_COUNT + 1 }, (_, index) => `label-${index}`),
      ),
    ).not.toBeNull()
    // 重复标签去重后不超限。
    expect(
      validateLabels(Array.from({ length: ITEM_LABEL_MAX_COUNT + 1 }, () => '重复')),
    ).toBeNull()
  })
})

describe('validateItemForm', () => {
  const base = {
    type: 'TASK' as const,
    title: '实现回调幂等',
    startDate: '2026-12-07',
    dueDate: '2026-12-08',
    estimateHours: 8,
    severity: null,
  }

  it('Bug 必填严重程度，非 Bug 不校验', () => {
    expect(validateItemForm({ ...base, type: 'BUG' }).severity).toBeTruthy()
    expect(validateItemForm({ ...base, type: 'BUG', severity: 'major' }).severity).toBeUndefined()
    expect(validateItemForm({ ...base, type: 'TASK' }).severity).toBeUndefined()
  })

  it('聚合标题、日期与工时错误', () => {
    const errors = validateItemForm({
      type: 'BUG',
      title: '  ',
      startDate: '2026-12-08',
      dueDate: '2026-12-07',
      estimateHours: 10_000,
      severity: null,
    })
    expect(errors).toEqual({
      title: expect.any(String),
      dueDate: expect.any(String),
      estimateHours: expect.any(String),
      severity: expect.any(String),
    })
  })

  it('合法输入没有任何错误', () => {
    expect(validateItemForm({ ...base, type: 'REQUIREMENT' })).toEqual({})
  })
})
