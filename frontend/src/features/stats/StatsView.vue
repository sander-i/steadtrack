<script setup lang="ts">
import { computed, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { keepPreviousData, useMutation, useQuery, useQueryClient } from '@tanstack/vue-query'
import { ElMessage, ElMessageBox } from 'element-plus'
import { exportStatsCsv } from '@/api/download'
import { fetchProject, listProjects } from '@/api/projects'
import { qk } from '@/api/queryKeys'
import { invalidateStats } from '@/api/invalidation'
import {
  fetchAnnualStats,
  fetchCycleStats,
  fetchMonthlyStats,
  fetchOverdueStats,
  fetchVerificationStats,
  fetchWorklogStats,
  rebuildStats,
  type AnnualStatsResponse,
  type CycleStatsResponse,
  type MonthlyStatsResponse,
  type OverdueStatsResponse,
} from '@/api/stats'
import { useAuthStore } from '@/stores/auth'
import AnnualLineChart from './AnnualLineChart.vue'
import CyclePanel from './CyclePanel.vue'
import MonthlyBarChart from './MonthlyBarChart.vue'
import MonthlyDetailTable from './MonthlyDetailTable.vue'
import ProjectRatePanel from './ProjectRatePanel.vue'
import StatsKpiCards from './StatsKpiCards.vue'
import StatsMethodNote from './StatsMethodNote.vue'
import VerificationPanel from './VerificationPanel.vue'
import WorklogStatsPanel from './WorklogStatsPanel.vue'
import { sparklinePoints } from './chartUtils'
import {
  statsRebuildConfirmMessage,
  statsRebuildErrorNotice,
  statsRebuildSuccessMessage,
} from './statsRebuild'
import {
  deriveKpis,
  durationParts,
  formatPercent,
  formatStatCount,
} from './statsFormat'
import {
  buildProjectOptions,
  DEFAULT_PROJECT_LIMIT,
  PROJECT_SEARCH_LIMIT,
  RATE_PANEL_LIMIT,
  type ProjectOption,
} from './projectSelection'
import type { KpiCardItem } from './statsTypes'
import './stats.css'

/**
 * 统计报表（P5 / FR-STAT-01~08）。
 *
 * 全局 `/stats` 与项目 `/projects/:projectKey/stats` 共用本视图；
 * 作用域由路由 meta.projectScoped + projectKey 参数决定，年份同步 URL query。
 */
const route = useRoute()
const router = useRouter()
const queryClient = useQueryClient()
const auth = useAuthStore()

function currentShanghaiYear(): number {
  return Number(
    new Intl.DateTimeFormat('en-CA', { timeZone: 'Asia/Shanghai', year: 'numeric' }).format(
      new Date(),
    ),
  )
}

const CURRENT_YEAR = currentShanghaiYear()
const MIN_YEAR = 2020
const YEAR_OPTIONS = Array.from(
  { length: Math.max(1, CURRENT_YEAR - MIN_YEAR + 1) },
  (_, index) => CURRENT_YEAR - index,
)

/** 项目作用域：仅 projectScoped 路由读取 projectKey。 */
const projectKey = computed<string | null>(() => {
  if (route.meta.projectScoped !== true) {
    return null
  }
  const value = route.params.projectKey
  return typeof value === 'string' && value ? value : null
})

/** 年份以 URL query 为唯一事实来源；非法值回落到当前年。 */
const selectedYear = computed<number>({
  get: () => {
    const raw = route.query.year
    const text = Array.isArray(raw) ? raw[0] : raw
    const value = typeof text === 'string' ? Number(text) : Number.NaN
    return Number.isInteger(value) && value >= MIN_YEAR && value <= CURRENT_YEAR
      ? value
      : CURRENT_YEAR
  },
  set: (year) => {
    void router.replace({ query: { ...route.query, year: String(year) } })
  },
})

const rangeFrom = computed(() => `${selectedYear.value}-01`)
const rangeTo = computed(() => `${selectedYear.value}-12`)

/** 验收统计按提交时间过滤，使用完整 ISO 日期（接口参数为 LocalDate）。 */
const verificationFrom = computed(() => `${selectedYear.value}-01-01`)
const verificationTo = computed(() => `${selectedYear.value}-12-31`)

// ---------------------------------------------------------------------------
// 查询
// ---------------------------------------------------------------------------
/**
 * 下拉默认候选：服务端按 updated_at 倒序返回前 20 个，不代表项目全量；
 * 其余项目通过 `remote-method` 按 key / 名称搜索。
 */
const { data: projectPage, isPending: projectsPending } = useQuery({
  queryKey: qk.projects({ status: 'ACTIVE', page: 1, size: DEFAULT_PROJECT_LIMIT }),
  queryFn: () => listProjects({ status: 'ACTIVE', page: 1, size: DEFAULT_PROJECT_LIMIT }),
  enabled: computed(() => auth.isAuthenticated),
})

const projectSearchKeyword = ref('')
const trimmedProjectKeyword = computed(() => projectSearchKeyword.value.trim())
const searchingProjects = computed(() => trimmedProjectKeyword.value.length > 0)

/** 服务端搜索：覆盖全部 ACTIVE 项目，不受默认 20 条限制。 */
const { data: projectSearchPage, isFetching: projectSearchPending } = useQuery({
  queryKey: computed(() =>
    qk.projects({
      status: 'ACTIVE',
      keyword: trimmedProjectKeyword.value,
      page: 1,
      size: PROJECT_SEARCH_LIMIT,
    }),
  ),
  queryFn: () =>
    listProjects({
      status: 'ACTIVE',
      keyword: trimmedProjectKeyword.value,
      page: 1,
      size: PROJECT_SEARCH_LIMIT,
    }),
  enabled: computed(() => auth.isAuthenticated && searchingProjects.value),
  placeholderData: keepPreviousData,
})

/** el-select 远端搜索回调；300ms 防抖由组件的 debounce 属性保证。 */
function onProjectSearch(query: string): void {
  projectSearchKeyword.value = query
}

const projectSelectLoading = computed(
  () => projectsPending.value || (searchingProjects.value && projectSearchPending.value),
)

/** 当前项目可能不在 ACTIVE 列表（例如归档只读），单独取详情用于下拉展示。 */
const { data: currentProject } = useQuery({
  queryKey: computed(() => qk.project(projectKey.value ?? '')),
  queryFn: () => fetchProject(projectKey.value ?? ''),
  enabled: computed(() => Boolean(projectKey.value)),
})

const {
  data: monthlyData,
  isPending: monthlyPending,
  isError: monthlyError,
  refetch: refetchMonthly,
} = useQuery({
  queryKey: computed(() => qk.statsMonthly(projectKey.value, rangeFrom.value, rangeTo.value)),
  queryFn: () =>
    fetchMonthlyStats({
      projectKey: projectKey.value,
      from: rangeFrom.value,
      to: rangeTo.value,
    }),
  enabled: computed(() => auth.isAuthenticated),
})

const {
  data: annualData,
  isPending: annualPending,
  isError: annualError,
  refetch: refetchAnnual,
} = useQuery({
  queryKey: computed(() => qk.statsAnnual(projectKey.value, selectedYear.value)),
  queryFn: () => fetchAnnualStats({ projectKey: projectKey.value, year: selectedYear.value }),
  enabled: computed(() => auth.isAuthenticated),
})

const {
  data: cycleData,
  isPending: cyclePending,
  isError: cycleError,
  refetch: refetchCycle,
} = useQuery({
  queryKey: computed(() => qk.statsCycle(projectKey.value, rangeFrom.value, rangeTo.value)),
  queryFn: () =>
    fetchCycleStats({
      projectKey: projectKey.value,
      from: rangeFrom.value,
      to: rangeTo.value,
    }),
  enabled: computed(() => auth.isAuthenticated),
})

const {
  data: overdueData,
  isPending: overduePending,
  isError: overdueError,
  refetch: refetchOverdue,
} = useQuery({
  queryKey: computed(() => qk.statsOverdue(projectKey.value)),
  queryFn: () => fetchOverdueStats({ projectKey: projectKey.value }),
  enabled: computed(() => auth.isAuthenticated),
})

const {
  data: worklogData,
  isPending: worklogPending,
  isError: worklogError,
  refetch: refetchWorklog,
} = useQuery({
  queryKey: computed(() => qk.statsWorklogs(projectKey.value, selectedYear.value)),
  queryFn: () => fetchWorklogStats({ projectKey: projectKey.value, year: selectedYear.value }),
  enabled: computed(() => auth.isAuthenticated),
})

const monthly = computed<MonthlyStatsResponse | null>(() => monthlyData.value ?? null)
const annual = computed<AnnualStatsResponse | null>(() => annualData.value ?? null)
const cycle = computed<CycleStatsResponse | null>(() => cycleData.value ?? null)
const overdue = computed<OverdueStatsResponse | null>(() => overdueData.value ?? null)
const worklog = computed(() => worklogData.value ?? null)

const {
  data: verificationData,
  isPending: verificationPending,
} = useQuery({
  queryKey: computed(() =>
    qk.statsVerification(
      projectKey.value ?? '',
      verificationFrom.value,
      verificationTo.value,
    ),
  ),
  queryFn: () =>
    fetchVerificationStats(projectKey.value ?? '', {
      from: verificationFrom.value,
      to: verificationTo.value,
    }),
  enabled: computed(() => auth.isAuthenticated && Boolean(projectKey.value)),
})
const verification = computed(() => verificationData.value ?? null)

const isInitialLoading = computed(
  () =>
    monthlyPending.value ||
    annualPending.value ||
    cyclePending.value ||
    overduePending.value ||
    worklogPending.value,
)
const hasError = computed(
  () =>
    monthlyError.value ||
    annualError.value ||
    cycleError.value ||
    overdueError.value ||
    worklogError.value,
)

async function retryAll(): Promise<void> {
  await Promise.all([
    refetchMonthly(),
    refetchAnnual(),
    refetchCycle(),
    refetchOverdue(),
    refetchWorklog(),
  ])
}

const calcVersion = computed<number | null>(
  () =>
    monthly.value?.calcVersion ??
    annual.value?.calcVersion ??
    cycle.value?.calcVersion ??
    overdue.value?.calcVersion ??
    worklog.value?.calcVersion ??
    null,
)

/** 报表分区：概览 / 趋势与周期 / 月度明细 / 口径说明，避免单页长滚动。 */
const activeSection = ref('overview')

const hasAnyData = computed(() => {
  const months = monthly.value?.months ?? []
  if (
    months.some(
      (month) =>
        month.newCnt > 0 ||
        month.doneCnt > 0 ||
        month.doneItemCnt > 0 ||
        month.openingCnt > 0 ||
        month.overdueCnt > 0,
    )
  ) {
    return true
  }
  if (
    annual.value &&
    (annual.value.totals.newCnt > 0 ||
      annual.value.totals.doneCnt > 0 ||
      annual.value.totals.doneItemCnt > 0)
  ) {
    return true
  }
  if ((cycle.value?.overall.count ?? 0) > 0) {
    return true
  }
  if ((worklog.value?.totals.totalHours ?? 0) > 0 || (worklog.value?.totals.worklogCount ?? 0) > 0) {
    return true
  }
  return Boolean(overdue.value && (overdue.value.count > 0 || overdue.value.openTotal > 0))
})

// ---------------------------------------------------------------------------
// 项目 / 年份切换
// ---------------------------------------------------------------------------
/** 搜索结果优先；未搜索时为「当前项目 + 默认前 20 个」，不再假设列表等于全量。 */
const projectOptions = computed<ProjectOption[]>(() => {
  if (searchingProjects.value) {
    return (projectSearchPage.value?.list ?? []).map((project) => ({
      key: project.key,
      name: project.name,
    }))
  }
  const key = projectKey.value
  return buildProjectOptions(
    (projectPage.value?.list ?? []).map((project) => ({
      key: project.key,
      name: project.name,
    })),
    key ? { key, name: currentProject.value?.name ?? key } : null,
  )
})

const selectedProject = computed(() => projectKey.value ?? 'ALL')

/** 项目作用域下完成率卡只展示当前项目；全局页展示默认前 20 个（面板内再排序/截断）。 */
const scopedProjects = computed(() => {
  const list = projectPage.value?.list ?? []
  const key = projectKey.value
  if (!key) {
    return list
  }
  const matched = list.find((project) => project.key === key)
  if (matched) {
    return [matched]
  }
  return currentProject.value ? [currentProject.value] : []
})

function onProjectChange(value: unknown): void {
  if (typeof value !== 'string' || value === selectedProject.value) {
    return
  }
  const query = { ...route.query, year: String(selectedYear.value) }
  if (value === 'ALL') {
    void router.push({ name: 'stats', query })
    return
  }
  void router.push({ name: 'project-stats', params: { projectKey: value }, query })
}

function onYearChange(value: unknown): void {
  if (typeof value !== 'number' || value === selectedYear.value) {
    return
  }
  selectedYear.value = value
}

// ---------------------------------------------------------------------------
// KPI
// ---------------------------------------------------------------------------
const monthPoints = computed(() => monthly.value?.months ?? [])

const doneSpark = computed(() =>
  sparklinePoints(
    monthPoints.value.map((month) => month.doneCnt),
    64,
    22,
  ),
)
const newSpark = computed(() =>
  sparklinePoints(
    monthPoints.value.map((month) => month.newCnt),
    64,
    22,
  ),
)
const rateSpark = computed(() =>
  sparklinePoints(
    monthPoints.value
      .map((month) => month.doneRate)
      .filter((value): value is number => value !== null),
    64,
    22,
  ),
)
const cycleSpark = computed(() =>
  sparklinePoints(
    monthPoints.value
      .map((month) => month.medianCycleHours)
      .filter((value): value is number => value !== null),
    64,
    22,
  ),
)
const overdueSpark = computed(() =>
  sparklinePoints(
    monthPoints.value.map((month) => month.overdueCnt),
    64,
    22,
  ),
)

const kpis = computed<KpiCardItem[]>(() => {
  const values = deriveKpis(annual.value, cycle.value, overdue.value)
  const duration = durationParts(values.medianCycleHours)
  return [
    {
      key: 'done',
      label: '年度完成',
      value: formatStatCount(values.doneCnt),
      unit: '项',
      sub: '完成次数（重开再完成计两次）',
      tooltip: '按完成时间归属，重开后再完成计两次（FR-STAT-05）',
      spark: doneSpark.value,
      sparkColor: 'var(--chart-1)',
    },
    {
      key: 'new',
      label: '年度新增',
      value: formatStatCount(values.newCnt),
      unit: '项',
      sub: '按创建时间归属',
      spark: newSpark.value,
      sparkColor: 'var(--chart-2)',
    },
    {
      key: 'rate',
      label: '年度完成率',
      value: formatPercent(values.doneRate),
      sub: '去重完成项数 ÷（期初未完成 + 新增）',
      tooltip: '完成率 = 当期去重完成工作项数 ÷（期初未完成 + 当期新增），上限 100%',
      spark: rateSpark.value,
      sparkColor: 'var(--chart-3)',
    },
    {
      key: 'cycle',
      label: '平均周期（中位数）',
      value: duration.value,
      unit: duration.unit,
      sub: '创建 → 最终完成',
      tooltip: '创建到最终完成，按类型取中位数；重开的中间完成不计入（FR-STAT-04）',
      spark: cycleSpark.value,
      sparkColor: 'var(--chart-ink)',
    },
    {
      key: 'overdue',
      label: '逾期工作项',
      value: formatStatCount(values.overdueCount),
      unit: '项',
      sub: `逾期率 ${formatPercent(values.overdueRate)} · 未完成 ${formatStatCount(values.overdueOpenTotal)}`,
      tooltip: '逾期 = 未完成且 due_date < 今天；逾期率 = 逾期数 ÷ 当前未完成数（FR-STAT-06）',
      tone: 'danger',
      spark: overdueSpark.value,
      sparkColor: 'var(--danger)',
    },
  ]
})

// ---------------------------------------------------------------------------
// 管理员重建（二次确认；成功后失效全部 stats*）
// ---------------------------------------------------------------------------
/** 全局范围按 ACTIVE 项目总数确认；项目页只重建当前项目。 */
const rebuildProjectCount = computed(() =>
  projectKey.value ? 1 : (projectPage.value?.total ?? projectOptions.value.length),
)

let rebuildStartedAt = 0

const { mutate: mutateRebuild, isPending: rebuildPending } = useMutation({
  mutationFn: () => {
    rebuildStartedAt = Date.now()
    return rebuildStats(projectKey.value ? { projectKey: projectKey.value } : {})
  },
  onSuccess: (data) => {
    invalidateStats(queryClient)
    ElMessage.success(statsRebuildSuccessMessage(data.calcVersion, Date.now() - rebuildStartedAt))
  },
  onError: (error) => {
    // 重建请求带 silentError，拦截器只归一化错误，这里按分支给出可操作提示。
    const notice = statsRebuildErrorNotice(error)
    if (notice.level === 'warning') {
      ElMessage.warning(notice.message)
    } else {
      ElMessage.error(notice.message)
    }
  },
})

async function onRebuild(): Promise<void> {
  if (rebuildPending.value) {
    return
  }
  try {
    await ElMessageBox.confirm(
      statsRebuildConfirmMessage(projectKey.value, rebuildProjectCount.value),
      '重建统计',
      { type: 'warning', confirmButtonText: '确认重建', cancelButtonText: '取消' },
    )
  } catch {
    return
  }
  mutateRebuild()
}

// ---------------------------------------------------------------------------
// CSV 导出（P6 / FR-EXPORT-01）
// ---------------------------------------------------------------------------
const exportPending = ref(false)

async function runExport(type: 'monthly' | 'annual'): Promise<void> {
  if (exportPending.value) {
    return
  }
  exportPending.value = true
  try {
    await exportStatsCsv({
      type,
      year: selectedYear.value,
      // 全局页 projectKey 为 null，导出参数中不发送 project。
      projectKey: projectKey.value,
    })
    ElMessage.success('导出已开始')
  } catch {
    // 失败提示由 downloadCsv 按后端 code 统一展示，这里只负责结束 loading。
  } finally {
    exportPending.value = false
  }
}

function onExportCommand(command: unknown): void {
  if (command === 'monthly' || command === 'annual') {
    void runExport(command)
  }
}
</script>

<template>
  <div class="stats-page">
    <div class="stats-head">
      <div class="stats-head__main">
        <h1 class="stats-head__title">统计报表</h1>
        <div class="stats-head__sub">
          口径固定为 Asia/Shanghai，按完成时间归属月份；口径变更需版本化
        </div>
      </div>

      <div class="stats-head__filters">
        <el-select
          :model-value="selectedProject"
          :loading="projectSelectLoading"
          filterable
          remote
          remote-show-suffix
          :remote-method="onProjectSearch"
          :debounce="300"
          no-match-text="无匹配项"
          style="width: 224px"
          aria-label="切换项目"
          @change="onProjectChange"
        >
          <el-option label="全部项目" value="ALL" />
          <el-option
            v-for="project in projectOptions"
            :key="project.key"
            :label="`${project.key} · ${project.name}`"
            :value="project.key"
          />
        </el-select>

        <el-select
          :model-value="selectedYear"
          filterable
          no-match-text="无匹配项"
          class="stats-head__year"
          aria-label="切换年份"
          @change="onYearChange"
        >
          <el-option
            v-for="year in YEAR_OPTIONS"
            :key="year"
            :label="`${year} 年`"
            :value="year"
          />
        </el-select>

        <el-button
          v-if="auth.isSystemAdmin"
          :loading="rebuildPending"
          :disabled="rebuildPending"
          @click="onRebuild"
        >
          <span class="i-carbon-renew text-[14px]" style="margin-right: 4px" />
          重建统计
        </el-button>

        <el-dropdown trigger="click" :disabled="exportPending" @command="onExportCommand">
          <el-button :loading="exportPending">
            <span class="i-carbon-download text-[14px]" style="margin-right: 4px" />
            导出 CSV
            <span class="i-carbon-chevron-down text-[12px]" style="margin-left: 4px" />
          </el-button>
          <template #dropdown>
            <el-dropdown-menu>
              <el-dropdown-item command="monthly">月报 CSV</el-dropdown-item>
              <el-dropdown-item command="annual">年报 CSV</el-dropdown-item>
            </el-dropdown-menu>
          </template>
        </el-dropdown>
      </div>
    </div>

    <div v-if="isInitialLoading" class="stats-skeleton" aria-busy="true" aria-label="统计加载中">
      <div class="stats-skeleton__row">
        <div v-for="index in 5" :key="index" class="stats-skeleton__card" />
      </div>
      <div class="chart-grid">
        <div class="stats-skeleton__block" />
        <div class="stats-skeleton__block stats-skeleton__block--sm" />
      </div>
      <div class="chart-grid chart-grid--even">
        <div class="stats-skeleton__block stats-skeleton__block--sm" />
        <div class="stats-skeleton__block stats-skeleton__block--sm" />
      </div>
      <div class="stats-skeleton__block" />
    </div>

    <div v-else-if="hasError" class="stats-error">
      <el-alert
        type="error"
        show-icon
        :closable="false"
        title="统计加载失败"
        description="请检查网络或稍后重试；若持续失败，请联系系统管理员。"
      />
      <el-button style="margin-top: 8px" @click="retryAll">重试</el-button>
    </div>

    <div v-else-if="!hasAnyData" class="stats-empty">
      <div class="stats-empty__title">所选范围暂无统计数据</div>
      <div class="stats-empty__sub">可切换项目或年份后重试；口径说明见下方。</div>
    </div>

    <template v-else>
      <el-tabs v-model="activeSection" class="stats-tabs">
        <el-tab-pane label="概览" name="overview">
          <StatsKpiCards :items="kpis" />
          <div class="chart-grid">
            <MonthlyBarChart :months="monthly?.months ?? []" :year="selectedYear" />
            <ProjectRatePanel
              :projects="scopedProjects"
              :overdue="overdue"
              :show-limit-note="!projectKey && (projectPage?.total ?? 0) > RATE_PANEL_LIMIT"
            />
          </div>
        </el-tab-pane>

        <el-tab-pane label="趋势与周期" name="trend">
          <div class="chart-grid chart-grid--even">
            <AnnualLineChart :years="annual?.years ?? []" :year="selectedYear" />
            <CyclePanel :cycle="cycle" />
          </div>
          <VerificationPanel
            v-if="projectKey"
            class="verification-stats-panel"
            :stats="verification"
            :pending="verificationPending"
          />
        </el-tab-pane>

        <el-tab-pane label="工时分析" name="worklogs">
          <WorklogStatsPanel
            :stats="worklog"
            :pending="worklogPending"
            :show-project-breakdown="!projectKey"
          />
        </el-tab-pane>

        <el-tab-pane label="月度明细" name="detail">
          <MonthlyDetailTable :months="monthly?.months ?? []" />
        </el-tab-pane>

        <el-tab-pane label="口径说明" name="method">
          <StatsMethodNote :calc-version="calcVersion" />
        </el-tab-pane>
      </el-tabs>
    </template>
  </div>
</template>