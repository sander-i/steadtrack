// SPDX-License-Identifier: MIT
/** 迭代关联工作项选择器节点（需求 / 任务 / 子需求）。 */
export interface IterationPickerNode {
  id: string
  itemKey: string
  title: string
  type: string
  childTotal: number
}
