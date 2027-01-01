<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useMutation, useQuery, useQueryClient } from '@tanstack/vue-query'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  approveConflictResolution,
  cancelJointIteration,
  fetchJointIteration,
  freezeJointIteration,
  listReleaseCandidates,
  precheckJointIteration,
  rebaseJointIterationBase,
  resolveJointIterationConflicts,
  unfreezeJointIteration,
  updateJointIterationMembers,
  type DeliveryCandidateResponse,
  type JointIterationDetailResponse,
  type ReleaseMemberResponse,
  type ResolveConflictsRequest,
} from '@/api/releases'
import { isArchivedProject } from '@/features/project/projectPermissions'
import { iterationStageKeys } from '@/api/queryKeys'
import { listIterationStageSettings, type IterationStageSetting } from '@/api/iterations'
import { useProjectContext } from '@/features/project/useProjectContext'
import CopyableCode from './CopyableCode.vue'
import ReleaseAuditTimeline from './ReleaseAuditTimeline.vue'
import ReleaseMembersTable from './ReleaseMembersTable.vue'
import ReleasePipelineStepper from './ReleasePipelineStepper.vue'
import ReleasePrecheckAndVerifyPanel from './ReleasePrecheckAndVerifyPanel.vue'
import RollbackConfirmDialog, { type RollbackTargetInfo } from './RollbackConfirmDialog.vue'
import {
  RELEASE_POLL_INTERVAL_MS,
  formatBranchShortName,
  formatReleaseDateTime,
  hasUnapprovedHighRiskResolution,
  isViewingHistoricalRevision,
  jointIterationStatusText,
  jointIterationStatusTone,
  manifestRevisionStatusText,
  resolveDetailPrimaryAction,
  resolveReleaseErrorMessage,
  shortSha,
} from './releaseFormat'
import { releaseStageBadge } from './releaseEnvironments'
import { releaseKeys, rememberReleaseKey } from './releaseQueryKeys'

const route = useRoute()
const router = useRouter()
const queryClient = useQueryClient()
const { projectKey, project } = useProjectContext()

const isArchived = computed(() => isArchivedProject(project.value))

const releaseId = computed(() => {
  const value = route.params.releaseId
  return typeof value === 'string' ? value : ''
})

const selectedRevisionNumber = computed<number | null>(() => {
  const raw = route.query.revision
  if (typeof raw === 'string' && raw.trim()) {
    const parsed = Number(raw)
    return Number.isInteger(parsed) && parsed > 0 ? parsed : null
  }
  return null
})

function setSelectedRevision(revision: number | null): void {
  const query = { ...route.query }
  if (revision === null || (detail.value && revision === detail.value.currentRevision)) {
    delete query.revision
  } else {
    query.revision = String(revision)
  }
  void router.replace({ query })
}

// ---------------------------------------------------------------------------
// 轮询控制（处于流水线推进或发布排队中时定时拉取最新状态）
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

const detailQuery = useQuery({
  queryKey: computed(() =>
    releaseKeys.detail(projectKey.value, releaseId.value, selectedRevisionNumber.value),
  ),
  queryFn: () =>
    fetchJointIteration(
      projectKey.value,
      releaseId.value,
      selectedRevisionNumber.value ? { revision: selectedRevisionNumber.value } : {},
      { silentError: true },
    ),
  enabled: computed(() => Boolean(projectKey.value && releaseId.value)),
  refetchInterval: (query) => {
    if (!isPageVisible.value || !autoRefreshEnabled.value) {
      return false
    }
    const data = query.state.data
    if (!data || !data.selectedRevision) {
      return false
    }
    const revStatus = data.selectedRevision.status
    const busyRev =
      revStatus === 'PRECHECKING' ||
      revStatus === 'RESOLVING' ||
      revStatus === 'BUILDING' ||
      revStatus === 'VALIDATING'
    const busySet = data.status === 'QUEUED' || data.status === 'PUBLISHING'
    return busyRev || busySet ? RELEASE_POLL_INTERVAL_MS : false
  },
  refetchIntervalInBackground: false,
})

const detail = computed<JointIterationDetailResponse | null>(
  () => detailQuery.data.value ?? null,
)
const selectedRevision = computed(() => detail.value?.selectedRevision ?? null)

const stageSettingsQuery = useQuery({
  queryKey: computed(() => iterationStageKeys.settings(projectKey.value)),
  queryFn: () => listIterationStageSettings(projectKey.value),
  enabled: computed(() => Boolean(projectKey.value)),
  retry: false,
})

const stageSettings = computed<IterationStageSetting[] | undefined>(
  () => stageSettingsQuery.data.value?.stages,
)

const detailStageBadge = computed(() =>
  releaseStageBadge(detail.value?.iterationStage ?? null, stageSettings.value),
)

watch(
  detail,
  (d) => {
    if (d) {
      rememberReleaseKey(d.id, d.jointIterationKey)
    }
  },
  { immediate: true },
)

const isBusyPolling = computed(() => {
  const d = detail.value
  const rev = selectedRevision.value
  if (!d || !rev) return false
  const busyRev =
    rev.status === 'PRECHECKING' ||
    rev.status === 'RESOLVING' ||
    rev.status === 'BUILDING' ||
    rev.status === 'VALIDATING'
  return busyRev || d.status === 'QUEUED' || d.status === 'PUBLISHING'
})

const isHistoricalReadonly = computed(() => isViewingHistoricalRevision(detail.value))
const effectiveReadonly = computed(() => isArchived.value || isHistoricalReadonly.value)

const revisionOptions = computed(() => {
  const list = detail.value?.revisions ?? []
  const currentRev = detail.value?.currentRevision
  return [...list]
    .sort((left, right) => right.revision - left.revision)
    .map((item) => ({
      value: item.revision,
      label:
        item.revision === currentRev
          ? `r${item.revision}（当前 · ${manifestRevisionStatusText(item.status)}）`
          : `r${item.revision}（${manifestRevisionStatusText(item.status)}）`,
    }))
})

const activeRevisionDropdownValue = computed<number | undefined>(
  () => selectedRevision.value?.revision ?? detail.value?.currentRevision,
)

const primaryAction = computed(() =>
  resolveDetailPrimaryAction(detail.value, { isArchived: isArchived.value }),
)

const showBaseDriftBanner = computed(
  () =>
    Boolean(detail.value?.baseDrifted) &&
    !effectiveReadonly.value &&
    detail.value?.status !== 'PUBLISHED' &&
    detail.value?.status !== 'ROLLED_BACK' &&
    detail.value?.status !== 'CANCELED',
)

const hasPendingHighRiskApproval = computed(() =>
  hasUnapprovedHighRiskResolution(selectedRevision.value?.conflictResolutions),
)

const actionError = ref('')

async function syncAfterMutation(next: JointIterationDetailResponse): Promise<void> {
  actionError.value = ''
  queryClient.setQueryData(
    releaseKeys.detail(projectKey.value, releaseId.value, null),
    next,
  )
  if (selectedRevisionNumber.value !== null && selectedRevisionNumber.value !== next.currentRevision) {
    setSelectedRevision(null)
  }
  await queryClient.invalidateQueries({ queryKey: releaseKeys.all(projectKey.value) })
}

function handleMutationError(error: unknown, fallback: string): void {
  const msg = resolveReleaseErrorMessage(error, fallback)
  actionError.value = msg
  ElMessage.error(msg)
}

// ---------------------------------------------------------------------------
// 各类编排操作 Mutations
// ---------------------------------------------------------------------------
const rebaseMutation = useMutation({
  mutationFn: () =>
    rebaseJointIterationBase(
      projectKey.value,
      releaseId.value,
      { targetBaseSha: detail.value?.latestRemoteBaseSha ?? null },
      { silentError: true },
    ),
  onSuccess: async (next) => {
    ElMessage.success(`已基于最新基线生成清单版本 r${next.currentRevision}`)
    await syncAfterMutation(next)
  },
  onError: (err) => handleMutationError(err, '拉齐目标基线失败'),
})

const precheckMutation = useMutation({
  mutationFn: () =>
    precheckJointIteration(
      projectKey.value,
      releaseId.value,
      { revision: selectedRevision.value?.revision ?? null },
      { silentError: true },
    ),
  onSuccess: async (next) => {
    ElMessage.success('已触发 L1/L2 预检与链式模拟合并')
    await syncAfterMutation(next)
  },
  onError: (err) => handleMutationError(err, '触发预检失败'),
})

const resolveMutation = useMutation({
  mutationFn: (payload: ResolveConflictsRequest) =>
    resolveJointIterationConflicts(projectKey.value, releaseId.value, payload, {
      silentError: true,
    }),
  onSuccess: async (next) => {
    ElMessage.success('冲突解决处理已提交，清单版本已更新')
    await syncAfterMutation(next)
  },
  onError: (err) => handleMutationError(err, '冲突解决提交失败'),
})

const approveResolutionMutation = useMutation({
  mutationFn: (payload: { resolutionId: string; approved: boolean; note?: string }) =>
    approveConflictResolution(
      projectKey.value,
      releaseId.value,
      payload.resolutionId,
      { approved: payload.approved, note: payload.note || null },
      { silentError: true },
    ),
  onSuccess: async (next, vars) => {
    ElMessage.success(vars.approved ? '已批准该高风险冲突解决记录' : '已驳回该冲突解决记录')
    await syncAfterMutation(next)
  },
  onError: (err) => handleMutationError(err, '冲突解决审批失败'),
})

const freezeMutation = useMutation({
  mutationFn: (variables: { enqueueImmediately: boolean; note?: string }) =>
    freezeJointIteration(
      projectKey.value,
      releaseId.value,
      {
        revision: selectedRevision.value?.revision ?? null,
        enqueueImmediately: variables.enqueueImmediately,
        note: variables.note || null,
      },
      { silentError: true },
    ),
  onSuccess: async (next) => {
    ElMessage.success(`清单版本 r${next.frozenRevision ?? next.currentRevision} 已审批冻结`)
    await syncAfterMutation(next)
  },
  onError: (err) => handleMutationError(err, '审批冻结入队失败'),
})

const unfreezeMutation = useMutation({
  mutationFn: (reason?: string) =>
    unfreezeJointIteration(
      projectKey.value,
      releaseId.value,
      { reason: reason || null },
      { silentError: true },
    ),
  onSuccess: async (next) => {
    ElMessage.success('已解冻并退出串行发布队列')
    await syncAfterMutation(next)
  },
  onError: (err) => handleMutationError(err, '解冻退出队列失败'),
})

const memberMutation = useMutation({
  mutationFn: (payload: {
    action: 'ADD' | 'REORDER' | 'SYNC_SOURCE' | 'REMOVE'
    workItemIds?: string[]
    targetWorkItemId?: string
    reason?: string
  }) =>
    updateJointIterationMembers(
      projectKey.value,
      releaseId.value,
      {
        action: payload.action,
        workItemIds: payload.workItemIds ?? null,
        targetWorkItemId: payload.targetWorkItemId ?? null,
        reason: payload.reason ?? null,
      },
      { silentError: true },
    ),
  onSuccess: async (next) => {
    ElMessage.success(`成员变更已生效，生成清单版本 r${next.currentRevision}`)
    await syncAfterMutation(next)
  },
  onError: (err) => handleMutationError(err, '成员调整失败'),
})

const cancelMutation = useMutation({
  mutationFn: (reason: string) =>
    cancelJointIteration(
      projectKey.value,
      releaseId.value,
      { reason },
      { silentError: true },
    ),
  onSuccess: async (next) => {
    ElMessage.success(`已取消联合迭代集 ${next.jointIterationKey}`)
    await syncAfterMutation(next)
  },
  onError: (err) => handleMutationError(err, '取消联合迭代集失败'),
})

const anyBusy = computed(
  () =>
    rebaseMutation.isPending.value ||
    precheckMutation.isPending.value ||
    resolveMutation.isPending.value ||
    approveResolutionMutation.isPending.value ||
    freezeMutation.isPending.value ||
    unfreezeMutation.isPending.value ||
    memberMutation.isPending.value ||
    cancelMutation.isPending.value,
)

// 冻结确认弹窗状态
const freezeDialogVisible = ref(false)
const freezeEnqueueImmediately = ref(true)
const freezeNote = ref('')

// 回滚弹窗状态
const rollbackDialogVisible = ref(false)
const rollbackTarget = computed<RollbackTargetInfo | null>(() => {
  const d = detail.value
  if (!d) return null
  return {
    id: d.id,
    jointIterationKey: d.jointIterationKey,
    title: d.title,
    releaseTag: d.releaseSnapshot?.releaseTag ?? null,
    releaseCommitSha: d.releaseSnapshot?.releaseCommitSha ?? null,
    releaseArtifactRef: d.releaseSnapshot?.releaseArtifactRef ?? null,
    rollbackMode: d.releaseSnapshot?.rollbackMode ?? 'STANDARD_REVERT',
  }
})

async function handleUnfreezeSet(): Promise<void> {
  if (!detail.value) return
  try {
    const promptResult: unknown = await ElMessageBox.prompt(
      `解冻联合迭代集 ${detail.value.jointIterationKey} 后将立即退出目标分支串行发布队列并释放当前排队位次，后续需重新审批冻结入队。可选填写退出原因：`,
      '确认解冻退出队列',
      {
        type: 'warning',
        confirmButtonText: '确认解冻',
        cancelButtonText: '返回',
        inputPlaceholder: '可选：说明解冻退出原因',
      },
    )
    const reason =
      typeof promptResult === 'string'
        ? promptResult
        : typeof promptResult === 'object' && promptResult !== null && 'value' in promptResult
          ? String((promptResult as { value?: unknown }).value ?? '')
          : ''
    unfreezeMutation.mutate(reason.trim() || '负责人手动解冻退出队列')
  } catch {
    // 用户放弃解冻
  }
}

function scrollToConflictPanel(): void {
  if (typeof document === 'undefined') return
  document.getElementById('release-conflict-panel')?.scrollIntoView({
    behavior: 'smooth',
    block: 'start',
  })
}

function handlePrimaryAction(): void {
  if (primaryAction.value.disabled || anyBusy.value) {
    return
  }
  switch (primaryAction.value.key) {
    case 'precheck':
      precheckMutation.mutate()
      break
    case 'resolve_ai':
      resolveMutation.mutate({ mode: 'AI' })
      break
    case 'freeze':
      freezeEnqueueImmediately.value = true
      freezeNote.value = ''
      freezeDialogVisible.value = true
      break
    case 'unfreeze':
      void handleUnfreezeSet()
      break
    case 'rollback':
      rollbackDialogVisible.value = true
      break
    case 'none':
      break
  }
}

function submitFreeze(): void {
  freezeDialogVisible.value = false
  freezeMutation.mutate({
    enqueueImmediately: freezeEnqueueImmediately.value,
    note: freezeNote.value.trim() || undefined,
  })
}

function handleSaveMemberOrder(workItemIds: string[]): void {
  if (workItemIds.length === 0) return
  memberMutation.mutate({
    action: 'REORDER',
    workItemIds,
    reason: '批量调整成员合并顺序',
  })
}

// 详情页直接追加候选成员弹窗
const addMembersDialogVisible = ref(false)
const addMembersLoading = ref(false)
const addMembersError = ref('')
const addMembersKeyword = ref('')
const addMembersOptions = ref<DeliveryCandidateResponse[]>([])
const selectedAddWorkItemIds = ref<string[]>([])

const existingActiveWorkItemIds = computed(
  () =>
    new Set(
      (selectedRevision.value?.members ?? [])
        .filter((item) => item.active !== false)
        .map((item) => item.workItemId),
    ),
)

const filteredAddMembersOptions = computed<DeliveryCandidateResponse[]>(() => {
  const q = addMembersKeyword.value.trim().toLowerCase()
  return addMembersOptions.value.filter((item) => {
    if (existingActiveWorkItemIds.value.has(item.workItemId)) return false
    if (!q) return true
    return [item.itemKey, item.itemTitle ?? '', item.sourceBranch].join(' ').toLowerCase().includes(q)
  })
})

async function openAddMembersDialog(): Promise<void> {
  addMembersDialogVisible.value = true
  addMembersError.value = ''
  addMembersKeyword.value = ''
  selectedAddWorkItemIds.value = []
  addMembersLoading.value = true
  try {
    const list = await listReleaseCandidates(
      projectKey.value,
      { status: 'AVAILABLE' },
      { silentError: true },
    )
    addMembersOptions.value = list.filter(
      (item) => item.status === 'AVAILABLE' && !item.activeJointIterationId,
    )
  } catch (err) {
    addMembersError.value = resolveReleaseErrorMessage(err, '加载待集成候选池失败')
  } finally {
    addMembersLoading.value = false
  }
}

function toggleAddCandidate(workItemId: string, checked: boolean): void {
  if (checked) {
    if (!selectedAddWorkItemIds.value.includes(workItemId)) {
      selectedAddWorkItemIds.value = [...selectedAddWorkItemIds.value, workItemId]
    }
  } else {
    selectedAddWorkItemIds.value = selectedAddWorkItemIds.value.filter((id) => id !== workItemId)
  }
}

function submitAddMembers(): void {
  if (selectedAddWorkItemIds.value.length === 0) return
  addMembersDialogVisible.value = false
  memberMutation.mutate({
    action: 'ADD',
    workItemIds: [...selectedAddWorkItemIds.value],
    reason: `详情页追加 ${selectedAddWorkItemIds.value.length} 项候选成员`,
  })
}

function handleSyncMember(member: ReleaseMemberResponse): void {
  memberMutation.mutate({
    action: 'SYNC_SOURCE',
    targetWorkItemId: member.workItemId,
    reason: `显式同步成员 ${member.itemKey} 源分支最新提交`,
  })
}

async function handleRemoveMember(member: ReleaseMemberResponse): Promise<void> {
  try {
    await ElMessageBox.confirm(
      `确认将阻塞成员 ${member.itemKey} 移出本联合迭代集？移出后将自动生成新的清单版本 r+1，并重置依赖该成员的下游冲突解决提交回干净 sourceSha。`,
      '剔除成员并生成新版本',
      {
        type: 'warning',
        confirmButtonText: '确认剔除',
        cancelButtonText: '取消',
      },
    )
    memberMutation.mutate({
      action: 'REMOVE',
      targetWorkItemId: member.workItemId,
      reason: `剔除阻塞成员 ${member.itemKey}`,
    })
  } catch {
    // 用户取消
  }
}

async function handleCancelSet(): Promise<void> {
  if (!detail.value) return
  try {
    const promptResult: unknown = await ElMessageBox.prompt(
      `取消联合迭代集 ${detail.value.jointIterationKey} 将释放全部成员所有权并关闭旧集成 MR，请填写取消原因：`,
      '确认取消联合迭代集',
      {
        type: 'warning',
        confirmButtonText: '确认取消',
        cancelButtonText: '返回',
        inputPlaceholder: '可选：取消原因',
      },
    )
    const reason =
      typeof promptResult === 'string'
        ? promptResult
        : typeof promptResult === 'object' && promptResult !== null && 'value' in promptResult
          ? String((promptResult as { value?: unknown }).value ?? '')
          : ''
    cancelMutation.mutate(reason.trim() || '负责人取消联合迭代集')
  } catch {
    // 用户取消
  }
}

function backToReleases(): void {
  void router.push({ name: 'project-releases', params: { projectKey: projectKey.value } })
}

function onRevisionSelectChange(value: number | string | undefined): void {
  const parsed = Number(value)
  if (Number.isInteger(parsed) && parsed > 0) {
    setSelectedRevision(parsed)
  }
}

const loadError = computed(() =>
  detailQuery.isError.value && !detail.value
    ? resolveReleaseErrorMessage(detailQuery.error.value, '加载联合迭代集详情失败')
    : '',
)

watch(releaseId, () => {
  actionError.value = ''
})
</script>

<template>
  <section class="release-detail-page" data-test="release-detail-page">
    <div v-if="detailQuery.isPending.value && !detail" class="detail-skeleton" data-test="release-detail-loading">
      <el-skeleton :rows="6" animated />
    </div>

    <div v-else-if="loadError" class="detail-error" data-test="release-detail-error">
      <el-alert type="error" show-icon :closable="false" :title="loadError" />
      <div class="detail-error__actions">
        <el-button @click="backToReleases">返回发布列表</el-button>
        <el-button type="primary" @click="detailQuery.refetch()">重新加载</el-button>
      </div>
    </div>

    <template v-else-if="detail && selectedRevision">
      <!-- 头部控制条 -->
      <header class="detail-head" data-test="release-detail-head">
        <div class="detail-head__left">
          <div class="detail-head__breadcrumb">
            <el-button size="small" data-test="back-to-releases-btn" @click="backToReleases">
              ← 返回发布台
            </el-button>
            <code class="detail-key" data-test="detail-joint-key">{{ detail.jointIterationKey }}</code>
            <el-tag
              size="small"
              :type="jointIterationStatusTone(detail.status)"
              data-test="detail-status-tag"
            >
              {{ jointIterationStatusText(detail.status) }}
            </el-tag>
            <el-tag
              v-if="detailStageBadge"
              size="small"
              :type="detailStageBadge.tone"
              data-test="detail-env-tag"
            >
              {{ detailStageBadge.text }}
            </el-tag>
            <span class="detail-branch">
              目标基线：<code>{{ formatBranchShortName(detail.baseRef) }}</code>
            </span>
            <span v-if="detail.queuePosition !== null" class="detail-queue-pos">
              队列 #{{ detail.queuePosition }}
            </span>
          </div>
          <h1 class="page-title">{{ detail.title }}</h1>
          <p v-if="detail.description" class="page-sub">{{ detail.description }}</p>
        </div>

        <div class="detail-head__controls">
          <div class="revision-switcher">
            <span class="revision-switcher__label">清单版本</span>
            <el-select
              :model-value="activeRevisionDropdownValue"
              class="revision-switcher__select"
              size="small"
              filterable
              no-match-text="无匹配项"
              placeholder="选择清单版本"
              data-test="revision-switcher"
              @change="onRevisionSelectChange"
            >
              <el-option
                v-for="opt in revisionOptions"
                :key="opt.value"
                :label="opt.label"
                :value="opt.value"
              />
            </el-select>
          </div>

          <el-button
            size="small"
            :loading="detailQuery.isFetching.value"
            data-test="detail-refresh-btn"
            @click="detailQuery.refetch()"
          >
            刷新
          </el-button>

          <el-button
            v-if="
              !effectiveReadonly &&
              detail.capabilities.canCancel &&
              detail.status !== 'PUBLISHING' &&
              detail.status !== 'PUBLISHED' &&
              detail.status !== 'ROLLED_BACK' &&
              detail.status !== 'CANCELED'
            "
            size="small"
            type="danger"
            plain
            :disabled="anyBusy"
            data-test="detail-cancel-btn"
            @click="handleCancelSet"
          >
            取消集合
          </el-button>

          <el-tag
            v-if="isHistoricalReadonly"
            size="small"
            type="info"
            data-test="detail-historical-tag"
          >
            r{{ selectedRevision.revision }} 只读审计
          </el-tag>
          <el-button
            v-else
            size="small"
            :type="primaryAction.tone"
            :disabled="primaryAction.disabled || anyBusy"
            :title="primaryAction.disabledReason || primaryAction.label"
            data-test="detail-primary-action-btn"
            @click="handlePrimaryAction"
          >
            {{ primaryAction.label }}
          </el-button>
        </div>
      </header>

      <!-- 步骤条 & 禁用原因说明 -->
      <section class="detail-progress-bar">
        <ReleasePipelineStepper
          :status="detail.status"
          :revision-status="selectedRevision.status"
          :historical="isHistoricalReadonly"
        />
        <div class="detail-progress-bar__meta">
          <span>
            版本基线 SHA：
            <CopyableCode
              v-if="selectedRevision.baseSha"
              :text="shortSha(selectedRevision.baseSha)"
              :copy-value="selectedRevision.baseSha"
              :title="selectedRevision.baseSha"
            />
            <code v-else>—</code>
          </span>
          <span>创建：{{ formatReleaseDateTime(selectedRevision.createdAt) }}</span>
          <span v-if="isBusyPolling" class="detail-poll-status" data-test="detail-polling-indicator">
            {{ autoRefreshEnabled ? '自动轮询中（8s）' : '自动轮询已暂停' }}
            <el-button
              link
              size="small"
              type="primary"
              data-test="detail-auto-refresh-toggle"
              @click="autoRefreshEnabled = !autoRefreshEnabled"
            >
              {{ autoRefreshEnabled ? '暂停' : '恢复' }}
            </el-button>
          </span>
        </div>
      </section>

      <!-- 历史只读审计横幅 -->
      <el-alert
        v-if="isHistoricalReadonly"
        type="info"
        show-icon
        :closable="false"
        title="当前正在查看历史清单版本（只读审计模式）"
        :description="`正在查看 r${selectedRevision.revision}（已被 r${selectedRevision.supersededByRevision ?? detail.currentRevision} 取代），整页操作已锁定。`"
        data-test="historical-readonly-banner"
      >
        <template #default>
          <el-button
            size="small"
            type="primary"
            plain
            data-test="switch-to-current-rev-btn"
            @click="setSelectedRevision(null)"
          >
            切回当前版本 r{{ detail.currentRevision }}
          </el-button>
        </template>
      </el-alert>

      <!-- 基线漂移警示横幅 -->
      <div v-if="showBaseDriftBanner" class="drift-banner" data-test="base-drift-banner">
        <div class="drift-banner__text">
          <strong>目标基线分支 {{ formatBranchShortName(detail.baseRef) }} 已前进</strong>
          <span>
            当前版本基于 <code>{{ shortSha(selectedRevision.baseSha) }}</code>，远端最新提交已推进至
            <code :title="detail.latestRemoteBaseSha ?? ''">{{
              shortSha(detail.latestRemoteBaseSha)
            }}</code>，验证结果已过期，需拉齐基线后重新验证。
          </span>
        </div>
        <el-button
          v-if="detail.capabilities.canRebaseBase"
          type="warning"
          size="small"
          :loading="rebaseMutation.isPending.value"
          :disabled="anyBusy"
          data-test="rebase-base-btn"
          @click="rebaseMutation.mutate()"
        >
          基于最新基线生成 r{{ detail.currentRevision + 1 }}
        </el-button>
      </div>

      <!-- 高风险冲突待审批阻断警示 -->
      <el-alert
        v-if="!effectiveReadonly && hasPendingHighRiskApproval"
        type="error"
        show-icon
        :closable="false"
        title="存在高风险冲突解决记录尚未人工复核批准"
        data-test="high-risk-approval-blocker-alert"
      >
        <template #default>
          <div class="alert-action-body">
            <span>
              为保证安全门禁不可绕过，未批准前禁止执行「审批并冻结入队」。请在下方冲突解决面板完成复核审批。
            </span>
            <el-button
              size="small"
              type="danger"
              plain
              data-test="scroll-to-conflict-btn"
              @click="scrollToConflictPanel"
            >
              定位到冲突解决面板
            </el-button>
          </div>
        </template>
      </el-alert>

      <el-alert
        v-if="
          primaryAction.disabled &&
          primaryAction.disabledReason &&
          !isHistoricalReadonly &&
          !hasPendingHighRiskApproval &&
          !(showBaseDriftBanner && detail.baseDrifted)
        "
        type="info"
        show-icon
        :closable="false"
        :title="primaryAction.disabledReason"
        data-test="primary-action-disabled-hint"
      />

      <el-alert
        v-if="actionError"
        type="error"
        show-icon
        :closable="false"
        :title="actionError"
        data-test="detail-action-error"
      />

      <!-- 扁平有序成员清单 -->
      <ReleaseMembersTable
        :project-key="projectKey"
        :members="selectedRevision.members"
        :can-reorder="detail.status === 'DRAFT' && detail.capabilities.canEditMembers"
        :can-edit-members="detail.capabilities.canEditMembers"
        :can-add-members="detail.capabilities.canEditMembers"
        :readonly="effectiveReadonly"
        :busy="anyBusy"
        @add-members="openAddMembersDialog"
        @save-order="handleSaveMemberOrder"
        @sync-member="handleSyncMember"
        @remove-member="handleRemoveMember"
      />

      <!-- 预检、冲突解决与验证面板 -->
      <ReleasePrecheckAndVerifyPanel
        :revision="selectedRevision"
        :can-resolve="detail.capabilities.canResolveConflicts"
        :can-approve="detail.capabilities.canApproveConflict"
        :readonly="effectiveReadonly"
        :busy="anyBusy"
        @resolve-ai="resolveMutation.mutate({ mode: 'AI', memberWorkItemId: $event ?? null })"
        @resolve-manual="resolveMutation.mutate($event)"
        @approve-resolution="approveResolutionMutation.mutate($event)"
      />

      <!-- 审计时间线与发布快照 -->
      <ReleaseAuditTimeline
        :snapshot="detail.releaseSnapshot"
        :events="detail.events"
      />

      <!-- 审批冻结入队弹窗 -->
      <el-dialog
        v-model="freezeDialogVisible"
        title="审批并冻结清单版本"
        width="min(480px, calc(100vw - 24px))"
        data-test="freeze-confirm-dialog"
      >
        <p class="freeze-lead">
          即将冻结 <strong>{{ detail.jointIterationKey }}</strong> 的清单版本
          <code>r{{ selectedRevision.revision }}</code>（树哈希
          <code>{{ shortSha(selectedRevision.verifiedTreeSha, 10) }}</code>）。
          冻结后若立即入队，将由目标分支串行发布队列按顺序完成原子合并与制品晋升。
        </p>
        <el-form label-position="top">
          <el-form-item label="审批备注（可选）">
            <el-input
              v-model="freezeNote"
              type="textarea"
              :rows="2"
              placeholder="例如 预发回归通过，准予发布"
              data-test="freeze-note-input"
            />
          </el-form-item>
          <el-checkbox v-model="freezeEnqueueImmediately" data-test="freeze-enqueue-checkbox">
            冻结后立即加入目标分支串行发布队列
          </el-checkbox>
        </el-form>
        <template #footer>
          <el-button @click="freezeDialogVisible = false">取消</el-button>
          <el-button
            type="primary"
            :loading="freezeMutation.isPending.value"
            data-test="freeze-submit-btn"
            @click="submitFreeze"
          >
            确认审批并冻结
          </el-button>
        </template>
      </el-dialog>

      <!-- 详情页追加候选成员弹窗 -->
      <el-dialog
        v-model="addMembersDialogVisible"
        title="添加候选成员"
        width="min(560px, calc(100vw - 24px))"
        data-test="detail-add-members-dialog"
      >
        <el-alert
          v-if="addMembersError"
          class="mb-3"
          type="error"
          show-icon
          :closable="false"
          :title="addMembersError"
        />
        <el-input
          v-model="addMembersKeyword"
          size="small"
          clearable
          placeholder="搜索工作项编号、标题或源分支"
          data-test="add-members-search"
        />
        <div v-if="addMembersLoading" class="add-members-state">
          <el-skeleton :rows="3" animated />
        </div>
        <el-empty
          v-else-if="filteredAddMembersOptions.length === 0"
          description="暂无可追加的待集成候选交付单元"
        />
        <ul v-else class="add-members-list">
          <li
            v-for="cand in filteredAddMembersOptions"
            :key="cand.id"
            class="add-members-item"
            data-test="add-member-candidate-row"
          >
            <el-checkbox
              :model-value="selectedAddWorkItemIds.includes(cand.workItemId)"
              data-test="add-member-checkbox"
              @update:model-value="toggleAddCandidate(cand.workItemId, Boolean($event))"
            >
              <span class="add-members-item__body">
                <strong>{{ cand.itemKey }}</strong>
                <span class="add-members-item__title">{{ cand.itemTitle || '—' }}</span>
                <code>{{ formatBranchShortName(cand.sourceBranch) }}@{{ shortSha(cand.sourceSha) }}</code>
              </span>
            </el-checkbox>
          </li>
        </ul>
        <template #footer>
          <el-button @click="addMembersDialogVisible = false">取消</el-button>
          <el-button
            type="primary"
            :disabled="selectedAddWorkItemIds.length === 0 || anyBusy"
            data-test="add-members-submit-btn"
            @click="submitAddMembers"
          >
            确认追加（{{ selectedAddWorkItemIds.length }}）
          </el-button>
        </template>
      </el-dialog>

      <!-- 整体回滚确认弹窗 -->
      <RollbackConfirmDialog
        v-model="rollbackDialogVisible"
        :project-key="projectKey"
        :target="rollbackTarget"
        @rolled-back="syncAfterMutation"
      />
    </template>
  </section>
</template>

<style scoped>
.release-detail-page {
  max-width: var(--page-max, 1440px);
  margin-inline: auto;
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.detail-skeleton,
.detail-error {
  background: var(--v3-surface, #ffffff);
  border: 1px solid var(--v3-line);
  border-radius: var(--v3-r-card, 16px);
  padding: 20px;
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.detail-error__actions {
  display: flex;
  gap: 8px;
}

.detail-head {
  background: var(--v3-surface, #ffffff);
  border: 1px solid var(--v3-line, rgba(40, 32, 20, 0.08));
  border-radius: var(--v3-r-card, 16px);
  box-shadow: var(--v3-sh-1);
  padding: 16px 20px;
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 16px;
  flex-wrap: wrap;
}

.detail-head__left {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.detail-head__breadcrumb {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.detail-key {
  font-family: var(--font-mono, monospace);
  font-size: 14px;
  font-weight: 700;
  color: var(--v3-ink, #1f1b16);
}

.detail-branch,
.detail-queue-pos {
  font-size: 12px;
  color: var(--v3-ink-3, #69635a);
}

.detail-branch code,
.detail-progress-bar__meta code,
.drift-banner code,
.freeze-lead code {
  font-family: var(--font-mono, monospace);
  font-size: 12px;
  background: var(--n-100, #efece6);
  padding: 1px 6px;
  border-radius: 4px;
}

.detail-head__controls {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.revision-switcher {
  display: inline-flex;
  align-items: center;
  gap: 6px;
}

.revision-switcher__label {
  font-size: 12px;
  color: var(--v3-ink-3, #69635a);
}

.revision-switcher__select {
  width: 210px;
}

.detail-progress-bar {
  background: var(--v3-surface-2);
  border: 0;
  border-radius: var(--r-md, 10px);
  padding: 10px 16px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}

.detail-progress-bar__meta {
  display: flex;
  align-items: center;
  gap: 14px;
  font-size: 12px;
  color: var(--v3-ink-3, #69635a);
  flex-wrap: wrap;
}

.drift-banner {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 14px;
  padding: 12px 16px;
  border-radius: var(--r-md, 10px);
  background: var(--warning-bg, #fff1d6);
  border: 1px solid var(--warning-bd, #f2d29b);
  flex-wrap: wrap;
}

.drift-banner__text {
  display: flex;
  flex-direction: column;
  gap: 4px;
  font-size: 13px;
  color: var(--v3-warn, #955402);
}

.alert-action-body {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}

.freeze-lead {
  margin: 0 0 12px;
  font-size: 13px;
  line-height: 20px;
  color: var(--v3-ink-2, #544e44);
}

.mb-3 {
  margin-bottom: 12px;
}

.detail-poll-status {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  color: var(--v3-brand-ink);
  font-weight: 500;
}

.add-members-state {
  padding: 12px 0;
}

.add-members-list {
  list-style: none;
  margin: 12px 0 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 8px;
  max-height: 260px;
  overflow-y: auto;
}

.add-members-item {
  padding: 8px 10px;
  border-radius: var(--r-sm, 8px);
  background: var(--v3-surface-2);
  border: 1px solid var(--v3-line);
}

.add-members-item__body {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  font-size: 13px;
}

.add-members-item__title {
  color: var(--v3-ink-2);
}

.add-members-item code {
  font-family: var(--font-mono, monospace);
  font-size: 12px;
  background: var(--n-100);
  padding: 1px 6px;
  border-radius: 4px;
}
</style>
