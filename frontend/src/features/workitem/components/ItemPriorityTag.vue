<script setup lang="ts">
import { computed } from 'vue'
import type { WorkItemPriority } from '@/api/workitems'
import { WORK_ITEM_PRIORITY_META } from '@/features/workitem/itemFormat'

/** 优先级：3 格信号条 + 中文（不只靠颜色区分，UI 说明 §3.4）。 */
const props = withDefaults(
  defineProps<{
    value: WorkItemPriority
    /** 看板卡片只显示信号条，标题通过 title 提供。 */
    label?: boolean
  }>(),
  { label: true },
)

const meta = computed(() => WORK_ITEM_PRIORITY_META[props.value])
</script>

<template>
  <span class="item-prio" :class="`item-prio--${meta.tone}`" :title="`${value} ${meta.label}`">
    <span class="item-prio__bars" aria-hidden="true">
      <i v-for="index in 3" :key="index" :class="{ 'is-on': index <= meta.bars }" />
    </span>
    <span v-if="label">{{ value }} {{ meta.label }}</span>
  </span>
</template>

<style scoped>
.item-prio {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  font-size: 11.5px;
  font-weight: 500;
  white-space: nowrap;
}

.item-prio__bars {
  display: inline-flex;
  align-items: flex-end;
  gap: 1.5px;
  height: 10px;
}

.item-prio__bars i {
  display: block;
  width: 2.5px;
  background: var(--n-300);
  border-radius: 0.5px;
}

.item-prio__bars i:nth-child(1) {
  height: 4px;
}

.item-prio__bars i:nth-child(2) {
  height: 7px;
}

.item-prio__bars i:nth-child(3) {
  height: 10px;
}

.item-prio--p0 {
  color: var(--p0);
}

.item-prio--p0 i.is-on {
  background: var(--p0);
}

.item-prio--p1 {
  color: var(--p1);
}

.item-prio--p1 i.is-on {
  background: var(--p1);
}

.item-prio--p2 {
  color: var(--p2);
}

.item-prio--p2 i.is-on {
  background: var(--p2);
}

.item-prio--p3 {
  color: var(--p3);
}

.item-prio--p3 i.is-on {
  background: var(--p3);
}
</style>
