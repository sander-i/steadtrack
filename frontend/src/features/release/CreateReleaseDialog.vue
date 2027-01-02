<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue'
import { useMutation, useQuery } from '@tanstack/vue-query'
import { ElMessage } from 'element-plus'
import { listIterations, type IterationRecord } from '@/api/iterations'
import { iterationKeys } from '@/api/queryKeys'
import {
  createJointIteration,
  createReleaseIdempotencyKey,
  fetchProjectReleasePolicy,
  updateJointIterationMembers,
  type CreateJointIterationRequest,
  type DeliveryCandidateResponse,
  type JointIterationDetailResponse,
  type JointIterationSummaryResponse,
} from '@/api/releases'
import {
  formatBranchShortName,
  jointIterationStatusText,
  normalizeBranchName,
  producerTypeText,
  resolveReleaseErrorMessage,
  shortSha,
} from './releaseFormat'
import ReleaseBranchSelect from './ReleaseBranchSelect.vue'
import { releaseKeys } from './releaseQueryKeys'
import { useReleaseBranches } from './useReleaseBranches'

const props = withDefaults(
  defineProps<{
    modelValue: boolean
    mode?: 'create' | 'join'
    projectKey: string
    defaultBaseBranch?: string
    localBranches?: readonly string[]
    defaultIterationId?: string
    selectedCandidates: ReadonlyArray<DeliveryCandidateResponse>
    joinableReleases?: ReadonlyArray<JointIterationSummaryResponse>
  }>(),
  {
    mode: 'create',
    defaultBaseBranch: '',
    localBranches: undefined,
    defaultIterationId: '',
    joinableReleases: () => [],
  },
)

const emit = defineEmits<{
  (e: 'update:modelValue', value: boolean): void
  (e: 'completed', detail: JointIterationDetailResponse): void
}>()

interface CreateFormState {
  title: string
  description: string
  baseRef: string
  iterationId: string
  autoPrecheck: boolean
  targetReleaseId: string
  reason: string
}

const form = reactive<CreateFormState>({
  title: '',
  description: '',
  baseRef: '',
  iterationId: '',
  autoPrecheck: true,
  targetReleaseId: '',
  reason: '',
})

const formError = ref('')

const creating = computed(() => props.modelValue && props.mode === 'create' && Boolean(props.projectKey))
const branchesQuery = useReleaseBranches(() => props.projectKey, () => creating.value)
// 从工作项或迭代页面直接打开时，工作台没有提供当前基线。
const policyQuery = useQuery({
  queryKey: computed(() => releaseKeys.policy(props.projectKey)),
  queryFn: () => fetchProjectReleasePolicy(props.projectKey, { silentError: true }),
  enabled: computed(() => creating.value && !props.defaultBaseBranch),
  retry: false,
})
const baseBranch = computed({
  get: () =>
    form.baseRef ||
    normalizeBranchName(props.defaultBaseBranch) ||
    normalizeBranchName(policyQuery.data.value?.defaultBaseRef) ||
    normalizeBranchName(branchesQuery.data.value?.defaultBranch) ||
    'main',
  set: (name: string) => {
    form.baseRef = normalizeBranchName(name)
  },
})

const iterationsQuery = useQuery({
  queryKey: computed(() => iterationKeys.list(props.projectKey)),
  queryFn: () => listIterations(props.projectKey),
  enabled: creating,
  staleTime: 30_000,
})

const iterationOptions = computed<IterationRecord[]>(() => iterationsQuery.data.value ?? [])

function buildDefaultTitle(candidates: ReadonlyArray<DeliveryCandidateResponse>): string {
  if (candidates.length === 0) {
    return ''
  }
  if (candidates.length === 1) {
    const only = candidates[0]
    return only ? `${only.itemKey} ${only.itemTitle ?? '联合发布'}`.trim() : ''
  }
  const head = candidates
    .slice(0, 2)
    .map((item) => item.itemKey)
    .join(' + ')
  return candidates.length > 2 ? `${head} 等 ${candidates.length} 项联合发布` : `${head} 联合发布`
}

watch(
  () => [props.modelValue, props.mode] as const,
  ([open]) => {
    if (!open) {
      return
    }
    formError.value = ''
    form.title = buildDefaultTitle(props.selectedCandidates)
    form.description = ''
    form.baseRef = ''
    form.iterationId = props.defaultIterationId?.trim() || ''
    form.autoPrecheck = true
    form.targetReleaseId = props.joinableReleases[0]?.id ?? ''
    form.reason = ''
  },
)

const createMutation = useMutation({
  mutationFn: (payload: CreateJointIterationRequest) =>
    createJointIteration(props.projectKey, payload, { silentError: true }),
  onSuccess: (detail) => {
    ElMessage.success(`已创建联合迭代集 ${detail.jointIterationKey}（r${detail.currentRevision}）`)
    emit('completed', detail)
    emit('update:modelValue', false)
  },
  onError: (error) => {
    formError.value = resolveReleaseErrorMessage(error, '创建联合迭代集失败，请稍后重试')
  },
})

const joinMutation = useMutation({
  mutationFn: (variables: { releaseId: string; workItemIds: string[]; reason?: string }) =>
    updateJointIterationMembers(
      props.projectKey,
      variables.releaseId,
      {
        action: 'ADD',
        workItemIds: variables.workItemIds,
        reason: variables.reason || null,
      },
      { silentError: true },
    ),
  onSuccess: (detail) => {
    ElMessage.success(
      `已加入联合迭代集 ${detail.jointIterationKey}，生成新清单版本 r${detail.currentRevision}`,
    )
    emit('completed', detail)
    emit('update:modelValue', false)
  },
  onError: (error) => {
    formError.value = resolveReleaseErrorMessage(error, '加入已有联合迭代集失败，请稍后重试')
  },
})

const isPending = computed(() => createMutation.isPending.value || joinMutation.isPending.value)

const dialogTitle = computed(() =>
  props.mode === 'join' ? '加入已有联合迭代集' : '创建联合迭代集',
)

function submit(): void {
  formError.value = ''
  const workItemIds = props.selectedCandidates.map((item) => item.workItemId)
  if (workItemIds.length === 0) {
    formError.value = '请至少选择一个待集成交付单元'
    return
  }

  if (props.mode === 'join') {
    if (!form.targetReleaseId) {
      formError.value = '请选择要加入的联合迭代集'
      return
    }
    joinMutation.mutate({
      releaseId: form.targetReleaseId,
      workItemIds,
      reason: form.reason.trim() || undefined,
    })
    return
  }

  const title = form.title.trim()
  if (!title) {
    formError.value = '请填写联合迭代集标题'
    return
  }
  createMutation.mutate({
    title,
    description: form.description.trim() || null,
    iterationId: form.iterationId || null,
    baseRef: baseBranch.value,
    workItemIds,
    autoPrecheck: form.autoPrecheck,
    idempotencyKey: createReleaseIdempotencyKey(),
  })
}

function close(): void {
  if (isPending.value) {
    return
  }
  emit('update:modelValue', false)
}
</script>

<template>
  <el-dialog
    :model-value="modelValue"
    :title="dialogTitle"
    width="min(600px, calc(100vw - 24px))"
    :close-on-click-modal="!isPending"
    data-test="create-release-dialog"
    @close="close"
  >
    <el-alert
      v-if="formError"
      class="mb-3"
      type="error"
      show-icon
      :closable="false"
      :title="formError"
      data-test="create-release-error"
    />

    <div class="selected-summary" data-test="create-release-selected-list">
      <div class="selected-summary__title">
        已选待集成交付单元（{{ selectedCandidates.length }} 项，严禁集合嵌套）
      </div>
      <div v-if="selectedCandidates.length === 0" class="selected-summary__empty">
        尚未勾选交付单元，请先在待集成候选池勾选工作项。
      </div>
      <ul v-else class="selected-summary__items">
        <li v-for="item in selectedCandidates" :key="item.id" class="selected-summary__item">
          <el-tag size="small" :type="item.producerType === 'AI' ? 'primary' : 'info'">
            {{ producerTypeText(item.producerType) }}
          </el-tag>
          <strong>{{ item.itemKey }}</strong>
          <span class="selected-summary__item-title">{{ item.itemTitle || '—' }}</span>
          <code>{{ formatBranchShortName(item.sourceBranch) }}@{{ shortSha(item.sourceSha) }}</code>
        </li>
      </ul>
    </div>

    <el-form v-if="mode === 'create'" label-position="top" @submit.prevent="submit">
      <el-form-item label="联合迭代集标题（必填）">
        <el-input
          v-model="form.title"
          maxlength="120"
          placeholder="例如 订单与权限联合发布"
          data-test="create-release-title"
        />
      </el-form-item>

      <div class="form-row-2">
        <el-form-item label="目标基线分支">
          <ReleaseBranchSelect
            v-model="baseBranch"
            :remote="branchesQuery.data.value"
            :failed="branchesQuery.isError.value"
            :extra-branches="localBranches ?? [policyQuery.data.value?.defaultBaseRef ?? '']"
            class="w-full"
            data-test="create-release-base-ref"
          />
        </el-form-item>

        <el-form-item label="关联迭代（可选）">
          <el-select
            v-model="form.iterationId"
            class="w-full"
            filterable
            clearable
            value-on-clear=""
            placeholder="选择关联迭代"
            no-match-text="无匹配项"
            data-test="create-release-iteration"
          >
            <el-option
              v-for="iter in iterationOptions"
              :key="iter.id"
              :label="iter.name"
              :value="iter.id"
            />
          </el-select>
        </el-form-item>
      </div>

      <el-form-item label="发布说明（可选）">
        <el-input
          v-model="form.description"
          type="textarea"
          :rows="2"
          placeholder="补充本次联合集成的背景、依赖或回归重点"
          data-test="create-release-description"
        />
      </el-form-item>

      <div class="switch-inline">
        <span>创建 r1 后自动启动只读 L1/L2 冲突预检</span>
        <el-switch v-model="form.autoPrecheck" data-test="create-release-auto-precheck" />
      </div>
    </el-form>

    <el-form v-else label-position="top" @submit.prevent="submit">
      <el-form-item label="选择目标联合迭代集（加入后将生成新的清单版本 r+1）">
        <el-select
          v-model="form.targetReleaseId"
          class="w-full"
          filterable
          placeholder="选择进行中的联合迭代集"
          no-match-text="无匹配项"
          data-test="join-release-select"
        >
          <el-option
            v-for="rel in joinableReleases"
            :key="rel.id"
            :label="`${rel.jointIterationKey} · ${rel.title}（${jointIterationStatusText(rel.status)} · r${rel.currentRevision}）`"
            :value="rel.id"
          />
        </el-select>
      </el-form-item>

      <el-form-item label="追加成员原因（可选，写入审计时间线）">
        <el-input
          v-model="form.reason"
          placeholder="例如 补充关联修复分支一并验证发布"
          data-test="join-release-reason"
        />
      </el-form-item>
    </el-form>

    <template #footer>
      <el-button :disabled="isPending" data-test="create-release-cancel" @click="close">
        取消
      </el-button>
      <el-button
        type="primary"
        :loading="isPending"
        :disabled="selectedCandidates.length === 0"
        data-test="create-release-submit"
        @click="submit"
      >
        {{ mode === 'join' ? '确认加入并生成新版本' : '创建联合迭代集' }}
      </el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.mb-3 {
  margin-bottom: 12px;
}

.w-full {
  width: 100%;
}

.selected-summary {
  margin-bottom: 14px;
  padding: 10px 12px;
  border-radius: var(--r-md, 10px);
  background: var(--v3-surface-2, #faf9f6);
  border: 1px solid var(--n-200, #e4dfd6);
}

.selected-summary__title {
  font-size: 12px;
  font-weight: 600;
  color: var(--v3-ink-2, #544e44);
  margin-bottom: 8px;
}

.selected-summary__empty {
  font-size: 12px;
  color: var(--v3-ink-3, #69635a);
}

.selected-summary__items {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 6px;
  max-height: 160px;
  overflow: auto;
}

.selected-summary__item {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 12px;
  flex-wrap: wrap;
}

.selected-summary__item-title {
  color: var(--v3-ink-2, #544e44);
}

.selected-summary__item code {
  background: var(--n-100, #efece6);
  padding: 1px 6px;
  border-radius: 4px;
  font-family: var(--font-mono, monospace);
}

.form-row-2 {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 12px;
}

.switch-inline {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 10px 12px;
  border-radius: var(--r-sm, 8px);
  background: var(--v3-surface-2, #faf9f6);
  font-size: 13px;
}

@media (max-width: 640px) {
  .form-row-2 {
    grid-template-columns: minmax(0, 1fr);
  }
}
</style>
