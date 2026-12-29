// SPDX-License-Identifier: MIT
import { describe, expect, it } from 'vitest'
import {
  buildProjectOptions,
  rankRateProjects,
  RATE_PANEL_LIMIT,
  RATE_PANEL_NOTE,
} from './projectSelection'

describe('buildProjectOptions', () => {
  it('把当前项目置顶，并保留默认候选顺序', () => {
    const options = buildProjectOptions(
      [
        { key: 'PAY', name: '支付' },
        { key: 'OPS', name: '运维' },
      ],
      { key: 'CRM', name: '客户' },
    )
    expect(options).toEqual([
      { key: 'CRM', name: '客户' },
      { key: 'PAY', name: '支付' },
      { key: 'OPS', name: '运维' },
    ])
  })

  it('当前项目已在默认候选中时不重复', () => {
    const options = buildProjectOptions(
      [
        { key: 'PAY', name: '支付' },
        { key: 'OPS', name: '运维' },
      ],
      { key: 'OPS', name: '运维' },
    )
    expect(options.map((option) => option.key)).toEqual(['OPS', 'PAY'])
  })

  it('没有当前项目时直接返回默认候选，且不修改入参', () => {
    const defaults = [{ key: 'PAY', name: '支付' }]
    const options = buildProjectOptions(defaults, null)
    expect(options).toEqual(defaults)
    expect(options).not.toBe(defaults)
  })
})

describe('rankRateProjects', () => {
  it('按完成率升序，缺失值排最后，同率按 key 稳定排序', () => {
    const ranked = rankRateProjects([
      { key: 'C', rate: 80 },
      { key: 'A', rate: 20 },
      { key: 'B', rate: null },
      { key: 'D', rate: 20 },
    ])
    expect(ranked.map((item) => item.key)).toEqual(['A', 'D', 'C', 'B'])
  })

  it('最多返回 RATE_PANEL_LIMIT 条', () => {
    const items = Array.from({ length: RATE_PANEL_LIMIT + 5 }, (_, index) => ({
      key: `P${String(index).padStart(3, '0')}`,
      rate: index,
    }))
    const ranked = rankRateProjects(items)
    expect(ranked).toHaveLength(RATE_PANEL_LIMIT)
    expect(ranked[0]?.rate).toBe(0)
    expect(ranked.at(-1)?.rate).toBe(RATE_PANEL_LIMIT - 1)
  })

  it('不足 limit 时保持全部条目，且不修改入参顺序', () => {
    const items = [
      { key: 'A', rate: 90 },
      { key: 'B', rate: 10 },
    ]
    expect(rankRateProjects(items).map((item) => item.key)).toEqual(['B', 'A'])
    expect(items.map((item) => item.key)).toEqual(['A', 'B'])
  })

  it('截断说明文案固定', () => {
    expect(RATE_PANEL_NOTE).toBe('仅显示前 4 个项目，完整数据请到统计页筛选或导出')
  })
})
