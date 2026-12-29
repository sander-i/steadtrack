<script setup lang="ts">
import { computed, h, ref, watch } from 'vue'
import { RouterLink, useRouter } from 'vue-router'
import { keepPreviousData, useMutation, useQuery, useQueryClient } from '@tanstack/vue-query'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  aiStageLabel,
  approveAiRelease,
  createAiIdempotencyKey,
  fetchAiJobSummary,
  fetchGlobalAiConfig,
  listAllAiJobs,
  retryAiJob,
  type AiJob,
} from '@/api/ai'
import { listMyActivity } from '@/api/activity'
import { invalidateItemSurfaces } from '@/api/invalidation'
import { fetchMyWorkSummary, listMyWorkItems } from '@/api/me'
import { listProjects, listStates } from '@/api/projects'
import { qk } from '@/api/queryKeys'
import type { StateCategory } from '@/api/types'
import { patchWorkItem, type WorkItemResponse } from '@/api/workitems'
import SegmentedControl, { type SegmentOption } from '@/components/ui/SegmentedControl.vue'
import SparklineChart from '@/components/ui/SparklineChart.vue'
import { activityActionLabel } from '@/features/activity/activityFormat'
import {
  TIME_RANGE_OPTIONS,
  buildAttentionJobs,
  buildProjectShare,
  buildRealtimeFeed,
  buildSuccessRateMetrics,
  buildThroughputBuckets,
  buildTodayProgress,
  extractErrorMeta,
  filterJobsByRange,
  projectColorFor,
  type TimeRangeKey,
} from '@/features/ai/aiDashboardMetrics'
import { isAiErrorCode, resolveAiErrorMessage } from '@/features/ai/aiFormat'
import { normalizeAiJobSummary } from '@/features/ai/aiPoolQuery'
import { aiKeys } from '@/features/ai/aiQueryKeys'
import { formatRelativeTime } from '@/features/notification/notificationFormat'
import ItemPriorityTag from '@/features/workitem/components/ItemPriorityTag.vue'
import ItemStateTag from '@/features/workitem/components/ItemStateTag.vue'
import ItemTypeTag from '@/features/workitem/components/ItemTypeTag.vue'
import {
  formatDateOnly,
  initialOf,
  isItemOverdue,
  overdueDays,
} from '@/features/workitem/itemFormat'
import QuickCreateDialog from '@/features/workitem/QuickCreateDialog.vue'
import { usePeek } from '@/features/workitem/usePeek'
import { useAuthStore } from '@/stores/auth'

/**
 * 工作台（STEADTRACK-59 v3.0）：
 * - 双标签架构：Dashboard（业务概览 + 今日待办精选 + AI 待处理） / 我的待办（完整筛选清单）；
 * - 复用现有 `/api/v1/me/*`、`/api/v1/projects`、`/api/v1/ai-jobs*`、`/api/v1/ai-config/global` 聚合展示；
 * - AI 功能关闭（7001 / featureEnabled=false）时优雅降级，隐藏 AI 专属卡片并重排栅格。
 */
const auth = useAuthStore()
const router = useRouter()
const queryClient = useQueryClient()
const { openPeek } = usePeek()

type HomeTab = 'dashboard' | 'todo'
type FeedTab = 'project' | 'ai'

const homeTab = ref<HomeTab>('dashboard')
const timeRange = ref<TimeRangeKey>('today')
const feedTab = ref<FeedTab>('project')
const createOpen = ref(false)

// ---------------------------------------------------------------------------
// 个人待办与项目协作数据
// ---------------------------------------------------------------------------
const summaryQuery = useQuery({
  queryKey: qk.meSummary(),
  queryFn: fetchMyWorkSummary,
})

const TODO_PAGE_SIZE = 20
const todoPage = ref(1)
const todoSearch = ref('')
const todoProjectFilter = ref('')
const todoPriorityFilter = ref<WorkItemResponse['priority'] | ''>('')
const todoShowDone = ref(false)

const todoStateCategories = computed<StateCategory[]>(() =>
  todoShowDone.value ? ['todo', 'doing', 'done'] : ['todo', 'doing'],
)

/** Dashboard 今日待办精选：始终拉取未完成前 20 条，不受「我的待办」筛选影响。 */
const focusTodoQuery = useQuery({
  queryKey: qk.meWork({
    stateCategory: ['todo', 'doing'],
    sort: 'dueDate,asc',
    page: 1,
    size: 20,
  }),
  queryFn: () =>
    listMyWorkItems({
      stateCategory: ['todo', 'doing'],
      sort: 'dueDate,asc',
      page: 1,
      size: 20,
    }),
  placeholderData: keepPreviousData,
})

/** 「我的待办」页签列表查询。 */
const todoListQuery = useQuery({
  queryKey: computed(() =>
    qk.meWork({
      stateCategory: todoStateCategories.value,
      project: todoProjectFilter.value || undefined,
      q: todoSearch.value.trim() || undefined,
      sort: 'dueDate,asc',
      page: todoPage.value,
      size: TODO_PAGE_SIZE,
    }),
  ),
  queryFn: () =>
    listMyWorkItems({
      stateCategory: todoStateCategories.value,
      project: todoProjectFilter.value || undefined,
      q: todoSearch.value.trim() || undefined,
      sort: 'dueDate,asc',
      page: todoPage.value,
      size: TODO_PAGE_SIZE,
    }),
  placeholderData: keepPreviousData,
})

watch([todoProjectFilter, todoSearch, todoShowDone], () => {
  todoPage.value = 1
})

const recentProjectsQuery = useQuery({
  queryKey: computed(() => qk.projects({ status: 'ACTIVE', page: 1, size: 6 })),
  queryFn: () => listProjects({ status: 'ACTIVE', page: 1, size: 6 }),
})

const activityQuery = useQuery({
  queryKey: qk.meActivity(),
  queryFn: () => listMyActivity(10),
})

// ---------------------------------------------------------------------------
// AI 聚合数据（7001 / featureEnabled=false 时静默降级，不报错）
// ---------------------------------------------------------------------------
const aiJobsQuery = useQuery({
  queryKey: aiKeys.allJobs('home-dashboard-sample'),
  queryFn: () => listAllAiJobs({ view: 'ALL', page: 1, size: 100 }),
  retry: false,
})

const aiSummaryQuery = useQuery({
  queryKey: aiKeys.jobSummary('home-dashboard'),
  queryFn: () => fetchAiJobSummary({}),
  retry: false,
})

const aiGlobalQuery = useQuery({
  queryKey: aiKeys.globalConfig(),
  queryFn: fetchGlobalAiConfig,
  retry: false,
})

const aiFeatureDisabledByAction = ref(false)
const aiFeatureDisabled = computed(
  () =>
    aiFeatureDisabledByAction.value ||
    aiGlobalQuery.data.value?.featureEnabled === false ||
    isAiErrorCode(aiJobsQuery.error.value, 7001) ||
    isAiErrorCode(aiSummaryQuery.error.value, 7001) ||
    isAiErrorCode(aiGlobalQuery.error.value, 7001),
)

watch(aiFeatureDisabled, (disabled) => {
  if (disabled && feedTab.value === 'ai') {
    feedTab.value = 'project'
  }
})

// ---------------------------------------------------------------------------
// 页头与分段导航
// ---------------------------------------------------------------------------
const todayKey = computed(() =>
  new Intl.DateTimeFormat('en-CA', {
    timeZone: 'Asia/Shanghai',
    year: 'numeric',
    month: '2-digit',
    day: '2-digit',
  }).format(new Date()),
)

const tomorrowKey = computed(() =>
  new Intl.DateTimeFormat('en-CA', {
    timeZone: 'Asia/Shanghai',
    year: 'numeric',
    month: '2-digit',
    day: '2-digit',
  }).format(new Date(Date.now() + 86_400_000)),
)

const dateLabel = computed(() => {
  const now = new Date()
  const week = ['日', '一', '二', '三', '四', '五', '六'][now.getDay()]
  return `${now.getFullYear()} 年 ${now.getMonth() + 1} 月 ${now.getDate()} 日 · 星期${week}`
})

const greeting = computed(() => {
  const hour = new Date().getHours()
  if (hour < 6) return '夜深了'
  if (hour < 11) return '早上好'
  if (hour < 14) return '中午好'
  if (hour < 18) return '下午好'
  return '晚上好'
})

const userName = computed(() => auth.user?.displayName ?? '你好')
const summary = computed(() => summaryQuery.data.value ?? { pending: 0, overdue: 0, dueToday: 0 })

const homeTabOptions = computed<SegmentOption[]>(() => [
  {
    value: 'dashboard',
    label: 'Dashboard',
    icon: 'i-carbon-dashboard',
    dataTest: 'home-tab-dashboard',
  },
  {
    value: 'todo',
    label: '我的待办',
    icon: 'i-carbon-task',
    badge: summary.value.pending,
    badgeTone: summary.value.overdue > 0 ? 'warn' : 'default',
    dataTest: 'home-tab-todo',
  },
])

const timeRangeOptions = computed<SegmentOption[]>(() =>
  TIME_RANGE_OPTIONS.map((item) => ({
    value: item.value,
    label: item.label,
    dataTest: `home-range-${item.value}`,
  })),
)

const activeRangeUnit = computed(
  () => TIME_RANGE_OPTIONS.find((item) => item.value === timeRange.value)?.unit ?? '今日 · 每 2 小时',
)

// ---------------------------------------------------------------------------
// AI 聚合指标
// ---------------------------------------------------------------------------
const aiJobs = computed<AiJob[]>(() => aiJobsQuery.data.value?.list ?? [])
const aiSummary = computed(() => normalizeAiJobSummary(aiSummaryQuery.data.value))
const aiNodes = computed(() => aiGlobalQuery.data.value?.executorNodes ?? [])
const onlineNodeCount = computed(() => aiNodes.value.filter((node) => node.online).length)
const runningJobCount = computed(
  () => aiJobs.value.filter((job) => job.status === 'RUNNING').length,
)

const rangeJobs = computed(() => filterJobsByRange(aiJobs.value, timeRange.value))
const throughputBuckets = computed(() => buildThroughputBuckets(aiJobs.value, timeRange.value))
const throughputSpark = computed(() => throughputBuckets.value.map((bucket) => bucket.total))
const hasThroughputData = computed(() =>
  throughputBuckets.value.some((bucket) => bucket.done > 0 || bucket.failed > 0),
)

const successMetrics = computed(() => buildSuccessRateMetrics(throughputBuckets.value))
const attentionJobs = computed(() => buildAttentionJobs(aiJobs.value))
const attentionCount = computed(() =>
  Math.max(attentionJobs.value.length, aiSummary.value.exception),
)
const todayProgress = computed(() => buildTodayProgress(aiJobs.value))
const projectShares = computed(() => buildProjectShare(rangeJobs.value.length > 0 ? rangeJobs.value : aiJobs.value))
const realtimeFeed = computed(() => buildRealtimeFeed(aiJobs.value, 6))

/** 堆叠柱状图几何数据。 */
const chartGeometry = computed(() => {
  const buckets = throughputBuckets.value
  const W = 720
  const H = 220
  const L = 34
  const B = 26
  const T = 12
  const maxVal = Math.max(...buckets.map((b) => b.done + b.failed), 2)
  const ceiling = Math.max(4, Math.ceil(maxVal * 1.2))
  const ch = H - B - T
  const bw = buckets.length > 0 ? (W - L) / buckets.length : 1
  const yOf = (v: number): number => T + ch - (v / ceiling) * ch

  const gridLines = [0, 1, 2, 3, 4].map((step) => {
    const val = Math.round((ceiling / 4) * step)
    return { val, y: yOf(val) }
  })

  const bars = buckets.map((bucket, idx) => {
    const x = L + idx * bw + bw * 0.2
    const w = Math.max(4, bw * 0.6)
    const doneH = (bucket.done / ceiling) * ch
    const failH = (bucket.failed / ceiling) * ch
    return {
      key: bucket.key,
      label: bucket.label,
      done: bucket.done,
      failed: bucket.failed,
      x,
      w,
      doneY: yOf(bucket.done),
      doneH,
      failY: yOf(bucket.done) - failH - (bucket.done > 0 && bucket.failed > 0 ? 2 : 0),
      failH,
      rx: Math.min(5, w / 2),
      labelX: x + w / 2,
    }
  })

  return { W, H, L, gridLines, bars }
})

/** 环形图路径。 */
const donutArcs = computed(() => {
  const radius = 48
  const circumference = 2 * Math.PI * radius
  let offset = 0
  return projectShares.value.map((slice) => {
    const segLen = (slice.percent / 100) * circumference
    const arc = {
      ...slice,
      dasharray: `${Math.max(0, segLen - 3)} ${Math.max(0, circumference - segLen + 3)}`,
      dashoffset: -offset,
    }
    offset += segLen
    return arc
  })
})

// ---------------------------------------------------------------------------
// 待办筛选、分组与勾选完成（4.5s 撤销提示）
// ---------------------------------------------------------------------------
const focusTodos = computed<WorkItemResponse[]>(() => {
  const list = focusTodoQuery.data.value?.list ?? []
  const urgent = list.filter(
    (item) => isItemOverdue(item) || item.dueDate === todayKey.value,
  )
  return (urgent.length > 0 ? urgent : list).slice(0, 4)
})

const todoItems = computed<WorkItemResponse[]>(() => {
  const raw = todoListQuery.data.value?.list ?? []
  if (!todoPriorityFilter.value) {
    return raw
  }
  return raw.filter((item) => item.priority === todoPriorityFilter.value)
})

const todoTotal = computed(() => todoListQuery.data.value?.total ?? 0)
const todoRangeStart = computed(() =>
  todoTotal.value === 0 ? 0 : (todoPage.value - 1) * TODO_PAGE_SIZE + 1,
)
const todoRangeEnd = computed(() => Math.min(todoPage.value * TODO_PAGE_SIZE, todoTotal.value))

watch(todoTotal, (total) => {
  const maxPage = Math.max(1, Math.ceil(total / TODO_PAGE_SIZE))
  if (todoPage.value > maxPage) {
    todoPage.value = maxPage
  }
})

const todoGroups = computed(() => {
  const overdue: WorkItemResponse[] = []
  const today: WorkItemResponse[] = []
  const upcoming: WorkItemResponse[] = []
  const done: WorkItemResponse[] = []
  for (const item of todoItems.value) {
    if (item.stateCategory === 'done') {
      done.push(item)
    } else if (isItemOverdue(item)) {
      overdue.push(item)
    } else if (item.dueDate === todayKey.value) {
      today.push(item)
    } else {
      upcoming.push(item)
    }
  }
  return [
    { key: 'overdue', label: '已逾期', danger: true, items: overdue },
    { key: 'today', label: '今天', danger: false, items: today },
    { key: 'upcoming', label: '接下来', danger: false, items: upcoming },
    { key: 'done', label: '已完成', danger: false, items: done },
  ].filter((group) => group.items.length > 0)
})

const recentProjects = computed(() => (recentProjectsQuery.data.value?.list ?? []).slice(0, 4))

const projectFilterOptions = computed(() =>
  (recentProjectsQuery.data.value?.list ?? []).map((project) => ({
    key: project.key,
    name: project.name,
  })),
)

const isInitialLoading = computed(
  () => summaryQuery.isPending.value && focusTodoQuery.isPending.value && !focusTodoQuery.data.value,
)

const mainLoadError = computed(() => {
  if (focusTodoQuery.isError.value && !focusTodoQuery.data.value) {
    return extractErrorMeta(focusTodoQuery.error.value, '加载工作台待办数据失败')
  }
  if (summaryQuery.isError.value && !summaryQuery.data.value) {
    return extractErrorMeta(summaryQuery.error.value, '加载工作台统计失败')
  }
  return null
})

function retryHomeLoad(): void {
  void Promise.all([
    summaryQuery.refetch(),
    focusTodoQuery.refetch(),
    todoListQuery.refetch(),
    recentProjectsQuery.refetch(),
    activityQuery.refetch(),
    aiJobsQuery.refetch(),
    aiSummaryQuery.refetch(),
    aiGlobalQuery.refetch(),
  ])
}

function dueLabel(item: WorkItemResponse): string {
  if (!item.dueDate) {
    return '无截止'
  }
  if (item.stateCategory === 'done') {
    return formatDateOnly(item.dueDate)
  }
  if (isItemOverdue(item)) {
    return `逾期 ${overdueDays(item)} 天`
  }
  if (item.dueDate === todayKey.value) {
    return '今天'
  }
  if (item.dueDate === tomorrowKey.value) {
    return '明天'
  }
  return formatDateOnly(item.dueDate)
}

function projectPercent(itemCount?: number | null, done?: number | null): number {
  if (!itemCount || itemCount <= 0) {
    return 0
  }
  return Math.round(((done ?? 0) / itemCount) * 100)
}

const completing = ref<Set<string>>(new Set())

const completeMutation = useMutation({
  mutationFn: async (item: WorkItemResponse) => {
    const states = await queryClient.fetchQuery({
      queryKey: qk.states(item.projectKey),
      queryFn: () => listStates(item.projectKey),
    })
    const targetCategory: StateCategory = item.stateCategory === 'done' ? 'todo' : 'done'
    const targetState = states.find(
      (state) => state.category === targetCategory && state.active !== false,
    )
    if (!targetState) {
      throw new Error(
        targetCategory === 'done'
          ? '项目没有可用的「已完成」状态'
          : '项目没有可用的「待处理」状态',
      )
    }
    const previousStateId = item.stateId
    const updated = await patchWorkItem(item.itemKey, { stateId: targetState.id }, item.version)
    return { updated, previousStateId, completed: targetCategory === 'done' }
  },
  onMutate: (item) => {
    completing.value = new Set(completing.value).add(item.itemKey)
  },
  onSuccess: ({ updated, previousStateId, completed }) => {
    completing.value = new Set([...completing.value].filter((key) => key !== updated.itemKey))
    invalidateItemSurfaces(queryClient, updated.projectKey, {
      itemKey: updated.itemKey,
      events: true,
    })
    void queryClient.invalidateQueries({ queryKey: qk.meSummary() })
    if (!completed) {
      ElMessage.success(`已重新打开 ${updated.itemKey}`)
      return
    }
    ElMessage({
      message: h('span', { class: 'undo-toast' }, [
        h('span', `已完成 ${updated.itemKey}`),
        h(
          'button',
          {
            type: 'button',
            class: 'undo-toast__btn',
            onClick: () => {
              void patchWorkItem(updated.itemKey, { stateId: previousStateId }, updated.version)
                .then(() => {
                  invalidateItemSurfaces(queryClient, updated.projectKey, {
                    itemKey: updated.itemKey,
                    events: true,
                  })
                  void queryClient.invalidateQueries({ queryKey: qk.meSummary() })
                  ElMessage.success(`已撤销完成 ${updated.itemKey}`)
                })
                .catch(() => ElMessage.error('撤销失败，请刷新后重试'))
            },
          },
          '撤销',
        ),
      ]),
      duration: 4500,
    })
  },
  onError: (error: unknown) => {
    completing.value = new Set()
    ElMessage.error((error as { message?: string } | undefined)?.message ?? '操作失败，请稍后重试')
  },
})

function toggleDone(item: WorkItemResponse): void {
  if (completing.value.has(item.itemKey)) {
    return
  }
  completeMutation.mutate(item)
}

function onCreated(item: WorkItemResponse): void {
  void queryClient.invalidateQueries({ queryKey: qk.meSummary() })
  openPeek(item.itemKey)
}

// ---------------------------------------------------------------------------
// Dashboard「需要你处理」行内快捷重试 / 合并
// ---------------------------------------------------------------------------
const quickActionId = ref<string | null>(null)

async function runQuickAiAction(job: AiJob, action: 'retry' | 'approve'): Promise<void> {
  if (quickActionId.value) {
    return
  }
  const isApprove = action === 'approve'
  try {
    const { value } = await ElMessageBox.prompt(
      isApprove
        ? '确认合并后，AI 发布阶段创建的合并请求将被合并到目标分支。'
        : '重试会基于当前需求重新预检并创建新任务尝试，可填写反馈。',
      isApprove ? `确认合并 ${job.itemKey}` : `重试任务 ${job.itemKey}`,
      {
        confirmButtonText: '确认',
        cancelButtonText: '取消',
        inputPlaceholder: isApprove ? '确认备注（可选）' : '重试反馈（可选）',
        inputValidator: (input) => (input ?? '').trim().length <= 500 || '内容不能超过 500 字',
      },
    )
    const note = (value ?? '').trim() || null
    quickActionId.value = job.id
    if (isApprove) {
      await approveAiRelease(job.id, note)
      ElMessage.success(`已确认合并 ${job.itemKey}`)
    } else {
      await retryAiJob(job.id, {
        feedback: note,
        idempotencyKey: createAiIdempotencyKey('retry'),
      })
      ElMessage.success(`已为 ${job.itemKey} 发起重试`)
    }
    await queryClient.invalidateQueries({ queryKey: ['ai', 'all-jobs'] })
  } catch (error) {
    if (error === 'cancel' || error === 'close') {
      return
    }
    if (isAiErrorCode(error, 7001)) {
      aiFeatureDisabledByAction.value = true
      return
    }
    ElMessage.error(resolveAiErrorMessage(error, isApprove ? '确认合并失败' : '发起重试失败'))
  } finally {
    quickActionId.value = null
  }
}

function goAiTopology(): void {
  void router.push({ name: 'ai-automation' })
}

function goAiPool(view?: 'EXCEPTION' | 'PENDING' | 'ALL', status?: string): void {
  const query: Record<string, string> = { tab: 'pool' }
  if (view && view !== 'ALL') {
    query.view = view
  }
  if (status) {
    query.status = status
  }
  void router.push({
    name: 'ai-automation',
    query,
  })
}

function goAttentionPool(): void {
  const hasException =
    aiSummary.value.exception > 0 ||
    attentionJobs.value.some(
      (job) => job.status === 'FAILED' || job.status === 'WAITING_HUMAN',
    )
  if (hasException) {
    goAiPool('EXCEPTION')
    return
  }
  const hasApproval = attentionJobs.value.some((job) => job.status === 'WAITING_APPROVAL')
  if (hasApproval) {
    goAiPool('ALL', 'WAITING_APPROVAL')
    return
  }
  goAiPool()
}

function onHomeTabChange(val: string): void {
  if (val === 'dashboard' || val === 'todo') {
    homeTab.value = val
  }
}

function onTimeRangeChange(val: string): void {
  if (val === 'today' || val === 'd7' || val === 'd30') {
    timeRange.value = val
  }
}

const todoBarPercent = computed(() => {
  const total = summary.value.pending
  if (total <= 0) {
    return 0
  }
  const urgent = summary.value.overdue + summary.value.dueToday
  return Math.min(100, Math.round((urgent / total) * 100))
})

function todaySegmentWidth(count: number): string {
  if (todayProgress.value.total <= 0 || count <= 0) {
    return '0%'
  }
  return `${Math.max(4, Math.round((count / todayProgress.value.total) * 1000) / 10)}%`
}
</script>

<template>
  <section
    class="home-v3"
    :class="{ 'is-ai-off': aiFeatureDisabled }"
    data-test="home-page"
  >
    <!-- 页头 -->
    <header class="home-head">
      <div class="home-head__main">
        <p class="home-date" data-test="home-date">{{ dateLabel }}</p>
        <h1 class="home-title" data-test="home-greeting">{{ greeting }}，{{ userName }}</h1>
        <p class="home-summary" data-test="home-summary">
          你有 <b>{{ summary.pending }}</b> 项工作待处理，其中
          <b :class="{ 'is-err': summary.overdue > 0 }">{{ summary.overdue }}</b> 项已逾期，
          <b>{{ summary.dueToday }}</b> 项今天到期。
        </p>
      </div>
      <div class="home-head__actions">
        <button
          v-if="!aiFeatureDisabled"
          type="button"
          class="ai-status-pill"
          data-test="home-ai-pill"
          @click="goAiTopology"
        >
          <span
            class="status-dot"
            :class="onlineNodeCount > 0 ? 'is-ok' : 'is-warn'"
            aria-hidden="true"
          />
          <span>{{ onlineNodeCount }} / {{ aiNodes.length }} 执行器在线 · {{ runningJobCount }} 任务执行中</span>
          <span class="ai-status-pill__go">查看拓扑 →</span>
        </button>
        <button
          type="button"
          class="v3-btn is-pri"
          data-test="home-create-item"
          @click="createOpen = true"
        >
          <span class="i-carbon-add text-[15px]" aria-hidden="true" />
          <span>新建工作项</span>
        </button>
      </div>
    </header>

    <!-- AI 未启用轻提示 -->
    <div
      v-if="aiFeatureDisabled"
      class="move-tip is-warn"
      role="status"
      data-test="home-ai-disabled-tip"
    >
      <span class="move-tip__dot" aria-hidden="true" />
      <span class="move-tip__text">
        AI 自动化功能未启用（STEADTRACK_AI_ENABLED=false），已隐藏 AI 指标卡片，工作台仅展示个人待办与项目协作数据。
      </span>
      <button type="button" class="v3-btn is-ghost is-sm" @click="goAiTopology">
        查看说明 →
      </button>
    </div>

    <!-- 导航条 -->
    <div class="home-tabs-row">
      <SegmentedControl
        :model-value="homeTab"
        :options="homeTabOptions"
        aria-label="工作台视图"
        list-data-test="home-tabs"
        @update:model-value="onHomeTabChange"
      />
      <SegmentedControl
        v-if="homeTab === 'dashboard' && !aiFeatureDisabled"
        :model-value="timeRange"
        :options="timeRangeOptions"
        size="sm"
        role="group"
        aria-label="统计时间范围"
        list-data-test="home-range"
        @update:model-value="onTimeRangeChange"
      />
    </div>

    <!-- 全局首次加载骨架屏 -->
    <div v-if="isInitialLoading" class="home-skeleton-wrap" data-test="home-loading">
      <div class="kpi-grid">
        <div v-for="idx in 4" :key="idx" class="v3-card sk-card">
          <div class="sk-line" style="width: 42%; height: 12px" />
          <div class="sk-line" style="width: 55%; height: 30px" />
          <div class="sk-line" style="width: 100%; height: 36px" />
        </div>
      </div>
      <div class="home-grid-1">
        <div class="v3-card sk-card" style="min-height: 260px">
          <div class="sk-line" style="width: 34%; height: 15px" />
          <div class="sk-line" style="width: 100%; height: 190px" />
        </div>
        <div class="v3-card sk-card" style="min-height: 260px">
          <div class="sk-line" style="width: 46%; height: 15px" />
          <div class="sk-line" style="width: 100%; height: 58px" />
          <div class="sk-line" style="width: 100%; height: 58px" />
        </div>
      </div>
    </div>

    <!-- 全局加载失败态（带错误码与请求 ID） -->
    <div v-else-if="mainLoadError" class="v3-card state-block is-err" data-test="home-error">
      <div class="state-block__icon">
        <span class="i-carbon-warning-alt text-[26px]" />
      </div>
      <h3>工作台数据加载失败</h3>
      <p>{{ mainLoadError.message }}</p>
      <span v-if="mainLoadError.code || mainLoadError.traceId" class="state-block__rid">
        <template v-if="mainLoadError.code">错误码 {{ mainLoadError.code }}</template>
        <template v-if="mainLoadError.code && mainLoadError.traceId"> · </template>
        <template v-if="mainLoadError.traceId">请求 ID {{ mainLoadError.traceId }}</template>
      </span>
      <div class="state-block__actions">
        <button type="button" class="v3-btn is-pri" @click="retryHomeLoad">重新加载</button>
      </div>
    </div>

    <!-- ==================== Dashboard 页签 ==================== -->
    <div
      v-else-if="homeTab === 'dashboard'"
      class="home-dash"
      data-test="home-panel-dashboard"
    >
      <!-- 4 张 KPI 卡 -->
      <div class="kpi-grid" :class="{ 'is-single': aiFeatureDisabled }" data-test="home-kpis">
        <div
          class="v3-card kpi-card is-clickable"
          role="button"
          tabindex="0"
          data-test="home-kpi-todo"
          @click="homeTab = 'todo'"
          @keyup.enter="homeTab = 'todo'"
        >
          <div class="kpi-card__lbl">
            <span>我的待办</span>
            <span class="v3-delta" :class="summary.overdue > 0 ? 'is-warn' : 'is-ok'">
              {{ summary.overdue > 0 ? `逾期 ${summary.overdue}` : '无逾期' }}
            </span>
          </div>
          <div class="kpi-card__val">
            {{ summary.pending }}<small>项</small>
          </div>
          <div class="kpi-bar" aria-hidden="true">
            <i
              :style="{
                width: `${todoBarPercent}%`,
                background: summary.overdue > 0 ? 'var(--v3-warn)' : 'var(--v3-brand)',
              }"
            />
          </div>
          <div class="kpi-foot">
            今天到期 {{ summary.dueToday }} 项 · 点击查看完整待办 →
          </div>
        </div>

        <div v-if="!aiFeatureDisabled" class="v3-card kpi-card" data-test="home-kpi-ai-total">
          <div class="kpi-card__lbl">
            <span>AI 任务总数</span>
            <span class="v3-delta is-info">{{ activeRangeUnit.split(' · ')[0] }}</span>
          </div>
          <div class="kpi-card__val">
            {{ rangeJobs.length }}<small>个</small>
          </div>
          <SparklineChart
            :values="throughputSpark"
            color="var(--v3-brand)"
            empty-text="当前时间范围暂无任务趋势"
          />
        </div>

        <div v-if="!aiFeatureDisabled" class="v3-card kpi-card" data-test="home-kpi-ai-rate">
          <div class="kpi-card__lbl">
            <span>AI 成功率</span>
            <span class="v3-delta" :class="successMetrics.failed > 0 ? 'is-warn' : 'is-ok'">
              {{
                successMetrics.sampleCount > 0
                  ? `${successMetrics.done}/${successMetrics.sampleCount} 完成`
                  : '暂无终态样本'
              }}
            </span>
          </div>
          <div class="kpi-card__val">
            <template v-if="successMetrics.rate !== null">
              {{ successMetrics.rate.toFixed(1) }}<small>%</small>
            </template>
            <template v-else>—</template>
          </div>
          <SparklineChart
            :values="successMetrics.sparkValues"
            color="var(--v3-ok)"
            empty-text="有效终态时段不足 2 个，暂不绘制折线"
          />
        </div>

        <div
          v-if="!aiFeatureDisabled"
          class="v3-card kpi-card is-accent"
          data-test="home-kpi-attention"
        >
          <div class="kpi-card__lbl">
            <span>需要你处理</span>
            <span class="v3-delta">AI 介入</span>
          </div>
          <div class="kpi-card__val">
            {{ attentionCount }}<small>项</small>
          </div>
          <div class="kpi-card__btnrow">
            <button
              type="button"
              class="v3-btn is-sm is-accent-white"
              data-test="home-kpi-attention-go"
              @click="goAttentionPool"
            >
              去处理 →
            </button>
          </div>
        </div>
      </div>

      <!-- 主栅格（1.55fr : 1fr） -->
      <div class="home-grid-1">
        <div class="home-col-left">
          <!-- AI 任务吞吐趋势 -->
          <section
            v-if="!aiFeatureDisabled"
            class="v3-card cc"
            data-test="home-throughput-card"
          >
            <div class="cc-head">
              <div>
                <h3>AI 任务吞吐趋势</h3>
                <p>{{ activeRangeUnit }}（基于最近 {{ aiJobs.length }} 条可见任务统计）</p>
              </div>
              <div class="chart-legend">
                <span><i style="background: var(--v3-brand)" />完成</span>
                <span><i style="background: var(--v3-err)" />失败</span>
              </div>
            </div>

            <div v-if="!hasThroughputData" class="mini-empty">
              所选时间范围内暂无已完成或失败的 AI 任务记录。
            </div>
            <svg
              v-else
              class="v3-chart"
              :viewBox="`0 0 ${chartGeometry.W} ${chartGeometry.H}`"
              role="img"
              aria-label="AI 任务吞吐趋势柱状图"
            >
              <g v-for="grid in chartGeometry.gridLines" :key="grid.val">
                <line
                  :x1="chartGeometry.L"
                  :x2="chartGeometry.W"
                  :y1="grid.y"
                  :y2="grid.y"
                  stroke="rgba(var(--v3-rgb), 0.08)"
                />
                <text :x="chartGeometry.L - 8" :y="grid.y + 4" text-anchor="end">
                  {{ grid.val }}
                </text>
              </g>
              <g v-for="bar in chartGeometry.bars" :key="bar.key" class="v3-chart__bar">
                <title>{{ bar.key }}：完成 {{ bar.done }} · 失败 {{ bar.failed }}</title>
                <rect
                  v-if="bar.done > 0"
                  :x="bar.x"
                  :y="bar.doneY"
                  :width="bar.w"
                  :height="bar.doneH"
                  :rx="bar.rx"
                  fill="var(--v3-brand)"
                />
                <rect
                  v-if="bar.failed > 0"
                  :x="bar.x"
                  :y="bar.failY"
                  :width="bar.w"
                  :height="bar.failH"
                  rx="3"
                  fill="var(--v3-err)"
                />
                <text
                  v-if="bar.label"
                  :x="bar.labelX"
                  :y="chartGeometry.H - 6"
                  text-anchor="middle"
                >
                  {{ bar.label }}
                </text>
              </g>
            </svg>
          </section>

          <!-- 今日待办精选 -->
          <section class="v3-card cc" data-test="home-focus-todo">
            <div class="cc-head">
              <div>
                <h3>今日待办精选</h3>
                <p>优先展示已逾期与今天到期的工作项（最多 4 条）</p>
              </div>
              <button
                type="button"
                class="v3-btn is-ghost is-sm"
                data-test="home-focus-todo-all"
                @click="homeTab = 'todo'"
              >
                全部待办 ({{ summary.pending }}) →
              </button>
            </div>

            <div v-if="focusTodos.length === 0" class="mini-empty">
              今天的待办已经清空，做得不错！
            </div>
            <div v-else class="todo-list">
              <div
                v-for="item in focusTodos"
                :key="item.itemKey"
                class="todo-row"
                data-test="home-focus-todo-row"
                @click="openPeek(item.itemKey)"
              >
                <button
                  type="button"
                  class="todo-chk"
                  :class="{ 'is-pending': completing.has(item.itemKey) }"
                  :aria-label="`完成 ${item.itemKey}`"
                  data-test="home-todo-check"
                  @click.stop="toggleDone(item)"
                >
                  <span class="i-carbon-checkmark text-[12px]" />
                </button>
                <div class="todo-main">
                  <div class="todo-title">
                    <span class="todo-key">{{ item.itemKey }}</span>
                    <span class="todo-name">{{ item.title }}</span>
                  </div>
                </div>
                <div class="todo-right">
                  <span
                    class="todo-due"
                    :class="{ 'is-err': isItemOverdue(item) }"
                  >
                    {{ dueLabel(item) }}
                  </span>
                </div>
              </div>
            </div>
          </section>
        </div>

        <!-- 右列：需要你处理 + 今日处理进度 -->
        <aside
          v-if="!aiFeatureDisabled"
          class="v3-card cc attn-card"
          data-test="home-attention-card"
        >
          <div class="cc-head">
            <div>
              <h3>需要你处理</h3>
              <p>失败优先、待确认合并次之</p>
            </div>
            <span class="v3-tag is-warn">{{ attentionJobs.length }} 项</span>
          </div>

          <div v-if="attentionJobs.length === 0" class="mini-empty">
            当前没有待处理的 AI 失败或待确认合并任务。
          </div>
          <div v-else class="attn-list">
            <div
              v-for="job in attentionJobs.slice(0, 4)"
              :key="job.id"
              class="attn-item"
              data-test="home-attention-row"
            >
              <div
                class="attn-item__icon"
                :class="job.status === 'WAITING_APPROVAL' ? 'is-warn' : 'is-err'"
              >
                <span
                  :class="
                    job.status === 'WAITING_APPROVAL'
                      ? 'i-carbon-checkmark-outline'
                      : 'i-carbon-warning-alt'
                  "
                />
              </div>
              <div class="attn-item__tx">
                <RouterLink
                  :to="`/projects/${encodeURIComponent(job.projectKey)}/items/${encodeURIComponent(job.itemKey)}`"
                  class="attn-item__key"
                >
                  {{ job.itemKey }}
                </RouterLink>
                <div class="attn-item__title">{{ job.itemTitle || '（未命名）' }}</div>
                <small>
                  {{
                    job.status === 'WAITING_APPROVAL'
                      ? `待确认合并 · ${job.leaseOwner || '执行器'}`
                      : `执行失败 · ${job.stageLabel || aiStageLabel(job.stage)}`
                  }}
                </small>
              </div>
              <button
                v-if="job.status === 'WAITING_APPROVAL' && job.canApproveRelease"
                type="button"
                class="v3-btn is-sm is-pri"
                :disabled="quickActionId !== null"
                data-test="home-attention-approve"
                @click="runQuickAiAction(job, 'approve')"
              >
                合并
              </button>
              <button
                v-else-if="job.canRetry"
                type="button"
                class="v3-btn is-sm"
                :disabled="quickActionId !== null"
                data-test="home-attention-retry"
                @click="runQuickAiAction(job, 'retry')"
              >
                重试
              </button>
            </div>
          </div>

          <!-- 今日处理进度 -->
          <div class="today-progress" data-test="home-today-progress">
            <div class="tp-head">
              <div>
                <h3>今日处理进度</h3>
                <p>
                  <template v-if="todayProgress.total > 0">
                    今日任务：{{ todayProgress.handled }} / {{ todayProgress.total }} 已处理
                  </template>
                  <template v-else>今日暂无 AI 任务处理记录</template>
                </p>
              </div>
              <b>{{ todayProgress.percent !== null ? `${todayProgress.percent}%` : '—' }}</b>
            </div>
            <div class="tp-bar" aria-hidden="true">
              <i
                v-if="todayProgress.merged > 0"
                class="is-ok"
                :style="{ width: todaySegmentWidth(todayProgress.merged) }"
              />
              <i
                v-if="todayProgress.retried > 0"
                class="is-brand"
                :style="{ width: todaySegmentWidth(todayProgress.retried) }"
              />
              <i
                v-if="todayProgress.takenOver > 0"
                class="is-info"
                :style="{ width: todaySegmentWidth(todayProgress.takenOver) }"
              />
              <i
                v-if="todayProgress.pending > 0"
                class="is-pend"
                :style="{ width: todaySegmentWidth(todayProgress.pending) }"
              />
              <i v-if="todayProgress.total === 0" class="is-empty" style="width: 100%" />
            </div>
            <div class="tp-legend">
              <span><i style="background: var(--v3-ok)" />已合并 {{ todayProgress.merged }}</span>
              <span><i style="background: var(--v3-brand)" />已重试 {{ todayProgress.retried }}</span>
              <span><i style="background: var(--v3-info)" />已接管 {{ todayProgress.takenOver }}</span>
              <span><i style="background: rgba(var(--v3-rgb), 0.3)" />待处理 {{ todayProgress.pending }}</span>
            </div>
          </div>

          <div class="attn-more">
            <button type="button" class="v3-btn is-ghost is-sm" @click="goAiPool()">
              前往 AI 任务池 →
            </button>
          </div>
        </aside>
      </div>

      <!-- 次栅格（3 列；AI 关闭时 2 列） -->
      <div class="home-grid-2">
        <!-- AI 项目任务占比 -->
        <section
          v-if="!aiFeatureDisabled"
          class="v3-card cc"
          data-test="home-project-donut"
        >
          <div class="cc-head">
            <div>
              <h3>AI 项目任务占比</h3>
              <p>按可见 AI 任务数量汇总</p>
            </div>
          </div>
          <div v-if="donutArcs.length === 0" class="mini-empty">暂无 AI 任务占比数据</div>
          <div v-else class="donut-wrap">
            <svg
              width="124"
              height="124"
              viewBox="0 0 128 128"
              class="donut-svg"
              role="img"
              aria-label="AI 项目任务占比环形图"
            >
              <circle
                v-for="arc in donutArcs"
                :key="arc.key"
                r="48"
                cx="64"
                cy="64"
                fill="none"
                :stroke="arc.color"
                stroke-width="15"
                :stroke-dasharray="arc.dasharray"
                :stroke-dashoffset="arc.dashoffset"
                stroke-linecap="round"
              />
            </svg>
            <div class="donut-legend">
              <div v-for="arc in donutArcs" :key="arc.key">
                <span><i :style="{ background: arc.color }" />{{ arc.label }}</span>
                <b>{{ arc.percent }}%</b>
              </div>
            </div>
          </div>
        </section>

        <!-- 最近项目 -->
        <section class="v3-card cc" data-test="home-recent-projects">
          <div class="cc-head">
            <div>
              <h3>最近项目</h3>
              <p>按项目活跃度与完成度概览</p>
            </div>
            <RouterLink :to="{ name: 'project-list' }" class="v3-btn is-ghost is-sm">
              全部项目 →
            </RouterLink>
          </div>
          <div v-if="recentProjectsQuery.isPending.value" class="sk-stack">
            <div class="sk-line" style="height: 44px" />
            <div class="sk-line" style="height: 44px" />
          </div>
          <div v-else-if="recentProjects.length === 0" class="mini-empty">暂无活跃项目</div>
          <div v-else class="proj-list">
            <RouterLink
              v-for="project in recentProjects"
              :key="project.key"
              :to="{ name: 'project-overview', params: { projectKey: project.key } }"
              class="proj-item"
            >
              <span
                class="proj-avatar"
                :style="{ background: projectColorFor(project.key) }"
              >
                {{ project.key.slice(0, 3) }}
              </span>
              <span class="proj-item__main">
                <span class="proj-item__top">
                  <b>{{ project.name }}</b>
                  <span>{{ projectPercent(project.itemCount, project.doneItemCount) }}%</span>
                </span>
                <span class="proj-item__bar">
                  <i
                    :style="{
                      width: `${projectPercent(project.itemCount, project.doneItemCount)}%`,
                      background: projectColorFor(project.key),
                    }"
                  />
                </span>
                <span class="proj-item__sub">
                  {{ project.doneItemCount ?? 0 }}/{{ project.itemCount ?? 0 }} 完成 ·
                  {{ project.memberCount ?? 0 }} 成员
                </span>
              </span>
            </RouterLink>
          </div>
        </section>

        <!-- 动态双标签卡 -->
        <section class="v3-card cc" data-test="home-feed-card">
          <div class="cc-head">
            <div>
              <h3>动态</h3>
              <p>{{ feedTab === 'project' ? '与你相关的项目协作动态' : 'AI 执行器最新上报摘要' }}</p>
            </div>
            <div v-if="!aiFeatureDisabled" class="mini-tabs" role="tablist" aria-label="动态类型">
              <button
                type="button"
                role="tab"
                :aria-selected="feedTab === 'project'"
                :class="{ 'is-active': feedTab === 'project' }"
                data-test="home-feed-tab-project"
                @click="feedTab = 'project'"
              >
                项目
              </button>
              <button
                type="button"
                role="tab"
                :aria-selected="feedTab === 'ai'"
                :class="{ 'is-active': feedTab === 'ai' }"
                data-test="home-feed-tab-ai"
                @click="feedTab = 'ai'"
              >
                AI 实时
              </button>
            </div>
          </div>

          <template v-if="feedTab === 'project' || aiFeatureDisabled">
            <div v-if="activityQuery.isPending.value" class="sk-stack">
              <div class="sk-line" style="height: 36px" />
              <div class="sk-line" style="height: 36px" />
            </div>
            <div v-else-if="(activityQuery.data.value ?? []).length === 0" class="mini-empty">
              暂无项目协作动态
            </div>
            <div v-else class="proj-feed">
              <div
                v-for="act in (activityQuery.data.value ?? []).slice(0, 5)"
                :key="act.id"
                class="proj-feed__item"
                @click="openPeek(act.itemKey)"
              >
                <span class="proj-feed__av">{{ initialOf(act.actorName ?? '?') }}</span>
                <div class="proj-feed__main">
                  <p>
                    <b>{{ act.actorName ?? '系统' }}</b>
                    {{ activityActionLabel(act.field) }}
                    <span class="proj-feed__target">{{ act.itemTitle }}</span>
                  </p>
                  <small>{{ act.projectName }} · {{ formatRelativeTime(act.at) }}</small>
                </div>
              </div>
            </div>
          </template>

          <template v-else>
            <div v-if="realtimeFeed.length === 0" class="mini-empty">暂无 AI 任务动态</div>
            <div v-else class="ai-feed">
              <div v-for="entry in realtimeFeed.slice(0, 5)" :key="entry.id" class="ai-feed__item">
                <span class="ai-feed__time">
                  {{ entry.timeMs ? formatRelativeTime(new Date(entry.timeMs).toISOString()) : '—' }}
                </span>
                <span class="ai-feed__dot" :class="`is-${entry.tone}`" aria-hidden="true" />
                <span class="ai-feed__text">{{ entry.text }}</span>
                <span class="ai-feed__exec">{{ entry.executor }}</span>
              </div>
            </div>
            <div class="feed-foot">
              <button type="button" class="v3-btn is-ghost is-sm" @click="goAiTopology">
                在 AI 自动化查看完整事件流 →
              </button>
            </div>
          </template>
        </section>
      </div>
    </div>

    <!-- ==================== 我的待办 页签 ==================== -->
    <div v-else class="todo-page-grid" data-test="home-panel-todo">
      <section class="v3-card todo-main-card">
        <div class="todo-filters">
          <div class="v3-search">
            <span class="i-carbon-search v3-search__icon" aria-hidden="true" />
            <input
              v-model="todoSearch"
              type="search"
              placeholder="搜索 Key / 标题 / 项目…"
              data-test="home-todo-search"
            />
          </div>
          <el-select
            v-model="todoProjectFilter"
            class="v3-select v3-select--project"
            filterable
            clearable
            value-on-clear=""
            placeholder="全部项目"
            no-match-text="无匹配项"
            aria-label="按项目筛选"
            data-test="home-todo-filter-project"
          >
            <el-option
              v-for="proj in projectFilterOptions"
              :key="proj.key"
              :label="proj.name"
              :value="proj.key"
            />
          </el-select>
          <el-select
            v-model="todoPriorityFilter"
            class="v3-select v3-select--priority"
            filterable
            clearable
            value-on-clear=""
            placeholder="全部优先级"
            no-match-text="无匹配项"
            aria-label="按优先级筛选"
            data-test="home-todo-filter-priority"
          >
            <el-option label="P0 · 紧急" value="P0" />
            <el-option label="P1 · 高" value="P1" />
            <el-option label="P2 · 中" value="P2" />
            <el-option label="P3 · 低" value="P3" />
          </el-select>
          <label class="todo-show-done">
            <input v-model="todoShowDone" type="checkbox" data-test="home-todo-show-done" />
            <span>显示已完成</span>
          </label>
        </div>

        <div v-if="todoListQuery.isPending.value && !todoListQuery.data.value" class="sk-stack p-4">
          <div v-for="idx in 5" :key="idx" class="sk-line" style="height: 44px" />
        </div>
        <div v-else-if="todoGroups.length === 0" class="mini-empty py-12" data-test="home-todo-empty">
          当前筛选条件下没有匹配的工作项。
        </div>
        <div v-else class="todo-list-wrap">
          <template v-for="group in todoGroups" :key="group.key">
            <div class="todo-group-head" :class="{ 'is-err': group.danger }">
              {{ group.label }}
              <span>{{ group.items.length }}</span>
            </div>
            <article
              v-for="item in group.items"
              :key="item.itemKey"
              class="todo-row"
              :class="{ 'is-done': item.stateCategory === 'done' }"
              data-test="home-todo-row"
              @click="openPeek(item.itemKey)"
            >
              <button
                type="button"
                class="todo-chk"
                :class="{
                  'is-checked': item.stateCategory === 'done',
                  'is-pending': completing.has(item.itemKey),
                }"
                :aria-label="`${item.stateCategory === 'done' ? '重新打开' : '完成'} ${item.itemKey}`"
                @click.stop="toggleDone(item)"
              >
                <span class="i-carbon-checkmark text-[12px]" />
              </button>
              <ItemTypeTag :type="item.type" icon-only />
              <div class="todo-main">
                <div class="todo-title">
                  <span class="todo-key">{{ item.itemKey }}</span>
                  <span class="todo-name">{{ item.title }}</span>
                </div>
                <div class="todo-sub">
                  {{ item.projectName ?? item.projectKey }} · {{ item.stateName }}
                </div>
              </div>
              <div class="todo-right">
                <ItemStateTag :name="item.stateName" :category="item.stateCategory" />
                <ItemPriorityTag :value="item.priority" />
                <span
                  class="todo-due"
                  :class="{ 'is-err': isItemOverdue(item) && item.stateCategory !== 'done' }"
                >
                  {{ dueLabel(item) }}
                </span>
              </div>
            </article>
          </template>
        </div>

        <div v-if="todoTotal > 0" class="todo-foot">
          <span class="todo-foot__info">
            第 {{ todoRangeStart }}–{{ todoRangeEnd }} 条，共 {{ todoTotal }} 条
          </span>
          <el-pagination
            :current-page="todoPage"
            :page-size="TODO_PAGE_SIZE"
            :total="todoTotal"
            layout="prev, pager, next"
            background
            size="small"
            @current-change="(value: number) => (todoPage = value)"
          />
        </div>
      </section>

      <aside class="todo-aside">
        <section class="v3-card cc" data-test="home-todo-stats">
          <div class="cc-head">
            <div>
              <h3>待办统计</h3>
              <p>按截止日期汇总</p>
            </div>
          </div>
          <div class="stat-trio">
            <div>
              <small>待处理</small>
              <b>{{ summary.pending }}</b>
            </div>
            <div>
              <small>已逾期</small>
              <b :class="{ 'is-err': summary.overdue > 0 }">{{ summary.overdue }}</b>
            </div>
            <div>
              <small>今天到期</small>
              <b>{{ summary.dueToday }}</b>
            </div>
          </div>
        </section>

        <section class="v3-card cc">
          <div class="cc-head">
            <div>
              <h3>最近项目</h3>
              <p>快速进入项目工作区</p>
            </div>
            <RouterLink :to="{ name: 'project-list' }" class="v3-btn is-ghost is-sm">
              全部 →
            </RouterLink>
          </div>
          <div v-if="recentProjects.length === 0" class="mini-empty">暂无活跃项目</div>
          <div v-else class="proj-list">
            <RouterLink
              v-for="project in recentProjects"
              :key="project.key"
              :to="{ name: 'project-overview', params: { projectKey: project.key } }"
              class="proj-item"
            >
              <span
                class="proj-avatar"
                :style="{ background: projectColorFor(project.key) }"
              >
                {{ project.key.slice(0, 3) }}
              </span>
              <span class="proj-item__main">
                <span class="proj-item__top">
                  <b>{{ project.name }}</b>
                  <span>{{ projectPercent(project.itemCount, project.doneItemCount) }}%</span>
                </span>
                <span class="proj-item__bar">
                  <i
                    :style="{
                      width: `${projectPercent(project.itemCount, project.doneItemCount)}%`,
                      background: projectColorFor(project.key),
                    }"
                  />
                </span>
              </span>
            </RouterLink>
          </div>
        </section>
      </aside>
    </div>

    <QuickCreateDialog v-model="createOpen" @created="onCreated" />
  </section>
</template>

<style scoped>
.home-v3 {
  max-width: var(--page-max);
  margin: 0 auto;
  padding-bottom: 40px;
  display: flex;
  flex-direction: column;
  gap: 16px;
}

/* ---------- 通用 v3 原子样式 ---------- */
.v3-card {
  background: var(--v3-surface);
  border-radius: var(--v3-r-card);
  box-shadow: 0 0 0 1px var(--v3-line);
}

.cc {
  padding: 18px 20px;
}

.cc-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
  margin-bottom: 12px;
}

.cc-head h3 {
  font-size: 14px;
  font-weight: 650;
  color: var(--v3-ink);
}

.cc-head p {
  margin-top: 2px;
  font-size: 12px;
  color: var(--v3-ink-3);
}

/* 共享 .v3-btn 定义已统一收口至 src/styles/main.css */

.v3-tag {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 2px 9px;
  border-radius: 99px;
  font-size: 12px;
  font-weight: 600;
  white-space: nowrap;
  background: rgba(var(--v3-rgb), 0.06);
  color: var(--v3-ink-2);
}

.v3-tag.is-warn {
  background: var(--v3-warn-soft);
  color: var(--v3-warn);
}

.v3-delta {
  font-size: 12px;
  font-weight: 650;
  padding: 2px 8px;
  border-radius: 99px;
  white-space: nowrap;
}

.v3-delta.is-ok {
  background: var(--v3-ok-soft);
  color: var(--v3-ok);
}

.v3-delta.is-warn {
  background: var(--v3-warn-soft);
  color: var(--v3-warn);
}

.v3-delta.is-info {
  background: var(--v3-info-soft);
  color: var(--v3-info);
}

.is-err {
  color: var(--v3-err) !important;
}

/* ---------- 页头 ---------- */
.home-head {
  display: flex;
  align-items: flex-end;
  justify-content: space-between;
  gap: 16px;
  flex-wrap: wrap;
}

.home-head__main {
  min-width: 0;
  flex: 1;
}

.home-date {
  font-size: 12px;
  color: var(--v3-ink-3);
  margin-bottom: 4px;
}

.home-title {
  font-size: 28px;
  font-weight: 700;
  line-height: 1.2;
  letter-spacing: -0.025em;
  color: var(--v3-ink);
}

.home-summary {
  margin-top: 6px;
  font-size: 13px;
  color: var(--v3-ink-2);
}

.home-summary b {
  color: var(--v3-ink);
}

.home-head__actions {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.ai-status-pill {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  height: 34px;
  padding: 0 13px;
  border: 0;
  border-radius: 99px;
  background: var(--v3-surface);
  color: var(--v3-ink-2);
  font-size: 13px;
  font-weight: 560;
  box-shadow: 0 0 0 1px var(--v3-line-2);
  cursor: pointer;
  white-space: nowrap;
  transition: background 0.15s ease, color 0.15s ease, box-shadow 0.15s ease;
}

.ai-status-pill:hover {
  background: var(--v3-brand-soft);
  color: var(--v3-brand-ink);
  box-shadow: 0 0 0 1px var(--v3-brand);
}

.ai-status-pill__go {
  color: var(--v3-brand-ink);
  font-weight: 650;
}

.status-dot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  flex-shrink: 0;
}

.status-dot.is-ok {
  background: var(--v3-ok);
}

.status-dot.is-warn {
  background: var(--v3-warn);
}

/* ---------- 提示条 ---------- */
.move-tip {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 10px 14px;
  border-radius: 12px;
  background: var(--v3-brand-soft);
  color: var(--v3-brand-ink);
  font-size: 13px;
}

.move-tip.is-warn {
  background: var(--v3-warn-soft);
  color: var(--v3-warn);
}

.move-tip__dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: currentColor;
  flex-shrink: 0;
}

.move-tip__text {
  flex: 1;
  min-width: 0;
}

.move-tip.is-warn .v3-btn {
  color: var(--v3-warn);
}

.home-tabs-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}

/* ---------- KPI 网格 ---------- */
.kpi-grid {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 14px;
  margin-bottom: 14px;
}

.kpi-grid.is-single {
  grid-template-columns: minmax(0, 340px);
}

.kpi-card {
  padding: 16px 18px 12px;
  overflow: hidden;
  display: flex;
  flex-direction: column;
}

.kpi-card.is-clickable {
  cursor: pointer;
  transition: box-shadow 0.15s ease;
}

.kpi-card.is-clickable:hover {
  box-shadow: 0 0 0 1.5px var(--v3-brand);
}

.kpi-card__lbl {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  font-size: 12px;
  color: var(--v3-ink-3);
}

.kpi-card__val {
  margin-top: 6px;
  font-size: 30px;
  font-weight: 700;
  letter-spacing: -0.03em;
  line-height: 1.15;
  color: var(--v3-ink);
}

.kpi-card__val small {
  margin-left: 4px;
  font-size: 13px;
  font-weight: 560;
  color: var(--v3-ink-3);
  letter-spacing: 0;
}

.kpi-bar {
  height: 6px;
  border-radius: 99px;
  background: rgba(var(--v3-rgb), 0.08);
  margin-top: 16px;
  overflow: hidden;
}

.kpi-bar i {
  display: block;
  height: 100%;
  border-radius: 99px;
}

.kpi-foot {
  margin-top: 10px;
  font-size: 12px;
  color: var(--v3-ink-3);
}

.kpi-card.is-accent {
  background: var(--v3-brand-soft);
  color: var(--v3-ink);
  box-shadow: 0 0 0 1px var(--brand-200);
}

.kpi-card.is-accent .kpi-card__lbl {
  color: var(--v3-brand-ink);
  font-weight: 560;
}

.kpi-card.is-accent .kpi-card__val {
  color: var(--v3-ink);
}

.kpi-card.is-accent .kpi-card__val small {
  color: var(--v3-ink-3);
}

.kpi-card.is-accent .v3-delta {
  background: var(--v3-surface);
  color: var(--v3-brand-ink);
  box-shadow: 0 0 0 1px var(--brand-200);
}

.kpi-card__btnrow {
  margin-top: auto;
  padding-top: 14px;
}

/* ---------- 主/次栅格 ---------- */
.home-grid-1 {
  display: grid;
  grid-template-columns: minmax(0, 1.55fr) minmax(300px, 1fr);
  gap: 14px;
  margin-bottom: 14px;
  align-items: stretch;
}

.home-v3.is-ai-off .home-grid-1 {
  grid-template-columns: 1fr;
}

.home-col-left {
  display: flex;
  flex-direction: column;
  gap: 14px;
  min-width: 0;
}

.home-grid-2 {
  display: grid;
  grid-template-columns: minmax(0, 1.05fr) minmax(0, 1fr) minmax(0, 1.2fr);
  gap: 14px;
  align-items: stretch;
}

.home-v3.is-ai-off .home-grid-2 {
  grid-template-columns: minmax(0, 1fr) minmax(0, 1.25fr);
}

/* ---------- 趋势柱图 ---------- */
.chart-legend {
  display: flex;
  align-items: center;
  gap: 14px;
  font-size: 12px;
  color: var(--v3-ink-2);
}

.chart-legend i {
  display: inline-block;
  width: 9px;
  height: 9px;
  border-radius: 3px;
  margin-right: 5px;
}

.v3-chart {
  display: block;
  width: 100%;
  height: auto;
}

.v3-chart text {
  font-size: 11px;
  fill: var(--v3-ink-3);
}

.v3-chart__bar {
  transition: opacity 0.15s ease;
}

.v3-chart__bar:hover {
  opacity: 0.8;
}

/* ---------- 需要你处理 + 今日进度 ---------- */
.attn-card {
  display: flex;
  flex-direction: column;
}

.attn-list {
  display: flex;
  flex-direction: column;
  gap: 9px;
}

.attn-item {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 11px 12px;
  border-radius: 13px;
  background: var(--v3-surface-2);
}

.attn-item__icon {
  width: 34px;
  height: 34px;
  border-radius: 10px;
  display: grid;
  place-items: center;
  flex-shrink: 0;
  font-size: 16px;
}

.attn-item__icon.is-warn {
  background: var(--v3-warn-soft);
  color: var(--v3-warn);
}

.attn-item__icon.is-err {
  background: var(--v3-err-soft);
  color: var(--v3-err);
}

.attn-item__tx {
  flex: 1;
  min-width: 0;
}

.attn-item__key {
  font-family: var(--font-mono);
  font-size: 12px;
  font-weight: 600;
  color: var(--v3-brand-ink);
}

.attn-item__title {
  font-size: 13px;
  color: var(--v3-ink);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.attn-item__tx small {
  display: block;
  font-size: 12px;
  color: var(--v3-ink-3);
}

.today-progress {
  margin-top: auto;
  padding-top: 18px;
}

.tp-head {
  display: flex;
  align-items: flex-end;
  justify-content: space-between;
  gap: 10px;
  margin-bottom: 10px;
}

.tp-head h3 {
  font-size: 14px;
  font-weight: 650;
  color: var(--v3-ink);
}

.tp-head p {
  font-size: 12px;
  color: var(--v3-ink-3);
}

.tp-head b {
  font-size: 24px;
  letter-spacing: -0.03em;
  line-height: 1;
  color: var(--v3-ink);
}

.tp-bar {
  display: flex;
  gap: 3px;
  height: 10px;
}

.tp-bar i {
  display: block;
  border-radius: 99px;
}

.tp-bar .is-ok {
  background: var(--v3-ok);
}

.tp-bar .is-brand {
  background: var(--v3-brand);
}

.tp-bar .is-info {
  background: var(--v3-info);
}

.tp-bar .is-pend {
  background: rgba(var(--v3-rgb), 0.22);
}

.tp-bar .is-empty {
  background: rgba(var(--v3-rgb), 0.08);
}

.tp-legend {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 6px 14px;
  margin-top: 12px;
  font-size: 12px;
  color: var(--v3-ink-2);
}

.tp-legend i {
  display: inline-block;
  width: 8px;
  height: 8px;
  border-radius: 3px;
  margin-right: 7px;
}

.attn-more {
  margin-top: 12px;
  text-align: center;
}

/* ---------- 环形图 ---------- */
.donut-wrap {
  display: flex;
  align-items: center;
  gap: 20px;
}

.donut-svg {
  transform: rotate(-90deg);
  flex-shrink: 0;
}

.donut-legend {
  flex: 1;
  display: flex;
  flex-direction: column;
  gap: 10px;
  font-size: 13px;
  color: var(--v3-ink-2);
}

.donut-legend > div {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.donut-legend i {
  display: inline-block;
  width: 9px;
  height: 9px;
  border-radius: 3px;
  margin-right: 8px;
}

.donut-legend b {
  color: var(--v3-ink);
}

/* ---------- 最近项目 ---------- */
.proj-list {
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.proj-item {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 9px 10px;
  border-radius: 12px;
  color: inherit;
  text-decoration: none;
  transition: background 0.12s ease;
}

.proj-item:hover {
  background: var(--v3-surface-2);
  text-decoration: none;
}

.proj-avatar {
  min-width: 36px;
  height: 36px;
  padding: 0 3px;
  border-radius: 10px;
  flex-shrink: 0;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  color: #ffffff;
  font-size: 11px;
  font-weight: 700;
  letter-spacing: 0.01em;
  line-height: 1;
  white-space: nowrap;
}

.proj-item__main {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
}

.proj-item__top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.proj-item__top b {
  font-size: 13px;
  font-weight: 600;
  color: var(--v3-ink);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.proj-item__top span {
  font-family: var(--font-mono);
  font-size: 12px;
  font-weight: 650;
  color: var(--v3-brand-ink);
}

.proj-item__bar {
  display: block;
  height: 5px;
  border-radius: 99px;
  background: rgba(var(--v3-rgb), 0.08);
  margin: 6px 0 4px;
  overflow: hidden;
}

.proj-item__bar i {
  display: block;
  height: 100%;
  border-radius: 99px;
}

.proj-item__sub {
  font-size: 12px;
  color: var(--v3-ink-3);
}

/* ---------- 动态双标签卡 ---------- */
.mini-tabs {
  display: inline-flex;
  padding: 2px;
  gap: 2px;
  border-radius: 9px;
  background: rgba(var(--v3-rgb), 0.06);
  flex-shrink: 0;
}

.mini-tabs button {
  border: 0;
  background: transparent;
  padding: 4px 10px;
  border-radius: 7px;
  font-size: 12px;
  font-weight: 560;
  color: var(--v3-ink-3);
  cursor: pointer;
  transition: background 0.15s ease, color 0.15s ease;
}

.mini-tabs button.is-active {
  background: var(--v3-surface);
  color: var(--v3-ink);
  box-shadow: 0 0 0 1px var(--v3-line);
}

.proj-feed {
  display: flex;
  flex-direction: column;
}

.proj-feed__item {
  display: flex;
  align-items: flex-start;
  gap: 10px;
  padding: 9px 4px;
  border-radius: 10px;
  cursor: pointer;
}

.proj-feed__item + .proj-feed__item {
  box-shadow: 0 -1px 0 var(--v3-line);
}

.proj-feed__item:hover {
  background: var(--v3-surface-2);
}

.proj-feed__av {
  width: 26px;
  height: 26px;
  border-radius: 50%;
  background: var(--v3-brand-soft);
  color: var(--v3-brand-ink);
  font-size: 12px;
  font-weight: 700;
  display: grid;
  place-items: center;
  flex-shrink: 0;
  margin-top: 2px;
}

.proj-feed__main {
  flex: 1;
  min-width: 0;
}

.proj-feed__main p {
  font-size: 13px;
  line-height: 1.45;
  color: var(--v3-ink-2);
}

.proj-feed__main b,
.proj-feed__target {
  color: var(--v3-ink);
}

.proj-feed__main small {
  display: block;
  margin-top: 2px;
  font-size: 12px;
  color: var(--v3-ink-3);
}

.ai-feed {
  display: flex;
  flex-direction: column;
}

.ai-feed__item {
  display: grid;
  grid-template-columns: 60px 12px minmax(0, 1fr) auto;
  gap: 8px;
  align-items: center;
  padding: 8px 0;
  font-size: 13px;
  color: var(--v3-ink);
}

.ai-feed__item + .ai-feed__item {
  box-shadow: 0 -1px 0 var(--v3-line);
}

.ai-feed__time,
.ai-feed__exec {
  font-family: var(--font-mono);
  font-size: 12px;
  color: var(--v3-ink-3);
  white-space: nowrap;
}

.ai-feed__text {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.ai-feed__dot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  background: var(--v3-brand);
}

.ai-feed__dot.is-ok {
  background: var(--v3-ok);
}

.ai-feed__dot.is-err {
  background: var(--v3-err);
}

.ai-feed__dot.is-warn {
  background: var(--v3-warn);
}

.feed-foot {
  margin-top: 8px;
  text-align: right;
}

/* ---------- 待办行 & 我的待办完整页 ---------- */
.todo-list {
  display: flex;
  flex-direction: column;
}

.todo-list-wrap {
  padding: 4px 8px 10px;
}

.todo-group-head {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 10px 12px 6px;
  font-size: 12px;
  font-weight: 700;
  color: var(--v3-ink-2);
}

.todo-group-head span {
  font-size: 12px;
  font-weight: 600;
  padding: 0 7px;
  line-height: 18px;
  border-radius: 99px;
  background: rgba(var(--v3-rgb), 0.07);
  color: var(--v3-ink-3);
}

.todo-group-head.is-err span {
  background: var(--v3-err-soft);
  color: var(--v3-err);
}

.todo-row {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 10px 12px;
  border-radius: 11px;
  cursor: pointer;
  transition: background 0.12s ease;
}

.todo-row + .todo-row {
  box-shadow: 0 -1px 0 var(--v3-line);
}

.todo-row:hover {
  background: var(--v3-surface-2);
}

.todo-row.is-done .todo-name {
  text-decoration: line-through;
  color: var(--v3-ink-3);
}

.todo-chk {
  width: 19px;
  height: 19px;
  border-radius: 6px;
  border: 0;
  background: var(--v3-surface);
  box-shadow: inset 0 0 0 1.5px var(--v3-line-2);
  color: transparent;
  display: grid;
  place-items: center;
  flex-shrink: 0;
  cursor: pointer;
  transition: background 0.15s ease, box-shadow 0.15s ease, color 0.15s ease;
}

.todo-chk:hover {
  box-shadow: inset 0 0 0 1.5px var(--v3-brand);
  color: var(--v3-brand);
}

.todo-chk.is-checked {
  background: var(--v3-ok);
  box-shadow: none;
  color: #ffffff;
}

.todo-chk.is-pending {
  opacity: 0.5;
  pointer-events: none;
}

.todo-main {
  flex: 1;
  min-width: 0;
}

.todo-title {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
}

.todo-key {
  font-family: var(--font-mono);
  font-size: 12px;
  font-weight: 600;
  color: var(--v3-brand-ink);
  flex-shrink: 0;
}

.todo-name {
  font-size: 13px;
  font-weight: 560;
  color: var(--v3-ink);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.todo-sub {
  margin-top: 2px;
  font-size: 12px;
  color: var(--v3-ink-3);
}

.todo-right {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-shrink: 0;
}

.todo-due {
  font-size: 12px;
  color: var(--v3-ink-3);
  white-space: nowrap;
}

.todo-page-grid {
  display: grid;
  grid-template-columns: minmax(0, 1fr) 320px;
  gap: 14px;
  align-items: start;
}

.todo-main-card {
  overflow: hidden;
}

.todo-filters {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  padding: 14px 16px;
  box-shadow: 0 1px 0 var(--v3-line);
}

.v3-search {
  position: relative;
  flex: 1;
  min-width: 180px;
  max-width: 280px;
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
  height: 34px;
  padding: 0 12px 0 34px;
  border: 0;
  border-radius: 99px;
  background: var(--v3-surface-2);
  color: var(--v3-ink);
  box-shadow: 0 0 0 1px var(--v3-line-2);
  outline: none;
  font-size: 13px;
}

.v3-search input:focus {
  box-shadow: 0 0 0 2px var(--v3-brand);
}

.v3-select {
  --el-select-width: 140px;
  width: var(--el-select-width);
  flex: 0 0 auto;
}

.v3-select--project {
  --el-select-width: 168px;
}

.v3-select--priority {
  --el-select-width: 124px;
}

.v3-select :deep(.el-select__wrapper) {
  height: var(--ctrl-h);
  min-height: var(--ctrl-h);
}

.todo-show-done {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  margin-left: auto;
  font-size: 13px;
  color: var(--v3-ink-2);
  cursor: pointer;
  user-select: none;
}

.todo-show-done input {
  accent-color: var(--v3-brand);
  width: 15px;
  height: 15px;
}

.todo-foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 12px 16px;
  border-top: 1px solid var(--v3-line);
  background: var(--v3-surface-2);
}

.todo-foot__info {
  font-size: 12px;
  color: var(--v3-ink-3);
}

.todo-aside {
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.stat-trio {
  display: grid;
  grid-template-columns: repeat(3, 1fr);
  gap: 8px;
}

.stat-trio > div {
  padding: 12px;
  border-radius: 12px;
  background: var(--v3-surface-2);
}

.stat-trio small {
  display: block;
  font-size: 12px;
  color: var(--v3-ink-3);
}

.stat-trio b {
  display: block;
  margin-top: 2px;
  font-size: 22px;
  font-weight: 700;
  color: var(--v3-ink);
}

/* ---------- 骨架与状态块 ---------- */
.mini-empty {
  padding: 26px 12px;
  text-align: center;
  color: var(--v3-ink-3);
  font-size: 13px;
}

.sk-card {
  padding: 18px;
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.sk-stack {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.sk-line {
  border-radius: 8px;
  background: linear-gradient(
    90deg,
    rgba(var(--v3-rgb), 0.06),
    rgba(var(--v3-rgb), 0.12),
    rgba(var(--v3-rgb), 0.06)
  );
  background-size: 220% 100%;
  animation: v3-shim 1.3s linear infinite;
}

@keyframes v3-shim {
  from {
    background-position: 120% 0;
  }
  to {
    background-position: -120% 0;
  }
}

.state-block {
  display: flex;
  flex-direction: column;
  align-items: center;
  text-align: center;
  padding: 48px 24px;
  gap: 10px;
}

.state-block__icon {
  width: 56px;
  height: 56px;
  border-radius: 16px;
  display: grid;
  place-items: center;
  background: var(--v3-err-soft);
  color: var(--v3-err);
}

.state-block h3 {
  font-size: 16px;
  font-weight: 650;
  color: var(--v3-ink);
}

.state-block p {
  font-size: 13px;
  color: var(--v3-ink-3);
  max-width: 460px;
}

.state-block__rid {
  font-family: var(--font-mono);
  font-size: 12px;
  color: var(--v3-ink-3);
  background: rgba(var(--v3-rgb), 0.06);
  padding: 2px 10px;
  border-radius: 99px;
}

.state-block__actions {
  margin-top: 6px;
}

/* ---------- 响应式 ---------- */
@media (max-width: 1180px) {
  .kpi-grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }

  .home-grid-1,
  .home-grid-2,
  .todo-page-grid {
    grid-template-columns: 1fr;
  }
}

@media (max-width: 760px) {
  .home-head {
    flex-direction: column;
    align-items: flex-start;
  }

  .home-title {
    font-size: 24px;
  }

  .home-head__actions {
    width: 100%;
  }

  .ai-status-pill {
    width: 100%;
    justify-content: center;
    white-space: normal;
    height: auto;
    padding: 7px 12px;
  }

  .kpi-grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
    gap: 10px;
  }

  .kpi-grid.is-single,
  .home-v3.is-ai-off .home-grid-2 {
    grid-template-columns: 1fr;
  }

  .kpi-card__val {
    font-size: 24px;
  }

  .cc {
    padding: 16px;
  }

  .donut-wrap {
    flex-direction: column;
    align-items: flex-start;
  }

  .ai-feed__item {
    grid-template-columns: 54px 10px minmax(0, 1fr);
  }

  .ai-feed__exec {
    display: none;
  }

  .v3-search {
    max-width: none;
    width: 100%;
  }

  .v3-select,
  .v3-select--project,
  .v3-select--priority {
    --el-select-width: auto;
    flex: 1 1 calc(50% - 4px);
    min-width: 136px;
    width: auto;
  }

  .todo-show-done {
    margin-left: 0;
  }

  .todo-row {
    align-items: flex-start;
  }

  .todo-right {
    flex-direction: column;
    align-items: flex-end;
    gap: 4px;
  }
}
</style>
