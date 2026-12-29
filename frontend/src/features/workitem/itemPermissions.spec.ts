// SPDX-License-Identifier: MIT
import { describe, expect, it } from 'vitest'
import type { WorkItemResponse } from '@/api/workitems'
import {
  canCreateItem,
  canDeleteItem,
  canEditItem,
  canRestoreItem,
  isItemDeleted,
} from './itemPermissions'

type AccessItem = Pick<WorkItemResponse, 'reporterId' | 'assigneeId' | 'deletedAt'>

const OTHER = 'u9'
const USER = 'u1'

function item(overrides: Partial<AccessItem> = {}): AccessItem {
  return { reporterId: OTHER, assigneeId: OTHER, deletedAt: null, ...overrides }
}

describe('canCreateItem', () => {
  it('ADMIN / OWNER / MEMBER 可创建，VIEWER 与归档项目不可', () => {
    expect(canCreateItem('ADMIN')).toBe(true)
    expect(canCreateItem('OWNER')).toBe(true)
    expect(canCreateItem('MEMBER')).toBe(true)
    expect(canCreateItem('VIEWER')).toBe(false)
    expect(canCreateItem(null)).toBe(false)
    expect(canCreateItem('OWNER', true)).toBe(false)
  })
})

describe('canEditItem', () => {
  it('ADMIN / OWNER 可编辑任意未删除项', () => {
    expect(canEditItem({ role: 'ADMIN', userId: USER, item: item() })).toBe(true)
    expect(canEditItem({ role: 'OWNER', userId: USER, item: item() })).toBe(true)
  })

  it('MEMBER 只能编辑自己创建或负责的项', () => {
    expect(canEditItem({ role: 'MEMBER', userId: USER, item: item({ reporterId: USER }) })).toBe(
      true,
    )
    expect(canEditItem({ role: 'MEMBER', userId: USER, item: item({ assigneeId: USER }) })).toBe(
      true,
    )
    expect(canEditItem({ role: 'MEMBER', userId: USER, item: item() })).toBe(false)
  })

  it('VIEWER、已删除项、归档项目、未登录均不可编辑', () => {
    expect(canEditItem({ role: 'VIEWER', userId: USER, item: item({ assigneeId: USER }) })).toBe(
      false,
    )
    expect(
      canEditItem({
        role: 'OWNER',
        userId: USER,
        item: item({ deletedAt: '2026-12-07T00:00:00Z' }),
      }),
    ).toBe(false)
    expect(canEditItem({ role: 'OWNER', userId: USER, item: item(), projectArchived: true })).toBe(
      false,
    )
    expect(canEditItem({ role: 'OWNER', userId: null, item: item() })).toBe(false)
    expect(canEditItem({ role: 'OWNER', userId: USER, item: null })).toBe(false)
  })
})

describe('canDeleteItem', () => {
  it('仅 DELETE_ITEM（ADMIN / OWNER）且未删除、未归档时可删', () => {
    expect(canDeleteItem({ role: 'ADMIN', userId: USER, item: item() })).toBe(true)
    expect(canDeleteItem({ role: 'OWNER', userId: USER, item: item() })).toBe(true)
    expect(canDeleteItem({ role: 'MEMBER', userId: USER, item: item({ reporterId: USER }) })).toBe(
      false,
    )
    expect(canDeleteItem({ role: 'VIEWER', userId: USER, item: item() })).toBe(false)
    expect(
      canDeleteItem({
        role: 'OWNER',
        userId: USER,
        item: item({ deletedAt: '2026-12-07T00:00:00Z' }),
      }),
    ).toBe(false)
    expect(
      canDeleteItem({ role: 'OWNER', userId: USER, item: item(), projectArchived: true }),
    ).toBe(false)
  })
})

describe('canRestoreItem', () => {
  it('仅已删除项且具备 DELETE_ITEM 时显示恢复', () => {
    const deleted = item({ deletedAt: '2026-12-07T00:00:00Z' })
    expect(canRestoreItem({ role: 'ADMIN', userId: USER, item: deleted })).toBe(true)
    expect(canRestoreItem({ role: 'OWNER', userId: USER, item: deleted })).toBe(true)
    expect(canRestoreItem({ role: 'MEMBER', userId: USER, item: deleted })).toBe(false)
    expect(canRestoreItem({ role: 'OWNER', userId: USER, item: item() })).toBe(false)
    expect(
      canRestoreItem({ role: 'OWNER', userId: USER, item: deleted, projectArchived: true }),
    ).toBe(false)
  })
})

describe('isItemDeleted', () => {
  it('deletedAt 非空即已删除', () => {
    expect(isItemDeleted({ deletedAt: '2026-12-07T00:00:00Z' })).toBe(true)
    expect(isItemDeleted({ deletedAt: null })).toBe(false)
    expect(isItemDeleted(null)).toBe(false)
  })
})
