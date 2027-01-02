// SPDX-License-Identifier: MIT
/**
 * TanStack Query 失效策略（架构 §7.4.2 表）。
 *
 * - 工作项写操作：item / items / board；
 * - 状态流转 / 拖拽：额外 events；
 * - 评论增删改：comments + item（评论数）；
 * - 状态配置变更：states / board / items；
 * - 成员变更：members / projectRole / projects。
 */
import type { QueryClient } from '@tanstack/vue-query'
import {
  iterationKeys,
  iterationStageKeys,
  milestoneKeys,
  notificationKeys,
  qk,
  stageEffortKeys,
  worklogKeys,
} from '@/api/queryKeys'

export function invalidateItemLists(qc: QueryClient, projectKey: string): void {
  void qc.invalidateQueries({ queryKey: ['projects', projectKey, 'items'] })
}

export function invalidateBoard(qc: QueryClient, projectKey: string): void {
  void qc.invalidateQueries({ queryKey: ['projects', projectKey, 'board'] })
}

export function invalidateItem(
  qc: QueryClient,
  itemKey: string,
  options: { events?: boolean } = {},
): void {
  void qc.invalidateQueries({ queryKey: qk.item(itemKey) })
  if (options.events) {
    void qc.invalidateQueries({ queryKey: ['work-items', itemKey, 'events'] })
  }
}

/** 外部链接（STEADTRACK-33）：描述保存 / 恢复后失效并重取当前挂载的列表。 */
export function invalidateExternalLinks(qc: QueryClient, itemKey: string): void {
  if (!itemKey) {
    return
  }
  void qc.invalidateQueries({ queryKey: qk.itemExternalLinks(itemKey) })
}

/** 工作项新增 / 编辑 / 删除 / 恢复后的统一失效。 */
export function invalidateItemSurfaces(
  qc: QueryClient,
  projectKey: string,
  options: { itemKey?: string; events?: boolean } = {},
): void {
  invalidateItemLists(qc, projectKey)
  invalidateBoard(qc, projectKey)
  invalidateMyWork(qc)
  if (options.itemKey) {
    invalidateItem(qc, options.itemKey, { events: options.events })
  }
  if (projectKey) {
    void qc.invalidateQueries({ queryKey: qk.project(projectKey), exact: true })
    void qc.invalidateQueries({ queryKey: qk.projectActivity(projectKey) })
  }
}

/** 「我的工作」跨项目列表与工作台摘要。 */
export function invalidateMyWork(qc: QueryClient): void {
  void qc.invalidateQueries({ queryKey: ['me', 'work-items'] })
  void qc.invalidateQueries({ queryKey: qk.meSummary() })
  void qc.invalidateQueries({ queryKey: qk.meActivity() })
}

/** 评论写操作：评论列表 + 工作项详情（评论数）。 */
export function invalidateComments(qc: QueryClient, itemKey: string): void {
  void qc.invalidateQueries({ queryKey: ['work-items', itemKey, 'comments'] })
  invalidateItem(qc, itemKey)
}

/** 父子关系写操作：子项列表 / 父项列表 / 工作项表面。 */
export function invalidateChildren(
  qc: QueryClient,
  projectKey: string,
  itemKeys: string[],
): void {
  for (const itemKey of new Set(itemKeys)) {
    if (!itemKey) {
      continue
    }
    void qc.invalidateQueries({ queryKey: qk.children(itemKey) })
    invalidateItem(qc, itemKey)
  }
  invalidateItemLists(qc, projectKey)
  invalidateBoard(qc, projectKey)
}

export function invalidateStates(qc: QueryClient, projectKey: string): void {
  void qc.invalidateQueries({ queryKey: qk.states(projectKey) })
  invalidateItemLists(qc, projectKey)
  invalidateBoard(qc, projectKey)
}

/** 统计重建成功后：失效全部 `stats*` 查询（月度 / 年度 / 周期 / 逾期）。 */
export function invalidateStats(qc: QueryClient): void {
  void qc.invalidateQueries({ queryKey: qk.statsRoot })
}

/**
 * 通知写操作（标记已读 / 全部已读 / 删除）：失效列表与未读数。
 * 二者同属 `['notifications']` 前缀，一次整组失效即可。
 */
export function invalidateNotifications(qc: QueryClient): void {
  void qc.invalidateQueries({ queryKey: notificationKeys.all })
}

/**
 * 迭代写操作（M3-2 / 设计 §5.6）：迭代列表 + 工作项表面（列表行可能展示迭代名，
 * 进度计数也可能变化）。
 */
export function invalidateIterations(qc: QueryClient, projectKey: string): void {
  void qc.invalidateQueries({ queryKey: iterationKeys.all(projectKey) })
  invalidateItemLists(qc, projectKey)
  invalidateBoard(qc, projectKey)
  invalidateMyWork(qc)
  // 工作项详情与「关联迭代」聚合缓存同属 ['work-items'] 前缀。
  void qc.invalidateQueries({ queryKey: ['work-items'] })
}

/** 迭代阶段设置保存后：刷新阶段设置与迭代列表缓存。 */
export function invalidateIterationStageSettings(qc: QueryClient, projectKey: string): void {
  void qc.invalidateQueries({ queryKey: iterationStageKeys.all(projectKey) })
  void qc.invalidateQueries({ queryKey: iterationKeys.all(projectKey) })
}

/** 里程碑写操作：里程碑列表 + 工作项表面。 */
export function invalidateMilestones(qc: QueryClient, projectKey: string): void {
  void qc.invalidateQueries({ queryKey: milestoneKeys.all(projectKey) })
  invalidateItemLists(qc, projectKey)
}

/**
 * 工时写操作：工时列表 + 工作项详情（`worklogHours` 合计）+
 * 工作项列表 / 看板（合计可能参与展示）。
 */
export function invalidateWorklogs(qc: QueryClient, itemKey: string, projectKey = ''): void {
  void qc.invalidateQueries({ queryKey: worklogKeys.all(itemKey) })
  invalidateItem(qc, itemKey)
  if (projectKey) {
    invalidateItemLists(qc, projectKey)
    invalidateBoard(qc, projectKey)
  }
}

/**
 * 阶段工时写操作（STEADTRACK-32）：阶段工时列表 + 需求详情（回写的 estimateHours）+
 * 变更事件 + 列表 / 看板（预估工时可能参与展示）。
 */
export function invalidateStageEfforts(
  qc: QueryClient,
  itemKey: string,
  projectKey = '',
): void {
  void qc.invalidateQueries({ queryKey: stageEffortKeys.all(itemKey) })
  invalidateItem(qc, itemKey, { events: true })
  if (projectKey) {
    invalidateItemLists(qc, projectKey)
    invalidateBoard(qc, projectKey)
  }
}