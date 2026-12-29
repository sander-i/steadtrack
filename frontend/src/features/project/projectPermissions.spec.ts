// SPDX-License-Identifier: MIT
import { describe, expect, it } from 'vitest'
import { PROJECT_PERMISSIONS, type ProjectPermission } from '@/api/types'
import {
  isArchivedProject,
  ROLE_CAPABILITY_ROWS,
  roleAllows,
} from './projectPermissions'

describe('roleAllows', () => {
  it('ADMIN 拥有全部 11 项能力', () => {
    for (const permission of PROJECT_PERMISSIONS) {
      expect(roleAllows('ADMIN', permission)).toBe(true)
    }
  })

  it('OWNER 具备项目级全部管理能力（架构 §5.2.1 包含 EDIT_ANY）', () => {
    // 注：任务摘要里「OWNER 无 EDIT_ANY」与架构 §5.2.1 / 需求 §5 能力表冲突，
    // 这里以两份正式文档为准。
    for (const permission of PROJECT_PERMISSIONS) {
      expect(roleAllows('OWNER', permission)).toBe(true)
    }
  })

  it('MEMBER 可创建与编辑自己的任务，但不能删除或管理项目', () => {
    expect(roleAllows('MEMBER', 'VIEW')).toBe(true)
    expect(roleAllows('MEMBER', 'CREATE_ITEM')).toBe(true)
    expect(roleAllows('MEMBER', 'EDIT_OWN')).toBe(true)
    expect(roleAllows('MEMBER', 'VERIFY_ITEM')).toBe(true)
    expect(roleAllows('MEMBER', 'EXPORT')).toBe(true)
    expect(roleAllows('MEMBER', 'EDIT_ANY')).toBe(false)
    expect(roleAllows('MEMBER', 'DELETE_ITEM')).toBe(false)
    expect(roleAllows('MEMBER', 'MANAGE_PROJECT')).toBe(false)
    expect(roleAllows('MEMBER', 'MANAGE_MEMBER')).toBe(false)
    expect(roleAllows('MEMBER', 'CONFIG_STATE')).toBe(false)
    expect(roleAllows('MEMBER', 'MANAGE_ITERATION')).toBe(false)
  })

  it('VIEWER 只有 VIEW / EXPORT', () => {
    const granted = PROJECT_PERMISSIONS.filter((permission) => roleAllows('VIEWER', permission))
    expect(granted).toEqual(['VIEW', 'EXPORT'])
  })

  it('null / undefined 角色没有任何能力', () => {
    for (const permission of PROJECT_PERMISSIONS) {
      expect(roleAllows(null, permission)).toBe(false)
      expect(roleAllows(undefined, permission)).toBe(false)
    }
  })

  it('能力矩阵覆盖 11 项且不重复', () => {
    const permissions = ROLE_CAPABILITY_ROWS.map((row) => row.permission)
    expect(ROLE_CAPABILITY_ROWS).toHaveLength(11)
    expect(new Set<ProjectPermission>(permissions).size).toBe(11)
  })
})

describe('isArchivedProject', () => {
  it('ARCHIVED 项目只读', () => {
    expect(isArchivedProject({ status: 'ARCHIVED' })).toBe(true)
  })

  it('ACTIVE 项目可编辑', () => {
    expect(isArchivedProject({ status: 'ACTIVE' })).toBe(false)
  })

  it('项目未加载时不显示只读', () => {
    expect(isArchivedProject(null)).toBe(false)
    expect(isArchivedProject(undefined)).toBe(false)
  })
})
