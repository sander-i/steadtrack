// SPDX-License-Identifier: MIT
import { describe, expect, it } from 'vitest'
import { countCollapsedFilters } from './moreFilters'

describe('countCollapsedFilters', () => {
  it('没有折叠条件时为 0', () => {
    expect(countCollapsedFilters({})).toBe(0)
  })

  it('不计入默认栏展示的关键字 / 类型 / 状态 / 负责人', () => {
    expect(
      countCollapsedFilters({
        q: '登录',
        type: ['BUG'],
        state: ['state-1'],
        assignee: ['user-1'],
      }),
    ).toBe(0)
  })

  it('多值条件按选中值个数计数', () => {
    expect(
      countCollapsedFilters({
        module: ['支付', '对账'],
        priority: ['P0'],
        label: ['前端'],
        iteration: ['iter-1', 'iter-2'],
        milestone: ['ms-1'],
      }),
    ).toBe(7)
  })

  it('每个日期区间算 1，逾期算 1', () => {
    expect(
      countCollapsedFilters({ createdFrom: '2026-01-01', createdTo: '2026-01-31' }),
    ).toBe(1)
    expect(countCollapsedFilters({ dueFrom: '2026-02-01' })).toBe(1)
    expect(countCollapsedFilters({ overdue: true })).toBe(1)
    expect(countCollapsedFilters({ overdue: false })).toBe(0)
  })

  it('创建日期与截止日期同时激活时各算 1', () => {
    expect(
      countCollapsedFilters({
        createdFrom: '2026-01-01',
        dueTo: '2026-02-01',
        overdue: true,
      }),
    ).toBe(3)
  })
})
