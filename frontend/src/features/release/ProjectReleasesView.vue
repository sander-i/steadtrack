<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useMutation, useQuery, useQueryClient } from '@tanstack/vue-query'
import { ElMessage, ElMessageBox } from 'element-plus'
import { fetchProjectRole } from '@/api/projects'
import { qk, iterationStageKeys } from '@/api/queryKeys'
import { listIterationStageSettings, type IterationStageSetting } from '@/api/iterations'
import {
  allowsManifestMutation,
  cancelJointIteration,
  fetchJointIteration,
  fetchProjectReleasePolicy,
  fetchPublishQueue,
  listJointIterations,
  listReleaseCandidates,
  type DeliveryCandidateResponse,
  type JointIterationDetailResponse,
  type JointIterationStatus,
  type JointIterationSummaryResponse,
} from '@/api/releases'
import SegmentedControl, { type SegmentOption } from '@/components/ui/SegmentedControl.vue'
import { isArchivedProject, roleAllows } from '@/features/project/projectPermissions'
import { useProjectContext } from '@/features/project/useProjectContext'
import CreateReleaseDialog from './CreateReleaseDialog.vue'
import ManualCandidateDialog from './ManualCandidateDialog.vue'
import ReleaseCandidatesTab from './ReleaseCandidatesTab.vue'
import ReleasePipelineStepper from './ReleasePipelineStepper.vue'
import ReleaseQueueBar from './ReleaseQueueBar.vue'
import RollbackConfirmDialog, { type RollbackTargetInfo } from './RollbackConfirmDialog.vue'
import {
  RELEASE_POLL_INTERVAL_MS,
  deriveGitLabBranchUrl,
  formatBranchShortName,
  formatReleaseDateTime,
  jointIterationStatusText,
  jointIterationStatusTone,
  manifestRevisionStatusText,
  normalizeBranchName,
  resolveReleaseErrorMessage,
  riskLevelText,
  riskLevelTone,
  safeExternalUrl,
} from './releaseFormat'
import {
  groupReleasesByEnvironment,
  releaseStageBadge,
  type ReleaseEnvironmentGroup,
} from './releaseEnvironments'
import { releaseKeys, rememberReleaseKey } from './releaseQueryKeys'
import { useReleaseBranches } from './useReleaseBranches'

type ReleaseWorkspaceTab = 'candidates' | 'active' | 'history'

const ACTIVE_STATUSES: readonly JointIterationStatus[] = [
  'DRAFT',
  'ACTIVE',
  'FROZEN',
  'QUEUED',
  'PUBLISHING',
]
const HISTORY_STATUSES: readonly JointIterationStatus[] = [
  'PUBLISHED',
  'ROLLED_BACK',
  'CANCELED',
]

function parseTab(value: unknown): ReleaseWorkspaceTab {
  if (value === 'active' || value === 'history' || value === 'candidates') {
    return value
  }
  return 'candidates'
}

const route = useRoute()
const router = useRouter()
const queryClient = useQueryClient()
const { projectKey, project } = useProjectContext()

const isArchived = computed(() => isArchivedProject(project.value))

const roleQuery = useQuery({
  queryKey: computed(() => qk.projectRole(projectKey.value)),
  queryFn: () => fetchProjectRole(projectKey.value),
  enabled: computed(() => Boolean(projectKey.value)),
})

const canManage = computed(
  () => !isArchived.value && roleAllows(roleQuery.data.value?.role, 'MANAGE_PROJECT'),
)

const policyQuery = useQuery({
  queryKey: computed(() => releaseKeys.policy(projectKey.value)),
  queryFn: () => fetchProjectReleasePolicy(projectKey.value, { silentError: true }),
  enabled: computed(() => Boolean(projectKey.value)),
  retry: false,
})

const activeTab = computed<ReleaseWorkspaceTab>(() => parseTab(route.query.tab))

const initialCandidateKeyword = computed(() =>
  typeof route.query.q === 'string' ? route.query.q.trim() : '',
)

function setActiveTab(next: string): void {
  const parsed = parseTab(next)
  if (parsed === activeTab.value) {
    return
  }
  const query = { ...route.query }
  if (parsed === 'candidates') {
    delete query.tab
  } else {
    query.tab = parsed
  }
  void router.replace({ query })
}

// ---------------------------------------------------------------------------
// 自动刷新控制（队列或进行中集合活跃时周期同步）
// ---------------------------------------------------------------------------
const isPageVisible = ref(
  typeof document === 'undefined' ? true : document.visibilityState !== 'hidden',
)
const autoRefreshEnabled = ref(true)

function handleVisibilityChange(): void {
  isPageVisible.value = document.visibilityState !== 'hidden'
}

onMounted(() => {
  if (typeof document !== 'undefined') {
    document.addEventListener('visibilitychange', handleVisibilityChange)
  }
})

onBeforeUnmount(() => {
  if (typeof document !== 'undefined') {
    document.removeEventListener('visibilitychange', handleVisibilityChange)
  }
})

const pollInterval = computed<number | false>(() =>
  autoRefreshEnabled.value && isPageVisible.value ? RELEASE_POLL_INTERVAL_MS : false,
)

const branchesQuery = useReleaseBranches(
  () => projectKey.value,
  () => true,
  () => Boolean(pollInterval.value),
)
const manualBaseBranch = ref('')
watch(projectKey, () => {
  manualBaseBranch.value = ''
})
const selectedBaseBranch = computed({
  get: () =>
    manualBaseBranch.value ||
    normalizeBranchName(policyQuery.data.value?.defaultBaseRef) ||
    normalizeBranchName(branchesQuery.data.value?.defaultBranch) ||
    'main',
  set: (value: string) => {
    manualBaseBranch.value = normalizeBranchName(value)
  },
})

// ---------------------------------------------------------------------------
// 队列、候选池、进行中集合、发布历史查询
// ---------------------------------------------------------------------------
const queueQuery = useQuery({
  queryKey: computed(() =>
    releaseKeys.queue(projectKey.value, { baseRef: selectedBaseBranch.value }),
  ),
  queryFn: () =>
    fetchPublishQueue(
      projectKey.value,
      { baseRef: selectedBaseBranch.value },
      { silentError: true },
    ),
  enabled: computed(() =>
    Boolean(projectKey.value) && (Boolean(manualBaseBranch.value) || !policyQuery.isPending.value),
  ),
  refetchInterval: pollInterval,
  refetchIntervalInBackground: false,
})

const candidatesQuery = useQuery({
  queryKey: computed(() => releaseKeys.candidates(projectKey.value, { status: 'ALL' })),
  queryFn: () =>
    listReleaseCandidates(projectKey.value, { status: 'ALL' }, { silentError: true }),
  enabled: computed(() => Boolean(projectKey.value)),
  refetchInterval: pollInterval,
  refetchIntervalInBackground: false,
})

const activeListQuery = useQuery({
  queryKey: computed(() =>
    releaseKeys.list(projectKey.value, { status: ACTIVE_STATUSES, page: 1, size: 50 }),
  ),
  queryFn: () =>
    listJointIterations(
      projectKey.value,
      { status: ACTIVE_STATUSES, page: 1, size: 50 },
      { silentError: true },
    ),
  enabled: computed(() => Boolean(projectKey.value)),
  refetchInterval: pollInterval,
  refetchIntervalInBackground: false,
})

const historyPage = ref(1)
const historyPageSize = ref(20)
const historyKeyword = ref('')

watch(historyKeyword, () => {
  historyPage.value = 1
})

const historyListQuery = useQuery({
  queryKey: computed(() =>
    releaseKeys.list(projectKey.value, {
      status: HISTORY_STATUSES,
      q: historyKeyword.value,
      page: historyPage.value,
      size: historyPageSize.value,
    }),
  ),
  queryFn: () =>
    listJointIterations(
      projectKey.value,
      {
        status: HISTORY_STATUSES,
        q: historyKeyword.value || undefined,
        page: historyPage.value,
        size: historyPageSize.value,
      },
      { silentError: true },
    ),
  enabled: computed(() => Boolean(projectKey.value)),
})

const stageSettingsQuery = useQuery({
  queryKey: computed(() => iterationStageKeys.settings(projectKey.value)),
  queryFn: () => listIterationStageSettings(projectKey.value),
  enabled: computed(() => Boolean(projectKey.value)),
  retry: false,
})

const stageSettings = computed<IterationStageSetting[] | undefined>(
  () => stageSettingsQuery.data.value?.stages,
)

const candidates = computed<DeliveryCandidateResponse[]>(
  () => candidatesQuery.data.value ?? [],
)
const availableCandidatesCount = computed(
  () =>
    candidates.value.filter(
      (item) => item.status === 'AVAILABLE' && !item.activeJointIterationId,
    ).length,
)

const activeReleases = computed<JointIterationSummaryResponse[]>(
  () => activeListQuery.data.value?.list ?? [],
)
const joinableReleases = computed<JointIterationSummaryResponse[]>(() =>
  activeReleases.value.filter((item) => allowsManifestMutation(item.status)),
)

const historyReleases = computed<JointIterationSummaryResponse[]>(
  () => historyListQuery.data.value?.list ?? [],
)
const historyTotal = computed<number>(
  () => historyListQuery.data.value?.total ?? 0,
)

watch(
  [activeReleases, historyReleases],
  ([active, history]) => {
    for (const item of active) {
      rememberReleaseKey(item.id, item.jointIterationKey)
    }
    for (const item of history) {
      rememberReleaseKey(item.id, item.jointIterationKey)
    }
  },
  { immediate: true },
)

// ---------------------------------------------------------------------------
// 环境分组与筛选（环境复用项目迭代阶段设置）
// ---------------------------------------------------------------------------
const environmentFilter = ref<string>('ALL')

const activeEnvGroups = computed<ReleaseEnvironmentGroup<JointIterationSummaryResponse>[]>(
  () => groupReleasesByEnvironment(activeReleases.value, stageSettings.value),
)

const environmentFilterOptions = computed(() => [
  { key: 'ALL', label: '全部环境' },
  ...activeEnvGroups.value.map((group) => ({ key: group.key, label: group.label })),
])

const visibleActiveEnvGroups = computed(() =>
  environmentFilter.value === 'ALL'
    ? activeEnvGroups.value
    : activeEnvGroups.value.filter((group) => group.key === environmentFilter.value),
)

watch(projectKey, () => {
  environmentFilter.value = 'ALL'
})

watch(activeEnvGroups, (groups) => {
  if (environmentFilter.value !== 'ALL' && !groups.some((g) => g.key === environmentFilter.value)) {
    environmentFilter.value = 'ALL'
  }
})

/** 卡片 GitLab 外链映射（仅来自当前版本数据，不猜测域名）。 */
const releaseGitLabLinks = computed<Record<string, { mrUrl: string; branchUrl: string }>>(() => {
  const map: Record<string, { mrUrl: string; branchUrl: string }> = {}
  for (const item of [...activeReleases.value, ...historyReleases.value]) {
    const mrUrl = safeExternalUrl(item.currentRevisionMrUrl)
    map[item.id] = {
      mrUrl,
      branchUrl: deriveGitLabBranchUrl(item.currentRevisionMrUrl, item.currentRevisionIntegrationBranch),
    }
  }
  return map
})

function stageBadgeOf(item: JointIterationSummaryResponse) {
  return releaseStageBadge(item.iterationStage, stageSettings.value)
}

const localBranches = computed(() => [
  normalizeBranchName(policyQuery.data.value?.defaultBaseRef),
  ...activeReleases.value.map((item) => item.baseRef),
  ...historyReleases.value.map((item) => item.baseRef),
])

const tabOptions = computed<SegmentOption[]>(() => [
  {
    value: 'candidates',
    label: '候选池',
    badge: availableCandidatesCount.value > 0 ? availableCandidatesCount.value : null,
    badgeTone: 'default',
    dataTest: 'release-tab-candidates',
  },
  {
    value: 'active',
    label: '进行中',
    badge: activeReleases.value.length > 0 ? activeReleases.value.length : null,
    badgeTone: activeReleases.value.some((item) => item.unresolvedConflictCount > 0 || item.baseDrifted)
      ? 'warn'
      : 'ok',
    dataTest: 'release-tab-active',
  },
  {
    value: 'history',
    label: '发布历史',
    dataTest: 'release-tab-history',
  },
])

const isRefreshing = computed(
  () =>
    branchesQuery.isFetching.value ||
    queueQuery.isFetching.value ||
    candidatesQuery.isFetching.value ||
    activeListQuery.isFetching.value ||
    historyListQuery.isFetching.value,
)

async function refreshAll(): Promise<void> {
  await queryClient.invalidateQueries({ queryKey: releaseKeys.all(projectKey.value) })
}

function refreshQueue(): void {
  void queueQuery.refetch()
  void branchesQuery.refetch()
}

// ---------------------------------------------------------------------------
// 弹窗与操作处理
// ---------------------------------------------------------------------------
const manualDialogVisible = ref(false)
const releaseDialogVisible = ref(false)
const releaseDialogMode = ref<'create' | 'join'>('create')
const dialogCandidates = ref<DeliveryCandidateResponse[]>([])

const rollbackDialogVisible = ref(false)
const rollbackTarget = ref<RollbackTargetInfo | null>(null)
const loadingRollbackId = ref<string | null>(null)

function openCreateDialog(selected: DeliveryCandidateResponse[]): void {
  dialogCandidates.value = selected
  releaseDialogMode.value = 'create'
  releaseDialogVisible.value = true
}

function openJoinDialog(selected: DeliveryCandidateResponse[]): void {
  dialogCandidates.value = selected
  releaseDialogMode.value = 'join'
  releaseDialogVisible.value = true
}

function openReleaseDetail(releaseId: string): void {
  void router.push({
    name: 'project-release-detail',
    params: { projectKey: projectKey.value, releaseId },
  })
}

function goToSettings(): void {
  void router.push({
    name: 'project-settings',
    params: { projectKey: projectKey.value },
    query: { tab: 'release' },
  })
}

async function onCandidateRegistered(): Promise<void> {
  await queryClient.invalidateQueries({ queryKey: releaseKeys.candidatesRoot(projectKey.value) })
}

async function onReleaseCompleted(detail: JointIterationDetailResponse): Promise<void> {
  await refreshAll()
  openReleaseDetail(detail.id)
}

const cancelMutation = useMutation({
  mutationFn: (variables: { releaseId: string; reason: string }) =>
    cancelJointIteration(
      projectKey.value,
      variables.releaseId,
      { reason: variables.reason },
      { silentError: true },
    ),
  onSuccess: async (detail) => {
    ElMessage.success(`已取消联合迭代集 ${detail.jointIterationKey}，成员已释放回候选池`)
    await refreshAll()
  },
  onError: (error) => {
    ElMessage.error(resolveReleaseErrorMessage(error, '取消联合迭代集失败'))
  },
})

async function handleCancelRelease(item: JointIterationSummaryResponse): Promise<void> {
  try {
    const promptResult: unknown = await ElMessageBox.prompt(
      `取消联合迭代集 ${item.jointIterationKey}（${item.title}）后，将立即释放全部成员排他所有权并关闭关联集成分支 MR。请输入取消原因：`,
      '确认取消联合迭代集',
      {
        type: 'warning',
        confirmButtonText: '确认取消',
        cancelButtonText: '返回',
        inputPlaceholder: '可选：说明取消原因',
      },
    )
    const reason =
      typeof promptResult === 'string'
        ? promptResult
        : typeof promptResult === 'object' && promptResult !== null && 'value' in promptResult
          ? String((promptResult as { value?: unknown }).value ?? '')
          : ''
    cancelMutation.mutate({ releaseId: item.id, reason: reason.trim() || '人工取消联合迭代集' })
  } catch {
    // 用户放弃取消
  }
}

async function openRollbackFromHistory(item: JointIterationSummaryResponse): Promise<void> {
  if (loadingRollbackId.value) {
    return
  }
  loadingRollbackId.value = item.id
  try {
    const detail = await fetchJointIteration(projectKey.value, item.id, {}, { silentError: true })
    const snapshot = detail.releaseSnapshot
    rollbackTarget.value = {
      id: item.id,
      jointIterationKey: item.jointIterationKey,
      title: item.title,
      releaseTag: snapshot?.releaseTag ?? item.releaseTag,
      releaseCommitSha: snapshot?.releaseCommitSha ?? null,
      releaseArtifactRef: snapshot?.releaseArtifactRef ?? item.releaseArtifactRef,
      rollbackMode: snapshot?.rollbackMode ?? 'STANDARD_REVERT',
    }
    rollbackDialogVisible.value = true
  } catch (error) {
    ElMessage.error(
      resolveReleaseErrorMessage(error, '加载发布快照详情失败，请进入详情页核对后再回滚'),
    )
  } finally {
    loadingRollbackId.value = null
  }
}

async function onRolledBack(): Promise<void> {
  await refreshAll()
}

const activeErrorMessage = computed(() =>
  activeListQuery.isError.value
    ? resolveReleaseErrorMessage(activeListQuery.error.value, '加载进行中的联合迭代集失败')
    : '',
)

const historyErrorMessage = computed(() =>
  historyListQuery.isError.value
    ? resolveReleaseErrorMessage(historyListQuery.error.value, '加载发布历史失败')
    : '',
)

const queueErrorMessage = computed(() =>
  queueQuery.isError.value
    ? resolveReleaseErrorMessage(queueQuery.error.value, '加载串行发布队列失败')
    : '',
)

const candidatesErrorMessage = computed(() =>
  candidatesQuery.isError.value
    ? resolveReleaseErrorMessage(candidatesQuery.error.value, '加载待集成候选池失败')
    : '',
)

/** 最近一条已发布记录才优先标识可回滚（服务端也会校验回滚前提）。 */
const latestPublishedId = computed<string | null>(() => {
  const firstPublished = historyReleases.value.find((item) => item.status === 'PUBLISHED')
  return firstPublished?.id ?? null
})
</script>

<template>
  <section class="releases-page" data-test="project-releases-page">
    <header class="page-head">
      <div class="page-head__main">
        <h1 class="page-title">联合迭代发布</h1>
        <p class="page-sub">
          项目「{{ project?.name ?? projectKey }}」统一发布编排台 · 管理待集成交付单元、不可变清单版本、串行发布队列与整体回滚。
        </p>
      </div>
      <div class="page-head__actions">
        <el-button
          size="small"
          plain
          data-test="releases-auto-refresh-toggle"
          @click="autoRefreshEnabled = !autoRefreshEnabled"
        >
          {{ autoRefreshEnabled ? '自动刷新：开' : '自动刷新：关' }}
        </el-button>
        <el-button
          size="small"
          :loading="isRefreshing"
          data-test="releases-refresh-btn"
          @click="refreshAll"
        >
          刷新
        </el-button>
        <el-button size="small" data-test="releases-policy-link" @click="goToSettings">
          发布策略设置
        </el-button>
      </div>
    </header>

    <el-alert
      v-if="isArchived"
      class="mb-3"
      type="info"
      show-icon
      :closable="false"
      title="项目已归档，联合迭代发布处于只读审计状态"
      data-test="releases-archived-alert"
    />

    <!-- 顶部：目标分支串行发布队列条 -->
    <ReleaseQueueBar
      v-model:base-branch="selectedBaseBranch"
      :remote="branchesQuery.data.value"
      :branches-failed="branchesQuery.isError.value"
      :local-branches="localBranches"
      :queue="queueQuery.data.value"
      :loading="queueQuery.isPending.value && !queueQuery.data.value"
      :error-message="queueErrorMessage"
      @open-release="openReleaseDetail"
      @refresh="refreshQueue"
    />

    <!-- 三页签切换 -->
    <div class="releases-tabs-bar">
      <SegmentedControl
        :model-value="activeTab"
        :options="tabOptions"
        aria-label="联合迭代发布工作区页签"
        list-data-test="release-workspace-tabs"
        @update:model-value="setActiveTab"
      />
    </div>

    <!-- 页签 A：待集成候选池 -->
    <ReleaseCandidatesTab
      v-if="activeTab === 'candidates'"
      :project-key="projectKey"
      :candidates="candidates"
      :initial-keyword="initialCandidateKeyword"
      :loading="candidatesQuery.isPending.value && !candidatesQuery.data.value"
      :error-message="candidatesErrorMessage"
      :can-manage="canManage"
      :has-joinable-release="joinableReleases.length > 0"
      @create-release="openCreateDialog"
      @join-release="openJoinDialog"
      @open-manual-register="manualDialogVisible = true"
      @open-release="openReleaseDetail"
      @refresh="candidatesQuery.refetch()"
    />

    <!-- 页签 B：进行中的联合迭代集 -->
    <section v-else-if="activeTab === 'active'" class="active-tab" data-test="release-active-tab">
      <el-alert
        v-if="activeErrorMessage"
        type="error"
        show-icon
        :closable="false"
        :title="activeErrorMessage"
        data-test="active-releases-error"
      />

      <div
        v-else-if="activeListQuery.isPending.value && !activeListQuery.data.value"
        class="tab-skeleton"
        data-test="active-releases-loading"
      >
        <el-skeleton :rows="4" animated />
      </div>

      <el-empty
        v-else-if="activeReleases.length === 0"
        description="暂无进行中的联合迭代集，可在「待集成候选池」勾选工作项一键创建"
        data-test="active-releases-empty"
      >
        <el-button type="primary" plain @click="setActiveTab('candidates')">
          前往待集成候选池
        </el-button>
      </el-empty>

      <div v-else class="active-env-wrap" data-test="active-releases-list">
        <div
          v-if="environmentFilterOptions.length > 1"
          class="env-filter-bar"
          data-test="release-env-filter"
        >
          <el-button
            v-for="option in environmentFilterOptions"
            :key="option.key"
            size="small"
            :type="environmentFilter === option.key ? 'primary' : 'default'"
            :plain="environmentFilter !== option.key"
            :data-test="`release-env-filter-${option.key}`"
            @click="environmentFilter = option.key"
          >
            {{ option.label }}
          </el-button>
        </div>

        <section
          v-for="group in visibleActiveEnvGroups"
          :key="group.key"
          class="env-group"
          :data-test="`release-env-group-${group.key}`"
        >
          <h3 class="env-group__title" data-test="release-env-group-title">
            {{ group.label }}
            <span class="env-group__count">{{ group.items.length }}</span>
          </h3>

          <div class="active-cards">
        <article
          v-for="item in group.items"
          :key="item.id"
          class="release-card"
          :class="{ 'is-drifted': item.baseDrifted }"
          data-test="active-release-card"
          :data-release-id="item.id"
          :data-release-key="item.jointIterationKey"
          :data-status="item.status"
        >
          <div class="release-card__head">
            <div class="release-card__title-group">
              <code class="release-card__key" data-test="active-release-key">
                {{ item.jointIterationKey }}
              </code>
              <el-tag
                size="small"
                :type="jointIterationStatusTone(item.status)"
                data-test="active-release-status"
              >
                {{ jointIterationStatusText(item.status) }}
              </el-tag>
              <span class="release-card__rev" data-test="active-release-rev">
                r{{ item.currentRevision }}
                <template v-if="item.currentRevisionStatus">
                  · {{ manifestRevisionStatusText(item.currentRevisionStatus) }}
                </template>
              </span>
              <el-tag
                v-if="item.riskLevel"
                size="small"
                :type="riskLevelTone(item.riskLevel)"
                data-test="active-release-risk"
              >
                {{ riskLevelText(item.riskLevel) }}
              </el-tag>
              <el-tag
                v-if="stageBadgeOf(item)"
                size="small"
                :type="stageBadgeOf(item)?.tone ?? 'info'"
                data-test="active-release-env"
              >
                {{ stageBadgeOf(item)?.text }}
              </el-tag>
              <el-tag
                v-if="item.baseDrifted"
                size="small"
                type="warning"
                effect="dark"
                data-test="active-release-drift"
              >
                基线已前进
              </el-tag>
            </div>

            <div class="release-card__actions">
              <el-button
                size="small"
                type="primary"
                data-test="active-release-detail-btn"
                @click="openReleaseDetail(item.id)"
              >
                进入操作台
              </el-button>
              <el-dropdown
                v-if="canManage && item.status !== 'PUBLISHING'"
                trigger="click"
                data-test="active-release-more-dropdown"
              >
                <el-button size="small" plain data-test="active-release-more-btn">更多</el-button>
                <template #dropdown>
                  <el-dropdown-menu>
                    <el-dropdown-item
                      data-test="active-release-cancel-btn"
                      @click="handleCancelRelease(item)"
                    >
                      <span class="dropdown-danger-item">取消集合</span>
                    </el-dropdown-item>
                  </el-dropdown-menu>
                </template>
              </el-dropdown>
            </div>
          </div>

          <h3 class="release-card__title" @click="openReleaseDetail(item.id)">
            {{ item.title }}
          </h3>

          <div class="release-card__meta">
            <span>目标分支：<code>{{ formatBranchShortName(item.baseRef) }}</code></span>
            <span>成员数：{{ item.memberCount }} 项</span>
            <span v-if="item.unresolvedConflictCount > 0" class="meta-conflict">
              未解决冲突：{{ item.unresolvedConflictCount }} 项
            </span>
            <span v-if="item.queuePosition !== null">排队序号：#{{ item.queuePosition }}</span>
            <span v-if="item.iterationName">所属迭代：{{ item.iterationName }}</span>
            <span
              v-if="releaseGitLabLinks[item.id]?.mrUrl || releaseGitLabLinks[item.id]?.branchUrl"
              class="release-card__gitlab"
            >
              <a
                v-if="releaseGitLabLinks[item.id]?.mrUrl"
                :href="releaseGitLabLinks[item.id]?.mrUrl"
                target="_blank"
                rel="noopener noreferrer"
                data-test="active-release-mr-link"
              >
                GitLab MR
              </a>
              <a
                v-if="releaseGitLabLinks[item.id]?.branchUrl"
                :href="releaseGitLabLinks[item.id]?.branchUrl"
                target="_blank"
                rel="noopener noreferrer"
                data-test="active-release-branch-link"
              >
                集成分支
              </a>
            </span>
            <span>更新：{{ formatReleaseDateTime(item.updatedAt) }}</span>
          </div>

          <ReleasePipelineStepper
            :status="item.status"
            :revision-status="item.currentRevisionStatus"
            :unresolved-conflict-count="item.unresolvedConflictCount"
          />
        </article>
          </div>
        </section>
      </div>
    </section>

    <!-- 页签 C：发布历史与回滚 -->
    <section v-else class="history-tab" data-test="release-history-tab">
      <div class="history-toolbar">
        <el-input
          v-model="historyKeyword"
          class="history-search"
          size="small"
          clearable
          placeholder="按集合编号、标题或标签搜索"
          data-test="history-search-input"
          @change="historyPage = 1"
        />
      </div>

      <el-alert
        v-if="historyErrorMessage"
        type="error"
        show-icon
        :closable="false"
        :title="historyErrorMessage"
        data-test="history-releases-error"
      />

      <div
        v-else-if="historyListQuery.isPending.value && !historyListQuery.data.value"
        class="tab-skeleton"
        data-test="history-releases-loading"
      >
        <el-skeleton :rows="4" animated />
      </div>

      <el-empty
        v-else-if="historyReleases.length === 0"
        description="暂无已发布、已回滚或已取消的历史记录"
        data-test="history-releases-empty"
      />

      <div v-else class="history-table-wrap">
        <div class="table-scroll-hint">表格较宽，支持左右滑动查看</div>
        <table class="history-table" data-test="history-releases-table">
          <colgroup>
            <col style="width: 240px" />
            <col style="width: 96px" />
            <col style="width: 148px" />
            <col style="width: 250px" />
            <col style="width: 76px" />
            <col style="width: 152px" />
            <col style="width: 172px" />
          </colgroup>
          <thead>
            <tr>
              <th>集合编号 / 标题</th>
              <th>状态</th>
              <th>目标分支 &amp; 冻结版本</th>
              <th>发布标签与制品</th>
              <th>成员数</th>
              <th>发布 / 回滚时间</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            <tr
              v-for="item in historyReleases"
              :key="item.id"
              data-test="history-release-row"
              :data-release-id="item.id"
              :data-release-key="item.jointIterationKey"
              :data-status="item.status"
            >
              <td>
                <div class="history-title-cell">
                  <code class="release-card__key cell-nowrap">{{ item.jointIterationKey }}</code>
                  <span class="history-title-cell__text" :title="item.title">{{ item.title }}</span>
                  <el-tag
                    v-if="stageBadgeOf(item)"
                    size="small"
                    :type="stageBadgeOf(item)?.tone ?? 'info'"
                    data-test="history-release-env"
                  >
                    {{ stageBadgeOf(item)?.text }}
                  </el-tag>
                </div>
              </td>
              <td class="cell-nowrap">
                <el-tag size="small" :type="jointIterationStatusTone(item.status)">
                  {{ jointIterationStatusText(item.status) }}
                </el-tag>
              </td>
              <td class="cell-nowrap">
                <span>{{ formatBranchShortName(item.baseRef) }}</span>
                <span class="rev-chip">r{{ item.frozenRevision ?? item.currentRevision }}</span>
              </td>
              <td>
                <div class="history-artifact-cell">
                  <code
                    v-if="item.releaseTag"
                    class="history-artifact-code"
                    :title="item.releaseTag"
                    data-test="history-release-tag"
                  >
                    {{ item.releaseTag }}
                  </code>
                  <code
                    v-if="item.releaseArtifactRef"
                    class="history-artifact-code"
                    :title="item.releaseArtifactRef"
                    data-test="history-artifact-ref"
                  >
                    {{ item.releaseArtifactRef }}
                  </code>
                  <span v-if="!item.releaseTag && !item.releaseArtifactRef" class="muted">—</span>
                </div>
              </td>
              <td class="cell-nowrap">{{ item.memberCount }} 项</td>
              <td class="history-time cell-nowrap">
                {{ formatReleaseDateTime(item.rolledBackAt ?? item.publishedAt ?? item.updatedAt) }}
              </td>
              <td class="cell-nowrap">
                <div class="history-actions">
                  <el-button
                    size="small"
                    data-test="history-detail-btn"
                    @click="openReleaseDetail(item.id)"
                  >
                    查看快照
                  </el-button>
                  <el-button
                    v-if="canManage && item.status === 'PUBLISHED'"
                    size="small"
                    type="danger"
                    :plain="item.id !== latestPublishedId"
                    :loading="loadingRollbackId === item.id"
                    :disabled="Boolean(loadingRollbackId && loadingRollbackId !== item.id)"
                    data-test="history-rollback-btn"
                    @click="openRollbackFromHistory(item)"
                  >
                    整体回滚
                  </el-button>
                </div>
              </td>
            </tr>
          </tbody>
        </table>

        <div v-if="historyTotal > historyPageSize" class="history-pagination">
          <el-pagination
            v-model:current-page="historyPage"
            v-model:page-size="historyPageSize"
            layout="total, prev, pager, next"
            :total="historyTotal"
          />
        </div>
      </div>
    </section>

    <!-- 弹窗组件 -->
    <ManualCandidateDialog
      v-model="manualDialogVisible"
      :project-key="projectKey"
      @registered="onCandidateRegistered"
    />

    <CreateReleaseDialog
      v-model="releaseDialogVisible"
      :mode="releaseDialogMode"
      :project-key="projectKey"
      :default-base-branch="selectedBaseBranch"
      :local-branches="localBranches"
      :selected-candidates="dialogCandidates"
      :joinable-releases="joinableReleases"
      @completed="onReleaseCompleted"
    />

    <RollbackConfirmDialog
      v-model="rollbackDialogVisible"
      :project-key="projectKey"
      :target="rollbackTarget"
      @rolled-back="onRolledBack"
    />
  </section>
</template>

<style scoped>
.releases-page {
  max-width: var(--page-max, 1440px);
  margin-inline: auto;
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.mb-3 {
  margin-bottom: 4px;
}

.releases-tabs-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}

.tab-skeleton {
  padding: 18px;
  border-radius: var(--v3-r-card, 16px);
  background: var(--v3-surface, #ffffff);
  border: 1px solid var(--v3-line);
}

.active-cards {
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.active-env-wrap {
  display: flex;
  flex-direction: column;
  gap: 16px;
}

.env-filter-bar {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.env-group {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.env-group__title {
  margin: 0;
  font-size: 14px;
  font-weight: 600;
  color: var(--v3-ink-1, #2c261e);
}

.env-group__count {
  margin-left: 6px;
  font-size: 12px;
  font-weight: 400;
  color: var(--v3-ink-3, #69635a);
}

.release-card__gitlab {
  display: inline-flex;
  align-items: center;
  gap: 10px;
}

.release-card__gitlab a {
  color: var(--el-color-primary, #2563eb);
  text-decoration: none;
}

.release-card__gitlab a:hover {
  text-decoration: underline;
}

.release-card {
  background: var(--v3-surface, #ffffff);
  border: 1px solid var(--v3-line, rgba(40, 32, 20, 0.08));
  border-radius: var(--v3-r-card, 16px);
  box-shadow: var(--v3-sh-1);
  padding: 16px 18px;
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.release-card.is-drifted {
  border-color: var(--warning-bd, #f2d29b);
}

.release-card__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}

.release-card__title-group,
.release-card__actions {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.release-card__key {
  font-family: var(--font-mono, monospace);
  font-size: 14px;
  font-weight: 700;
  color: var(--v3-ink, #1f1b16);
}

.release-card__rev {
  font-size: 12px;
  font-family: var(--font-mono, monospace);
  color: var(--v3-ink-2, #544e44);
}

.release-card__title {
  margin: 0;
  font-size: 15px;
  font-weight: 600;
  color: var(--v3-ink, #1f1b16);
  cursor: pointer;
}

.release-card__title:hover {
  color: var(--v3-brand-ink, #4536b8);
}

.release-card__meta {
  display: flex;
  align-items: center;
  gap: 14px;
  flex-wrap: wrap;
  font-size: 12px;
  color: var(--v3-ink-3, #69635a);
}

.release-card__meta code,
.history-artifact-cell code {
  font-family: var(--font-mono, monospace);
  font-size: 12px;
  background: var(--n-100, #efece6);
  padding: 1px 6px;
  border-radius: 4px;
}

.meta-conflict {
  color: var(--v3-err, #b83521);
  font-weight: 600;
}

.history-tab {
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.history-toolbar {
  display: flex;
  align-items: center;
  justify-content: flex-end;
}

.history-search {
  width: 260px;
}

.history-table-wrap {
  background: var(--v3-surface, #ffffff);
  border: 1px solid var(--v3-line);
  border-radius: var(--v3-r-card, 16px);
  overflow-x: auto;
}

.history-table {
  width: 100%;
  min-width: 980px;
  table-layout: fixed;
  border-collapse: collapse;
  font-size: 13px;
}

.table-scroll-hint {
  display: none;
  padding: 6px 12px;
  font-size: 12px;
  color: var(--v3-ink-3, #69635a);
  background: var(--v3-surface-2, #faf9f6);
  border-bottom: 1px solid var(--v3-line);
}

.cell-nowrap {
  white-space: nowrap;
}

.history-table th {
  text-align: left;
  padding: 10px 14px;
  font-size: 12px;
  font-weight: 600;
  color: var(--v3-ink-3, #69635a);
  background: var(--v3-surface-2, #faf9f6);
  border-bottom: 1px solid var(--v3-line);
  white-space: nowrap;
}

.history-table td {
  padding: 12px 14px;
  border-bottom: 1px solid var(--v3-line);
  vertical-align: middle;
}

.history-table tr:last-child td {
  border-bottom: none;
}

.history-title-cell {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
}

.history-title-cell__text {
  font-weight: 500;
  color: var(--v3-ink, #1f1b16);
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.rev-chip {
  margin-left: 6px;
  font-family: var(--font-mono, monospace);
  font-size: 12px;
  color: var(--v3-ink-3, #69635a);
}

.history-artifact-cell {
  display: flex;
  flex-direction: column;
  gap: 4px;
  align-items: flex-start;
  min-width: 0;
}

.history-artifact-code {
  max-width: 100%;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.history-time,
.muted {
  font-size: 12px;
  color: var(--v3-ink-3, #69635a);
}

.history-actions {
  display: flex;
  align-items: center;
  gap: 8px;
}

.history-pagination {
  padding: 12px 16px;
  display: flex;
  justify-content: flex-end;
  border-top: 1px solid var(--v3-line);
}

.dropdown-danger-item {
  color: var(--v3-err, #b83521);
}

@media (max-width: 768px) {
  .table-scroll-hint {
    display: block;
  }
}
</style>
