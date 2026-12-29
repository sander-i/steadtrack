// SPDX-License-Identifier: MIT
import { describe, expect, it } from 'vitest'
import { computePageSize } from './useAutoPageSize'

describe('computePageSize', () => {
  const options = { rowHeight: 44, chromeHeight: 320, min: 6, max: 30 }

  it('按可用高度计算行数', () => {
    expect(computePageSize(900, options)).toBe(13)
    expect(computePageSize(1080, options)).toBe(17)
  })

  it('不低于下限、不高于上限', () => {
    expect(computePageSize(400, options)).toBe(6)
    expect(computePageSize(4000, options)).toBe(30)
  })

  it('非法高度回退下限', () => {
    expect(computePageSize(Number.NaN, options)).toBe(6)
  })

  it('行高为 0 时不除零，收敛到上限', () => {
    expect(computePageSize(900, { ...options, rowHeight: 0 })).toBe(30)
  })
})
