// SPDX-License-Identifier: MIT
import { describe, expect, it } from 'vitest'
import {
  GROUP_LABELS,
  RECENT_LIMIT,
  RECENT_STORAGE_PREFIX,
  buildRows,
  filterProjectSwitchQuery,
  moveIndex,
  pushRecent,
  readRecent,
  rememberRecentProject,
  resolveProjectSwitchTarget,
  writeRecent,
  type RecentProject,
} from './projectSwitch'

function memoryStorage(): Storage {
  const map = new Map<string, string>()
  return {
    get length() {
      return map.size
    },
    clear: () => map.clear(),
    getItem: (key: string) => map.get(key) ?? null,
    key: (index: number) => Array.from(map.keys())[index] ?? null,
    removeItem: (key: string) => {
      map.delete(key)
    },
    setItem: (key: string, value: string) => {
      map.set(key, value)
    },
  }
}

describe('pushRecent', () => {
  it('新访问置顶并去重', () => {
    const list = pushRecent([], { key: 'PAY', name: '支付' }, 1)
    const next = pushRecent(list, { key: 'OPS', name: '运维' }, 2)
    const again = pushRecent(next, { key: 'PAY', name: '支付' }, 3)
    expect(again.map((item) => item.key)).toEqual(['PAY', 'OPS'])
    expect(again[0]?.at).toBe(3)
  })

  it(`最多保留 ${RECENT_LIMIT} 条`, () => {
    let list: RecentProject[] = []
    for (let index = 0; index < RECENT_LIMIT + 3; index += 1) {
      list = pushRecent(list, { key: `P${index}`, name: `项目 ${index}` }, index)
    }
    expect(list).toHaveLength(RECENT_LIMIT)
    expect(list[0]?.key).toBe(`P${RECENT_LIMIT + 2}`)
  })
})

describe('readRecent / writeRecent', () => {
  it('写入后可读回', () => {
    const storage = memoryStorage()
    writeRecent(storage, '1', [{ key: 'PAY', name: '支付', at: 1 }])
    expect(readRecent(storage, '1')).toEqual([{ key: 'PAY', name: '支付', at: 1 }])
  })

  it('按用户隔离', () => {
    const storage = memoryStorage()
    writeRecent(storage, '1', [{ key: 'PAY', name: '支付', at: 1 }])
    expect(readRecent(storage, '2')).toEqual([])
  })

  it('损坏数据返回空数组', () => {
    const storage = memoryStorage()
    storage.setItem(RECENT_STORAGE_PREFIX + '1', '{not-json')
    expect(readRecent(storage, '1')).toEqual([])
    storage.setItem(RECENT_STORAGE_PREFIX + '1', '{"a":1}')
    expect(readRecent(storage, '1')).toEqual([])
  })

  it('缺少 storage 或 userId 时安全降级', () => {
    expect(readRecent(undefined, '1')).toEqual([])
    expect(readRecent(memoryStorage(), '')).toEqual([])
    expect(() => writeRecent(undefined, '1', [])).not.toThrow()
  })

  it('过滤字段缺失的记录', () => {
    const storage = memoryStorage()
    storage.setItem(
      RECENT_STORAGE_PREFIX + '1',
      JSON.stringify([{ key: 'PAY', name: '支付' }, { key: 'OPS' }, { name: 'x' }, null]),
    )
    expect(readRecent(storage, '1').map((item) => item.key)).toEqual(['PAY'])
  })
})

describe('buildRows', () => {
  const current = { key: 'PAY', name: '支付平台', status: 'ACTIVE' }
  const recents: RecentProject[] = [
    { key: 'OPS', name: '运维门户', at: 3 },
    { key: 'PAY', name: '支付平台', at: 2 },
  ]

  it('当前项目排第一，且不与最近访问重复', () => {
    const rows = buildRows({ recents, current, results: [], searching: false })
    expect(rows.map((row) => row.key)).toEqual(['PAY', 'OPS'])
    expect(rows[0]).toMatchObject({ group: 'current', current: true })
  })

  it('未搜索时不展示搜索结果段', () => {
    const rows = buildRows({
      recents,
      current,
      results: [{ key: 'NEW', name: '新项目' }],
      searching: false,
    })
    expect(rows.some((row) => row.group === 'search')).toBe(false)
  })

  it('搜索结果去重（当前项目不重复出现）', () => {
    const rows = buildRows({
      recents,
      current,
      results: [
        { key: 'PAY', name: '支付平台', status: 'ACTIVE' },
        { key: 'NEW', name: '新项目', status: 'ACTIVE' },
      ],
      searching: true,
    })
    expect(rows.map((row) => row.key)).toEqual(['PAY', 'OPS', 'NEW'])
  })

  it('全局视图（无当前项目）只显示最近与搜索', () => {
    const rows = buildRows({ recents, current: null, results: [], searching: false })
    expect(rows.map((row) => row.key)).toEqual(['OPS', 'PAY'])
    expect(rows.every((row) => !row.current)).toBe(true)
  })

  it('归档项目带标记', () => {
    const rows = buildRows({
      recents: [],
      current: { key: 'OLD', name: '老系统', status: 'ARCHIVED' },
      results: [],
      searching: false,
    })
    expect(rows[0]?.archived).toBe(true)
  })
})

describe('moveIndex', () => {
  it('循环回绕', () => {
    expect(moveIndex(2, 1, 3)).toBe(0)
    expect(moveIndex(0, -1, 3)).toBe(2)
  })

  it('空列表返回 0', () => {
    expect(moveIndex(4, 1, 0)).toBe(0)
  })
})

describe('resolveProjectSwitchTarget', () => {
  it.each([
    ['project-board', 'project-board'],
    ['project-stats', 'project-stats'],
    ['project-items', 'project-items'],
    ['project-settings', 'project-settings'],
  ])('项目作用域内保留 section：%s', (current, expected) => {
    expect(resolveProjectSwitchTarget(current, {}, 'PAY')).toEqual({
      name: expected,
      params: { projectKey: 'PAY' },
      query: {},
    })
  })

  it('工作项详情降级为目标项目的列表', () => {
    expect(resolveProjectSwitchTarget('project-item-detail', {}, 'OPS')).toMatchObject({
      name: 'project-items',
      params: { projectKey: 'OPS' },
    })
  })

  it('非项目作用域回落到工作项列表', () => {
    for (const name of ['project-list', 'stats', 'notifications', undefined, null, Symbol('x')]) {
      expect(resolveProjectSwitchTarget(name, {}, 'PAY').name).toBe('project-items')
    }
  })

  it('保留 year 等无关 query，丢弃 back', () => {
    const target = resolveProjectSwitchTarget(
      'project-stats',
      { year: '2025', back: '/projects/OLD/items' },
      'PAY',
    )
    expect(target.query).toEqual({ year: '2025' })
  })
})

describe('filterProjectSwitchQuery', () => {
  it('保留筛选与年份参数，丢弃项目相关的 back', () => {
    expect(
      filterProjectSwitchQuery({
        year: '2025',
        type: ['BUG', 'TASK'],
        back: '/projects/OLD/items',
      }),
    ).toEqual({ year: '2025', type: ['BUG', 'TASK'] })
  })

  it('剔除空值与无效数组项', () => {
    expect(
      filterProjectSwitchQuery({
        empty: '',
        none: null,
        blank: [],
        mixed: ['BUG', null, 3, 'TASK'],
      }),
    ).toEqual({ mixed: ['BUG', 'TASK'] })
  })
})

describe('rememberRecentProject', () => {
  it('置顶去重并写回存储', () => {
    const storage = memoryStorage()
    let list = rememberRecentProject(storage, '1', [], { key: 'PAY', name: '支付' }, 1)
    list = rememberRecentProject(storage, '1', list, { key: 'OPS', name: '运维' }, 2)
    list = rememberRecentProject(storage, '1', list, { key: 'PAY', name: '支付' }, 3)
    expect(list.map((item) => item.key)).toEqual(['PAY', 'OPS'])
    expect(list[0]?.at).toBe(3)
    expect(readRecent(storage, '1')).toEqual(list)
  })

  it('项目名称缺失时用 key 兜底', () => {
    const storage = memoryStorage()
    expect(rememberRecentProject(storage, '1', [], { key: 'PAY', name: '  ' }, 1)[0]?.name).toBe(
      'PAY',
    )
    expect(rememberRecentProject(storage, '1', [], { key: 'OPS' }, 1)[0]?.name).toBe('OPS')
  })

  it('名称暂不可用时不覆盖已记录的项目名称', () => {
    const storage = memoryStorage()
    const existing: RecentProject[] = [{ key: 'PAY', name: '支付平台', at: 1 }]
    const next = rememberRecentProject(storage, '1', existing, { key: 'PAY' }, 2)
    expect(next[0]).toEqual({ key: 'PAY', name: '支付平台', at: 2 })
  })

  it('storage / userId 不可用时仍返回内存列表', () => {
    expect(rememberRecentProject(undefined, '', [], { key: 'PAY', name: '支付' }, 1)).toEqual([
      { key: 'PAY', name: '支付', at: 1 },
    ])
  })
})

describe('GROUP_LABELS', () => {
  it('三段都有中文标题', () => {
    expect(GROUP_LABELS.current).toBe('当前项目')
    expect(GROUP_LABELS.recent).toBe('最近访问')
    expect(GROUP_LABELS.search).toBe('搜索结果')
  })
})
