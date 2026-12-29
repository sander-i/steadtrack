<script setup lang="ts">
import { computed } from 'vue'
import type { JointIterationStatus, ManifestRevisionStatus } from '@/api/releases'
import { buildReleasePipelineSteps, type ReleasePipelineStep } from './releaseFormat'

const props = withDefaults(
  defineProps<{
    status: JointIterationStatus | string | null | undefined
    revisionStatus?: ManifestRevisionStatus | string | null
    unresolvedConflictCount?: number
    compact?: boolean
    historical?: boolean
  }>(),
  {
    revisionStatus: null,
    unresolvedConflictCount: 0,
    compact: false,
    historical: false,
  },
)

const isHistoricalView = computed(
  () => props.historical || props.revisionStatus === 'SUPERSEDED',
)

const steps = computed<ReleasePipelineStep[]>(() =>
  buildReleasePipelineSteps(props.status, props.revisionStatus, props.unresolvedConflictCount, {
    isHistorical: props.historical,
  }),
)
</script>

<template>
  <div class="release-stepper-wrap" :class="{ 'is-historical': isHistoricalView }">
    <ol
      class="release-stepper"
      :class="{ 'is-compact': compact, 'is-historical': isHistoricalView }"
      data-test="release-pipeline-stepper"
      aria-label="联合迭代发布流程步骤"
    >
      <li
        v-for="(step, idx) in steps"
        :key="step.key"
        class="release-stepper__step"
        :class="`is-${step.state}`"
        :data-step-key="step.key"
        :data-step-state="step.state"
      >
        <span class="release-stepper__dot" aria-hidden="true">{{ idx + 1 }}</span>
        <span class="release-stepper__label">{{ step.label }}</span>
        <span v-if="idx < steps.length - 1" class="release-stepper__line" aria-hidden="true" />
      </li>
    </ol>
    <span
      v-if="isHistoricalView"
      class="release-stepper__historical-note"
      data-test="stepper-historical-note"
    >
      历史版本（不反映当前进度）
    </span>
  </div>
</template>

<style scoped>
.release-stepper {
  display: flex;
  align-items: center;
  gap: 6px;
  list-style: none;
  margin: 0;
  padding: 0;
  flex-wrap: wrap;
}

.release-stepper__step {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 12px;
  color: var(--v3-ink-3, #69635a);
}

.release-stepper.is-compact .release-stepper__step {
  font-size: 12px;
}

.release-stepper__dot {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 20px;
  height: 20px;
  border-radius: 999px;
  font-size: 12px;
  font-weight: 600;
  background: var(--n-100, #efece6);
  color: var(--v3-ink-3, #69635a);
}

.release-stepper__step.is-done .release-stepper__dot {
  background: var(--v3-ok-soft, #e4f5ee);
  color: var(--v3-ok, #07704f);
}

.release-stepper__step.is-done .release-stepper__label {
  color: var(--v3-ok, #07704f);
}

.release-stepper__step.is-active .release-stepper__dot {
  background: var(--v3-brand-soft, #efecff);
  color: var(--v3-brand, #5b4bd6);
  box-shadow: 0 0 0 1px var(--brand-300, #b4a7ff);
}

.release-stepper__step.is-active .release-stepper__label {
  color: var(--v3-brand-ink, #4536b8);
  font-weight: 600;
}

.release-stepper__step.is-error .release-stepper__dot {
  background: var(--v3-err-soft, #fdebe7);
  color: var(--v3-err, #b83521);
}

.release-stepper__step.is-error .release-stepper__label {
  color: var(--v3-err, #b83521);
  font-weight: 600;
}

.release-stepper-wrap {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}

.release-stepper__historical-note {
  font-size: 12px;
  color: var(--v3-ink-3, #69635a);
}

.release-stepper__step.is-skipped .release-stepper__dot {
  background: var(--n-100, #efece6);
  color: var(--v3-ink-3, #69635a);
  opacity: 0.72;
}

.release-stepper__step.is-skipped .release-stepper__label {
  color: var(--v3-ink-3, #69635a);
}

.release-stepper__line {
  width: 16px;
  height: 1px;
  background: var(--n-200, #e4dfd6);
}

.release-stepper.is-compact .release-stepper-wrap {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}

.release-stepper__historical-note {
  font-size: 12px;
  color: var(--v3-ink-3, #69635a);
}

.release-stepper__step.is-skipped .release-stepper__dot {
  background: var(--n-100, #efece6);
  color: var(--v3-ink-3, #69635a);
  opacity: 0.72;
}

.release-stepper__step.is-skipped .release-stepper__label {
  color: var(--v3-ink-3, #69635a);
}

.release-stepper__line {
  width: 10px;
}
</style>
