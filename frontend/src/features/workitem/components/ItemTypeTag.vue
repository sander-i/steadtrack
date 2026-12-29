<script setup lang="ts">
import { computed } from 'vue'
import type { WorkItemType } from '@/api/workitems'
import { WORK_ITEM_TYPE_META } from '@/features/workitem/itemFormat'

/** 工作项类型标签：彩色方块 + 中文名（列表 / 详情共用）。 */
const props = withDefaults(
  defineProps<{
    type: WorkItemType
    iconOnly?: boolean
  }>(),
  { iconOnly: false },
)

const meta = computed(() => WORK_ITEM_TYPE_META[props.type])
</script>

<template>
  <span class="item-type" :class="`item-type--${meta.tone}`">
    <span class="item-type__icon">{{ meta.short }}</span>
    <span v-if="!iconOnly" class="item-type__label">{{ meta.label }}</span>
  </span>
</template>

<style scoped>
.item-type {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  font-size: 12px;
  font-weight: 500;
  white-space: nowrap;
}

.item-type__icon {
  width: 18px;
  height: 18px;
  flex: none;
  display: grid;
  place-items: center;
  font-size: 11px;
  font-weight: 700;
  color: #fff;
  border-radius: 6px;
}

.item-type--req {
  color: var(--brand-600);
}

.item-type--req .item-type__icon {
  background: var(--brand-500);
}

.item-type--bug {
  color: var(--danger-text);
}

.item-type--bug .item-type__icon {
  background: var(--danger);
}

.item-type--task {
  color: var(--success-text);
}

.item-type--task .item-type__icon {
  background: var(--success);
}
</style>
