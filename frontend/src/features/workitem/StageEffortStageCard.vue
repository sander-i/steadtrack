<script setup lang="ts">
import { computed } from 'vue'
import type { StageEffortRecord, StageEffortStage, StageKey } from '@/api/stageEfforts'
import {
  AI_AUTO_TOOLTIP,
  aiJobHref,
  baseBufferText,
  bufferNoteText,
  canEditStageRecord,
  canRemoveStageRecord,
  formatAiExecutor,
  formatHours,
  isHumanRecord,
  isPendingAi,
  isUnfilledHuman,
  missingSummary,
  overEstimateText,
} from '@/features/workitem/stageEffortValidation'
import { formatDateTime } from '@/features/workitem/itemFormat'

/**
 * 单个阶段分组卡片（STEADTRACK-32 §3.2）。
 *
 * 负责阶段标题、指派 chips、记录行、阶段小计；自测卡片通过默认插槽嵌套在
 * 开发卡片内部，开发统计工时由服务端 effectiveTotals 提供。
 */
interface Props {
  stage: StageEffortStage
  projectKey: string
  canManage: boolean
  archived: boolean
  deleted: boolean
  userId?: string | null
  nested?: boolean
}

const props = withDefaults(defineProps<Props>(), {
  userId: null,
  nested: false,
})

const emit = defineEmits<{
  (e: 'assign', stage: StageKey): void
  (e: 'edit', payload: { stage: StageKey; record: StageEffortRecord }): void
  (e: 'remove', payload: { stage: StageKey; record: StageEffortRecord }): void
}>()

const accessContext = computed(() => ({
  role: null,
  canManage: props.canManage,
  userId: props.userId,
  projectArchived: props.archived,
  deleted: props.deleted,
}))

const displayLabel = computed(() => {
  const label = props.stage.label || props.stage.stage
  return props.stage.rollupIncludes?.includes('SELF_TEST') ? `${label}（含自测）` : label
})

const isNestedSelfTest = computed(
  () => props.stage.stage === 'SELF_TEST' || props.stage.rolledInto === 'DEVELOPMENT',
)

const humanRecords = computed(() => props.stage.records.filter(isHumanRecord))
const aiRecords = computed(() => props.stage.records.filter((record) => !isHumanRecord(record)))
const pendingAiRecords = computed(() => props.stage.records.filter(isPendingAi))
const visibleRecords = computed(() => props.stage.records.filter((record) => !isPendingAi(record)))
const hasRecords = computed(() => props.stage.records.length > 0)

const assigneeNames = computed(() =>
  humanRecords.value.map((record) => record.userName || '未知成员'),
)

const totals = computed(() => props.stage.totals)
const humanTotals = computed(() => props.stage.humanTotals ?? props.stage.totals)
const aiTotals = computed(() => props.stage.aiTotals ?? props.stage.totals)
const stageMissingText = computed(() => missingSummary(totals.value))

function canEditRecord(record: StageEffortRecord): boolean {
  return canEditStageRecord(record, accessContext.value)
}

function canRemoveRecord(record: StageEffortRecord): boolean {
  return canRemoveStageRecord(record, accessContext.value)
}

function openAssign(): void {
  if (!props.canManage || props.archived || props.deleted) {
    return
  }
  emit('assign', props.stage.stage)
}

function openEdit(record: StageEffortRecord): void {
  if (!canEditRecord(record)) {
    return
  }
  emit('edit', { stage: props.stage.stage, record })
}

function openRemove(record: StageEffortRecord): void {
  if (!canRemoveRecord(record)) {
    return
  }
  emit('remove', { stage: props.stage.stage, record })
}
</script>

<template>
  <section
    class="stage-group"
    :class="{ 'stage-group--nested': nested }"
    data-test="stage-group"
    :data-stage="stage.stage"
  >
    <div class="stage-group__head">
      <div class="stage-group__title">
        <span class="stage-group__label" data-test="stage-label">{{ displayLabel }}</span>
        <span
          v-if="isNestedSelfTest"
          class="stage-group__rollup-tag"
          data-test="stage-rollup-tag"
        >
          计入开发工时
        </span>
        <span class="stage-group__chips" data-test="stage-assignees">
          <span
            v-for="(name, index) in assigneeNames"
            :key="`${name}-${index}`"
            class="stage-chip"
            data-test="stage-assignee-chip"
          >
            {{ name }}
          </span>
          <span v-if="assigneeNames.length === 0" class="stage-group__no-assignee">
            未分配
          </span>
        </span>
      </div>
      <el-button
        v-if="canManage && !archived && !deleted"
        size="small"
        text
        type="primary"
        data-test="stage-assign"
        @click="openAssign"
      >
        <span class="i-carbon-add mr-1" />指派成员
      </el-button>
    </div>

    <div v-if="pendingAiRecords.length > 0" class="stage-ai-pending" data-test="stage-ai-pending">
      <span
        v-for="record in pendingAiRecords"
        :key="record.id"
        class="stage-ai-pending__item"
      >
        <span class="stage-badge stage-badge--ai">AI 完成</span>
        <span>{{ formatAiExecutor(record) }}</span>
        <span>AI 执行中，工时完成后自动生成</span>
      </span>
    </div>

    <div v-if="!hasRecords" class="stage-group__empty" data-test="stage-empty">
      未分配 / 未填写
    </div>

    <div v-else-if="visibleRecords.length > 0" class="stage-records">
      <div class="stage-record stage-record--head" aria-hidden="true">
        <span>执行方式</span>
        <span>执行人</span>
        <span>预估工时</span>
        <span>实际工时</span>
        <span>最后更新</span>
        <span>操作</span>
      </div>

      <div
        v-for="record in visibleRecords"
        :key="record.id"
        class="stage-record"
        data-test="stage-record"
        :data-assignee-type="record.assigneeType"
      >
        <span class="stage-record__mode">
          <span
            class="stage-badge"
            :class="isHumanRecord(record) ? 'stage-badge--human' : 'stage-badge--ai'"
            data-test="stage-mode-badge"
          >
            {{ isHumanRecord(record) ? '人工完成' : 'AI 完成' }}
          </span>
        </span>

        <span class="stage-record__person">
          <span class="stage-record__name" data-test="stage-executor">
            {{ isHumanRecord(record) ? record.userName || '—' : formatAiExecutor(record) }}
          </span>
          <span
            v-if="!isHumanRecord(record)"
            class="stage-ai-auto"
            :title="AI_AUTO_TOOLTIP"
            data-test="stage-ai-auto"
          >
            自动统计
          </span>
          <span
            v-if="isUnfilledHuman(record)"
            class="stage-unfilled"
            data-test="stage-unfilled"
          >
            已指派，未填写
          </span>
          <span v-if="record.note" class="stage-record__note" :title="record.note">
            备注：{{ record.note }}
          </span>
        </span>

        <span class="stage-record__estimate">
          <span class="tabular" data-test="stage-estimated">
            {{ formatHours(record.estimatedHours) }}
          </span>
          <template v-if="baseBufferText(record)">
            <span class="stage-record__sub" data-test="stage-base-buffer">
              {{ baseBufferText(record) }}
            </span>
            <span class="stage-record__sub" data-test="stage-buffer-note">
              {{ bufferNoteText(record) }}
            </span>
          </template>
        </span>

        <span class="stage-record__actual">
          <span class="tabular" data-test="stage-actual">
            {{ formatHours(record.actualHours) }}
          </span>
          <span
            v-if="overEstimateText(record)"
            class="stage-over"
            data-test="stage-over-tag"
          >
            {{ overEstimateText(record) }}
          </span>
        </span>

        <span class="stage-record__updated tabular" data-test="stage-record-updated">
          {{ formatDateTime(record.updatedAt) }}
        </span>

        <span class="stage-record__actions">
          <template v-if="isHumanRecord(record)">
            <el-button
              v-if="canEditRecord(record)"
              text
              size="small"
              data-test="stage-edit"
              @click="openEdit(record)"
            >
              编辑
            </el-button>
            <el-button
              v-if="canRemoveRecord(record)"
              text
              size="small"
              type="danger"
              data-test="stage-remove"
              @click="openRemove(record)"
            >
              移除
            </el-button>
            <span
              v-if="!canEditRecord(record) && !canRemoveRecord(record)"
              class="stage-record__readonly"
            >
              —
            </span>
          </template>
          <template v-else>
            <a
              v-if="record.aiJobId"
              class="stage-ai-link"
              :href="aiJobHref(projectKey, record.aiJobId)"
              data-test="stage-ai-job-link"
            >
              查看任务
            </a>
            <span v-else class="stage-record__readonly">—</span>
          </template>
        </span>
      </div>
    </div>

    <slot />

    <template v-if="hasRecords">
      <div class="stage-group__totals" data-test="stage-totals">
        <span v-if="humanRecords.length > 0" data-test="stage-total-human">
          人工小计：预估 {{ formatHours(humanTotals.estimatedHours) }} / 实际
          {{ formatHours(humanTotals.actualHours) }}
        </span>
        <span v-if="aiRecords.length > 0" data-test="stage-total-ai">
          AI 小计：预估 {{ formatHours(aiTotals.estimatedHours) }} / 实际
          {{ formatHours(aiTotals.actualHours) }}
        </span>
        <span class="stage-group__total-all" data-test="stage-total-all">
          阶段合计：预估 {{ formatHours(totals.estimatedHours) }} / 实际
          {{ formatHours(totals.actualHours) }}
        </span>
        <span v-if="stageMissingText" class="stage-group__missing" data-test="stage-missing">
          {{ stageMissingText }}
        </span>
      </div>
      <div
        v-if="stage.stage === 'DEVELOPMENT' && stage.effectiveTotals"
        class="stage-group__effective"
        data-test="stage-effective-totals"
      >
        开发统计工时（开发 + 自测）：预估
        {{ formatHours(stage.effectiveTotals.estimatedHours) }} / 实际
        {{ formatHours(stage.effectiveTotals.actualHours) }}
      </div>
    </template>
  </section>
</template>

<style scoped>
.stage-group {
  padding: 12px 14px;
  background: var(--n-0);
  border: 1px solid var(--n-200);
  border-radius: var(--r-md);
}

.stage-group + .stage-group {
  margin-top: 10px;
}

.stage-group--nested {
  margin-top: 10px;
  margin-left: 22px;
  background: var(--n-25);
  border-left: 3px solid var(--brand-300, var(--brand-400));
}

.stage-group__head {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 8px;
}

.stage-group__title {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  min-width: 0;
  margin-right: auto;
}

.stage-group__label {
  font-size: 13px;
  font-weight: 600;
  color: var(--n-800);
}

.stage-group__rollup-tag,
.stage-unfilled {
  padding: 1px 6px;
  font-size: 11px;
  color: var(--n-600);
  background: var(--n-100);
  border-radius: 999px;
}

.stage-group__chips {
  display: inline-flex;
  flex-wrap: wrap;
  gap: 4px;
}

.stage-chip {
  padding: 1px 7px;
  font-size: 11px;
  color: var(--n-700);
  background: var(--n-75, var(--n-50));
  border: 1px solid var(--n-200);
  border-radius: 999px;
}

.stage-group__no-assignee {
  font-size: 11.5px;
  color: var(--n-400);
}

.stage-group__empty {
  padding: 12px;
  font-size: 12px;
  color: var(--n-500);
  text-align: center;
  background: var(--n-25);
  border: 1px dashed var(--n-300);
  border-radius: var(--r-md);
}

.stage-ai-pending {
  display: flex;
  flex-direction: column;
  gap: 4px;
  padding: 8px 10px;
  margin-bottom: 8px;
  font-size: 12px;
  color: var(--n-600);
  background: var(--purple-bg, var(--n-25));
  border-radius: var(--r-md);
}

.stage-ai-pending__item {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
}

.stage-records {
  overflow: hidden;
  border: 1px solid var(--n-200);
  border-radius: var(--r-md);
}

.stage-record {
  display: grid;
  grid-template-columns: 86px minmax(140px, 1.4fr) minmax(140px, 1.1fr) minmax(110px, 0.9fr) 108px 110px;
  align-items: start;
  gap: 8px;
  padding: 9px 10px;
  font-size: 12.5px;
}

.stage-record--head {
  font-size: 11px;
  color: var(--n-500);
  background: var(--n-25);
}

.stage-record + .stage-record {
  border-top: 1px solid var(--n-100);
}

.stage-record:not(.stage-record--head):hover {
  background: var(--n-25);
}

.stage-badge {
  display: inline-block;
  padding: 1px 6px;
  font-size: 11px;
  font-weight: 500;
  white-space: nowrap;
  border-radius: 999px;
}

.stage-badge--human {
  color: var(--blue-text, #1d4ed8);
  background: var(--blue-bg, #eff6ff);
}

.stage-badge--ai {
  color: var(--purple-text, #6d28d9);
  background: var(--purple-bg, #f5f3ff);
}

.stage-record__person {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
}

.stage-record__name {
  overflow: hidden;
  color: var(--n-800);
  text-overflow: ellipsis;
  white-space: nowrap;
}

.stage-ai-auto {
  align-self: flex-start;
  padding: 0 5px;
  font-size: 11px;
  color: var(--purple-text, #6d28d9);
  background: var(--purple-bg, #f5f3ff);
  border-radius: 4px;
}

.stage-record__note {
  overflow: hidden;
  font-size: 11px;
  color: var(--n-500);
  text-overflow: ellipsis;
  white-space: nowrap;
}

.stage-record__estimate,
.stage-record__actual {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
}

.stage-record__sub {
  font-size: 11px;
  color: var(--n-500);
}

.stage-record__updated {
  font-size: 11px;
  color: var(--n-500);
}

.stage-over {
  align-self: flex-start;
  padding: 1px 5px;
  font-size: 11px;
  color: var(--warning-text, #b45309);
  background: var(--warning-bg, #fffbeb);
  border-radius: 4px;
}

.stage-record__actions {
  display: inline-flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 2px;
}

.stage-record__readonly {
  color: var(--n-300);
}

.stage-ai-link {
  font-size: 12px;
  color: var(--brand-600, #2563eb);
  text-decoration: none;
}

.stage-ai-link:hover {
  text-decoration: underline;
}

.stage-group__totals {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px 14px;
  padding-top: 8px;
  margin-top: 8px;
  font-size: 12px;
  color: var(--n-600);
  border-top: 1px dashed var(--n-200);
}

.stage-group__total-all {
  font-weight: 500;
  color: var(--n-800);
}

.stage-group__missing {
  color: var(--warning-text, #b45309);
}

.stage-group__effective {
  padding: 6px 8px;
  margin-top: 6px;
  font-size: 12px;
  font-weight: 500;
  color: var(--n-700);
  background: var(--n-25);
  border-radius: var(--r-md);
}

.tabular {
  font-variant-numeric: tabular-nums;
}

@media (max-width: 1120px) {
  .stage-record {
    grid-template-columns: 82px minmax(110px, 1.2fr) minmax(120px, 1fr) minmax(100px, 0.9fr) 100px 100px;
  }
}
</style>
