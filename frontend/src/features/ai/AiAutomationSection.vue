<script setup lang="ts">
import { computed, onScopeDispose, ref, watch } from 'vue'
import { useQuery, useQueryClient } from '@tanstack/vue-query'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  AI_DEV_STAGE_ORDER,
  AI_STAGE_LABELS,
  AI_STAGE_ORDER,
  aiStageLabel,
  cancelAiJob,
  createAiIdempotencyKey,
  fetchAiJob,
  fetchItemAiConfig,
  isActiveJobStatus,
  listAiJobs,
  retryAiJob,
  takeoverAiJob,
  updateItemAiConfig,
  type AiItemConfig,
  type AiJob,
  type AiStage,
} from '@/api/ai'
import { aiKeys } from '@/features/ai/aiQueryKeys'
import AiJobTimeline from '@/features/ai/AiJobTimeline.vue'
import AiOverrideDrawer from '@/features/ai/AiOverrideDrawer.vue'
import AiPrecheckDetails from '@/features/ai/AiPrecheckDetails.vue'
import AiStageProgress from '@/features/ai/AiStageProgress.vue'
import AiTriggerDialog from '@/features/ai/AiTriggerDialog.vue'
import {
  AI_POLL_INTERVAL_MS,
  buildStageProgress,
  configSourceText,
  defaultStartStage,
  isAiErrorCode,
  latestJobOf,
  resolveAiErrorMessage,
  triggerDisabledReason,
  type TriggerBlockContext,
} from '@/features/ai/aiFormat'

/**
 * 需求 / BUG 详情 · AI 自动化操作区（STEADTRACK-31 §6.2）。
 *
 * - 生效配置来源、已启用阶段、最近预检（阻断逐条原因）、四阶段进度、最近任务与时间线；
 * - 仅 MANAGE_PROJECT（`config.canManage`）可见触发 / 需求级覆盖 / 取消 / 重试 / 接管按钮；
 * - 发布与合并确认统一收口至项目「发布」台，历史 RELEASE / WAITING_APPROVAL 任务仅展示只读迁移指引；
 * - 功能关闭（7001 或 featureEnabled=false）时整区静默隐藏；TASK 显示「当前类型不支持 AI 自动化」；
 * - 存在活动任务时每 3 秒轮询配置、任务列表与当前任务详情；
 * - 所有变更操作完成后刷新 AI 查询与工作项（事件 / 评论），并通知父组件刷新周边。
 */
const props = withDefaults(
  defineProps<{
    itemKey: string
    itemType: string
    itemStateCategory: string
    itemDeleted?: boolean
    projectArchived?: boolean
  }>(),
  { itemDeleted: false, projectArchived: false },
)

const emit = defineEmits<{ (e: 'changed'): void }>()

const queryClient = useQueryClient()

const configQuery = useQuery({
  queryKey: computed(() => aiKeys.itemConfig(props.itemKey)),
  queryFn: () => fetchItemAiConfig(props.itemKey),
  enabled: computed(() => Boolean(props.itemKey)),
  retry: false,
})

const config = computed<AiItemConfig | null>(() => configQuery.data.value ?? null)
const featureDisabledByAction = ref(false)

const featureDisabled = computed(
  () =>
    featureDisabledByAction.value ||
    isAiErrorCode(configQuery.error.value, 7001) ||
    config.value?.featureEnabled === false,
)
const hidden = computed(() => featureDisabled.value)
const isPending = computed(() => configQuery.isPending.value && !hidden.value)
const loadError = computed(() => {
  if (hidden.value || config.value || !configQuery.isError.value) {
    return ''
  }
  return resolveAiErrorMessage(configQuery.error.value, 'AI 自动化信息加载失败，请稍后重试')
})

const itemType = computed(() => config.value?.itemType || props.itemType)
const isTask = computed(() => itemType.value.toUpperCase() === 'TASK')
const isBug = computed(() => itemType.value.toUpperCase() === 'BUG')

const jobsEnabled = computed(
  () => Boolean(config.value?.featureEnabled) && !isTask.value && Boolean(props.itemKey),
)

const jobsQuery = useQuery({
  queryKey: computed(() => aiKeys.itemJobs(props.itemKey)),
  queryFn: () => listAiJobs(props.itemKey, { page: 1, size: 50 }),
  enabled: jobsEnabled,
  retry: false,
})

const jobs = computed<AiJob[]>(() => jobsQuery.data.value?.list ?? [])
const jobsError = computed(() => {
  if (!jobsEnabled.value || !jobsQuery.isError.value || isAiErrorCode(jobsQuery.error.value, 7001)) {
    return ''
  }
  return resolveAiErrorMessage(jobsQuery.error.value, 'AI 任务列表加载失败，请稍后重试')
})

const latestJob = computed<AiJob | null>(() => latestJobOf(config.value, jobs.value))
const selectedJobId = ref<string | null>(null)
const activeJobId = computed(() => config.value?.activeJob?.id ?? null)
const detailJobId = computed<string | null>(
  () => selectedJobId.value ?? activeJobId.value ?? latestJob.value?.id ?? null,
)

const jobDetailQuery = useQuery({
  queryKey: computed(() => aiKeys.job(detailJobId.value ?? '')),
  queryFn: () => fetchAiJob(detailJobId.value as string),
  enabled: computed(() => Boolean(detailJobId.value) && !hidden.value && !isTask.value),
  retry: false,
})

function findJobById(jobId: string): AiJob | null {
  const fromList = jobs.value.find((job) => job.id === jobId)
  if (fromList) {
    return fromList
  }
  for (const job of Object.values(config.value?.latestByStage ?? {})) {
    if (job?.id === jobId) {
      return job
    }
  }
  if (config.value?.activeJob?.id === jobId) {
    return config.value.activeJob
  }
  return null
}

const displayJob = computed<AiJob | null>(() => {
  const detail = jobDetailQuery.data.value
  if (selectedJobId.value) {
    const base = findJobById(selectedJobId.value)
    if (detail && detail.id === selectedJobId.value) {
      return detail
    }
    return base ?? detail ?? null
  }
  const base = latestJob.value
  if (base && detail && detail.id === base.id) {
    return detail
  }
  return base
})
const detailLoading = computed(
  () => Boolean(detailJobId.value) && jobDetailQuery.isPending.value && !hidden.value,
)

const canManage = computed(() => Boolean(config.value?.canManage))
const projectArchived = computed(() => props.projectArchived)
const isDeleted = computed(() => props.itemDeleted)
const isTerminalState = computed(
  () => props.itemStateCategory === 'done' || props.itemStateCategory === 'canceled',
)
const isTerminal = computed(() => isDeleted.value || isTerminalState.value)

const enabledStageText = computed(() => {
  const stages = config.value?.effective.stages ?? []
  const labels = AI_STAGE_ORDER.filter((stage) => stages.includes(stage)).map(
    (stage) => AI_STAGE_LABELS[stage],
  )
  return labels.length > 0 ? labels.join('、') : '未启用任何阶段'
})

const stageProgress = computed(() =>
  config.value ? buildStageProgress(config.value, jobs.value) : [],
)

const triggerContext = computed<TriggerBlockContext | null>(() => {
  const current = config.value
  if (!current) {
    return null
  }
  return {
    itemType: itemType.value,
    projectArchived: projectArchived.value,
    terminal: isTerminal.value,
    config: {
      featureEnabled: current.featureEnabled,
      effective: current.effective,
      activeJob: current.activeJob,
      latestPrecheck: current.latestPrecheck,
    },
  }
})

function contextReason(stage?: AiStage | null): string {
  if (isDeleted.value) {
    return '工作项已删除，无法触发 AI 自动化'
  }
  if (projectArchived.value) {
    return '项目已归档，无法触发 AI 自动化'
  }
  return triggerContext.value ? triggerDisabledReason(triggerContext.value, stage) : ''
}

const mainDisabledReason = computed(() => contextReason(null))

function stageDisabledReason(stage: AiStage): string {
  return contextReason(stage)
}

const overrideDisabledReason = computed(() => {
  if (projectArchived.value) {
    return '项目已归档，无法修改需求级覆盖'
  }
  if (isDeleted.value) {
    return '工作项已删除，无法修改需求级覆盖'
  }
  return ''
})

const jobActionBlockedReason = computed(() => {
  if (projectArchived.value) {
    return '项目已归档，无法执行该操作'
  }
  if (isDeleted.value) {
    return '工作项已删除，无法执行该操作'
  }
  return ''
})

const retryBlockedReason = computed(() => {
  if (jobActionBlockedReason.value) {
    return jobActionBlockedReason.value
  }
  if (isTerminalState.value) {
    return '工作项已处于终态，无法重试 AI 任务'
  }
  return ''
})

const jobActionNotice = computed(() => {
  const job = displayJob.value
  if (!job) {
    return ''
  }
  if (jobActionBlockedReason.value) {
    return jobActionBlockedReason.value
  }
  if (job.canRetry && retryBlockedReason.value) {
    return retryBlockedReason.value
  }
  return ''
})

// ---------------------------------------------------------------------------
// 轮询：存在活动任务时每 3 秒刷新配置 / 任务列表 / 任务详情
// ---------------------------------------------------------------------------
const hasActiveJob = computed(() => {
  if (!config.value || hidden.value || isTask.value) {
    return false
  }
  if (config.value.activeJob) {
    return true
  }
  return jobs.value.some((job) => isActiveJobStatus(job.status))
})

let pollTimer: ReturnType<typeof setInterval> | null = null

function stopPolling(): void {
  if (pollTimer !== null) {
    clearInterval(pollTimer)
    pollTimer = null
  }
}

function pollOnce(): void {
  if (!hasActiveJob.value || hidden.value) {
    return
  }
  void configQuery.refetch()
  if (jobsEnabled.value) {
    void jobsQuery.refetch()
  }
  if (detailJobId.value) {
    void jobDetailQuery.refetch()
  }
}

function startPolling(): void {
  if (pollTimer !== null) {
    return
  }
  pollTimer = setInterval(pollOnce, AI_POLL_INTERVAL_MS)
}

watch(
  [hasActiveJob, hidden],
  ([active]) => {
    if (active) {
      startPolling()
    } else {
      stopPolling()
    }
  },
  { immediate: true },
)

onScopeDispose(stopPolling)

// ---------------------------------------------------------------------------
// 查询刷新与操作
// ---------------------------------------------------------------------------
const actionError = ref('')
const actionPending = ref(false)

function handleActionError(error: unknown, fallback: string): void {
  if (isAiErrorCode(error, 7001)) {
    featureDisabledByAction.value = true
    return
  }
  actionError.value = resolveAiErrorMessage(error, fallback)
}

function refreshAll(): void {
  actionError.value = ''
  void configQuery.refetch()
  if (jobsEnabled.value) {
    void jobsQuery.refetch()
  }
  if (detailJobId.value) {
    void jobDetailQuery.refetch()
  }
}

function refreshAfterChange(jobId?: string | null): void {
  void configQuery.refetch()
  if (jobsEnabled.value) {
    void jobsQuery.refetch()
  }
  const id = jobId ?? detailJobId.value
  if (id) {
    void queryClient.invalidateQueries({ queryKey: aiKeys.job(id) })
  }
  void queryClient.invalidateQueries({ queryKey: ['work-items', props.itemKey] })
  emit('changed')
}

function selectJob(jobId: string): void {
  selectedJobId.value = jobId
}

function retryLoad(): void {
  void configQuery.refetch()
}

function retryJobs(): void {
  void jobsQuery.refetch()
}

// ---------------------------------------------------------------------------
// 触发弹窗 / 覆盖抽屉
// ---------------------------------------------------------------------------
const triggerDialogVisible = ref(false)
const triggerInitialStage = ref<AiStage | null>(null)
const overrideDrawerVisible = ref(false)

function openTrigger(stage: AiStage | null = null): void {
  const current = config.value
  if (!current || !canManage.value || isTask.value) {
    return
  }
  const resolved = stage ?? defaultStartStage(current.effective)
  if (!resolved) {
    return
  }
  const reason = stage ? stageDisabledReason(stage) : mainDisabledReason.value
  if (reason) {
    return
  }
  triggerInitialStage.value = stage
  triggerDialogVisible.value = true
}

function onTriggered(job: AiJob): void {
  actionError.value = ''
  selectedJobId.value = null
  ElMessage.success(`已创建 ${job.stageLabel || aiStageLabel(job.stage)} AI 任务`)
  refreshAfterChange(job.id)
}

function openOverride(): void {
  if (!config.value || !canManage.value || overrideDisabledReason.value) {
    return
  }
  overrideDrawerVisible.value = true
}

function onOverrideUpdated(saved: AiItemConfig): void {
  actionError.value = ''
  queryClient.setQueryData(aiKeys.itemConfig(props.itemKey), saved)
  void queryClient.invalidateQueries({ queryKey: ['work-items', props.itemKey] })
  emit('changed')
}

function onOverrideReload(): void {
  void configQuery.refetch()
}

// ---------------------------------------------------------------------------
// BUG 修复安全确认（持久化）：定时触发仅读取已保存值
// ---------------------------------------------------------------------------
const bugSafeSaving = ref(false)
const bugSafeError = ref('')

const bugSafeConfirmed = computed(() => Boolean(config.value?.bugSafeConfirmed))
const bugSafeEditable = computed(
  () =>
    canManage.value &&
    isBug.value &&
    !isTask.value &&
    !isDeleted.value &&
    !projectArchived.value,
)

async function onBugSafeToggle(event: Event): Promise<void> {
  const input = event.target as HTMLInputElement | null
  const next = Boolean(input?.checked)
  const current = config.value
  if (!current || !bugSafeEditable.value || bugSafeSaving.value) {
    if (input) {
      input.checked = bugSafeConfirmed.value
    }
    return
  }
  if (next === bugSafeConfirmed.value) {
    return
  }
  bugSafeSaving.value = true
  bugSafeError.value = ''
  try {
    const saved = await updateItemAiConfig(props.itemKey, current.version, {
      bugSafeConfirmed: next,
    })
    queryClient.setQueryData(aiKeys.itemConfig(props.itemKey), saved)
    void queryClient.invalidateQueries({ queryKey: ['work-items', props.itemKey] })
    ElMessage.success(next ? '已保存 BUG 安全确认' : '已取消 BUG 安全确认')
    emit('changed')
  } catch (error) {
    if (input) {
      input.checked = bugSafeConfirmed.value
    }
    if (isAiErrorCode(error, 7001)) {
      featureDisabledByAction.value = true
      return
    }
    bugSafeError.value = resolveAiErrorMessage(error, '保存 BUG 安全确认失败，请稍后重试')
  } finally {
    bugSafeSaving.value = false
  }
}

// ---------------------------------------------------------------------------
// 任务操作：取消 / 重试 / 人工接管 / 确认合并
// ---------------------------------------------------------------------------
/** 返回 `null` 表示用户取消输入；`{ value }` 表示已确认（value 可为 null）。 */
async function promptOptionalReason(
  message: string,
  title: string,
  placeholder: string,
): Promise<{ value: string | null } | null> {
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
  }
}

async function handleCancel(): Promise<void> {
  const job = displayJob.value
  if (!job || !job.canCancel || !canManage.value || actionPending.value || jobActionBlockedReason.value) {
    return
  }
  const prompt = await promptOptionalReason(
    '取消后执行器会尽快停止该任务，已产生的变更需人工处理。',
    '取消 AI 任务',
    '取消原因（可选，最多 500 字）',
  )
  if (!prompt) {
    return
  }
  actionError.value = ''
  actionPending.value = true
  try {
    await cancelAiJob(job.id, prompt.value)
    ElMessage.success('已请求取消 AI 任务')
    refreshAfterChange(job.id)
  } catch (error) {
    handleActionError(error, '取消 AI 任务失败，请稍后重试')
  } finally {
    actionPending.value = false
  }
}

async function handleRetry(): Promise<void> {
  const job = displayJob.value
  if (
    !job ||
    !job.canRetry ||
    !canManage.value ||
    actionPending.value ||
    retryBlockedReason.value
  ) {
    return
  }
  const prompt = await promptOptionalReason(
    '重试会基于当前需求内容重新预检并创建新的任务尝试，可填写给执行器的反馈。',
    '重试 AI 任务',
    '重试反馈（可选，最多 500 字）',
  )
  if (!prompt) {
    return
  }
  actionError.value = ''
  actionPending.value = true
  try {
    await retryAiJob(job.id, {
      feedback: prompt.value,
      idempotencyKey: createAiIdempotencyKey('retry'),
    })
    selectedJobId.value = null
    ElMessage.success('已创建 AI 重试任务')
    refreshAfterChange(job.id)
  } catch (error) {
    handleActionError(error, '重试 AI 任务失败，请稍后重试')
  } finally {
    actionPending.value = false
  }
}

const releaseConsolePath = computed(() => {
  const key = config.value?.projectKey?.trim()
  return key ? `/projects/${encodeURIComponent(key)}/releases` : ''
})

async function handleTakeover(): Promise<void> {
  const job = displayJob.value
  if (
    !job ||
    !job.canTakeover ||
    !canManage.value ||
    actionPending.value ||
    jobActionBlockedReason.value
  ) {
    return
  }
  const prompt = await promptOptionalReason(
    '人工接管后该 AI 任务将交由你继续处理，可填写接管原因。',
    '人工接管 AI 任务',
    '接管原因（可选，最多 500 字）',
  )
  if (!prompt) {
    return
  }
  actionError.value = ''
  actionPending.value = true
  try {
    await takeoverAiJob(job.id, prompt.value)
    ElMessage.success('已人工接管 AI 任务')
    refreshAfterChange(job.id)
  } catch (error) {
    handleActionError(error, '人工接管失败，请稍后重试')
  } finally {
    actionPending.value = false
  }
}
</script>

<template>
  <section
    v-if="!hidden"
    class="ai-section detail-section"
    data-test="ai-automation-section"
  >
    <div v-if="isPending" class="ai-state" data-test="ai-section-loading">
      <el-skeleton :rows="4" animated />
    </div>

    <div v-else-if="loadError" class="ai-state" data-test="ai-section-load-error">
      <el-alert type="error" show-icon :closable="false" :title="loadError" />
      <el-button size="small" data-test="ai-section-retry" @click="retryLoad">
        重新加载
      </el-button>
    </div>

    <div v-else-if="config" class="ai-body">
      <header class="ai-head">
        <div class="ai-head__main">
          <div class="detail-section__title ai-title">
            AI 自动化
            <el-tag
              size="small"
              type="primary"
              :disable-transitions="true"
              data-test="ai-effective-source"
            >
              {{ configSourceText(config) }}
            </el-tag>
            <span class="section-hint">生效配置来源与已启用阶段 · 活动任务每 3 秒自动刷新</span>
          </div>
          <div class="ai-summary" data-test="ai-effective-summary">
            <span>总开关：{{ config.effective.enabled ? '已启用' : '未启用' }}</span>
            <span>已启用阶段：{{ enabledStageText }}</span>
            <span>自动推进：{{ config.effective.autoAdvance ? '开启' : '关闭' }}</span>
            <span v-if="config.itemOverride.hasOverride">
              需求级覆盖：{{ config.itemOverride.reason || '未填写原因' }}
            </span>
          </div>
        </div>
        <div class="ai-head__actions">
          <el-button
            size="small"
            :disabled="actionPending"
            data-test="ai-refresh"
            @click="refreshAll"
          >
            刷新
          </el-button>
          <el-button
            v-if="canManage && !isTask"
            size="small"
            :disabled="Boolean(overrideDisabledReason) || actionPending"
            :title="overrideDisabledReason || undefined"
            data-test="ai-open-override"
            @click="openOverride"
          >
            需求级覆盖
          </el-button>
          <el-button
            v-if="canManage && !isTask"
            size="small"
            type="primary"
            :disabled="Boolean(mainDisabledReason) || actionPending"
            :title="mainDisabledReason || undefined"
            data-test="ai-start-trigger"
            @click="openTrigger(null)"
          >
            开始 AI 流程
          </el-button>
        </div>
      </header>

      <div v-if="!canManage" class="ai-readonly" data-test="ai-readonly-hint">
        当前角色只读：仅可查看 AI 自动化配置与任务状态，无法触发或修改。
      </div>

      <div v-if="isTask" class="ai-unsupported" data-test="ai-task-unsupported">
        当前类型不支持 AI 自动化
      </div>

      <template v-else>
        <div
          v-if="canManage && mainDisabledReason"
          class="ai-disabled-reason"
          data-test="ai-trigger-disabled-reason"
        >
          无法触发：{{ mainDisabledReason }}
        </div>

        <el-alert
          v-if="actionError"
          type="error"
          show-icon
          :closable="false"
          :title="actionError"
          data-test="ai-action-error"
        />

        <div v-if="isBug" class="bug-safe" data-test="ai-bug-safe-section">
          <div class="bug-safe__head">
            <div>
              <div class="bug-safe__title">BUG 修复安全确认</div>
              <div class="bug-safe__hint" data-test="ai-bug-safe-hint">
                手动触发时可在弹窗中临时确认；定时触发只读取这里已保存的确认状态，未保存或未确认时不会自动触发 BUG 修复任务。
              </div>
            </div>
            <el-tag
              size="small"
              :type="bugSafeConfirmed ? 'success' : 'warning'"
              :disable-transitions="true"
              data-test="ai-bug-safe-status"
            >
              {{ bugSafeConfirmed ? '已保存确认' : '未保存确认' }}
            </el-tag>
          </div>
          <label
            class="bug-safe__confirm"
            :class="{ 'bug-safe__confirm--readonly': !bugSafeEditable }"
          >
            <input
              type="checkbox"
              :checked="bugSafeConfirmed"
              :disabled="!bugSafeEditable || bugSafeSaving"
              data-test="ai-bug-safe-checkbox"
              @change="onBugSafeToggle"
            />
            <span>已确认：本次修复不影响正常业务</span>
            <span v-if="bugSafeSaving" class="bug-safe__saving" data-test="ai-bug-safe-saving">
              保存中…
            </span>
          </label>
          <div v-if="!bugSafeEditable" class="bug-safe__readonly-hint" data-test="ai-bug-safe-readonly">
            {{
              canManage
                ? '项目已归档或工作项已删除，无法修改 BUG 安全确认。'
                : '当前角色只读，仅项目负责人可修改 BUG 安全确认。'
            }}
          </div>
          <el-alert
            v-if="bugSafeError"
            type="error"
            show-icon
            :closable="false"
            :title="bugSafeError"
            data-test="ai-bug-safe-error"
          />
        </div>

        <div v-if="jobsError" class="ai-jobs-error" data-test="ai-jobs-error">
          <el-alert type="warning" show-icon :closable="false" :title="jobsError" />
          <el-button size="small" data-test="ai-jobs-retry" @click="retryJobs">
            重试加载任务
          </el-button>
        </div>

        <AiPrecheckDetails :precheck="config.latestPrecheck" />

        <AiStageProgress :items="stageProgress" />

        <div v-if="canManage" class="ai-stage-actions" data-test="ai-stage-actions">
          <span class="ai-stage-actions__label">分阶段触发</span>
          <el-button
            v-for="stage in AI_DEV_STAGE_ORDER"
            :key="stage"
            size="small"
            :disabled="Boolean(stageDisabledReason(stage)) || actionPending"
            :title="stageDisabledReason(stage) || undefined"
            :data-test="`ai-stage-trigger-${stage}`"
            @click="openTrigger(stage)"
          >
            {{ AI_STAGE_LABELS[stage] }}
          </el-button>
        </div>

        <div
          v-if="displayJob && displayJob.status === 'WAITING_APPROVAL'"
          class="ai-waiting"
          data-test="ai-waiting-approval"
        >
          <span>
            该任务属于历史 AI 发布确认阶段（仅只读追溯）。单任务直接合并入口已停用，请前往项目「发布」台通过联合迭代流程完成发布。
          </span>
          <a
            v-if="releaseConsolePath"
            class="ai-waiting__link"
            :href="releaseConsolePath"
            data-test="ai-waiting-release-link"
          >
            前往项目发布台 →
          </a>
        </div>
        <div
          v-else-if="displayJob && displayJob.status === 'WAITING_HUMAN'"
          class="ai-waiting ai-waiting--human"
          data-test="ai-waiting-human"
        >
          任务等待人工处理，请查看最近错误与日志摘要后决定重试、人工接管或取消。
        </div>

        <div v-if="displayJob && canManage" class="ai-job-actions" data-test="ai-job-actions">
          <el-button
            v-if="displayJob.canCancel"
            size="small"
            type="danger"
            plain
            :disabled="actionPending || Boolean(jobActionBlockedReason)"
            :title="jobActionBlockedReason || undefined"
            data-test="ai-job-cancel"
            @click="handleCancel"
          >
            取消任务
          </el-button>
          <el-button
            v-if="displayJob.canRetry"
            size="small"
            :disabled="actionPending || Boolean(retryBlockedReason)"
            :title="retryBlockedReason || undefined"
            data-test="ai-job-retry"
            @click="handleRetry"
          >
            重试
          </el-button>
          <el-button
            v-if="displayJob.canTakeover"
            size="small"
            :disabled="actionPending || Boolean(jobActionBlockedReason)"
            :title="jobActionBlockedReason || undefined"
            data-test="ai-job-takeover"
            @click="handleTakeover"
          >
            人工接管
          </el-button>
        </div>
        <div
          v-if="displayJob && canManage && jobActionNotice"
          class="ai-disabled-reason"
          data-test="ai-job-disabled-reason"
        >
          {{ jobActionNotice }}
        </div>

        <AiJobTimeline
          :job="displayJob"
          :jobs="jobs"
          :selected-job-id="selectedJobId"
          :loading="detailLoading"
          @select="selectJob"
        />
      </template>

      <AiTriggerDialog
        v-if="!isTask"
        v-model="triggerDialogVisible"
        :item-key="props.itemKey"
        :item-type="itemType"
        :config="config"
        :initial-stage="triggerInitialStage"
        @triggered="onTriggered"
      />

      <AiOverrideDrawer
        v-if="!isTask"
        v-model="overrideDrawerVisible"
        :item-key="props.itemKey"
        :config="config"
        @updated="onOverrideUpdated"
        @reload="onOverrideReload"
      />
    </div>
  </section>
</template>

<style scoped>
.ai-section {
  background: var(--n-0);
  border: 1px solid var(--n-200);
  border-radius: var(--r-lg);
  box-shadow: var(--sh-xs);
  padding: 16px 18px;
}

.ai-state {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 10px;
}

.ai-body {
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.ai-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 14px;
}

.ai-head__main {
  min-width: 0;
}

.ai-title {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
}

.ai-summary {
  display: flex;
  flex-wrap: wrap;
  gap: 4px 14px;
  margin-top: 6px;
  font-size: 11.5px;
  line-height: 18px;
  color: var(--n-600);
}

.ai-head__actions {
  display: flex;
  flex-wrap: wrap;
  flex: none;
  align-items: center;
  gap: 6px;
}

.ai-readonly {
  padding: 8px 10px;
  font-size: 12px;
  color: var(--n-600);
  background: var(--n-50);
  border: 1px solid var(--n-200);
  border-radius: var(--r-sm);
}

.ai-unsupported {
  padding: 12px 14px;
  font-size: 12.5px;
  color: var(--n-600);
  background: var(--n-50);
  border: 1px dashed var(--n-300);
  border-radius: var(--r-md);
}

.ai-disabled-reason {
  padding: 7px 10px;
  font-size: 12px;
  line-height: 18px;
  color: var(--warning-text);
  background: var(--warning-bg);
  border: 1px solid var(--warning-bd);
  border-radius: var(--r-sm);
}

.ai-jobs-error {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 6px;
}

.ai-stage-actions {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
}

.ai-stage-actions__label {
  margin-right: 2px;
  font-size: 11.5px;
  color: var(--n-500);
}

.ai-waiting {
  padding: 8px 10px;
  font-size: 12px;
  line-height: 18px;
  color: var(--brand-700);
  background: var(--brand-50);
  border: 1px solid var(--brand-200);
  border-radius: var(--r-sm);
}

.ai-waiting--human {
  color: var(--warning-text);
  background: var(--warning-bg);
  border-color: var(--warning-bd);
}

.ai-waiting__link {
  margin-left: 8px;
  font-weight: 600;
  color: var(--v3-brand-ink);
  white-space: nowrap;
}

.ai-job-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}

.bug-safe {
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding: 10px 12px;
  border: 1px solid var(--warning-bd);
  border-radius: var(--r-md);
  background: var(--warning-bg);
}

.bug-safe__head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
}

.bug-safe__title {
  font-size: 12.5px;
  font-weight: 600;
  color: var(--n-800);
}

.bug-safe__hint {
  margin-top: 2px;
  font-size: 11.5px;
  line-height: 18px;
  color: var(--n-600);
}

.bug-safe__confirm {
  display: flex;
  align-items: center;
  gap: 7px;
  font-size: 12.5px;
  font-weight: 600;
  color: var(--warning-text);
  cursor: pointer;
}

.bug-safe__confirm--readonly {
  cursor: default;
  color: var(--n-600);
}

.bug-safe__confirm input {
  margin: 0;
}

.bug-safe__saving {
  font-size: 11.5px;
  font-weight: 400;
  color: var(--n-500);
}

.bug-safe__readonly-hint {
  font-size: 11.5px;
  line-height: 17px;
  color: var(--n-500);
}

@media (max-width: 820px) {
  .ai-head {
    flex-direction: column;
  }
}
</style>
