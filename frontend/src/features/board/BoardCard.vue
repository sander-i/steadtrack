<script setup lang="ts">
import { computed } from 'vue'
import type { WorkItemResponse } from '@/api/workitems'
import { formatDateOnly, initialOf, isItemOverdue } from '@/features/workitem/itemFormat'
import ItemPriorityTag from '@/features/workitem/components/ItemPriorityTag.vue'
import ItemSeverityTag from '@/features/workitem/components/ItemSeverityTag.vue'
import ItemTypeTag from '@/features/workitem/components/ItemTypeTag.vue'

/**
 * 看板卡片（UI 说明 §5.4）。
 *
 * 编号 / 标题 / 类型或严重程度 / 标签前 2 / 父子进度 / 优先级 / 截止日 / 预估 / 负责人。
 */
const props = withDefaults(
  defineProps<{
    item: WorkItemResponse
    pending?: boolean
  }>(),
  { pending: false },
)

const emit = defineEmits<{ (e: 'open', itemKey: string): void }>()

const overdue = computed(() => isItemOverdue(props.item))
const visibleLabels = computed(() => props.item.labels.slice(0, 2))
const extraLabels = computed(() => Math.max(0, props.item.labels.length - 2))
const progressWidth = computed(() =>
  Math.min(100, Math.max(0, props.item.childPercent ?? 0)),
)
const parentChainTitle = computed(() =>
  props.item.parentChain
    .map((ancestor) => `${ancestor.itemKey} ${ancestor.title}`)
    .join(' / '),
)
</script>

<template>
  <div
    class="bcard"
    :class="{ 'is-pending': pending }"
    :data-item-key="item.itemKey"
    @click="emit('open', item.itemKey)"
  >
    <div class="bcard__top">
      <span class="bcard__key">{{ item.itemKey }}</span>
      <span v-if="item.stateVerification" class="bcard__verify">待验证</span>
      <span class="bcard__top-right">
        <ItemSeverityTag v-if="item.type === 'BUG'" :value="item.severity" />
        <ItemTypeTag v-else :type="item.type" icon-only />
      </span>
    </div>

    <div v-if="item.parentChain.length > 0" class="bcard__chain" :title="parentChainTitle">
      <span class="i-carbon-tree-view text-[11px]" />
      <template v-for="(ancestor, index) in item.parentChain" :key="ancestor.itemKey">
        <span v-if="index > 0" class="bcard__chain-sep">/</span>
        <span class="bcard__chain-key">{{ ancestor.itemKey }}</span>
      </template>
    </div>

    <div class="bcard__title" :title="item.title">{{ item.title }}</div>

    <div v-if="visibleLabels.length > 0" class="bcard__tags">
      <span v-for="label in visibleLabels" :key="label" class="bcard__tag">{{ label }}</span>
      <span v-if="extraLabels > 0" class="bcard__tag bcard__tag--more">+{{ extraLabels }}</span>
    </div>

    <div
      v-if="item.childTotal > 0"
      class="bcard__progress"
      :title="`${item.childDone}/${item.childTotal} 子项已完成`"
    >
      <i :style="{ width: `${progressWidth}%` }" />
    </div>

    <div class="bcard__foot">
      <ItemPriorityTag :value="item.priority" :label="false" />
      <span
        v-if="item.dueDate"
        class="bcard__due"
        :class="{ 'is-overdue': overdue, 'is-done': item.stateCategory === 'done' }"
      >
        <span class="i-carbon-calendar text-[11px]" />{{ formatDateOnly(item.dueDate) }}
      </span>
      <span class="bcard__foot-right">
        <span v-if="item.estimateHours !== null" class="bcard__meta" title="预估工时">
          <span class="i-carbon-timer text-[11px]" />{{ item.estimateHours }}h
        </span>
        <el-avatar
          v-if="item.assigneeName"
          :size="20"
          :src="item.assigneeAvatarUrl || undefined"
          :title="item.assigneeName"
          class="bcard__avatar"
        >
          {{ initialOf(item.assigneeName) }}
        </el-avatar>
        <span v-else class="bcard__avatar bcard__avatar--empty" title="未指派">—</span>
      </span>
    </div>
  </div>
</template>

<style scoped>
.bcard {
  position: relative;
  padding: 9px 10px 8px;
  cursor: grab;
  background: var(--n-0);
  border: 1px solid var(--n-200);
  border-radius: var(--r-md);
  box-shadow: var(--sh-xs);
  transition:
    box-shadow 0.14s,
    border-color 0.14s,
    opacity 0.14s,
    transform 0.14s;
}

.bcard:hover {
  border-color: var(--brand-200);
  box-shadow: var(--sh-md);
  transform: translateY(-2px);
}

.bcard:active {
  cursor: grabbing;
}

.bcard--locked,
.bcard--locked:active {
  cursor: pointer;
}

.bcard.is-pending {
  opacity: 0.7;
}

.bcard__top {
  display: flex;
  align-items: center;
  gap: 6px;
  margin-bottom: 6px;
}

.bcard__key {
  font-family: var(--font-mono);
  font-size: 11px;
  color: var(--n-400);
}

.bcard__verify {
  padding: 0 5px;
  font-size: 11px;
  line-height: 16px;
  color: var(--warning-text);
  white-space: nowrap;
  background: var(--warning-bg);
  border: 1px solid var(--warning-bd);
  border-radius: 999px;
}

.bcard__top-right {
  display: flex;
  align-items: center;
  gap: 4px;
  margin-left: auto;
}

.bcard__title {
  display: -webkit-box;
  margin-bottom: 7px;
  overflow: hidden;
  font-size: 12.5px;
  font-weight: 500;
  line-height: 18px;
  color: var(--n-800);
  -webkit-box-orient: vertical;
  -webkit-line-clamp: 2;
}

.bcard__chain {
  display: flex;
  align-items: center;
  gap: 2px;
  margin-bottom: 4px;
  overflow: hidden;
  font-family: var(--font-mono);
  font-size: 11px;
  color: var(--n-400);
  white-space: nowrap;
  text-overflow: ellipsis;
}

.bcard__chain-sep {
  color: var(--n-300);
}

.bcard__tags {
  display: flex;
  flex-wrap: wrap;
  gap: 4px;
  margin-bottom: 7px;
}

.bcard__tag {
  display: inline-flex;
  align-items: center;
  height: 19px;
  padding: 0 5px;
  font-size: 11px;
  color: var(--n-600);
  background: var(--n-100);
  border: 1px solid var(--n-200);
  border-radius: var(--r-sm);
}

.bcard__tag--more {
  color: var(--n-400);
  background: transparent;
}

.bcard__progress {
  height: 3px;
  margin: 6px 0 2px;
  overflow: hidden;
  background: var(--n-100);
  border-radius: 2px;
}

.bcard__progress i {
  display: block;
  height: 100%;
  background: var(--cat-done-dot);
  border-radius: 2px;
}

.bcard__foot {
  display: flex;
  align-items: center;
  gap: 8px;
}

.bcard__due {
  display: inline-flex;
  align-items: center;
  gap: 3px;
  font-size: 11px;
  color: var(--n-500);
  white-space: nowrap;
  font-variant-numeric: tabular-nums;
}

.bcard__due.is-overdue {
  font-weight: 500;
  color: var(--danger-text);
}

.bcard__due.is-done {
  color: var(--n-400);
}

.bcard__foot-right {
  display: flex;
  align-items: center;
  gap: 7px;
  margin-left: auto;
}

.bcard__meta {
  display: inline-flex;
  align-items: center;
  gap: 2px;
  font-size: 11px;
  color: var(--n-400);
  white-space: nowrap;
}

.bcard__avatar {
  flex: none;
  font-size: 11px;
  background: var(--brand-500);
}

.bcard__avatar--empty {
  display: grid;
  place-items: center;
  width: 20px;
  height: 20px;
  font-size: 11px;
  color: var(--n-400);
  background: var(--n-100);
  border: 1px dashed var(--n-300);
  border-radius: 50%;
}
</style>