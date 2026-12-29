// SPDX-License-Identifier: MIT
/**
 * 统计页项目选择 / 完成率面板的数据整形（P1）。
 *
 * 项目总数可达上千：下拉默认只拉「最近更新的前 N 个」，其余项目通过
 * 服务端 keyword 搜索获得；任何地方都不得再把该列表当作项目全量。
 */

/** 未输入关键字时展示的默认候选数量（后端按 updated_at 倒序）。 */
export const DEFAULT_PROJECT_LIMIT = 20

/** 服务端搜索结果上限。 */
export const PROJECT_SEARCH_LIMIT = 50

/** 项目完成率面板最多展示的条目数（保证统计概览一屏可看完）。 */
export const RATE_PANEL_LIMIT = 4

/** 完成率列表被截断时的说明文案。 */
export const RATE_PANEL_NOTE = '仅显示前 4 个项目，完整数据请到统计页筛选或导出'

export interface ProjectOption {
  key: string
  name: string
}

/**
 * 未搜索时的下拉项：当前项目置顶，其后是服务端默认候选；按 key 去重。
 * 返回新数组，不修改入参。
 */
export function buildProjectOptions(
  defaults: readonly ProjectOption[],
  current: ProjectOption | null,
): ProjectOption[] {
  const options: ProjectOption[] = []
  const seen = new Set<string>()
  if (current) {
    options.push({ key: current.key, name: current.name })
    seen.add(current.key)
  }
  for (const project of defaults) {
    if (seen.has(project.key)) {
      continue
    }
    seen.add(project.key)
    options.push({ key: project.key, name: project.name })
  }
  return options
}

export interface RateCandidate {
  key: string
  /** 完成率（0..100）；缺失为 null。 */
  rate: number | null
}

function sortableRate(rate: number | null): number | null {
  return rate === null || !Number.isFinite(rate) ? null : rate
}

/**
 * 完成率面板排序：完成率升序（越低越需要关注），缺失值排最后；
 * 同率按 key 升序保证顺序稳定；最后截断到 limit 条。
 */
export function rankRateProjects<T extends RateCandidate>(
  items: readonly T[],
  limit = RATE_PANEL_LIMIT,
): T[] {
  return [...items]
    .sort((left, right) => {
      const leftRate = sortableRate(left.rate)
      const rightRate = sortableRate(right.rate)
      if (leftRate === null && rightRate === null) {
        return left.key.localeCompare(right.key)
      }
      if (leftRate === null) {
        return 1
      }
      if (rightRate === null) {
        return -1
      }
      if (leftRate !== rightRate) {
        return leftRate - rightRate
      }
      return left.key.localeCompare(right.key)
    })
    .slice(0, Math.max(0, limit))
}
