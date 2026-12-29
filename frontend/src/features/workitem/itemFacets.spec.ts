// SPDX-License-Identifier: MIT
import { describe, expect, it } from 'vitest'
import type { WorkItemFacetsResponse } from '@/api/workitems'
import { facetOptions, facetValueList, withSelectedFacets } from './itemFacets'

const FACETS: WorkItemFacetsResponse = {
  modules: [
    { value: '支付', count: 12 },
    { value: '对账', count: 8 },
  ],
  labels: [
    { value: '前端', count: 8 },
    { value: '后端', count: 5 },
  ],
}

describe('facetOptions', () => {
  it('按后端顺序映射 value / count（count DESC, value ASC）', () => {
    expect(facetOptions(FACETS, 'modules')).toEqual([
      { value: '支付', count: 12 },
      { value: '对账', count: 8 },
    ])
    expect(facetOptions(FACETS, 'labels')).toEqual([
      { value: '前端', count: 8 },
      { value: '后端', count: 5 },
    ])
  })

  it('接口失败 / 字段缺失时降级为空候选，不抛错', () => {
    expect(facetOptions(undefined, 'labels')).toEqual([])
    expect(facetOptions(null, 'labels')).toEqual([])
    expect(facetOptions({} as WorkItemFacetsResponse, 'modules')).toEqual([])
  })

  it('过滤空值、重复值与非法计数', () => {
    const dirty = {
      modules: [
        { value: '支付', count: 2 },
        { value: '支付', count: 9 },
        { value: '   ', count: 3 },
        { value: '', count: 1 },
        { value: '对账', count: Number.NaN },
        { value: '结算', count: -1 },
      ],
      labels: [],
    } as unknown as WorkItemFacetsResponse
    expect(facetOptions(dirty, 'modules')).toEqual([
      { value: '支付', count: 2 },
      { value: '对账', count: 0 },
      { value: '结算', count: 0 },
    ])
  })
})

describe('withSelectedFacets', () => {
  it('把不在候选中的已选值追加到末尾且去重', () => {
    const merged = withSelectedFacets(facetOptions(FACETS, 'labels'), [
      '前端',
      '历史标签',
      '历史标签',
    ])
    expect(merged).toEqual([
      { value: '前端', count: 8 },
      { value: '后端', count: 5 },
      { value: '历史标签', count: 0 },
    ])
  })

  it('排除 none 伪值且不修改入参', () => {
    const options = facetOptions(FACETS, 'modules')
    const snapshot = [...options]
    const merged = withSelectedFacets(options, ['none', '支付'], ['none'])
    expect(merged.map((option) => option.value)).toEqual(['支付', '对账'])
    expect(options).toEqual(snapshot)
  })
})

describe('facetValueList', () => {
  it('筛选下拉只消费 string[]，并合并已选值', () => {
    expect(facetValueList(FACETS, 'modules', ['none', '对账'], ['none'])).toEqual(['支付', '对账'])
    expect(facetValueList(FACETS, 'labels', [])).toEqual(['前端', '后端'])
  })

  it('facets 缺失时仅保留已选值，不阻塞筛选', () => {
    expect(facetValueList(undefined, 'modules', ['支付'])).toEqual(['支付'])
    expect(facetValueList(null, 'labels')).toEqual([])
  })
})
