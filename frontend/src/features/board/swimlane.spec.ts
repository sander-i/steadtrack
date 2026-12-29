// SPDX-License-Identifier: MIT
import { describe, expect, it } from 'vitest'
import {
  allLanesCollapsed,
  collapseAllLanes,
  DEFAULT_EXPANDED_LANES,
  defaultCollapsedLaneKeys,
  deserializeLaneCollapse,
  expandAllLanes,
  isLaneCollapsed,
  laneCollapseKey,
  parseLegacyLaneCollapse,
  readLaneCollapseEntry,
  readLaneCollapseMap,
  reconcileCollapsedLaneKeys,
  resolveLaneCollapseState,
  resolveQuickAssigneeFilter,
  serializeCollapsedLaneKeys,
  sortSwimlanes,
  toggleLaneCollapse,
  type LaneCollapseState,
  type SwimlaneLike,
} from './swimlane'

function lane(key: string | null, total: number, name = key ?? '未指派'): SwimlaneLike {
  return { key, name, total }
}

function collapseState(collapsed: string[], known: string[]): LaneCollapseState {
  return { collapsed: new Set(collapsed), known: new Set(known) }
}

describe('sortSwimlanes', () => {
  it('按 total 倒序排列', () => {
    const sorted = sortSwimlanes([
      lane('u1', 2, '甲'),
      lane('u2', 9, '乙'),
      lane('u3', 5, '丙'),
    ])
    expect(sorted.map((entry) => entry.key)).toEqual(['u2', 'u3', 'u1'])
  })

  it('未指派泳道固定末尾，即使它的工作项最多', () => {
    const sorted = sortSwimlanes([
      lane('none', 20, '未指派'),
      lane('u1', 1, '甲'),
      lane('u2', 8, '乙'),
    ])
    expect(sorted.map((entry) => entry.key)).toEqual(['u2', 'u1', 'none'])
  })

  it('null key 与 none 都视为未指派', () => {
    const sorted = sortSwimlanes([lane(null, 30, '无泳道'), lane('u1', 1, '甲')])
    expect(sorted.map((entry) => entry.key)).toEqual(['u1', null])
  })

  it('数量相同时按名称升序，且不修改入参', () => {
    const input = [lane('u2', 3, '乙'), lane('u1', 3, '甲'), lane('none', 3, '未指派')]
    const sorted = sortSwimlanes(input)
    expect(sorted.map((entry) => entry.name)).toEqual(['甲', '乙', '未指派'])
    expect(input.map((entry) => entry.name)).toEqual(['乙', '甲', '未指派'])
  })
})

describe('defaultCollapsedLaneKeys', () => {
  it('默认只展开前 3 条，其余折叠', () => {
    const lanes = Array.from({ length: 5 }, (_, index) =>
      lane(`u${index + 1}`, 10 - index, `成员${index + 1}`),
    )
    const collapsed = defaultCollapsedLaneKeys(lanes)
    expect(collapsed).toEqual(new Set(['u4', 'u5']))
    expect(DEFAULT_EXPANDED_LANES).toBe(3)
  })

  it('不足 3 条时全部展开', () => {
    expect(defaultCollapsedLaneKeys([lane('u1', 2), lane('u2', 1)])).toEqual(new Set())
  })

  it('未指派在末尾时默认折叠（第 4 条起）', () => {
    const sorted = sortSwimlanes([
      lane('u1', 4),
      lane('u2', 3),
      lane('u3', 2),
      lane('none', 50, '未指派'),
    ])
    const collapsed = defaultCollapsedLaneKeys(sorted)
    expect(collapsed).toEqual(new Set(['none']))
  })
})

describe('reconcileCollapsedLaneKeys', () => {
  it('首次出现时套用默认规则', () => {
    const lanes = [lane('u1', 4), lane('u2', 3), lane('u3', 2), lane('u4', 1)]
    const state = reconcileCollapsedLaneKeys(null, lanes)
    expect(state.known).toEqual(new Set(['u1', 'u2', 'u3', 'u4']))
    expect(state.collapsed).toEqual(new Set(['u4']))
  })

  it('已存在泳道保留用户选择，即使排序后位置变化', () => {
    const previous = collapseState(['u2'], ['u1', 'u2', 'u3', 'u4'])
    const sorted = [lane('u4', 9), lane('u3', 8), lane('u2', 7), lane('u1', 6)]
    const state = reconcileCollapsedLaneKeys(previous, sorted)
    // u2 用户已折叠，仍折叠；u1 用户此前展开，虽落到第 4 位也保持展开。
    expect(state.collapsed).toEqual(new Set(['u2']))
  })

  it('新出现泳道按当前位置套用默认规则，消失泳道被清理', () => {
    const previous = collapseState(['u4'], ['u1', 'u2', 'u3', 'u4'])
    const sorted = [lane('u1', 9), lane('u2', 8), lane('u3', 7), lane('u5', 6)]
    const state = reconcileCollapsedLaneKeys(previous, sorted)
    expect(state.known).toEqual(new Set(['u1', 'u2', 'u3', 'u5']))
    expect(state.collapsed).toEqual(new Set(['u5']))
  })
})

describe('折叠切换', () => {
  it('toggle 双向切换且不修改原状态', () => {
    const state = collapseState([], ['u1'])
    const collapsed = toggleLaneCollapse(state, 'u1')
    expect(isLaneCollapsed(collapsed, 'u1')).toBe(true)
    expect(state.collapsed.size).toBe(0)

    const expanded = toggleLaneCollapse(collapsed, 'u1')
    expect(isLaneCollapsed(expanded, 'u1')).toBe(false)
  })

  it('expandAll / collapseAll / allLanesCollapsed', () => {
    const lanes = [lane('u1', 3), lane('none', 1, '未指派')]
    const initial = reconcileCollapsedLaneKeys(null, lanes)
    expect(allLanesCollapsed(initial, lanes)).toBe(false)

    const collapsed = collapseAllLanes(initial, lanes)
    expect(allLanesCollapsed(collapsed, lanes)).toBe(true)
    expect(isLaneCollapsed(collapsed, null)).toBe(true)

    const expanded = expandAllLanes(collapsed)
    expect(allLanesCollapsed(expanded, lanes)).toBe(false)
    expect(expanded.collapsed.size).toBe(0)
  })

  it('空泳道列表不算「全部折叠」', () => {
    expect(allLanesCollapsed(collapseState([], []), [])).toBe(false)
  })
})

describe('laneCollapseKey', () => {
  it('null 统一映射为 none', () => {
    expect(laneCollapseKey(null)).toBe('none')
    expect(laneCollapseKey('u1')).toBe('u1')
  })
})

describe('laneCollapse 持久化序列化', () => {
  it('序列化为排序后的已折叠 key 数组', () => {
    const state = collapseState(['u3', 'u1'], ['u1', 'u2', 'u3'])
    expect(serializeCollapsedLaneKeys(state)).toEqual(['u1', 'u3'])
    expect(serializeCollapsedLaneKeys(collapseState([], ['u1']))).toEqual([])
  })

  it('反序列化把当前泳道全部视为 known，空数组表示全部展开', () => {
    const lanes = [lane('u1', 3), lane('u2', 2), lane('u3', 1)]
    const expanded = deserializeLaneCollapse([], lanes)
    expect(expanded.collapsed.size).toBe(0)
    expect(expanded.known).toEqual(new Set(['u1', 'u2', 'u3']))

    const collapsed = deserializeLaneCollapse(['u2'], lanes)
    expect(collapsed.collapsed).toEqual(new Set(['u2']))
  })

  it('只接受字符串数组，忽略非法 scope / 值', () => {
    expect(readLaneCollapseMap({})).toEqual({})
    expect(
      readLaneCollapseMap({
        laneCollapse: {
          'PAY:assignee': ['u1', 2],
          'PAY:module': 'u1',
          'PAY:none': [],
        },
      }),
    ).toEqual({ 'PAY:assignee': ['u1'], 'PAY:none': [] })
    expect(readLaneCollapseEntry({ laneCollapse: null }, 'PAY:assignee')).toBeNull()
    expect(
      readLaneCollapseEntry({ laneCollapse: { 'PAY:assignee': [] } }, 'PAY:assignee'),
    ).toEqual([])
  })
})

describe('旧 localStorage 迁移', () => {
  it('解析旧结构，非法值返回 null', () => {
    const parsed = parseLegacyLaneCollapse(
      JSON.stringify({ collapsed: ['u1', 2], known: ['u1', 'u2'] }),
    )
    expect(parsed).toEqual(collapseState(['u1'], ['u1', 'u2']))
    expect(parseLegacyLaneCollapse(null)).toBeNull()
    expect(parseLegacyLaneCollapse('{')).toBeNull()
    expect(parseLegacyLaneCollapse(JSON.stringify({ collapsed: ['u1'] }))).toBeNull()
  })

  it('服务端已有该 scope 时以服务端为准，旧 key 直接清理', () => {
    const lanes = [lane('u1', 4), lane('u2', 3), lane('u3', 2), lane('u4', 1)]
    const resolution = resolveLaneCollapseState({
      settings: { laneCollapse: { 'PAY:assignee': ['u4'] } },
      scope: 'PAY:assignee',
      lanes,
      legacyRaw: JSON.stringify({
        collapsed: ['u1'],
        known: ['u1', 'u2', 'u3', 'u4'],
      }),
      preferencesLoaded: true,
    })
    expect(resolution.state.collapsed).toEqual(new Set(['u4']))
    expect(resolution.migratedCollapsed).toBeNull()
    expect(resolution.clearLegacy).toBe(true)
  })

  it('服务端空数组表示显式全部展开，优先于旧值', () => {
    const lanes = [lane('u1', 4), lane('u2', 3), lane('u3', 2), lane('u4', 1)]
    const resolution = resolveLaneCollapseState({
      settings: { laneCollapse: { 'PAY:assignee': [] } },
      scope: 'PAY:assignee',
      lanes,
      legacyRaw: JSON.stringify({
        collapsed: ['u1', 'u2', 'u3', 'u4'],
        known: ['u1', 'u2', 'u3', 'u4'],
      }),
      preferencesLoaded: true,
    })
    expect(resolution.state.collapsed.size).toBe(0)
    expect(resolution.migratedCollapsed).toBeNull()
    expect(resolution.clearLegacy).toBe(true)
  })

  it('服务端无该 scope 时把旧值迁移成 collapsed 数组', () => {
    const lanes = [lane('u1', 4), lane('u2', 3), lane('u3', 2), lane('u4', 1)]
    const resolution = resolveLaneCollapseState({
      settings: {},
      scope: 'PAY:assignee',
      lanes,
      legacyRaw: JSON.stringify({
        collapsed: ['u2', 'u98'],
        known: ['u1', 'u2', 'u3', 'u4', 'u98'],
      }),
      preferencesLoaded: true,
    })
    // u98 已消失被清理；u3 / u4 在旧 known 中，保持用户此前的展开选择。
    expect(resolution.state.collapsed).toEqual(new Set(['u2']))
    expect(resolution.migratedCollapsed).toEqual(['u2'])
    expect(resolution.clearLegacy).toBe(true)
  })

  it('preferences 未加载完成时只读旧值，不迁移也不清理', () => {
    const lanes = [lane('u1', 4), lane('u2', 3), lane('u3', 2), lane('u4', 1)]
    const resolution = resolveLaneCollapseState({
      settings: {},
      scope: 'PAY:assignee',
      lanes,
      legacyRaw: JSON.stringify({ collapsed: ['u1'], known: ['u1', 'u2', 'u3', 'u4'] }),
      preferencesLoaded: false,
    })
    expect(resolution.state.collapsed).toEqual(new Set(['u1']))
    expect(resolution.migratedCollapsed).toBeNull()
    expect(resolution.clearLegacy).toBe(false)
  })
})

describe('laneCollapse 默认值', () => {
  it('服务端与本地都没有时默认前 3 条展开，且不写回', () => {
    const lanes = [lane('u1', 4), lane('u2', 3), lane('u3', 2), lane('u4', 1)]
    const resolution = resolveLaneCollapseState({
      settings: {},
      scope: 'PAY:assignee',
      lanes,
      legacyRaw: null,
      preferencesLoaded: true,
    })
    expect(resolution.state.collapsed).toEqual(new Set(['u4']))
    expect(resolution.migratedCollapsed).toBeNull()
    expect(resolution.clearLegacy).toBe(false)
  })

  it('旧值损坏时回退默认并清理旧 key', () => {
    const lanes = [lane('u1', 4), lane('u2', 3), lane('u3', 2), lane('u4', 1)]
    const resolution = resolveLaneCollapseState({
      settings: {},
      scope: 'PAY:assignee',
      lanes,
      legacyRaw: '{not-json',
      preferencesLoaded: true,
    })
    expect(resolution.state.collapsed).toEqual(new Set(['u4']))
    expect(resolution.migratedCollapsed).toBeNull()
    expect(resolution.clearLegacy).toBe(true)
  })
})

describe('resolveQuickAssigneeFilter', () => {
  it('无 assignee 参数时为 all', () => {
    expect(resolveQuickAssigneeFilter(undefined, 'u1')).toBe('all')
    expect(resolveQuickAssigneeFilter([], 'u1')).toBe('all')
  })

  it('单值匹配当前用户 / none', () => {
    expect(resolveQuickAssigneeFilter(['u1'], 'u1')).toBe('mine')
    expect(resolveQuickAssigneeFilter(['none'], 'u1')).toBe('unassigned')
  })

  it('其他人或多值组合标记为 custom，不误报成全部', () => {
    expect(resolveQuickAssigneeFilter(['u2'], 'u1')).toBe('custom')
    expect(resolveQuickAssigneeFilter(['u1', 'none'], 'u1')).toBe('custom')
    expect(resolveQuickAssigneeFilter(['u1'], null)).toBe('custom')
  })
})
