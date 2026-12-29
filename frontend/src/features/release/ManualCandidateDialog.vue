<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue'
import { useMutation, useQuery } from '@tanstack/vue-query'
import { ElMessage } from 'element-plus'
import {
  registerManualReleaseCandidate,
  type DeliveryCandidateResponse,
  type RegisterManualCandidateRequest,
} from '@/api/releases'
import { listWorkItems, type WorkItemResponse } from '@/api/workitems'
import { qk } from '@/api/queryKeys'
import { resolveReleaseErrorMessage } from './releaseFormat'

const props = withDefaults(
  defineProps<{
    modelValue: boolean
    projectKey: string
    defaultItemKey?: string
  }>(),
  {
    defaultItemKey: '',
  },
)

const emit = defineEmits<{
  (e: 'update:modelValue', value: boolean): void
  (e: 'registered', candidate: DeliveryCandidateResponse): void
}>()

interface ManualCandidateForm {
  selectedItemKey: string
  manualItemKey: string
  sourceBranch: string
  sourceSha: string
  changedFilesText: string
  acceptanceCommandsText: string
  requirementSpecRef: string
}

const form = reactive<ManualCandidateForm>({
  selectedItemKey: '',
  manualItemKey: '',
  sourceBranch: '',
  sourceSha: '',
  changedFilesText: '',
  acceptanceCommandsText: '',
  requirementSpecRef: '',
})

const formError = ref('')

const workItemsQuery = useQuery({
  queryKey: computed(() => qk.items(props.projectKey, { page: 1, size: 100 })),
  queryFn: () => listWorkItems(props.projectKey, { page: 1, size: 100 }),
  enabled: computed(() => props.modelValue && Boolean(props.projectKey)),
  staleTime: 30_000,
})

const workItemOptions = computed<WorkItemResponse[]>(
  () => workItemsQuery.data.value?.list ?? [],
)

function resetForm(): void {
  const key = props.defaultItemKey?.trim() || ''
  form.selectedItemKey = key
  form.manualItemKey = key
  form.sourceBranch = ''
  form.sourceSha = ''
  form.changedFilesText = ''
  form.acceptanceCommandsText = ''
  form.requirementSpecRef = ''
  formError.value = ''
}

watch(
  () => props.modelValue,
  (open) => {
    if (open) {
      resetForm()
    }
  },
)

function splitLinesOrComma(text: string): string[] {
  return text
    .split(/[\n,;，；]+/)
    .map((item) => item.trim())
    .filter(Boolean)
}

function splitLinesOnly(text: string): string[] {
  return text
    .split(/\n+/)
    .map((item) => item.trim())
    .filter(Boolean)
}

const registerMutation = useMutation({
  mutationFn: (payload: RegisterManualCandidateRequest) =>
    registerManualReleaseCandidate(props.projectKey, payload, { silentError: true }),
  onSuccess: (candidate) => {
    ElMessage.success(`已登记人工交付单元 ${candidate.itemKey}`)
    emit('registered', candidate)
    emit('update:modelValue', false)
  },
  onError: (error) => {
    formError.value = resolveReleaseErrorMessage(error, '登记人工分支交付单元失败，请检查参数后重试')
  },
})

function onWorkItemSelectChange(value: string | undefined): void {
  form.selectedItemKey = value ?? ''
  if (form.selectedItemKey) {
    form.manualItemKey = form.selectedItemKey
  }
}

function submit(): void {
  formError.value = ''
  const itemKey = (form.manualItemKey || form.selectedItemKey).trim()
  if (!itemKey) {
    formError.value = '请选择或填写关联工作项编号（如 STEADTRACK-44）'
    return
  }
  const sourceBranch = form.sourceBranch.trim()
  if (!sourceBranch) {
    formError.value = '请填写源分支名称（如 feat/STEADTRACK-44）'
    return
  }
  const sourceSha = form.sourceSha.trim()
  if (!/^[0-9a-fA-F]{7,40}$/.test(sourceSha)) {
    formError.value = '请填写合法的 Git 提交 SHA（7~40 位十六进制字符，推荐完整 40 位）'
    return
  }

  const selectedItem = workItemOptions.value.find((item) => item.itemKey === itemKey)
  const changedFiles = splitLinesOrComma(form.changedFilesText)
  const acceptanceTestCommands = splitLinesOnly(form.acceptanceCommandsText)
  const requirementSpecRef = form.requirementSpecRef.trim()

  const payload: RegisterManualCandidateRequest = {
    workItemId: selectedItem?.id ?? null,
    itemKey,
    sourceBranch,
    sourceSha,
    changedFiles,
    acceptanceTestCommands,
    requirementSpecRef: requirementSpecRef || null,
  }
  registerMutation.mutate(payload)
}

function close(): void {
  if (registerMutation.isPending.value) {
    return
  }
  emit('update:modelValue', false)
}
</script>

<template>
  <el-dialog
    :model-value="modelValue"
    title="登记人工分支交付单元"
    width="min(560px, calc(100vw - 24px))"
    :close-on-click-modal="!registerMutation.isPending.value"
    data-test="manual-candidate-dialog"
    @close="close"
  >
    <p class="dialog-lead">
      将人工开发且已验收通过的特性分支登记到待集成候选池，供后续与 AI 交付分支共同编排入集发布。
    </p>

    <el-alert
      v-if="formError"
      class="mb-3"
      type="error"
      show-icon
      :closable="false"
      :title="formError"
      data-test="manual-candidate-error"
    />

    <el-form label-position="top" @submit.prevent="submit">
      <el-form-item label="选择项目工作项（可选，支持搜索）">
        <el-select
          :model-value="form.selectedItemKey"
          class="w-full"
          filterable
          clearable
          value-on-clear=""
          placeholder="搜索工作项编号或标题"
          no-match-text="无匹配项"
          :loading="workItemsQuery.isPending.value"
          data-test="manual-candidate-item-select"
          @change="onWorkItemSelectChange"
        >
          <el-option
            v-for="item in workItemOptions"
            :key="item.itemKey"
            :label="`${item.itemKey} · ${item.title}`"
            :value="item.itemKey"
          />
        </el-select>
      </el-form-item>

      <el-form-item label="工作项编号（必填）">
        <el-input
          v-model="form.manualItemKey"
          placeholder="例如 STEADTRACK-44"
          data-test="manual-candidate-item-key"
        />
      </el-form-item>

      <div class="form-row-2">
        <el-form-item label="源分支名称（必填）">
          <el-input
            v-model="form.sourceBranch"
            placeholder="例如 feat/STEADTRACK-44"
            data-test="manual-candidate-branch"
          />
        </el-form-item>
        <el-form-item label="源提交 SHA（必填）">
          <el-input
            v-model="form.sourceSha"
            maxlength="40"
            placeholder="推荐完整 40 位提交 SHA"
            data-test="manual-candidate-sha"
          />
        </el-form-item>
      </div>

      <el-form-item label="变更文件清单（可选，换行或逗号分隔）">
        <el-input
          v-model="form.changedFilesText"
          type="textarea"
          :rows="2"
          placeholder="例如 backend/src/main/java/OrderService.java"
          data-test="manual-candidate-files"
        />
      </el-form-item>

      <el-form-item label="验收测试命令（可选，每行一条，供冲突解决后自动复验）">
        <el-input
          v-model="form.acceptanceCommandsText"
          type="textarea"
          :rows="2"
          placeholder="例如 mvn test -Dtest=OrderServiceTest"
          data-test="manual-candidate-tests"
        />
      </el-form-item>

      <el-form-item label="需求规格引用（可选）">
        <el-input
          v-model="form.requirementSpecRef"
          placeholder="关联需求文档或补充说明"
          data-test="manual-candidate-spec"
        />
      </el-form-item>
    </el-form>

    <template #footer>
      <el-button
        :disabled="registerMutation.isPending.value"
        data-test="manual-candidate-cancel"
        @click="close"
      >
        取消
      </el-button>
      <el-button
        type="primary"
        :loading="registerMutation.isPending.value"
        data-test="manual-candidate-submit"
        @click="submit"
      >
        确认登记
      </el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.dialog-lead {
  margin: 0 0 12px;
  font-size: 13px;
  line-height: 20px;
  color: var(--v3-ink-3, #69635a);
}

.w-full {
  width: 100%;
}

.mb-3 {
  margin-bottom: 12px;
}

.form-row-2 {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 12px;
}

@media (max-width: 640px) {
  .form-row-2 {
    grid-template-columns: minmax(0, 1fr);
  }
}
</style>
