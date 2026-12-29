// SPDX-License-Identifier: MIT
/**
 * 看板数据查询与分组（FR-BOARD-01~03）。
 *
 * 服务端已按泳道 / 状态分组返回；这里只做缓存、空泳道过滤与派生统计，
 * 避免在组件内重复手写 queryKey。
 */
import { computed, type Ref } from 'vue'
import { keepPreviousData, useQuery } from '@tanstack/vue-query'
import { qk } from '@/api/queryKeys'
import {
  fetchBoard,
  type BoardLane,
  type BoardResponse,
  type BoardSort,
  type BoardSwimlane,
  type ItemFilter,
} from '@/api/workitems'

export interface BoardLaneView extends BoardLane {
  /** 完成率（0–100，取整）；无数据时为 0。 */
  percent: number
}

export function useBoardData(
  projectKey: Ref<string>,
  filter: Ref<ItemFilter>,
  swimlane: Ref<BoardSwimlane>,
  sort: Ref<BoardSort>,
) {
  const query = useQuery({
    queryKey: computed(() =>
      qk.board(projectKey.value, filter.value, swimlane.value, sort.value),
    ),
    queryFn: () => fetchBoard(projectKey.value, filter.value, swimlane.value, sort.value),
    enabled: computed(() => Boolean(projectKey.value)),
    placeholderData: keepPreviousData,
  })

  const board = computed<BoardResponse | null>(() => query.data.value ?? null)
  const states = computed(() => board.value?.states ?? [])

  /** 无数据泳道不渲染（需求 §7.2 / P4）。 */
  const lanes = computed<BoardLaneView[]>(() =>
    (board.value?.lanes ?? [])
      .filter(
        (lane) =>
          lane.total > 0 || lane.columns.some((column) => column.items.length > 0),
      )
      .map((lane) => ({
        ...lane,
        percent: lane.total > 0 ? Math.round((lane.done / lane.total) * 100) : 0,
      })),
  )

  const total = computed(() =>
    (board.value?.lanes ?? []).reduce(
      (sum, lane) =>
        sum +
        lane.columns.reduce((laneSum, column) => laneSum + column.items.length, 0),
      0,
    ),
  )

  const isEmpty = computed(
    () => !query.isPending.value && !query.isError.value && total.value === 0,
  )

  return {
    query,
    board,
    states,
    lanes,
    total,
    isEmpty,
    isPending: computed(() => query.isPending.value),
    isError: computed(() => query.isError.value),
    isFetching: computed(() => query.isFetching.value),
    refetch: query.refetch,
  }
}