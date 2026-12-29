<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { RouterLink, useRoute, useRouter } from 'vue-router'
import { keepPreviousData, useMutation, useQuery, useQueryClient } from '@tanstack/vue-query'
import { ElMessage, type TableInstance } from 'element-plus'
import { fetchProjectRole, listMembers, listStates } from '@/api/projects'
import { listIterations, listMilestones } from '@/api/iterations'
import { exportStatsCsv } from '@/api/download'
import { iterationKeys, milestoneKeys, qk } from '@/api/queryKeys'
import { invalidateBoard, invalidateItem, invalidateItemLists } from '@/api/invalidation'
import {
  BATCH_LIMIT,
  batchUpdateItems,
  listWorkItemFacets,
  listWorkItems,
  type BatchChanges,
  type BatchResult,
  type ItemFilter,
  type WorkItemPriority,
  type WorkItemResponse,
  type WorkItemType,
} from '@/api/workitems'
import {
  DEFAULT_ITEM_FILTER,
  FILTER_NONE,
  ITEM_PAGE_SIZES,
  ITEM_SORT_OPTIONS,
  itemSortFromTableChange,
  itemSortToTableState,
  serializeItemFilter,
  useItemFilter,
} from '@/composables/useItemFilter'
import { useProjectContext } from '@/features/project/useProjectContext'
import { isArchivedProject, roleAllows } from '@/features/project/projectPermissions'
import {
  canBatchEditItems,
  canCreateItem,
} from '@/features/workitem/itemPermissions'
import {
  limitBatchKeys,
  summarizeBatchResult,
  type BatchResultRow,
  type BatchSummary,
} from '@/features/workitem/batchResult'
import { setRowSelected } from '@/features/workitem/itemSelection'
import { ITEM_COLUMNS, isColumnVisible, type ItemColumnKey } from '@/features/workitem/listColumns'
import { facetValueList } from '@/features/workitem/itemFacets'
import { countCollapsedFilters } from '@/features/workitem/moreFilters'
import QuickCreateDialog from '@/features/workitem/QuickCreateDialog.vue'
import SavedViewBar from '@/features/workitem/SavedViewBar.vue'
import type { ViewPreset } from '@/features/workitem/savedViews'
import { usePeek } from '@/features/workitem/usePeek'
import ItemPerson from '@/features/workitem/components/ItemPerson.vue'
import ItemPriorityTag from '@/features/workitem/components/ItemPriorityTag.vue'
import ItemStateTag from '@/features/workitem/components/ItemStateTag.vue'
import ItemTypeTag from '@/features/workitem/components/ItemTypeTag.vue'
import {
  formatDateOnly,
  formatDateTime,
  isItemOverdue,
  overdueDays,
  WORK_ITEM_PRIORITY_OPTIONS,
  WORK_ITEM_TYPE_OPTIONS,
} from '@/features/workitem/itemFormat'
import { usePreferencesStore } from '@/stores/preferences'

/**
 * 工作项列表完整版（P4 / FR-ITEM-08/09/10、FR-LIST-01）。
 *
 * URL 是筛选、排序与分页的唯一事实来源；列显隐持久化到 /me/preferences。
 */
const route = useRoute()
const router = useRouter()
const queryClient = useQueryClient()
const prefs = usePreferencesStore()
const { projectKey, project } = useProjectContext()

const isReadOnly = computed(() => isArchivedProject(project.value))

const { filter, effective, hasActiveFilters, update, reset } = useItemFilter()

const roleQuery = useQuery({
  queryKey: computed(() => qk.projectRole(projectKey.value)),
  queryFn: () => fetchProjectRole(projectKey.value),
  enabled: computed(() => Boolean(projectKey.value)),
})
const role = computed(() => roleQuery.data.value?.role ?? null)
const roleCanCreate = computed(() => roleAllows(role.value, 'CREATE_ITEM'))
const canCreate = computed(() => canCreateItem(role.value, isReadOnly.value))
const canBatch = computed(() => canBatchEditItems(role.value, isReadOnly.value))
/** 导出仅需要 EXPORT 能力（四种项目角色都有）；归档项目仍允许导出。 */
const canExport = computed(() => roleAllows(role.value, 'EXPORT'))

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
const states = computed(() =>
  [...(statesQuery.data.value ?? [])].sort(
    (left, right) => left.sort - right.sort || left.name.localeCompare(right.name, 'zh-CN'),
  ),
)
const stateNameById = computed<Record<string, string>>(() =>
  Object.fromEntries(states.value.map((state) => [state.id, state.name])),
)

/** 迭代 / 里程碑字典（M3-2）：筛选下拉与 chips 文案共用。 */
const iterationsQuery = useQuery({
  queryKey: computed(() => iterationKeys.list(projectKey.value)),
  queryFn: () => listIterations(projectKey.value),
  enabled: computed(() => Boolean(projectKey.value)),
})
const milestonesQuery = useQuery({
  queryKey: computed(() => milestoneKeys.list(projectKey.value)),
  queryFn: () => listMilestones(projectKey.value),
  enabled: computed(() => Boolean(projectKey.value)),
})
const iterations = computed(() =>
  [...(iterationsQuery.data.value ?? [])].sort(
    (left, right) => left.sort - right.sort || left.name.localeCompare(right.name, 'zh-CN'),
  ),
)
const milestones = computed(() =>
  [...(milestonesQuery.data.value ?? [])].sort(
    (left, right) => left.sort - right.sort || left.name.localeCompare(right.name, 'zh-CN'),
  ),
)
const iterationNameById = computed<Record<string, string>>(() =>
  Object.fromEntries(iterations.value.map((row) => [row.id, row.name])),
)
const milestoneNameById = computed<Record<string, string>>(() =>
  Object.fromEntries(milestones.value.map((row) => [row.id, row.name])),
)

// ---------------------------------------------------------------------------
// 列表查询
// ---------------------------------------------------------------------------

/**
 * 模块 / 标签候选（facets）：独立于当前页数据与筛选条件，失败时降级为空候选，
 * 不阻塞列表；5 分钟内复用缓存，工作项写操作会随 items 前缀一起失效。
 */
const facetsQuery = useQuery({
  queryKey: computed(() => qk.itemFacets(projectKey.value)),
  queryFn: () => listWorkItemFacets(projectKey.value),
  enabled: computed(() => Boolean(projectKey.value)),
  staleTime: 5 * 60_000,
})

const items = computed<WorkItemResponse[]>(() => itemsQuery.data.value?.list ?? [])
const total = computed(() => itemsQuery.data.value?.total ?? 0)
const isInitialLoading = computed(() => itemsQuery.isPending.value)
const isError = computed(() => itemsQuery.isError.value)
const isEmpty = computed(
  () => !isInitialLoading.value && !isError.value && items.value.length === 0,
)
const isFilteredEmpty = computed(() => isEmpty.value && hasActiveFilters.value)

const page = computed<number>({
  get: () => effective.value.page ?? 1,
  set: (value) => update({ page: value }),
})

/** 每页条数固定；列表高度固定，条数变化只影响内部滚动，不改变页面高度。 */
const size = computed<number>({
  get: () => effective.value.size ?? DEFAULT_ITEM_FILTER.size,
  set: (value) => update({ size: value }),
})

/** 请求参数：沿用 URL 筛选，size 取默认或 URL 值。 */
const requestFilter = computed<ItemFilter>(() => ({
  ...effective.value,
  size: size.value,
}))

const itemsQuery = useQuery({
  queryKey: computed(() => qk.items(projectKey.value, requestFilter.value)),
  queryFn: () => listWorkItems(projectKey.value, requestFilter.value),
  enabled: computed(() => Boolean(projectKey.value)),
  placeholderData: keepPreviousData,
})
const tableRef = ref<TableInstance>()
const sort = computed({
  get: () => filter.value.sort ?? DEFAULT_ITEM_FILTER.sort,
  set: (value: ItemFilter['sort']) =>
    update({ sort: value === DEFAULT_ITEM_FILTER.sort ? undefined : value }),
})
const sortLabel = computed(
  () => ITEM_SORT_OPTIONS.find((option) => option.value === sort.value)?.label ?? '按更新时间倒序',
)

/** 表头排序箭头始终由 URL 的 sort 派生（同源）。 */
const tableSortState = computed(() => itemSortToTableState(sort.value))

/** 防止 table.sort() 回写箭头时再次触发 sort-change，形成循环。 */
let syncingTableSort = false

/** 把 URL 的 sort 写回表头箭头（列被隐藏 / 表格未挂载时静默跳过）。 */
function syncTableSort(): void {
  const { prop, order } = tableSortState.value
  syncingTableSort = true
  tableRef.value?.sort(prop, order)
  syncingTableSort = false
}

/**
 * 表头点击排序：写入 URL（取消排序时回退默认 updatedAt,desc）。
 * table.sort() 同步箭头时会再次触发本事件，由上方的同步开关与值比较守卫吸收。
 */
function onSortChange({
  prop,
  order,
}: {
  prop: string | null
  order: 'ascending' | 'descending' | null
}): void {
  if (syncingTableSort) {
    return
  }
  const next = itemSortFromTableChange(prop, order)
  if (next === sort.value) {
    // URL 已是该排序时 update 不会触发 watch；例如取消排序回退默认值时，
    // 需要手动把 Element Plus 已清空的箭头恢复为默认排序。
    syncTableSort()
    return
  }
  update({ sort: next === DEFAULT_ITEM_FILTER.sort ? undefined : next })
}

watch(tableSortState, syncTableSort, { flush: 'post' })

const rangeStart = computed(() => (total.value === 0 ? 0 : (page.value - 1) * size.value + 1))
const rangeEnd = computed(() => Math.min(page.value * size.value, total.value))

watch(itemsQuery.data, (data) => {
  if (!data) {
    return
  }
  const maxPage = Math.max(1, Math.ceil(data.total / data.size))
  if (data.total > 0 && page.value > maxPage) {
    page.value = maxPage
  } else if (data.total === 0 && page.value > 1) {
    page.value = 1
  }
})

// ---------------------------------------------------------------------------
// 筛选控件（URL 为唯一来源）
// ---------------------------------------------------------------------------
const typeModel = computed<WorkItemType[]>({
  get: () => filter.value.type ?? [],
  set: (value) => update({ type: value }),
})
const stateModel = computed<string[]>({
  get: () => filter.value.state ?? [],
  set: (value) => update({ state: value }),
})
const assigneeModel = computed<string[]>({
  get: () => filter.value.assignee ?? [],
  set: (value) => update({ assignee: value }),
})
const moduleModel = computed<string[]>({
  get: () => filter.value.module ?? [],
  set: (value) => update({ module: value }),
})
const priorityModel = computed<WorkItemPriority[]>({
  get: () => filter.value.priority ?? [],
  set: (value) => update({ priority: value }),
})
const labelModel = computed<string[]>({
  get: () => filter.value.label ?? [],
  set: (value) => update({ label: value }),
})
const iterationModel = computed<string[]>({
  get: () => filter.value.iteration ?? [],
  set: (value) => update({ iteration: value }),
})
const milestoneModel = computed<string[]>({
  get: () => filter.value.milestone ?? [],
  set: (value) => update({ milestone: value }),
})
const overdueModel = computed<boolean>({
  get: () => filter.value.overdue === true,
  set: (value) => update({ overdue: value ? true : undefined }),
})

/** STEADTRACK-20：只看待验证 BUG。 */
const pendingVerificationModel = computed<boolean>({
  get: () => filter.value.pendingVerification === true,
  set: (value) => update({ pendingVerification: value ? true : undefined }),
})

const keywordDraft = ref(filter.value.q ?? '')
watch(
  () => filter.value.q,
  (value) => {
    keywordDraft.value = value ?? ''
  },
)
function applyKeyword(): void {
  const keyword = keywordDraft.value.trim()
  if (keyword === (filter.value.q ?? '')) {
    return
  }
  update({ q: keyword || undefined })
}

/** 创建 / 截止日期是两个独立区间，可同时生效（后端同时支持 4 个参数）。 */
const createdRange = computed<[string, string] | null>({
  get: () => {
    const from = filter.value.createdFrom
    const to = filter.value.createdTo
    return from || to ? ([from ?? '', to ?? ''] as [string, string]) : null
  },
  set: (value: [string, string] | null) => {
    update({ createdFrom: value?.[0] || undefined, createdTo: value?.[1] || undefined })
  },
})

const dueRange = computed<[string, string] | null>({
  get: () => {
    const from = filter.value.dueFrom
    const to = filter.value.dueTo
    return from || to ? ([from ?? '', to ?? ''] as [string, string]) : null
  },
  set: (value: [string, string] | null) => {
    update({ dueFrom: value?.[0] || undefined, dueTo: value?.[1] || undefined })
  },
})

const assigneeOptions = computed(() => [
  ...members.value.map((member) => ({
    value: member.userId,
    label: member.displayName,
    avatarUrl: member.avatarUrl,
  })),
  { value: FILTER_NONE, label: '未指派', avatarUrl: null },
])

/**
 * 模块 / 标签候选来自 facets 接口（全项目未删除工作项），不再依赖当前页 20 条数据；
 * 并保留已选值，避免历史值因超出 facets 上限而无法回显。接口失败时仅剩已选值。
 */
const moduleOptions = computed<string[]>(() =>
  facetValueList(facetsQuery.data.value, 'modules', filter.value.module ?? [], [FILTER_NONE]),
)

const labelOptions = computed<string[]>(() =>
  facetValueList(facetsQuery.data.value, 'labels', filter.value.label ?? []),
)

// ---------------------------------------------------------------------------
// 已选 chips / 更多筛选
// ---------------------------------------------------------------------------
interface FilterChip {
  key: string
  label: string
  value: string
  clear: () => void
}

const chips = computed<FilterChip[]>(() => {
  const result: FilterChip[] = []
  const typeLabels = Object.fromEntries(
    WORK_ITEM_TYPE_OPTIONS.map((option) => [option.value, option.label]),
  )
  for (const value of filter.value.type ?? []) {
    result.push({
      key: `type:${value}`,
      label: '类型',
      value: typeLabels[value] ?? value,
      clear: () => update({ type: (filter.value.type ?? []).filter((entry) => entry !== value) }),
    })
  }
  for (const value of filter.value.state ?? []) {
    result.push({
      key: `state:${value}`,
      label: '状态',
      value: stateNameById.value[value] ?? value,
      clear: () => update({ state: (filter.value.state ?? []).filter((entry) => entry !== value) }),
    })
  }
  for (const value of filter.value.assignee ?? []) {
    result.push({
      key: `assignee:${value}`,
      label: '负责人',
      value:
        value === FILTER_NONE
          ? '未指派'
          : (members.value.find((member) => member.userId === value)?.displayName ?? value),
      clear: () =>
        update({ assignee: (filter.value.assignee ?? []).filter((entry) => entry !== value) }),
    })
  }
  for (const value of filter.value.module ?? []) {
    result.push({
      key: `module:${value}`,
      label: '模块',
      value: value === FILTER_NONE ? '未指派模块' : value,
      clear: () => update({ module: (filter.value.module ?? []).filter((entry) => entry !== value) }),
    })
  }
  for (const value of filter.value.priority ?? []) {
    result.push({
      key: `priority:${value}`,
      label: '优先级',
      value,
      clear: () =>
        update({ priority: (filter.value.priority ?? []).filter((entry) => entry !== value) }),
    })
  }
  for (const value of filter.value.label ?? []) {
    result.push({
      key: `label:${value}`,
      label: '标签',
      value,
      clear: () => update({ label: (filter.value.label ?? []).filter((entry) => entry !== value) }),
    })
  }
  for (const value of filter.value.iteration ?? []) {
    result.push({
      key: `iteration:${value}`,
      label: '迭代',
      value:
        value === FILTER_NONE ? '未归属迭代' : (iterationNameById.value[value] ?? value),
      clear: () =>
        update({ iteration: (filter.value.iteration ?? []).filter((entry) => entry !== value) }),
    })
  }
  for (const value of filter.value.milestone ?? []) {
    result.push({
      key: `milestone:${value}`,
      label: '里程碑',
      value:
        value === FILTER_NONE ? '未归属里程碑' : (milestoneNameById.value[value] ?? value),
      clear: () =>
        update({ milestone: (filter.value.milestone ?? []).filter((entry) => entry !== value) }),
    })
  }
  if (filter.value.q) {
    result.push({
      key: 'q',
      label: '关键字',
      value: filter.value.q,
      clear: () => update({ q: undefined }),
    })
  }
  if (filter.value.createdFrom || filter.value.createdTo) {
    result.push({
      key: 'created',
      label: '创建日期',
      value: `${filter.value.createdFrom || '…'} ~ ${filter.value.createdTo || '…'}`,
      clear: () => update({ createdFrom: undefined, createdTo: undefined }),
    })
  }
  if (filter.value.dueFrom || filter.value.dueTo) {
    result.push({
      key: 'due',
      label: '截止日期',
      value: `${filter.value.dueFrom || '…'} ~ ${filter.value.dueTo || '…'}`,
      clear: () => update({ dueFrom: undefined, dueTo: undefined }),
    })
  }
  if (filter.value.overdue === true) {
    result.push({
      key: 'overdue',
      label: '逾期',
      value: '仅看逾期',
      clear: () => update({ overdue: undefined }),
    })
  }
  if (filter.value.pendingVerification === true) {
    result.push({
      key: 'pendingVerification',
      label: '验收',
      value: '仅看待验证',
      clear: () => update({ pendingVerification: undefined }),
    })
  }
  return result
})

/** 「更多筛选」徽标：仅统计被折叠条件，计数口径与 chips 行一致。 */
const collapsedCount = computed(() => countCollapsedFilters(filter.value))

function resetAll(): void {
  keywordDraft.value = ''
  reset()
}

// ---------------------------------------------------------------------------
// 列配置
// ---------------------------------------------------------------------------
onMounted(() => {
  void prefs.ensureLoaded()
})

const hiddenColumns = computed<ItemColumnKey[]>(() => prefs.hiddenColumns)
function columnVisible(key: ItemColumnKey): boolean {
  return isColumnVisible(key, hiddenColumns.value)
}
function onColumnChange(key: ItemColumnKey, value: unknown): void {
  prefs.setColumnVisible(key, Boolean(value))
}

// ---------------------------------------------------------------------------
// 批量操作（FR-ITEM-08）
// ---------------------------------------------------------------------------
const selectedRows = ref<WorkItemResponse[]>([])
const selectedKeys = computed(() => selectedRows.value.map((row) => row.itemKey))
const selectedIdSet = computed(() => new Set(selectedRows.value.map((row) => row.id)))
/** 已选中但不在当前页的行数：提示复选框“看不见”的选择，避免误以为选择丢失。 */
const selectedOnOtherPages = computed(() => {
  const visibleIds = new Set(items.value.map((row) => row.id))
  return selectedRows.value.filter((row) => !visibleIds.has(row.id)).length
})
const titleByKey = computed<Record<string, string>>(() =>
  Object.fromEntries(selectedRows.value.map((row) => [row.itemKey, row.title])),
)
const batchPreview = computed(() => limitBatchKeys(selectedKeys.value))

function clearSelection(): void {
  tableRef.value?.clearSelection()
  selectedRows.value = []
}

/**
 * 跨页选择依赖 selection 列的 `reserve-selection`（配合 `row-key="id"`）：
 * Element Plus 2.14 的 selection store 会保留非当前页的行，`@selection-change`
 * 回调携带的是完整集合（切换数据后不会丢失），因此直接以回调参数为准即可。
 */
let syncingCardSelection = false

function onSelectionChange(rows: WorkItemResponse[]): void {
  if (syncingCardSelection) {
    return
  }
  selectedRows.value = rows
}

/** 卡片视图（< 1100px）与表格共用 selectedRows。 */
function isRowSelected(row: WorkItemResponse): boolean {
  return selectedIdSet.value.has(row.id)
}

/**
 * 卡片勾选：先更新共享的 selectedRows，再把状态同步进 el-table 的内部
 * selection store（表格在窄屏只是被 CSS 隐藏、仍然挂载）。这样跨断点回到
 * 宽屏时，表格复选框与 `reserve-selection` 的跨页选择不会丢失。
 */
function onCardSelect(row: WorkItemResponse, value: string | number | boolean): void {
  const selected = Boolean(value)
  selectedRows.value = setRowSelected(selectedRows.value, row, selected)
  syncingCardSelection = true
  tableRef.value?.toggleRowSelection(row, selected)
  syncingCardSelection = false
}

/**
 * 只有「筛选条件」变化才清空选择：排序只改变顺序、分页只切换当前页，
 * 两者都不改变命中的行集合，选择继续保留；切换项目同样清空，避免把
 * 上一个项目的行带进批量操作。
 */
const filterSignature = computed(() => {
  const criteria: ItemFilter = { ...filter.value }
  delete criteria.sort
  delete criteria.page
  delete criteria.size
  return JSON.stringify(serializeItemFilter(criteria))
})
watch([projectKey, filterSignature], () => {
  clearSelection()
})

type BatchAction = 'state' | 'assignee' | 'priority'

const batchDialogOpen = ref(false)
const batchAction = ref<BatchAction>('state')
const batchStateId = ref('')
const batchAssigneeId = ref('')
const batchPriority = ref<WorkItemPriority>('P2')
const batchError = ref('')
const batchResultOpen = ref(false)
const batchSummary = ref<BatchSummary | null>(null)
const batchRows = computed<BatchResultRow[]>(() => batchSummary.value?.rows ?? [])

const batchActionLabel = computed(() => {
  switch (batchAction.value) {
    case 'state':
      return '修改状态'
    case 'assignee':
      return '修改负责人'
    default:
      return '修改优先级'
  }
})

const batchTargetLabel = computed(() => {
  switch (batchAction.value) {
    case 'state':
      return stateNameById.value[batchStateId.value] ?? '未选择'
    case 'assignee':
      return batchAssigneeId.value
        ? (members.value.find((member) => member.userId === batchAssigneeId.value)?.displayName ??
            batchAssigneeId.value)
        : '未指派'
    default:
      return (
        WORK_ITEM_PRIORITY_OPTIONS.find((option) => option.value === batchPriority.value)?.label ??
        batchPriority.value
      )
  }
})

const canSubmitBatch = computed(() => {
  if (!canBatch.value || batchPreview.value.keys.length === 0) {
    return false
  }
  return batchAction.value !== 'state' || Boolean(batchStateId.value)
})

function openBatch(action: BatchAction): void {
  if (!canBatch.value || selectedKeys.value.length === 0) {
    return
  }
  batchAction.value = action
  batchStateId.value = ''
  batchAssigneeId.value = ''
  batchPriority.value = 'P2'
  batchError.value = ''
  batchDialogOpen.value = true
}

function buildBatchChanges(): BatchChanges {
  switch (batchAction.value) {
    case 'state':
      return { stateId: batchStateId.value }
    case 'assignee':
      return { assigneeId: batchAssigneeId.value || null }
    default:
      return { priority: batchPriority.value }
  }
}

const batchMutation = useMutation({
  mutationFn: () =>
    batchUpdateItems(projectKey.value, batchPreview.value.keys, buildBatchChanges()),
  onSuccess: (result: BatchResult) => {
    // 先按当前选择生成明细，再清空选择，避免结果弹窗标题丢失。
    batchSummary.value = summarizeBatchResult(result, titleByKey.value)
    batchDialogOpen.value = false
    batchResultOpen.value = true
    invalidateItemLists(queryClient, projectKey.value)
    invalidateBoard(queryClient, projectKey.value)
    for (const itemKey of batchPreview.value.keys) {
      invalidateItem(queryClient, itemKey, { events: true })
    }
    void queryClient.invalidateQueries({ queryKey: qk.project(projectKey.value), exact: true })
    clearSelection()
    const message = `批量操作完成：成功 ${result.success.length} 项，失败 ${result.failed.length} 项`
    if (result.failed.length > 0) {
      ElMessage.warning(message)
    } else {
      ElMessage.success(message)
    }
  },
  onError: () => {
    batchError.value = '批量操作失败，请稍后重试；已成功的部分不会回滚，请刷新后核对。'
  },
})

function submitBatch(): void {
  if (!canSubmitBatch.value) {
    return
  }
  batchMutation.mutate()
}

// ---------------------------------------------------------------------------
// 新建 / 导航
// ---------------------------------------------------------------------------
const createDialogOpen = ref(false)
const { openPeek } = usePeek()

function openCreate(): void {
  if (isReadOnly.value || !canCreate.value) {
    return
  }
  createDialogOpen.value = true
}

/** 命令面板「新建工作项」通过 `?create=1` 打开快速创建。 */
watch(
  () => route.query.create,
  (value) => {
    if (value === '1') {
      openCreate()
      const query = { ...route.query }
      delete query.create
      void router.replace({ query })
    }
  },
  { immediate: true },
)

function onCreated(created: WorkItemResponse): void {
  createDialogOpen.value = false
  invalidateItemLists(queryClient, projectKey.value)
  invalidateBoard(queryClient, projectKey.value)
  void queryClient.invalidateQueries({ queryKey: qk.project(projectKey.value), exact: true })
  openPeek(created.itemKey)
}

function asItem(row: unknown): WorkItemResponse {
  return row as WorkItemResponse
}

function openItem(row: WorkItemResponse): void {
  openPeek(row.itemKey)
}

/** 保存视图：整组替换筛选条件（保留每页条数与默认排序）。 */
function applyView(view: ViewPreset): void {
  const next: ItemFilter = {
    ...DEFAULT_ITEM_FILTER,
    ...view.filter,
    page: 1,
    size: filter.value.size,
    sort: view.filter.sort ?? filter.value.sort,
  }
  if (view.layout === 'board') {
    const query = serializeItemFilter({ ...next, sort: undefined })
    const sortField = view.filter.sort?.split(',')[0]
    if (sortField && ['priority', 'updatedAt', 'dueDate'].includes(sortField)) {
      query.sort = sortField
    }
    void router.replace({
      name: 'project-board',
      params: { projectKey: projectKey.value },
      query,
    })
    return
  }
  void router.replace({ query: serializeItemFilter(next) })
}

/** 点击复选框列不进入详情，避免勾选时误跳转。 */
function onRowClick(row: unknown, column: unknown): void {
  const type = (column as { type?: string } | null)?.type
  if (type === 'selection') {
    return
  }
  openItem(asItem(row))
}

function refresh(): void {
  void itemsQuery.refetch()
}

// ---------------------------------------------------------------------------
// CSV 导出（P6 / FR-EXPORT-01）
// ---------------------------------------------------------------------------
const exportPending = ref(false)

async function onExportCsv(): Promise<void> {
  if (!canExport.value || exportPending.value) {
    return
  }
  // 已加载完成且当前筛选确实为 0 行：直接提示，避免一次必然失败的请求。
  if (!itemsQuery.isFetching.value && total.value === 0) {
    ElMessage.warning('当前筛选无数据，无法导出')
    return
  }
  exportPending.value = true
  try {
    await exportStatsCsv({
      type: 'items',
      projectKey: projectKey.value,
      // filter 只含 URL 显式筛选/排序；page / size 由参数构造剔除，导出全部匹配行。
      filter: filter.value,
    })
    ElMessage.success('导出已开始')
  } catch {
    // 失败提示由 downloadCsv 按后端 code 统一展示，这里只负责结束 loading。
  } finally {
    exportPending.value = false
  }
}

/** 看板只关心筛选类参数；分页与列表排序不带过去。 */
const boardQuery = computed(() => {
  const query = { ...route.query }
  delete query.page
  delete query.size
  delete query.sort
  return query
})
</script>

<template>
  <section class="items-page">
    <header class="page-head">
      <div class="page-head__main">
        <h1 class="page-title">
          工作项
          <span class="count-badge">{{ total }}</span>
        </h1>
        <p class="page-sub">
          {{ project?.name ?? '当前项目' }} · 共 {{ total }} 项
          <template v-if="chips.length"> · 已应用 {{ chips.length }} 个条件</template>
        </p>
      </div>
      <div class="page-head__actions">
        <div class="view-switch">
          <span class="view-switch__item is-active">
            <span class="i-carbon-list text-[13px]" />列表
          </span>
          <RouterLink
            class="view-switch__item"
            :to="{ name: 'project-board', params: { projectKey }, query: boardQuery }"
          >
            <span class="i-carbon-dashboard text-[13px]" />看板
          </RouterLink>
        </div>
        <el-button v-if="canExport" :loading="exportPending" @click="onExportCsv">
          <span class="i-carbon-download mr-1" />导出 CSV
        </el-button>
        <el-tooltip
          v-if="isReadOnly && roleCanCreate"
          content="项目已归档，工作项只读"
          placement="top"
        >
          <span class="tooltip-wrap">
            <el-button type="primary" disabled>
              <span class="i-carbon-add mr-1" />新建工作项
            </el-button>
          </span>
        </el-tooltip>
        <el-button v-else-if="canCreate" type="primary" @click="openCreate">
          <span class="i-carbon-add mr-1" />新建工作项
        </el-button>
      </div>
    </header>

    <SavedViewBar
      :project-key="projectKey"
      layout="list"
      :filter="filter"
      @apply="applyView"
    />

    <el-alert
      v-if="isReadOnly"
      class="mb-3"
      type="info"
      show-icon
      :closable="false"
      title="项目已归档，工作项只读；仍可筛选、排序与查看详情。"
    />

    <!-- 筛选栏 -->
    <div class="filterbar">
      <div class="filterbar__row">
        <el-input
          v-model="keywordDraft"
          placeholder="搜索标题、编号、描述…"
          clearable
          class="filterbar__keyword"
          @keyup.enter="applyKeyword"
          @blur="applyKeyword"
          @clear="applyKeyword"
        >
          <template #prefix><span class="i-carbon-search text-[13px]" /></template>
        </el-input>

        <el-select
          v-model="typeModel"
          multiple
          collapse-tags
          collapse-tags-tooltip
          filterable
          clearable
          placeholder="类型"
          no-match-text="无匹配项"
          class="filterbar__select filterbar__select--type"
        >
          <el-option
            v-for="option in WORK_ITEM_TYPE_OPTIONS"
            :key="option.value"
            :label="option.label"
            :value="option.value"
          />
        </el-select>

        <el-select
          v-model="stateModel"
          multiple
          collapse-tags
          collapse-tags-tooltip
          filterable
          clearable
          placeholder="状态"
          no-match-text="无匹配项"
          class="filterbar__select filterbar__select--state"
        >
          <el-option v-for="state in states" :key="state.id" :label="state.name" :value="state.id">
            <ItemStateTag :name="state.name" :category="state.category" />
          </el-option>
        </el-select>

        <el-select
          v-model="assigneeModel"
          multiple
          collapse-tags
          collapse-tags-tooltip
          filterable
          clearable
          placeholder="负责人"
          no-match-text="无匹配项"
          class="filterbar__select filterbar__select--person"
        >
          <el-option
            v-for="option in assigneeOptions"
            :key="option.value"
            :label="option.label"
            :value="option.value"
          >
            <ItemPerson
              v-if="option.value !== FILTER_NONE"
              :name="option.label"
              :avatar-url="option.avatarUrl"
            />
            <span v-else class="muted">未指派</span>
          </el-option>
        </el-select>

        <el-popover
          placement="bottom-start"
          width="min(600px, calc(100vw - 24px))"
          trigger="click"
        >
          <template #reference>
            <el-button class="filterbar__more" :class="{ 'is-active': collapsedCount > 0 }">
              <span class="i-carbon-filter text-[13px] mr-1" />
              更多筛选
              <span v-if="collapsedCount > 0" class="filterbar__more-badge">
                {{ collapsedCount }}
              </span>
            </el-button>
          </template>

          <div class="more-filters">
            <div class="more-filters__grid">
              <div class="more-field">
                <span class="more-field__label">模块</span>
                <el-select
                  v-model="moduleModel"
                  multiple
                  collapse-tags
                  collapse-tags-tooltip
                  filterable
                  clearable
                  placeholder="模块"
                  no-match-text="无匹配项"
                  class="more-field__control"
                >
                  <el-option label="未指派模块" :value="FILTER_NONE" />
                  <el-option
                    v-for="moduleName in moduleOptions"
                    :key="moduleName"
                    :label="moduleName"
                    :value="moduleName"
                  />
                </el-select>
              </div>

              <div class="more-field">
                <span class="more-field__label">优先级</span>
                <el-select
                  v-model="priorityModel"
                  multiple
                  collapse-tags
                  collapse-tags-tooltip
                  filterable
                  clearable
                  placeholder="优先级"
                  no-match-text="无匹配项"
                  class="more-field__control"
                >
                  <el-option
                    v-for="option in WORK_ITEM_PRIORITY_OPTIONS"
                    :key="option.value"
                    :label="option.label"
                    :value="option.value"
                  />
                </el-select>
              </div>

              <div class="more-field">
                <span class="more-field__label">标签</span>
                <el-select
                  v-model="labelModel"
                  multiple
                  collapse-tags
                  collapse-tags-tooltip
                  filterable
                  clearable
                  placeholder="标签"
                  no-match-text="无匹配项"
                  class="more-field__control"
                >
                  <el-option
                    v-for="label in labelOptions"
                    :key="label"
                    :label="label"
                    :value="label"
                  />
                </el-select>
              </div>

              <div class="more-field">
                <span class="more-field__label">迭代</span>
                <el-select
                  v-model="iterationModel"
                  multiple
                  collapse-tags
                  collapse-tags-tooltip
                  filterable
                  clearable
                  placeholder="迭代"
                  no-match-text="无匹配项"
                  class="more-field__control"
                >
                  <el-option label="未归属迭代" :value="FILTER_NONE" />
                  <el-option
                    v-for="iteration in iterations"
                    :key="iteration.id"
                    :label="iteration.name"
                    :value="iteration.id"
                  />
                </el-select>
              </div>

              <div class="more-field">
                <span class="more-field__label">里程碑</span>
                <el-select
                  v-model="milestoneModel"
                  multiple
                  collapse-tags
                  collapse-tags-tooltip
                  filterable
                  clearable
                  placeholder="里程碑"
                  no-match-text="无匹配项"
                  class="more-field__control"
                >
                  <el-option label="未归属里程碑" :value="FILTER_NONE" />
                  <el-option
                    v-for="milestone in milestones"
                    :key="milestone.id"
                    :label="milestone.name"
                    :value="milestone.id"
                  />
                </el-select>
              </div>

              <div class="more-field">
                <span class="more-field__label">逾期</span>
                <el-checkbox
                  :model-value="overdueModel"
                  @change="overdueModel = Boolean($event)"
                >
                  仅看逾期
                </el-checkbox>
              </div>

              <div class="more-field">
                <span class="more-field__label">验收</span>
                <el-checkbox
                  :model-value="pendingVerificationModel"
                  @change="pendingVerificationModel = Boolean($event)"
                >
                  仅看待验证
                </el-checkbox>
              </div>

              <div class="more-field">
                <span class="more-field__label">创建日期</span>
                <el-date-picker
                  v-model="createdRange"
                  type="daterange"
                  range-separator="至"
                  start-placeholder="开始日期"
                  end-placeholder="结束日期"
                  value-format="YYYY-MM-DD"
                  class="more-field__control"
                />
              </div>

              <div class="more-field">
                <span class="more-field__label">截止日期</span>
                <el-date-picker
                  v-model="dueRange"
                  type="daterange"
                  range-separator="至"
                  start-placeholder="开始日期"
                  end-placeholder="结束日期"
                  value-format="YYYY-MM-DD"
                  class="more-field__control"
                />
              </div>
            </div>
          </div>
        </el-popover>

        <div class="filterbar__spacer" />
        <span class="filterbar__count">
          <template v-if="hasActiveFilters">已应用 <b>{{ chips.length }}</b> 个条件</template>
          <template v-else>未使用筛选</template>
        </span>
        <el-button text size="small" @click="resetAll">重置</el-button>
      </div>

      <div v-if="chips.length" class="filterbar__row">
        <div class="active-filters">
          <span class="active-filters__label">已选</span>
          <span v-for="chip in chips" :key="chip.key" class="filter-chip">
            <span class="filter-chip__k">{{ chip.label }}</span>
            <b>{{ chip.value }}</b>
            <button
              type="button"
              class="filter-chip__x"
              :aria-label="`移除 ${chip.label}`"
              @click="chip.clear()"
            >
              ×
            </button>
          </span>
          <button type="button" class="filter-clear" @click="resetAll">清空全部</button>
        </div>
      </div>
    </div>

    <!-- 表格卡 -->
    <div class="table-card">
      <div class="table-toolbar">
        <span class="table-toolbar__info">共 <b>{{ total }}</b> 项</span>
        <span class="table-toolbar__sort">
          <span class="i-carbon-sort-descending text-[12px]" />{{ sortLabel }}
        </span>
        <div class="table-toolbar__right">
          <el-select v-model="sort" size="small" class="table-toolbar__sort-select">
            <el-option
              v-for="option in ITEM_SORT_OPTIONS"
              :key="option.value"
              :label="option.label"
              :value="option.value"
            />
          </el-select>
          <el-tooltip content="刷新数据" placement="top">
            <el-button
              text
              aria-label="刷新工作项列表"
              :loading="itemsQuery.isFetching.value"
              @click="refresh"
            >
              <span class="i-carbon-renew text-[15px]" />
            </el-button>
          </el-tooltip>
          <el-dropdown trigger="click" :hide-on-click="false">
            <el-button text size="small">
              <span class="i-carbon-settings-adjust text-[14px] mr-1" />列配置
            </el-button>
            <template #dropdown>
              <div class="col-config">
                <div class="col-config__group">显示列（{{ ITEM_COLUMNS.length - hiddenColumns.length }} / {{ ITEM_COLUMNS.length }}）</div>
                <el-checkbox
                  v-for="column in ITEM_COLUMNS"
                  :key="column.key"
                  :model-value="columnVisible(column.key)"
                  @change="onColumnChange(column.key, $event)"
                >
                  {{ column.label }}
                </el-checkbox>
                <div class="col-config__foot">
                  <el-button text size="small" @click="prefs.resetColumns()">恢复默认</el-button>
                  <span class="col-config__state">
                    {{ prefs.syncedFromServer ? '已同步至账号' : '本地保存' }}
                  </span>
                </div>
                <div class="col-config__hint">
                  列配置保存至用户偏好（FR-LIST-01），刷新与换设备后保留。
                </div>
              </div>
            </template>
          </el-dropdown>
        </div>
      </div>

      <!-- 批量条 -->
      <div v-if="selectedKeys.length > 0" class="batch-bar">
        <span class="batch-bar__count">
          <el-checkbox :model-value="true" @change="clearSelection" />
          已选择 <b>{{ selectedKeys.length }}</b> 项
          <span v-if="selectedOnOtherPages > 0" class="batch-bar__pages">
            含其他页 {{ selectedOnOtherPages }} 项
          </span>
        </span>
        <span class="batch-bar__limit">单次上限 {{ BATCH_LIMIT }}</span>
        <div class="batch-bar__actions">
          <el-button size="small" :disabled="!canBatch" @click="openBatch('state')">改状态</el-button>
          <el-button size="small" :disabled="!canBatch" @click="openBatch('assignee')">改负责人</el-button>
          <el-button size="small" :disabled="!canBatch" @click="openBatch('priority')">改优先级</el-button>
          <span v-if="!canBatch" class="batch-bar__denied">需要管理员 / 负责人权限（EDIT_ANY）</span>
        </div>
        <div class="batch-bar__right">
          <span v-if="batchPreview.truncated > 0" class="batch-bar__warn">
            <span class="i-carbon-warning-filled text-[12px]" />
            超出上限，将只处理前 {{ BATCH_LIMIT }} 项
          </span>
          <el-button size="small" text @click="clearSelection">取消选择</el-button>
        </div>
      </div>

      <div v-if="isInitialLoading" class="table-skeleton">
        <el-skeleton :rows="8" animated />
      </div>

      <div v-else-if="isError" class="table-error">
        <el-alert
          type="error"
          show-icon
          :closable="false"
          title="工作项列表加载失败"
          description="请稍后重试；若持续失败，请联系项目负责人或系统管理员。"
        />
        <el-button size="small" class="mt-2" @click="refresh">重试</el-button>
      </div>

      <div v-else-if="isFilteredEmpty" class="empty">
        <div class="empty__art"><span class="i-carbon-filter text-[26px]" /></div>
        <div class="empty__title">没有匹配的工作项</div>
        <div class="empty__desc">当前筛选条件下没有结果，清除筛选后可查看全部工作项。</div>
        <el-button class="mt-4" @click="resetAll">清除筛选</el-button>
      </div>

      <div v-else-if="isEmpty" class="empty">
        <div class="empty__art"><span class="i-carbon-task text-[26px]" /></div>
        <div class="empty__title">还没有工作项</div>
        <div class="empty__desc">
          {{
            isReadOnly
              ? '项目已归档，工作项只读，暂无数据。'
              : '点击右上角新建，创建第一个需求、Bug 或任务。'
          }}
        </div>
        <el-button v-if="canCreate && !isReadOnly" type="primary" class="mt-4" @click="openCreate">
          <span class="i-carbon-add mr-1" />新建工作项
        </el-button>
      </div>

      <template v-else>
        <el-table
          ref="tableRef"
          v-loading="itemsQuery.isFetching.value"
          :data="items"
          :default-sort="tableSortState"
          row-key="id"
          height="100%"
          class="steadtrack-table"
          @selection-change="onSelectionChange"
          @sort-change="onSortChange"
          @row-click="onRowClick"
        >
          <el-table-column type="selection" width="44" fixed="left" reserve-selection />

          <el-table-column
            v-if="columnVisible('itemKey')"
            prop="itemKey"
            label="编号"
            width="112"
            fixed="left"
            sortable="custom"
          >
            <template #default="{ row }">
              <span class="issue-key">{{ asItem(row).itemKey }}</span>
            </template>
          </el-table-column>

          <el-table-column v-if="columnVisible('title')" label="标题" min-width="340">
            <template #default="{ row }">
              <div class="cell-title">
                <span class="cell-title__type">
                  <ItemTypeTag :type="asItem(row).type" icon-only />
                </span>
                <span
                  v-if="asItem(row).parentChain.length > 0"
                  class="cell-title__chain"
                  :title="asItem(row).parentChain.map((p) => `${p.itemKey} ${p.title}`).join(' / ')"
                >
                  <template
                    v-for="(ancestor, index) in asItem(row).parentChain"
                    :key="ancestor.itemKey"
                  >
                    <span v-if="index > 0" class="cell-title__chain-sep">/</span>
                    <RouterLink
                      class="cell-title__chain-link"
                      :to="{
                        name: 'project-item-detail',
                        params: { projectKey: asItem(row).projectKey, itemKey: ancestor.itemKey },
                      }"
                      @click.stop
                    >
                      {{ ancestor.itemKey }}
                    </RouterLink>
                  </template>
                  <span class="cell-title__chain-sep">›</span>
                </span>
                <span class="cell-title__link">{{ asItem(row).title }}</span>
                <span
                  v-if="asItem(row).childTotal > 0"
                  class="cell-title__mark"
                  :title="`${asItem(row).childDone}/${asItem(row).childTotal} 子项已完成`"
                >
                  <span class="i-carbon-tree-view text-[12px]" />
                </span>
              </div>
            </template>
          </el-table-column>

          <el-table-column v-if="columnVisible('type')" label="类型" min-width="96">
            <template #default="{ row }">
              <ItemTypeTag :type="asItem(row).type" />
            </template>
          </el-table-column>

          <el-table-column
            v-if="columnVisible('state')"
            prop="state"
            label="状态"
            min-width="152"
            sortable="custom"
          >
            <template #default="{ row }">
              <span class="state-cell">
                <ItemStateTag :name="asItem(row).stateName" :category="asItem(row).stateCategory" />
                <span v-if="asItem(row).stateVerification" class="verification-badge">
                  待验证
                </span>
              </span>
            </template>
          </el-table-column>

          <el-table-column
            v-if="columnVisible('priority')"
            prop="priority"
            label="优先级"
            min-width="116"
            sortable="custom"
          >
            <template #default="{ row }">
              <ItemPriorityTag :value="asItem(row).priority" />
            </template>
          </el-table-column>

          <el-table-column v-if="columnVisible('assignee')" label="负责人" min-width="128">
            <template #default="{ row }">
              <ItemPerson
                :name="asItem(row).assigneeName"
                :avatar-url="asItem(row).assigneeAvatarUrl"
              />
            </template>
          </el-table-column>

          <el-table-column
            v-if="columnVisible('dueDate')"
            prop="dueDate"
            label="截止日"
            min-width="124"
            sortable="custom"
          >
            <template #default="{ row }">
              <span
                v-if="asItem(row).dueDate"
                class="due"
                :class="{ 'due--overdue': isItemOverdue(asItem(row)) }"
                :title="
                  isItemOverdue(asItem(row)) ? `已逾期 ${overdueDays(asItem(row))} 天` : undefined
                "
              >
                <span
                  v-if="isItemOverdue(asItem(row))"
                  class="i-carbon-warning-filled text-[11px]"
                />
                {{ formatDateOnly(asItem(row).dueDate) }}
              </span>
              <span v-else class="muted">—</span>
            </template>
          </el-table-column>

          <el-table-column
            v-if="columnVisible('updatedAt')"
            prop="updatedAt"
            label="更新时间"
            min-width="152"
            sortable="custom"
          >
            <template #default="{ row }">
              <span class="tabular updated-at">{{ formatDateTime(asItem(row).updatedAt) }}</span>
            </template>
          </el-table-column>

          <el-table-column v-if="columnVisible('children')" label="父子进度" min-width="152">
            <template #default="{ row }">
              <div v-if="asItem(row).childTotal > 0" class="child-progress">
                <div class="child-progress__bar">
                  <i
                    :style="{
                      width: `${Math.min(100, Math.max(0, asItem(row).childPercent))}%`,
                    }"
                  />
                </div>
                <span class="child-progress__txt">
                  {{ asItem(row).childDone }}/{{ asItem(row).childTotal }} ·
                  {{ asItem(row).childPercent }}%
                </span>
              </div>
              <span v-else class="muted">—</span>
            </template>
          </el-table-column>

          <el-table-column
            v-if="columnVisible('comments')"
            label="评论"
            min-width="84"
            align="center"
          >
            <template #default="{ row }">
              <span v-if="asItem(row).commentCount > 0" class="comment-count">
                <span class="i-carbon-chat text-[12px]" />{{ asItem(row).commentCount }}
              </span>
              <span v-else class="muted">—</span>
            </template>
          </el-table-column>
        </el-table>

        <!--
          窄屏卡片列表（< 1100px 显示，宽屏由 CSS 隐藏）。
          与表格共用 items / selectedRows，不新增请求；勾选会同步回表格的
          selection store，跨断点切换时选择不丢失。
        -->
        <div
          v-loading="itemsQuery.isFetching.value"
          class="item-cards"
          role="list"
          aria-label="工作项列表"
        >
          <article
            v-for="row in items"
            :key="row.id"
            class="item-card"
            :class="{ 'is-selected': isRowSelected(row) }"
            role="listitem"
            tabindex="0"
            :aria-label="`${row.itemKey} ${row.title}，打开详情`"
            @click="openItem(row)"
            @keydown.enter="openItem(row)"
          >
            <el-checkbox
              class="item-card__check"
              :model-value="isRowSelected(row)"
              :aria-label="`选择 ${row.itemKey}`"
              @click.stop
              @keydown.enter.stop
              @change="onCardSelect(row, $event)"
            />
            <div class="item-card__body">
              <div class="item-card__head">
                <span class="issue-key">{{ row.itemKey }}</span>
                <ItemTypeTag :type="row.type" icon-only />
                <span class="item-card__title" :title="row.title">{{ row.title }}</span>
              </div>
              <div class="item-card__meta">
                <ItemStateTag :name="row.stateName" :category="row.stateCategory" />
                <ItemPriorityTag :value="row.priority" />
                <ItemPerson :name="row.assigneeName" :avatar-url="row.assigneeAvatarUrl" />
                <span class="item-card__meta-item" title="截止日期">
                  <span
                    v-if="isItemOverdue(row)"
                    class="i-carbon-warning-filled text-[11px]"
                  />
                  <span v-else class="i-carbon-calendar text-[12px]" />
                  <span :class="{ 'due--overdue': isItemOverdue(row) }">
                    {{ formatDateOnly(row.dueDate) }}
                  </span>
                </span>
                <span class="item-card__meta-item" title="更新时间">
                  <span class="i-carbon-time text-[12px]" />
                  {{ formatDateTime(row.updatedAt) }}
                </span>
              </div>
            </div>
          </article>
        </div>

        <div class="table-foot">
          <span class="table-foot__info">
            显示第 {{ rangeStart }}–{{ rangeEnd }} 条，共 {{ total }} 条
          </span>
          <el-pagination
            v-model:current-page="page"
            v-model:page-size="size"
            size="small"
            background
            layout="sizes, prev, pager, next, jumper"
            :total="total"
            :page-sizes="[...ITEM_PAGE_SIZES]"
          />
        </div>
      </template>
    </div>

    <QuickCreateDialog
      v-model="createDialogOpen"
      :project-key="projectKey"
      project-locked
      @created="onCreated"
    />

    <!-- 批量确认 -->
    <el-dialog
      v-model="batchDialogOpen"
      :title="`批量${batchActionLabel}`"
      width="540px"
      align-center
      :close-on-click-modal="false"
    >
      <div class="batch-dialog">
        <div class="batch-dialog__summary">
          <div>
            已选择 <b>{{ selectedKeys.length }}</b> 项
            <span v-if="batchPreview.truncated > 0" class="batch-dialog__trim">
              （单次上限 {{ BATCH_LIMIT }}，将只处理前 {{ BATCH_LIMIT }} 项）
            </span>
          </div>
          <div>操作类型：<b>{{ batchActionLabel }}</b></div>
          <div>目标值：<b>{{ batchTargetLabel }}</b></div>
        </div>

        <el-form label-position="top">
          <el-form-item v-if="batchAction === 'state'" label="目标状态">
            <el-select
              v-model="batchStateId"
              filterable
              placeholder="选择目标状态"
              no-match-text="无匹配项"
              style="width: 100%"
            >
              <el-option v-for="state in states" :key="state.id" :label="state.name" :value="state.id">
                <ItemStateTag :name="state.name" :category="state.category" />
              </el-option>
            </el-select>
          </el-form-item>
          <el-form-item v-else-if="batchAction === 'assignee'" label="目标负责人">
            <el-select
              v-model="batchAssigneeId"
              clearable
              filterable
              placeholder="留空表示未指派"
              no-match-text="无匹配项"
              style="width: 100%"
            >
              <el-option
                v-for="member in members"
                :key="member.userId"
                :label="member.displayName"
                :value="member.userId"
              >
                <ItemPerson :name="member.displayName" :avatar-url="member.avatarUrl" />
              </el-option>
            </el-select>
          </el-form-item>
          <el-form-item v-else label="目标优先级">
            <el-select v-model="batchPriority" style="width: 100%">
              <el-option
                v-for="option in WORK_ITEM_PRIORITY_OPTIONS"
                :key="option.value"
                :label="option.label"
                :value="option.value"
              />
            </el-select>
          </el-form-item>
        </el-form>

        <p class="batch-dialog__note">
          批量变更会为每个工作项各写入一条状态事件，操作人记为当前用户。若其中某项已被他人修改（版本号不一致），
          该项会失败并在结果中列出，不会静默覆盖。
        </p>
        <div v-if="batchError" class="dialog-error">{{ batchError }}</div>
      </div>
      <template #footer>
        <el-button @click="batchDialogOpen = false">取消</el-button>
        <el-button
          type="primary"
          :loading="batchMutation.isPending.value"
          :disabled="!canSubmitBatch"
          @click="submitBatch"
        >
          确认执行
        </el-button>
      </template>
    </el-dialog>

    <!-- 批量结果 -->
    <el-dialog v-model="batchResultOpen" title="批量操作结果" width="680px" align-center>
      <div v-if="batchSummary" class="batch-result">
        <div class="batch-result__summary">
          <span class="batch-result__ok">成功 {{ batchSummary.successCount }} 项</span>
          <span class="batch-result__fail">失败 {{ batchSummary.failedCount }} 项</span>
          <span class="muted">共 {{ batchSummary.total }} 项</span>
        </div>
        <el-table :data="batchRows" size="small" max-height="360" class="batch-result__table">
          <el-table-column prop="itemKey" label="编号" width="100" />
          <el-table-column prop="title" label="标题" min-width="180" show-overflow-tooltip />
          <el-table-column label="结果" width="82">
            <template #default="{ row }">
              <el-tag :type="row.ok ? 'success' : 'danger'" size="small">
                {{ row.ok ? '成功' : '失败' }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column label="失败原因" min-width="180">
            <template #default="{ row }">
              <span v-if="row.ok" class="muted">—</span>
              <span v-else class="batch-result__reason">
                {{ row.code ? `[${row.code}] ` : '' }}{{ row.message || '未知错误' }}
              </span>
            </template>
          </el-table-column>
        </el-table>
      </div>
      <template #footer>
        <el-button type="primary" @click="batchResultOpen = false">关闭</el-button>
      </template>
    </el-dialog>
  </section>
</template>

<style scoped>
.items-page {
  max-width: var(--page-max-list);
  margin-inline: auto;
  /* 固定占满内容区高度：列表条数变化只滚动内部，不改变页面高度 */
  height: 100%;
  min-height: 0;
  display: flex;
  flex-direction: column;
}

.items-page > .table-card {
  flex: 1;
  display: flex;
  flex-direction: column;
}

.items-page > .table-card > .el-table,
.items-page > .table-card > .table-skeleton,
.items-page > .table-card > .table-error,
.items-page > .table-card > .empty {
  flex: 1;
  min-height: 0;
}

/* 表格固定高度，条数变化只滚动内部 */
.items-page > .table-card > .el-table {
  overflow: hidden;
}

.items-page > .table-card > .table-foot {
  margin-top: auto;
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

.tooltip-wrap {
  display: inline-flex;
}

.view-switch {
  display: inline-flex;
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

/* 筛选栏 */
.filterbar {
  padding: 10px 14px;
  margin-bottom: 12px;
  background: var(--n-0);
  border: 1px solid var(--n-200);
  border-radius: var(--r-lg);
  box-shadow: var(--sh-xs);
}

.filterbar__row {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
}

.filterbar__row + .filterbar__row {
  padding-top: 8px;
  margin-top: 8px;
  border-top: 1px dashed var(--n-200);
}

.filterbar__keyword {
  width: 220px;
}

.filterbar__select {
  width: 132px;
}

.filterbar__select--type {
  width: 124px;
}

.filterbar__select--state {
  width: 140px;
}

.filterbar__select--person {
  width: 136px;
}

.filterbar :deep(.el-select__wrapper),
.filterbar :deep(.el-input__wrapper) {
  min-height: 30px;
  font-size: 12.5px;
}

.filterbar :deep(.el-checkbox__label) {
  font-size: 12.5px;
}

.filterbar__spacer {
  flex: 1;
}

.filterbar__more {
  height: 30px;
  padding: 0 10px;
  font-size: 12.5px;
}

.filterbar__more.is-active {
  color: var(--brand-700);
  background: var(--brand-50);
  border-color: var(--brand-200);
}

.filterbar__more-badge {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  min-width: 16px;
  height: 16px;
  padding: 0 4px;
  margin-left: 5px;
  font-size: 11px;
  font-weight: 600;
  line-height: 1;
  color: var(--n-0);
  background: var(--brand-500);
  border-radius: var(--r-full);
}

/* 「更多筛选」浮层内容（el-popover，随组件模板渲染，scoped 样式仍生效） */
.more-filters {
  display: flex;
  flex-direction: column;
}

.more-filters__grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 12px;
}

.more-field {
  display: flex;
  flex-direction: column;
  gap: 5px;
  min-width: 0;
}

.more-field__label {
  font-size: 11.5px;
  line-height: 16px;
  color: var(--n-500);
}

.more-field__control {
  width: 100% !important;
  min-width: 0;
}

.more-field :deep(.el-date-editor) {
  width: 100%;
  min-width: 0;
}

.more-field :deep(.el-range-input) {
  min-width: 0;
}

.more-field :deep(.el-checkbox) {
  height: 30px;
}

@media (max-width: 640px) {
  .more-filters__grid {
    grid-template-columns: minmax(0, 1fr);
  }
}

.filterbar__count {
  font-size: 12px;
  color: var(--n-500);
  white-space: nowrap;
}

.filterbar__count b {
  font-weight: 600;
  color: var(--n-800);
}

.active-filters {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
}

.active-filters__label {
  margin-right: 2px;
  font-size: 12px;
  color: var(--n-500);
}

.filter-chip {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  height: 22px;
  padding: 0 4px 0 7px;
  font-size: 11.5px;
  color: var(--brand-700);
  background: var(--brand-50);
  border: 1px solid var(--brand-100);
  border-radius: var(--r-sm);
}

.filter-chip b {
  font-weight: 500;
}

.filter-chip__k {
  color: var(--brand-500);
  opacity: 0.75;
}

.filter-chip__x {
  display: grid;
  place-items: center;
  width: 16px;
  height: 16px;
  padding: 0;
  font-size: 12px;
  line-height: 1;
  color: var(--brand-600);
  background: transparent;
  border: 0;
  border-radius: 3px;
  cursor: pointer;
}

.filter-chip__x:hover {
  color: var(--brand-800);
  background: var(--brand-100);
}

.filter-clear {
  padding: 0 4px;
  font-size: 11.5px;
  color: var(--n-500);
  background: none;
  border: 0;
  cursor: pointer;
}

.filter-clear:hover {
  color: var(--danger-text);
}

/* 表格卡 */
.table-card {
  overflow: hidden;
  background: var(--n-0);
  border: 1px solid var(--n-200);
  border-radius: var(--r-lg);
  box-shadow: var(--sh-xs);
}

.table-toolbar {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 10px 14px;
  border-bottom: 1px solid var(--n-200);
}

.table-toolbar__info {
  font-size: 12.5px;
  color: var(--n-500);
}

.table-toolbar__info b {
  font-weight: 600;
  color: var(--n-800);
  font-variant-numeric: tabular-nums;
}

.table-toolbar__sort {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  font-size: 12px;
  color: var(--n-500);
}

.table-toolbar__sort-select {
  width: 160px;
}

.table-toolbar__right {
  display: flex;
  align-items: center;
  gap: 6px;
  margin-left: auto;
}

.col-config {
  min-width: 220px;
  padding: 4px 0;
}

.col-config__group {
  padding: 6px 12px 2px;
  font-size: 11px;
  color: var(--n-400);
  letter-spacing: 0.04em;
}

.col-config :deep(.el-checkbox) {
  display: flex;
  height: 30px;
  padding: 0 12px;
  margin-right: 0;
}

.col-config :deep(.el-checkbox:hover) {
  background: var(--n-50);
}

.col-config__foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 8px 12px 4px;
  margin-top: 4px;
  border-top: 1px solid var(--n-200);
}

.col-config__state {
  font-size: 11px;
  color: var(--n-400);
}

.col-config__hint {
  padding: 2px 12px 8px;
  font-size: 11px;
  line-height: 16px;
  color: var(--n-400);
}

/* 批量条：固定在底部，不推动表格 */
.batch-bar {
  position: fixed;
  left: 50%;
  bottom: 18px;
  z-index: 70;
  transform: translateX(-50%);
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 10px;
  max-width: min(980px, calc(100vw - 32px));
  padding: 8px 12px 8px 16px;
  background: #2b251d;
  color: rgba(255, 255, 255, 0.86);
  border: 0;
  border-radius: var(--r-full);
  box-shadow: var(--sh-lg);
}

.batch-bar__count {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 12.5px;
  font-weight: 500;
  color: #fff;
}

.batch-bar__count b {
  font-variant-numeric: tabular-nums;
}

.batch-bar :deep(.el-checkbox__inner) {
  background: transparent;
  border-color: rgba(255, 255, 255, 0.5);
}

.batch-bar__pages {
  padding: 0 6px;
  font-size: 11px;
  font-weight: 400;
  line-height: 18px;
  color: #fff;
  background: rgba(255, 255, 255, 0.12);
  border: 1px solid rgba(255, 255, 255, 0.16);
  border-radius: var(--r-full);
}

.batch-bar__limit {
  padding: 0 8px;
  font-size: 11.5px;
  line-height: 18px;
  color: rgba(255, 255, 255, 0.72);
  background: rgba(255, 255, 255, 0.1);
  border: 1px solid rgba(255, 255, 255, 0.14);
  border-radius: var(--r-full);
}

.batch-bar__actions {
  display: flex;
  align-items: center;
  gap: 6px;
}

.batch-bar__actions :deep(.el-button) {
  color: #fff;
  background: rgba(255, 255, 255, 0.12);
  border-color: transparent;
}

.batch-bar__actions :deep(.el-button:hover) {
  background: rgba(255, 255, 255, 0.2);
}

.batch-bar__actions :deep(.el-button.is-disabled) {
  color: rgba(255, 255, 255, 0.4);
  background: rgba(255, 255, 255, 0.06);
}

.batch-bar__denied {
  font-size: 11.5px;
  color: #f6dca4;
}

.batch-bar__right {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-left: auto;
}

.batch-bar__right :deep(.el-button) {
  color: rgba(255, 255, 255, 0.8);
}

.batch-bar__warn {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  font-size: 11.5px;
  color: #f6dca4;
}

.table-skeleton {
  padding: 20px 18px;
}

.table-error {
  margin: 16px;
}

.steadtrack-table {
  --el-table-border-color: var(--n-200);
  --el-table-header-bg-color: var(--n-50);
  --el-table-row-hover-bg-color: var(--v3-surface-2);
  --el-table-text-color: var(--n-700);
  --el-table-header-text-color: var(--n-500);
  font-size: 13px;
}

.steadtrack-table :deep(th.el-table__cell) {
  height: 46px;
  padding: 0;
  font-size: 11.5px;
  font-weight: 600;
  letter-spacing: 0.01em;
  background: var(--n-25) !important;
  border-bottom: 1px solid var(--n-200);
}

.steadtrack-table :deep(td.el-table__cell) {
  height: var(--row-h);
  padding: 0;
  border-bottom: 1px solid var(--n-100);
}

.steadtrack-table :deep(.cell) {
  display: flex;
  align-items: center;
  gap: 4px;
  min-width: 0;
  padding: 0 14px;
  line-height: 22px;
}

.steadtrack-table :deep(.el-table__row) {
  cursor: pointer;
}

.issue-key {
  font-family: var(--font-mono);
  font-size: 12px;
  letter-spacing: -0.01em;
  color: var(--n-500);
  white-space: nowrap;
}

.state-cell {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  min-width: 0;
}

.verification-badge {
  padding: 1px 6px;
  font-size: 11px;
  line-height: 16px;
  color: var(--warning-text);
  white-space: nowrap;
  background: var(--warning-bg);
  border: 1px solid var(--warning-bd);
  border-radius: 999px;
}

.cell-title {
  display: flex;
  align-items: center;
  gap: 8px;
  width: 100%;
  min-width: 0;
}

.cell-title__chain {
  display: inline-flex;
  flex: 0 1 auto;
  align-items: center;
  gap: 2px;
  min-width: 0;
  max-width: 38%;
  overflow: hidden;
  font-family: var(--font-mono);
  font-size: 11px;
  color: var(--n-400);
  white-space: nowrap;
}

.cell-title__chain-sep {
  color: var(--n-300);
}

.cell-title__chain-link {
  color: var(--n-400);
  text-decoration: none;
}

.cell-title__chain-link:hover {
  color: var(--brand-600);
}

.cell-title__type {
  flex: none;
}

.cell-title__link {
  min-width: 0;
  overflow: hidden;
  font-size: 13px;
  font-weight: 500;
  color: var(--n-900);
  text-overflow: ellipsis;
  white-space: nowrap;
}

.cell-title__mark {
  flex: none;
  color: var(--n-400);
}

.due {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  font-size: 12px;
  color: var(--n-600);
  white-space: nowrap;
  font-variant-numeric: tabular-nums;
}

.due--overdue {
  font-weight: 500;
  color: var(--danger-text);
}

.updated-at {
  font-size: 12px;
  color: var(--n-500);
}

.child-progress {
  display: flex;
  align-items: center;
  gap: 6px;
  min-width: 0;
}

.child-progress__bar {
  flex: 1;
  height: 4px;
  overflow: hidden;
  background: var(--n-200);
  border-radius: 2px;
}

.child-progress__bar i {
  display: block;
  height: 100%;
  background: var(--cat-done-dot);
  border-radius: 2px;
}

.child-progress__txt {
  font-size: 11px;
  color: var(--n-500);
  white-space: nowrap;
  font-variant-numeric: tabular-nums;
}

.comment-count {
  display: inline-flex;
  align-items: center;
  gap: 3px;
  font-size: 11.5px;
  color: var(--n-500);
  font-variant-numeric: tabular-nums;
}

/* 窄屏卡片列表（< 1100px 显示，宽屏隐藏） -------------------------------- */
.item-cards {
  display: none;
  flex-direction: column;
  border-top: 1px solid var(--n-100);
}

.item-card {
  display: flex;
  align-items: flex-start;
  gap: 10px;
  padding: 12px 14px;
  background: var(--n-0);
  border-bottom: 1px solid var(--n-100);
  cursor: pointer;
}

.item-card:last-child {
  border-bottom: 0;
}

.item-card:hover {
  background: var(--v3-surface-2);
}

.item-card.is-selected {
  background: var(--brand-50);
}

.item-card__check {
  flex: none;
  height: 20px;
}

.item-card__body {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.item-card__head {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
}

.item-card__title {
  min-width: 0;
  overflow: hidden;
  font-size: 13px;
  font-weight: 500;
  color: var(--n-900);
  text-overflow: ellipsis;
  white-space: nowrap;
}

.item-card__meta {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px 14px;
  font-size: 11.5px;
  color: var(--n-500);
}

.item-card__meta-item {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  white-space: nowrap;
  font-variant-numeric: tabular-nums;
}

.table-foot {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 10px 14px;
  background: var(--n-25);
  border-top: 1px solid var(--n-200);
}

.table-foot__info {
  font-size: 12px;
  color: var(--n-500);
  font-variant-numeric: tabular-nums;
}

.table-foot :deep(.el-pagination) {
  --el-pagination-font-size: 12px;
  --el-pagination-button-height: 28px;
  --el-pagination-button-width: 28px;
  margin-left: auto;
}

.empty {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  min-height: 300px;
  padding: 40px 20px;
  text-align: center;
}

.empty__art {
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

.empty__title {
  font-size: 14px;
  font-weight: 600;
  color: var(--n-800);
}

.empty__desc {
  max-width: 420px;
  margin-top: 5px;
  font-size: 12px;
  line-height: 19px;
  color: var(--n-500);
}

/* 批量弹窗 */
.batch-dialog__summary {
  display: flex;
  flex-direction: column;
  gap: 4px;
  padding: 10px 12px;
  margin-bottom: 14px;
  font-size: 12.5px;
  color: var(--n-600);
  background: var(--brand-50);
  border: 1px solid var(--brand-100);
  border-radius: var(--r-md);
}

.batch-dialog__summary b {
  color: var(--n-900);
}

.batch-dialog__trim {
  color: var(--warning-text);
}

.batch-dialog__note {
  margin-top: 4px;
  font-size: 11.5px;
  line-height: 18px;
  color: var(--n-500);
}

.dialog-error {
  padding: 8px 10px;
  margin-top: 10px;
  font-size: 12px;
  color: var(--danger-text);
  background: var(--danger-bg);
  border: 1px solid var(--danger-bd);
  border-radius: var(--r-md);
}

.batch-result__summary {
  display: flex;
  align-items: center;
  gap: 14px;
  margin-bottom: 10px;
  font-size: 12.5px;
}

.batch-result__ok {
  font-weight: 600;
  color: var(--success-text);
}

.batch-result__fail {
  font-weight: 600;
  color: var(--danger-text);
}

.batch-result__table {
  --el-table-header-bg-color: var(--n-50);
}

.batch-result__reason {
  font-size: 11.5px;
  color: var(--danger-text);
}

@media (max-width: 1280px) {
  .page-head {
    flex-wrap: wrap;
  }

  .filterbar__keyword {
    width: 168px;
  }
}

/**
 * < 1100px：表格切换为卡片列表。表格只做 CSS 隐藏、仍保持挂载，
 * 表头排序与 `reserve-selection` 的内部状态不受影响；卡片勾选会同步回表格。
 */
@media (max-width: 1099.98px) {
  .steadtrack-table {
    display: none;
  }

  .item-cards {
    display: flex;
  }

  .table-foot {
    flex-wrap: wrap;
  }

  .table-foot :deep(.el-pagination) {
    flex-wrap: wrap;
    justify-content: flex-end;
  }
}
</style>