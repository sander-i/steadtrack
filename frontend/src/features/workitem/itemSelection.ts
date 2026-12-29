// SPDX-License-Identifier: MIT
/**
 * 工作项勾选状态维护（供窄屏卡片视图使用）。
 *
 * 宽屏表格的跨页选择由 Element Plus 的 `reserve-selection` 负责；卡片视图与
 * 表格共用同一份 `selectedRows`。这里只做纯数组操作，便于 Vitest 直接覆盖。
 */
import type { WorkItemResponse } from '@/api/workitems'

/** 勾选 / 取消勾选一行，返回新数组，不修改入参；重复勾选不会产生重复项。 */
export function setRowSelected(
  rows: readonly WorkItemResponse[],
  row: WorkItemResponse,
  selected: boolean,
): WorkItemResponse[] {
  const exists = rows.some((entry) => entry.id === row.id)
  if (selected) {
    return exists ? [...rows] : [...rows, row]
  }
  return rows.filter((entry) => entry.id !== row.id)
}
