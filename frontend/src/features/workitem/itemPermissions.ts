// SPDX-License-Identifier: MIT
/**
 * 工作项按钮可见性（前端 UX 镜像，最终以后端判定为准）。
 *
 * 编辑：OWNER / ADMIN 任意；MEMBER 仅自己创建（reporterId）或负责（assigneeId）的项；
 * VIEWER 不可。删除 / 恢复需 DELETE_ITEM；恢复仅对已删除项显示。
 * 项目归档后所有写操作禁用。
 */
import type { ProjectRole } from '@/api/types'
import type { WorkItemResponse } from '@/api/workitems'
import { roleAllows } from '@/features/project/projectPermissions'

export type ItemAccessItem = Pick<WorkItemResponse, 'reporterId' | 'assigneeId' | 'deletedAt'>

export interface ItemAccessContext {
  role: ProjectRole | null | undefined
  userId: string | null | undefined
  item?: ItemAccessItem | null
  projectArchived?: boolean
}

export function isItemDeleted(
  item: Pick<WorkItemResponse, 'deletedAt'> | null | undefined,
): boolean {
  return Boolean(item?.deletedAt)
}

export function canCreateItem(
  role: ProjectRole | null | undefined,
  projectArchived = false,
): boolean {
  return !projectArchived && roleAllows(role, 'CREATE_ITEM')
}

export function canEditItem(context: ItemAccessContext): boolean {
  const { role, userId, item, projectArchived = false } = context
  if (projectArchived || !item || isItemDeleted(item) || !userId) {
    return false
  }
  if (roleAllows(role, 'EDIT_ANY')) {
    return true
  }
  if (!roleAllows(role, 'EDIT_OWN')) {
    return false
  }
  return item.reporterId === userId || item.assigneeId === userId
}

export function canDeleteItem(context: ItemAccessContext): boolean {
  const { role, item, projectArchived = false } = context
  if (projectArchived || isItemDeleted(item)) {
    return false
  }
  return roleAllows(role, 'DELETE_ITEM')
}

export function canRestoreItem(context: ItemAccessContext): boolean {
  const { role, item, projectArchived = false } = context
  if (projectArchived || !isItemDeleted(item)) {
    return false
  }
  // 契约：恢复仅管理员 / 负责人可用；能力矩阵中对应 DELETE_ITEM。
  return roleAllows(role, 'DELETE_ITEM')
}

/** 批量改状态 / 优先级 / 负责人需要 EDIT_ANY（FR-ITEM-08）。 */
export function canBatchEditItems(
  role: ProjectRole | null | undefined,
  projectArchived = false,
): boolean {
  return !projectArchived && roleAllows(role, 'EDIT_ANY')
}

/** 评论：成员且非 VIEWER 可写；归档项目只读。 */
export function canWriteComments(
  role: ProjectRole | null | undefined,
  projectArchived = false,
): boolean {
  if (projectArchived || !role) {
    return false
  }
  return role === 'ADMIN' || role === 'OWNER' || role === 'MEMBER'
}

/** 管理员 / 负责人可删除他人评论。 */
export function canModerateComments(
  role: ProjectRole | null | undefined,
  projectArchived = false,
): boolean {
  return !projectArchived && roleAllows(role, 'EDIT_ANY')
}
