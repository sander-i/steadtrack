<script setup lang="ts">
/**
 * 阶段成员批量指派弹窗（STEADTRACK-32 §3.2 / §4.3）。
 *
 * 多选项目成员；已在当前阶段的成员禁选；提交前去重、去空；空选择不提交。
 * 后端整批原子校验，任一非法成员返回 8007 且不部分生效。
 */
import { computed, ref, watch } from 'vue'
import { useMutation } from '@tanstack/vue-query'
import { ElMessage } from 'element-plus'
import { assignStageMembers, type StageEffortRecord, type StageKey } from '@/api/stageEfforts'
import type { MemberResponse } from '@/api/projects'
import { ApiError } from '@/api/types'
import { normalizeAssignSelection } from '@/features/workitem/stageEffortValidation'
import { errorMessage } from '@/utils/error'

interface Props {
  modelValue: boolean
  itemKey: string
  stage: StageKey
  stageLabel: string
  members?: MemberResponse[]
  existingUserIds?: string[]
}

const props = withDefaults(defineProps<Props>(), {
  members: () => [],
  existingUserIds: () => [],
})

const emit = defineEmits<{
  (e: 'update:modelValue', value: boolean): void
  (e: 'assigned', records: StageEffortRecord[]): void
}>()

const visible = computed({
  get: () => props.modelValue,
  set: (value: boolean) => emit('update:modelValue', value),
})

const selected = ref<string[]>([])
const formError = ref('')

const existingSet = computed(() => new Set(props.existingUserIds))

watch(
  () => props.modelValue,
  (open) => {
    if (open) {
      selected.value = []
      formError.value = ''
    }
  },
  { immediate: true },
)

function isExisting(userId: string): boolean {
  return existingSet.value.has(userId)
}

const candidates = computed(() => props.members)

function resolveError(error: unknown): string {
  if (!(error instanceof ApiError)) {
    return '指派失败，请稍后重试'
  }
  if (error.code === 8007) {
    return '被指派人不存在或不是项目成员，本次指派未生效，请刷新成员后重试。'
  }
  if (error.code === 4002) {
    return '需求已删除，无法指派阶段成员。'
  }
  if (error.code === 3003) {
    return '项目已归档，阶段工时与指派只读。'
  }
  return errorMessage(error.code, error.message)
}

const assignMutation = useMutation({
  mutationFn: (userIds: string[]) => assignStageMembers(props.itemKey, props.stage, userIds),
  onSuccess: (records) => {
    ElMessage.success('已指派阶段成员')
    visible.value = false
    emit('assigned', records)
  },
  onError: (error) => {
    formError.value = resolveError(error)
  },
})

function submit(): void {
  formError.value = ''
  const userIds = normalizeAssignSelection(selected.value, props.existingUserIds)
  if (userIds.length === 0) {
    formError.value = '请选择至少一名尚未指派的项目成员。'
    return
  }
  assignMutation.mutate(userIds)
}
</script>

<template>
  <el-dialog
    v-model="visible"
    :title="`指派阶段成员 · ${stageLabel}`"
    width="420px"
    align-center
    destroy-on-close
    :close-on-click-modal="false"
    data-test="stage-assign-dialog"
  >
    <div v-if="formError" class="form-error" data-test="stage-assign-error">
      <span class="i-carbon-warning-filled form-error__icon" />
      <div>{{ formError }}</div>
    </div>

    <div class="assign-hint">
      可多选项目成员；已在当前阶段的成员不可重复选择。所选成员初始工时为空。
    </div>

    <div v-if="candidates.length === 0" class="assign-empty" data-test="stage-assign-empty">
      暂无可指派成员
    </div>
    <el-checkbox-group
      v-else
      v-model="selected"
      class="assign-options"
      data-test="stage-assign-options"
    >
      <el-checkbox
        v-for="member in candidates"
        :key="member.userId"
        :value="member.userId"
        :disabled="isExisting(member.userId)"
        class="assign-option"
        :data-test="`stage-assign-option-${member.userId}`"
      >
        <span class="assign-option__name">{{ member.displayName }}</span>
        <span class="assign-option__username">@{{ member.username }}</span>
        <span v-if="isExisting(member.userId)" class="assign-option__existing">已指派</span>
      </el-checkbox>
    </el-checkbox-group>

    <template #footer>
      <el-button data-test="stage-assign-cancel" @click="visible = false">取消</el-button>
      <el-button
        type="primary"
        :loading="assignMutation.isPending.value"
        data-test="stage-assign-confirm"
        @click="submit"
      >
        确认指派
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
  margin-bottom: 12px;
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

.assign-hint {
  margin-bottom: 10px;
  font-size: 12px;
  line-height: 19px;
  color: var(--n-500);
}

.assign-empty {
  padding: 14px;
  font-size: 12px;
  color: var(--n-500);
  text-align: center;
  background: var(--n-25);
  border-radius: var(--r-md);
}

.assign-options {
  display: flex;
  flex-direction: column;
  gap: 2px;
  max-height: 280px;
  overflow-y: auto;
}

.assign-option {
  display: flex;
  align-items: center;
  width: 100%;
  height: 34px;
  margin-right: 0;
}

.assign-option__name {
  font-size: 13px;
  color: var(--n-800);
}

.assign-option__username {
  margin-left: 6px;
  font-size: 11.5px;
  color: var(--n-400);
}

.assign-option__existing {
  padding: 1px 6px;
  margin-left: 8px;
  font-size: 11px;
  color: var(--n-500);
  background: var(--n-100);
  border-radius: 999px;
}
</style>
