// SPDX-License-Identifier: MIT
/**
 * 看板乐观更新的纯函数（架构 §7.6.2）。
 *
 * - `moveCard`：把卡片从源列移到目标列，并同步状态名 / 类别与泳道计数；
 * - `rollbackBoard`：回滚到拖拽前快照（深拷贝，避免引用污染）。
 *
 * 同列排序不调用本模块：FR-BOARD-02 的列内顺序由服务端排序决定。
 */
import type { BoardColumn, BoardLane, BoardResponse, WorkItemResponse } from '@/api/workitems'

export interface MoveCardPayload {
  itemKey: string
  fromStateId: string
  toStateId: string
  fromLaneKey?: string
  toLaneKey?: string
}

export interface BoardItemLocation {
  item: WorkItemResponse
  laneKey: string | null
  stateId: string
}

export function cloneBoard(board: BoardResponse): BoardResponse {
  return JSON.parse(JSON.stringify(board)) as BoardResponse
}

export function rollbackBoard(snapshot: BoardResponse | undefined): BoardResponse | undefined {
  return snapshot ? cloneBoard(snapshot) : undefined
}

export function boardItemCount(board: BoardResponse | undefined | null): number {
  if (!board) {
    return 0
  }
  return board.lanes.reduce(
    (total, lane) => total + lane.columns.reduce((sum, column) => sum + column.items.length, 0),
    0,
  )
}

export function findBoardItem(
  board: BoardResponse | undefined | null,
  itemKey: string,
): BoardItemLocation | null {
  if (!board) {
    return null
  }
  for (const lane of board.lanes) {
    for (const column of lane.columns) {
      const item = column.items.find((entry) => entry.itemKey === itemKey)
      if (item) {
        return { item, laneKey: lane.key, stateId: column.stateId }
      }
    }
  }
  return null
}

function findColumn(lane: BoardLane, stateId: string): BoardColumn | undefined {
  return lane.columns.find((column) => column.stateId === stateId)
}

function findLaneForItem(board: BoardResponse, itemKey: string): BoardLane | undefined {
  return board.lanes.find((lane) =>
    lane.columns.some((column) => column.items.some((item) => item.itemKey === itemKey)),
  )
}

/**
 * 返回新的 BoardResponse；找不到源 / 目标时返回原样深拷贝。
 * 纯函数，便于拖拽回滚单测。
 */
export function moveCard(board: BoardResponse, payload: MoveCardPayload): BoardResponse {
  if (payload.fromStateId === payload.toStateId && payload.fromLaneKey === payload.toLaneKey) {
    return cloneBoard(board)
  }

  const next = cloneBoard(board)
  const sourceLane =
    (payload.fromLaneKey
      ? next.lanes.find((lane) => lane.key === payload.fromLaneKey)
      : undefined) ?? findLaneForItem(next, payload.itemKey)
  if (!sourceLane) {
    return next
  }
  const sourceColumn = findColumn(sourceLane, payload.fromStateId)
  const itemIndex = sourceColumn?.items.findIndex((item) => item.itemKey === payload.itemKey) ?? -1
  if (!sourceColumn || itemIndex < 0) {
    return next
  }
  const [item] = sourceColumn.items.splice(itemIndex, 1)
  if (!item) {
    return next
  }

  const targetLane =
    (payload.toLaneKey ? next.lanes.find((lane) => lane.key === payload.toLaneKey) : undefined) ??
    sourceLane
  let targetColumn = findColumn(targetLane, payload.toStateId)
  if (!targetColumn) {
    targetColumn = { stateId: payload.toStateId, items: [] }
    targetLane.columns.push(targetColumn)
  }

  const state = next.states.find((entry) => entry.id === payload.toStateId)
  const wasDone = item.stateCategory === 'done'
  const willBeDone = state?.category === 'done'
  const estimate = item.estimateHours ?? 0

  if (state) {
    item.stateId = state.id
    item.stateName = state.name
    item.stateCategory = state.category
  }
  targetColumn.items.push(item)

  if (targetLane.key === sourceLane.key) {
    if (wasDone !== willBeDone) {
      targetLane.done += willBeDone ? 1 : -1
    }
  } else {
    sourceLane.total = Math.max(0, sourceLane.total - 1)
    sourceLane.estimateHours = Math.max(0, sourceLane.estimateHours - estimate)
    if (wasDone) {
      sourceLane.done = Math.max(0, sourceLane.done - 1)
    }
    targetLane.total += 1
    targetLane.estimateHours += estimate
    if (willBeDone) {
      targetLane.done += 1
    }
  }

  return next
}