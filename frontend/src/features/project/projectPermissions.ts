// SPDX-License-Identifier: MIT
/**
 * 项目角色能力矩阵（架构 §5.2.1 / 需求 §5）。
 *
 * 这里只是前端 UX 镜像，用于隐藏入口与路由守卫；最终权限由后端判定。
 */
import {
  PROJECT_PERMISSIONS,
  type ProjectPermission,
  type ProjectRole,
  type ProjectStatus,
} from '@/api/types'

export const PROJECT_ROLE_LABELS: Record<ProjectRole, string> = {
  ADMIN: '系统管理员',
  OWNER: '项目负责人',
  MEMBER: '成员',
  VIEWER: '只读',
}

export const PROJECT_ROLE_OPTIONS: ReadonlyArray<{ value: ProjectRole; label: string }> = [
  { value: 'OWNER', label: PROJECT_ROLE_LABELS.OWNER },
  { value: 'MEMBER', label: PROJECT_ROLE_LABELS.MEMBER },
  { value: 'VIEWER', label: PROJECT_ROLE_LABELS.VIEWER },
]

const ROLE_PERMISSION_SETS: Record<ProjectRole, ReadonlySet<ProjectPermission>> = {
  // 系统管理员在 ProjectAccessService 中短路为 ADMIN，拥有全部能力。
  ADMIN: new Set(PROJECT_PERMISSIONS),
  // 负责人可管理项目、成员、状态配置与迭代/里程碑，并可编辑/删除任意任务。
  OWNER: new Set(PROJECT_PERMISSIONS),
  MEMBER: new Set<ProjectPermission>([
    'VIEW',
    'CREATE_ITEM',
    'EDIT_OWN',
    'VERIFY_ITEM',
    'EXPORT',
  ]),
  VIEWER: new Set<ProjectPermission>(['VIEW', 'EXPORT']),
}

/**
 * 判断角色是否具备某项项目级能力。
 * 非成员（null/undefined）一律无权限。
 */
export function roleAllows(
  role: ProjectRole | null | undefined,
  permission: ProjectPermission,
): boolean {
  if (!role) {
    return false
  }
  return ROLE_PERMISSION_SETS[role]?.has(permission) ?? false
}

/** 角色能力矩阵（与需求 §5 能力表 + M3-2 迭代权限 + STEADTRACK-20 验收权限一一对应）。 */
export const ROLE_CAPABILITY_ROWS: ReadonlyArray<{
  label: string
  permission: ProjectPermission
}> = [
  { label: '查看项目 / 工作项', permission: 'VIEW' },
  { label: '创建任务', permission: 'CREATE_ITEM' },
  { label: '编辑任意任务', permission: 'EDIT_ANY' },
  { label: '编辑自己创建 / 负责的任务', permission: 'EDIT_OWN' },
  { label: '提交 BUG 验收结论', permission: 'VERIFY_ITEM' },
  { label: '删除任务（软删）', permission: 'DELETE_ITEM' },
  { label: '修改项目基本信息 / 归档', permission: 'MANAGE_PROJECT' },
  { label: '修改项目状态配置', permission: 'CONFIG_STATE' },
  { label: '管理迭代与里程碑', permission: 'MANAGE_ITERATION' },
  { label: '管理成员', permission: 'MANAGE_MEMBER' },
  { label: '导出报表', permission: 'EXPORT' },
]

export const PROJECT_ROLE_COLUMNS: ReadonlyArray<{ role: ProjectRole; label: string }> = [
  { role: 'ADMIN', label: PROJECT_ROLE_LABELS.ADMIN },
  { role: 'OWNER', label: PROJECT_ROLE_LABELS.OWNER },
  { role: 'MEMBER', label: PROJECT_ROLE_LABELS.MEMBER },
  { role: 'VIEWER', label: PROJECT_ROLE_LABELS.VIEWER },
]

/** 归档项目只读（FR-PROJ-04）；null/undefined 视为不可判定，不显示只读。 */
export function isArchivedProject(
  project: { status: ProjectStatus } | null | undefined,
): boolean {
  return project?.status === 'ARCHIVED'
}
