// SPDX-License-Identifier: MIT
/**
 * 「更多筛选」折叠条件计数。
 *
 * 默认栏只保留关键字、类型、状态、负责人；模块、优先级、标签、迭代、里程碑、
 * 创建日期、截止日期与逾期收进 el-popover。徽标按 chip 粒度计数，与已选条件
 * 行保持一致：多值条件每个值算 1，每个日期区间算 1，逾期算 1。
 */
import type { ItemFilter } from '@/api/workitems'

export function countCollapsedFilters(filter: ItemFilter): number {
  const multiValues =
    (filter.module?.length ?? 0) +
    (filter.priority?.length ?? 0) +
    (filter.label?.length ?? 0) +
    (filter.iteration?.length ?? 0) +
    (filter.milestone?.length ?? 0)
  const dateRanges =
    (filter.createdFrom || filter.createdTo ? 1 : 0) + (filter.dueFrom || filter.dueTo ? 1 : 0)
  const overdue = filter.overdue === true ? 1 : 0
  return multiValues + dateRanges + overdue
}
