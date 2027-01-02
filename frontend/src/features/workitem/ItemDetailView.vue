<script setup lang="ts">
import { computed, reactive, ref } from 'vue'
import { RouterLink, useRoute, useRouter, type RouteLocationRaw } from 'vue-router'
import { useInfiniteQuery, useMutation, useQuery, useQueryClient } from '@tanstack/vue-query'
import { ElMessage, ElMessageBox } from 'element-plus'
import { fetchProjectRole, listMembers, listStates } from '@/api/projects'
import { listIterations, listMilestones } from '@/api/iterations'
import { qk, iterationKeys, milestoneKeys } from '@/api/queryKeys'
import { ApiError, type StateCategory } from '@/api/types'
import { invalidateBoard, invalidateExternalLinks, invalidateItemLists } from '@/api/invalidation'
import { ITEM_LIST_BACK_KEY, resolveItemListBackTarget } from '@/composables/useItemFilter'
import {
  deleteWorkItem,
  fetchWorkItem,
  listWorkItemEvents,
  listWorkItemFacets,
  listWorkItems,
  listVerifications,
  patchWorkItem,
  restoreWorkItem,
  submitVerification,
  type VerificationConclusion,
  type WorkItemEventResponse,
  type WorkItemPatchPayload,
  type WorkItemPriority,
  type WorkItemResponse,
  type WorkItemType,
} from '@/api/workitems'
import {
  allowsManifestMutation,
  fetchWorkItemReleaseSummary,
  listJointIterations,
  type DeliveryCandidateResponse,
  type JointIterationDetailResponse,
  type JointIterationSummaryResponse,
  type WorkItemReleaseSummaryResponse,
} from '@/api/releases'
import { useProjectContext } from '@/features/project/useProjectContext'
import { isArchivedProject, roleAllows } from '@/features/project/projectPermissions'
import { useAuthStore } from '@/stores/auth'
import CreateReleaseDialog from '@/features/release/CreateReleaseDialog.vue'
import ManualCandidateDialog from '@/features/release/ManualCandidateDialog.vue'
import {
  formatBranchShortName,
  formatReleaseDateTime,
  jointIterationStatusText,
  jointIterationStatusTone,
  manifestRevisionStatusText,
  memberStatusText,
  producerTypeText,
  shortSha,
} from '@/features/release/releaseFormat'
import { releaseKeys } from '@/features/release/releaseQueryKeys'
import ItemFormDialog from '@/features/workitem/ItemFormDialog.vue'
import CommentThread from '@/features/workitem/components/CommentThread.vue'
import ExternalLinksSection from '@/features/workitem/components/ExternalLinksSection.vue'
import ItemLinkedIterations from '@/features/workitem/components/ItemLinkedIterations.vue'
import ItemChildrenSection from '@/features/workitem/components/ItemChildrenSection.vue'
import ItemPerson from '@/features/workitem/components/ItemPerson.vue'
import ItemPriorityTag from '@/features/workitem/components/ItemPriorityTag.vue'
import ItemSeverityTag from '@/features/workitem/components/ItemSeverityTag.vue'
import ItemStateTag from '@/features/workitem/components/ItemStateTag.vue'
import ItemTypeTag from '@/features/workitem/components/ItemTypeTag.vue'
import WorklogSection from '@/features/workitem/WorklogSection.vue'
import AiAutomationSection from '@/features/ai/AiAutomationSection.vue'
import BugLinkedAiJobsSection from '@/features/ai/BugLinkedAiJobsSection.vue'
import RequirementEstimateSummary from '@/features/workitem/RequirementEstimateSummary.vue'
import StageEffortSection from '@/features/workitem/StageEffortSection.vue'
import {
  eventActionLabel,
  eventFieldLabel,
  eventHasDiff,
  eventTone,
  formatDateOnly,
  formatDateTime,
  formatEstimateHours,
  formatEventValue,
  isItemOverdue,
  overdueDays,
  STATE_CATEGORY_META,
  WORK_ITEM_PRIORITY_OPTIONS,
  workItemTypeLabel,
} from '@/features/workitem/itemFormat'
import { facetValueList } from '@/features/workitem/itemFacets'
import {
  canDeleteItem,
  canEditItem,
  canRestoreItem,
  isItemDeleted,
} from '@/features/workitem/itemPermissions'
import {
  normalizeLabels,
  validateEstimateHours,
  validateItemDates,
  validateLabels,
} from '@/features/workitem/itemValidation'
import { renderMarkdown } from '@/features/workitem/markdown'

/**
 * 工作项详情（整页，评审决策 D-09 / FR-ITEM-02/03/04/07）。
 *
 * 右侧属性栏就地修改走 PATCH + If-Match；409 + 4003 时提示并重新拉取最新版本，
 * 不静默覆盖。变更历史按 20 条分页，可加载更多。
 */
const EVENT_PAGE_SIZE = 20

const route = useRoute()
const router = useRouter()
const queryClient = useQueryClient()
const auth = useAuthStore()
const { projectKey, project } = useProjectContext()

const itemKey = computed(() => {
  const value = route.params.itemKey
  return typeof value === 'string' ? value : ''
})
const isReadOnly = computed(() => isArchivedProject(project.value))

// ---------------------------------------------------------------------------
// 查询：详情 / 状态 / 成员 / 角色 / 事件
// ---------------------------------------------------------------------------
const itemQuery = useQuery({
  queryKey: computed(() => qk.item(itemKey.value)),
  queryFn: () => fetchWorkItem(itemKey.value),
  enabled: computed(() => Boolean(itemKey.value)),
})

const item = computed<WorkItemResponse | null>(() => itemQuery.data.value ?? null)
const isItemLoading = computed(() => itemQuery.isPending.value)
const itemLoadError = computed(() => itemQuery.isError.value)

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
const stateCategoryById = computed<Record<string, StateCategory>>(() =>
  Object.fromEntries(states.value.map((state) => [state.id, state.category])),
)

/** 后端只允许切到启用状态；当前状态即使已停用也要保留回显。 */
const selectableStates = computed(() => {
  const currentId = item.value?.stateId
  return states.value.filter((state) => state.active || state.id === currentId)
})

const membersQuery = useQuery({
  queryKey: computed(() => qk.members(projectKey.value)),
  queryFn: () => listMembers(projectKey.value),
  enabled: computed(() => Boolean(projectKey.value)),
})

const members = computed(() => membersQuery.data.value ?? [])
const memberNameById = computed<Record<string, string>>(() =>
  Object.fromEntries(members.value.map((member) => [member.userId, member.displayName])),
)

/** 迭代 / 里程碑字典：属性栏回显与事件值映射共用（M3-2）。 */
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
const iterationNameById = computed<Record<string, string>>(() =>
  Object.fromEntries((iterationsQuery.data.value ?? []).map((row) => [row.id, row.name])),
)
const milestoneNameById = computed<Record<string, string>>(() =>
  Object.fromEntries((milestonesQuery.data.value ?? []).map((row) => [row.id, row.name])),
)

/** 模块 / 标签候选：与列表页、编辑弹窗共享同一 query key（写操作后随 items 前缀失效）。 */
const facetsQuery = useQuery({
  queryKey: computed(() => qk.itemFacets(projectKey.value)),
  queryFn: () => listWorkItemFacets(projectKey.value),
  enabled: computed(() => Boolean(projectKey.value)),
  staleTime: 5 * 60_000,
})

/** 迭代 / 里程碑下拉：按 sort + 名称排序；历史值不在列表中时补一条，避免回显空白。 */
const iterationOptions = computed(() => {
  const options = [...(iterationsQuery.data.value ?? [])]
    .sort((left, right) => left.sort - right.sort || left.name.localeCompare(right.name, 'zh-CN'))
    .map((row) => ({ id: row.id, name: row.name }))
  const current = item.value
  if (current?.iterationId && !options.some((option) => option.id === current.iterationId)) {
    options.unshift({
      id: current.iterationId,
      name: current.iterationName ?? current.iterationId,
    })
  }
  return options
})

const milestoneOptions = computed(() => {
  const options = [...(milestonesQuery.data.value ?? [])]
    .sort((left, right) => left.sort - right.sort || left.name.localeCompare(right.name, 'zh-CN'))
    .map((row) => ({ id: row.id, name: row.name }))
  const current = item.value
  if (current?.milestoneId && !options.some((option) => option.id === current.milestoneId)) {
    options.unshift({
      id: current.milestoneId,
      name: current.milestoneName ?? current.milestoneId,
    })
  }
  return options
})

const moduleOptions = computed(() =>
  facetValueList(facetsQuery.data.value, 'modules', item.value?.module ? [item.value.module] : []),
)
const labelOptions = computed(() =>
  facetValueList(facetsQuery.data.value, 'labels', item.value?.labels ?? []),
)

/** 成员被移出项目后仍能显示工作项上的历史负责人，避免下拉出现空白。 */
const assigneeOptions = computed(() => {
  const options = members.value.map((member) => ({
    id: member.userId,
    name: member.displayName,
    avatarUrl: member.avatarUrl,
    selectable: true,
  }))
  const current = item.value
  if (current?.assigneeId && !options.some((option) => option.id === current.assigneeId)) {
    options.unshift({
      id: current.assigneeId,
      name: current.assigneeName ?? current.assigneeId,
      avatarUrl: current.assigneeAvatarUrl,
      selectable: false,
    })
  }
  return options
})

const roleQuery = useQuery({
  queryKey: computed(() => qk.projectRole(projectKey.value)),
  queryFn: () => fetchProjectRole(projectKey.value),
  enabled: computed(() => Boolean(projectKey.value)),
})
const role = computed(() => roleQuery.data.value?.role ?? null)

const eventsQuery = useInfiniteQuery({
  queryKey: computed(() => qk.itemEvents(itemKey.value, { page: 1, size: EVENT_PAGE_SIZE })),
  queryFn: ({ pageParam }) =>
    listWorkItemEvents(itemKey.value, { page: pageParam, size: EVENT_PAGE_SIZE }),
  initialPageParam: 1,
  getNextPageParam: (lastPage) => {
    const loaded = lastPage.page * lastPage.size
    return loaded < lastPage.total ? lastPage.page + 1 : undefined
  },
  enabled: computed(() => Boolean(itemKey.value)),
})

const events = computed<WorkItemEventResponse[]>(
  () => eventsQuery.data.value?.pages.flatMap((page) => page.list) ?? [],
)
const eventsTotal = computed(() => eventsQuery.data.value?.pages[0]?.total ?? 0)
const hasMoreEvents = computed(() => eventsQuery.hasNextPage.value)
const eventsPending = computed(() => eventsQuery.isPending.value)
const eventsFetchingNext = computed(() => eventsQuery.isFetchingNextPage.value)

// ---------------------------------------------------------------------------
// 权限 / 展示派生
// ---------------------------------------------------------------------------
const accessContext = computed(() => ({
  role: role.value,
  userId: auth.user?.id ?? null,
  item: item.value,
  projectArchived: isReadOnly.value,
}))

const canEdit = computed(() => canEditItem(accessContext.value))
const canDelete = computed(() => canDeleteItem(accessContext.value))
const canRestore = computed(() => canRestoreItem(accessContext.value))
const deleted = computed(() => isItemDeleted(item.value))

// ---------------------------------------------------------------------------
// 交付与发布联动（联合迭代发布摘要）
// ---------------------------------------------------------------------------
const canManageRelease = computed(
  () => !isReadOnly.value && !deleted.value && roleAllows(role.value, 'MANAGE_PROJECT'),
)

const releaseSummaryQuery = useQuery({
  queryKey: computed(() => releaseKeys.workItemSummary(itemKey.value)),
  queryFn: () => fetchWorkItemReleaseSummary(itemKey.value, { silentError: true }),
  enabled: computed(() => Boolean(itemKey.value) && Boolean(item.value)),
  retry: false,
})

const releaseSummary = computed<WorkItemReleaseSummaryResponse | null>(
  () => releaseSummaryQuery.data.value ?? null,
)

const hasPendingCandidateForRelease = computed(() => {
  const summary = releaseSummary.value
  return Boolean(
    summary?.candidate &&
      !summary.activeJointIterationId &&
      summary.candidate.status === 'AVAILABLE',
  )
})

const joinableReleasesQuery = useQuery({
  queryKey: computed(() =>
    releaseKeys.list(projectKey.value, {
      status: ['DRAFT', 'ACTIVE', 'FROZEN', 'QUEUED'],
      page: 1,
      size: 50,
    }),
  ),
  queryFn: () =>
    listJointIterations(
      projectKey.value,
      { status: ['DRAFT', 'ACTIVE', 'FROZEN', 'QUEUED'], page: 1, size: 50 },
      { silentError: true },
    ),
  enabled: computed(
    () => Boolean(projectKey.value) && canManageRelease.value && hasPendingCandidateForRelease.value,
  ),
  retry: false,
})

const joinableReleases = computed<JointIterationSummaryResponse[]>(() =>
  (joinableReleasesQuery.data.value?.list ?? []).filter((entry) =>
    allowsManifestMutation(entry.status),
  ),
)

const releaseDialogVisible = ref(false)
const releaseDialogMode = ref<'create' | 'join'>('create')
const manualCandidateDialogVisible = ref(false)
const releaseDialogCandidates = computed<DeliveryCandidateResponse[]>(() =>
  releaseSummary.value?.candidate ? [releaseSummary.value.candidate] : [],
)

async function onManualCandidateRegistered(): Promise<void> {
  await Promise.all([
    queryClient.invalidateQueries({ queryKey: releaseKeys.workItemSummary(itemKey.value) }),
    queryClient.invalidateQueries({ queryKey: releaseKeys.candidatesRoot(projectKey.value) }),
  ])
}

function openCreateReleaseDialog(mode: 'create' | 'join' = 'create'): void {
  if (!canManageRelease.value || releaseDialogCandidates.value.length === 0) {
    return
  }
  releaseDialogMode.value = mode
  releaseDialogVisible.value = true
}

function goToProjectReleases(tab: 'candidates' | 'active' = 'candidates'): void {
  void router.push({
    name: 'project-releases',
    params: { projectKey: projectKey.value },
    query: tab === 'candidates' ? { tab: 'candidates' } : undefined,
  })
}

async function onReleaseCompleted(detail: JointIterationDetailResponse): Promise<void> {
  await Promise.all([
    queryClient.invalidateQueries({ queryKey: releaseKeys.workItemSummary(itemKey.value) }),
    queryClient.invalidateQueries({ queryKey: releaseKeys.all(projectKey.value) }),
  ])
  void router.push({
    name: 'project-release-detail',
    params: { projectKey: projectKey.value, releaseId: detail.id },
  })
}

// ---------------------------------------------------------------------------
// BUG 验收（STEADTRACK-20）
// ---------------------------------------------------------------------------
const verificationQuery = useQuery({
  queryKey: computed(() => qk.itemVerifications(itemKey.value)),
  queryFn: () => listVerifications(itemKey.value, { page: 1, size: 50 }),
  enabled: computed(() => Boolean(itemKey.value) && item.value?.type === 'BUG'),
})

const verificationRecords = computed(() => verificationQuery.data.value?.list ?? [])
const verificationPending = computed(() => verificationQuery.isPending.value)

const selfVerificationBlocked = computed(() => {
  const current = item.value
  return Boolean(
    current &&
      current.type === 'BUG' &&
      current.stateVerification &&
      project.value?.bugVerificationFourEyes !== false &&
      current.assigneeId &&
      current.assigneeId === (auth.user?.id ?? null),
  )
})

const canVerify = computed(
  () =>
    Boolean(item.value?.type === 'BUG' && item.value?.stateVerification) &&
    !isReadOnly.value &&
    roleAllows(role.value, 'VERIFY_ITEM') &&
    !selfVerificationBlocked.value,
)

const verificationVisible = ref(false)
const verificationError = ref('')
const verificationForm = reactive<{
  conclusion: VerificationConclusion
  environment: string
  version: string
  note: string
  evidenceUrl: string
}>({
  conclusion: 'PASS',
  environment: '',
  version: '',
  note: '',
  evidenceUrl: '',
})

function openVerification(): void {
  if (!canVerify.value) {
    return
  }
  verificationError.value = ''
  verificationForm.conclusion = 'PASS'
  verificationForm.environment = ''
  verificationForm.version = item.value?.fixVersion ?? ''
  verificationForm.note = ''
  verificationForm.evidenceUrl = ''
  verificationVisible.value = true
}

const verificationMutation = useMutation({
  mutationFn: (variables: {
    version: string
    payload: {
      conclusion: VerificationConclusion
      environment: string | null
      version: string | null
      note: string | null
      evidenceUrl: string | null
    }
  }) => submitVerification(itemKey.value, variables.payload, variables.version),
  onSuccess: (data) => {
    queryClient.setQueryData(qk.item(itemKey.value), data.item)
    invalidateItemSurfaces()
    void queryClient.invalidateQueries({ queryKey: qk.itemVerifications(itemKey.value) })
    void queryClient.invalidateQueries({ queryKey: ['stats', 'verification'] })
    verificationVisible.value = false
    ElMessage.success(
      data.verification.conclusion === 'PASS'
        ? '验收通过，工作项已完成'
        : '验收不通过，已打回进行中',
    )
  },
  onError: (error) => {
    if (error instanceof ApiError && error.code === 4003) {
      ElMessage.warning('该工作项已被他人修改，已刷新最新版本')
      void queryClient.invalidateQueries({ queryKey: qk.item(itemKey.value) })
      refreshEvents()
      return
    }
    verificationError.value =
      error instanceof ApiError ? error.message : '提交验收失败，请稍后重试'
  },
})

function submitVerificationForm(): void {
  const current = item.value
  if (!current || !canVerify.value || verificationMutation.isPending.value) {
    return
  }
  const evidenceUrl = verificationForm.evidenceUrl.trim()
  if (evidenceUrl && !/^https?:\/\//i.test(evidenceUrl)) {
    verificationError.value = '证据链接只允许 http/https'
    return
  }
  verificationError.value = ''
  verificationMutation.mutate({
    version: current.version,
    payload: {
      conclusion: verificationForm.conclusion,
      environment: verificationForm.environment.trim() || null,
      version: verificationForm.version.trim() || null,
      note: verificationForm.note.trim() || null,
      evidenceUrl: evidenceUrl || null,
    },
  })
}

function verificationResultLabel(conclusion: VerificationConclusion): string {
  return conclusion === 'PASS' ? '通过' : '不通过'
}

function formatVerificationDuration(seconds: number): string {
  if (!Number.isFinite(seconds) || seconds <= 0) {
    return '不足 1 分钟'
  }
  const minutes = Math.floor(seconds / 60)
  if (minutes < 60) {
    return `${minutes} 分钟`
  }
  return `${(seconds / 3600).toFixed(1)} 小时`
}

const overdue = computed(() => isItemOverdue(item.value))
const lateDays = computed(() => overdueDays(item.value))
const descriptionHtml = computed(() => renderMarkdown(item.value?.description))
const typeLabel = computed(() => (item.value ? workItemTypeLabel(item.value.type) : '工作项'))

const itemKeyLookups = computed<Record<string, string>>(() => {
  const current = item.value
  if (current?.parentId && current.parentKey) {
    return { [current.parentId]: current.parentKey }
  }
  return {}
})

const eventLookups = computed(() => ({
  stateNames: stateNameById.value,
  memberNames: memberNameById.value,
  itemKeys: itemKeyLookups.value,
  iterationNames: iterationNameById.value,
  milestoneNames: milestoneNameById.value,
}))

function eventValue(event: WorkItemEventResponse, side: 'old' | 'new'): string {
  return formatEventValue(
    event.field,
    side === 'old' ? event.oldValue : event.newValue,
    eventLookups.value,
  )
}

function eventToneClass(event: WorkItemEventResponse): string {
  return `tl-item--${eventTone(event.field, event.newValue, stateCategoryById.value)}`
}

function loadMoreEvents(): void {
  if (hasMoreEvents.value) {
    void eventsQuery.fetchNextPage()
  }
}

function refreshEvents(): void {
  void queryClient.invalidateQueries({ queryKey: ['work-items', itemKey.value, 'events'] })
}

function invalidateItemSurfaces(): void {
  const key = projectKey.value
  invalidateItemLists(queryClient, key)
  invalidateBoard(queryClient, key)
  void queryClient.invalidateQueries({ queryKey: qk.project(key), exact: true })
  refreshEvents()
}

// ---------------------------------------------------------------------------
// 就地修改（PATCH + If-Match）
// ---------------------------------------------------------------------------
/**
 * 内联控件失败回滚：变更 key 使控件重新挂载，强制从 item 读取服务端原值。
 * （控件均为受控 `:model-value`，但日期 / 数字输入可能保留用户输入态。）
 */
const inlineResetKey = ref(0)

const patchMutation = useMutation({
  mutationFn: (variables: { payload: WorkItemPatchPayload; version: string }) =>
    patchWorkItem(itemKey.value, variables.payload, variables.version),
  onSuccess: (updated, variables) => {
    queryClient.setQueryData(qk.item(itemKey.value), updated)
    // 父项变更后，本项与父项的子项列表 / 进度都需要重取。
    void queryClient.invalidateQueries({ queryKey: qk.children(itemKey.value) })
    if (updated.parentKey) {
      void queryClient.invalidateQueries({ queryKey: qk.children(updated.parentKey) })
    }
    invalidateItemSurfaces()
    if (variables.payload.description !== undefined) {
      invalidateExternalLinks(queryClient, itemKey.value)
    }
    ElMessage.success('已保存')
  },
  onError: (error) => {
    // 失败一律丢弃控件上的临时输入态，恢复为 item 中的原值。
    inlineResetKey.value += 1
    if (error instanceof ApiError && error.code === 4003) {
      ElMessage.warning('该工作项已被他人修改，已刷新最新版本')
      void queryClient.invalidateQueries({ queryKey: qk.item(itemKey.value) })
      refreshEvents()
    }
  },
})

const patchPending = computed(() => patchMutation.isPending.value)

function patchField(payload: WorkItemPatchPayload): void {
  const current = item.value
  if (!current || !canEdit.value || patchPending.value) {
    return
  }
  patchMutation.mutate({ payload, version: current.version })
}

function onStateChange(value: unknown): void {
  if (typeof value !== 'string' || !item.value || value === item.value.stateId) {
    return
  }
  patchField({ stateId: value })
}

function onPriorityChange(value: unknown): void {
  if (typeof value !== 'string' || !item.value || value === item.value.priority) {
    return
  }
  patchField({ priority: value as WorkItemPriority })
}

function onAssigneeChange(value: unknown): void {
  if (!item.value) {
    return
  }
  const next = typeof value === 'string' && value ? value : null
  if (next === item.value.assigneeId) {
    return
  }
  patchField({ assigneeId: next })
}

function onIterationChange(value: unknown): void {
  const current = item.value
  if (!current) {
    return
  }
  const next = typeof value === 'string' && value ? value : null
  if (next === (current.iterationId ?? null)) {
    return
  }
  patchField({ iterationId: next })
}

function onMilestoneChange(value: unknown): void {
  const current = item.value
  if (!current) {
    return
  }
  const next = typeof value === 'string' && value ? value : null
  if (next === (current.milestoneId ?? null)) {
    return
  }
  patchField({ milestoneId: next })
}

function onModuleChange(value: unknown): void {
  const current = item.value
  if (!current) {
    return
  }
  const next = typeof value === 'string' && value.trim() ? value.trim() : null
  if (next === (current.module ?? null)) {
    return
  }
  patchField({ module: next })
}

function hasSameLabels(left: readonly string[], right: readonly string[]): boolean {
  if (left.length !== right.length) {
    return false
  }
  const rightSet = new Set(right)
  return left.every((label) => rightSet.has(label))
}

function onLabelsChange(value: unknown): void {
  const current = item.value
  if (!current) {
    return
  }
  const next = normalizeLabels(Array.isArray(value) ? value.map((entry) => String(entry)) : [])
  const message = validateLabels(next)
  if (message) {
    ElMessage.warning(message)
    inlineResetKey.value += 1
    return
  }
  if (hasSameLabels(next, current.labels)) {
    return
  }
  // 契约：清空标签发送 null。
  patchField({ labels: next.length > 0 ? next : null })
}

function onStartDateChange(value: unknown): void {
  const current = item.value
  if (!current) {
    return
  }
  const next = typeof value === 'string' && value ? value : null
  if (next === (current.startDate ?? null)) {
    return
  }
  const message = validateItemDates(next, current.dueDate)
  if (message) {
    ElMessage.warning(message)
    inlineResetKey.value += 1
    return
  }
  patchField({ startDate: next })
}

function onDueDateChange(value: unknown): void {
  const current = item.value
  if (!current) {
    return
  }
  const next = typeof value === 'string' && value ? value : null
  if (next === (current.dueDate ?? null)) {
    return
  }
  const message = validateItemDates(current.startDate, next)
  if (message) {
    ElMessage.warning(message)
    inlineResetKey.value += 1
    return
  }
  patchField({ dueDate: next })
}

function onEstimateChange(value: unknown): void {
  const current = item.value
  if (!current) {
    return
  }
  // STEADTRACK-32：REQUIREMENT 预估工时由阶段工时自动汇总，直达 PATCH 会被 8009 拒绝。
  if (current.type === 'REQUIREMENT') {
    ElMessage.warning('需求的预估工时由阶段工时自动汇总，请编辑阶段工时。')
    inlineResetKey.value += 1
    return
  }
  const next = typeof value === 'number' && Number.isFinite(value) ? value : null
  if (next === (current.estimateHours ?? null)) {
    return
  }
  const message = validateEstimateHours(next)
  if (message) {
    ElMessage.warning(message)
    inlineResetKey.value += 1
    return
  }
  patchField({ estimateHours: next })
}

// ---------------------------------------------------------------------------
// 父项（P4 / FR-ITEM-05）
// ---------------------------------------------------------------------------
interface ParentOption {
  id: string
  itemKey: string
  title: string
}

const parentSearch = ref('')
const parentSearchQuery = useQuery({
  queryKey: computed(() => [
    'projects',
    projectKey.value,
    'items',
    'parent-search',
    parentSearch.value.trim(),
  ]),
  queryFn: () =>
    listWorkItems(projectKey.value, {
      q: parentSearch.value.trim() || undefined,
      type: ['REQUIREMENT'] as WorkItemType[],
      size: 20,
    }),
  enabled: computed(() => Boolean(projectKey.value)),
})

const parentOptions = computed<ParentOption[]>(() => {
  const current = item.value
  const options = (parentSearchQuery.data.value?.list ?? [])
    .filter((entry) => entry.type === 'REQUIREMENT' && entry.itemKey !== current?.itemKey)
    .map((entry) => ({ id: entry.id, itemKey: entry.itemKey, title: entry.title }))
  if (
    current?.parentId &&
    current.parentKey &&
    !options.some((option) => option.id === current.parentId)
  ) {
    options.unshift({
      id: current.parentId,
      itemKey: current.parentKey,
      title: current.parentTitle ?? current.parentKey,
    })
  }
  return options
})

function onParentSearch(queryText: string): void {
  parentSearch.value = queryText
}

function onParentChange(value: unknown): void {
  const current = item.value
  if (!current) {
    return
  }
  const next = typeof value === 'string' && value ? value : null
  if (next === (current.parentId ?? null)) {
    return
  }
  patchField({ parentId: next })
}

// ---------------------------------------------------------------------------
// 编辑弹窗
// ---------------------------------------------------------------------------
const editVisible = ref(false)

function openEdit(): void {
  if (!canEdit.value) {
    return
  }
  editVisible.value = true
}

function onSaved(saved: WorkItemResponse): void {
  const previousDescription = item.value?.description ?? ''
  queryClient.setQueryData(qk.item(itemKey.value), saved)
  invalidateItemSurfaces()
  // STEADTRACK-33：描述变化会同步自动外链，需重新拉取外部链接。
  if (previousDescription !== (saved.description ?? '')) {
    invalidateExternalLinks(queryClient, itemKey.value)
  }
}

function onEditConflict(): void {
  void queryClient.invalidateQueries({ queryKey: qk.item(itemKey.value) })
  refreshEvents()
}

// ---------------------------------------------------------------------------
// 删除 / 恢复
// ---------------------------------------------------------------------------
const deleteMutation = useMutation({
  mutationFn: () => deleteWorkItem(itemKey.value),
  onSuccess: () => {
    // DELETE 返回 204 无响应体：就地标记已删除，避免详情接口对已删除项返回 4002 时丢失恢复入口。
    const current = item.value
    if (current) {
      queryClient.setQueryData(qk.item(itemKey.value), {
        ...current,
        deletedAt: current.deletedAt ?? new Date().toISOString(),
        updatedAt: new Date().toISOString(),
      })
    }
    invalidateItemSurfaces()
    ElMessage.success('已删除（软删），管理员 / 负责人可恢复')
  },
})

const restoreMutation = useMutation({
  mutationFn: () => restoreWorkItem(itemKey.value),
  onSuccess: (restored) => {
    queryClient.setQueryData(qk.item(itemKey.value), restored)
    invalidateItemSurfaces()
    // 恢复会按描述重新同步自动外链（STEADTRACK-33）。
    invalidateExternalLinks(queryClient, itemKey.value)
    ElMessage.success('工作项已恢复')
  },
})

const deletePending = computed(() => deleteMutation.isPending.value)
const restorePending = computed(() => restoreMutation.isPending.value)

async function confirmDelete(): Promise<void> {
  const current = item.value
  if (!current || !canDelete.value) {
    return
  }
  try {
    await ElMessageBox.confirm(
      `删除后「${current.itemKey}」将从列表与统计中消失，历史与事件仍保留，管理员 / 负责人可恢复。`,
      `删除 ${current.itemKey}？`,
      {
        type: 'warning',
        confirmButtonText: '删除',
        cancelButtonText: '取消',
      },
    )
  } catch {
    return
  }
  deleteMutation.mutate()
}

function restore(): void {
  if (!canRestore.value) {
    return
  }
  restoreMutation.mutate()
}

/**
 * 「返回列表」与面包屑的目标：优先还原进入详情时列表页写入的 `back`
 * （含筛选 / 排序 / 分页）；没有记录或目标非法时回退到当前项目列表。
 */
const listBackTarget = computed<RouteLocationRaw>(() => {
  const restored = resolveItemListBackTarget(
    route.query[ITEM_LIST_BACK_KEY],
    projectKey.value,
  )
  return restored ?? { name: 'project-items', params: { projectKey: projectKey.value } }
})

function backToList(): void {
  void router.push(listBackTarget.value)
}
</script>

<template>
  <section class="item-detail-page">
    <div v-if="isItemLoading" class="detail-loading">
      <el-skeleton :rows="8" animated />
    </div>

    <div v-else-if="itemLoadError && !item" class="detail-error">
      <el-alert
        type="error"
        show-icon
        :closable="false"
        title="工作项加载失败"
        description="工作项可能已被删除或你没有访问权限。"
      />
      <el-button class="mt-3" @click="backToList">返回工作项列表</el-button>
    </div>

    <template v-else-if="item">
      <div v-if="deleted" class="deleted-banner" role="alert">
        <span class="i-carbon-trash-can deleted-banner__icon" />
        <div class="deleted-banner__main">
          <div class="deleted-banner__title">该工作项已被删除（软删）</div>
          <div class="deleted-banner__desc">
            删除于 {{ formatDateTime(item.deletedAt) }} · 历史与事件仍保留{{
              canRestore
                ? '，可恢复'
                : isReadOnly
                  ? '；项目已归档，恢复不可用'
                  : '；仅管理员 / 负责人可恢复'
            }}
          </div>
        </div>
        <el-button v-if="canRestore" type="primary" :loading="restorePending" @click="restore">
          恢复工作项
        </el-button>
        <el-button v-else @click="backToList">返回列表</el-button>
      </div>

      <div class="detail">
        <div class="detail__main">
          <div class="detail-head">
            <div class="detail-head__crumbs">
              <RouterLink :to="listBackTarget">
                工作项
              </RouterLink>
              <span class="crumbs__sep">/</span>
              <span>{{ typeLabel }}</span>
              <span class="crumbs__sep">/</span>
              <span class="detail-head__key">{{ item.itemKey }}</span>
              <span class="detail-head__version">· 版本 v{{ item.version }}</span>
            </div>

            <h1 class="detail-title">{{ item.title }}</h1>

            <div class="detail-head__meta">
              <ItemTypeTag :type="item.type" />
              <ItemStateTag :name="item.stateName" :category="item.stateCategory" />
              <ItemPriorityTag :value="item.priority" />
              <ItemSeverityTag v-if="item.type === 'BUG'" :value="item.severity" />
              <span v-if="item.stateVerification" class="verification-pill">
                <span class="i-carbon-rule text-[11px]" />
                待验证
              </span>
              <span v-if="overdue" class="overdue-pill">
                <span class="i-carbon-warning-filled text-[11px]" />
                逾期 {{ lateDays }} 天
              </span>
              <div class="detail-head__actions">
                <el-button v-if="canEdit" type="primary" @click="openEdit">
                  <span class="i-carbon-edit mr-1" />编辑
                </el-button>
                <el-button
                  v-if="canDelete"
                  type="danger"
                  plain
                  :loading="deletePending"
                  @click="confirmDelete"
                >
                  删除
                </el-button>
              </div>
            </div>
          </div>

          <section v-if="item.type === 'BUG'" class="detail-section">
            <div class="detail-section__title">
              BUG 专属字段
              <span class="section-hint">仅 Bug 类型显示</span>
            </div>
            <div class="bug-fields">
              <div class="bug-field">
                <div class="bug-field__k">严重程度</div>
                <div class="bug-field__v">
                  <ItemSeverityTag :value="item.severity" />
                </div>
              </div>
              <div class="bug-field">
                <div class="bug-field__k">影响范围</div>
                <div class="bug-field__v">{{ item.affectedScope || '—' }}</div>
              </div>
              <div class="bug-field">
                <div class="bug-field__k">修复版本</div>
                <div class="bug-field__v">{{ item.fixVersion || '—' }}</div>
              </div>
            </div>
          </section>

          <section
            v-if="item.type === 'BUG'"
            id="verification"
            class="detail-section verification-section"
          >
            <div class="detail-section__title">
              验收
              <span class="section-hint">通过关闭 / 不通过打回</span>
              <el-button
                v-if="canVerify"
                text
                size="small"
                type="primary"
                class="section-action"
                @click="openVerification"
              >
                提交验收
              </el-button>
            </div>

            <div v-if="selfVerificationBlocked" class="verification-note">
              四眼原则：你是当前修复人，不能自验。请由项目其他成员验证，或由项目负责人在项目设置中关闭该策略。
            </div>
            <div
              v-else-if="item.stateVerification && !canVerify"
              class="verification-note"
            >
              待验证：具有成员及以上权限的项目成员可提交验收结论。
            </div>

            <el-skeleton v-if="verificationPending" :rows="2" animated />
            <div v-else-if="verificationRecords.length === 0" class="detail-empty">
              暂无验收记录
            </div>
            <div v-else class="verification-list">
              <article
                v-for="record in verificationRecords"
                :key="record.id"
                class="verification-item"
                :class="record.conclusion === 'PASS' ? 'is-pass' : 'is-fail'"
              >
                <div class="verification-item__head">
                  <span
                    class="verification-result"
                    :class="record.conclusion === 'PASS' ? 'is-pass' : 'is-fail'"
                  >
                    {{ verificationResultLabel(record.conclusion) }}
                  </span>
                  <ItemPerson
                    :name="record.verifierName"
                    :avatar-url="record.verifierAvatarUrl"
                  />
                  <span class="verification-item__time">
                    {{ formatDateTime(record.createdAt) }}
                  </span>
                </div>
                <div class="verification-item__meta">
                  <span v-if="record.environment">环境：{{ record.environment }}</span>
                  <span v-if="record.version">版本：{{ record.version }}</span>
                  <span>耗时：{{ formatVerificationDuration(record.durationSeconds) }}</span>
                </div>
                <div v-if="record.note" class="verification-item__note">
                  {{ record.note }}
                </div>
                <a
                  v-if="record.evidenceUrl"
                  class="verification-item__evidence"
                  :href="record.evidenceUrl"
                  target="_blank"
                  rel="noopener noreferrer"
                >
                  <span class="i-carbon-link text-[11px]" />查看证据
                </a>
              </article>
            </div>
          </section>

          <section class="detail-section">
            <div class="detail-section__title">
              描述
              <span class="section-hint">Markdown</span>
              <el-button v-if="canEdit" text size="small" class="section-action" @click="openEdit">
                编辑
              </el-button>
            </div>
            <!-- eslint-disable-next-line vue/no-v-html -- descriptionHtml 已经过 markdown-it + DOMPurify 清洗 -->
            <div v-if="item.description" class="md" v-html="descriptionHtml" />
            <div v-else class="detail-empty">暂无描述</div>
          </section>

          <section class="detail-section" data-test="workitem-linked-iterations-section">
            <ItemLinkedIterations
              :item-key="item.itemKey"
              :project-key="projectKey"
              :show-empty="item.type === 'REQUIREMENT'"
            />
          </section>

          <ExternalLinksSection :item-key="item.itemKey" />

          <ItemChildrenSection
            :item="item"
            :project-key="projectKey"
            :can-edit="canEdit"
            :project-archived="isReadOnly"
            @changed="invalidateItemSurfaces"
          />

          <CommentThread
            :item-key="item.itemKey"
            :role="role"
            :user-id="auth.user?.id ?? null"
            :project-archived="isReadOnly"
            :project-key="projectKey"
          />

          <WorklogSection
            :item-key="item.itemKey"
            :estimate-hours="item.estimateHours"
            :role="role"
            :project-key="projectKey"
            :project-archived="isReadOnly"
          />

          <section
            class="detail-section release-summary-section"
            data-test="workitem-release-section"
          >
            <div class="detail-section__title">
              交付与发布
              <span class="section-hint">联合迭代发布关联</span>
              <RouterLink
                class="section-action release-summary__all-link"
                :to="{ name: 'project-releases', params: { projectKey } }"
                data-test="workitem-release-console-link"
              >
                前往项目发布台 →
              </RouterLink>
            </div>

            <el-skeleton v-if="releaseSummaryQuery.isPending.value" :rows="2" animated />

            <div
              v-else-if="
                !releaseSummary ||
                  (!releaseSummary.candidate &&
                    !releaseSummary.activeJointIterationId &&
                    !releaseSummary.latestReleaseTag &&
                    !releaseSummary.latestReleaseCommitSha)
              "
              class="detail-empty release-summary-empty"
              data-test="workitem-release-empty"
            >
              <span>暂无交付分支或联合迭代发布记录；验收通过后将进入项目发布候选池，也可直接登记人工分支。</span>
              <el-button
                v-if="!isReadOnly && !deleted"
                size="small"
                plain
                data-test="workitem-release-manual-register-btn"
                @click="manualCandidateDialogVisible = true"
              >
                登记人工分支
              </el-button>
            </div>

            <div v-else class="release-summary-card" data-test="workitem-release-card">
              <div v-if="releaseSummary.candidate" class="release-summary-grid">
                <div class="release-summary-item">
                  <span class="release-summary-item__k">交付方式</span>
                  <span class="release-summary-item__v" data-test="workitem-release-producer">
                    {{ producerTypeText(releaseSummary.candidate.producerType) }}
                  </span>
                </div>
                <div class="release-summary-item">
                  <span class="release-summary-item__k">源分支</span>
                  <code
                    class="release-summary-code"
                    :title="releaseSummary.candidate.sourceBranch"
                    data-test="workitem-release-source-branch"
                  >
                    {{ formatBranchShortName(releaseSummary.candidate.sourceBranch) }}
                  </code>
                </div>
                <div class="release-summary-item">
                  <span class="release-summary-item__k">sourceSha</span>
                  <code
                    class="release-summary-code"
                    :title="releaseSummary.candidate.sourceSha"
                    data-test="workitem-release-source-sha"
                  >
                    {{ shortSha(releaseSummary.candidate.sourceSha, 12) }}
                  </code>
                </div>
              </div>

              <div
                v-if="releaseSummary.activeJointIterationId"
                class="release-summary-active"
                data-test="workitem-release-active"
              >
                <span class="release-summary-item__k">所属联合迭代集</span>
                <RouterLink
                  class="release-summary-badge"
                  :to="{
                    name: 'project-release-detail',
                    params: {
                      projectKey,
                      releaseId: releaseSummary.activeJointIterationId,
                    },
                  }"
                  data-test="workitem-release-active-link"
                >
                  <code>{{ releaseSummary.activeJointIterationKey }}</code>
                  <span v-if="releaseSummary.currentRevision !== null">
                    · r{{ releaseSummary.currentRevision }}
                  </span>
                  <span v-if="releaseSummary.currentRevisionStatus">
                    · {{ manifestRevisionStatusText(releaseSummary.currentRevisionStatus) }}
                  </span>
                </RouterLink>
                <el-tag
                  v-if="releaseSummary.activeStatus"
                  size="small"
                  :type="jointIterationStatusTone(releaseSummary.activeStatus)"
                >
                  {{ jointIterationStatusText(releaseSummary.activeStatus) }}
                </el-tag>
                <span v-if="releaseSummary.memberStatus" class="release-summary-member-status">
                  成员状态：{{ memberStatusText(releaseSummary.memberStatus) }}
                </span>
                <span v-if="releaseSummary.activeJointIterationTitle" class="release-summary-title">
                  {{ releaseSummary.activeJointIterationTitle }}
                </span>
              </div>

              <div
                v-if="releaseSummary.latestReleaseTag || releaseSummary.latestReleaseCommitSha"
                class="release-summary-history"
                data-test="workitem-release-latest"
              >
                <span class="release-summary-item__k">最近发布快照</span>
                <code v-if="releaseSummary.latestReleaseTag" class="release-summary-code">
                  {{ releaseSummary.latestReleaseTag }}
                </code>
                <code v-if="releaseSummary.latestReleaseCommitSha" class="release-summary-code">
                  {{ shortSha(releaseSummary.latestReleaseCommitSha) }}
                </code>
                <span v-if="releaseSummary.latestPublishedAt" class="release-summary-time">
                  {{ formatReleaseDateTime(releaseSummary.latestPublishedAt) }}
                </span>
              </div>

              <div
                v-if="hasPendingCandidateForRelease && !isReadOnly && !deleted"
                class="release-summary-actions"
                data-test="workitem-release-pending-actions"
              >
                <el-button
                  v-if="canManageRelease"
                  size="small"
                  type="primary"
                  data-test="workitem-release-create-btn"
                  @click="openCreateReleaseDialog('create')"
                >
                  创建联合迭代集
                </el-button>
                <el-button
                  v-if="canManageRelease && joinableReleases.length > 0"
                  size="small"
                  type="primary"
                  plain
                  data-test="workitem-release-join-btn"
                  @click="openCreateReleaseDialog('join')"
                >
                  加入已有联合迭代集
                </el-button>
                <el-button
                  v-if="!canManageRelease"
                  size="small"
                  plain
                  data-test="workitem-release-go-candidates-btn"
                  @click="goToProjectReleases('candidates')"
                >
                  去发布台查看
                </el-button>
              </div>
            </div>
          </section>

          <AiAutomationSection
            :item-key="item.itemKey"
            :item-type="item.type"
            :item-state-category="item.stateCategory"
            :item-deleted="Boolean(item.deletedAt)"
            :project-archived="isReadOnly"
            @changed="invalidateItemSurfaces"
          />

          <BugLinkedAiJobsSection
            v-if="item.type === 'BUG'"
            :item-key="item.itemKey"
            :item-state-category="item.stateCategory"
            :project-archived="isReadOnly"
          />

          <StageEffortSection
            v-if="item.type === 'REQUIREMENT'"
            :item-key="item.itemKey"
            :project-key="projectKey"
            :role="role"
            :user-id="auth.user?.id ?? null"
            :system-admin="auth.isSystemAdmin"
            :item-assignee-id="item.assigneeId"
            :members="members"
            :project-archived="isReadOnly"
            :deleted="deleted"
          />

          <section class="detail-section">
            <div class="detail-section__title">
              变更历史
              <span class="count-badge">{{ eventsTotal }}</span>
              <span class="section-hint">只追加，不可修改</span>
            </div>

            <el-skeleton v-if="eventsPending" :rows="4" animated />
            <div v-else-if="events.length === 0" class="detail-empty">暂无变更记录</div>
            <div v-else class="timeline">
              <div
                v-for="event in events"
                :key="event.id"
                class="tl-item"
                :class="eventToneClass(event)"
              >
                <span class="tl-item__dot" />
                <div class="tl-item__head">
                  <span class="tl-item__actor">{{ event.actorName }}</span>
                  <span class="tl-item__action">{{ eventActionLabel(event.field) }}</span>
                  <span class="tl-item__time">{{ formatDateTime(event.at) }}</span>
                </div>
                <div v-if="eventHasDiff(event.field)" class="tl-item__body">
                  <span class="diff">
                    <span class="diff__old">{{ eventValue(event, 'old') }}</span>
                    <span class="diff__arrow">→</span>
                    <span class="diff__new">{{ eventValue(event, 'new') }}</span>
                  </span>
                  <span class="diff__field">{{ eventFieldLabel(event.field) }}</span>
                </div>
              </div>
            </div>

            <div v-if="hasMoreEvents" class="load-more">
              <el-button size="small" :loading="eventsFetchingNext" @click="loadMoreEvents">
                加载更多
              </el-button>
              <span class="load-more__hint">已显示 {{ events.length }} / {{ eventsTotal }} 条</span>
            </div>
          </section>
        </div>

        <div class="detail__aside">
          <aside class="detail__aside-inner">
            <div class="aside-block">
              <div class="aside-title">
                属性
                <span class="aside-title__hint">修改即保存</span>
              </div>

              <div class="prop">
                <span class="prop__k">状态</span>
                <span class="prop__v">
                  <el-select
                    :model-value="item.stateId"
                    size="small"
                    filterable
                    no-match-text="无匹配项"
                    :disabled="!canEdit || patchPending"
                    @change="onStateChange"
                  >
                    <el-option
                      v-for="state in selectableStates"
                      :key="state.id"
                      :label="state.name"
                      :value="state.id"
                    >
                      <span class="state-option">
                        <span class="state-option__dot" :class="`is-${state.category}`" />
                        {{ state.name }}
                        <span class="state-option__cat">
                          {{ STATE_CATEGORY_META[state.category].label }}
                        </span>
                      </span>
                    </el-option>
                  </el-select>
                </span>
              </div>

              <div class="prop">
                <span class="prop__k">优先级</span>
                <span class="prop__v">
                  <el-select
                    :model-value="item.priority"
                    size="small"
                    :disabled="!canEdit || patchPending"
                    @change="onPriorityChange"
                  >
                    <el-option
                      v-for="option in WORK_ITEM_PRIORITY_OPTIONS"
                      :key="option.value"
                      :label="option.label"
                      :value="option.value"
                    />
                  </el-select>
                </span>
              </div>

              <div class="prop">
                <span class="prop__k">负责人</span>
                <span class="prop__v">
                  <el-select
                    :model-value="item.assigneeId ?? ''"
                    size="small"
                    clearable
                    filterable
                    placeholder="未分配"
                    no-match-text="无匹配项"
                    :disabled="!canEdit || patchPending"
                    @change="onAssigneeChange"
                  >
                    <el-option
                      v-for="option in assigneeOptions"
                      :key="option.id"
                      :label="option.name"
                      :value="option.id"
                      :disabled="!option.selectable"
                    >
                      <ItemPerson :name="option.name" :avatar-url="option.avatarUrl" />
                    </el-option>
                  </el-select>
                </span>
              </div>

              <div class="prop">
                <span class="prop__k">父项</span>
                <span class="prop__v">
                  <el-select
                    :model-value="item.parentId ?? ''"
                    size="small"
                    clearable
                    filterable
                    remote
                    :remote-method="onParentSearch"
                    :loading="parentSearchQuery.isFetching.value"
                    placeholder="无父项"
                    no-match-text="无匹配项"
                    :disabled="!canEdit || patchPending"
                    @change="onParentChange"
                  >
                    <el-option
                      v-for="option in parentOptions"
                      :key="option.id"
                      :label="`${option.itemKey} ${option.title}`"
                      :value="option.id"
                    />
                  </el-select>
                </span>
              </div>

              <div class="prop">
                <span class="prop__k">报告人</span>
                <span class="prop__v">
                  <ItemPerson :name="item.reporterName" />
                </span>
              </div>

              <div class="prop">
                <span class="prop__k">迭代</span>
                <span class="prop__v" data-test="prop-iteration">
                  <el-select
                    v-if="canEdit"
                    :key="`iteration-${inlineResetKey}`"
                    :model-value="item.iterationId ?? ''"
                    size="small"
                    clearable
                    filterable
                    placeholder="未归属迭代"
                    no-match-text="无匹配项"
                    :disabled="patchPending"
                    @change="onIterationChange"
                  >
                    <el-option
                      v-for="option in iterationOptions"
                      :key="option.id"
                      :label="option.name"
                      :value="option.id"
                    />
                  </el-select>
                  <template v-else-if="item.iterationId">
                    <span class="tag-chip tag-chip--plain">
                      {{ item.iterationName ?? iterationNameById[item.iterationId] ?? item.iterationId }}
                    </span>
                  </template>
                  <span v-else class="muted">—</span>
                </span>
              </div>

              <div class="prop">
                <span class="prop__k">里程碑</span>
                <span class="prop__v" data-test="prop-milestone">
                  <el-select
                    v-if="canEdit"
                    :key="`milestone-${inlineResetKey}`"
                    :model-value="item.milestoneId ?? ''"
                    size="small"
                    clearable
                    filterable
                    placeholder="未归属里程碑"
                    no-match-text="无匹配项"
                    :disabled="patchPending"
                    @change="onMilestoneChange"
                  >
                    <el-option
                      v-for="option in milestoneOptions"
                      :key="option.id"
                      :label="option.name"
                      :value="option.id"
                    />
                  </el-select>
                  <template v-else-if="item.milestoneId">
                    <span class="tag-chip tag-chip--plain">
                      {{ item.milestoneName ?? milestoneNameById[item.milestoneId] ?? item.milestoneId }}
                    </span>
                  </template>
                  <span v-else class="muted">—</span>
                </span>
              </div>

              <div class="prop">
                <span class="prop__k">模块</span>
                <span class="prop__v">
                  <el-select
                    v-if="canEdit"
                    :key="`module-${inlineResetKey}`"
                    :model-value="item.module ?? ''"
                    size="small"
                    clearable
                    filterable
                    allow-create
                    default-first-option
                    placeholder="未设置模块"
                    no-match-text="无匹配项"
                    :disabled="patchPending"
                    @change="onModuleChange"
                  >
                    <el-option
                      v-for="option in moduleOptions"
                      :key="option"
                      :label="option"
                      :value="option"
                    />
                  </el-select>
                  <template v-else>{{ item.module || '—' }}</template>
                </span>
              </div>

              <div class="prop">
                <span class="prop__k">标签</span>
                <span class="prop__v">
                  <el-select
                    v-if="canEdit"
                    :key="`labels-${inlineResetKey}`"
                    :model-value="item.labels"
                    size="small"
                    multiple
                    filterable
                    allow-create
                    default-first-option
                    collapse-tags
                    collapse-tags-tooltip
                    placeholder="选择或输入标签"
                    no-match-text="无匹配项"
                    :disabled="patchPending"
                    @change="onLabelsChange"
                  >
                    <el-option
                      v-for="option in labelOptions"
                      :key="option"
                      :label="option"
                      :value="option"
                    />
                  </el-select>
                  <template v-else-if="item.labels.length > 0">
                    <span v-for="label in item.labels" :key="label" class="tag-chip">
                      {{ label }}
                    </span>
                  </template>
                  <span v-else class="muted">—</span>
                </span>
              </div>

              <div class="prop">
                <span class="prop__k">开始日期</span>
                <span class="prop__v tabular">
                  <el-date-picker
                    v-if="canEdit"
                    :key="`start-date-${inlineResetKey}`"
                    :model-value="item.startDate"
                    type="date"
                    value-format="YYYY-MM-DD"
                    size="small"
                    placeholder="选择开始日期"
                    :disabled="patchPending"
                    @change="onStartDateChange"
                  />
                  <template v-else>{{ formatDateOnly(item.startDate) }}</template>
                </span>
              </div>

              <div class="prop">
                <span class="prop__k">截止日期</span>
                <span class="prop__v tabular" :class="{ 'is-overdue': overdue }">
                  <el-date-picker
                    v-if="canEdit"
                    :key="`due-date-${inlineResetKey}`"
                    :model-value="item.dueDate"
                    type="date"
                    value-format="YYYY-MM-DD"
                    size="small"
                    placeholder="选择截止日期"
                    :disabled="patchPending"
                    @change="onDueDateChange"
                  />
                  <template v-else>{{ formatDateOnly(item.dueDate) }}</template>
                </span>
              </div>

              <div class="prop">
                <span class="prop__k">预估工时</span>
                <span class="prop__v tabular">
                  <RequirementEstimateSummary
                    v-if="item.type === 'REQUIREMENT'"
                    :estimate-hours="item.estimateHours"
                  />
                  <el-input-number
                    v-else-if="canEdit"
                    :key="`estimate-${inlineResetKey}`"
                    :model-value="item.estimateHours ?? undefined"
                    size="small"
                    :min="0"
                    :max="9999.99"
                    :step="0.5"
                    :precision="2"
                    controls-position="right"
                    placeholder="小时"
                    :disabled="patchPending"
                    @change="onEstimateChange"
                  />
                  <template v-else>{{ formatEstimateHours(item.estimateHours) }}</template>
                </span>
              </div>
            </div>

            <div class="aside-block">
              <div class="aside-title">时间与版本</div>
              <div class="prop">
                <span class="prop__k">创建</span>
                <span class="prop__v tabular is-time">{{ formatDateTime(item.createdAt) }}</span>
              </div>
              <div class="prop">
                <span class="prop__k">更新</span>
                <span class="prop__v tabular is-time">{{ formatDateTime(item.updatedAt) }}</span>
              </div>
              <div class="prop">
                <span class="prop__k">版本号</span>
                <span class="prop__v">
                  <el-popover
                    placement="top-end"
                    trigger="hover"
                    title="并发说明"
                    :width="300"
                  >
                    <p class="version-popover">
                      所有写操作携带 <code>If-Match: "{{ item.version }}"</code>；冲突返回 409 +
                      当前版本，不静默覆盖。
                    </p>
                    <template #reference>
                      <span class="version-ref">
                        <code class="version-code">v{{ item.version }}</code>
                        <span class="version-ref__hint">乐观锁</span>
                      </span>
                    </template>
                  </el-popover>
                </span>
              </div>
            </div>

            <div v-if="isReadOnly" class="aside-block">
              <el-alert type="info" show-icon :closable="false" title="项目已归档，工作项只读" />
            </div>
          </aside>
        </div>
      </div>

      <ItemFormDialog
        v-model="editVisible"
        mode="edit"
        :project-key="projectKey"
        :item="item"
        :members="members"
        :disabled="isReadOnly"
        @saved="onSaved"
        @conflict="onEditConflict"
      />

      <CreateReleaseDialog
        v-model="releaseDialogVisible"
        :mode="releaseDialogMode"
        :project-key="projectKey"
        :selected-candidates="releaseDialogCandidates"
        :joinable-releases="joinableReleases"
        @completed="onReleaseCompleted"
      />

      <ManualCandidateDialog
        v-model="manualCandidateDialogVisible"
        :project-key="projectKey"
        :default-item-key="itemKey"
        @registered="onManualCandidateRegistered"
      />

      <el-dialog
        v-model="verificationVisible"
        title="提交 BUG 验收结论"
        width="520px"
        destroy-on-close
        :close-on-click-modal="false"
      >
        <el-alert
          v-if="verificationError"
          class="mb-3"
          type="error"
          show-icon
          :closable="false"
          :title="verificationError"
        />
        <el-form label-position="top" @submit.prevent>
          <el-form-item label="结论">
            <el-radio-group v-model="verificationForm.conclusion">
              <el-radio value="PASS">通过（工作项变为已完成）</el-radio>
              <el-radio value="FAIL">不通过（打回进行中）</el-radio>
            </el-radio-group>
          </el-form-item>
          <div class="verification-form-grid">
            <el-form-item label="验证环境">
              <el-input
                v-model="verificationForm.environment"
                maxlength="128"
                placeholder="如 staging / 预发"
              />
            </el-form-item>
            <el-form-item label="验证版本">
              <el-input
                v-model="verificationForm.version"
                maxlength="64"
                placeholder="如 1.2.3 或构建号"
              />
            </el-form-item>
          </div>
          <el-form-item label="备注">
            <el-input
              v-model="verificationForm.note"
              type="textarea"
              :rows="3"
              maxlength="2000"
              show-word-limit
              :placeholder="
                verificationForm.conclusion === 'FAIL'
                  ? '请填写不通过原因，方便修复人定位'
                  : '可选：验证范围、回归结论'
              "
            />
          </el-form-item>
          <el-form-item label="证据链接">
            <el-input
              v-model="verificationForm.evidenceUrl"
              maxlength="1000"
              placeholder="https://…（可选）"
            />
          </el-form-item>
        </el-form>
        <template #footer>
          <el-button @click="verificationVisible = false">取消</el-button>
          <el-button
            type="primary"
            :loading="verificationMutation.isPending.value"
            @click="submitVerificationForm"
          >
            提交结论
          </el-button>
        </template>
      </el-dialog>
    </template>
  </section>
</template>

<style scoped>
.item-detail-page {
  max-width: var(--page-max);
  margin-inline: auto;
}

.detail-loading,
.detail-error {
  padding: 24px;
  background: var(--n-0);
  border: 1px solid var(--n-200);
  border-radius: var(--r-lg);
}

/* 已删除提示条 */
.deleted-banner {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 12px 16px;
  margin-bottom: 14px;
  color: var(--danger-text);
  background: var(--danger-bg);
  border: 1px solid var(--danger-bd);
  border-radius: var(--r-lg);
}

.deleted-banner__icon {
  flex: none;
  font-size: 20px;
  color: var(--danger);
}

.deleted-banner__main {
  flex: 1;
  min-width: 0;
}

.deleted-banner__title {
  font-size: 13.5px;
  font-weight: 600;
}

.deleted-banner__desc {
  margin-top: 2px;
  font-size: 11.5px;
  line-height: 18px;
  color: var(--warning-text);
}

/* 两栏：主内容 + 320px 属性栏（UI 说明 §4.3） */
.detail {
  display: grid;
  grid-template-columns: minmax(0, 1fr) 320px;
  background: var(--n-0);
  border: 1px solid var(--n-200);
  border-radius: var(--r-lg);
  box-shadow: var(--sh-xs);
}

.detail__main {
  min-width: 0;
  padding: 20px 24px 40px;
  border-radius: var(--r-lg) 0 0 var(--r-lg);
}

.detail__aside {
  background: var(--n-25);
  border-left: 1px solid var(--n-200);
  border-radius: 0 var(--r-lg) var(--r-lg) 0;
}

.detail__aside-inner {
  position: sticky;
  top: 0;
  max-height: calc(100vh - var(--header-h) - 40px);
  padding: 20px 18px 28px;
  overflow-y: auto;
}

/* 页头 */
.detail-head {
  margin-bottom: 20px;
}

.detail-head__crumbs {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 10px;
  font-size: 12px;
  color: var(--n-500);
}

.detail-head__crumbs a {
  color: var(--n-500);
}

.detail-head__crumbs a:hover {
  color: var(--brand-600);
  text-decoration: none;
}

.crumbs__sep {
  color: var(--n-300);
}

.detail-head__key {
  padding: 1px 6px;
  font-family: var(--font-mono);
  font-size: 12px;
  color: var(--n-500);
  background: var(--n-100);
  border: 1px solid var(--n-200);
  border-radius: 4px;
}

.detail-head__version {
  font-size: 11.5px;
  color: var(--n-400);
}

.detail-title {
  margin: 6px 0 10px;
  font-size: 24px;
  font-weight: 650;
  line-height: 1.25;
  letter-spacing: -0.015em;
  color: var(--n-900);
}

.detail-head__meta {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.detail-head__actions {
  display: flex;
  gap: 6px;
  margin-left: auto;
}

.overdue-pill {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  height: 20px;
  padding: 0 6px;
  font-size: 11px;
  font-weight: 500;
  color: var(--danger-text);
  background: var(--danger-bg);
  border: 1px solid var(--danger-bd);
  border-radius: var(--r-sm);
}

.verification-pill {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  height: 20px;
  padding: 0 6px;
  font-size: 11px;
  font-weight: 500;
  color: var(--warning-text);
  background: var(--warning-bg);
  border: 1px solid var(--warning-bd);
  border-radius: var(--r-sm);
}

.verification-note {
  padding: 8px 10px;
  margin-bottom: 10px;
  font-size: 12px;
  color: var(--warning-text);
  background: var(--warning-bg);
  border: 1px solid var(--warning-bd);
  border-radius: var(--r-sm);
}

.verification-list {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.verification-item {
  padding: 10px 12px;
  background: var(--n-50);
  border: 1px solid var(--n-200);
  border-left-width: 3px;
  border-radius: var(--r-sm);
}

.verification-item.is-pass {
  border-left-color: var(--success-text);
}

.verification-item.is-fail {
  border-left-color: var(--danger-text);
}

.verification-item__head {
  display: flex;
  align-items: center;
  gap: 8px;
}

.verification-item__time {
  margin-left: auto;
  font-size: 11.5px;
  color: var(--n-500);
}

.verification-item__meta {
  display: flex;
  flex-wrap: wrap;
  gap: 4px 14px;
  margin-top: 6px;
  font-size: 12px;
  color: var(--n-600);
}

.verification-item__note {
  margin-top: 6px;
  font-size: 12.5px;
  line-height: 1.6;
  color: var(--n-700);
  white-space: pre-wrap;
}

.verification-item__evidence {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  margin-top: 6px;
  font-size: 12px;
  color: var(--brand-600);
  text-decoration: none;
}

.verification-item__evidence:hover {
  text-decoration: underline;
}

.verification-result {
  padding: 0 6px;
  font-size: 11px;
  font-weight: 600;
  line-height: 18px;
  border-radius: var(--r-sm);
}

.verification-result.is-pass {
  color: var(--success-text);
  background: var(--success-bg);
  border: 1px solid var(--success-bd);
}

.verification-result.is-fail {
  color: var(--danger-text);
  background: var(--danger-bg);
  border: 1px solid var(--danger-bd);
}

.verification-form-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 12px;
}

/* 区块 */
.detail-section {
  margin-bottom: 24px;
}

.detail-section__title {
  display: flex;
  align-items: center;
  gap: 8px;
  padding-bottom: 8px;
  margin-bottom: 10px;
  font-size: 12px;
  font-weight: 600;
  letter-spacing: 0.03em;
  color: var(--n-500);
  border-bottom: 1px solid var(--n-200);
}

.section-hint {
  font-size: 11.5px;
  font-weight: 400;
  color: var(--n-400);
}

.section-action {
  margin-left: auto;
}

.detail-empty {
  padding: 14px 16px;
  font-size: 12px;
  color: var(--n-500);
  background: var(--n-25);
  border: 1px dashed var(--n-300);
  border-radius: var(--r-md);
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

/* Bug 专属字段 */
.bug-fields {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 1px;
  overflow: hidden;
  background: var(--n-200);
  border: 1px solid var(--n-200);
  border-radius: var(--r-md);
}

.bug-field {
  padding: 9px 12px;
  background: var(--n-0);
}

.bug-field__k {
  margin-bottom: 4px;
  font-size: 11px;
  color: var(--n-500);
}

.bug-field__v {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
  font-size: 12.5px;
  color: var(--n-800);
}

/* Markdown 正文（v-html 内容需要 :deep） */
.md {
  font-size: 13.5px;
  line-height: 23px;
  color: var(--n-700);
}

.md :deep(*:first-child) {
  margin-top: 0;
}

.md :deep(p) {
  margin: 0 0 10px;
}

.md :deep(h1),
.md :deep(h2) {
  margin: 18px 0 8px;
  font-size: 16px;
  font-weight: 600;
  line-height: 24px;
  color: var(--n-900);
}

.md :deep(h3) {
  margin: 18px 0 8px;
  font-size: 14px;
  font-weight: 600;
  line-height: 22px;
  color: var(--n-900);
}

.md :deep(h4) {
  margin: 14px 0 6px;
  font-size: 13px;
  font-weight: 600;
  color: var(--n-800);
}

.md :deep(ul),
.md :deep(ol) {
  margin: 0 0 10px;
  padding-left: 20px;
}

.md :deep(ul) {
  list-style: disc;
}

.md :deep(ol) {
  list-style: decimal;
}

.md :deep(li) {
  margin: 2px 0;
}

.md :deep(li::marker) {
  color: var(--n-400);
}

.md :deep(code) {
  padding: 0 4px;
  font-size: 12px;
  color: var(--danger-text);
  background: var(--n-100);
  border: 1px solid var(--n-200);
  border-radius: 4px;
}

.md :deep(pre) {
  padding: 12px 14px;
  margin: 0 0 12px;
  overflow-x: auto;
  font-size: 12px;
  line-height: 20px;
  color: #f3ecdd;
  background: #2b251d;
  border-radius: var(--r-md);
}

.md :deep(pre code) {
  padding: 0;
  color: inherit;
  background: none;
  border: 0;
}

.md :deep(blockquote) {
  padding: 6px 14px;
  margin: 0 0 12px;
  color: var(--n-600);
  background: var(--brand-50);
  border-left: 3px solid var(--brand-200);
  border-radius: 0 var(--r-sm) var(--r-sm) 0;
}

.md :deep(table) {
  width: 100%;
  margin: 0 0 12px;
  font-size: 12px;
  border-collapse: collapse;
}

.md :deep(th),
.md :deep(td) {
  padding: 5px 9px;
  text-align: left;
  border: 1px solid var(--n-200);
}

.md :deep(th) {
  font-weight: 500;
  color: var(--n-600);
  background: var(--n-50);
}

.md :deep(hr) {
  margin: 16px 0;
  border: 0;
  border-top: 1px solid var(--n-200);
}

.md :deep(a) {
  text-decoration: underline;
  text-underline-offset: 2px;
}

.md :deep(strong) {
  font-weight: 600;
  color: var(--n-800);
}

/* 时间线 */
.timeline {
  position: relative;
  padding-left: 22px;
}

.timeline::before {
  content: '';
  position: absolute;
  top: 6px;
  bottom: 6px;
  left: 6px;
  width: 1px;
  background: var(--n-200);
}

.tl-item {
  position: relative;
  padding-bottom: 18px;
}

.tl-item:last-child {
  padding-bottom: 0;
}

.tl-item__dot {
  position: absolute;
  top: 4px;
  left: -22px;
  display: grid;
  place-items: center;
  width: 13px;
  height: 13px;
  background: var(--n-0);
  border: 2px solid var(--n-300);
  border-radius: 50%;
}

.tl-item--create .tl-item__dot {
  border-color: var(--brand-500);
}

.tl-item--state .tl-item__dot {
  border-color: var(--cat-doing-dot);
}

.tl-item--done .tl-item__dot {
  background: var(--cat-done-bg);
  border-color: var(--cat-done-dot);
}

.tl-item--danger .tl-item__dot {
  border-color: var(--danger);
}

.tl-item--restored .tl-item__dot {
  background: var(--success-bg);
  border-color: var(--success);
}

.tl-item__head {
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  gap: 6px;
  font-size: 12.5px;
  color: var(--n-700);
}

.tl-item__actor {
  font-weight: 600;
  color: var(--n-800);
}

.tl-item__action {
  color: var(--n-600);
}

.tl-item__time {
  margin-left: auto;
  font-size: 11px;
  color: var(--n-400);
  white-space: nowrap;
  font-variant-numeric: tabular-nums;
}

.tl-item__body {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  margin-top: 5px;
  font-size: 12px;
}

.diff {
  display: inline-flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
  vertical-align: middle;
}

.diff__old {
  padding: 0 5px;
  font-size: 11.5px;
  line-height: 19px;
  color: var(--n-500);
  text-decoration: line-through;
  text-decoration-color: var(--n-300);
  background: var(--n-50);
  border: 1px solid var(--n-200);
  border-radius: 3px;
}

.diff__arrow {
  color: var(--n-400);
}

.diff__new {
  padding: 0 5px;
  font-size: 11.5px;
  font-weight: 500;
  line-height: 19px;
  color: var(--n-800);
  background: var(--n-0);
  border: 1px solid var(--n-300);
  border-radius: 3px;
}

.diff__field {
  font-size: 11px;
  color: var(--n-400);
}

.load-more {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-top: 14px;
}

.load-more__hint {
  font-size: 11.5px;
  color: var(--n-400);
}

/* 右侧属性栏 */
.aside-title {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 8px;
  font-size: 12px;
  font-weight: 600;
  letter-spacing: 0.03em;
  color: var(--n-500);
}

.aside-title__hint {
  margin-left: auto;
  font-size: 11.5px;
  font-weight: 400;
  color: var(--n-400);
}

.aside-block + .aside-block {
  padding-top: 18px;
  margin-top: 20px;
  border-top: 1px solid var(--n-200);
}

.prop {
  display: grid;
  grid-template-columns: 76px minmax(0, 1fr);
  align-items: center;
  gap: 8px;
  min-height: 32px;
}

.prop + .prop {
  border-top: 1px solid var(--n-100);
}

.prop__k {
  font-size: 12px;
  color: var(--n-500);
}

.prop__v {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
  min-width: 0;
  font-size: 12.5px;
  color: var(--n-800);
}

.prop__v.is-overdue {
  font-weight: 600;
  color: var(--danger-text);
}

.prop__v.is-time {
  font-size: 11.5px;
  color: var(--n-500);
}

.prop__v :deep(.el-select) {
  width: 100%;
}

.prop__v :deep(.el-select__wrapper) {
  min-height: 28px;
  padding-left: 4px;
  font-size: 12.5px;
  background: transparent;
  box-shadow: none;
}

.prop__v :deep(.el-select__wrapper:hover) {
  background: var(--n-100);
}

/* 日期 / 工时内联控件与下拉保持同一紧凑高度 */
.prop__v :deep(.el-date-editor),
.prop__v :deep(.el-input-number) {
  width: 100%;
}

.prop__v :deep(.el-date-editor .el-input__wrapper),
.prop__v :deep(.el-input-number .el-input__wrapper) {
  min-height: 28px;
  padding-left: 4px;
  font-size: 12.5px;
  background: transparent;
  box-shadow: none;
}

.prop__v :deep(.el-date-editor .el-input__wrapper:hover),
.prop__v :deep(.el-input-number .el-input__wrapper:hover) {
  background: var(--n-100);
}

.tag-chip {
  display: inline-flex;
  align-items: center;
  height: 20px;
  padding: 0 6px;
  font-size: 11px;
  color: var(--n-600);
  white-space: nowrap;
  background: var(--n-100);
  border: 1px solid var(--n-200);
  border-radius: var(--r-sm);
}

.tag-chip::before {
  margin-right: 2px;
  color: var(--n-400);
  content: '#';
}

/* 迭代 / 里程碑名称不是标签，去掉 # 前缀（M3-2）。 */
.tag-chip--plain::before {
  content: none;
}

.version-code {
  padding: 0 5px;
  font-size: 11px;
  color: var(--n-600);
  background: var(--n-100);
  border: 1px solid var(--n-200);
  border-radius: 3px;
}

.version-ref {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  cursor: help;
}

.version-ref__hint {
  font-size: 11px;
  color: var(--n-400);
}

.version-popover {
  margin: 0;
  font-size: 12px;
  line-height: 18px;
  color: var(--n-600);
}

.version-popover code {
  padding: 0 3px;
  font-size: 11px;
  color: var(--n-600);
  background: var(--n-100);
  border: 1px solid var(--n-200);
  border-radius: 3px;
}

.state-option {
  display: inline-flex;
  align-items: center;
  gap: 6px;
}

.state-option__dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
}

.state-option__dot.is-todo {
  background: var(--cat-todo-dot);
}

.state-option__dot.is-doing {
  background: var(--cat-doing-dot);
}

.state-option__dot.is-done {
  background: var(--cat-done-dot);
}

.state-option__dot.is-canceled {
  background: transparent;
  border: 1px solid var(--n-400);
}

.state-option__cat {
  margin-left: 6px;
  font-size: 11px;
  color: var(--n-400);
}

@media (max-width: 1200px) {
  .detail {
    grid-template-columns: minmax(0, 1fr) 288px;
  }
}

@media (max-width: 960px) {
  .detail {
    grid-template-columns: 1fr;
  }

  .detail__main {
    border-radius: var(--r-lg) var(--r-lg) 0 0;
  }

  .detail__aside {
    border-top: 1px solid var(--n-200);
    border-left: 0;
    border-radius: 0 0 var(--r-lg) var(--r-lg);
  }

  .detail__aside-inner {
    position: static;
    max-height: none;
  }

  .bug-fields {
    grid-template-columns: 1fr;
  }
}

/* 交付与发布信息卡 */
.release-summary__all-link {
  font-size: 12px;
  font-weight: 500;
  color: var(--brand-600);
  text-decoration: none;
}

.release-summary__all-link:hover {
  text-decoration: underline;
}

.release-summary-empty {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}

.release-summary-card {
  display: flex;
  flex-direction: column;
  gap: 10px;
  padding: 12px 14px;
  background: var(--n-25);
  border: 1px solid var(--n-200);
  border-radius: var(--r-md);
}

.release-summary-grid {
  display: flex;
  flex-wrap: wrap;
  gap: 10px 20px;
}

.release-summary-item {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 12px;
}

.release-summary-item__k {
  font-size: 11.5px;
  color: var(--n-500);
}

.release-summary-item__v {
  font-weight: 500;
  color: var(--n-800);
}

.release-summary-code {
  padding: 1px 6px;
  font-family: var(--font-mono, monospace);
  font-size: 11.5px;
  color: var(--n-800);
  background: var(--n-100);
  border: 1px solid var(--n-200);
  border-radius: 4px;
}

.release-summary-active,
.release-summary-history {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  font-size: 12px;
}

.release-summary-badge {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 2px 8px;
  font-size: 12px;
  font-weight: 600;
  color: var(--brand-700, #4338ca);
  background: var(--brand-50, #eef2ff);
  border: 1px solid var(--brand-200, #c7d2fe);
  border-radius: 999px;
  text-decoration: none;
}

.release-summary-badge:hover {
  background: var(--brand-100, #e0e7ff);
}

.release-summary-member-status,
.release-summary-title,
.release-summary-time {
  font-size: 12px;
  color: var(--n-600);
}

.release-summary-actions {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  padding-top: 4px;
}
</style>
