// SPDX-License-Identifier: MIT
import { describe, expect, it } from 'vitest'
import type { BoardResponse, WorkItemResponse } from '@/api/workitems'
import { cloneBoard, findBoardItem, moveCard, rollbackBoard } from './boardUtils'

function item(itemKey: string, stateId: string, overrides: Partial<WorkItemResponse> = {}): WorkItemResponse {
  return {
    id: itemKey,
    itemKey,
    projectKey: 'PAY',
    seq: '1',
    type: 'TASK',
    title: itemKey,
    description: '',
    stateId,
    stateName: stateId === 's1' ? '待办' : stateId === 's2' ? '进行中' : '已完成',
    stateCategory: stateId === 's1' ? 'todo' : stateId === 's2' ? 'doing' : 'done',
    stateVerification: false,
    priority: 'P2',
    severity: null,
    assigneeId: 'u1',
    assigneeName: '甲',
    assigneeAvatarUrl: null,
    reporterId: 'u1',
    reporterName: '甲',
    module: null,
    labels: [],
    estimateHours: 2,
    startDate: null,
    dueDate: null,
    affectedScope: null,
    fixVersion: null,
    version: '1',
    closedAt: null,
    createdAt: '2026-12-01T00:00:00Z',
    updatedAt: '2026-12-01T00:00:00Z',
    deletedAt: null,
    parentId: null,
    parentKey: null,
    parentTitle: null,
    parentChain: [],
    childDone: 0,
    childTotal: 0,
    childPercent: 0,
    commentCount: 0,
    iterationId: null,
    iterationName: null,
    milestoneId: null,
    milestoneName: null,
    worklogHours: 0,
    ...overrides,
  }
}

function board(): BoardResponse {
  return {
    states: [
      { id: 's1', name: '待办', category: 'todo', sort: 1 },
      { id: 's2', name: '进行中', category: 'doing', sort: 2 },
      { id: 's3', name: '已完成', category: 'done', sort: 3 },
    ],
    lanes: [
      {
        key: 'u1',
        name: '甲',
        avatarUrl: null,
        total: 3,
        done: 1,
        estimateHours: 12,
        columns: [
          { stateId: 's1', items: [item('PAY-1', 's1', { estimateHours: 2 }), item('PAY-2', 's1', { estimateHours: 4 })] },
          { stateId: 's2', items: [] },
          { stateId: 's3', items: [item('PAY-3', 's3', { estimateHours: 6 })] },
        ],
      },
    ],
  }
}

describe('看板 moveCard 乐观更新', () => {
  it('同泳道跨列移动：更新状态名 / 类别，不改变总数，done 随类别变化', () => {
    const next = moveCard(board(), {
      itemKey: 'PAY-3',
      fromStateId: 's3',
      toStateId: 's2',
      fromLaneKey: 'u1',
      toLaneKey: 'u1',
    })

    const lane = next.lanes[0]!
    expect(lane.total).toBe(3)
    expect(lane.done).toBe(0)
    expect(lane.columns.find((column) => column.stateId === 's2')?.items.map((entry) => entry.itemKey)).toEqual([
      'PAY-3',
    ])
    const movedColumn = lane.columns.find((column) => column.stateId === 's2')
    expect(movedColumn).toBeDefined()
    const moved = movedColumn!.items[0]!
    expect(moved.stateName).toBe('进行中')
    expect(moved.stateCategory).toBe('doing')
    expect(lane.columns.find((column) => column.stateId === 's3')?.items).toEqual([])
  })

  it('todo → doing 不改变 done 数；todo → done 增加 done 数', () => {
    const toDoing = moveCard(board(), {
      itemKey: 'PAY-1',
      fromStateId: 's1',
      toStateId: 's2',
      fromLaneKey: 'u1',
      toLaneKey: 'u1',
    })
    expect(toDoing.lanes[0]!.done).toBe(1)

    const toDone = moveCard(board(), {
      itemKey: 'PAY-1',
      fromStateId: 's1',
      toStateId: 's3',
      fromLaneKey: 'u1',
      toLaneKey: 'u1',
    })
    expect(toDone.lanes[0]!.done).toBe(2)
  })

  it('跨泳道移动同步两个泳道的 total / done / estimateHours', () => {
    const source = board()
    source.lanes.push({
      key: 'u2',
      name: '乙',
      avatarUrl: null,
      total: 1,
      done: 0,
      estimateHours: 3,
      columns: [
        { stateId: 's1', items: [] },
        { stateId: 's2', items: [] },
        { stateId: 's3', items: [item('PAY-9', 's3', { estimateHours: 3, assigneeId: 'u2' })] },
      ],
    })
    source.lanes[0]!.total = 2
    source.lanes[0]!.done = 0
    source.lanes[0]!.estimateHours = 6
    source.lanes[0]!.columns = [
      { stateId: 's1', items: [item('PAY-1', 's1'), item('PAY-2', 's1')] },
      { stateId: 's2', items: [] },
      { stateId: 's3', items: [] },
    ]

    const next = moveCard(source, {
      itemKey: 'PAY-1',
      fromStateId: 's1',
      toStateId: 's2',
      fromLaneKey: 'u1',
      toLaneKey: 'u2',
    })

    expect(next.lanes[0]!.total).toBe(1)
    expect(next.lanes[0]!.estimateHours).toBe(4)
    expect(next.lanes[1]!.total).toBe(2)
    expect(next.lanes[1]!.estimateHours).toBe(5)
    expect(next.lanes[1]!.columns.find((column) => column.stateId === 's2')?.items[0]?.itemKey).toBe(
      'PAY-1',
    )
  })

  it('找不到卡片时返回原样深拷贝', () => {
    const original = board()
    const next = moveCard(original, {
      itemKey: 'NOPE',
      fromStateId: 's1',
      toStateId: 's2',
      fromLaneKey: 'u1',
      toLaneKey: 'u1',
    })
    expect(next).toEqual(original)
    expect(next).not.toBe(original)
  })
})

describe('回滚与定位', () => {
  it('rollbackBoard 返回深拷贝，不污染快照', () => {
    const snapshot = board()
    const restored = rollbackBoard(snapshot)!
    restored.lanes[0]!.columns[0]!.items.pop()
    expect(snapshot.lanes[0]!.columns[0]!.items).toHaveLength(2)
  })

  it('rollbackBoard(undefined) 返回 undefined', () => {
    expect(rollbackBoard(undefined)).toBeUndefined()
  })

  it('findBoardItem 返回泳道与状态', () => {
    expect(findBoardItem(board(), 'PAY-3')).toMatchObject({
      laneKey: 'u1',
      stateId: 's3',
      item: { itemKey: 'PAY-3' },
    })
    expect(findBoardItem(board(), 'NOPE')).toBeNull()
  })

  it('cloneBoard 深拷贝', () => {
    const original = board()
    const cloned = cloneBoard(original)
    cloned.lanes[0]!.columns[0]!.items.pop()
    expect(original.lanes[0]!.columns[0]!.items).toHaveLength(2)
  })
})