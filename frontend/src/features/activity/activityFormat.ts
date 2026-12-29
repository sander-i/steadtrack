// SPDX-License-Identifier: MIT
/**
 * 项目动态展示文案（工作台 / 项目概览共用）。
 */
export const ACTIVITY_ACTION_LABELS: Record<string, string> = {
  created: '创建了',
  state_id: '修改了状态',
  title: '修改了标题',
  description: '更新了描述',
  priority: '调整了优先级',
  severity: '调整了严重程度',
  assignee_id: '变更了负责人',
  due_date: '调整了截止日期',
  start_date: '调整了开始日期',
  estimate_hours: '调整了预估工时',
  module: '调整了模块',
  labels: '调整了标签',
  iteration_id: '调整了迭代',
  milestone_id: '调整了里程碑',
  verification: '提交了验收',
  deleted: '删除了',
  restored: '恢复了',
  stage_effort: '调整了阶段工时',
  stage_effort_rollup: '更新了阶段工时汇总',
}

export function activityActionLabel(field: string): string {
  return ACTIVITY_ACTION_LABELS[field] ?? '更新了'
}
