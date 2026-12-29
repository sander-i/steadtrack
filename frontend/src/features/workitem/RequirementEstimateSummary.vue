<script setup lang="ts">
/**
 * REQUIREMENT 预估工时只读汇总展示（STEADTRACK-32 §3.2）。
 *
 * 需求详情的预估工时由阶段工时自动回写为汇总值，不允许直接编辑；
 * 该组件用于详情侧栏与编辑弹窗的只读展示，并给出汇总口径提示。
 */
import { formatEstimateHours } from '@/features/workitem/itemFormat'
import {
  REQUIREMENT_ESTIMATE_HINT,
  REQUIREMENT_ESTIMATE_TOOLTIP,
} from '@/features/workitem/stageEffortValidation'

interface Props {
  estimateHours?: number | null
}

withDefaults(defineProps<Props>(), {
  estimateHours: null,
})
</script>

<template>
  <span class="req-estimate" data-test="requirement-estimate-summary">
    <span class="req-estimate__value tabular" data-test="requirement-estimate-value">
      {{ formatEstimateHours(estimateHours) }}
    </span>
    <span
      class="req-estimate__badge"
      :title="REQUIREMENT_ESTIMATE_TOOLTIP"
      data-test="requirement-estimate-auto"
    >
      自动汇总
    </span>
    <span class="req-estimate__hint" data-test="requirement-estimate-hint">
      {{ REQUIREMENT_ESTIMATE_HINT }}
    </span>
  </span>
</template>

<style scoped>
.req-estimate {
  display: inline-flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 4px 6px;
  min-width: 0;
}

.req-estimate__value {
  font-weight: 500;
  color: var(--n-800);
}

.req-estimate__badge {
  padding: 0 5px;
  font-size: 11px;
  line-height: 17px;
  color: var(--brand-700, #1d4ed8);
  cursor: help;
  background: var(--brand-50, #eff6ff);
  border: 1px solid var(--brand-200, #bfdbfe);
  border-radius: 4px;
}

.req-estimate__hint {
  width: 100%;
  font-size: 11px;
  line-height: 16px;
  color: var(--n-500);
}

.tabular {
  font-variant-numeric: tabular-nums;
}
</style>
