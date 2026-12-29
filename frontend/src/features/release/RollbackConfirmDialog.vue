<script setup lang="ts">
import { computed, inject, reactive, ref, watch } from 'vue'
import { routerKey } from 'vue-router'
import { useMutation } from '@tanstack/vue-query'
import { ElMessage } from 'element-plus'
import {
  rollbackJointIteration,
  type JointIterationDetailResponse,
  type RollbackJointIterationRequest,
  type RollbackMode,
} from '@/api/releases'
import { resolveReleaseErrorMessage, rollbackModeText, shortSha } from './releaseFormat'

export interface RollbackTargetInfo {
  id: string
  jointIterationKey: string
  title: string
  releaseTag?: string | null
  releaseCommitSha?: string | null
  releaseArtifactRef?: string | null
  rollbackMode?: RollbackMode | null
}

const props = defineProps<{
  modelValue: boolean
  projectKey: string
  target: RollbackTargetInfo | null
}>()

const emit = defineEmits<{
  (e: 'update:modelValue', value: boolean): void
  (e: 'rolled-back', detail: JointIterationDetailResponse): void
}>()

const router = inject(routerKey, null)

const form = reactive({
  reason: '',
  artifactOnly: false,
  confirmForwardFix: false,
})

const formError = ref('')

const isForwardFixOnly = computed(() => props.target?.rollbackMode === 'FORWARD_FIX_ONLY')

watch(
  () => [props.modelValue, props.target?.id] as const,
  ([open]) => {
    if (!open) {
      return
    }
    form.reason = ''
    form.artifactOnly = false
    form.confirmForwardFix = false
    formError.value = ''
  },
)

const rollbackMutation = useMutation({
  mutationFn: (payload: RollbackJointIterationRequest) => {
    if (!props.target) {
      return Promise.reject(new Error('缺少待回滚的联合迭代集'))
    }
    return rollbackJointIteration(props.projectKey, props.target.id, payload, {
      silentError: true,
    })
  },
  onSuccess: (detail) => {
    ElMessage.success(`已触发 ${detail.jointIterationKey} 整体回滚`)
    emit('rolled-back', detail)
    emit('update:modelValue', false)
  },
  onError: (error) => {
    formError.value = resolveReleaseErrorMessage(error, '触发整体回滚失败，请稍后重试')
  },
})

const canSubmit = computed(() => {
  if (rollbackMutation.isPending.value || !props.target || isForwardFixOnly.value) {
    return false
  }
  return Boolean(form.reason.trim())
})

function submit(): void {
  formError.value = ''
  if (!props.target || isForwardFixOnly.value) {
    return
  }
  const reason = form.reason.trim()
  if (!reason) {
    formError.value = '请填写整体回滚原因，将同步写入工作项与发布审计时间线'
    return
  }
  rollbackMutation.mutate({
    reason,
    artifactOnly: form.artifactOnly,
  })
}

function goToForwardFixCandidates(): void {
  emit('update:modelValue', false)
  if (!router) {
    return
  }
  void router.push({
    name: 'project-releases',
    params: { projectKey: props.projectKey },
  })
}

function close(): void {
  if (rollbackMutation.isPending.value) {
    return
  }
  emit('update:modelValue', false)
}
</script>

<template>
  <el-dialog
    :model-value="modelValue"
    title="确认整体回滚联合迭代集"
    width="min(560px, calc(100vw - 24px))"
    :close-on-click-modal="!rollbackMutation.isPending.value"
    data-test="rollback-confirm-dialog"
    @close="close"
  >
    <template v-if="target">
      <div class="rollback-target">
        <div class="rollback-target__row">
          <span class="rollback-target__label">联合迭代集</span>
          <strong>{{ target.jointIterationKey }} · {{ target.title }}</strong>
        </div>
        <div class="rollback-target__row">
          <span class="rollback-target__label">发布标签 / 提交</span>
          <span>
            <code>{{ target.releaseTag || '—' }}</code>
            <code v-if="target.releaseCommitSha" :title="target.releaseCommitSha">
              {{ shortSha(target.releaseCommitSha) }}
            </code>
          </span>
        </div>
        <div v-if="target.releaseArtifactRef" class="rollback-target__row">
          <span class="rollback-target__label">发布制品</span>
          <code>{{ target.releaseArtifactRef }}</code>
        </div>
        <div class="rollback-target__row">
          <span class="rollback-target__label">回滚模式</span>
          <el-tag
            size="small"
            :type="isForwardFixOnly ? 'danger' : 'warning'"
            data-test="rollback-mode-tag"
          >
            {{ rollbackModeText(target.rollbackMode ?? 'STANDARD_REVERT') }}
          </el-tag>
        </div>
      </div>

      <el-alert
        v-if="isForwardFixOnly"
        class="mb-3"
        type="error"
        show-icon
        :closable="false"
        title="警示：该发布含不可逆数据库或状态变更（FORWARD_FIX_ONLY）"
        description="后端安全门禁已强制禁止对含不可逆数据库或状态变更的发布执行代码 git revert 回滚。如需应急止血，请在部署层切回上一稳定制品并立即发起向前修复联合迭代集。"
        data-test="rollback-forward-fix-alert"
      />
      <template v-else>
        <el-alert
          class="mb-3"
          type="warning"
          show-icon
          :closable="false"
          title="标准整体回滚说明（STANDARD_REVERT）"
          description="将基于发布快照回切上一稳定制品并对单一发布提交执行代码 revert 合入主干，成员工作项将被重新打开并标记为已回滚。注意：回滚后严禁直接重新合并旧任务分支。"
          data-test="rollback-standard-alert"
        />

        <el-alert
          v-if="formError"
          class="mb-3"
          type="error"
          show-icon
          :closable="false"
          :title="formError"
          data-test="rollback-error"
        />

        <el-form label-position="top" @submit.prevent="submit">
          <el-form-item label="回滚原因（必填）">
            <el-input
              v-model="form.reason"
              type="textarea"
              :rows="2"
              maxlength="300"
              placeholder="请说明触发整体回滚的原因或线上故障现象"
              data-test="rollback-reason-input"
            />
          </el-form-item>

          <div class="rollback-options">
            <el-checkbox v-model="form.artifactOnly" data-test="rollback-artifact-only">
              仅回切线上制品与流量（不自动对代码基线执行 git revert）
            </el-checkbox>
          </div>
        </el-form>
      </template>
    </template>

    <template #footer>
      <el-button
        :disabled="rollbackMutation.isPending.value"
        data-test="rollback-cancel-btn"
        @click="close"
      >
        {{ isForwardFixOnly ? '关闭' : '取消' }}
      </el-button>
      <el-button
        v-if="isForwardFixOnly"
        type="primary"
        data-test="rollback-go-forward-fix-btn"
        @click="goToForwardFixCandidates"
      >
        前往候选池创建向前修复集
      </el-button>
      <el-button
        v-else
        type="danger"
        :loading="rollbackMutation.isPending.value"
        :disabled="!canSubmit"
        data-test="rollback-submit-btn"
        @click="submit"
      >
        确认执行整体回滚
      </el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.mb-3 {
  margin-bottom: 12px;
}

.rollback-target {
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding: 12px;
  margin-bottom: 12px;
  border-radius: var(--r-md, 10px);
  background: var(--v3-surface-2, #faf9f6);
  border: 1px solid var(--n-200, #e4dfd6);
  font-size: 13px;
}

.rollback-target__row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}

.rollback-target__label {
  font-size: 12px;
  color: var(--v3-ink-3, #69635a);
}

.rollback-target code {
  font-family: var(--font-mono, monospace);
  background: var(--n-100, #efece6);
  padding: 1px 6px;
  border-radius: 4px;
  margin-left: 4px;
  font-size: 12px;
}

.rollback-options {
  display: flex;
  flex-direction: column;
  gap: 8px;
}
</style>
