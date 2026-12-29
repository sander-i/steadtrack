<script setup lang="ts">
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { RouterLink, useRoute, useRouter, type LocationQueryRaw } from 'vue-router'
import { useMutation, useQuery, useQueryClient } from '@tanstack/vue-query'
import { ElMessage } from 'element-plus'
import type { DraggableEvent } from 'vue-draggable-plus'
import { fetchProjectRole, listMembers, listStates } from '@/api/projects'
import { listIterations, listMilestones } from '@/api/iterations'
import { iterationKeys, milestoneKeys, qk } from '@/api/queryKeys'
import { invalidateBoard, invalidateItemLists } from '@/api/invalidation'
import {
  createWorkItem,
  patchWorkItem,
  type BoardColumn as BoardColumnData,
  type BoardResponse,
  type BoardSort,
  type BoardSwimlane,
  type BoardState,
  type ItemFilter,
  type WorkItemPriority,
  type WorkItemResponse,
  type WorkItemType,
} from '@/api/workitems'
import { FILTER_NONE, DEFAULT_ITEM_FILTER, parseItemFilter, serializeItemFilter } from '@/composables/useItemFilter'
import { useProjectContext } from '@/features/project/useProjectContext'
import { isArchivedProject } from '@/features/project/projectPermissions'
import { canCreateItem, canEditItem } from '@/features/workitem/itemPermissions'
import {
  formatDateTime,
  initialOf,
  WORK_ITEM_PRIORITY_OPTIONS,
  WORK_ITEM_TYPE_OPTIONS,
} from '@/features/workitem/itemFormat'
import { useAuthStore } from '@/stores/auth'
import { usePreferencesStore } from '@/stores/preferences'
import { useUiStore } from '@/stores/ui'
import BoardColumn from '@/features/board/BoardColumn.vue'
import FilterChips from '@/features/board/FilterChips.vue'
import SavedViewBar from '@/features/workitem/SavedViewBar.vue'
import type { ViewPreset } from '@/features/workitem/savedViews'
import { usePeek } from '@/features/workitem/usePeek'
import type { BoardFilterChip } from '@/features/board/filterChips'
import { cloneBoard, findBoardItem } from '@/features/board/boardUtils'
import {
  allLanesCollapsed,
  collapseAllLanes,
  expandAllLanes,
  isLaneCollapsed,
  laneCollapseKey,
  readLaneCollapseMap,
  reconcileCollapsedLaneKeys,
  resolveLaneCollapseState,
  resolveQuickAssigneeFilter,
  serializeCollapsedLaneKeys,
  sortSwimlanes,
  toggleLaneCollapse,
  type LaneCollapseState,
  type QuickAssigneeFilter,
} from '@/features/board/swimlane'
import { useBoardData, type BoardLaneView } from '@/features/board/useBoardData'
import { useBoardDrag } from '@/features/board/useBoardDrag'

/**
 * 看板（P4 / FR-BOARD-01~03）。
 *
 * 泳道 / 排序 / 筛选均同步 URL；拖拽跨列才发 PATCH，失败回滚 + 409 冲突弹窗。
 */
const route = useRoute()
const router = useRouter()
const queryClient = useQueryClient()
const auth = useAuthStore()
const prefs = usePreferencesStore()
const ui = useUiStore()
const { projectKey, project } = useProjectContext()
const { openPeek } = usePeek()

const isReadOnly = computed(() => isArchivedProject(project.value))

const routeFilter = computed<ItemFilter>(() =>
  parseItemFilter(route.query as unknown as Record<string, unknown>),
)

/** 看板只发送筛选类参数；分页 / 列表排序不参与。 */
const boardFilter = computed<ItemFilter>(() => {
  const filter = routeFilter.value
  return {
    type: filter.type,
    state: filter.state,
    assignee: filter.assignee,
    module: filter.module,
    priority: filter.priority,
    label: filter.label,
    q: filter.q,
    createdFrom: filter.createdFrom,
    createdTo: filter.createdTo,
    dueFrom: filter.dueFrom,
    dueTo: filter.dueTo,
    overdue: filter.overdue,
    pendingVerification: filter.pendingVerification,
    iteration: filter.iteration,
    milestone: filter.milestone,
  }
})

function replaceBoardQuery(patch: Record<string, string | string[] | undefined>): void {
  const query: LocationQueryRaw = { ...route.query }
  for (const [key, value] of Object.entries(patch)) {
    if (value === undefined || value === '' || (Array.isArray(value) && value.length === 0)) {
      delete query[key]
    } else {
      query[key] = value
    }
  }
  void router.replace({ query })
}

const swimlane = computed<BoardSwimlane>({
  get: () => {
    const value = route.query.swimlane
    return value === 'assignee' || value === 'module' ? value : 'none'
  },
  set: (value) => replaceBoardQuery({ swimlane: value === 'none' ? undefined : value }),
})

const boardSort = computed<BoardSort>({
  get: () => {
    const value = route.query.sort
    return value === 'updatedAt' || value === 'dueDate' ? value : 'priority'
  },
  set: (value) => replaceBoardQuery({ sort: value === 'priority' ? undefined : value }),
})

const { board, isPending, isError, isFetching, refetch } = useBoardData(
  projectKey,
  boardFilter,
  swimlane,
  boardSort,
)

const draggingKey = ref<string | null>(null)
const dropTarget = ref<string | null>(null)

/** 本地可拖拽副本：VueDraggable 直接改列内数组，查询结果变化时整体同步。 */
const boardModel = ref<BoardResponse | null>(null)
watch(
  board,
  (value) => {
    boardModel.value = value ? cloneBoard(value) : null
    if (!ui.dragging) {
      dropTarget.value = null
    }
  },
  { immediate: true },
)

const modelStates = computed<BoardState[]>(() => boardModel.value?.states ?? [])
const modelLanes = computed<BoardLaneView[]>(() =>
  (boardModel.value?.lanes ?? [])
    .filter((lane) => lane.total > 0 || lane.columns.some((column) => column.items.length > 0))
    .map((lane) => ({
      ...lane,
      percent: lane.total > 0 ? Math.round((lane.done / lane.total) * 100) : 0,
    })),
)
const boardTotal = computed(() =>
  modelLanes.value.reduce(
    (sum, lane) =>
      sum + lane.columns.reduce((laneSum, column) => laneSum + column.items.length, 0),
    0,
  ),
)

const singleLane = computed(() => modelLanes.value[0] ?? null)

interface ColumnEntry {
  state: BoardState
  column: BoardColumnData
}

function columnsFor(lane: BoardLaneView): ColumnEntry[] {
  return modelStates.value.map((state) => ({
    state,
    column: lane.columns.find((column) => column.stateId === state.id) ?? {
      stateId: state.id,
      items: [],
    },
  }))
}

const singleColumns = computed<ColumnEntry[]>(() => {
  if (singleLane.value) {
    return columnsFor(singleLane.value)
  }
  return modelStates.value.map((state) => ({
    state,
    column: { stateId: state.id, items: [] },
  }))
})

// ---------------------------------------------------------------------------
// 泳道折叠（P3）
// ---------------------------------------------------------------------------
/** 泳道排序只影响展示顺序，不改变服务端数据。 */
const sortedLanes = computed(() => sortSwimlanes(modelLanes.value))

/** 旧版 localStorage key 前缀；仅用于迁移到 boardSettings 后清理。 */
const LANE_COLLAPSE_STORAGE_PREFIX = 'steadtrack:board:lane-collapse:'
/** 折叠状态按「项目 + 泳道模式」隔离，存 boardSettings.laneCollapse。 */
const laneScope = computed(() => `${projectKey.value}:${swimlane.value}`)
/**
 * 当前泳道数据实际所属的 scope。查询使用 keepPreviousData，切换项目 / 泳道模式后
 * 会短暂保留旧数据；用它避免把旧模式的泳道 key 写进新 scope 的折叠状态。
 */
const laneDataScope = ref('')
const collapseByScope = new Map<string, LaneCollapseState>()
const laneCollapseState = ref<LaneCollapseState>({
  collapsed: new Set<string>(),
  known: new Set<string>(),
})
/** 用户在当前 scope 手动改过折叠状态：优先于服务端 / 本地的读取结果。 */
const userTouchedScopes = new Set<string>()
/** preferences 加载完成前的写回暂存，避免提前 PUT 覆盖服务端其它看板设置。 */
const pendingCollapseWrites = new Map<string, string[]>()

onMounted(() => {
  void prefs.ensureLoaded()
})

watch(
  board,
  () => {
    laneDataScope.value = laneScope.value
  },
  { immediate: true },
)

function readLegacyCollapseRaw(scope: string): string | null {
  if (typeof window === 'undefined') {
    return null
  }
  try {
    return window.localStorage.getItem(LANE_COLLAPSE_STORAGE_PREFIX + scope)
  } catch {
    return null
  }
}

function removeLegacyCollapse(scope: string): void {
  if (typeof window === 'undefined') {
    return
  }
  try {
    window.localStorage.removeItem(LANE_COLLAPSE_STORAGE_PREFIX + scope)
  } catch {
    // 隐私模式 / 配额不足时无需清理。
  }
}

/** 写入 boardSettings.laneCollapse[scope]；preferences 未加载时先暂存。 */
function writeLaneCollapse(scope: string, collapsedKeys: readonly string[]): void {
  if (!prefs.loaded) {
    pendingCollapseWrites.set(scope, [...collapsedKeys])
    return
  }
  pendingCollapseWrites.delete(scope)
  const map = readLaneCollapseMap(prefs.boardSettings)
  map[scope] = [...collapsedKeys]
  prefs.setBoardSettings({ laneCollapse: map })
}

watch(
  () => prefs.loaded,
  (loaded) => {
    if (!loaded) {
      return
    }
    for (const [scope, collapsedKeys] of pendingCollapseWrites) {
      writeLaneCollapse(scope, collapsedKeys)
    }
    pendingCollapseWrites.clear()
  },
)

watch(
  [
    laneScope,
    laneDataScope,
    () => sortedLanes.value.map((lane) => laneCollapseKey(lane.key)).join('|'),
    () => prefs.loaded,
    () => prefs.boardSettings,
  ],
  () => {
    if (swimlane.value === 'none') {
      laneCollapseState.value = { collapsed: new Set(), known: new Set() }
      return
    }
    // 新模式 / 新项目的泳道数据尚未返回：保留旧状态，避免覆盖已持久化的选择。
    if (laneScope.value !== laneDataScope.value) {
      return
    }
    // 数据未返回时保持空状态，避免用空泳道集合覆盖已持久化的选择。
    if (sortedLanes.value.length === 0) {
      laneCollapseState.value = { collapsed: new Set(), known: new Set() }
      return
    }

    const scope = laneScope.value
    const previous = collapseByScope.get(scope)
    if (userTouchedScopes.has(scope) && previous) {
      const state = reconcileCollapsedLaneKeys(previous, sortedLanes.value)
      laneCollapseState.value = state
      collapseByScope.set(scope, state)
      return
    }

    const resolution = resolveLaneCollapseState({
      settings: prefs.boardSettings,
      scope,
      lanes: sortedLanes.value,
      legacyRaw: readLegacyCollapseRaw(scope),
      preferencesLoaded: prefs.loaded,
    })
    laneCollapseState.value = resolution.state
    collapseByScope.set(scope, resolution.state)
    if (resolution.migratedCollapsed) {
      writeLaneCollapse(scope, resolution.migratedCollapsed)
    }
    if (resolution.clearLegacy) {
      removeLegacyCollapse(scope)
    }
  },
  { immediate: true },
)

function laneCollapsed(lane: { key: string | null }): boolean {
  return isLaneCollapsed(laneCollapseState.value, lane.key)
}

/** 用户操作入口：更新内存态、标记 scope 已手改，并防抖写入服务端偏好。 */
function commitLaneCollapse(state: LaneCollapseState): void {
  const scope = laneScope.value
  laneCollapseState.value = state
  collapseByScope.set(scope, state)
  userTouchedScopes.add(scope)
  writeLaneCollapse(scope, serializeCollapsedLaneKeys(state))
}

function toggleLane(laneKey: string | null): void {
  if (laneScope.value !== laneDataScope.value) {
    return
  }
  commitLaneCollapse(toggleLaneCollapse(laneCollapseState.value, laneKey))
}

function expandAllLaneRows(): void {
  if (laneScope.value !== laneDataScope.value) {
    return
  }
  commitLaneCollapse(expandAllLanes(laneCollapseState.value))
}

function collapseAllLaneRows(): void {
  if (laneScope.value !== laneDataScope.value) {
    return
  }
  commitLaneCollapse(collapseAllLanes(laneCollapseState.value, sortedLanes.value))
}

const hasCollapsedLanes = computed(() => sortedLanes.value.some((lane) => laneCollapsed(lane)))
const lanesAllCollapsed = computed(() =>
  allLanesCollapsed(laneCollapseState.value, sortedLanes.value),
)

// ---------------------------------------------------------------------------
// 权限 / 成员
// ---------------------------------------------------------------------------
const roleQuery = useQuery({
  queryKey: computed(() => qk.projectRole(projectKey.value)),
  queryFn: () => fetchProjectRole(projectKey.value),
  enabled: computed(() => Boolean(projectKey.value)),
})
const role = computed(() => roleQuery.data.value?.role ?? null)
const canCreate = computed(() => canCreateItem(role.value, isReadOnly.value))

const membersQuery = useQuery({
  queryKey: computed(() => qk.members(projectKey.value)),
  queryFn: () => listMembers(projectKey.value),
  enabled: computed(() => Boolean(projectKey.value)),
})
const members = computed(() => membersQuery.data.value ?? [])
const statesQuery = useQuery({
  queryKey: computed(() => qk.states(projectKey.value)),
  queryFn: () => listStates(projectKey.value),
  enabled: computed(() => Boolean(projectKey.value)),
})
/** 状态筛选选项来自独立的状态查询：看板响应在筛选后只返回选中列。 */
const stateOptions = computed(() =>
  [...(statesQuery.data.value ?? [])].sort(
    (left, right) => left.sort - right.sort || left.name.localeCompare(right.name, 'zh-CN'),
  ),
)
const assigneeOptions = computed(() => [
  ...members.value.map((member) => ({
    value: member.userId,
    label: member.displayName,
    avatarUrl: member.avatarUrl,
  })),
  { value: 'none', label: '未指派', avatarUrl: null },
])

/** 迭代 / 里程碑字典：只有 URL 带对应筛选时才需要，用于 chips 文案映射。 */
const iterationsQuery = useQuery({
  queryKey: computed(() => iterationKeys.list(projectKey.value)),
  queryFn: () => listIterations(projectKey.value),
  enabled: computed(
    () => Boolean(projectKey.value) && Boolean(routeFilter.value.iteration?.length),
  ),
})
const milestonesQuery = useQuery({
  queryKey: computed(() => milestoneKeys.list(projectKey.value)),
  queryFn: () => listMilestones(projectKey.value),
  enabled: computed(
    () => Boolean(projectKey.value) && Boolean(routeFilter.value.milestone?.length),
  ),
})
const stateNameById = computed<Record<string, string>>(() =>
  Object.fromEntries(stateOptions.value.map((state) => [state.id, state.name])),
)
const memberNameById = computed<Record<string, string>>(() =>
  Object.fromEntries(members.value.map((member) => [member.userId, member.displayName])),
)
const iterationNameById = computed<Record<string, string>>(() =>
  Object.fromEntries((iterationsQuery.data.value ?? []).map((row) => [row.id, row.name])),
)
const milestoneNameById = computed<Record<string, string>>(() =>
  Object.fromEntries((milestonesQuery.data.value ?? []).map((row) => [row.id, row.name])),
)

function canDragItem(item: WorkItemResponse): boolean {
  return (
    !ui.dragging &&
    canEditItem({
      role: role.value,
      userId: auth.user?.id ?? null,
      item,
      projectArchived: isReadOnly.value,
    })
  )
}

// ---------------------------------------------------------------------------
// 拖拽
// ---------------------------------------------------------------------------
const {
  pendingKeys,
  beginDrag,
  finishIfIdle,
  onDragEnd,
  conflict,
  dismissConflict,
  refreshConflict,
} = useBoardDrag(projectKey, boardFilter, swimlane, boardSort)

function dropKey(laneKey: string, stateId: string): string {
  return `${laneKey}:${stateId}`
}

function clearDropTarget(key: string): void {
  if (dropTarget.value === key) {
    dropTarget.value = null
  }
}

let lastDragEndAt = 0

function openItem(itemKey: string): void {
  // 拖拽过程中 / 刚结束时浏览器仍可能触发 click，屏蔽避免误进详情。
  if (ui.dragging || Date.now() - lastDragEndAt < 300) {
    return
  }
  openPeek(itemKey)
}

const defaultStateId = computed(() => modelStates.value[0]?.id ?? '')

function onColumnDragStart(payload: { itemKey: string }): void {
  draggingKey.value = payload.itemKey
  beginDrag()
}

function onColumnDragEnd(
  laneKey: string,
  payload: {
    itemKey: string
    event: DraggableEvent<WorkItemResponse>
    fromStateId: string
    toStateId: string
    fromLaneKey: string
    toLaneKey: string
  },
): void {
  const { itemKey, fromStateId, toStateId } = payload
  draggingKey.value = null
  dropTarget.value = null
  lastDragEndAt = Date.now()

  if (!fromStateId || !toStateId || fromStateId === toStateId) {
    finishIfIdle()
    return
  }

  const item = findBoardItem(boardModel.value, itemKey)?.item
  if (!item) {
    finishIfIdle()
    return
  }
  const toStateName =
    modelStates.value.find((state) => state.id === toStateId)?.name ?? toStateId
  onDragEnd({
    itemKey,
    version: item.version,
    fromStateId,
    toStateId,
    fromLaneKey: payload.fromLaneKey || laneKey,
    toLaneKey: payload.toLaneKey || laneKey,
    toStateName,
  })
}

const conflictOpen = computed({
  get: () => Boolean(conflict.value),
  set: (open: boolean) => {
    if (!open) {
      dismissConflict()
    }
  },
})

// ---------------------------------------------------------------------------
// 工具栏筛选
// ---------------------------------------------------------------------------
const typeModel = computed<WorkItemType[]>({
  get: () => routeFilter.value.type ?? [],
  set: (value) => replaceBoardQuery({ type: value }),
})
const assigneeModel = computed<string[]>({
  get: () => routeFilter.value.assignee ?? [],
  set: (value) => replaceBoardQuery({ assignee: value }),
})

/**
 * 泳道模式下的负责人快捷筛选：
 * - 只看我 → `assignee=<当前用户 id>`；
 * - 只看未指派 → `assignee=none`；
 * - 全部 → 移除 assignee 参数。
 * URL 上已有其他 assignee 条件时返回 custom，不误显示成「全部」。
 */
const quickAssignee = computed<QuickAssigneeFilter>({
  get: () => resolveQuickAssigneeFilter(routeFilter.value.assignee, auth.user?.id ?? null),
  set: (value) => {
    if (value === 'mine') {
      const userId = auth.user?.id
      if (userId) {
        replaceBoardQuery({ assignee: [userId] })
      }
    } else if (value === 'unassigned') {
      replaceBoardQuery({ assignee: [FILTER_NONE] })
    } else if (value === 'all') {
      replaceBoardQuery({ assignee: undefined })
    }
  },
})
const priorityModel = computed<WorkItemPriority[]>({
  get: () => routeFilter.value.priority ?? [],
  set: (value) => replaceBoardQuery({ priority: value }),
})
const stateModel = computed<string[]>({
  get: () => routeFilter.value.state ?? [],
  set: (value) => replaceBoardQuery({ state: value }),
})
/** STEADTRACK-20：仅看待验证 BUG。 */
const pendingVerificationModel = computed<boolean>({
  get: () => routeFilter.value.pendingVerification === true,
  set: (value) =>
    replaceBoardQuery({ pendingVerification: value ? 'true' : undefined }),
})

const keywordDraft = ref(routeFilter.value.q ?? '')
watch(
  () => routeFilter.value.q,
  (value) => {
    keywordDraft.value = value ?? ''
  },
)
function applyKeyword(): void {
  const keyword = keywordDraft.value.trim()
  if (keyword === (routeFilter.value.q ?? '')) {
    return
  }
  replaceBoardQuery({ q: keyword || undefined })
}

const hasBoardFilters = computed(() => {
  const filter = routeFilter.value
  return (
    Boolean(filter.q) ||
    Boolean(filter.type?.length) ||
    Boolean(filter.state?.length) ||
    Boolean(filter.assignee?.length) ||
    Boolean(filter.module?.length) ||
    Boolean(filter.priority?.length) ||
    Boolean(filter.label?.length) ||
    Boolean(filter.iteration?.length) ||
    Boolean(filter.milestone?.length) ||
    Boolean(filter.createdFrom) ||
    Boolean(filter.createdTo) ||
    Boolean(filter.dueFrom) ||
    Boolean(filter.dueTo) ||
    filter.overdue === true ||
    filter.pendingVerification === true
  )
})

/** 筛选浮层的条件计数（按维度算，便于按钮上的数字提示）。 */
const boardFilterCount = computed(() => {
  const filter = boardFilter.value
  let count = 0
  if (filter.type?.length) count += 1
  if (filter.state?.length) count += 1
  if (filter.assignee?.length) count += 1
  if (filter.priority?.length) count += 1
  if (filter.module?.length) count += 1
  if (filter.label?.length) count += 1
  if (filter.iteration?.length) count += 1
  if (filter.milestone?.length) count += 1
  if (filter.q) count += 1
  if (filter.overdue) count += 1
  if (filter.pendingVerification) count += 1
  if (filter.createdFrom || filter.createdTo) count += 1
  if (filter.dueFrom || filter.dueTo) count += 1
  return count
})

function resetFilters(): void {
  const query: LocationQueryRaw = {}
  if (route.query.swimlane) {
    query.swimlane = route.query.swimlane
  }
  if (route.query.sort) {
    query.sort = route.query.sort
  }
  keywordDraft.value = ''
  void router.replace({ query })
}

/** 保存视图：整组替换筛选条件；跨布局时切到对应页面。 */
function applyView(view: ViewPreset): void {
  const filter: ItemFilter = { ...view.filter }
  delete filter.sort
  const query = serializeItemFilter({
    ...DEFAULT_ITEM_FILTER,
    ...filter,
    page: 1,
    size: 20,
  })
  if (route.query.swimlane) {
    query.swimlane = String(route.query.swimlane)
  }
  if (view.layout === 'list') {
    void router.replace({
      name: 'project-items',
      params: { projectKey: projectKey.value },
      query,
    })
    return
  }
  const sortField = view.filter.sort?.split(',')[0]
  if (sortField && ['priority', 'updatedAt', 'dueDate'].includes(sortField)) {
    query.sort = sortField
  }
  void router.replace({
    name: 'project-board',
    params: { projectKey: projectKey.value },
    query,
  })
}

/** 删除单个 chip：只移除该条件，swimlane / sort 等视图参数保留。 */
function removeChip(chip: BoardFilterChip): void {
  switch (chip.field) {
    case 'type':
    case 'state':
    case 'assignee':
    case 'module':
    case 'priority':
    case 'label':
    case 'iteration':
    case 'milestone': {
      const next = (boardFilter.value[chip.field] ?? []).filter(
        (entry) => entry !== chip.option,
      )
      replaceBoardQuery({ [chip.field]: next })
      break
    }
    case 'q':
      keywordDraft.value = ''
      replaceBoardQuery({ q: undefined })
      break
    case 'createdRange':
      replaceBoardQuery({ createdFrom: undefined, createdTo: undefined })
      break
    case 'dueRange':
      replaceBoardQuery({ dueFrom: undefined, dueTo: undefined })
      break
    case 'overdue':
      replaceBoardQuery({ overdue: undefined })
      break
    case 'pendingVerification':
      replaceBoardQuery({ pendingVerification: undefined })
      break
  }
}

const listQuery = computed(() => {
  const query = { ...route.query }
  delete query.swimlane
  delete query.sort
  return query
})

// ---------------------------------------------------------------------------
// 列头快速新建（预填该状态）
// ---------------------------------------------------------------------------
const createDialogOpen = ref(false)
const createStateId = ref('')
const createError = ref('')
const quickForm = reactive<{
  title: string
  type: WorkItemType
  priority: WorkItemPriority
  assigneeId: string
}>({
  title: '',
  type: 'TASK',
  priority: 'P2',
  assigneeId: '',
})

const createStateName = computed(
  () => modelStates.value.find((state) => state.id === createStateId.value)?.name ?? '当前状态',
)

function openCreate(stateId: string): void {
  if (!canCreate.value || isReadOnly.value || ui.dragging) {
    return
  }
  createStateId.value = stateId
  createError.value = ''
  quickForm.title = ''
  quickForm.type = 'TASK'
  quickForm.priority = 'P2'
  quickForm.assigneeId = ''
  createDialogOpen.value = true
}

const quickCreateMutation = useMutation({
  mutationFn: async () => {
    const created = await createWorkItem(projectKey.value, {
      type: quickForm.type,
      title: quickForm.title.trim(),
      priority: quickForm.priority,
      assigneeId: quickForm.assigneeId || undefined,
    })
    if (createStateId.value && created.stateId !== createStateId.value) {
      try {
        await patchWorkItem(created.itemKey, { stateId: createStateId.value }, created.version)
      } catch {
        ElMessage.warning('工作项已创建，但移入目标状态失败，请在看板中重试拖拽')
      }
    }
    return created
  },
  onSuccess: (created) => {
    createDialogOpen.value = false
    invalidateBoard(queryClient, projectKey.value)
    invalidateItemLists(queryClient, projectKey.value)
    void queryClient.invalidateQueries({ queryKey: qk.project(projectKey.value), exact: true })
    ElMessage.success(`工作项「${created.itemKey}」已创建`)
  },
  onError: () => {
    createError.value = '创建工作项失败，请稍后重试。'
  },
})

function submitQuickCreate(): void {
  if (!quickForm.title.trim()) {
    createError.value = '请填写标题'
    return
  }
  createError.value = ''
  quickCreateMutation.mutate()
}
</script>

<template>
  <section class="board-page">
    <header class="page-head board-head">
      <div class="page-head__main">
        <h1 class="page-title">
          看板
          <span class="count-badge">{{ boardTotal }}</span>
        </h1>
        <p class="page-sub">
          {{ project?.name ?? '当前项目' }} · 共 {{ boardTotal }} 项
          <template v-if="hasBoardFilters"> · 已应用筛选</template>
        </p>
      </div>
      <div class="page-head__actions">
        <div class="view-switch">
          <RouterLink
            class="view-switch__item"
            :to="{ name: 'project-items', params: { projectKey }, query: listQuery }"
          >
            <span class="i-carbon-list text-[13px]" />列表
          </RouterLink>
          <span class="view-switch__item is-active">
            <span class="i-carbon-dashboard text-[13px]" />看板
          </span>
        </div>
        <el-button
          type="primary"
          :disabled="!canCreate || isReadOnly || ui.dragging"
          @click="openCreate(defaultStateId)"
        >
          <span class="i-carbon-add mr-1" />新建工作项
        </el-button>
      </div>
    </header>

    <SavedViewBar
      :project-key="projectKey"
      layout="board"
      :filter="boardFilter"
      @apply="applyView"
    />

    <div class="board-toolbar">
      <span class="board-toolbar__label">泳道</span>
      <el-radio-group v-model="swimlane" size="small">
        <el-radio-button value="none">无</el-radio-button>
        <el-radio-button value="assignee">按负责人</el-radio-button>
        <el-radio-button value="module">按模块</el-radio-button>
      </el-radio-group>

      <template v-if="swimlane !== 'none'">
        <el-button text size="small" :disabled="!hasCollapsedLanes" @click="expandAllLaneRows">
          展开全部
        </el-button>
        <el-button text size="small" :disabled="lanesAllCollapsed" @click="collapseAllLaneRows">
          收起全部
        </el-button>

        <span class="board-toolbar__divider" />
        <span class="board-toolbar__label">负责人</span>
        <el-radio-group v-model="quickAssignee" size="small">
          <el-radio-button value="all">全部</el-radio-button>
          <el-radio-button v-if="swimlane === 'assignee'" value="mine">只看我</el-radio-button>
          <el-radio-button value="unassigned">只看未指派</el-radio-button>
        </el-radio-group>
      </template>

      <span class="board-toolbar__divider" />
      <span class="board-toolbar__label">排序</span>
      <el-select v-model="boardSort" size="small" class="board-toolbar__sort">
        <el-option label="按优先级" value="priority" />
        <el-option label="按更新时间" value="updatedAt" />
        <el-option label="按截止日期" value="dueDate" />
      </el-select>

      <span class="board-toolbar__divider" />
      <el-input
        v-model="keywordDraft"
        size="small"
        placeholder="搜索工作项…"
        clearable
        class="board-toolbar__keyword"
        @keyup.enter="applyKeyword"
        @blur="applyKeyword"
        @clear="applyKeyword"
      >
        <template #prefix><span class="i-carbon-search text-[13px]" /></template>
      </el-input>
      <el-popover placement="bottom-start" :width="288" trigger="click">
        <template #reference>
          <el-button size="small" class="board-filter-btn" :class="{ 'is-active': boardFilterCount > 0 }">
            <span class="i-carbon-filter text-[13px] mr-1" />
            筛选
            <span v-if="boardFilterCount > 0" class="board-filter-btn__badge">
              {{ boardFilterCount }}
            </span>
          </el-button>
        </template>
        <div class="board-filters">
          <div class="board-filter-field">
            <span>类型</span>
            <el-select
              v-model="typeModel"
              multiple
              collapse-tags
              collapse-tags-tooltip
              filterable
              clearable
              placeholder="全部类型"
              no-match-text="无匹配项"
              style="width: 100%"
            >
              <el-option
                v-for="option in WORK_ITEM_TYPE_OPTIONS"
                :key="option.value"
                :label="option.label"
                :value="option.value"
              />
            </el-select>
          </div>
          <div class="board-filter-field">
            <span>状态</span>
            <el-select
              v-model="stateModel"
              multiple
              collapse-tags
              collapse-tags-tooltip
              filterable
              clearable
              placeholder="全部状态"
              no-match-text="无匹配项"
              style="width: 100%"
            >
              <el-option
                v-for="option in stateOptions"
                :key="option.id"
                :label="option.name"
                :value="option.id"
              />
            </el-select>
          </div>
          <div class="board-filter-field">
            <span>负责人</span>
            <el-select
              v-model="assigneeModel"
              multiple
              collapse-tags
              collapse-tags-tooltip
              filterable
              clearable
              placeholder="全部负责人"
              no-match-text="无匹配项"
              style="width: 100%"
            >
              <el-option
                v-for="option in assigneeOptions"
                :key="option.value"
                :label="option.label"
                :value="option.value"
              />
            </el-select>
          </div>
          <div class="board-filter-field">
            <span>优先级</span>
            <el-select
              v-model="priorityModel"
              multiple
              collapse-tags
              collapse-tags-tooltip
              filterable
              clearable
              placeholder="全部优先级"
              no-match-text="无匹配项"
              style="width: 100%"
            >
              <el-option
                v-for="option in WORK_ITEM_PRIORITY_OPTIONS"
                :key="option.value"
                :label="option.label"
                :value="option.value"
              />
            </el-select>
          </div>
          <label class="board-filter-field board-filter-field--check">
            <span>验收</span>
            <el-checkbox
              :model-value="pendingVerificationModel"
              @change="pendingVerificationModel = Boolean($event)"
            >
              仅看待验证
            </el-checkbox>
          </label>
        </div>
      </el-popover>

      <div class="board-toolbar__spacer" />
      <span v-if="hasBoardFilters" class="board-toolbar__filtered">
        <el-button text size="small" @click="resetFilters">重置筛选</el-button>
      </span>
      <el-tooltip content="刷新看板" placement="top">
        <el-button text :loading="isFetching" aria-label="刷新看板" @click="refetch()">
          <span class="i-carbon-renew text-[15px]" />
        </el-button>
      </el-tooltip>
    </div>

    <FilterChips
      :filter="boardFilter"
      :state-names="stateNameById"
      :member-names="memberNameById"
      :iteration-names="iterationNameById"
      :milestone-names="milestoneNameById"
      @remove="removeChip"
      @reset="resetFilters"
    />

    <el-alert
      v-if="isReadOnly"
      class="board-alert"
      type="info"
      show-icon
      :closable="false"
      title="项目已归档，看板只读；拖拽与新建已禁用。"
    />

    <div class="board-scroll">
      <div v-if="isPending && !boardModel" class="board">
        <div v-for="index in 5" :key="index" class="board-skeleton">
          <el-skeleton :rows="3" animated />
        </div>
      </div>

      <el-alert
        v-else-if="isError"
        type="error"
        show-icon
        :closable="false"
        title="看板加载失败"
        description="请稍后重试；若持续失败，请联系项目负责人或系统管理员。"
      />

      <div v-else-if="boardTotal === 0" class="board-empty">
        <div class="board-empty__art"><span class="i-carbon-dashboard text-[26px]" /></div>
        <div class="board-empty__title">
          {{ hasBoardFilters ? '没有匹配的工作项' : '看板还没有工作项' }}
        </div>
        <div class="board-empty__desc">
          {{
            hasBoardFilters
              ? '当前筛选条件下没有结果，重置筛选后可查看全部工作项。'
              : isReadOnly
                ? '项目已归档，暂无工作项。'
                : '点击右上角新建，或直接在看板列头「+」按状态创建。'
          }}
        </div>
        <el-button v-if="hasBoardFilters" class="mt-4" @click="resetFilters">重置筛选</el-button>
        <el-button
          v-else-if="canCreate && !isReadOnly && !ui.dragging"
          type="primary"
          class="mt-4"
          @click="openCreate(defaultStateId)"
        >
          <span class="i-carbon-add mr-1" />新建工作项
        </el-button>
      </div>

      <template v-else-if="swimlane === 'none'">
        <div class="board">
          <BoardColumn
            v-for="entry in singleColumns"
            :key="entry.state.id"
            v-model:items="entry.column.items"
            :state="entry.state"
            :lane-key="singleLane?.key ?? 'none'"
            :project-key="projectKey"
            :base-list-query="listQuery"
            :truncated="entry.column.truncated === true"
            group="board-none"
            show-meta
            :can-create="canCreate && !isReadOnly && !ui.dragging"
            :dragging-key="draggingKey"
            :drop-target="dropTarget === dropKey(singleLane?.key ?? 'none', entry.state.id)"
            :pending-keys="pendingKeys"
            :can-drag="canDragItem"
            @open="openItem"
            @create="openCreate"
            @drag-start="onColumnDragStart"
            @drag-end="onColumnDragEnd(singleLane?.key ?? 'none', $event)"
            @drag-over="dropTarget = dropKey(singleLane?.key ?? 'none', entry.state.id)"
            @drag-leave="clearDropTarget(dropKey(singleLane?.key ?? 'none', entry.state.id))"
          />
        </div>
      </template>

      <div v-else class="board-lanes">
        <div v-if="sortedLanes.length === 0" class="lane-empty">
          <span class="i-carbon-dashboard text-[14px]" />
          当前泳道模式下没有可显示的泳道。
        </div>

        <template v-else>
          <div v-if="lanesAllCollapsed" class="lane-empty">
            <span class="i-carbon-chevron-right text-[14px]" />
            已收起全部 {{ sortedLanes.length }} 条泳道。
            <el-button link type="primary" size="small" @click="expandAllLaneRows">
              展开全部
            </el-button>
          </div>

          <div
            v-for="lane in sortedLanes"
            :key="lane.key ?? 'none'"
            class="lane"
            :class="{ 'lane--collapsed': laneCollapsed(lane) }"
          >
            <div class="lane__head">
              <button
                type="button"
                class="lane__toggle"
                :aria-expanded="!laneCollapsed(lane)"
                :aria-label="`${laneCollapsed(lane) ? '展开' : '收起'}泳道 ${lane.name}`"
                @click="toggleLane(lane.key)"
              >
                <span
                  class="lane__chevron"
                  :class="
                    laneCollapsed(lane) ? 'i-carbon-chevron-right' : 'i-carbon-chevron-down'
                  "
                />
                <span class="lane__title">
                  <template v-if="swimlane === 'assignee'">
                    <el-avatar :size="20" :src="lane.avatarUrl || undefined" class="lane__avatar">
                      {{ initialOf(lane.name) }}
                    </el-avatar>
                    {{ lane.name }}
                  </template>
                  <template v-else>
                    <span class="i-carbon-box text-[14px] text-[var(--n-400)]" />{{ lane.name }}
                  </template>
                </span>
              </button>
              <span class="lane__count">{{ lane.total }} 项 · {{ lane.done }} 已完成</span>
              <div class="lane__divider" />
              <span class="lane__count">{{ lane.estimateHours }}h 预估</span>
            </div>

            <div v-show="!laneCollapsed(lane)" class="board">
              <BoardColumn
                v-for="entry in columnsFor(lane)"
                :key="`${lane.key ?? 'none'}-${entry.state.id}`"
                v-model:items="entry.column.items"
                :state="entry.state"
                :lane-key="lane.key ?? 'none'"
                :project-key="projectKey"
                :base-list-query="listQuery"
                :truncated="entry.column.truncated === true"
                :group="`board-${lane.key ?? 'none'}`"
                :can-create="canCreate && !isReadOnly && !ui.dragging"
                :dragging-key="draggingKey"
                :drop-target="dropTarget === dropKey(lane.key ?? 'none', entry.state.id)"
                :pending-keys="pendingKeys"
                :can-drag="canDragItem"
                @open="openItem"
                @create="openCreate"
                @drag-start="onColumnDragStart"
                @drag-end="onColumnDragEnd(lane.key ?? 'none', $event)"
                @drag-over="dropTarget = dropKey(lane.key ?? 'none', entry.state.id)"
                @drag-leave="clearDropTarget(dropKey(lane.key ?? 'none', entry.state.id))"
              />
            </div>
          </div>
        </template>
      </div>
    </div>

    <!-- 409 冲突 -->
    <el-dialog
      v-model="conflictOpen"
      title="状态未变更：数据已被他人修改"
      width="540px"
      align-center
    >
      <template v-if="conflict">
        <div class="conflict-box">
          <span class="i-carbon-warning-filled conflict-box__icon" />
          <div>
            <div class="conflict-box__title">卡片已回到原来的列（HTTP 409）</div>
            <div class="conflict-box__desc">
              <b>{{ conflict.itemKey }}</b> 在你拖拽的同时被其他成员修改过，服务端版本号已从
              <code>v{{ conflict.myVersion }}</code> 变为
              <code>v{{ conflict.currentVersion }}</code>。为避免覆盖他人的修改，本次状态变更未生效。
            </div>
          </div>
        </div>

        <div class="conflict-diff">
          <div class="conflict-diff__row">
            <div class="conflict-diff__k conflict-diff__head">字段</div>
            <div class="conflict-diff__mine conflict-diff__head">你的操作</div>
            <div class="conflict-diff__theirs conflict-diff__head">服务器当前值</div>
          </div>
          <div class="conflict-diff__row">
            <div class="conflict-diff__k">状态</div>
            <div class="conflict-diff__mine">{{ conflict.mineStateName }}</div>
            <div class="conflict-diff__theirs">{{ conflict.theirsStateName }}</div>
          </div>
          <div class="conflict-diff__row">
            <div class="conflict-diff__k">版本</div>
            <div class="conflict-diff__mine">v{{ conflict.myVersion }}</div>
            <div class="conflict-diff__theirs">v{{ conflict.currentVersion }}</div>
          </div>
          <div class="conflict-diff__row">
            <div class="conflict-diff__k">最后修改</div>
            <div class="conflict-diff__mine">刚刚</div>
            <div class="conflict-diff__theirs">
              {{ formatDateTime(conflict.lastModifiedAt) }}
            </div>
          </div>
        </div>

        <p class="conflict-note">
          建议先刷新看板查看最新状态，再决定是否重新拖拽。系统不会静默覆盖（FR-BOARD-01 /
          FR-ITEM-02）。
        </p>
      </template>
      <template #footer>
        <el-button @click="dismissConflict">稍后再说</el-button>
        <el-button type="primary" @click="refreshConflict">刷新看板</el-button>
      </template>
    </el-dialog>

    <!-- 列头快速新建（预填状态） -->
    <el-dialog
      v-model="createDialogOpen"
      title="新建工作项"
      width="520px"
      align-center
      :close-on-click-modal="false"
    >
      <div class="quick-state">
        <span class="i-carbon-add-alt text-[13px]" />
        将在「{{ createStateName }}」创建
      </div>
      <div v-if="createError" class="form-error">{{ createError }}</div>
      <el-form label-position="top" @submit.prevent>
        <el-form-item label="标题" required>
          <el-input
            v-model="quickForm.title"
            placeholder="一句话描述要做什么"
            maxlength="256"
            show-word-limit
            @keyup.enter="submitQuickCreate"
          />
        </el-form-item>
        <div class="quick-grid">
          <el-form-item label="类型">
            <el-select v-model="quickForm.type" style="width: 100%">
              <el-option
                v-for="option in WORK_ITEM_TYPE_OPTIONS"
                :key="option.value"
                :label="option.label"
                :value="option.value"
              />
            </el-select>
          </el-form-item>
          <el-form-item label="优先级">
            <el-select v-model="quickForm.priority" style="width: 100%">
              <el-option
                v-for="option in WORK_ITEM_PRIORITY_OPTIONS"
                :key="option.value"
                :label="option.label"
                :value="option.value"
              />
            </el-select>
          </el-form-item>
          <el-form-item label="负责人">
            <el-select
              v-model="quickForm.assigneeId"
              clearable
              filterable
              placeholder="未指派"
              no-match-text="无匹配项"
              style="width: 100%"
            >
              <el-option
                v-for="member in members"
                :key="member.userId"
                :label="member.displayName"
                :value="member.userId"
              />
            </el-select>
          </el-form-item>
        </div>
      </el-form>
      <template #footer>
        <el-button @click="createDialogOpen = false">取消</el-button>
        <el-button
          type="primary"
          :loading="quickCreateMutation.isPending.value"
          @click="submitQuickCreate"
        >
          创建
        </el-button>
      </template>
    </el-dialog>
  </section>
</template>

<style scoped>
.board-page {
  display: flex;
  flex-direction: column;
  gap: 10px;
  max-width: var(--page-max);
  margin-inline: auto;
  height: 100%;
  overflow: hidden;
}

/* 看板占满剩余高度，列内部滚动而不是整页滚动 */
.board-page > .board-scroll {
  flex: 1;
  min-height: 0;
}

.board-head {
  margin-bottom: 0;
}

.count-badge {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  min-width: 18px;
  height: 18px;
  padding: 0 5px;
  font-size: 11px;
  font-weight: 500;
  color: var(--n-600);
  background: var(--n-100);
  border-radius: var(--r-full);
}

.view-switch {
  display: inline-flex;
  flex: none;
  gap: 2px;
  padding: 3px;
  background: var(--n-100);
  border-radius: var(--r-full);
}

.view-switch__item {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  height: 26px;
  padding: 0 12px;
  font-size: 12px;
  color: var(--n-600);
  border: 1px solid transparent;
  border-radius: var(--r-full);
}

.view-switch__item:hover {
  color: var(--n-900);
  text-decoration: none;
}

.view-switch__item.is-active {
  font-weight: 500;
  color: var(--brand-700);
  background: var(--n-0);
  border-color: var(--brand-200);
  box-shadow: 0 0 0 3px rgba(91, 75, 214, 0.06);
}

.board-toolbar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  padding: 9px 12px;
  background: var(--n-0);
  border: 1px solid var(--n-200);
  border-radius: var(--r-lg);
  box-shadow: var(--sh-xs);
}

.board-toolbar__title {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 15px;
  font-weight: 600;
  color: var(--n-900);
}

.board-toolbar__divider {
  width: 1px;
  height: 20px;
  margin: 0 2px;
  background: var(--n-200);
}

.board-toolbar__label {
  font-size: 12px;
  color: var(--n-500);
}

.board-toolbar__sort {
  width: 132px;
}

.board-toolbar__keyword {
  width: 180px;
}

.board-toolbar__filter {
  width: 104px;
}

.board-filter-btn {
  height: var(--ctrl-h-sm);
  padding: 0 10px;
  font-size: 12px;
  border-radius: var(--r-full);
}

.board-filter-btn.is-active {
  color: var(--brand-700);
  background: var(--brand-100);
  border-color: var(--brand-200);
}

.board-filter-btn__badge {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  min-width: 16px;
  height: 16px;
  padding: 0 4px;
  margin-left: 5px;
  font-size: 11px;
  font-weight: 600;
  color: #fff;
  background: var(--brand-500);
  border-radius: var(--r-full);
}

.board-filters {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.board-filter-field {
  display: flex;
  flex-direction: column;
  gap: 4px;
  font-size: 12px;
  color: var(--n-500);
}

.board-toolbar__filter--person {
  width: 120px;
}

.board-toolbar__spacer {
  flex: 1;
}

.board-toolbar__filtered :deep(.el-button) {
  color: var(--n-500);
}

.board-alert {
  margin-bottom: 2px;
}

.board-scroll {
  flex: 1;
  min-height: 0;
  overflow-x: auto;
  overflow-y: hidden;
  padding-bottom: 8px;
}

.board {
  display: flex;
  align-items: stretch;
  gap: 12px;
  height: 100%;
  min-height: 100%;
}

.board-skeleton {
  flex: 1;
  min-width: 224px;
  max-height: 100%;
  padding: 12px;
  background: var(--n-100);
  border: 1px solid var(--n-200);
  border-radius: var(--r-lg);
}

.board-lanes {
  display: flex;
  flex-direction: column;
  gap: 18px;
}

.lane {
  min-width: 0;
}

.lane--collapsed .lane__head {
  margin-bottom: 0;
}

.lane__head {
  display: flex;
  align-items: center;
  gap: 8px;
  padding-left: 2px;
  margin-bottom: 8px;
}

.lane__toggle {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 2px 4px;
  margin: -2px -4px;
  font: inherit;
  color: inherit;
  cursor: pointer;
  background: transparent;
  border: 0;
  border-radius: var(--r-sm);
}

.lane__toggle:hover {
  background: var(--n-100);
}

.lane__toggle:focus-visible {
  outline: none;
  box-shadow: var(--focus-ring);
}

.lane__chevron {
  flex: none;
  font-size: 13px;
  color: var(--n-400);
}

.lane__title {
  display: flex;
  align-items: center;
  gap: 7px;
  font-size: 13px;
  font-weight: 600;
  color: var(--n-700);
}

.lane-empty {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 10px 12px;
  font-size: 12px;
  color: var(--n-500);
  background: var(--n-50);
  border: 1px dashed var(--n-300);
  border-radius: var(--r-md);
}

.lane__avatar {
  flex: none;
  font-size: 11px;
  background: var(--brand-500);
}

.lane__count {
  font-size: 11px;
  color: var(--n-500);
}

.lane__divider {
  flex: 1;
  height: 1px;
  background: var(--n-200);
}

.board-empty {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  min-height: 320px;
  padding: 40px 20px;
  text-align: center;
  background: var(--n-0);
  border: 1px dashed var(--n-300);
  border-radius: var(--r-lg);
}

.board-empty__art {
  display: grid;
  place-items: center;
  width: 58px;
  height: 58px;
  margin-bottom: 12px;
  color: var(--n-400);
  background: var(--n-50);
  border: 1px solid var(--n-200);
  border-radius: 50%;
}

.board-empty__title {
  font-size: 14px;
  font-weight: 600;
  color: var(--n-800);
}

.board-empty__desc {
  max-width: 440px;
  margin-top: 5px;
  font-size: 12px;
  line-height: 19px;
  color: var(--n-500);
}

/* 409 冲突弹窗 */
.conflict-box {
  display: flex;
  gap: 10px;
  padding: 12px 14px;
  background: var(--warning-bg);
  border: 1px solid var(--warning-bd);
  border-radius: var(--r-md);
}

.conflict-box__icon {
  flex: none;
  font-size: 20px;
  color: var(--warning);
}

.conflict-box__title {
  font-size: 14px;
  font-weight: 600;
  color: var(--warning-text);
}

.conflict-box__desc {
  margin-top: 4px;
  font-size: 13px;
  line-height: 20px;
  color: var(--warning-text);
}

.conflict-box__desc code {
  font-size: 11px;
}

.conflict-diff {
  margin-top: 14px;
  overflow: hidden;
  border: 1px solid var(--n-200);
  border-radius: var(--r-md);
}

.conflict-diff__row {
  display: grid;
  grid-template-columns: 90px 1fr 1fr;
  font-size: 12px;
}

.conflict-diff__row + .conflict-diff__row {
  border-top: 1px solid var(--n-100);
}

.conflict-diff__row > div {
  padding: 7px 10px;
}

.conflict-diff__k {
  color: var(--n-500);
  background: var(--n-50);
}

.conflict-diff__mine {
  color: var(--n-700);
  background: var(--brand-50);
}

.conflict-diff__theirs {
  color: var(--n-700);
  background: var(--warning-bg);
}

.conflict-diff__head {
  font-size: 11px;
  font-weight: 600;
  letter-spacing: 0.03em;
}

.conflict-diff__head.conflict-diff__mine {
  color: var(--brand-700);
}

.conflict-diff__head.conflict-diff__theirs {
  color: var(--warning-text);
}

.conflict-note {
  margin-top: 12px;
  font-size: 12px;
  line-height: 19px;
  color: var(--n-500);
}

/* 快速新建 */
.quick-state {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 8px 11px;
  margin-bottom: 12px;
  font-size: 13px;
  color: var(--brand-700);
  background: var(--brand-50);
  border: 1px solid var(--brand-100);
  border-radius: var(--r-md);
}

.form-error {
  padding: 8px 10px;
  margin-bottom: 12px;
  font-size: 12px;
  color: var(--danger-text);
  background: var(--danger-bg);
  border: 1px solid var(--danger-bd);
  border-radius: var(--r-md);
}

.quick-grid {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 0 14px;
}

.quick-grid :deep(.el-form-item:last-child) {
  grid-column: 1 / -1;
}
</style>