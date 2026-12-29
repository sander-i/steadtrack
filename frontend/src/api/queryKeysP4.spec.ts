// SPDX-License-Identifier: MIT
import { describe, expect, it } from 'vitest'
import { qk, normalizeItemFilter } from './queryKeys'

describe('P4 queryKey 归一化', () => {
  it('去空、排序对象键、多值数组去重后排序', () => {
    expect(
      normalizeItemFilter({
        type: ['TASK', 'BUG', 'BUG'],
        state: [],
        assignee: ['none'],
        q: '',
        page: 2,
      }),
    ).toEqual({
      assignee: ['none'],
      page: 2,
      type: ['BUG', 'TASK'],
    })
  })

  it('相同筛选的不同键顺序生成同一个 key', () => {
    expect(qk.items('PAY', { type: ['BUG'], page: 1, size: 20 })).toEqual(
      qk.items('PAY', { size: 20, page: 1, type: ['BUG'] }),
    )
  })

  it('children / comments / board / preferences key', () => {
    expect(qk.children('PAY-1')).toEqual(['work-items', 'PAY-1', 'children'])
    expect(qk.comments('PAY-1', { page: 2, size: 20 })).toEqual([
      'work-items',
      'PAY-1',
      'comments',
      { page: 2, size: 20 },
    ])
    expect(qk.board('PAY', { type: ['BUG'] }, 'assignee', 'priority')).toEqual([
      'projects',
      'PAY',
      'board',
      { type: ['BUG'] },
      'assignee',
      'priority',
    ])
    expect(qk.preferences()).toEqual(['me', 'preferences'])
  })
})