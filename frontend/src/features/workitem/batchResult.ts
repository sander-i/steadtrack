// SPDX-License-Identifier: MIT
/**
 * 批量操作结果汇总（FR-ITEM-08 / UI 说明 §6.4）。
 */
import { BATCH_LIMIT, type BatchResult } from '@/api/workitems'

export interface BatchResultRow {
  itemKey: string
  title: string
  ok: boolean
  code?: number
  message?: string
}

export interface BatchSummary {
  successCount: number
  failedCount: number
  total: number
  rows: BatchResultRow[]
}

/** 超出上限时只处理前 100 项（确认弹窗与批量条共用）。 */
export function limitBatchKeys(
  itemKeys: readonly string[],
  limit = BATCH_LIMIT,
): { keys: string[]; truncated: number } {
  return {
    keys: itemKeys.slice(0, limit),
    truncated: Math.max(0, itemKeys.length - limit),
  }
}

export function summarizeBatchResult(
  result: BatchResult,
  titles: Readonly<Record<string, string>> = {},
): BatchSummary {
  const rows: BatchResultRow[] = [
    ...result.success.map((entry) => ({
      itemKey: entry.itemKey,
      title: titles[entry.itemKey] ?? '',
      ok: true,
    })),
    ...result.failed.map((entry) => ({
      itemKey: entry.itemKey,
      title: titles[entry.itemKey] ?? '',
      ok: false,
      code: entry.code,
      message: entry.message,
    })),
  ]
  return {
    successCount: result.success.length,
    failedCount: result.failed.length,
    total: rows.length,
    rows,
  }
}