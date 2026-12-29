<script setup lang="ts">
/**
 * 工时登记 / 编辑弹窗（M3-2 / 设计 §5.3）。
 *
 * 校验与后端一致：日期不能晚于今天（Asia/Shanghai），小时满足 0 < x ≤ 24
 * 且最多 2 位小数，备注 ≤512。纯校验函数见 `worklogValidation.ts`。
 */
import { computed, reactive, ref, watch } from 'vue'
import { useMutation } from '@tanstack/vue-query'
import { ElMessage, type FormInstance, type FormItemRule, type FormRules } from 'element-plus'
import { createWorklog, updateWorklog, type WorklogPayload, type WorklogRecord } from '@/api/worklogs'
import { ApiError } from '@/api/types'
import {
  todayInShanghai,
  validateWorklogDate,
  validateWorklogHours,
  validateWorklogNote,
} from '@/features/workitem/worklogValidation'
import { errorMessage } from '@/utils/error'

interface Props {
  modelValue: boolean
  itemKey: string
  /** 编辑时传入；新建为 null。 */
  worklog?: WorklogRecord | null
  disabled?: boolean
}

const props = withDefaults(defineProps<Props>(), {
  worklog: null,
  disabled: false,
})

const emit = defineEmits<{
  (e: 'update:modelValue', value: boolean): void
  (e: 'saved', worklog: WorklogRecord): void
}>()

const visible = computed({
  get: () => props.modelValue,
  set: (value: boolean) => emit('update:modelValue', value),
})

const isEdit = computed(() => Boolean(props.worklog))

interface WorklogFormState {
  workDate: string
  hours: number | undefined
  note: string
}

const form = reactive<WorklogFormState>({
  workDate: '',
  hours: undefined,
  note: '',
})

const formRef = ref<FormInstance>()
const formError = ref('')

const today = computed(() => todayInShanghai())

function resetForm(): void {
  const current = props.worklog
  form.workDate = current?.workDate ?? today.value
  form.hours = current?.hours ?? undefined
  form.note = current?.note ?? ''
  formError.value = ''
}

watch(
  () => props.modelValue,
  (open) => {
    if (open) {
      resetForm()
    }
  },
  // 父级可能在挂载时就以 modelValue=true 渲染（如详情页直达），首帧也要回填。
  { immediate: true },
)

const workDateRule: FormItemRule = {
  validator: (_rule, value, callback) => {
    const message = validateWorklogDate(typeof value === 'string' ? value : '')
    if (message) {
      callback(new Error(message))
      return
    }
    callback()
  },
  trigger: 'change',
}

const hoursRule: FormItemRule = {
  validator: (_rule, value, callback) => {
    const message = validateWorklogHours(typeof value === 'number' ? value : null)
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
    const message = validateWorklogNote(typeof value === 'string' ? value : '')
    if (message) {
      callback(new Error(message))
      return
    }
    callback()
  },
  trigger: 'blur',
}

const rules: FormRules = {
  workDate: [{ required: true, message: '请选择工时日期', trigger: 'change' }, workDateRule],
  hours: [{ required: true, message: '请输入工时小时数', trigger: 'change' }, hoursRule],
  note: [noteRule],
}

function buildPayload(): WorklogPayload {
  return {
    workDate: form.workDate,
    hours: form.hours ?? 0,
    note: form.note.trim() || null,
  }
}

function resolveError(error: unknown): string {
  if (!(error instanceof ApiError)) {
    return '保存失败，请稍后重试'
  }
  if (error.code === 3031) {
    return '非本人工时不可编辑（HTTP 403，错误码 3031）。'
  }
  if (error.code === 3030) {
    return '工时记录不存在，可能已被删除，请刷新后重试。'
  }
  if (error.code === 3032) {
    return '工时日期不能晚于今天（HTTP 400，错误码 3032）。'
  }
  if (error.code === 3003) {
    return '项目已归档，无法登记工时。'
  }
  return errorMessage(error.code, error.message)
}

const saveMutation = useMutation({
  mutationFn: () => {
    const current = props.worklog
    return current
      ? updateWorklog(current.id, buildPayload())
      : createWorklog(props.itemKey, buildPayload())
  },
  onSuccess: (saved) => {
    ElMessage.success(isEdit.value ? '工时已更新' : '工时已登记')
    visible.value = false
    emit('saved', saved)
  },
  onError: (error) => {
    formError.value = resolveError(error)
  },
})

async function submit(): Promise<void> {
  formError.value = ''
  if (props.disabled) {
    formError.value = '项目已归档，无法登记工时。'
    return
  }
  const valid = await formRef.value?.validate().catch(() => false)
  if (!valid) {
    return
  }
  saveMutation.mutate()
}
</script>

<template>
  <el-dialog
    v-model="visible"
    :title="isEdit ? '编辑工时' : '登记工时'"
    width="440px"
    align-center
    destroy-on-close
    :close-on-click-modal="false"
  >
    <div v-if="formError" class="form-error" data-test="worklog-error">
      <span class="i-carbon-warning-filled form-error__icon" />
      <div>{{ formError }}</div>
    </div>

    <el-form
      ref="formRef"
      :model="form"
      :rules="rules"
      label-position="top"
      class="dialog-form"
      @submit.prevent
    >
      <el-form-item label="日期" prop="workDate">
        <el-date-picker
          v-model="form.workDate"
          type="date"
          value-format="YYYY-MM-DD"
          placeholder="选择工时日期"
          :disabled-date="(date: Date) => date.getTime() > Date.now()"
          style="width: 100%"
        />
      </el-form-item>

      <el-form-item label="小时" prop="hours">
        <el-input-number
          v-model="form.hours"
          :min="0.01"
          :max="24"
          :step="0.5"
          :precision="2"
          controls-position="right"
          placeholder="小时"
          style="width: 100%"
        />
        <div class="form-hint">大于 0 且不超过 24 小时，最多 2 位小数。</div>
      </el-form-item>

      <el-form-item label="备注" prop="note">
        <el-input
          v-model="form.note"
          type="textarea"
          :rows="3"
          maxlength="512"
          show-word-limit
          placeholder="今天做了什么（可选）"
        />
      </el-form-item>
    </el-form>

    <template #footer>
      <el-button @click="visible = false">取消</el-button>
      <el-button type="primary" :loading="saveMutation.isPending.value" @click="submit">
        {{ isEdit ? '保存修改' : '登记' }}
      </el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.form-error {
  display: flex;
  align-items: flex-start;
  gap: 8px;
  padding: 9px 11px;
  margin-bottom: 16px;
  font-size: 12px;
  line-height: 19px;
  color: var(--danger-text);
  background: var(--danger-bg);
  border: 1px solid var(--danger-bd);
  border-radius: var(--r-md);
}

.form-error__icon {
  flex: none;
  margin-top: 1px;
  color: var(--danger);
}

.dialog-form :deep(.el-form-item) {
  margin-bottom: 16px;
}

.dialog-form :deep(.el-form-item__label) {
  padding-bottom: 4px !important;
  font-size: 12.5px;
  font-weight: 500;
  color: var(--n-700);
}

.form-hint {
  margin-top: 4px;
  font-size: 11.5px;
  line-height: 18px;
  color: var(--n-500);
}
</style>
