// SPDX-License-Identifier: MIT
import { describe, expect, it } from 'vitest'
import {
  DEFAULT_ITEM_FILTER,
  buildItemDetailBackQuery,
  hasActiveItemFilters,
  itemSortFromTableChange,
  itemSortToTableState,
  parseItemFilter,
  resolveItemListBackTarget,
  serializeItemFilter,
  toEffectiveFilter,
} from './useItemFilter'

describe('useItemFilter 解析 / 序列化', () => {
  it('解析重复 key 与逗号分隔的多值参数，并保留 none 字面量', () => {
    const filter = parseItemFilter({
      type: ['BUG', 'TASK'],
      state: 'todo,doing',
      assignee: 'none',
      module: ['none', '支付'],
      priority: 'P0,P1',
      label: ['回归', '支付,回归'],
      iteration: ['3', 'none'],
      milestone: '8',
      q: '  回调  ',
      createdFrom: '2026-01-01',
      createdTo: '2026-01-31',
      dueFrom: '2026-02-01',
      dueTo: '2026-02-28',
      overdue: 'true',
      pendingVerification: 'true',
      sort: 'priority,asc',
      page: '2',
      size: '50',
    })

    expect(filter).toEqual({
      type: ['BUG', 'TASK'],
      state: ['todo', 'doing'],
      assignee: ['none'],
      module: ['none', '支付'],
      priority: ['P0', 'P1'],
      label: ['回归', '支付'],
      iteration: ['3', 'none'],
      milestone: ['8'],
      q: '回调',
      createdFrom: '2026-01-01',
      createdTo: '2026-01-31',
      dueFrom: '2026-02-01',
      dueTo: '2026-02-28',
      overdue: true,
      pendingVerification: true,
      sort: 'priority,asc',
      page: 2,
      size: 50,
    })
  })

  it('丢弃非法排序、非法页大小、非法类型 / 优先级、overdue=false 与空值', () => {
    const filter = parseItemFilter({
      sort: 'title,asc',
      size: '30',
      page: '0',
      overdue: 'false',
      q: '   ',
      type: ['BUG', 'NOPE'],
      priority: ['P9'],
    })
    expect(filter).toEqual({ type: ['BUG'] })
  })

  it('默认值不写入 URL', () => {
    expect(
      serializeItemFilter({
        sort: DEFAULT_ITEM_FILTER.sort,
        page: DEFAULT_ITEM_FILTER.page,
        size: DEFAULT_ITEM_FILTER.size,
      }),
    ).toEqual({})
  })

  it('序列化多值数组为数组、分页为字符串，并保留 none', () => {
    expect(
      serializeItemFilter({
        type: ['BUG', 'TASK'],
        assignee: ['none'],
        sort: 'priority,asc',
        page: 2,
        size: 50,
        createdFrom: '2026-01-01',
      }),
    ).toEqual({
      type: ['BUG', 'TASK'],
      assignee: ['none'],
      createdFrom: '2026-01-01',
      sort: 'priority,asc',
      page: '2',
      size: '50',
    })
  })

  it('解析 → 序列化往返保持稳定', () => {
    const filter = parseItemFilter({
      type: ['BUG'],
      assignee: ['none'],
      q: '回调',
      overdue: 'true',
      pendingVerification: 'true',
      page: '3',
    })
    const serialized = serializeItemFilter(filter)
    expect(parseItemFilter(serialized)).toEqual(filter)
    expect(serializeItemFilter(parseItemFilter(serialized))).toEqual(serialized)
  })
})

describe('effective 与筛选判定', () => {
  it('请求前补默认值，不改动 URL 来源对象', () => {
    const filter = parseItemFilter({ type: ['BUG'] })
    const effective = toEffectiveFilter(filter)
    expect(effective).toEqual({
      type: ['BUG'],
      sort: 'updatedAt,desc',
      page: 1,
      size: 20,
    })
    expect(filter).toEqual({ type: ['BUG'] })
  })

  it('排序 / 分页不算筛选条件，其余条件算', () => {
    expect(hasActiveItemFilters({ sort: 'priority,asc', page: 2, size: 50 })).toBe(false)
    expect(hasActiveItemFilters({ sort: 'itemKey,asc' })).toBe(false)
    expect(hasActiveItemFilters({ sort: 'state,desc' })).toBe(false)
    expect(hasActiveItemFilters({ type: ['BUG'] })).toBe(true)
    expect(hasActiveItemFilters({ assignee: ['none'] })).toBe(true)
    expect(hasActiveItemFilters({ overdue: true })).toBe(true)
    expect(hasActiveItemFilters({ pendingVerification: true })).toBe(true)
    expect(hasActiveItemFilters({ iteration: ['3'] })).toBe(true)
    expect(hasActiveItemFilters({ milestone: ['none'] })).toBe(true)
  })
})

describe('表头排序 ↔ URL（itemKey / state）', () => {
  it('解析与序列化 itemKey / state 排序值', () => {
    expect(parseItemFilter({ sort: 'itemKey,asc' })).toEqual({ sort: 'itemKey,asc' })
    expect(parseItemFilter({ sort: 'state,desc' })).toEqual({ sort: 'state,desc' })
    expect(serializeItemFilter({ sort: 'itemKey,asc' })).toEqual({ sort: 'itemKey,asc' })
    expect(serializeItemFilter({ sort: 'state,desc' })).toEqual({ sort: 'state,desc' })
  })

  it('表头点击映射为 URL 方向，并可反解回受控箭头状态', () => {
    expect(itemSortFromTableChange('itemKey', 'ascending')).toBe('itemKey,asc')
    expect(itemSortFromTableChange('state', 'descending')).toBe('state,desc')
    expect(itemSortFromTableChange('dueDate', 'ascending')).toBe('dueDate,asc')
    expect(itemSortToTableState('itemKey,asc')).toEqual({
      prop: 'itemKey',
      order: 'ascending',
    })
    expect(itemSortToTableState('state,desc')).toEqual({
      prop: 'state',
      order: 'descending',
    })
    expect(itemSortToTableState(DEFAULT_ITEM_FILTER.sort)).toEqual({
      prop: 'updatedAt',
      order: 'descending',
    })
  })

  it('取消排序回退默认 updatedAt,desc，且默认值不写入 URL', () => {
    expect(itemSortFromTableChange('itemKey', null)).toBe(DEFAULT_ITEM_FILTER.sort)
    expect(itemSortFromTableChange('state', null)).toBe(DEFAULT_ITEM_FILTER.sort)
    expect(itemSortFromTableChange(null, null)).toBe(DEFAULT_ITEM_FILTER.sort)
    // 组件据此把默认排序从 URL 中移除，请求前 effective 再补回默认值。
    expect(serializeItemFilter({ sort: itemSortFromTableChange('itemKey', null) })).toEqual({})
    expect(toEffectiveFilter({}).sort).toBe(DEFAULT_ITEM_FILTER.sort)
  })
})

describe('列表 ↔ 详情返回路径', () => {
  it('把列表 URL 编码进 back，并剔除旧的 back 避免嵌套', () => {
    expect(
      buildItemDetailBackQuery(
        '/projects/PAY/items?type=BUG&page=2&back=%2Fprojects%2FPAY%2Fitems%3Fpage%3D1',
      ),
    ).toEqual({ back: '/projects/PAY/items?type=BUG&page=2' })
  })

  it('默认列表 URL 不附加 back（详情回退结果一致）', () => {
    expect(buildItemDetailBackQuery('/projects/PAY/items')).toEqual({})
    expect(
      buildItemDetailBackQuery('/projects/PAY/items?back=%2Fprojects%2FPAY%2Fitems'),
    ).toEqual({})
  })

  it('还原当前项目列表路径，保留筛选 / 排序 / 分页', () => {
    const listUrl = '/projects/PAY/items?type=BUG&sort=priority%2Casc&page=2&size=50'
    expect(resolveItemListBackTarget(listUrl, 'PAY')).toBe(listUrl)
  })

  it('还原后的 URL 能被筛选解析消费，back 本身不会进入筛选条件', () => {
    const back = buildItemDetailBackQuery('/projects/PAY/items?type=BUG&page=2').back
    expect(back).toBe('/projects/PAY/items?type=BUG&page=2')
    const restored = resolveItemListBackTarget(back, 'PAY')
    expect(restored).not.toBeNull()
    const query = Object.fromEntries(new URL(restored!, 'https://example.com').searchParams)
    expect(parseItemFilter(query)).toEqual({ type: ['BUG'], page: 2 })
    expect(parseItemFilter({ back })).toEqual({})
  })

  it('数组形式只取第一个值', () => {
    expect(resolveItemListBackTarget(['/projects/PAY/items?page=3'], 'PAY')).toBe(
      '/projects/PAY/items?page=3',
    )
  })

  it('拒绝外部 / 协议相对 / 跨项目 / 非列表路径与空值', () => {
    expect(resolveItemListBackTarget(undefined, 'PAY')).toBeNull()
    expect(resolveItemListBackTarget('', 'PAY')).toBeNull()
    expect(resolveItemListBackTarget('https://evil.example.com/projects/PAY/items', 'PAY')).toBeNull()
    expect(resolveItemListBackTarget('//evil.example.com/projects/PAY/items', 'PAY')).toBeNull()
    expect(resolveItemListBackTarget('/projects/OTHER/items?type=BUG', 'PAY')).toBeNull()
    expect(resolveItemListBackTarget('/projects/PAY/board', 'PAY')).toBeNull()
    expect(resolveItemListBackTarget('projects/PAY/items', 'PAY')).toBeNull()
  })
})