// SPDX-License-Identifier: MIT
/**
 * 工作项筛选项候选（facets）的纯映射与降级逻辑。
 *
 * - 后端返回 `{ value, count }`，筛选控件契约要求 `string`，这里统一转换；
 * - facets 已按 count DESC、value ASC 排序，前端保持该顺序；
 * - 接口失败 / 结构缺失时降级为空候选，不阻塞列表；
 * - 合并已选值，保证不在 facets（超出 100 上限或已无工作项）的历史值仍能回显与移除。
 */
import type { WorkItemFacetsResponse } from '@/api/workitems'

export type FacetDimension = 'modules' | 'labels'

export interface FacetOption {
  value: string
  count: number
}

/** 从响应中取出某个维度的候选；任何缺失或非法结构都按空数组处理。 */
export function facetOptions(
  facets: WorkItemFacetsResponse | null | undefined,
  dimension: FacetDimension,
): FacetOption[] {
  const rows = facets?.[dimension]
  if (!Array.isArray(rows)) {
    return []
  }
  const seen = new Set<string>()
  const options: FacetOption[] = []
  for (const row of rows) {
    // 后端契约保证 value 为 string；运行时仍做防御，避免脏数据打断渲染。
    if (!row || typeof row.value !== 'string' || row.value.trim() === '') {
      continue
    }
    if (seen.has(row.value)) {
      continue
    }
    seen.add(row.value)
    const count =
      typeof row.count === 'number' && Number.isFinite(row.count) && row.count > 0
        ? Math.floor(row.count)
        : 0
    options.push({ value: row.value, count })
  }
  return options
}

/**
 * 合并已选值：保留 facets 顺序，把不在候选中的已选值以 count 0 追加到末尾。
 * `excluded` 用于过滤 `none` 这类仅用于筛选的伪值。
 */
export function withSelectedFacets(
  options: readonly FacetOption[],
  selected: readonly string[] | null | undefined,
  excluded: readonly string[] = [],
): FacetOption[] {
  const excludedValues = new Set(excluded)
  const seen = new Set(options.map((option) => option.value))
  const merged = [...options]
  for (const value of selected ?? []) {
    if (
      typeof value !== 'string' ||
      value.trim() === '' ||
      seen.has(value) ||
      excludedValues.has(value)
    ) {
      continue
    }
    seen.add(value)
    merged.push({ value, count: 0 })
  }
  return merged
}

/** 筛选下拉只消费 `string[]`；同时保留 facets 顺序与已选值。 */
export function facetValueList(
  facets: WorkItemFacetsResponse | null | undefined,
  dimension: FacetDimension,
  selected: readonly string[] | null | undefined = [],
  excluded: readonly string[] = [],
): string[] {
  return withSelectedFacets(facetOptions(facets, dimension), selected, excluded).map(
    (option) => option.value,
  )
}
