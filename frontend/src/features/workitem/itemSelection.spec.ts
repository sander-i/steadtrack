// SPDX-License-Identifier: MIT
import { describe, expect, it } from 'vitest'
import type { WorkItemResponse } from '@/api/workitems'
import { setRowSelected } from './itemSelection'

function makeRow(id: string, itemKey = id): WorkItemResponse {
  return { id, itemKey } as WorkItemResponse
}

describe('卡片视图勾选', () => {
  const first = makeRow('1', 'PAY-1')
  const second = makeRow('2', 'PAY-2')

  it('勾选新行走追加，保持既有顺序', () => {
    const next = setRowSelected([first], second, true)
    expect(next.map((row) => row.id)).toEqual(['1', '2'])
  })

  it('重复勾选不产生重复项', () => {
    const next = setRowSelected([first, second], first, true)
    expect(next.map((row) => row.id)).toEqual(['1', '2'])
  })

  it('取消勾选移除对应行，其余行顺序不变', () => {
    const third = makeRow('3', 'PAY-3')
    const next = setRowSelected([first, second, third], second, false)
    expect(next.map((row) => row.id)).toEqual(['1', '3'])
  })

  it('取消未勾选的行是空操作', () => {
    const next = setRowSelected([first], second, false)
    expect(next.map((row) => row.id)).toEqual(['1'])
  })

  it('不修改入参数组', () => {
    const rows = [first]
    const next = setRowSelected(rows, second, true)
    expect(rows).toHaveLength(1)
    expect(next).not.toBe(rows)
  })
})
