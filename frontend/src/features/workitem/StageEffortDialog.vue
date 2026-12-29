<script setup lang="ts">
/**
 * 人工阶段工时编辑弹窗（STEADTRACK-32 §3.2 / §5）。
 *
 * 校验与后端 8003 一致：基础与缓冲成对填写，缓冲 ≥ 基础 20%，
 * 总预估 ≤ 9999.99，实际 0–9999.99，均最多 2 位小数，备注 ≤ 512。
 * 更新携带 `If-Match` 版本号；409 + 8006 内联提示冲突并回传当前版本。
 */
import { computed, reactive, ref, watch } from 'vue'
import { useMutation } from '@tanstack/vue-query'
import { ElMessage, type FormInstance, type FormItemRule, type FormRules } from 'element-plus'
import {
  updateStageHuman,
  type StageEffortConflictDetails,
  type StageEffortRecord,
  type StageHumanUpdatePayload,
  type StageKey,
} from '@/api/stageEfforts'
import { ApiError } from '@/api/types'
import {
  MAX_STAGE_HOURS,
  MAX_STAGE_NOTE_LENGTH,
  defaultBufferHours,
  formatHours,
  totalEstimatedHours,
  validateStageActualHours,
  validateStageBaseHours,
  validateStageBufferHours,
  validateStageNote,
} from '@/features/workitem/stageEffortValidation'
import { errorMessage } from '@/utils/error'

interface Props {
  modelValue: boolean
  itemKey: string
  stage: StageKey
  stageLabel: string
  record?: StageEffortRecord | null
}

const props = withDefaults(defineProps<Props>(), {
  record: null,
})

const emit = defineEmits<{
  (e: 'update:modelValue', value: boolean): void
  (e: 'saved', record: StageEffortRecord): void
  (e: 'conflict', details: StageEffortConflictDetails): void
}>()

const visible = computed({
  get: () => props.modelValue,
  set: (value: boolean) => emit('update:modelValue', value),
})

interface StageEffortFormState {
  baseEstimatedHours: number | undefined
  bufferHours: number | undefined
  actualHours: number | undefined
  note: string
}

const form = reactive<StageEffortFormState>({
  baseEstimatedHours: undefined,
  bufferHours: undefined,
  actualHours: undefined,
  note: '',
})

const formRef = ref<FormInstance>()
const formError = ref('')
const conflictMessage = ref('')
/** 缓冲是否仍处于「随基础自动按 30% 生成」状态；用户手工改过缓冲后置 false。 */
const bufferAuto = ref(true)

function toNullable(value: number | null | undefined): number | null {
  if (value === null || value === undefined || Number.isNaN(value)) {
    return null
  }
  return value
}

function resetForm(): void {
  const current = props.record
  form.baseEstimatedHours = toNullable(current?.baseEstimatedHours) ?? undefined
  form.bufferHours = toNullable(current?.bufferHours) ?? undefined
  form.actualHours = toNullable(current?.actualHours) ?? undefined
  form.note = current?.note ?? ''
  bufferAuto.value = !(current && current.bufferHours !== null)
  formError.value = ''
  conflictMessage.value = ''
}

watch(
  () => [props.modelValue, props.record] as const,
  ([open]) => {
    if (open) {
      resetForm()
    }
  },
  { immediate: true },
)

const baseRule: FormItemRule = {
  validator: (_rule, value, callback) => {
    const message = validateStageBaseHours(
      typeof value === 'number' && !Number.isNaN(value) ? value : null,
    )
    if (message) {
      callback(new Error(message))
      return
    }
    callback()
  },
  trigger: 'change',
}

const bufferRule: FormItemRule = {
  validator: (_rule, value, callback) => {
    // 同时校验成对关系与 20% 下限，避免基础已改但缓冲未单独触发校验。
    const message = validateStageBufferHours(
      toNullable(form.baseEstimatedHours),
      typeof value === 'number' && !Number.isNaN(value) ? value : null,
    )
    if (message) {
      callback(new Error(message))
      return
    }
    callback()
  },
  trigger: 'change',
}

const actualRule: FormItemRule = {
  validator: (_rule, value, callback) => {
    const message = validateStageActualHours(
      typeof value === 'number' && !Number.isNaN(value) ? value : null,
    )
    if (message) {
      callback(new Error(message))
      return
    }
    callback()
  },
  trigger: 'change',
}

const noteRule: FormItemRule = {
  validator: (_rule, value, callback) => {
    const message = validateStageNote(typeof value === 'string' ? value : null)
    if (message) {
      callback(new Error(message))
      return
    }
    callback()
  },
  trigger: 'blur',
}

const rules: FormRules = {
  baseEstimatedHours: [baseRule],
  bufferHours: [bufferRule],
  actualHours: [actualRule],
  note: [noteRule],
}

const totalPreview = computed(() =>
  totalEstimatedHours(
    toNullable(form.baseEstimatedHours),
    toNullable(form.bufferHours),
  ),
)

function handleBaseChange(value: number | null | undefined): void {
  if (!bufferAuto.value) {
    return
  }
  const base = toNullable(value)
  form.bufferHours = defaultBufferHours(base) ?? undefined
}

function handleBufferChange(): void {
  bufferAuto.value = false
}

function buildPayload(): StageHumanUpdatePayload {
  return {
    baseEstimatedHours: toNullable(form.baseEstimatedHours),
    bufferHours: toNullable(form.bufferHours),
    actualHours: toNullable(form.actualHours),
    note: form.note.trim() ? form.note.trim() : null,
  }
}

function parseConflictDetails(details: unknown): StageEffortConflictDetails | null {
  if (!details || typeof details !== 'object') {
    return null
  }
  const record = details as Partial<Record<keyof StageEffortConflictDetails, unknown>>
  if (
    typeof record.itemKey !== 'string' ||
    typeof record.stage !== 'string' ||
    typeof record.userId !== 'string' ||
    typeof record.yourVersion !== 'number' ||
    typeof record.currentVersion !== 'number' ||
    typeof record.lastModifiedAt !== 'string'
  ) {
    return null
  }
  return {
    itemKey: record.itemKey,
    stage: record.stage as StageKey,
    userId: record.userId,
    yourVersion: record.yourVersion,
    currentVersion: record.currentVersion,
    lastModifiedAt: record.lastModifiedAt,
  }
}

const saveMutation = useMutation({
  mutationFn: (payload: StageHumanUpdatePayload) => {
    const current = props.record
    if (!current || !current.userId) {
      return Promise.reject(new Error('缺少阶段工时记录'))
    }
    return updateStageHuman(props.itemKey, props.stage, current.userId, payload, current.version)
  },
  onSuccess: (saved) => {
    ElMessage.success('阶段工时已保存')
    visible.value = false
    emit('saved', saved)
  },
  onError: (error) => {
    if (error instanceof ApiError && error.code === 8006) {
      const details = parseConflictDetails(error.details)
      if (details) {
        conflictMessage.value = `阶段工时已被他人修改（你的版本 v${details.yourVersion}，当前版本 v${details.currentVersion}），请刷新后重试。`
        emit('conflict', details)
        return
      }
      conflictMessage.value = '阶段工时已被他人修改，请刷新后重试。'
      return
    }
    formError.value = errorMessage(
      error instanceof ApiError ? error.code : undefined,
      error instanceof ApiError ? error.message : '保存失败，请稍后重试',
    )
  },
})

async function submit(): Promise<void> {
  formError.value = ''
  conflictMessage.value = ''
  const current = props.record
  if (!current) {
    formError.value = '缺少阶段工时记录，请刷新后重试。'
    return
  }
  const valid = await formRef.value?.validate().catch(() => false)
  if (!valid) {
    return
  }
  const payload = buildPayload()
  saveMutation.mutate(payload)
}
</script>

<template>
  <el-dialog
    v-model="visible"
    :title="`编辑阶段工时 · ${stageLabel}`"
    width="480px"
    align-center
    destroy-on-close
    :close-on-click-modal="false"
    data-test="stage-effort-dialog"
  >
    <div v-if="conflictMessage" class="dialog-alert dialog-alert--warning" data-test="stage-effort-conflict">
      <span class="i-carbon-warning-filled dialog-alert__icon" />
      <div>{{ conflictMessage }}</div>
    </div>
    <div v-if="formError" class="dialog-alert dialog-alert--error" data-test="stage-effort-error">
      <span class="i-carbon-warning-filled dialog-alert__icon" />
      <div>{{ formError }}</div>
    </div>

    <div v-if="record" class="stage-context" data-test="stage-effort-context">
      <span class="stage-context__item">阶段：{{ stageLabel }}</span>
      <span class="stage-context__item">执行方式：人工完成</span>
      <span class="stage-context__item">执行人：{{ record.userName || '—' }}</span>
    </div>

    <el-form
      ref="formRef"
      :model="form"
      :rules="rules"
      label-position="top"
      class="dialog-form"
      @submit.prevent
    >
      <div class="dialog-form__row">
        <el-form-item label="基础预估工时" prop="baseEstimatedHours">
          <el-input-number
            v-model="form.baseEstimatedHours"
            :min="0.01"
            :max="MAX_STAGE_HOURS"
            :step="0.5"
            :precision="2"
            controls-position="right"
            placeholder="小时"
            style="width: 100%"
            data-test="stage-input-base"
            @change="handleBaseChange"
          />
        </el-form-item>
        <el-form-item label="缓冲工时" prop="bufferHours">
          <el-input-number
            v-model="form.bufferHours"
            :min="0.01"
            :max="MAX_STAGE_HOURS"
            :step="0.5"
            :precision="2"
            controls-position="right"
            placeholder="小时"
            style="width: 100%"
            data-test="stage-input-buffer"
            @change="handleBufferChange"
          />
        </el-form-item>
      </div>
      <div class="form-hint">
        基础与缓冲需同时填写；缓冲默认按基础的 30% 生成，不得低于 20%；总预估（基础 + 缓冲）不超过 9999.99 小时。
      </div>

      <div class="stage-total-preview" data-test="stage-total-preview">
        <span>总预估（基础 + 缓冲）</span>
        <strong class="tabular">{{ formatHours(totalPreview) }}</strong>
      </div>

      <el-form-item label="实际工时" prop="actualHours">
        <el-input-number
          v-model="form.actualHours"
          :min="0"
          :max="MAX_STAGE_HOURS"
          :step="0.5"
          :precision="2"
          controls-position="right"
          placeholder="留空表示未填写"
          style="width: 100%"
          data-test="stage-input-actual"
        />
        <div class="form-hint">0–9999.99 小时，最多 2 位小数；留空表示未填写。</div>
      </el-form-item>

      <el-form-item label="备注" prop="note">
        <el-input
          v-model="form.note"
          type="textarea"
          :rows="3"
          :maxlength="MAX_STAGE_NOTE_LENGTH"
          show-word-limit
          placeholder="阶段工时说明（可选）"
          data-test="stage-input-note"
        />
      </el-form-item>
    </el-form>

    <template #footer>
      <el-button data-test="stage-effort-cancel" @click="visible = false">取消</el-button>
      <el-button
        type="primary"
        :loading="saveMutation.isPending.value"
        data-test="stage-effort-save"
        @click="submit"
      >
        保存修改
      </el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.dialog-alert {
  display: flex;
  align-items: flex-start;
  gap: 8px;
  padding: 9px 11px;
  margin-bottom: 12px;
  font-size: 12px;
  line-height: 19px;
  border: 1px solid transparent;
  border-radius: var(--r-md);
}

.dialog-alert--error {
  color: var(--danger-text);
  background: var(--danger-bg);
  border-color: var(--danger-bd);
}

.dialog-alert--warning {
  color: var(--warning-text, #b45309);
  background: var(--warning-bg, #fffbeb);
  border-color: var(--warning-bd, #fde68a);
}

.dialog-alert__icon {
  flex: none;
  margin-top: 1px;
}

.stage-context {
  display: flex;
  flex-wrap: wrap;
  gap: 6px 14px;
  padding: 8px 10px;
  margin-bottom: 12px;
  font-size: 12px;
  color: var(--n-600);
  background: var(--n-25);
  border-radius: var(--r-md);
}

.dialog-form :deep(.el-form-item) {
  margin-bottom: 14px;
}

.dialog-form :deep(.el-form-item__label) {
  padding-bottom: 4px !important;
  font-size: 12.5px;
  font-weight: 500;
  color: var(--n-700);
}

.dialog-form__row {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 12px;
}

.form-hint {
  margin: -8px 0 10px;
  font-size: 11.5px;
  line-height: 18px;
  color: var(--n-500);
}

.stage-total-preview {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 8px 10px;
  margin-bottom: 12px;
  font-size: 12.5px;
  color: var(--n-700);
  background: var(--n-25);
  border-radius: var(--r-md);
}

.tabular {
  font-variant-numeric: tabular-nums;
}
</style>
