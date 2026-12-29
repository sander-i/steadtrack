// SPDX-License-Identifier: MIT
import { describe, expect, it } from 'vitest'
import {
  defaultHiddenColumns,
  isColumnVisible,
  mergeColumnPreferences,
  normalizeHiddenColumns,
  toggleColumnVisibility,
} from './listColumns'

describe('列表列配置合并', () => {
  it('默认隐藏类型列', () => {
    expect(defaultHiddenColumns()).toEqual(['type'])
  })

  it('缺失 / 非法偏好回退默认值', () => {
    expect(mergeColumnPreferences(null)).toEqual(['type'])
    expect(mergeColumnPreferences('bad')).toEqual(['type'])
    expect(mergeColumnPreferences({ hidden: 'type' })).toEqual(['type'])
    expect(mergeColumnPreferences({})).toEqual(['type'])
  })

  it('{ hidden: [] } 是合法值：全部显示，不回退默认', () => {
    expect(mergeColumnPreferences({ hidden: [] })).toEqual([])
  })

  it('过滤未知列并去重，按列定义顺序输出', () => {
    expect(normalizeHiddenColumns(['comments', 'nope', 'type', 'comments'])).toEqual([
      'type',
      'comments',
    ])
    expect(mergeColumnPreferences({ hidden: ['comments', 'nope', 'type'] })).toEqual([
      'type',
      'comments',
    ])
  })

  it('显隐判断与切换', () => {
    expect(isColumnVisible('type', ['type'])).toBe(false)
    expect(isColumnVisible('title', ['type'])).toBe(true)
    expect(toggleColumnVisibility(['type'], 'type', true)).toEqual([])
    expect(toggleColumnVisibility([], 'comments', false)).toEqual(['comments'])
    expect(toggleColumnVisibility(['comments'], 'type', false)).toEqual(['type', 'comments'])
  })
})