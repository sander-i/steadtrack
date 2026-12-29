<script setup lang="ts">
import { computed } from 'vue'
import type { WorkItemSeverity } from '@/api/workitems'
import { WORK_ITEM_SEVERITY_META } from '@/features/workitem/itemFormat'

/** 严重程度（仅 Bug）；空值显示「—」。 */
const props = defineProps<{
  value: WorkItemSeverity | null | undefined
}>()

const meta = computed(() => (props.value ? WORK_ITEM_SEVERITY_META[props.value] : null))
</script>

<template>
  <span v-if="meta && value" class="item-severity" :class="`item-severity--${meta.tone}`">
    {{ meta.label }}
  </span>
  <span v-else class="item-severity item-severity--empty">—</span>
</template>

<style scoped>
.item-severity {
  display: inline-flex;
  align-items: center;
  height: 20px;
  padding: 0 6px;
  font-size: 11px;
  font-weight: 500;
  white-space: nowrap;
  border: 1px solid;
  border-radius: var(--r-sm);
}

.item-severity--blocker {
  color: var(--sv-blocker);
  background: var(--sv-blocker-bg);
  border-color: var(--sv-blocker-bd);
}

.item-severity--critical {
  color: var(--sv-critical);
  background: var(--sv-critical-bg);
  border-color: var(--sv-critical-bd);
}

.item-severity--major {
  color: var(--sv-major);
  background: var(--sv-major-bg);
  border-color: var(--sv-major-bd);
}

.item-severity--minor {
  color: var(--sv-minor);
  background: var(--sv-minor-bg);
  border-color: var(--sv-minor-bd);
}

.item-severity--empty {
  padding: 0;
  color: var(--n-400);
  border-color: transparent;
}
</style>
