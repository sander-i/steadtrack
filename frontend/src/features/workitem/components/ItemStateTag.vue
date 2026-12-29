<script setup lang="ts">
import type { StateCategory } from '@/api/types'

/** 状态 pill：颜色跟类别走，不跟状态名走（UI 说明 §3.3）。 */
defineProps<{
  name: string
  category: StateCategory
}>()
</script>

<template>
  <span class="item-state" :class="`item-state--${category}`">
    <span class="item-state__dot" />
    <span class="item-state__name">{{ name }}</span>
  </span>
</template>

<style scoped>
.item-state {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  height: 22px;
  padding: 0 7px;
  font-size: 11.5px;
  font-weight: 500;
  line-height: 20px;
  white-space: nowrap;
  border: 1px solid transparent;
  border-radius: var(--r-sm);
}

.item-state__dot {
  width: 6px;
  height: 6px;
  flex: none;
  border-radius: 50%;
}

.item-state--todo {
  color: var(--cat-todo);
  background: var(--cat-todo-bg);
  border-color: var(--cat-todo-bd);
}

.item-state--todo .item-state__dot {
  background: var(--cat-todo-dot);
}

.item-state--doing {
  color: var(--cat-doing);
  background: var(--cat-doing-bg);
  border-color: var(--cat-doing-bd);
}

.item-state--doing .item-state__dot {
  background: var(--cat-doing-dot);
}

.item-state--done {
  color: var(--cat-done);
  background: var(--cat-done-bg);
  border-color: var(--cat-done-bd);
}

.item-state--done .item-state__dot {
  background: var(--cat-done-dot);
}

.item-state--canceled {
  color: var(--cat-canceled);
  background: var(--cat-canceled-bg);
  border-color: var(--cat-canceled-bd);
}

.item-state--canceled .item-state__dot {
  background: transparent;
  border: 1px solid var(--n-400);
}
</style>
