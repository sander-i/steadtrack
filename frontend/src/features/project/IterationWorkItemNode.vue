<script setup lang="ts">
import { computed, ref } from 'vue'
import type { IterationPickerNode } from '@/features/project/iterationWorkItem'

/**
 * 迭代工作项选择器递归节点：支持需求下钻子工作项，勾选需求本身或其子项。
 */
const props = defineProps<{
  node: IterationPickerNode
  depth: number
  selectedIds: string[]
  loadChildren: (node: IterationPickerNode) => Promise<IterationPickerNode[]>
}>()

const emit = defineEmits<{
  (event: 'toggle-select', node: IterationPickerNode): void
}>()

const expanded = ref(false)
const loading = ref(false)
const loaded = ref(false)
const children = ref<IterationPickerNode[]>([])

const selected = computed(() => props.selectedIds.includes(props.node.id))
const hasChildren = computed(() => props.node.childTotal > 0 || children.value.length > 0)
const typeLabel = computed(() => {
  if (props.node.type === 'REQUIREMENT') {
    return '需求'
  }
  if (props.node.type === 'BUG') {
    return '缺陷'
  }
  return '任务'
})

async function toggleExpand(): Promise<void> {
  if (expanded.value) {
    expanded.value = false
    return
  }
  expanded.value = true
  if (loaded.value || loading.value) {
    return
  }
  loading.value = true
  try {
    children.value = await props.loadChildren(props.node)
    loaded.value = true
  } finally {
    loading.value = false
  }
}
</script>

<template>
  <div
    class="picker-node"
    :data-test="`picker-node-${node.itemKey}`"
    :style="{ paddingLeft: `${depth * 16}px` }"
  >
    <div class="picker-node__row">
      <button
        v-if="hasChildren"
        type="button"
        class="picker-node__expand"
        :data-test="`picker-expand-${node.itemKey}`"
        :aria-expanded="expanded"
        @click="toggleExpand"
      >
        {{ loading ? '…' : expanded ? '▾' : '▸' }}
      </button>
      <span v-else class="picker-node__expand-spacer" />
      <label class="picker-node__label">
        <input
          type="checkbox"
          class="picker-node__checkbox"
          :data-test="`picker-check-${node.itemKey}`"
          :checked="selected"
          @change="emit('toggle-select', node)"
        />
        <span class="picker-node__type">{{ typeLabel }}</span>
        <code class="picker-node__key">{{ node.itemKey }}</code>
        <span class="picker-node__title">{{ node.title }}</span>
      </label>
    </div>
    <template v-if="expanded">
      <IterationWorkItemNode
        v-for="child in children"
        :key="child.id"
        :node="child"
        :depth="depth + 1"
        :selected-ids="selectedIds"
        :load-children="loadChildren"
        @toggle-select="emit('toggle-select', $event)"
      />
    </template>
  </div>
</template>

<style scoped>
.picker-node__row {
  display: flex;
  align-items: center;
  gap: 4px;
  min-height: 30px;
}

.picker-node__expand {
  width: 20px;
  height: 20px;
  padding: 0;
  border: 0;
  background: transparent;
  color: var(--n-500);
  font-size: 12px;
  cursor: pointer;
}

.picker-node__expand-spacer {
  display: inline-block;
  width: 20px;
}

.picker-node__label {
  display: flex;
  flex: 1;
  align-items: center;
  gap: 6px;
  min-width: 0;
  cursor: pointer;
}

.picker-node__type {
  flex: none;
  padding: 0 6px;
  border-radius: 999px;
  background: var(--n-100);
  color: var(--n-600);
  font-size: 11px;
}

.picker-node__key {
  flex: none;
  font-family: var(--font-mono, monospace);
  font-size: 12px;
  color: var(--n-700);
}

.picker-node__title {
  overflow: hidden;
  font-size: 12px;
  color: var(--n-600);
  text-overflow: ellipsis;
  white-space: nowrap;
}
</style>
