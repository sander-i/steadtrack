// SPDX-License-Identifier: MIT
/**
 * 看板筛选 chips（FR-BOARD-03 / FR-ITEM-09）。
 *
 * 看板工具栏只展示 type / state / assignee / priority；其余筛选（模块、标签、
 * 关键字、日期区间、逾期、迭代、里程碑）会随列表 URL 透传进看板，若没有可见入口
 * 就变成「隐形过滤器」。这里把 ItemFilter 归一化成可删除的 chip 列表，保证 URL
 * 上的每个筛选条件都有可见证据，并能被逐条移除。
 */
import type { ItemFilter } from '@/api/workitems'
import { FILTER_NONE } from '@/composables/useItemFilter'
import { WORK_ITEM_PRIORITY_META, WORK_ITEM_TYPE_META } from '@/features/workitem/itemFormat'

export type BoardFilterChipField =
  | 'type'
  | 'state'
  | 'assignee'
  | 'module'
  | 'priority'
  | 'label'
  | 'iteration'
  | 'milestone'
  | 'q'
  | 'createdRange'
  | 'dueRange'
  | 'overdue'
  | 'pendingVerification'

export interface BoardFilterChip {
  /** 列表渲染 key；同一字段的多个值用 `field:value` 区分。 */
  key: string
  /** 删除时用于定位 URL query 参数。 */
  field: BoardFilterChipField
  label: string
  value: string
  /** 多值筛选中被移除的具体值；关键字 / 日期区间 / 逾期为空。 */
  option?: string
}

/** 字典：筛选存的是 id，chip 要展示可读名称。 */
export interface FilterChipLookups {
  stateNames?: Readonly<Record<string, string>>
  memberNames?: Readonly<Record<string, string>>
  iterationNames?: Readonly<Record<string, string>>
  milestoneNames?: Readonly<Record<string, string>>
}

function dateRangeText(from: string | undefined, to: string | undefined): string {
  if (from && to) {
    return `${from} ~ ${to}`
  }
  if (from) {
    return `≥ ${from}`
  }
  if (to) {
    return `≤ ${to}`
  }
  return ''
}

/**
 * 生成 chips：顺序与列表页筛选条一致；只读取筛选字段，
 * sort / page / size 等展示参数不会产生 chip。
 */
export function buildFilterChips(
  filter: ItemFilter,
  lookups: FilterChipLookups = {},
): BoardFilterChip[] {
  const chips: BoardFilterChip[] = []

  for (const value of filter.type ?? []) {
    chips.push({
      key: `type:${value}`,
      field: 'type',
      label: '类型',
      value: WORK_ITEM_TYPE_META[value].label,
      option: value,
    })
  }
  for (const value of filter.state ?? []) {
    chips.push({
      key: `state:${value}`,
      field: 'state',
      label: '状态',
      value: lookups.stateNames?.[value] ?? value,
      option: value,
    })
  }
  for (const value of filter.assignee ?? []) {
    chips.push({
      key: `assignee:${value}`,
      field: 'assignee',
      label: '负责人',
      value:
        value === FILTER_NONE
          ? '未指派'
          : (lookups.memberNames?.[value] ?? value),
      option: value,
    })
  }
  for (const value of filter.module ?? []) {
    chips.push({
      key: `module:${value}`,
      field: 'module',
      label: '模块',
      value: value === FILTER_NONE ? '未指派模块' : value,
      option: value,
    })
  }
  for (const value of filter.priority ?? []) {
    chips.push({
      key: `priority:${value}`,
      field: 'priority',
      label: '优先级',
      value: `${value} ${WORK_ITEM_PRIORITY_META[value].label}`,
      option: value,
    })
  }
  for (const value of filter.label ?? []) {
    chips.push({
      key: `label:${value}`,
      field: 'label',
      label: '标签',
      value,
      option: value,
    })
  }
  for (const value of filter.iteration ?? []) {
    chips.push({
      key: `iteration:${value}`,
      field: 'iteration',
      label: '迭代',
      value:
        value === FILTER_NONE
          ? '未归属迭代'
          : (lookups.iterationNames?.[value] ?? value),
      option: value,
    })
  }
  for (const value of filter.milestone ?? []) {
    chips.push({
      key: `milestone:${value}`,
      field: 'milestone',
      label: '里程碑',
      value:
        value === FILTER_NONE
          ? '未归属里程碑'
          : (lookups.milestoneNames?.[value] ?? value),
      option: value,
    })
  }
  if (filter.q) {
    chips.push({
      key: 'q',
      field: 'q',
      label: '关键字',
      value: filter.q,
    })
  }
  const createdRange = dateRangeText(filter.createdFrom, filter.createdTo)
  if (createdRange) {
    chips.push({
      key: 'createdRange',
      field: 'createdRange',
      label: '创建日期',
      value: createdRange,
    })
  }
  const dueRange = dateRangeText(filter.dueFrom, filter.dueTo)
  if (dueRange) {
    chips.push({
      key: 'dueRange',
      field: 'dueRange',
      label: '截止日期',
      value: dueRange,
    })
  }
  if (filter.overdue === true) {
    chips.push({
      key: 'overdue',
      field: 'overdue',
      label: '逾期',
      value: '仅看逾期',
    })
  }
  if (filter.pendingVerification === true) {
    chips.push({
      key: 'pendingVerification',
      field: 'pendingVerification',
      label: '验收',
      value: '仅看待验证',
    })
  }

  return chips
}
