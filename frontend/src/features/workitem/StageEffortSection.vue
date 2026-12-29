<script setup lang="ts">
/**
 * 需求详情页「阶段工时」独立卡片（STEADTRACK-32 §3.2）。
 *
 * - 仅 REQUIREMENT 展示；固定 7 阶段，自测缩进嵌套在开发下方；
 * - 汇总口径（开发含自测、自测不重复计入）完全使用服务端 totals / effectiveTotals；
 * - 人工 / AI 混合展示；AI 记录只读；人工记录按角色与本人身份显示编辑入口；
 * - 加载失败只影响本卡片，不阻塞需求详情其余内容。
 */
import { computed, ref } from 'vue'
import { useMutation, useQuery, useQueryClient } from '@tanstack/vue-query'
import { ElMessage, ElMessageBox } from 'element-plus'
import { ApiError } from '@/api/types'
import type { ProjectRole } from '@/api/types'
import type { MemberResponse } from '@/api/projects'
import {
  fetchStageEfforts,
  removeStageHuman,
  type StageEffortRecord,
  type StageKey,
} from '@/api/stageEfforts'
import { stageEffortKeys } from '@/api/queryKeys'
import { invalidateStageEfforts } from '@/api/invalidation'
import {
  canEditStageRecord,
  canManageStageEffort,
  canRemoveStageRecord,
  filledSummary,
  formatHours,
  isAiRecord,
  isHumanRecord,
  missingSummary,
  overEstimateHours,
  STAGE_LABELS,
  STAGE_ROLLUP_HINT,
  stageReadOnlyReason,
  buildStageDisplayGroups,
  stageLabel as fallbackStageLabel,
} from '@/features/workitem/stageEffortValidation'
import { errorMessage } from '@/utils/error'
import StageEffortStageCard from '@/features/workitem/StageEffortStageCard.vue'
import StageAssignDialog from '@/features/workitem/StageAssignDialog.vue'
import StageEffortDialog from '@/features/workitem/StageEffortDialog.vue'

interface Props {
  itemKey: string
  projectKey: string
  role: ProjectRole | null
  userId?: string | null
  systemAdmin?: boolean
  itemAssigneeId?: string | null
  members?: MemberResponse[]
  projectArchived?: boolean
  deleted?: boolean
}

const props = withDefaults(defineProps<Props>(), {
  userId: null,
  systemAdmin: false,
  itemAssigneeId: null,
  members: () => [],
  projectArchived: false,
  deleted: false,
})

const queryClient = useQueryClient()

const effortQuery = useQuery({
  queryKey: computed(() => stageEffortKeys.list(props.itemKey)),
  queryFn: () => fetchStageEfforts(props.itemKey),
  enabled: computed(() => Boolean(props.itemKey)),
})

const data = computed(() => effortQuery.data.value ?? null)
const stages = computed(() => data.value?.stages ?? [])
const totals = computed(() => data.value?.totals ?? null)
const groups = computed(() => buildStageDisplayGroups(stages.value))

const canManage = computed(() =>
  canManageStageEffort({
    role: props.role,
    systemAdmin: props.systemAdmin,
    userId: props.userId,
    itemAssigneeId: props.itemAssigneeId,
    projectArchived: props.projectArchived,
    deleted: props.deleted,
  }),
)

const readOnly = computed(() => Boolean(props.projectArchived || props.deleted))
const readOnlyReason = computed(() =>
  stageReadOnlyReason(Boolean(props.projectArchived), Boolean(props.deleted)),
)

const permissionHint = computed(() => {
  if (readOnlyReason.value) {
    return readOnlyReason.value
  }
  if (!canManage.value) {
    return '仅管理员、需求负责人或本阶段被指派人可编辑工时；其余成员只读。'
  }
  return ''
})

const hasHumanRecords = computed(() =>
  stages.value.some((stage) => stage.records.some(isHumanRecord)),
)
const hasAiRecords = computed(() =>
  stages.value.some((stage) => stage.records.some(isAiRecord)),
)

const filledSummaryText = computed(() =>
  totals.value ? filledSummary(stages.value, totals.value) : '',
)
const topMissingText = computed(() => (totals.value ? missingSummary(totals.value) : ''))
const topOverText = computed(() => {
  const current = totals.value
  if (!current) {
    return ''
  }
  const exceed = overEstimateHours(current.estimatedHours, current.actualHours)
  return exceed === null ? '' : `实际合计超出预估合计 ${formatHours(exceed)}`
})

const loadErrorText = computed(() => {
  const error = effortQuery.error.value
  if (error instanceof ApiError) {
    return errorMessage(error.code, error.message)
  }
  return error?.message || '请稍后重试'
})

function refresh(): void {
  invalidateStageEfforts(queryClient, props.itemKey, props.projectKey)
}

function labelForStage(stage: StageKey): string {
  const matched = stages.value.find((item) => item.stage === stage)
  return matched?.label || fallbackStageLabel(stage) || STAGE_LABELS[stage] || stage
}

// ---------------------------------------------------------------------------
// 指派
// ---------------------------------------------------------------------------

const assignOpen = ref(false)
const assignStage = ref<StageKey | null>(null)

const assignStageLabel = computed(() =>
  assignStage.value ? labelForStage(assignStage.value) : '',
)

const existingAssignUserIds = computed(() => {
  const stage = assignStage.value
  if (!stage) {
    return []
  }
  const matched = stages.value.find((item) => item.stage === stage)
  if (!matched) {
    return []
  }
  return matched.records
    .filter(isHumanRecord)
    .map((record) => record.userId)
    .filter((userId): userId is string => Boolean(userId))
})

function openAssign(stage: StageKey): void {
  if (!canManage.value || readOnly.value) {
    return
  }
  assignStage.value = stage
  assignOpen.value = true
}

function handleAssigned(): void {
  assignOpen.value = false
  refresh()
}

// ---------------------------------------------------------------------------
// 人工工时编辑 / 版本冲突
// ---------------------------------------------------------------------------

const editOpen = ref(false)
const editing = ref<{ stage: StageKey; record: StageEffortRecord } | null>(null)

function openEdit(payload: { stage: StageKey; record: StageEffortRecord }): void {
  if (readOnly.value) {
    return
  }
  if (!canEditStageRecord(payload.record, { ...accessContext(), canManage: canManage.value })) {
    return
  }
  editing.value = payload
  editOpen.value = true
}

function accessContext() {
  return {
    role: props.role,
    userId: props.userId,
    projectArchived: props.projectArchived,
    deleted: props.deleted,
  }
}

function handleSaved(): void {
  editOpen.value = false
  refresh()
}

function handleConflict(): void {
  // 版本冲突后刷新最新阶段工时，弹窗内保留冲突提示与当前版本号。
  refresh()
}

// ---------------------------------------------------------------------------
// 移除人工成员（二次确认 + 刷新）
// ---------------------------------------------------------------------------

function removeErrorText(error: unknown): string {
  if (!(error instanceof ApiError)) {
    return '移除失败，请稍后重试'
  }
  if (error.code === 4002) {
    return '需求已删除，阶段工时只读保留。'
  }
  return errorMessage(error.code, error.message)
}

const removeMutation = useMutation({
  mutationFn: (payload: { stage: StageKey; userId: string }) =>
    removeStageHuman(props.itemKey, payload.stage, payload.userId),
  onSuccess: () => {
    ElMessage.success('已移除阶段成员')
    refresh()
  },
  onError: (error) => {
    ElMessage.error(removeErrorText(error))
  },
})

async function handleRemove(payload: { stage: StageKey; record: StageEffortRecord }): Promise<void> {
  const { stage, record } = payload
  if (!canRemoveStageRecord(record, { ...accessContext(), canManage: canManage.value })) {
    return
  }
  if (!record.userId) {
    return
  }
  const name = record.userName || '该成员'
  const stageText = labelForStage(stage)
  try {
    await ElMessageBox.confirm(
      `确认将「${name}」从「${stageText}」阶段移除？移除后该记录不再计入汇总，重新指派会新建记录。`,
      '移除阶段成员',
      {
        type: 'warning',
        confirmButtonText: '确认移除',
        cancelButtonText: '取消',
      },
    )
  } catch {
    return
  }
  removeMutation.mutate({ stage, userId: record.userId })
}
</script>

<template>
  <section class="stage-effort" data-test="stage-effort-section">
    <div class="stage-effort__head">
      <div class="stage-effort__title-wrap">
        <h3 class="stage-effort__title">阶段工时</h3>
        <span class="stage-effort__subtitle">需求阶段指派与工时汇总</span>
      </div>
      <div v-if="totals && data" class="stage-effort__summary" data-test="stage-top-summary">
        <span class="stage-effort__top-total" data-test="stage-top-total">
          总预估 {{ formatHours(totals.estimatedHours) }} / 总实际
          {{ formatHours(totals.actualHours) }}
        </span>
        <span v-if="hasHumanRecords" data-test="stage-top-human">
          人工合计：预估 {{ formatHours(totals.humanTotals?.estimatedHours) }} / 实际
          {{ formatHours(totals.humanTotals?.actualHours) }}
        </span>
        <span v-if="hasAiRecords" data-test="stage-top-ai">
          AI 合计：预估 {{ formatHours(totals.aiTotals?.estimatedHours) }} / 实际
          {{ formatHours(totals.aiTotals?.actualHours) }}
        </span>
      </div>
    </div>

    <div v-if="permissionHint" class="stage-effort__notice" data-test="stage-effort-readonly-hint">
      {{ permissionHint }}
    </div>

    <div v-if="effortQuery.isPending.value" class="stage-effort__loading" data-test="stage-effort-loading">
      正在加载阶段工时…
    </div>

    <div v-else-if="effortQuery.isError.value" class="stage-effort__error" data-test="stage-effort-error">
      <span>阶段工时加载失败：{{ loadErrorText }}</span>
      <el-button
        size="small"
        text
        type="primary"
        data-test="stage-effort-retry"
        @click="effortQuery.refetch()"
      >
        重试
      </el-button>
    </div>

    <template v-else-if="data && totals">
      <div class="stage-effort__meta">
        <span data-test="stage-rollup-hint">{{ STAGE_ROLLUP_HINT }}</span>
        <span data-test="stage-filled-summary">{{ filledSummaryText }}</span>
        <span v-if="topMissingText" class="stage-effort__warn" data-test="stage-top-missing">
          {{ topMissingText }}
        </span>
        <span v-if="topOverText" class="stage-effort__warn" data-test="stage-top-over">
          {{ topOverText }}
        </span>
      </div>

      <div class="stage-effort__groups" data-test="stage-groups">
        <template v-for="group in groups" :key="group.stage.stage">
          <StageEffortStageCard
            :stage="group.stage"
            :project-key="projectKey"
            :can-manage="canManage"
            :archived="Boolean(projectArchived)"
            :deleted="Boolean(deleted)"
            :user-id="userId"
            @assign="openAssign"
            @edit="openEdit"
            @remove="handleRemove"
          >
            <div v-if="group.nested.length > 0" class="stage-nested" data-test="stage-nested">
              <StageEffortStageCard
                v-for="child in group.nested"
                :key="child.stage"
                :stage="child"
                :project-key="projectKey"
                :can-manage="canManage"
                :archived="Boolean(projectArchived)"
                :deleted="Boolean(deleted)"
                :user-id="userId"
                nested
                @assign="openAssign"
                @edit="openEdit"
                @remove="handleRemove"
              />
            </div>
          </StageEffortStageCard>
        </template>
      </div>
    </template>

    <StageAssignDialog
      v-if="assignStage"
      v-model="assignOpen"
      :item-key="itemKey"
      :stage="assignStage"
      :stage-label="assignStageLabel"
      :members="members"
      :existing-user-ids="existingAssignUserIds"
      @assigned="handleAssigned"
    />

    <StageEffortDialog
      v-if="editing"
      v-model="editOpen"
      :item-key="itemKey"
      :stage="editing.stage"
      :stage-label="labelForStage(editing.stage)"
      :record="editing.record"
      @saved="handleSaved"
      @conflict="handleConflict"
    />
  </section>
</template>

<style scoped>
.stage-effort {
  padding: 16px;
  background: var(--n-0);
  border: 1px solid var(--n-200);
  border-radius: var(--r-lg, var(--r-md));
}

.stage-effort__head {
  display: flex;
  flex-wrap: wrap;
  align-items: flex-start;
  gap: 8px 16px;
}

.stage-effort__title-wrap {
  display: flex;
  align-items: baseline;
  gap: 8px;
  margin-right: auto;
}

.stage-effort__title {
  margin: 0;
  font-size: 14px;
  font-weight: 600;
  color: var(--n-900);
}

.stage-effort__subtitle {
  font-size: 11.5px;
  color: var(--n-400);
}

.stage-effort__summary {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 4px 14px;
  font-size: 12px;
  color: var(--n-600);
}

.stage-effort__top-total {
  font-weight: 600;
  color: var(--n-800);
}

.stage-effort__notice {
  padding: 7px 10px;
  margin-top: 10px;
  font-size: 12px;
  line-height: 18px;
  color: var(--n-600);
  background: var(--n-25);
  border: 1px solid var(--n-200);
  border-radius: var(--r-md);
}

.stage-effort__loading,
.stage-effort__error {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 16px 12px;
  margin-top: 12px;
  font-size: 12.5px;
  color: var(--n-500);
  background: var(--n-25);
  border-radius: var(--r-md);
}

.stage-effort__error {
  color: var(--danger-text);
  background: var(--danger-bg);
}

.stage-effort__meta {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 4px 14px;
  margin-top: 8px;
  font-size: 12px;
  color: var(--n-500);
}

.stage-effort__warn {
  color: var(--warning-text, #b45309);
}

.stage-effort__groups {
  margin-top: 12px;
}

.stage-nested {
  margin-top: 0;
}
</style>
