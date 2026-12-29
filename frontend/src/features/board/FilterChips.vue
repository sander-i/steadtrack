<script setup lang="ts">
import { computed } from 'vue'
import type { ItemFilter } from '@/api/workitems'
import {
  buildFilterChips,
  type BoardFilterChip,
} from '@/features/board/filterChips'

/**
 * 看板「已选筛选」chips。
 *
 * 只负责展示与抛事件：删除条件写回 URL 由父组件处理（URL 是筛选唯一事实来源），
 * 父组件 replace query 后 useBoardData 的 queryKey 变化会自动重查。
 */
const props = withDefaults(
  defineProps<{
    filter: ItemFilter
    stateNames?: Readonly<Record<string, string>>
    memberNames?: Readonly<Record<string, string>>
    iterationNames?: Readonly<Record<string, string>>
    milestoneNames?: Readonly<Record<string, string>>
  }>(),
  {
    stateNames: () => ({}),
    memberNames: () => ({}),
    iterationNames: () => ({}),
    milestoneNames: () => ({}),
  },
)

const emit = defineEmits<{
  (e: 'remove', chip: BoardFilterChip): void
  (e: 'reset'): void
}>()

const chips = computed<BoardFilterChip[]>(() =>
  buildFilterChips(props.filter, {
    stateNames: props.stateNames,
    memberNames: props.memberNames,
    iterationNames: props.iterationNames,
    milestoneNames: props.milestoneNames,
  }),
)
</script>

<template>
  <div v-if="chips.length" class="filter-chips" role="group" aria-label="当前筛选条件">
    <span class="filter-chips__label">已选</span>
    <span v-for="chip in chips" :key="chip.key" class="filter-chip">
      <span class="filter-chip__k">{{ chip.label }}</span>
      <b>{{ chip.value }}</b>
      <button
        type="button"
        class="filter-chip__x"
        :aria-label="`移除 ${chip.label}`"
        @click="emit('remove', chip)"
      >
        ×
      </button>
    </span>
    <button type="button" class="filter-chips__reset" @click="emit('reset')">重置</button>
  </div>
</template>

<style scoped>
.filter-chips {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
  padding: 0 2px;
}

.filter-chips__label {
  margin-right: 2px;
  font-size: 12px;
  color: var(--n-500);
}

.filter-chip {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  height: 22px;
  padding: 0 4px 0 7px;
  font-size: 11.5px;
  color: var(--brand-700);
  background: var(--brand-50);
  border: 1px solid var(--brand-100);
  border-radius: var(--r-sm);
}

.filter-chip b {
  font-weight: 500;
}

.filter-chip__k {
  color: var(--brand-500);
  opacity: 0.75;
}

.filter-chip__x {
  display: grid;
  place-items: center;
  width: 16px;
  height: 16px;
  padding: 0;
  font-size: 12px;
  line-height: 1;
  color: var(--brand-600);
  background: transparent;
  border: 0;
  border-radius: 3px;
  cursor: pointer;
}

.filter-chip__x:hover {
  color: var(--brand-800);
  background: var(--brand-100);
}

.filter-chips__reset {
  padding: 0 4px;
  font-size: 11.5px;
  color: var(--n-500);
  background: none;
  border: 0;
  cursor: pointer;
}

.filter-chips__reset:hover {
  color: var(--danger-text);
}
</style>
