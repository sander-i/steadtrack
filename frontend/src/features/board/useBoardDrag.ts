// SPDX-License-Identifier: MIT
/**
 * 看板拖拽与乐观更新（架构 §7.6.2 / FR-BOARD-01）。
 *
 * - 列内排序已在 BoardColumn 禁用（sort=false，顺序以服务端为准）；
 *   此处的同列守卫仅作兜底，不发请求；
 * - 跨列：写 board 缓存 → PATCH（If-Match）→ 成功失效重取；
 * - 失败：回滚快照；4003 时提示并弹出冲突弹窗；
 * - 同一卡片写请求串行化，拖拽期间 ui.dragging 禁其它写操作。
 */
import { computed, ref, type Ref } from 'vue'
import { useQueryClient } from '@tanstack/vue-query'
import { ElMessage } from 'element-plus'
import { qk } from '@/api/queryKeys'
import { invalidateBoard, invalidateItem, invalidateItemLists } from '@/api/invalidation'
import { ApiError } from '@/api/types'
import {
  fetchWorkItem,
  patchWorkItem,
  type BoardResponse,
  type BoardSort,
  type BoardSwimlane,
  type ItemFilter,
  type VersionConflictDetails,
} from '@/api/workitems'
import { useUiStore } from '@/stores/ui'
import { cloneBoard, moveCard, rollbackBoard } from '@/features/board/boardUtils'

export interface BoardDragEndPayload {
  itemKey: string
  version: string
  fromStateId: string
  toStateId: string
  fromLaneKey: string
  toLaneKey: string
  /** 目标状态名，用于成功 Toast 与冲突弹窗。 */
  toStateName: string
}

export interface BoardConflictState {
  itemKey: string
  mineStateName: string
  theirsStateName: string
  myVersion: string
  currentVersion: string
  lastModifiedAt: string | null
}

export function useBoardDrag(
  projectKey: Ref<string>,
  filter: Ref<ItemFilter>,
  swimlane: Ref<BoardSwimlane>,
  sort: Ref<BoardSort>,
) {
  const queryClient = useQueryClient()
  const ui = useUiStore()

  const boardKey = computed(() =>
    qk.board(projectKey.value, filter.value, swimlane.value, sort.value),
  )

  const pendingKeys = ref<Set<string>>(new Set())
  const chains = new Map<string, Promise<void>>()
  const conflict = ref<BoardConflictState | null>(null)

  function isItemPending(itemKey: string): boolean {
    return pendingKeys.value.has(itemKey)
  }

  function beginDrag(): void {
    ui.setDragging(true)
  }

  function finishIfIdle(): void {
    if (pendingKeys.value.size === 0) {
      ui.setDragging(false)
    }
  }

  async function runPatch(payload: BoardDragEndPayload, refreshVersion: boolean): Promise<void> {
    let version = payload.version
    if (refreshVersion) {
      // 仅当同一卡片已有本端写请求在途时刷新版本（串行化）；
      // 首次拖拽必须使用用户看到的版本，才能让服务端正确检出他人修改（409）。
      try {
        const latest = await fetchWorkItem(payload.itemKey)
        version = latest.version
      } catch {
        // 版本探测失败时继续用拖拽时的版本；服务端会以 409 兜底。
      }
    }
    await patchWorkItem(payload.itemKey, { stateId: payload.toStateId }, version)
    invalidateBoard(queryClient, projectKey.value)
    invalidateItemLists(queryClient, projectKey.value)
    invalidateItem(queryClient, payload.itemKey, { events: true })
    ElMessage.success(`${payload.itemKey} 已移至「${payload.toStateName}」`)
  }

  async function handleConflict(error: ApiError, payload: BoardDragEndPayload): Promise<void> {
    ElMessage.warning('该任务已被他人修改，已回弹到最新状态')
    invalidateItem(queryClient, payload.itemKey, { events: true })
    invalidateBoard(queryClient, projectKey.value)

    const details = (error.details ?? {}) as Partial<VersionConflictDetails>
    let theirsStateName = '最新状态'
    let currentVersion = String(details.currentVersion ?? '')
    let lastModifiedAt = details.lastModifiedAt ?? null
    try {
      const latest = await fetchWorkItem(payload.itemKey)
      theirsStateName = latest.stateName
      currentVersion = latest.version
      lastModifiedAt = latest.updatedAt
    } catch {
      // 详情不可读时仍展示已知版本信息。
    }

    conflict.value = {
      itemKey: payload.itemKey,
      mineStateName: payload.toStateName,
      theirsStateName,
      myVersion: String(details.yourVersion ?? payload.version),
      currentVersion,
      lastModifiedAt,
    }
  }

  /** 跨列拖拽结束后调用；同列排序已禁用，同列事件仅结束拖拽态作兜底。 */
  function onDragEnd(payload: BoardDragEndPayload): void {
    if (payload.fromStateId === payload.toStateId) {
      finishIfIdle()
      return
    }

    const key = boardKey.value
    const cached = queryClient.getQueryData<BoardResponse>(key)
    const snapshot = cached ? cloneBoard(cached) : undefined
    if (cached) {
      queryClient.setQueryData(key, moveCard(cached, payload))
    }

    const chained = chains.has(payload.itemKey)
    pendingKeys.value = new Set([...pendingKeys.value, payload.itemKey])

    const task = (async () => {
      try {
        if (chained) {
          // 同一卡片已有写请求在途：等待前序完成后再取最新版本，避免必然 409。
          const previous = chains.get(payload.itemKey)
          if (previous) {
            await previous.catch(() => undefined)
          }
        }
        await runPatch(payload, chained)
      } catch (error) {
        queryClient.setQueryData(key, rollbackBoard(snapshot))
        if (error instanceof ApiError && error.code === 4003) {
          await handleConflict(error, payload)
        } else {
          invalidateBoard(queryClient, projectKey.value)
        }
      } finally {
        const next = new Set(pendingKeys.value)
        next.delete(payload.itemKey)
        pendingKeys.value = next
        finishIfIdle()
      }
    })()

    chains.set(payload.itemKey, task)
    void task.finally(() => {
      if (chains.get(payload.itemKey) === task) {
        chains.delete(payload.itemKey)
      }
    })
  }

  function dismissConflict(): void {
    conflict.value = null
  }

  function refreshConflict(): void {
    if (conflict.value) {
      invalidateItem(queryClient, conflict.value.itemKey, { events: true })
    }
    invalidateBoard(queryClient, projectKey.value)
    conflict.value = null
  }

  return {
    boardKey,
    pendingKeys,
    isItemPending,
    beginDrag,
    finishIfIdle,
    onDragEnd,
    conflict,
    dismissConflict,
    refreshConflict,
  }
}