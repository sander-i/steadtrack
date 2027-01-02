<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue'
import { listChildren, listWorkItems } from '@/api/workitems'
import type { IterationWorkItemSummary } from '@/api/iterations'
import IterationWorkItemNode from '@/features/project/IterationWorkItemNode.vue'
import type { IterationPickerNode } from '@/features/project/iterationWorkItem'

/**
 * 迭代关联工作项选择器：按需求搜索，展开子工作项，勾选需求本身或子项，提交 itemIds。
 */
const props = withDefaults(
  defineProps<{
    projectKey: string
    modelValue: string[]
    initialItems?: IterationWorkItemSummary[]
  }>(),
  { initialItems: () => [] },
)

const emit = defineEmits<{
  (event: 'update:modelValue', value: string[]): void
}>()

const keyword = ref('')
const searching = ref(false)
const searchError = ref('')
const results = ref<IterationPickerNode[]>([])
const selectedMap = reactive(new Map<string, IterationWorkItemSummary>())

const selectedIds = computed(() => props.modelValue ?? [])
const selectedItems = computed(() =>
  selectedIds.value
    .map((id) => selectedMap.get(id))
    .filter((item): item is IterationWorkItemSummary => Boolean(item)),
)

function rememberSelected(items: IterationWorkItemSummary[]): void {
  for (const item of items) {
    if (item?.id) {
      selectedMap.set(String(item.id), {
        id: String(item.id),
        itemKey: item.itemKey,
        title: item.title,
        type: item.type,
      })
    }
  }
}

watch(
  () => props.initialItems,
  (items) => {
    rememberSelected(items ?? [])
  },
  { immediate: true, deep: true },
)

function toNode(item: {
  id?: string
  itemKey: string
  title: string
  type: string
  childTotal?: number
}): IterationPickerNode {
  return {
    id: item.id ? String(item.id) : item.itemKey,
    itemKey: item.itemKey,
    title: item.title,
    type: item.type,
    childTotal: item.childTotal ?? 0,
  }
}

async function searchRequirements(): Promise<void> {
  if (!props.projectKey || searching.value) {
    return
  }
  searching.value = true
  searchError.value = ''
  try {
    const page = await listWorkItems(props.projectKey, {
      type: ['REQUIREMENT'],
      q: keyword.value.trim() || undefined,
      page: 1,
      size: 20,
    })
    results.value = (page.list ?? []).map((item) => toNode(item))
  } catch {
    searchError.value = '需求搜索失败，请稍后重试'
    results.value = []
  } finally {
    searching.value = false
  }
}

async function loadChildren(node: IterationPickerNode): Promise<IterationPickerNode[]> {
  try {
    const response = await listChildren(node.itemKey)
    return (response.list ?? []).map((child) => toNode(child))
  } catch {
    return []
  }
}

function toggleSelect(node: IterationPickerNode): void {
  if (selectedIds.value.includes(node.id)) {
    selectedMap.delete(node.id)
    emit(
      'update:modelValue',
      selectedIds.value.filter((id) => id !== node.id),
    )
    return
  }
  selectedMap.set(node.id, {
    id: node.id,
    itemKey: node.itemKey,
    title: node.title,
    type: node.type,
  })
  emit('update:modelValue', [...selectedIds.value, node.id])
}

function removeSelected(id: string): void {
  selectedMap.delete(id)
  emit(
    'update:modelValue',
    selectedIds.value.filter((value) => value !== id),
  )
}
</script>

<template>
  <div class="item-picker" data-test="iteration-item-picker">
    <div class="item-picker__search">
      <input
        v-model="keyword"
        type="text"
        class="item-picker__input"
        data-test="picker-search-input"
        placeholder="按需求编号 / 标题搜索"
        @keydown.enter.prevent="searchRequirements"
      />
      <el-button
        size="small"
        :loading="searching"
        data-test="picker-search-btn"
        @click="searchRequirements"
      >
        搜索需求
      </el-button>
    </div>

    <div v-if="searchError" class="item-picker__error" data-test="picker-search-error">
      {{ searchError }}
    </div>

    <div v-if="results.length > 0" class="item-picker__results" data-test="picker-results">
      <IterationWorkItemNode
        v-for="node in results"
        :key="node.id"
        :node="node"
        :depth="0"
        :selected-ids="selectedIds"
        :load-children="loadChildren"
        @toggle-select="toggleSelect"
      />
    </div>
    <div v-else class="item-picker__empty" data-test="picker-empty">
      输入关键词搜索需求，展开后可勾选需求本身或其任务 / 子需求
    </div>

    <div class="item-picker__selected" data-test="picker-selected">
      <div class="item-picker__selected-head">
        已选工作项（{{ selectedItems.length }}）
      </div>
      <div v-if="selectedItems.length === 0" class="item-picker__empty">暂未关联工作项</div>
      <span
        v-for="item in selectedItems"
        :key="item.id"
        class="item-picker__chip"
        :data-test="`picker-chip-${item.itemKey}`"
      >
        <code>{{ item.itemKey }}</code>
        <span class="item-picker__chip-title">{{ item.title }}</span>
        <button
          type="button"
          class="item-picker__chip-remove"
          :data-test="`picker-remove-${item.itemKey}`"
          @click="removeSelected(item.id)"
        >
          ×
        </button>
      </span>
    </div>
  </div>
</template>

<style scoped>
.item-picker {
  display: grid;
  gap: 8px;
  width: 100%;
}

.item-picker__search {
  display: flex;
  gap: 8px;
}

.item-picker__input {
  flex: 1;
  min-width: 0;
  height: 32px;
  padding: 0 10px;
  border: 1px solid var(--n-300);
  border-radius: var(--r-md);
  font-size: 13px;
  color: var(--n-800);
  background: var(--n-0);
}

.item-picker__results {
  max-height: 220px;
  overflow: auto;
  padding: 4px 8px;
  border: 1px solid var(--n-200);
  border-radius: var(--r-md);
  background: var(--n-0);
}

.item-picker__empty {
  font-size: 12px;
  color: var(--n-500);
}

.item-picker__error {
  font-size: 12px;
  color: var(--el-color-danger, #f56c6c);
}

.item-picker__selected {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
}

.item-picker__selected-head {
  width: 100%;
  font-size: 12px;
  color: var(--n-600);
}

.item-picker__chip {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  max-width: 240px;
  padding: 2px 6px;
  border: 1px solid var(--n-200);
  border-radius: 999px;
  background: var(--n-50);
  font-size: 12px;
}

.item-picker__chip code {
  font-family: var(--font-mono, monospace);
  color: var(--n-700);
}

.item-picker__chip-title {
  overflow: hidden;
  color: var(--n-600);
  text-overflow: ellipsis;
  white-space: nowrap;
}

.item-picker__chip-remove {
  border: 0;
  background: transparent;
  color: var(--n-500);
  cursor: pointer;
}
</style>
