<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { RouterLink } from 'vue-router'
import { useQuery, useQueryClient } from '@tanstack/vue-query'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  aiStageLabel,
  createAiIdempotencyKey,
  fetchWorkItemLinkedAiJobs,
  retryAiJob,
  type AiJob,
} from '@/api/ai'
import type { StateCategory } from '@/api/types'
import {
  aiJobStatusText,
  aiJobStatusTone,
  formatAiDateTime,
  isAiErrorCode,
  resolveAiErrorMessage,
} from '@/features/ai/aiFormat'
import { aiKeys } from '@/features/ai/aiQueryKeys'

/**
 * BUG 详情页「关联的 AI 异常任务」轻量区块（STEADTRACK-73）。
 *
 * - 当 AI 功能未启用或该 BUG 无关联异常任务时静默隐藏；
 * - BUG 标记为「已完成」（stateCategory === 'done'）后，支持逐条或一键批量重试仍可重试的关联异常单。
 */
const props = withDefaults(
  defineProps<{
    itemKey: string
    itemStateCategory: StateCategory | string
    projectArchived?: boolean
  }>(),
  {
    projectArchived: false,
  },
)

const queryClient = useQueryClient()

const linkedQuery = useQuery({
  queryKey: computed(() => aiKeys.workItemLinkedAiJobs(props.itemKey)),
  queryFn: () => fetchWorkItemLinkedAiJobs(props.itemKey),
  enabled: computed(() => Boolean(props.itemKey)),
})

const featureDisabled = computed(() => isAiErrorCode(linkedQuery.error.value, 7001))
const data = computed(() => linkedQuery.data.value ?? null)
const jobs = computed<AiJob[]>(() => data.value?.jobs ?? [])
const visible = computed(() => !featureDisabled.value && jobs.value.length > 0)

const bugCompleted = computed(() => {
  const propCategory = props.itemStateCategory?.trim().toLowerCase()
  if (propCategory) {
    return propCategory === 'done'
  }
  return Boolean(data.value?.bugCompleted)
})

watch(
  () => props.itemStateCategory,
  (next, prev) => {
    if (prev !== undefined && next !== prev && props.itemKey && !featureDisabled.value) {
      void linkedQuery.refetch()
    }
  },
)

const canManageRetry = computed(
  () => Boolean(data.value?.canManageAi) && !props.projectArchived && bugCompleted.value,
)

const retryableJobs = computed(() => jobs.value.filter((job) => job.canRetry))

const pendingJobId = ref<string | null>(null)
const batchRetrying = ref(false)
const actionError = ref('')

function itemLink(job: AiJob): string {
  return `/projects/${encodeURIComponent(job.projectKey)}/items/${encodeURIComponent(job.itemKey)}`
}

async function refreshAfterRetry(): Promise<void> {
  await Promise.all([
    queryClient.invalidateQueries({ queryKey: aiKeys.workItemLinkedAiJobs(props.itemKey) }),
    queryClient.invalidateQueries({ queryKey: ['ai', 'all-jobs'] }),
  ])
}

async function retrySingle(job: AiJob): Promise<void> {
  if (!canManageRetry.value || !job.canRetry || pendingJobId.value || batchRetrying.value) {
    return
  }
  let feedback: string | null
  try {
    const result = await ElMessageBox.prompt(
      `确认重新执行异常任务 #${job.id}（${job.itemKey} · ${job.stageLabel || aiStageLabel(job.stage)}）？`,
      '重试关联 AI 异常任务',
      {
        confirmButtonText: '确认重试',
        cancelButtonText: '取消',
        inputPlaceholder: '可选：补充给执行器的修复说明（最多 500 字）',
        inputValue: `关联 BUG 修复单 ${props.itemKey} 已完成，发起重试`,
        inputValidator: (input) => (input ?? '').trim().length <= 500 || '内容不能超过 500 字',
      },
    )
    feedback = (result.value ?? '').trim() || null
  } catch {
    return
  }

  pendingJobId.value = job.id
  actionError.value = ''
  try {
    await retryAiJob(job.id, {
      feedback,
      idempotencyKey: createAiIdempotencyKey(`bug-retry-${job.id}`),
    })
    ElMessage.success(`已为任务 #${job.id} 创建重试任务`)
    await refreshAfterRetry()
  } catch (error) {
    actionError.value = resolveAiErrorMessage(error, `重试任务 #${job.id} 失败，请稍后重试`)
  } finally {
    pendingJobId.value = null
  }
}

async function retryAll(): Promise<void> {
  if (
    !canManageRetry.value ||
    retryableJobs.value.length === 0 ||
    pendingJobId.value ||
    batchRetrying.value
  ) {
    return
  }
  const targets = [...retryableJobs.value]
  try {
    await ElMessageBox.confirm(
      `将对 ${targets.length} 条仍处于失败状态的关联 AI 异常任务逐条发起重试（复用原阶段与预检复验），确认继续？`,
      '一键批量重试关联异常任务',
      {
        type: 'info',
        confirmButtonText: '确认批量重试',
        cancelButtonText: '取消',
      },
    )
  } catch {
    return
  }

  batchRetrying.value = true
  actionError.value = ''
  let succeeded = 0
  const failures: string[] = []
  try {
    for (const job of targets) {
      try {
        await retryAiJob(job.id, {
          feedback: `关联 BUG 修复单 ${props.itemKey} 已完成，发起批量重试`,
          idempotencyKey: createAiIdempotencyKey(`bug-batch-${job.id}`),
        })
        succeeded += 1
      } catch (error) {
        failures.push(`#${job.id}（${resolveAiErrorMessage(error, '重试失败')}）`)
      }
    }
    if (succeeded > 0 && failures.length === 0) {
      ElMessage.success(`已批量发起 ${succeeded} 条异常任务重试`)
    } else if (succeeded > 0 && failures.length > 0) {
      ElMessage.warning(`已发起 ${succeeded} 条重试，${failures.length} 条未触发`)
      actionError.value = `部分任务未能重试：${failures.join('；')}`
    } else if (failures.length > 0) {
      actionError.value = `批量重试失败：${failures.join('；')}`
    }
    await refreshAfterRetry()
  } finally {
    batchRetrying.value = false
  }
}
</script>

<template>
  <section
    v-if="visible"
    class="detail-section linked-ai-section"
    data-test="bug-linked-ai-jobs-section"
  >
    <div class="detail-section__title">
      关联的 AI 异常任务
      <span class="count-badge" data-test="bug-linked-ai-jobs-count">{{ jobs.length }}</span>
      <span class="section-hint">
        {{ bugCompleted ? '修复已完成，可重试关联异常单' : 'BUG 标记完成后可发起一键批量重试' }}
      </span>
      <el-button
        v-if="canManageRetry && retryableJobs.length > 0"
        size="small"
        type="primary"
        plain
        class="section-action"
        :loading="batchRetrying"
        :disabled="Boolean(pendingJobId)"
        data-test="bug-linked-ai-batch-retry"
        @click="retryAll"
      >
        一键批量重试（{{ retryableJobs.length }} 条）
      </el-button>
    </div>

    <el-alert
      v-if="bugCompleted && retryableJobs.length > 0"
      type="success"
      show-icon
      :closable="false"
      class="linked-ai-banner"
      :title="`该 BUG 修复单已完成，共有 ${retryableJobs.length} 条关联异常任务可发起重试`"
      data-test="bug-linked-ai-done-banner"
    />

    <el-alert
      v-if="actionError"
      type="error"
      show-icon
      :closable="false"
      class="linked-ai-banner"
      :title="actionError"
      data-test="bug-linked-ai-action-error"
    />

    <ul class="linked-ai-list" data-test="bug-linked-ai-jobs-list">
      <li
        v-for="job in jobs"
        :key="job.id"
        class="linked-ai-row"
        data-test="bug-linked-ai-job-row"
        :data-job-id="job.id"
      >
        <div class="linked-ai-row__main">
          <div class="linked-ai-row__top">
            <span class="mono linked-ai-row__id">#{{ job.id }}</span>
            <RouterLink class="linked-ai-row__link" :to="itemLink(job)">
              <span class="mono">{{ job.itemKey }}</span>
              <span>{{ job.itemTitle || '（未命名）' }}</span>
            </RouterLink>
            <el-tag
              size="small"
              :type="aiJobStatusTone(job.status)"
              :disable-transitions="true"
              data-test="bug-linked-ai-job-status"
            >
              {{ aiJobStatusText(job.status) }}
            </el-tag>
            <span class="linked-ai-row__stage">
              {{ job.stageLabel || aiStageLabel(job.stage) }}
            </span>
          </div>
          <div class="linked-ai-row__meta">
            <span v-if="job.errorCode" class="mono">{{ job.errorCode }}</span>
            <span v-if="job.errorCode">·</span>
            <span>节点 {{ job.leaseOwner || '—' }}</span>
            <span>·</span>
            <span>{{ formatAiDateTime(job.finishedAt || job.updatedAt || job.createdAt) }}</span>
          </div>
          <div v-if="job.errorMessage" class="linked-ai-row__error">
            {{ job.errorMessage }}
          </div>
        </div>

        <div class="linked-ai-row__actions">
          <el-button
            v-if="canManageRetry && job.canRetry"
            size="small"
            type="primary"
            plain
            :loading="pendingJobId === job.id"
            :disabled="batchRetrying || (Boolean(pendingJobId) && pendingJobId !== job.id)"
            data-test="bug-linked-ai-retry-btn"
            @click="retrySingle(job)"
          >
            重试任务
          </el-button>
        </div>
      </li>
    </ul>
  </section>
</template>

<style scoped>
.linked-ai-banner {
  margin-bottom: 10px;
}

.linked-ai-list {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.linked-ai-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 10px 12px;
  border-radius: 10px;
  background: var(--v3-surface-2, #f7f8fa);
  border: 1px solid var(--v3-line, #e6e8ec);
}

.linked-ai-row__main {
  min-width: 0;
  flex: 1;
}

.linked-ai-row__top {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.linked-ai-row__id {
  font-size: 11.5px;
  color: var(--v3-ink-3, #7a8194);
}

.linked-ai-row__link {
  display: inline-flex;
  align-items: baseline;
  gap: 6px;
  font-size: 12.5px;
  font-weight: 600;
  color: var(--v3-brand-ink, #3b5ccc);
  text-decoration: none;
}

.linked-ai-row__link:hover {
  text-decoration: underline;
}

.linked-ai-row__stage {
  font-size: 11.5px;
  padding: 1px 8px;
  border-radius: 99px;
  background: rgba(var(--v3-rgb, 31, 36, 48), 0.06);
  color: var(--v3-ink-2, #4b5264);
}

.linked-ai-row__meta {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 4px 6px;
  margin-top: 4px;
  font-size: 11.5px;
  color: var(--v3-ink-3, #7a8194);
}

.linked-ai-row__error {
  margin-top: 4px;
  font-size: 12px;
  color: var(--v3-err, #d93025);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.linked-ai-row__actions {
  flex-shrink: 0;
}

.mono {
  font-family: var(--font-mono, ui-monospace, monospace);
}
</style>
