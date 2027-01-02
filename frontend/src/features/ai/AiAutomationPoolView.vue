<script setup lang="ts">
import {
  computed,
  h,
  onBeforeUnmount,
  onMounted,
  onScopeDispose,
  ref,
  watch,
} from 'vue'
import { RouterLink, useRoute, useRouter } from 'vue-router'
import { keepPreviousData, useQuery, useQueryClient } from '@tanstack/vue-query'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  AI_CONFIG_MODE_LABELS,
  AI_STAGE_LABELS,
  aiStageLabel,
  archiveAiJob,
  cancelAiJob,
  createAiIdempotencyKey,
  fetchAiJob,
  fetchAiJobSummary,
  fetchGlobalAiConfig,
  isAssignableJobStatus,
  listAllAiJobs,
  retryAiJob,
  takeoverAiJob,
  type AiCreateBugFromJobResponse,
  type AiExecutorNode,
  type AiGlobalConfig,
  type AiJob,
  type AiJobPoolView,
  type AiLinkedBug,
  type AiRetryPayload,
  type AiStage,
} from '@/api/ai'
import { listProjects } from '@/api/projects'
import { jointIterationStatusLabel } from '@/api/releases'
import { invalidateItemSurfaces } from '@/api/invalidation'
import type { PageResult } from '@/api/types'
import { qk } from '@/api/queryKeys'
import SegmentedControl, { type SegmentOption } from '@/components/ui/SegmentedControl.vue'
import AiAgentPoolPanel from '@/features/ai/AiAgentPoolPanel.vue'
import AiCreateBugDialog from '@/features/ai/AiCreateBugDialog.vue'
import AiDispatchConfigPanel from '@/features/ai/AiDispatchConfigPanel.vue'
import AiGlobalConfigPanel from '@/features/ai/AiGlobalConfigPanel.vue'
import AiJobTimeline from '@/features/ai/AiJobTimeline.vue'
import AiProjectCronOverview from '@/features/ai/AiProjectCronOverview.vue'
import AiTopologyPanel from '@/features/ai/AiTopologyPanel.vue'
import {
  extractErrorMeta,
  sortJobsByUrgency,
  type PipelineProgress,
  type PipelineSegmentState,
} from '@/features/ai/aiDashboardMetrics'
import {
  AI_POOL_POLL_INTERVAL_MS,
  aiJobStatusText,
  aiJobStatusTone,
  formatAiClockTime,
  formatAiDateTime,
  formatJobElapsed,
  isAiErrorCode,
  resolveAiErrorMessage,
} from '@/features/ai/aiFormat'
import {
  AI_POOL_ITEM_TYPE_OPTIONS,
  AI_POOL_PAGE_SIZES,
  AI_POOL_STATUS_OPTIONS,
  aiPoolKeyPart,
  aiPoolListParams,
  aiPoolSummaryParams,
  aiPoolViewCount,
  derivePoolPill,
  normalizeAiJobSummary,
  parseAiAutomationTab,
  parseAiPoolQuery,
  poolFilterPatchForPill,
  serializeAiPoolQuery,
  type AiAutomationTab,
  type AiPoolPillKey,
  type AiPoolQueryState,
} from '@/features/ai/aiPoolQuery'
import {
  formatAiSyncTime,
  hasLivePoolJobs,
  resolveAiPoolPollIntervalMs,
} from '@/features/ai/aiPoolSync'
import { aiKeys } from '@/features/ai/aiQueryKeys'
import AiAssignNodeDialog from '@/features/ai/AiAssignNodeDialog.vue'

/**
 * 全局「AI 自动化」页（STEADTRACK-34 / STEADTRACK-35 / STEADTRACK-59 v3.0 · 联合迭代发布瘦身解耦版）：
 * - 6 个分段胶囊页签：执行拓扑（默认）、任务池（带角标）、Agent 池、定时概览、调度与执行、全局配置；
 * - 彻底退出发布编排与合并任务集管理，仅在任务池与详情抽屉保留只读联合发布关联徽标及「前往项目发布台」入口；
 * - 开发阶段流转展示对齐 CODING → TESTING → ACCEPTANCE，历史 RELEASE 任务仅做只读兼容展示。
 */
const route = useRoute()
const router = useRouter()
const queryClient = useQueryClient()

// Tab 状态同步至 URL query.tab，默认执行拓扑（带任务池筛选参数时兼容落到 pool）。
const activeTab = computed<AiAutomationTab>(() => parseAiAutomationTab(route.query))

function setActiveTab(tab: AiAutomationTab): void {
  if (activeTab.value === tab) {
    return
  }
  void router.replace({ query: serializeAiPoolQuery(state.value, tab) })
}

function onSubtabChange(value: string): void {
  if (
    value === 'topology' ||
    value === 'pool' ||
    value === 'agents' ||
    value === 'cron' ||
    value === 'dispatch' ||
    value === 'global'
  ) {
    setActiveTab(value)
  }
}

const state = computed(() => parseAiPoolQuery(route.query))
const qDraft = ref(state.value.q)

watch(
  () => state.value.q,
  (value) => {
    qDraft.value = value
  },
)

function updateFilter(patch: Partial<AiPoolQueryState>, targetTab?: AiAutomationTab): void {
  const next: AiPoolQueryState = { ...state.value, ...patch }
  if (!('page' in patch)) {
    next.page = 1
  }
  next.projectKey = next.projectKey.trim()
  next.q = next.q.trim()
  void router.replace({ query: serializeAiPoolQuery(next, targetTab ?? activeTab.value) })
}

function setPoolPill(pill: AiPoolPillKey): void {
  updateFilter(poolFilterPatchForPill(pill), 'pool')
}

function onProjectChange(value: string | undefined): void {
  updateFilter({ projectKey: value ?? '' })
}

function onItemTypeChange(value: string | undefined): void {
  updateFilter({ itemType: value ?? '' })
}

function onStageChange(value: string | undefined): void {
  updateFilter({ stage: (value ?? '') as AiPoolQueryState['stage'] })
}

function onStatusChange(value: string | undefined): void {
  const status = (value ?? '') as AiPoolQueryState['status']
  if (status) {
    updateFilter({ view: 'ALL', status })
  } else {
    updateFilter({ view: state.value.view === 'ALL' ? 'ACTIVE' : state.value.view, status: '' })
  }
}

function onKeywordInput(event: Event): void {
  qDraft.value = (event.target as HTMLInputElement | null)?.value ?? ''
}

function applyKeyword(): void {
  const next = qDraft.value.trim()
  qDraft.value = next
  if (next !== state.value.q) {
    updateFilter({ q: next })
  }
}

function resetFilters(): void {
  qDraft.value = ''
  updateFilter({
    view: state.value.view === 'ALL' ? 'ACTIVE' : state.value.view,
    projectKey: '',
    itemType: '',
    stage: '',
    status: '',
    q: '',
  })
}

function onPageChange(value: number): void {
  if (value !== state.value.page) {
    updateFilter({ page: value })
  }
}

function onSizeChange(value: number): void {
  if (value !== state.value.size) {
    updateFilter({ size: value })
  }
}

const hasActiveFilters = computed(
  () =>
    Boolean(state.value.projectKey) ||
    Boolean(state.value.itemType) ||
    Boolean(state.value.stage) ||
    Boolean(state.value.status) ||
    Boolean(state.value.q),
)

const listParams = computed(() => aiPoolListParams(state.value))
const summaryParams = computed(() => aiPoolSummaryParams(state.value))
const currentListKey = computed(() => aiPoolKeyPart(listParams.value))
const currentFilterKey = computed(() =>
  aiPoolKeyPart({
    view: listParams.value.view,
    projectKey: listParams.value.projectKey,
    itemType: listParams.value.itemType,
    stage: listParams.value.stage,
    status: listParams.value.status,
    q: listParams.value.q,
  }),
)

// ---------------------------------------------------------------------------
// 自动刷新与页面可见性控制（页面隐藏时暂停轮询，回到前台立即同步）
// ---------------------------------------------------------------------------
const featureDisabledByAction = ref(false)
const featureDisabledByQuery = ref(false)
const autoRefreshEnabled = ref(true)
const isPageVisible = ref(
  typeof document === 'undefined' ? true : document.visibilityState !== 'hidden',
)

const autoRefreshActive = computed(
  () =>
    autoRefreshEnabled.value &&
    isPageVisible.value &&
    !featureDisabledByAction.value &&
    !featureDisabledByQuery.value &&
    (activeTab.value === 'topology' ||
      activeTab.value === 'pool' ||
      activeTab.value === 'agents'),
)

interface PoolListQueryData {
  seq: number
  key: string
  filterKey: string
  result: PageResult<AiJob>
}

// 跨标签 / 跨筛选 / 跨页签切换隔离：
// 每次 listAllAiJobs 完成时分配单调递增 seq；切换筛选、页码或进出任务池时将 minAcceptedSeq
// 提升为 listCompletedSeq + 1，彻底屏蔽 TanStack Query 缓存中残留的旧标签/旧页签响应，
// 避免受 Vue Query 属性更新顺序或慢请求滞后返回影响导致旧数据闪现与串数。
let listCompletedSeq = 0
const minAcceptedSeq = ref(0)
const settledFilterKey = ref<string | null>(null)
const settledFilterTotal = ref(0)

const listQuery = useQuery<PoolListQueryData>({
  queryKey: computed(() => aiKeys.allJobs(currentListKey.value)),
  queryFn: async () => {
    const params = listParams.value
    const key = aiPoolKeyPart(params)
    const filterKey = aiPoolKeyPart({
      view: params.view,
      projectKey: params.projectKey,
      itemType: params.itemType,
      stage: params.stage,
      status: params.status,
      q: params.q,
    })
    const result = await listAllAiJobs(params)
    const seq = (listCompletedSeq += 1)
    return { seq, key, filterKey, result }
  },
  enabled: computed(() => activeTab.value === 'pool'),
  staleTime: 0,
  refetchOnWindowFocus: false,
})

/**
 * 执行拓扑独立样本查询：始终拉取全局最近 100 条任务，不受任务池筛选与分页影响。
 */
const topologyJobsQuery = useQuery({
  queryKey: aiKeys.allJobs('topology-sample'),
  queryFn: () => listAllAiJobs({ view: 'ALL', page: 1, size: 100 }),
  enabled: computed(() => activeTab.value === 'topology'),
  staleTime: 0,
  refetchOnWindowFocus: false,
  refetchInterval: computed(() =>
    activeTab.value === 'topology' && autoRefreshActive.value ? AI_POOL_POLL_INTERVAL_MS : false,
  ),
  refetchIntervalInBackground: false,
})

const summaryQuery = useQuery({
  queryKey: computed(() => aiKeys.jobSummary(aiPoolKeyPart(summaryParams.value))),
  queryFn: () => fetchAiJobSummary(summaryParams.value),
  placeholderData: keepPreviousData,
  staleTime: 0,
  refetchOnWindowFocus: false,
  refetchIntervalInBackground: false,
})

const globalQuery = useQuery({
  queryKey: aiKeys.globalConfig(),
  queryFn: fetchGlobalAiConfig,
  staleTime: 0,
  refetchOnWindowFocus: false,
  refetchInterval: computed(() => (autoRefreshActive.value ? AI_POOL_POLL_INTERVAL_MS : false)),
  refetchIntervalInBackground: false,
})

const projectsQuery = useQuery({
  queryKey: qk.projects({ page: 1, size: 100 }),
  queryFn: () => listProjects({ page: 1, size: 100 }),
})

const projects = computed(() => projectsQuery.data.value?.list ?? [])

const AI_DEV_STAGE_ORDER = ['CODING', 'TESTING', 'ACCEPTANCE'] as const

const AI_POOL_STAGE_OPTIONS: ReadonlyArray<{ value: AiStage; label: string }> = [
  { value: 'CODING', label: AI_STAGE_LABELS.CODING },
  { value: 'TESTING', label: AI_STAGE_LABELS.TESTING },
  { value: 'ACCEPTANCE', label: AI_STAGE_LABELS.ACCEPTANCE },
  { value: 'RELEASE', label: 'AI 发布（历史只读）' },
]

interface PoolSecondaryChip {
  key: 'itemType' | 'stage'
  label: string
  value: string
}

const secondaryFilterCount = computed(
  () => (state.value.itemType ? 1 : 0) + (state.value.stage ? 1 : 0),
)

const secondaryFilterChips = computed<PoolSecondaryChip[]>(() => {
  const chips: PoolSecondaryChip[] = []
  if (state.value.itemType) {
    const matched = AI_POOL_ITEM_TYPE_OPTIONS.find((item) => item.value === state.value.itemType)
    chips.push({
      key: 'itemType',
      label: '类型',
      value: matched?.label ?? state.value.itemType,
    })
  }
  if (state.value.stage) {
    const matched = AI_POOL_STAGE_OPTIONS.find((item) => item.value === state.value.stage)
    chips.push({
      key: 'stage',
      label: '阶段',
      value: matched?.label ?? aiStageLabel(state.value.stage),
    })
  }
  return chips
})

function clearSecondaryFilters(): void {
  updateFilter({ itemType: '', stage: '' })
}

function removeSecondaryChip(key: PoolSecondaryChip['key']): void {
  if (key === 'itemType') {
    updateFilter({ itemType: '' })
  } else {
    updateFilter({ stage: '' })
  }
}

/**
 * 任务池流水线进度展示：
 * - 常规研发流水线对齐 CODING → TESTING → ACCEPTANCE（4 段：预检 + 3 开发阶段）；
 * - 历史 RELEASE 任务做只读兼容展示（5 段）。
 */
function poolPipelineProgress(job: Pick<AiJob, 'stage' | 'status'>): PipelineProgress {
  const isLegacyRelease = job.stage === 'RELEASE'
  const totalSteps = isLegacyRelease ? 5 : 4
  const stageIdx = isLegacyRelease
    ? 3
    : AI_DEV_STAGE_ORDER.indexOf(job.stage as (typeof AI_DEV_STAGE_ORDER)[number])
  const step = job.status === 'PRECHECKING' ? 1 : stageIdx >= 0 ? stageIdx + 2 : 1
  const segments: PipelineSegmentState[] = Array.from({ length: totalSteps }, (_, idx) => {
    const index = idx + 1
    if (job.status === 'SUCCEEDED') {
      return 'done'
    }
    if (index < step) {
      return 'done'
    }
    if (index === step) {
      if (job.status === 'FAILED' || job.status === 'CANCELED') {
        return 'error'
      }
      return 'current'
    }
    return 'idle'
  })
  return { step, totalSteps, segments }
}

interface AiJobJointReleaseShape extends AiJob {
  jointIterationId?: string | number | null
  jointIterationKey?: string | null
  jointIterationStatus?: string | null
  jointIterationRevision?: number | null
}

interface JointReleaseBadgeInfo {
  id: string | null
  key: string
  statusText: string
  label: string
  to: string
  isLegacyArchive: boolean
}

function readResultString(
  result: Record<string, unknown> | null | undefined,
  key: string,
): string {
  if (!result || !(key in result)) {
    return ''
  }
  const value = result[key]
  if (typeof value === 'string') {
    return value.trim()
  }
  if (typeof value === 'number' && Number.isFinite(value)) {
    return String(value)
  }
  return ''
}

function projectReleasesLink(job: Pick<AiJob, 'projectKey'>): string {
  return `/projects/${encodeURIComponent(job.projectKey)}/releases`
}

function projectReleaseTargetLink(job: AiJob): string {
  const badge = jointReleaseBadgeForJob(job)
  if (badge && !badge.isLegacyArchive && badge.id) {
    return badge.to
  }
  const itemKey = job.itemKey?.trim()
  if (itemKey) {
    return `${projectReleasesLink(job)}?tab=candidates&q=${encodeURIComponent(itemKey)}`
  }
  return projectReleasesLink(job)
}

function jointReleaseBadgeForJob(job: AiJob | null | undefined): JointReleaseBadgeInfo | null {
  if (!job) {
    return null
  }
  const ext = job as AiJobJointReleaseShape
  const rawId = ext.jointIterationId ?? (readResultString(job.result, 'jointIterationId') || null)
  const id = rawId !== null && rawId !== undefined && String(rawId).trim() ? String(rawId).trim() : null
  const rawKey =
    (typeof ext.jointIterationKey === 'string' && ext.jointIterationKey.trim()) ||
    readResultString(job.result, 'jointIterationKey')
  const rawStatus =
    (typeof ext.jointIterationStatus === 'string' && ext.jointIterationStatus.trim()) ||
    readResultString(job.result, 'jointIterationStatus')

  if (rawKey || id) {
    const key = rawKey || `JI-${id}`
    const statusText = rawStatus ? jointIterationStatusLabel(rawStatus) || rawStatus : ''
    const label = statusText ? `${key} · ${statusText}` : key
    const to = id
      ? `${projectReleasesLink(job)}/${encodeURIComponent(id)}`
      : projectReleasesLink(job)
    return {
      id,
      key,
      statusText,
      label,
      to,
      isLegacyArchive: false,
    }
  }

  // 历史旧数据兼容：仅作只读展示并引导前往项目发布台
  if (job.mergeSet || job.mergeSetId) {
    const legacyKey = job.mergeSet?.setKey || (job.mergeSetId ? `MS-${job.mergeSetId}` : '历史合并集')
    return {
      id: null,
      key: legacyKey,
      statusText: '历史只读',
      label: `${legacyKey} · 历史只读`,
      to: projectReleasesLink(job),
      isLegacyArchive: true,
    }
  }

  return null
}

function showReleaseConsoleEntry(job: AiJob): boolean {
  return Boolean(
    jointReleaseBadgeForJob(job) ||
      job.stage === 'ACCEPTANCE' ||
      job.stage === 'RELEASE' ||
      job.status === 'SUCCEEDED' ||
      job.status === 'WAITING_APPROVAL',
  )
}

const projectOptions = computed(() => {
  const options = projects.value.map((project) => ({
    key: project.key,
    label: `${project.name}（${project.key}）`,
  }))
  const current = state.value.projectKey
  if (current && !options.some((option) => option.key === current)) {
    options.unshift({ key: current, label: current })
  }
  return options
})

watch(
  currentFilterKey,
  (next, prev) => {
    if (prev !== undefined && next !== prev) {
      minAcceptedSeq.value = listCompletedSeq + 1
      settledFilterKey.value = null
      settledFilterTotal.value = 0
    }
  },
  { flush: 'sync' },
)

watch(
  currentListKey,
  (next, prev) => {
    if (prev !== undefined && next !== prev) {
      minAcceptedSeq.value = listCompletedSeq + 1
    }
  },
  { flush: 'sync' },
)

watch(
  activeTab,
  (next, prev) => {
    if (prev !== undefined && next !== prev && (next === 'pool' || prev === 'pool')) {
      minAcceptedSeq.value = listCompletedSeq + 1
      settledFilterKey.value = null
      settledFilterTotal.value = 0
    }
  },
  { flush: 'sync' },
)

const matchedListResult = computed<PageResult<AiJob> | null>(() => {
  const payload = listQuery.data.value
  if (
    !payload ||
    payload.key !== currentListKey.value ||
    payload.filterKey !== currentFilterKey.value ||
    payload.seq < minAcceptedSeq.value
  ) {
    return null
  }
  return payload.result
})

watch(
  [matchedListResult, currentFilterKey],
  ([result, filterKey]) => {
    if (!result) {
      return
    }
    settledFilterKey.value = filterKey
    const nextTotal = Number(result.total ?? 0)
    settledFilterTotal.value = Number.isFinite(nextTotal) && nextTotal > 0 ? nextTotal : 0
  },
  { immediate: true },
)

const hasCurrentListData = computed(() => matchedListResult.value !== null)

const isSwitchingList = computed(
  () =>
    activeTab.value === 'pool' &&
    !hasCurrentListData.value &&
    (listQuery.isFetching.value || listQuery.isPending.value),
)

const rawJobs = computed<AiJob[]>(() =>
  hasCurrentListData.value ? (matchedListResult.value?.list ?? []) : [],
)
const topologyJobs = computed<AiJob[]>(
  () => topologyJobsQuery.data.value?.list ?? [],
)
const activePill = computed<AiPoolPillKey>(() => derivePoolPill(state.value))

/**
 * 任务池展示行：后端已按视图/状态严格过滤与分页，前端仅按紧急度排序。
 */
const jobs = computed<AiJob[]>(() => sortJobsByUrgency(rawJobs.value))

const total = computed(() => {
  if (!hasCurrentListData.value) {
    return 0
  }
  const value = Number(matchedListResult.value?.total ?? 0)
  return Number.isFinite(value) && value > 0 ? value : 0
})

/** 分页条展示总数：同筛选条件下翻页期间保留总数防抖，跨标签/改筛选时立即清零防串数。 */
const paginationTotal = computed(() => {
  if (hasCurrentListData.value) {
    return total.value
  }
  if (
    !listQuery.isError.value &&
    settledFilterKey.value === currentFilterKey.value &&
    settledFilterTotal.value > 0
  ) {
    return settledFilterTotal.value
  }
  return 0
})

watch(
  [
    () => listQuery.error.value,
    () => topologyJobsQuery.error.value,
    () => summaryQuery.error.value,
    () => globalQuery.error.value,
  ],
  ([listErr, topoErr, sumErr, globalErr]) => {
    featureDisabledByQuery.value =
      isAiErrorCode(listErr, 7001) ||
      isAiErrorCode(topoErr, 7001) ||
      isAiErrorCode(sumErr, 7001) ||
      isAiErrorCode(globalErr, 7001)
  },
  { immediate: true },
)

const featureDisabled = computed(
  () =>
    featureDisabledByAction.value ||
    isAiErrorCode(listQuery.error.value, 7001) ||
    isAiErrorCode(topologyJobsQuery.error.value, 7001) ||
    isAiErrorCode(summaryQuery.error.value, 7001),
)

const isInitialLoading = computed(
  () => (listQuery.isPending.value && !listQuery.data.value) || isSwitchingList.value,
)
const showFullError = computed(
  () => !featureDisabled.value && listQuery.isError.value && !hasCurrentListData.value,
)
const showInlineError = computed(
  () => !featureDisabled.value && listQuery.isError.value && hasCurrentListData.value,
)
const isEmpty = computed(
  () =>
    !featureDisabled.value &&
    !isInitialLoading.value &&
    !showFullError.value &&
    !listQuery.isError.value &&
    jobs.value.length === 0,
)

const listErrorMeta = computed(() =>
  listQuery.error.value
    ? extractErrorMeta(listQuery.error.value, '加载 AI 任务失败，请稍后重试')
    : null,
)
const listErrorMessage = computed(() => listErrorMeta.value?.message ?? '')

const summaryErrorMessage = computed(() =>
  summaryQuery.error.value
    ? resolveAiErrorMessage(summaryQuery.error.value, '加载任务汇总失败，请稍后重试')
    : '',
)

const summaryData = computed(() => normalizeAiJobSummary(summaryQuery.data.value))
const summaryUnavailable = computed(
  () => !summaryQuery.data.value && (summaryQuery.isPending.value || summaryQuery.isError.value),
)

function countFor(view: AiJobPoolView): number | string {
  return summaryUnavailable.value ? '—' : aiPoolViewCount(summaryData.value, view)
}

const activeSummaryCount = computed<number | string>(() => countFor('ACTIVE'))

const poolBadgeCount = computed<number | null>(() => {
  if (featureDisabled.value || summaryUnavailable.value) {
    return null
  }
  const count = summaryData.value.exception
  return count > 0 ? count : null
})

const subtabOptions = computed<SegmentOption[]>(() => [
  {
    value: 'topology',
    label: '执行拓扑',
    icon: 'i-carbon-network-4',
    dataTest: 'ai-subtab-topology',
  },
  {
    value: 'pool',
    label: '任务池',
    icon: 'i-carbon-list',
    badge: poolBadgeCount.value,
    badgeTone: 'warn',
    dataTest: 'ai-subtab-pool',
  },
  {
    value: 'agents',
    label: 'Agent 池',
    icon: 'i-carbon-machine-learning-model',
    dataTest: 'ai-subtab-agents',
  },
  {
    value: 'cron',
    label: '定时概览',
    icon: 'i-carbon-time',
    dataTest: 'ai-subtab-cron',
  },
  {
    value: 'dispatch',
    label: '调度与执行',
    icon: 'i-carbon-settings-adjust',
    dataTest: 'ai-subtab-dispatch',
  },
  {
    value: 'global',
    label: '全局配置',
    icon: 'i-carbon-settings',
    dataTest: 'ai-subtab-global',
  },
])

const poolRefreshing = computed(
  () =>
    listQuery.isFetching.value ||
    topologyJobsQuery.isFetching.value ||
    summaryQuery.isFetching.value ||
    globalQuery.isFetching.value,
)

const lastUpdatedAtMs = computed(() =>
  Math.max(
    listQuery.dataUpdatedAt.value || 0,
    topologyJobsQuery.dataUpdatedAt.value || 0,
    summaryQuery.dataUpdatedAt.value || 0,
    globalQuery.dataUpdatedAt.value || 0,
  ),
)

const lastUpdatedText = computed(() => formatAiClockTime(lastUpdatedAtMs.value))

async function refreshPool(): Promise<void> {
  if (manualRefreshInFlight) {
    return
  }
  clearPollTimer()
  manualRefreshInFlight = true
  try {
    const tasks: Array<Promise<unknown>> = [summaryQuery.refetch(), globalQuery.refetch()]
    if (activeTab.value === 'topology') {
      tasks.push(topologyJobsQuery.refetch())
      tasks.push(
        queryClient.invalidateQueries({
          queryKey: ['ai', 'all-jobs', 'list'],
          predicate: (query) => query.queryKey[3] !== 'topology-sample',
          refetchType: 'none',
        }),
      )
    } else if (activeTab.value === 'pool') {
      tasks.push(listQuery.refetch())
      tasks.push(
        queryClient.invalidateQueries({
          queryKey: aiKeys.allJobs('topology-sample'),
          refetchType: 'none',
        }),
      )
    } else {
      tasks.push(
        queryClient.invalidateQueries({
          queryKey: ['ai', 'all-jobs', 'list'],
          refetchType: 'none',
        }),
      )
    }
    if (expandedJobId.value) {
      tasks.push(loadDetail(expandedJobId.value, true))
    }
    await Promise.all(tasks)
  } finally {
    manualRefreshInFlight = false
    scheduleNextPoll()
  }
}

const FOREGROUND_REFRESH_THROTTLE_MS = 500
let lastForegroundRefreshAt = 0

function triggerForegroundRefresh(): void {
  if (!autoRefreshActive.value || featureDisabled.value || poolRefreshing.value) {
    return
  }
  const now = Date.now()
  if (now - lastForegroundRefreshAt < FOREGROUND_REFRESH_THROTTLE_MS) {
    return
  }
  lastForegroundRefreshAt = now
  void refreshPool()
}

function handleVisibilityChange(): void {
  const visible = document.visibilityState !== 'hidden'
  const wasHidden = !isPageVisible.value
  isPageVisible.value = visible
  if (!visible) {
    clearPollTimer()
    return
  }
  if (visible && wasHidden) {
    triggerForegroundRefresh()
  }
}

function handleWindowFocus(): void {
  if (typeof document !== 'undefined' && document.visibilityState === 'hidden') {
    return
  }
  isPageVisible.value = true
  triggerForegroundRefresh()
}

onMounted(() => {
  if (typeof document !== 'undefined') {
    document.addEventListener('visibilitychange', handleVisibilityChange)
  }
  if (typeof window !== 'undefined') {
    window.addEventListener('focus', handleWindowFocus)
  }
})

onBeforeUnmount(() => {
  if (typeof document !== 'undefined') {
    document.removeEventListener('visibilitychange', handleVisibilityChange)
  }
  if (typeof window !== 'undefined') {
    window.removeEventListener('focus', handleWindowFocus)
  }
})

async function onTopologyJobsChanged(): Promise<void> {
  await queryClient.invalidateQueries({ queryKey: ['ai', 'all-jobs'] })
  await refreshPool()
}

function retryList(): void {
  void listQuery.refetch()
}

function retrySummary(): void {
  void summaryQuery.refetch()
}

const globalConfig = computed<AiGlobalConfig | null>(() => globalQuery.data.value ?? null)
const executorNodes = computed<AiExecutorNode[]>(() => globalConfig.value?.executorNodes ?? [])
const globalLoading = computed(() => globalQuery.isPending.value && !globalQuery.data.value)
const globalFeatureDisabled = computed(() => isAiErrorCode(globalQuery.error.value, 7001))
const globalLoadError = computed(() => {
  const error = globalQuery.error.value
  if (!error || isAiErrorCode(error, 7001)) {
    return ''
  }
  return resolveAiErrorMessage(error, '加载全局 AI 配置失败，请稍后重试')
})

const topologyLoading = computed(
  () =>
    (globalLoading.value ||
      (topologyJobsQuery.isPending.value && !topologyJobsQuery.data.value)) &&
    !globalConfig.value &&
    topologyJobs.value.length === 0,
)
const topologyError = computed(() => {
  if (globalFeatureDisabled.value || featureDisabled.value) {
    return null
  }
  if (globalQuery.isError.value && !globalConfig.value) {
    return extractErrorMeta(globalQuery.error.value, '加载执行拓扑配置失败')
  }
  if (topologyJobsQuery.isError.value && topologyJobs.value.length === 0) {
    return extractErrorMeta(topologyJobsQuery.error.value, '加载 AI 任务失败，请稍后重试')
  }
  return null
})

const projectCronSettings = computed(
  () => globalQuery.data.value?.projectCronSettings ?? [],
)

function retryGlobal(): void {
  void globalQuery.refetch()
}

function onGlobalSaved(saved: AiGlobalConfig): void {
  queryClient.setQueryData(aiKeys.globalConfig(), saved)
}

function onAgentNodeChanged(updated: AiExecutorNode): void {
  const current = globalQuery.data.value
  if (!current) {
    return
  }
  const exists = current.executorNodes.some((node) => node.id === updated.id)
  const executorNodes = exists
    ? current.executorNodes.map((node) => (node.id === updated.id ? updated : node))
    : [...current.executorNodes, updated]
  const online = executorNodes.filter((node) => node.online).length
  const totalNodes = executorNodes.length
  const activeJobs =
    current.agentPoolSummary?.activeJobs ??
    executorNodes.reduce((sum, node) => {
      const value = Number(node.activeJobs)
      return sum + (Number.isFinite(value) && value > 0 ? value : 0)
    }, 0)
  queryClient.setQueryData(aiKeys.globalConfig(), {
    ...current,
    executorConfig: current.executorConfig
      ? {
          ...current.executorConfig,
          configuredNodeCount: totalNodes,
        }
      : current.executorConfig,
    executorNodes,
    agentPoolSummary: {
      total: totalNodes,
      online,
      offline: Math.max(0, totalNodes - online),
      activeJobs,
    },
  })
}

// 数据变化后收敛越界页码（仅在当前筛选数据已就绪时收敛，避免切换标签时误判）。
watch([matchedListResult, hasCurrentListData], ([data, ready]) => {
  if (!data || !ready) {
    return
  }
  const dataSize = Number(data.size) || state.value.size
  const maxPage = Math.max(1, Math.ceil(Number(data.total || 0) / dataSize))
  if (state.value.page > maxPage) {
    updateFilter({ page: maxPage })
  }
})

// ---------------------------------------------------------------------------
// 展示辅助
// ---------------------------------------------------------------------------
const ITEM_TYPE_LABELS: Record<string, string> = {
  REQUIREMENT: '需求',
  BUG: 'Bug',
  TASK: '任务',
}

function itemTypeText(itemType: string | null | undefined): string {
  const normalized = (itemType ?? '').toUpperCase()
  return ITEM_TYPE_LABELS[normalized] ?? (itemType || '—')
}

function itemLink(job: AiJob): string {
  return `/projects/${encodeURIComponent(job.projectKey)}/items/${encodeURIComponent(job.itemKey)}`
}

function projectText(job: AiJob): string {
  const name = job.projectName?.trim()
  const key = job.projectKey?.trim()
  if (name && key && name !== key) {
    return `${name}（${key}）`
  }
  return name || key || '—'
}

function stageText(job: AiJob): string {
  const base = job.stageLabel || aiStageLabel(job.stage)
  return job.stage === 'RELEASE' ? `${base}（历史只读）` : base
}

function triggerModeText(mode: string | null | undefined): string {
  if (mode === 'SCHEDULED') {
    return '定时触发'
  }
  if (mode === 'MANUAL') {
    return '手动触发'
  }
  return mode || '—'
}

function configSourceText(source: string | null | undefined): string {
  if (source === 'GLOBAL' || source === 'CUSTOM') {
    return `${AI_CONFIG_MODE_LABELS[source]}（${source}）`
  }
  return '—'
}

function latestEventText(job: AiJob): string {
  if (job.eventSummary) {
    return job.eventSummary
  }
  const events = job.events ?? []
  for (let index = events.length - 1; index >= 0; index -= 1) {
    const event = events[index]
    if (event?.message) {
      return event.message
    }
    if (event?.eventType) {
      return event.eventType
    }
  }
  return '—'
}

function rowIconTone(job: AiJob): string {
  if (job.status === 'FAILED') return 'is-err'
  if (job.status === 'WAITING_APPROVAL' || job.status === 'WAITING_HUMAN') return 'is-warn'
  if (job.status === 'SUCCEEDED') return 'is-ok'
  if (job.status === 'QUEUED' || job.status === 'PRECHECKING') return 'is-queue'
  return 'is-run'
}

function rowIconClass(job: AiJob): string {
  if (job.status === 'FAILED') return 'i-carbon-warning-alt'
  if (job.status === 'WAITING_APPROVAL' || job.status === 'WAITING_HUMAN') return 'i-carbon-checkmark-outline'
  if (job.status === 'SUCCEEDED') return 'i-carbon-checkmark-filled'
  if (job.status === 'QUEUED' || job.status === 'PRECHECKING') return 'i-carbon-time'
  return 'i-carbon-play-filled-alt'
}

// ---------------------------------------------------------------------------
// 时间线抽屉详情
// ---------------------------------------------------------------------------
const expandedJobId = ref<string | null>(null)
const detailJob = ref<AiJob | null>(null)
const detailLoading = ref(false)
const detailError = ref('')
const detailSyncedAt = ref(0)
let detailToken = 0
let detailSilentTokenInFlight: number | null = null

function isExpandedJobVisible(): boolean {
  const id = expandedJobId.value
  return Boolean(id && jobs.value.some((job) => job.id === id))
}

async function loadDetail(jobId: string, silent = false): Promise<void> {
  if (silent) {
    const token = detailToken
    if (
      detailLoading.value ||
      detailSilentTokenInFlight === token ||
      expandedJobId.value !== jobId
    ) {
      return
    }
    detailSilentTokenInFlight = token
    try {
      const fresh = await fetchAiJob(jobId)
      if (token !== detailToken || expandedJobId.value !== jobId) {
        return
      }
      detailJob.value = fresh
      detailError.value = ''
      detailSyncedAt.value = Date.now()
    } catch (error) {
      if (token !== detailToken || expandedJobId.value !== jobId) {
        return
      }
      if (isAiErrorCode(error, 7001)) {
        featureDisabledByAction.value = true
      }
      // 静默同步失败保留当前已渲染详情，避免打断用户查看。
    } finally {
      if (detailSilentTokenInFlight === token) {
        detailSilentTokenInFlight = null
      }
    }
    return
  }

  const token = (detailToken += 1)
  detailSilentTokenInFlight = null
  detailLoading.value = true
  detailError.value = ''
  try {
    const fresh = await fetchAiJob(jobId)
    if (token !== detailToken || expandedJobId.value !== jobId) {
      return
    }
    detailJob.value = fresh
    detailSyncedAt.value = Date.now()
  } catch (error) {
    if (token !== detailToken || expandedJobId.value !== jobId) {
      return
    }
    if (isAiErrorCode(error, 7001)) {
      featureDisabledByAction.value = true
      closeDetail()
      return
    }
    detailError.value = resolveAiErrorMessage(error, '加载任务详情失败，请稍后重试')
  } finally {
    if (token === detailToken && !silent) {
      detailLoading.value = false
    }
  }
}

// 列表或拓扑自动刷新发现已打开抽屉的任务状态/事件数变化，或非终态任务因流转离开当前列表时，静默同步时间线。
watch(
  [
    rawJobs,
    topologyJobs,
    () => listQuery.dataUpdatedAt.value,
    () => topologyJobsQuery.dataUpdatedAt.value,
  ],
  ([poolList, topoList]) => {
    const openId = expandedJobId.value
    const current = detailJob.value
    if (!openId || !current || detailLoading.value) {
      return
    }
    const latest =
      poolList.find((job) => job.id === openId) ?? topoList.find((job) => job.id === openId)
    if (!latest) {
      const isTerminal =
        current.status === 'SUCCEEDED' ||
        current.status === 'FAILED' ||
        current.status === 'CANCELED'
      const currentTabSynced =
        (activeTab.value === 'pool' && hasCurrentListData.value) ||
        (activeTab.value === 'topology' && Boolean(topologyJobsQuery.data.value))
      if (!isTerminal && currentTabSynced) {
        void loadDetail(openId, true)
      }
      return
    }
    if (
      latest.status !== current.status ||
      latest.updatedAt !== current.updatedAt ||
      latest.eventCount !== current.eventCount
    ) {
      void loadDetail(openId, true)
    }
  },
)

function toggleDetail(job: AiJob): void {
  if (expandedJobId.value === job.id) {
    closeDetail()
    return
  }
  expandedJobId.value = job.id
  detailJob.value = job
  void loadDetail(job.id)
}

function retryDetail(job: AiJob): void {
  if (expandedJobId.value !== job.id) {
    return
  }
  void loadDetail(job.id)
}

function closeDetail(): void {
  detailToken += 1
  detailSilentTokenInFlight = null
  expandedJobId.value = null
  detailJob.value = null
  detailError.value = ''
  detailLoading.value = false
}

// ---------------------------------------------------------------------------
// 任务操作：取消 / 重试 / 人工接管 / 归档（发布编排已迁至项目「发布」台）
// ---------------------------------------------------------------------------
type JobAction = 'cancel' | 'retry' | 'takeover' | 'archive'

interface JobActionConfig {
  message: string
  title: string
  placeholder: string
  success: string
  fallbackError: string
}

const ACTION_CONFIG: Record<JobAction, JobActionConfig> = {
  cancel: {
    message: '取消后执行器会尽快停止该任务，已产生的变更需人工处理。',
    title: '取消 AI 任务',
    placeholder: '取消原因（可选，最多 500 字）',
    success: '已请求取消 AI 任务',
    fallbackError: '取消 AI 任务失败，请稍后重试',
  },
  retry: {
    message: '重试会基于当前需求内容重新预检并创建新的任务尝试，可填写给执行器的反馈。',
    title: '重试 AI 任务',
    placeholder: '重试反馈（可选，最多 500 字）',
    success: '已创建 AI 重试任务',
    fallbackError: '重试 AI 任务失败，请稍后重试',
  },
  takeover: {
    message: '人工接管后该 AI 任务将交由你继续处理，可填写接管原因。',
    title: '人工接管 AI 任务',
    placeholder: '接管原因（可选，最多 500 字）',
    success: '已人工接管 AI 任务',
    fallbackError: '人工接管失败，请稍后重试',
  },
  archive: {
    message: '归档后该历史异常任务将从任务池隐藏，不修改任务状态与执行历史，可取消归档恢复。',
    title: '归档历史异常任务',
    placeholder: '归档原因（可选，最多 500 字）',
    success: '已归档历史异常任务',
    fallbackError: '归档历史异常任务失败，请稍后重试',
  },
}

const actionPending = ref('')
const actionError = ref('')
const actionDialogOpen = ref(false)

// ---------------------------------------------------------------------------
// 人工指派 Agent 节点（STEADTRACK-44）
// ---------------------------------------------------------------------------
const assignDialogVisible = ref(false)
const assignTargetJob = ref<AiJob | null>(null)

function canAssignJob(job: AiJob): boolean {
  if (typeof job.canAssign === 'boolean') {
    return job.canAssign
  }
  return isAssignableJobStatus(job.status)
}

function openAssignDialog(job: AiJob): void {
  if (actionPending.value || !canAssignJob(job)) {
    return
  }
  actionError.value = ''
  assignTargetJob.value = job
  assignDialogVisible.value = true
  if (executorNodes.value.length === 0 && !globalQuery.isFetching.value) {
    void globalQuery.refetch()
  }
}

async function onNodeAssigned(result: AiJob): Promise<void> {
  const sourceJobId = assignTargetJob.value?.id ?? null
  const nodeName = result.targetNode || ''
  if (sourceJobId && result.id !== sourceJobId) {
    ElMessage.success(
      `已指派给节点 ${nodeName || '目标节点'} 并重新入队（新任务 #${result.id}）`,
    )
  } else {
    ElMessage.success(`已将任务 #${result.id} 指派给节点 ${nodeName || '目标节点'}`)
  }
  await queryClient.invalidateQueries({ queryKey: ['ai', 'all-jobs'] })
  if (expandedJobId.value && (expandedJobId.value === sourceJobId || expandedJobId.value === result.id)) {
    try {
      const fresh = await fetchAiJob(expandedJobId.value)
      if (expandedJobId.value === fresh.id) {
        detailJob.value = fresh
      }
    } catch {
      // 列表已刷新；详情保留现有内容，用户可手动重试。
    }
  }
}

function onAssignFeatureDisabled(): void {
  featureDisabledByAction.value = true
}

function actionAllowed(job: AiJob, action: JobAction): boolean {
  switch (action) {
    case 'cancel':
      return Boolean(job.canCancel)
    case 'retry':
      return Boolean(job.canRetry)
    case 'takeover':
      return Boolean(job.canTakeover)
    case 'archive':
      return job.status === 'FAILED' || job.status === 'CANCELED'
    default:
      return false
  }
}

function actionKey(job: AiJob, action: JobAction): string {
  return `${action}:${job.id}`
}

function isActionPending(job: AiJob, action: JobAction): boolean {
  return actionPending.value === actionKey(job, action)
}

async function promptOptionalReason(
  message: string,
  title: string,
  placeholder: string,
): Promise<{ value: string | null } | null> {
  actionDialogOpen.value = true
  try {
    const { value } = await ElMessageBox.prompt(message, title, {
      confirmButtonText: '确认',
      cancelButtonText: '返回',
      inputPlaceholder: placeholder,
      inputValidator: (input) => (input ?? '').trim().length <= 500 || '内容不能超过 500 字',
    })
    const trimmed = (value ?? '').trim()
    return { value: trimmed || null }
  } catch {
    return null
  } finally {
    actionDialogOpen.value = false
  }
}

// ---------------------------------------------------------------------------
// 重试对话框（可选反馈 + includeAbsoluteDocPaths）
// ---------------------------------------------------------------------------
const retryDialogVisible = ref(false)
const retryTargetJob = ref<AiJob | null>(null)
const retryFeedback = ref('')
const retryIncludeAbsoluteDocPaths = ref(false)
const retrySubmitting = ref(false)
const retryDialogError = ref('')

function openRetryDialog(job: AiJob): void {
  if (actionPending.value || retrySubmitting.value) {
    return
  }
  actionError.value = ''
  retryTargetJob.value = job
  retryFeedback.value = ''
  retryIncludeAbsoluteDocPaths.value = false
  retryDialogError.value = ''
  retryDialogVisible.value = true
  actionDialogOpen.value = true
}

function closeRetryDialog(): void {
  if (retrySubmitting.value) {
    return
  }
  retryDialogVisible.value = false
  retryTargetJob.value = null
  retryDialogError.value = ''
  actionDialogOpen.value = false
}

async function refreshAfterRetry(job: AiJob): Promise<void> {
  await Promise.all([
    queryClient.invalidateQueries({ queryKey: ['ai', 'all-jobs', 'list'] }),
    queryClient.invalidateQueries({ queryKey: ['ai', 'all-jobs', 'summary'] }),
    queryClient.invalidateQueries({ queryKey: aiKeys.globalConfig() }),
  ])
  if (expandedJobId.value === job.id) {
    try {
      const fresh = await fetchAiJob(job.id)
      if (expandedJobId.value === job.id) {
        detailJob.value = fresh
        detailError.value = ''
        detailSyncedAt.value = Date.now()
      }
    } catch {
      // 列表已刷新；详情保留现有内容，用户可手动重试。
    }
  }
}

async function confirmRetry(): Promise<void> {
  const job = retryTargetJob.value
  if (!job || retrySubmitting.value || actionPending.value) {
    return
  }
  const feedback = retryFeedback.value.trim()
  if (feedback.length > 500) {
    retryDialogError.value = '内容不能超过 500 字'
    return
  }
  retryDialogError.value = ''
  actionError.value = ''
  retrySubmitting.value = true
  actionPending.value = actionKey(job, 'retry')
  try {
    const payload: AiRetryPayload = {
      feedback: feedback || null,
      idempotencyKey: createAiIdempotencyKey('retry'),
    }
    if (retryIncludeAbsoluteDocPaths.value) {
      payload.includeAbsoluteDocPaths = true
    }
    await retryAiJob(job.id, payload)
    ElMessage.success(ACTION_CONFIG.retry.success)
    retryDialogVisible.value = false
    retryTargetJob.value = null
    actionDialogOpen.value = false
    await refreshAfterRetry(job)
  } catch (error) {
    if (isAiErrorCode(error, 7001)) {
      featureDisabledByAction.value = true
      retryDialogVisible.value = false
      retryTargetJob.value = null
      actionDialogOpen.value = false
      closeDetail()
      return
    }
    retryDialogError.value = resolveAiErrorMessage(error, ACTION_CONFIG.retry.fallbackError)
  } finally {
    retrySubmitting.value = false
    actionPending.value = ''
  }
}

async function runAction(job: AiJob, action: JobAction): Promise<void> {
  if (actionPending.value || !actionAllowed(job, action)) {
    return
  }
  if (action === 'retry') {
    openRetryDialog(job)
    return
  }
  const config = ACTION_CONFIG[action]
  const prompt = await promptOptionalReason(config.message, config.title, config.placeholder)
  if (!prompt) {
    return
  }
  actionError.value = ''
  actionPending.value = actionKey(job, action)
  try {
    if (action === 'cancel') {
      await cancelAiJob(job.id, prompt.value)
    } else if (action === 'takeover') {
      await takeoverAiJob(job.id, prompt.value)
    } else {
      await archiveAiJob(job.id, prompt.value)
    }
    ElMessage.success(config.success)
    await Promise.all([
      queryClient.invalidateQueries({ queryKey: ['ai', 'all-jobs', 'list'] }),
      queryClient.invalidateQueries({ queryKey: ['ai', 'all-jobs', 'summary'] }),
      queryClient.invalidateQueries({ queryKey: aiKeys.globalConfig() }),
    ])
    if (expandedJobId.value === job.id) {
      try {
        const fresh = await fetchAiJob(job.id)
        if (expandedJobId.value === job.id) {
          detailJob.value = fresh
          detailError.value = ''
          detailSyncedAt.value = Date.now()
        }
      } catch {
        // 列表已刷新；详情保留现有内容，用户可手动重试。
      }
    }
  } catch (error) {
    if (isAiErrorCode(error, 7001)) {
      featureDisabledByAction.value = true
      closeDetail()
      return
    }
    actionError.value = resolveAiErrorMessage(error, config.fallbackError)
  } finally {
    actionPending.value = ''
  }
}

// ---------------------------------------------------------------------------
// 心跳探活与任务池自动同步（STEADTRACK-46）
// ---------------------------------------------------------------------------
const isPoolTabActive = computed(() => activeTab.value === 'pool')
const isInteractionPaused = computed(() => actionDialogOpen.value || Boolean(actionPending.value))

const hasLiveJobs = computed(() =>
  hasLivePoolJobs({
    jobs: jobs.value,
    detailJob: detailJob.value,
    summary: summaryQuery.data.value ? summaryData.value : null,
    total: total.value,
    view: state.value.view,
    hasStatusFilter: Boolean(state.value.status),
  }),
)

const heartbeatIntervalSeconds = computed(
  () => globalConfig.value?.executorConfig?.heartbeatIntervalSeconds ?? null,
)

const pollIntervalMs = computed(() =>
  resolveAiPoolPollIntervalMs({
    autoRefreshEnabled: autoRefreshEnabled.value,
    isPoolTabActive: isPoolTabActive.value,
    isPageVisible: isPageVisible.value,
    featureDisabled: featureDisabled.value,
    interactionPaused: isInteractionPaused.value,
    hasLiveJobs: hasLiveJobs.value,
    heartbeatIntervalSeconds: heartbeatIntervalSeconds.value,
  }),
)

const isAutoSyncActive = computed(() => pollIntervalMs.value !== null)

const lastSyncedAtMs = computed(() =>
  Math.max(listQuery.dataUpdatedAt.value, summaryQuery.dataUpdatedAt.value, detailSyncedAt.value),
)

const lastSyncedTimeText = computed(() =>
  formatAiSyncTime(lastSyncedAtMs.value > 0 ? lastSyncedAtMs.value : null),
)

const syncStatusText = computed(() => {
  if (!autoRefreshEnabled.value) {
    return '自动同步已关闭'
  }
  if (isInteractionPaused.value) {
    return '操作中，暂缓同步'
  }
  if (!isPageVisible.value) {
    return '页面不可见，已暂停'
  }
  const interval = pollIntervalMs.value
  if (interval === null) {
    return '自动同步已暂停'
  }
  const seconds = Math.max(1, Math.round(interval / 1000))
  return hasLiveJobs.value ? `每 ${seconds} 秒自动同步` : `空闲每 ${seconds} 秒同步`
})

let pollTimer: ReturnType<typeof setTimeout> | null = null
let syncInFlight = false
let manualRefreshInFlight = false
let disposed = false

function clearPollTimer(): void {
  if (pollTimer !== null) {
    clearTimeout(pollTimer)
    pollTimer = null
  }
}

async function syncPoolData(options: { includeDetail?: boolean } = {}): Promise<void> {
  const tasks: Promise<unknown>[] = [listQuery.refetch(), summaryQuery.refetch()]
  const targetDetailId =
    options.includeDetail && isExpandedJobVisible() ? expandedJobId.value : null
  if (targetDetailId) {
    tasks.push(loadDetail(targetDetailId, true))
  }
  await Promise.all(tasks)
}

function scheduleNextPoll(): void {
  clearPollTimer()
  const interval = pollIntervalMs.value
  if (disposed || syncInFlight || manualRefreshInFlight || interval === null) {
    return
  }
  pollTimer = setTimeout(() => {
    void runScheduledSync()
  }, interval)
}

async function runScheduledSync(): Promise<void> {
  pollTimer = null
  if (disposed || pollIntervalMs.value === null) {
    return
  }
  if (syncInFlight || manualRefreshInFlight || poolRefreshing.value) {
    scheduleNextPoll()
    return
  }
  syncInFlight = true
  try {
    await syncPoolData({ includeDetail: true })
  } finally {
    syncInFlight = false
    scheduleNextPoll()
  }
}

watch(
  pollIntervalMs,
  (interval) => {
    if (interval === null) {
      clearPollTimer()
    } else {
      scheduleNextPoll()
    }
  },
  { immediate: true },
)

// 从其他子页签切回任务池且允许自动同步时，立即同步一次最新任务状态。
watch(isPoolTabActive, (active, prevActive) => {
  if (
    active &&
    prevActive === false &&
    pollIntervalMs.value !== null &&
    !syncInFlight &&
    !manualRefreshInFlight
  ) {
    clearPollTimer()
    if (poolRefreshing.value) {
      // 列表查询可能已由 enabled 自动发起；这里只补拉汇总，避免重复请求列表。
      void summaryQuery.refetch().finally(() => {
        if (!disposed && !syncInFlight && !manualRefreshInFlight) {
          scheduleNextPoll()
        }
      })
    } else {
      void runScheduledSync()
    }
  }
})

// 筛选条件、视图或分页变更后重置轮询倒计时，避免刚手动拉取完又紧接着触发定时轮询。
watch(listParams, () => {
  if (pollIntervalMs.value !== null) {
    scheduleNextPoll()
  }
})

onScopeDispose(() => {
  disposed = true
  clearPollTimer()
})
function goHome(): void {
  void router.push({ name: 'home' })
}

// ---------------------------------------------------------------------------
// 异常单提交 BUG 修复单与双向关联（STEADTRACK-73）
// ---------------------------------------------------------------------------
const bugDialogVisible = ref(false)
const bugDialogJob = ref<AiJob | null>(null)

function isAbnormalJob(job: AiJob): boolean {
  return job.status === 'FAILED' || job.status === 'WAITING_HUMAN'
}

function linkedBugsOf(job: AiJob | null | undefined): AiLinkedBug[] {
  return job?.linkedBugs ?? []
}

function primaryOpenBugOf(job: AiJob | null | undefined): AiLinkedBug | null {
  return linkedBugsOf(job).find((bug) => !bug.closed) ?? null
}

function openCreateBugDialog(job: AiJob): void {
  if (!isAbnormalJob(job)) {
    return
  }
  bugDialogJob.value = job
  bugDialogVisible.value = true
}

function openBugPeek(itemKey: string): void {
  const key = itemKey.trim()
  if (!key) {
    return
  }
  void router.replace({ query: { ...route.query, peek: key } })
}

async function onBugCreated(
  response: AiCreateBugFromJobResponse,
  mode: 'create' | 'link',
): Promise<void> {
  const bugKey = response.bug.itemKey
  const count = response.linkedJobIds.length
  const summaryText =
    mode === 'link'
      ? `已将 ${count} 条异常单追加关联至 ${bugKey}`
      : `已创建 ${bugKey} 并关联 ${count} 条异常单`
  ElMessage.success({
    duration: 6000,
    message: h('span', { class: 'ai-bug-toast' }, [
      h('span', null, `${summaryText} `),
      h(
        'button',
        {
          type: 'button',
          class: 'ai-bug-toast__link',
          style:
            'margin-left:6px;border:0;background:none;color:#2563eb;font-weight:600;cursor:pointer;text-decoration:underline;padding:0;',
          onClick: () => openBugPeek(bugKey),
        },
        `查看 ${bugKey}`,
      ),
    ]),
  })
  const invalidations: Array<Promise<unknown>> = [
    queryClient.invalidateQueries({ queryKey: ['ai', 'all-jobs'] }),
    queryClient.invalidateQueries({ queryKey: aiKeys.workItemLinkedAiJobs(bugKey) }),
  ]
  if (mode === 'create' && response.bug.projectKey) {
    invalidateItemSurfaces(queryClient, response.bug.projectKey, { itemKey: bugKey })
  }
  await Promise.all(invalidations)
  if (expandedJobId.value) {
    try {
      const fresh = await fetchAiJob(expandedJobId.value)
      if (expandedJobId.value === fresh.id) {
        detailJob.value = fresh
      }
    } catch {
      // 列表已刷新，抽屉详情保留现状。
    }
  }
}
</script>

<template>
  <section class="ai-v3-page" data-test="ai-pool-page">
    <!-- 页头 -->
    <header class="ai-head">
      <div class="ai-head__main">
        <h1 class="ai-head__title">AI 自动化</h1>
        <p class="ai-head__sub">
          实时执行拓扑、任务池运维治理、执行器集群与调度策略管理；任务范围按当前账号权限过滤。
        </p>
      </div>
      <div class="ai-head__actions">
        <span
          v-if="lastUpdatedText && !featureDisabled"
          class="ai-sync-time"
          data-test="ai-last-updated"
        >
          <span
            class="ai-sync-time__dot"
            :class="{ 'is-paused': !autoRefreshActive }"
            aria-hidden="true"
          />
          {{
            autoRefreshActive
              ? `自动刷新 · 更新于 ${lastUpdatedText}`
              : `更新于 ${lastUpdatedText}`
          }}
        </span>
        <div
          v-if="isPoolTabActive && !featureDisabled"
          class="pool-sync-bar"
          data-test="ai-pool-sync-bar"
        >
          <span
            class="pool-sync-status"
            :class="{ 'is-active': isAutoSyncActive }"
            data-test="ai-pool-sync-status"
            :data-interval-ms="pollIntervalMs ?? ''"
          >
            <span class="pool-sync-status__dot" aria-hidden="true" />
            <span>{{ syncStatusText }}</span>
          </span>
          <span
            v-if="lastSyncedTimeText"
            class="pool-sync-time"
            data-test="ai-pool-last-synced"
          >
            最近同步 {{ lastSyncedTimeText }}
          </span>
          <label class="pool-sync-toggle" data-test="ai-pool-auto-refresh-toggle">
            <input
              v-model="autoRefreshEnabled"
              type="checkbox"
              data-test="ai-pool-auto-refresh-checkbox"
            />
            <span>自动刷新</span>
          </label>
        </div>
        <button
          type="button"
          class="v3-btn"
          data-test="ai-back-home"
          @click="goHome"
        >
          ← 工作台 Dashboard
        </button>
        <button
          type="button"
          class="v3-btn is-pri"
          data-test="ai-connect-executor"
          @click="setActiveTab('agents')"
        >
          + 接入执行器
        </button>
        <el-button
          :loading="poolRefreshing"
          data-test="ai-pool-refresh"
          @click="refreshPool"
        >
          刷新
        </el-button>
      </div>
    </header>

    <!-- 6 分段胶囊导航 -->
    <div class="ai-tabs-row">
      <SegmentedControl
        :model-value="activeTab"
        :options="subtabOptions"
        aria-label="AI 自动化视图"
        list-data-test="ai-subtab-list"
        @update:model-value="onSubtabChange"
      />
    </div>

    <!-- 1. 执行拓扑（默认） -->
    <AiTopologyPanel
      v-if="activeTab === 'topology'"
      :config="globalConfig"
      :jobs="topologyJobs"
      :loading="topologyLoading"
      :error="topologyError"
      :feature-disabled="featureDisabled || globalFeatureDisabled"
      @retry="refreshPool"
      @open-agents="setActiveTab('agents')"
      @open-queued="setPoolPill('queued')"
      @select-job="toggleDetail"
      @jobs-changed="onTopologyJobsChanged"
    />

    <!-- 2. 任务池 -->
    <section
      v-if="activeTab === 'pool'"
      class="pool-section"
      data-test="ai-subtab-panel-pool"
    >
      <div
        v-if="featureDisabled"
        class="v3-card state-block"
        data-test="ai-pool-feature-disabled"
      >
        <el-alert
          type="info"
          show-icon
          :closable="false"
          title="AI 自动化功能未启用"
          description="后端功能开关 STEADTRACK_AI_ENABLED 当前为关闭状态（默认关闭）。如需启用，请联系管理员配置环境变量并重启服务。"
        />
      </div>

      <template v-else>
        <!-- 活跃 / 归档胶囊条 -->
        <div class="pool-bar" data-test="ai-pool-summary">
          <div class="pills" role="tablist" aria-label="任务视图">
            <button
              type="button"
              role="tab"
              class="v3-pill"
              :class="{ 'is-active': activePill === 'active' }"
              :aria-selected="activePill === 'active'"
              data-test="ai-pool-tab-ALL"
              @click="setPoolPill('active')"
            >
              当前活跃
              <b data-test="ai-pool-count-ALL">{{ activeSummaryCount }}</b>
            </button>
            <button
              type="button"
              role="tab"
              class="v3-pill"
              :class="{ 'is-active': activePill === 'failed' }"
              :aria-selected="activePill === 'failed'"
              data-test="ai-pool-tab-EXCEPTION"
              @click="setPoolPill('failed')"
            >
              失败 · 阻塞
              <b data-test="ai-pool-count-EXCEPTION">{{ countFor('EXCEPTION') }}</b>
            </button>
            <button
              type="button"
              role="tab"
              class="v3-pill"
              :class="{ 'is-active': activePill === 'running' }"
              :aria-selected="activePill === 'running'"
              data-test="ai-pool-tab-PROCESSING"
              @click="setPoolPill('running')"
            >
              执行中
              <b data-test="ai-pool-count-PROCESSING">{{ countFor('PROCESSING') }}</b>
            </button>
            <button
              type="button"
              role="tab"
              class="v3-pill"
              :class="{ 'is-active': activePill === 'queued' }"
              :aria-selected="activePill === 'queued'"
              data-test="ai-pool-tab-PENDING"
              @click="setPoolPill('queued')"
            >
              排队中
              <b data-test="ai-pool-count-PENDING">{{ countFor('PENDING') }}</b>
            </button>
            <span class="pill-sep" aria-hidden="true" />
            <button
              type="button"
              role="tab"
              class="v3-pill is-arch"
              :class="{ 'is-active': activePill === 'done' }"
              :aria-selected="activePill === 'done'"
              data-test="ai-pool-tab-COMPLETED"
              @click="setPoolPill('done')"
            >
              历史归档
              <b data-test="ai-pool-count-COMPLETED">{{ countFor('COMPLETED') }}</b>
            </button>
          </div>
          <span v-if="poolRefreshing" class="pool-refreshing" data-test="ai-pool-refreshing">
            刷新中…
          </span>
        </div>

        <!-- 筛选条 -->
        <div class="pool-filters" data-test="ai-pool-filters">
          <div class="v3-search">
            <span class="i-carbon-search v3-search__icon" aria-hidden="true" />
            <input
              type="search"
              :value="qDraft"
              placeholder="搜索工作项 Key / 标题 / 项目…"
              data-test="ai-pool-filter-keyword"
              @input="onKeywordInput"
              @keyup.enter="applyKeyword"
            />
          </div>

          <el-select
            class="v3-select v3-select--project"
            :model-value="state.projectKey"
            filterable
            clearable
            value-on-clear=""
            placeholder="全部项目"
            no-match-text="无匹配项"
            aria-label="项目筛选"
            data-test="ai-pool-filter-project"
            @change="onProjectChange"
          >
            <el-option
              v-for="option in projectOptions"
              :key="option.key"
              :label="option.label"
              :value="option.key"
            />
          </el-select>

          <el-select
            class="v3-select v3-select--status"
            :model-value="state.status"
            filterable
            clearable
            value-on-clear=""
            placeholder="全部状态"
            no-match-text="无匹配项"
            aria-label="状态筛选"
            data-test="ai-pool-filter-status"
            @change="onStatusChange"
          >
            <el-option
              v-for="option in AI_POOL_STATUS_OPTIONS"
              :key="option.value"
              :label="option.label"
              :value="option.value"
            />
          </el-select>

          <el-popover
            placement="bottom-start"
            width="min(420px, calc(100vw - 24px))"
            trigger="click"
          >
            <template #reference>
              <el-button
                class="pool-more-btn"
                :class="{ 'is-active': secondaryFilterCount > 0 }"
                data-test="ai-pool-filter-more"
              >
                <span class="i-carbon-filter pool-more-btn__icon" aria-hidden="true" />
                更多筛选
                <span
                  v-if="secondaryFilterCount > 0"
                  class="pool-more-btn__badge"
                  data-test="ai-pool-filter-more-count"
                >
                  {{ secondaryFilterCount }}
                </span>
              </el-button>
            </template>

            <div class="pool-more-filters" data-test="ai-pool-more-filters">
              <div class="pool-more-filters__head">
                <span class="pool-more-filters__title">更多筛选</span>
                <el-button
                  v-if="secondaryFilterCount > 0"
                  size="small"
                  text
                  data-test="ai-pool-more-clear"
                  @click="clearSecondaryFilters"
                >
                  清空
                </el-button>
              </div>
              <div class="pool-more-filters__grid">
                <div class="pool-more-field">
                  <span class="pool-more-field__label">工作项类型</span>
                  <el-select
                    class="pool-more-field__select"
                    :model-value="state.itemType"
                    :teleported="false"
                    filterable
                    clearable
                    value-on-clear=""
                    placeholder="全部类型"
                    no-match-text="无匹配项"
                    aria-label="类型筛选"
                    data-test="ai-pool-filter-item-type"
                    @change="onItemTypeChange"
                  >
                    <el-option
                      v-for="option in AI_POOL_ITEM_TYPE_OPTIONS"
                      :key="option.value"
                      :label="option.label"
                      :value="option.value"
                    />
                  </el-select>
                </div>

                <div class="pool-more-field">
                  <span class="pool-more-field__label">执行阶段</span>
                  <el-select
                    class="pool-more-field__select"
                    :model-value="state.stage"
                    :teleported="false"
                    filterable
                    clearable
                    value-on-clear=""
                    placeholder="全部阶段"
                    no-match-text="无匹配项"
                    aria-label="阶段筛选"
                    data-test="ai-pool-filter-stage"
                    @change="onStageChange"
                  >
                    <el-option
                      v-for="option in AI_POOL_STAGE_OPTIONS"
                      :key="option.value"
                      :label="option.label"
                      :value="option.value"
                    />
                  </el-select>
                </div>
              </div>
            </div>
          </el-popover>

          <el-button
            type="primary"
            plain
            data-test="ai-pool-filter-submit"
            @click="applyKeyword"
          >
            搜索
          </el-button>
          <el-button
            v-if="hasActiveFilters"
            text
            data-test="ai-pool-filter-reset"
            @click="resetFilters"
          >
            重置筛选
          </el-button>
        </div>

        <div
          v-if="secondaryFilterChips.length > 0"
          class="pool-active-chips"
          data-test="ai-pool-active-chips"
        >
          <span class="pool-active-chips__label">已收起筛选：</span>
          <span
            v-for="chip in secondaryFilterChips"
            :key="chip.key"
            class="pool-chip"
            :data-test="chip.key === 'itemType' ? 'ai-pool-chip-item-type' : 'ai-pool-chip-stage'"
          >
            <span>{{ chip.label }}：{{ chip.value }}</span>
            <button
              type="button"
              class="pool-chip__close"
              :aria-label="`移除${chip.label}筛选`"
              :data-test="chip.key === 'itemType' ? 'ai-pool-chip-close-item-type' : 'ai-pool-chip-close-stage'"
              @click="removeSecondaryChip(chip.key)"
            >
              ×
            </button>
          </span>
        </div>

        <div
          v-if="summaryErrorMessage && !featureDisabled"
          class="inline-state"
          data-test="ai-pool-summary-error"
        >
          <el-alert type="error" show-icon :closable="false" :title="summaryErrorMessage" />
          <el-button size="small" data-test="ai-pool-summary-retry" @click="retrySummary">
            重试汇总
          </el-button>
        </div>

        <div v-if="actionError" class="inline-state" data-test="ai-pool-action-error">
          <el-alert type="error" show-icon :closable="false" :title="actionError" />
        </div>

        <div class="v3-card pool-card">
          <div v-if="isInitialLoading" class="state-block" data-test="ai-pool-loading">
            <el-skeleton :rows="5" animated />
          </div>

          <div v-else-if="showFullError" class="state-block" data-test="ai-pool-load-error">
            <el-alert type="error" show-icon :closable="false" :title="listErrorMessage" />
            <span
              v-if="listErrorMeta?.code || listErrorMeta?.traceId"
              class="error-rid"
            >
              <template v-if="listErrorMeta.code">错误码 {{ listErrorMeta.code }}</template>
              <template v-if="listErrorMeta.code && listErrorMeta.traceId"> · </template>
              <template v-if="listErrorMeta.traceId">请求 ID {{ listErrorMeta.traceId }}</template>
            </span>
            <el-button size="small" data-test="ai-pool-retry" @click="retryList">
              重新加载
            </el-button>
          </div>

          <template v-else>
            <div v-if="showInlineError" class="inline-state" data-test="ai-pool-list-error">
              <el-alert type="error" show-icon :closable="false" :title="listErrorMessage" />
              <el-button size="small" data-test="ai-pool-list-retry" @click="retryList">
                重试
              </el-button>
            </div>

            <div v-if="isEmpty" class="pool-empty" data-test="ai-pool-empty">
              <el-empty description="暂无匹配的 AI 任务" :image-size="80" />
              <div
                v-if="activePill === 'active' && summaryData.completed > 0"
                class="archive-hint"
              >
                已自动收起 {{ summaryData.completed }} 条已完成任务 ·
                <button type="button" @click="setPoolPill('done')">查看历史归档 →</button>
              </div>
            </div>

            <ul v-else class="job-list" data-test="ai-pool-list">
              <li
                v-for="job in jobs"
                :key="job.id"
                class="jrow"
                :class="{
                  'is-accent-err': job.status === 'FAILED',
                  'is-accent-warn': job.status === 'WAITING_APPROVAL' || job.status === 'WAITING_HUMAN',
                }"
                data-test="ai-pool-job-row"
                :data-job-id="job.id"
                @click="toggleDetail(job)"
              >
                <!-- 状态图标 -->
                <div class="jrow__ico" :class="rowIconTone(job)">
                  <span :class="rowIconClass(job)" />
                </div>

                <!-- 标题与元信息 -->
                <div class="jrow__main">
                  <div class="jrow__title-line">
                    <RouterLink
                      class="jrow__link"
                      :to="itemLink(job)"
                      data-test="ai-job-item-link"
                      @click.stop
                    >
                      <span class="jrow__key" data-test="ai-job-item-key">{{ job.itemKey }}</span>
                      <span class="jrow__title" data-test="ai-job-item-title">
                        {{ job.itemTitle || '（未命名）' }}
                      </span>
                    </RouterLink>
                    <span class="jrow__id">#{{ job.id }}</span>
                    <RouterLink
                      v-if="jointReleaseBadgeForJob(job)"
                      :to="jointReleaseBadgeForJob(job)!.to"
                      class="joint-release-badge"
                      :class="{ 'is-legacy': jointReleaseBadgeForJob(job)!.isLegacyArchive }"
                      data-test="ai-job-joint-release-badge"
                      :data-release-id="jointReleaseBadgeForJob(job)!.id ?? ''"
                      :data-release-key="jointReleaseBadgeForJob(job)!.key"
                      @click.stop
                    >
                      {{ jointReleaseBadgeForJob(job)!.label }}
                    </RouterLink>
                    <button
                      v-for="bug in linkedBugsOf(job)"
                      :key="bug.itemKey"
                      type="button"
                      class="bug-link-badge"
                      :class="{ 'is-closed': bug.closed }"
                      data-test="ai-job-linked-bug"
                      :data-bug-key="bug.itemKey"
                      @click.stop="openBugPeek(bug.itemKey)"
                    >
                      已提 BUG：{{ bug.itemKey }}
                      <span v-if="bug.stateName" class="bug-link-badge__state">
                        · {{ bug.stateName }}
                      </span>
                    </button>
                  </div>
                  <div class="jrow__meta">
                    <span data-test="ai-job-item-type">{{ itemTypeText(job.itemType) }}</span>
                    <span>·</span>
                    <span data-test="ai-job-project">{{ projectText(job) }}</span>
                    <span>·</span>
                    <span data-test="ai-job-trigger-mode" :data-trigger-mode="job.triggerMode">
                      {{ triggerModeText(job.triggerMode) }}
                      <span
                        v-if="job.triggerMode === 'SCHEDULED'"
                        data-test="ai-job-config-source"
                        :data-config-source="job.configSource ?? ''"
                      >
                        （{{ configSourceText(job.configSource) }}）
                      </span>
                    </span>
                    <span>·</span>
                    <span data-test="ai-job-attempt">
                      第 {{ job.attempt }} 次尝试 · 重试 {{ job.retryCount }} 次
                    </span>
                  </div>
                  <div class="jrow__submeta">
                    <span data-test="ai-job-created-at">创建 {{ formatAiDateTime(job.createdAt) }}</span>
                    <span>·</span>
                    <span data-test="ai-job-started-at">开始 {{ formatAiDateTime(job.startedAt) }}</span>
                    <span>·</span>
                    <span data-test="ai-job-target-node">指定节点：{{ job.targetNode || '—' }}</span>
                    <span>·</span>
                    <span class="jrow__event" data-test="ai-job-event-summary">
                      {{ latestEventText(job) }}
                    </span>
                  </div>
                  <el-alert
                    v-if="job.errorMessage"
                    class="jrow__error"
                    type="error"
                    show-icon
                    :closable="false"
                    :title="job.errorMessage"
                    data-test="ai-job-error"
                    @click.stop
                  />
                </div>

                <!-- 流水线进度条（对齐 CODING → TESTING → ACCEPTANCE，历史 RELEASE 只读兼容） -->
                <div class="jrow__stage">
                  <div class="jrow__stage-top">
                    <el-tag
                      size="small"
                      :type="aiJobStatusTone(job.status)"
                      :disable-transitions="true"
                      data-test="ai-job-status"
                      :data-status="job.status"
                    >
                      {{ aiJobStatusText(job.status) }}
                    </el-tag>
                    <span class="jrow__stage-lbl" data-test="ai-job-stage">
                      {{ stageText(job) }}
                    </span>
                  </div>
                  <div
                    class="pipe-segs"
                    aria-hidden="true"
                    data-test="ai-job-pipe-segs"
                    :data-total-steps="poolPipelineProgress(job).totalSteps"
                  >
                    <i
                      v-for="(segState, idx) in poolPipelineProgress(job).segments"
                      :key="idx"
                      :class="`is-${segState}`"
                    />
                  </div>
                </div>

                <!-- 执行器胶囊 -->
                <div class="jrow__exec" data-test="ai-job-executor">
                  <span v-if="job.leaseOwner" class="exec-chip">
                    <span class="exec-chip__dot" aria-hidden="true" />
                    {{ job.leaseOwner }}
                  </span>
                  <span v-else class="muted">—</span>
                </div>

                <!-- 耗时 -->
                <div class="jrow__elapsed" data-test="ai-job-elapsed">
                  {{ formatJobElapsed(job) }}
                </div>

                <!-- 行内操作 -->
                <div class="jrow__actions" @click.stop>
                  <RouterLink
                    v-if="showReleaseConsoleEntry(job)"
                    class="release-console-link"
                    :to="projectReleaseTargetLink(job)"
                    data-test="ai-job-release-console"
                  >
                    前往项目发布台
                  </RouterLink>
                  <el-button
                    v-if="canAssignJob(job)"
                    size="small"
                    type="primary"
                    plain
                    :disabled="Boolean(actionPending)"
                    data-test="ai-job-assign"
                    @click="openAssignDialog(job)"
                  >
                    指派节点
                  </el-button>
                  <el-button
                    v-if="job.canRetry"
                    size="small"
                    :disabled="Boolean(actionPending)"
                    :loading="isActionPending(job, 'retry')"
                    data-test="ai-job-retry"
                    @click="runAction(job, 'retry')"
                  >
                    重试
                  </el-button>
                  <el-button
                    v-if="job.canTakeover"
                    size="small"
                    :disabled="Boolean(actionPending)"
                    :loading="isActionPending(job, 'takeover')"
                    data-test="ai-job-takeover"
                    @click="runAction(job, 'takeover')"
                  >
                    人工接管
                  </el-button>
                  <template v-if="isAbnormalJob(job)">
                    <el-button
                      v-if="primaryOpenBugOf(job)"
                      size="small"
                      type="warning"
                      plain
                      data-test="ai-job-view-bug"
                      @click="openBugPeek(primaryOpenBugOf(job)!.itemKey)"
                    >
                      查看修复单 {{ primaryOpenBugOf(job)!.itemKey }}
                    </el-button>
                    <el-button
                      size="small"
                      :type="primaryOpenBugOf(job) ? undefined : 'warning'"
                      :plain="!primaryOpenBugOf(job)"
                      data-test="ai-job-create-bug"
                      @click="openCreateBugDialog(job)"
                    >
                      {{ primaryOpenBugOf(job) ? '追加 / 新建 BUG' : '提交 BUG 修复单' }}
                    </el-button>
                  </template>
                  <el-button
                    v-if="job.status === 'FAILED' || job.status === 'CANCELED'"
                    size="small"
                    :disabled="Boolean(actionPending)"
                    :loading="isActionPending(job, 'archive')"
                    data-test="ai-job-archive"
                    @click="runAction(job, 'archive')"
                  >
                    归档
                  </el-button>
                  <el-button
                    v-if="job.canCancel"
                    size="small"
                    type="danger"
                    plain
                    :disabled="Boolean(actionPending)"
                    :loading="isActionPending(job, 'cancel')"
                    data-test="ai-job-cancel"
                    @click="runAction(job, 'cancel')"
                  >
                    取消任务
                  </el-button>
                  <el-button
                    size="small"
                    text
                    data-test="ai-job-view-events"
                    @click="toggleDetail(job)"
                  >
                    {{ expandedJobId === job.id ? '收起时间线' : '时间线' }}
                  </el-button>
                </div>
              </li>
            </ul>

            <div
              v-if="activePill === 'active' && !isEmpty && summaryData.completed > 0"
              class="archive-hint"
            >
              已自动收起 {{ summaryData.completed }} 条已完成任务 ·
              <button type="button" @click="setPoolPill('done')">查看历史归档 →</button>
            </div>

          </template>

          <div
            v-if="!showFullError && paginationTotal > 0"
            class="pool-foot"
            data-test="ai-pool-pagination"
          >
            <span class="pool-foot__total">共 {{ paginationTotal }} 条</span>
            <el-pagination
              :current-page="state.page"
              :page-size="state.size"
              background
              layout="sizes, prev, pager, next"
              :total="paginationTotal"
              :page-sizes="[...AI_POOL_PAGE_SIZES]"
              @current-change="onPageChange"
              @size-change="onSizeChange"
            />
          </div>
        </div>
      </template>
    </section>

    <!-- 3. Agent 池 -->
    <div v-if="activeTab === 'agents'" data-test="ai-subtab-panel-agents">
      <AiAgentPoolPanel
        :config="globalConfig"
        :loading="globalLoading"
        :load-error="globalLoadError"
        :feature-disabled="globalFeatureDisabled"
        @retry="retryGlobal"
        @changed="onAgentNodeChanged"
      />
    </div>

    <!-- 4. 定时概览 -->
    <div v-if="activeTab === 'cron'" data-test="ai-subtab-panel-cron">
      <AiProjectCronOverview
        :settings="projectCronSettings"
        :baseline-cron="globalConfig?.cronExpression ?? ''"
      />
    </div>

    <!-- 5. 调度与执行 -->
    <div v-if="activeTab === 'dispatch'" data-test="ai-subtab-panel-dispatch">
      <AiDispatchConfigPanel
        :config="globalConfig"
        :loading="globalLoading"
        :load-error="globalLoadError"
        :feature-disabled="globalFeatureDisabled"
        @retry="retryGlobal"
        @saved="onGlobalSaved"
        @open-agents="setActiveTab('agents')"
      />
    </div>

    <!-- 6. 全局配置 -->
    <div v-if="activeTab === 'global'" data-test="ai-subtab-panel-global">
      <AiGlobalConfigPanel
        :config="globalConfig"
        :loading="globalLoading"
        :load-error="globalLoadError"
        :feature-disabled="globalFeatureDisabled"
        @retry="retryGlobal"
        @saved="onGlobalSaved"
      />
    </div>

    <!-- 时间线抽屉（右侧滑出 / 移动端底部弹出） -->
    <div
      v-if="expandedJobId && detailJob"
      class="drawer-mask"
      aria-hidden="true"
      @click="closeDetail"
    />
    <aside
      v-if="expandedJobId && detailJob"
      class="v3-drawer"
      role="dialog"
      aria-label="任务执行时间线"
      data-test="ai-job-detail"
    >
      <header class="drawer-head">
        <div>
          <div class="drawer-key">{{ detailJob.itemKey }} · 任务 #{{ detailJob.id }}</div>
          <h2 class="drawer-title">{{ detailJob.itemTitle || '（未命名）' }}</h2>
        </div>
        <button
          type="button"
          class="v3-btn is-sm"
          aria-label="关闭抽屉"
          @click="closeDetail"
        >
          ✕
        </button>
      </header>
      <div class="drawer-body">
        <div class="drawer-badges">
          <el-tag
            size="small"
            :type="aiJobStatusTone(detailJob.status)"
            :disable-transitions="true"
          >
            {{ aiJobStatusText(detailJob.status) }}
          </el-tag>
          <span class="drawer-tag">{{ stageText(detailJob) }}</span>
          <span class="drawer-tag">{{ triggerModeText(detailJob.triggerMode) }}</span>
        </div>

        <div class="drawer-kv">
          <div><span>所属项目</span><span>{{ projectText(detailJob) }}</span></div>
          <div><span>执行器</span><span class="mono">{{ detailJob.leaseOwner || '—' }}</span></div>
          <div><span>累计耗时</span><span>{{ formatJobElapsed(detailJob) }}</span></div>
          <div><span>尝试 / 重试</span><span>第 {{ detailJob.attempt }} 次 · 重试 {{ detailJob.retryCount }} 次</span></div>
          <div>
            <span>联合发布</span>
            <span class="drawer-release-links">
              <RouterLink
                v-if="jointReleaseBadgeForJob(detailJob)"
                :to="jointReleaseBadgeForJob(detailJob)!.to"
                class="joint-release-badge"
                :class="{ 'is-legacy': jointReleaseBadgeForJob(detailJob)!.isLegacyArchive }"
                data-test="ai-detail-joint-release-badge"
              >
                {{ jointReleaseBadgeForJob(detailJob)!.label }}
              </RouterLink>
              <RouterLink
                v-if="
                  !jointReleaseBadgeForJob(detailJob) ||
                    jointReleaseBadgeForJob(detailJob)!.isLegacyArchive ||
                    !jointReleaseBadgeForJob(detailJob)!.id
                "
                :to="projectReleaseTargetLink(detailJob)"
                class="release-console-link"
                data-test="ai-detail-release-console"
              >
                前往项目发布台 →
              </RouterLink>
            </span>
          </div>
        </div>

        <!-- 关联 BUG 修复单卡片 -->
        <section
          v-if="isAbnormalJob(detailJob) || linkedBugsOf(detailJob).length > 0"
          class="drawer-bug-card"
          data-test="ai-detail-bug-card"
        >
          <div class="drawer-bug-card__head">
            <span class="drawer-bug-card__title">关联 BUG 修复单</span>
            <el-button
              v-if="isAbnormalJob(detailJob)"
              size="small"
              type="warning"
              plain
              data-test="ai-detail-create-bug"
              @click="openCreateBugDialog(detailJob)"
            >
              {{ primaryOpenBugOf(detailJob) ? '追加 / 新建 BUG' : '提交 BUG 修复单' }}
            </el-button>
          </div>
          <div v-if="linkedBugsOf(detailJob).length === 0" class="drawer-bug-card__empty">
            暂未关联 BUG 修复单，可一键提单并归并同项目相似错误。
          </div>
          <ul v-else class="drawer-bug-list">
            <li
              v-for="bug in linkedBugsOf(detailJob)"
              :key="bug.itemKey"
              class="drawer-bug-item"
              data-test="ai-detail-linked-bug"
            >
              <button
                type="button"
                class="drawer-bug-item__btn"
                @click="openBugPeek(bug.itemKey)"
              >
                <span class="mono drawer-bug-item__key">{{ bug.itemKey }}</span>
                <span class="drawer-bug-item__title">{{ bug.title }}</span>
              </button>
              <el-tag
                size="small"
                :type="bug.closed ? 'success' : 'warning'"
                :disable-transitions="true"
              >
                {{ bug.stateName || (bug.closed ? '已完成' : '处理中') }}
              </el-tag>
            </li>
          </ul>
        </section>

        <div v-if="detailError" class="inline-state" data-test="ai-job-detail-error">
          <el-alert type="error" show-icon :closable="false" :title="detailError" />
          <el-button size="small" data-test="ai-job-detail-retry" @click="retryDetail(detailJob)">
            重试
          </el-button>
        </div>

        <AiJobTimeline :job="detailJob" :loading="detailLoading" />
      </div>
      <footer class="drawer-foot">
        <button type="button" class="v3-btn" @click="closeDetail">收起</button>
        <el-button
          v-if="isAbnormalJob(detailJob) && primaryOpenBugOf(detailJob)"
          size="small"
          type="warning"
          plain
          data-test="ai-detail-view-bug"
          @click="openBugPeek(primaryOpenBugOf(detailJob)!.itemKey)"
        >
          查看修复单 {{ primaryOpenBugOf(detailJob)!.itemKey }}
        </el-button>
        <el-button
          v-else-if="isAbnormalJob(detailJob)"
          size="small"
          type="warning"
          plain
          data-test="ai-detail-foot-create-bug"
          @click="openCreateBugDialog(detailJob)"
        >
          提交 BUG 修复单
        </el-button>
        <el-button
          v-if="detailJob.canRetry"
          size="small"
          :disabled="Boolean(actionPending)"
          :loading="isActionPending(detailJob, 'retry')"
          @click="runAction(detailJob, 'retry')"
        >
          重试任务
        </el-button>
        <el-button
          v-if="detailJob.status === 'FAILED' || detailJob.status === 'CANCELED'"
          size="small"
          :disabled="Boolean(actionPending)"
          :loading="isActionPending(detailJob, 'archive')"
          data-test="ai-detail-archive"
          @click="runAction(detailJob, 'archive')"
        >
          归档
        </el-button>
      </footer>
    </aside>

    <!-- 一键提交 BUG 修复单与相似错误归并弹窗 -->
    <AiCreateBugDialog
      v-model="bugDialogVisible"
      :job="bugDialogJob"
      @created="onBugCreated"
      @peek-bug="openBugPeek"
    />

    <AiAssignNodeDialog
      v-model="assignDialogVisible"
      :job="assignTargetJob"
      :nodes="executorNodes"
      :loading-nodes="globalLoading"
      @assigned="onNodeAssigned"
      @feature-disabled="onAssignFeatureDisabled"
    />

    <!-- 重试弹窗：可选反馈与「补充文档绝对路径」 -->
    <div
      v-if="retryDialogVisible"
      class="retry-modal"
      data-test="ai-retry-dialog"
    >
      <div class="retry-modal__mask" aria-hidden="true" @click="closeRetryDialog" />
      <div
        class="retry-modal__panel"
        role="dialog"
        aria-label="重试 AI 任务"
        :data-job-id="retryTargetJob?.id ?? ''"
      >
        <div class="retry-modal__title">
          重试 AI 任务{{ retryTargetJob ? ` #${retryTargetJob.id}` : '' }}
        </div>
        <div class="retry-modal__desc">{{ ACTION_CONFIG.retry.message }}</div>
        <label class="retry-modal__field">
          <span>重试反馈（可选，最多 500 字）</span>
          <textarea
            v-model="retryFeedback"
            rows="4"
            maxlength="500"
            :disabled="retrySubmitting"
            placeholder="重试反馈（可选，最多 500 字）"
            data-test="ai-retry-feedback"
          />
        </label>
        <label class="retry-modal__check">
          <input
            v-model="retryIncludeAbsoluteDocPaths"
            type="checkbox"
            :disabled="retrySubmitting"
            data-test="ai-retry-include-abs-paths"
          />
          <span>
            补充文档绝对路径（includeAbsoluteDocPaths）：下一轮 prompt 在文档引用处追加完整绝对路径
          </span>
        </label>
        <div v-if="retryDialogError" class="retry-modal__error" data-test="ai-retry-error">
          {{ retryDialogError }}
        </div>
        <div class="retry-modal__actions">
          <el-button
            size="small"
            :disabled="retrySubmitting"
            data-test="ai-retry-cancel"
            @click="closeRetryDialog"
          >
            取消
          </el-button>
          <el-button
            size="small"
            type="primary"
            :loading="retrySubmitting"
            data-test="ai-retry-confirm"
            @click="confirmRetry"
          >
            确认重试
          </el-button>
        </div>
      </div>
    </div>
  </section>
</template>

<style scoped>
.ai-v3-page {
  display: flex;
  flex-direction: column;
  gap: 16px;
  max-width: var(--page-max);
  margin: 0 auto;
  padding-bottom: 56px;
}

.retry-modal {
  position: fixed;
  inset: 0;
  z-index: 2200;
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 16px;
}

.retry-modal__mask {
  position: absolute;
  inset: 0;
  background: rgba(15, 23, 42, 0.45);
}

.retry-modal__panel {
  position: relative;
  display: flex;
  flex-direction: column;
  gap: 10px;
  width: min(520px, 100%);
  padding: 18px 20px;
  background: var(--v3-surface, var(--n-0));
  border-radius: 12px;
  box-shadow: 0 18px 48px rgba(15, 23, 42, 0.25);
}

.retry-modal__title {
  font-size: 14px;
  font-weight: 650;
  color: var(--n-800);
}

.retry-modal__desc {
  font-size: 12px;
  line-height: 18px;
  color: var(--n-600);
}

.retry-modal__field {
  display: flex;
  flex-direction: column;
  gap: 4px;
  font-size: 12px;
  color: var(--n-700);
}

.retry-modal__field textarea {
  width: 100%;
  padding: 8px 10px;
  font-family: inherit;
  font-size: 12px;
  line-height: 18px;
  color: var(--n-800);
  background: var(--n-0);
  border: 1px solid var(--n-200);
  border-radius: 6px;
  resize: vertical;
}

.retry-modal__check {
  display: flex;
  align-items: flex-start;
  gap: 8px;
  padding: 8px 10px;
  font-size: 12px;
  line-height: 18px;
  color: var(--n-700);
  background: var(--n-50);
  border: 1px solid var(--n-200);
  border-radius: 6px;
  cursor: pointer;
}

.retry-modal__check input {
  margin-top: 2px;
}

.retry-modal__error {
  font-size: 12px;
  color: var(--danger-text);
}

.retry-modal__actions {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
}

.v3-card {
  background: var(--v3-surface);
  border-radius: var(--v3-r-card);
  box-shadow: 0 0 0 1px var(--v3-line);
}

.ai-head__actions {
  flex-wrap: wrap;
  justify-content: flex-end;
}

.pool-sync-bar {
  display: inline-flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px 10px;
  padding: 4px 10px;
  font-size: 11.5px;
  color: var(--n-600);
  background: var(--n-50);
  border: 1px solid var(--n-200);
  border-radius: var(--r-md);
}

.pool-sync-status {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  white-space: nowrap;
}

.pool-sync-status__dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: var(--n-400);
}

.pool-sync-status.is-active .pool-sync-status__dot {
  background: var(--el-color-success, #22c55e);
}

.pool-sync-time {
  color: var(--n-500);
  font-variant-numeric: tabular-nums;
  white-space: nowrap;
}

.pool-sync-toggle {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  color: var(--n-700);
  cursor: pointer;
  user-select: none;
  white-space: nowrap;
}

.pool-sync-toggle input {
  margin: 0;
  cursor: pointer;
}

/* 共享 .v3-btn 定义已统一收口至 src/styles/main.css */

/* ---------- 页头 ---------- */
.ai-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 16px;
  flex-wrap: wrap;
}

.ai-head__main {
  min-width: 0;
  flex: 1;
}

.ai-head__title {
  display: flex;
  align-items: center;
  gap: 10px;
  font-size: 24px;
  font-weight: 700;
  line-height: 1.25;
  letter-spacing: -0.02em;
  color: var(--v3-ink);
}

.ai-head__title::before {
  content: '';
  flex: none;
  width: 8px;
  height: 8px;
  border-radius: 50%;
  background: var(--v3-brand);
}

.ai-head__sub {
  margin-top: 4px;
  font-size: 13px;
  color: var(--v3-ink-3);
}

.ai-head__actions {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.ai-sync-time {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 0 10px;
  height: 28px;
  border-radius: 99px;
  background: rgba(var(--v3-rgb), 0.045);
  color: var(--v3-ink-3);
  font-size: 12px;
  font-variant-numeric: tabular-nums;
  white-space: nowrap;
}

.ai-sync-time__dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: var(--v3-ok);
  flex-shrink: 0;
}

.ai-sync-time__dot.is-paused {
  background: var(--v3-ink-3);
}

.ai-tabs-row {
  overflow-x: auto;
  padding-bottom: 2px;
}

/* ---------- 任务池胶囊 & 筛选 ---------- */
.pool-section {
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.pool-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}

.pills {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.v3-pill {
  height: 34px;
  padding: 0 13px;
  border-radius: 99px;
  border: 0;
  background: var(--v3-surface);
  box-shadow: 0 0 0 1px var(--v3-line);
  color: var(--v3-ink-2);
  font-size: 13px;
  font-weight: 560;
  cursor: pointer;
  display: inline-flex;
  align-items: center;
  gap: 8px;
  transition: background 0.15s ease, color 0.15s ease;
}

.v3-pill:hover {
  box-shadow: 0 0 0 1px var(--v3-line-2);
  color: var(--v3-ink);
}

.v3-pill b {
  font-size: 12px;
  background: rgba(var(--v3-rgb), 0.07);
  padding: 0 7px;
  border-radius: 99px;
  line-height: 18px;
  font-variant-numeric: tabular-nums;
}

.v3-pill.is-active {
  background: var(--v3-ink);
  color: var(--v3-bg);
  box-shadow: none;
}

.v3-pill.is-active b {
  background: var(--v3-pill-active-badge-bg);
  color: inherit;
}

.v3-pill.is-arch {
  background: transparent;
  box-shadow: none;
  color: var(--v3-ink-3);
}

.v3-pill.is-arch.is-active {
  background: var(--v3-surface);
  color: var(--v3-ink);
  box-shadow: 0 0 0 1px var(--v3-line-2);
}

.pill-sep {
  width: 1px;
  height: 20px;
  background: var(--v3-line-2);
  margin: 0 4px;
}

.pool-refreshing {
  font-size: 12px;
  color: var(--v3-ink-3);
}

.pool-filters {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.pool-filters :deep(.el-button + .el-button) {
  margin-left: 0;
}

.v3-search {
  position: relative;
  flex: 0 1 240px;
  min-width: 190px;
  width: 240px;
}

.v3-search__icon {
  position: absolute;
  left: 12px;
  top: 50%;
  transform: translateY(-50%);
  color: var(--v3-ink-3);
  font-size: 14px;
  pointer-events: none;
}

.v3-search input {
  width: 100%;
  height: var(--ctrl-h);
  padding: 0 12px 0 34px;
  border: 0;
  border-radius: var(--r-md);
  background: var(--v3-surface);
  color: var(--v3-ink);
  box-shadow: 0 0 0 1px var(--el-border-color) inset;
  outline: none;
  font-size: var(--fs-13);
  transition: box-shadow 0.15s ease;
}

.v3-search input:hover {
  box-shadow: 0 0 0 1px var(--el-border-color-hover, var(--v3-line-2)) inset;
}

.v3-search input:focus,
.v3-search input:focus-visible {
  box-shadow:
    0 0 0 1px var(--focus-border) inset,
    var(--focus-ring);
}

.v3-select {
  --el-select-width: 132px;
  width: var(--el-select-width);
  flex: 0 0 auto;
}

.v3-select--project {
  --el-select-width: 180px;
}

.v3-select--status {
  --el-select-width: 132px;
}

.v3-select :deep(.el-select__wrapper) {
  height: var(--ctrl-h);
  min-height: var(--ctrl-h);
}

.pool-more-btn__icon {
  font-size: 13px;
  margin-right: 4px;
}

.pool-more-btn.is-active {
  color: var(--v3-brand-ink);
  background: var(--v3-brand-soft);
  border-color: color-mix(in srgb, var(--v3-brand) 36%, transparent);
}

.pool-more-btn__badge {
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
  color: #fff;
  background: var(--v3-brand);
  border-radius: var(--r-full);
  font-variant-numeric: tabular-nums;
}

.pool-more-filters {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.pool-more-filters__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.pool-more-filters__title {
  font-size: 12.5px;
  font-weight: 600;
  color: var(--v3-ink);
}

.pool-more-filters__grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 12px;
}

.pool-more-field {
  display: flex;
  flex-direction: column;
  gap: 5px;
  min-width: 0;
}

.pool-more-field__label {
  font-size: 12px;
  line-height: 16px;
  color: var(--v3-ink-3);
}

.pool-more-field__select {
  width: 100%;
  min-width: 0;
}

.pool-more-field__select :deep(.el-select__wrapper) {
  height: var(--ctrl-h);
  min-height: var(--ctrl-h);
}

.pool-active-chips {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
  margin-top: -4px;
}

.pool-active-chips__label {
  font-size: 12px;
  color: var(--v3-ink-3);
}

.pool-chip {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  height: 24px;
  padding: 0 4px 0 8px;
  font-size: 12px;
  color: var(--v3-brand-ink);
  background: var(--v3-brand-soft);
  border: 1px solid color-mix(in srgb, var(--v3-brand) 22%, transparent);
  border-radius: var(--r-sm);
}

.pool-chip__close {
  display: inline-grid;
  place-items: center;
  width: 16px;
  height: 16px;
  border: 0;
  border-radius: 4px;
  background: transparent;
  color: inherit;
  cursor: pointer;
  font-size: 13px;
  line-height: 1;
  opacity: 0.72;
}

.pool-chip__close:hover {
  opacity: 1;
  background: color-mix(in srgb, var(--v3-brand) 14%, transparent);
}

@media (max-width: 640px) {
  .pool-more-filters__grid {
    grid-template-columns: minmax(0, 1fr);
  }
}

/* ---------- 任务列表 ---------- */
.pool-card {
  padding: 8px;
  min-width: 0;
}

.state-block {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 10px;
  padding: 20px 14px;
}

.inline-state {
  display: flex;
  align-items: center;
  gap: 10px;
  margin: 4px 0;
}

.inline-state :deep(.el-alert) {
  flex: 1;
}

.error-rid {
  font-family: var(--font-mono);
  font-size: 12px;
  color: var(--v3-ink-3);
  background: rgba(var(--v3-rgb), 0.06);
  padding: 2px 10px;
  border-radius: 99px;
}

.pool-empty {
  padding: 24px 12px;
  text-align: center;
}

.job-list {
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.jrow {
  display: grid;
  grid-template-columns: 34px minmax(0, 2.2fr) 170px 150px 92px minmax(140px, auto);
  gap: 14px;
  align-items: center;
  padding: 13px 14px;
  border-radius: 12px;
  position: relative;
  cursor: pointer;
  transition: background 0.12s ease;
}

.jrow:hover {
  background: var(--v3-surface-2);
}

.jrow.is-accent-err::before,
.jrow.is-accent-warn::before {
  content: '';
  position: absolute;
  left: 0;
  top: 14px;
  bottom: 14px;
  width: 3px;
  border-radius: 3px;
}

.jrow.is-accent-err::before {
  background: var(--v3-err);
}

.jrow.is-accent-warn::before {
  background: var(--v3-warn);
}

.jrow__ico {
  width: 34px;
  height: 34px;
  border-radius: 11px;
  display: grid;
  place-items: center;
  font-size: 16px;
  flex-shrink: 0;
}

.jrow__ico.is-run {
  background: var(--v3-brand-soft);
  color: var(--v3-brand);
}

.jrow__ico.is-queue {
  background: var(--v3-info-soft);
  color: var(--v3-info);
}

.jrow__ico.is-warn {
  background: var(--v3-warn-soft);
  color: var(--v3-warn);
}

.jrow__ico.is-err {
  background: var(--v3-err-soft);
  color: var(--v3-err);
}

.jrow__ico.is-ok {
  background: var(--v3-ok-soft);
  color: var(--v3-ok);
}

.jrow__main {
  min-width: 0;
}

.jrow__title-line {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
}

.jrow__link {
  display: inline-flex;
  align-items: baseline;
  gap: 7px;
  min-width: 0;
  text-decoration: none;
}

.jrow__key {
  font-family: var(--font-mono);
  font-size: 12px;
  font-weight: 600;
  color: var(--v3-brand-ink);
  flex-shrink: 0;
}

.jrow__title {
  font-size: 13px;
  font-weight: 600;
  color: var(--v3-ink);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.jrow__link:hover .jrow__title {
  text-decoration: underline;
}

.jrow__id {
  font-family: var(--font-mono);
  font-size: 11px;
  color: var(--v3-ink-3);
  flex-shrink: 0;
}

.bug-link-badge {
  display: inline-flex;
  align-items: center;
  gap: 2px;
  padding: 1px 8px;
  border-radius: 99px;
  border: 1px solid var(--warning-bd, rgba(217, 119, 6, 0.35));
  background: var(--warning-bg, rgba(245, 158, 11, 0.12));
  color: var(--warning-text, #b45309);
  font-size: 11px;
  font-weight: 600;
  cursor: pointer;
  flex-shrink: 0;
  transition: filter 0.12s ease;
}

.bug-link-badge:hover {
  filter: brightness(0.95);
}

.bug-link-badge.is-closed {
  border-color: var(--success-bd, rgba(16, 185, 129, 0.35));
  background: var(--success-bg, rgba(16, 185, 129, 0.1));
  color: var(--success-text, #047857);
}

.bug-link-badge__state {
  font-weight: 500;
  opacity: 0.9;
}

.drawer-bug-card {
  background: var(--v3-surface-2);
  border-radius: 12px;
  padding: 12px 14px;
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.drawer-bug-card__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
}

.drawer-bug-card__title {
  font-size: 12.5px;
  font-weight: 650;
  color: var(--v3-ink);
}

.drawer-bug-card__empty {
  font-size: 12px;
  color: var(--v3-ink-3);
}

.drawer-bug-list {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.drawer-bug-item {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 6px 8px;
  border-radius: 8px;
  background: var(--v3-surface);
  box-shadow: 0 0 0 1px var(--v3-line);
}

.drawer-bug-item__btn {
  display: inline-flex;
  align-items: baseline;
  gap: 6px;
  min-width: 0;
  border: 0;
  background: none;
  padding: 0;
  cursor: pointer;
  text-align: left;
  flex: 1;
}

.drawer-bug-item__btn:hover .drawer-bug-item__title {
  text-decoration: underline;
}

.drawer-bug-item__key {
  font-size: 11.5px;
  font-weight: 600;
  color: var(--v3-brand-ink);
  flex-shrink: 0;
}

.drawer-bug-item__title {
  font-size: 12px;
  color: var(--v3-ink);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.jrow__meta,
.jrow__submeta {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 4px 6px;
  margin-top: 3px;
  font-size: 12px;
  color: var(--v3-ink-3);
}

.jrow__event {
  max-width: 340px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.jrow__error {
  margin-top: 8px;
}

.jrow__stage {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.jrow__stage-top {
  display: flex;
  align-items: center;
  gap: 6px;
}

.jrow__stage-lbl {
  font-size: 12px;
  font-weight: 560;
  color: var(--v3-ink-2);
  white-space: nowrap;
}

.pipe-segs {
  display: flex;
  gap: 3px;
}

.pipe-segs i {
  width: 24px;
  height: 4px;
  border-radius: 3px;
  background: rgba(var(--v3-rgb), 0.1);
}

.pipe-segs i.is-done {
  background: var(--v3-ok);
}

.pipe-segs i.is-current {
  background: var(--v3-brand);
}

.pipe-segs i.is-error {
  background: var(--v3-err);
}

.jrow__exec {
  min-width: 0;
}

.exec-chip {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  max-width: 100%;
  padding: 3px 10px;
  border-radius: 99px;
  background: rgba(var(--v3-rgb), 0.055);
  font-family: var(--font-mono);
  font-size: 12px;
  color: var(--v3-ink-2);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.exec-chip__dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: var(--v3-ok);
  flex-shrink: 0;
}

.jrow__elapsed {
  font-family: var(--font-mono);
  font-size: 12px;
  color: var(--v3-ink-3);
  white-space: nowrap;
}

.jrow__actions {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  gap: 6px 8px;
  flex-wrap: wrap;
}

.jrow__actions :deep(.el-button + .el-button) {
  margin-left: 0;
}

.archive-hint {
  display: flex;
  justify-content: center;
  gap: 8px;
  padding: 12px 10px;
  font-size: 13px;
  color: var(--v3-ink-3);
}

.archive-hint button {
  border: 0;
  background: none;
  color: var(--v3-brand-ink);
  font-weight: 650;
  cursor: pointer;
  padding: 0;
}

.archive-hint button:hover {
  text-decoration: underline;
}

.pool-foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 12px 14px 6px;
  border-top: 1px solid var(--v3-line);
}

.pool-foot__total {
  font-size: 12px;
  color: var(--v3-ink-3);
}

/* ---------- 时间线抽屉 ---------- */
.drawer-mask {
  position: fixed;
  inset: 0;
  background: rgba(18, 14, 34, 0.42);
  backdrop-filter: blur(3px);
  z-index: 60;
}

.v3-drawer {
  position: fixed;
  top: 12px;
  right: 12px;
  bottom: 12px;
  width: 520px;
  max-width: calc(100vw - 24px);
  background: var(--v3-surface);
  border-radius: 20px;
  box-shadow: var(--v3-sh-3), 0 0 0 1px var(--v3-line);
  display: flex;
  flex-direction: column;
  z-index: 70;
}

.drawer-head {
  padding: 18px 20px 12px;
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
  border-bottom: 1px solid var(--v3-line);
}

.drawer-key {
  font-family: var(--font-mono);
  font-size: 12px;
  color: var(--v3-brand-ink);
}

.drawer-title {
  margin-top: 3px;
  font-size: 16px;
  font-weight: 650;
  color: var(--v3-ink);
}

.drawer-body {
  flex: 1;
  overflow-y: auto;
  padding: 16px 20px;
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.drawer-badges {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
}

.drawer-tag {
  display: inline-flex;
  align-items: center;
  padding: 2px 9px;
  border-radius: 99px;
  font-size: 12px;
  background: rgba(var(--v3-rgb), 0.06);
  color: var(--v3-ink-2);
}

.drawer-kv {
  background: var(--v3-surface-2);
  border-radius: 12px;
  padding: 12px 14px;
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.drawer-kv > div {
  display: flex;
  justify-content: space-between;
  gap: 12px;
  font-size: 13px;
}

.drawer-kv span:first-child {
  color: var(--v3-ink-3);
}

.drawer-foot {
  padding: 12px 20px;
  display: flex;
  justify-content: flex-end;
  gap: 8px;
  border-top: 1px solid var(--v3-line);
}

@media (max-width: 1180px) {
  .jrow {
    grid-template-columns: 34px minmax(0, 1fr) auto;
    gap: 10px 12px;
  }

  .jrow__main {
    grid-column: 2 / 4;
  }

  .jrow__stage {
    grid-column: 2 / 4;
  }

  .jrow__actions {
    grid-column: 2 / 4;
    justify-content: flex-start;
    margin-top: 2px;
  }

  .jrow__exec,
  .jrow__elapsed {
    display: none;
  }
}

@media (max-width: 760px) {
  .ai-head {
    flex-direction: column;
    align-items: flex-start;
  }

  .ai-head__title {
    font-size: 24px;
  }

  .ai-head__actions {
    width: 100%;
  }

  .pills {
    flex-wrap: nowrap;
    overflow-x: auto;
    padding-bottom: 4px;
  }

  .v3-pill {
    flex-shrink: 0;
  }

  .v3-search {
    flex: 1 0 100%;
    width: 100%;
  }

  .v3-select,
  .v3-select--project,
  .v3-select--status {
    --el-select-width: auto;
    flex: 1 1 calc(50% - 4px);
    min-width: 136px;
    width: auto;
  }

  .jrow__submeta {
    display: none;
  }

  .v3-drawer {
    top: auto;
    left: 0;
    right: 0;
    bottom: 0;
    width: 100%;
    max-width: 100%;
    max-height: 86vh;
    border-radius: 20px 20px 0 0;
  }
}

.joint-release-badge {
  display: inline-flex;
  align-items: center;
  border: 1px solid rgba(64, 158, 255, 0.38);
  background: rgba(64, 158, 255, 0.1);
  color: #2563eb;
  border-radius: 999px;
  padding: 2px 8px;
  font-size: 11px;
  font-weight: 600;
  line-height: 1.5;
  text-decoration: none;
  white-space: nowrap;
}

.joint-release-badge:hover {
  background: rgba(64, 158, 255, 0.18);
}

.joint-release-badge.is-legacy {
  border-color: var(--n-300, #d6d0c4);
  background: var(--n-100, #efece6);
  color: var(--n-600, #544e44);
}

.release-console-link {
  font-size: 12px;
  font-weight: 500;
  color: var(--v3-brand-ink, #4536b8);
  text-decoration: none;
  white-space: nowrap;
}

.release-console-link:hover {
  text-decoration: underline;
}

.drawer-release-links {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
</style>
