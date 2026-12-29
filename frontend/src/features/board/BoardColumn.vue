<script setup lang="ts">
import { computed } from 'vue'
import { RouterLink, type LocationQueryRaw, type RouteLocationRaw } from 'vue-router'
import { VueDraggable } from 'vue-draggable-plus'
import type { DraggableEvent } from 'vue-draggable-plus'
import type { BoardState, WorkItemResponse } from '@/api/workitems'
import BoardCard from '@/features/board/BoardCard.vue'
import { isItemOverdue, STATE_CATEGORY_META } from '@/features/workitem/itemFormat'

/**
 * 看板列（UI 说明 §5.4 / §5.5）。
 *
 * 列 id 用 stateId；列内顺序由服务端排序规则决定（FR-BOARD-02），
 * 本地没有持久化字段，因此禁用列内拖拽排序，只允许跨列移动。
 */
const props = withDefaults(
  defineProps<{
    state: BoardState
    items: WorkItemResponse[]
    laneKey: string
    group: string
    /** 项目 key，用于截断提示跳转工作项列表。 */
    projectKey: string
    showMeta?: boolean
    canCreate?: boolean
    draggingKey?: string | null
    dropTarget?: boolean
    pendingKeys?: Set<string>
    canDrag?: (item: WorkItemResponse) => boolean
    /** 后端该列被截断（只返回前 200 项）。 */
    truncated?: boolean
    /** 看板 URL 上的筛选（不含 swimlane / sort），跳转列表时一并带上。 */
    baseListQuery?: LocationQueryRaw
  }>(),
  {
    showMeta: false,
    canCreate: false,
    draggingKey: null,
    dropTarget: false,
    pendingKeys: () => new Set<string>(),
    canDrag: () => true,
    truncated: false,
    baseListQuery: () => ({}),
  },
)

const emit = defineEmits<{
  (e: 'update:items', items: WorkItemResponse[]): void
  (e: 'open', itemKey: string): void
  (e: 'create', stateId: string): void
  (e: 'drag-start', payload: { itemKey: string }): void
  (
    e: 'drag-end',
    payload: {
      itemKey: string
      event: DraggableEvent<WorkItemResponse>
      fromStateId: string
      toStateId: string
      fromLaneKey: string
      toLaneKey: string
    },
  ): void
  (e: 'drag-over'): void
  (e: 'drag-leave'): void
}>()

const model = computed<WorkItemResponse[]>({
  get: () => props.items,
  set: (value) => emit('update:items', value),
})

const overdueCount = computed(() => props.items.filter((item) => isItemOverdue(item)).length)
const estimateHours = computed(() =>
  props.items.reduce((sum, item) => sum + (item.estimateHours ?? 0), 0),
)
const categoryLabel = computed(() => STATE_CATEGORY_META[props.state.category].label)

/** 截断时计数带 `+`，避免把「前 200 条」误读成该列真实总数。 */
const countLabel = computed(() =>
  props.truncated ? `${props.items.length}+` : String(props.items.length),
)

/** 列表页只认筛选参数；state 固定为当前列，其余看板筛选原样保留。 */
const listLink = computed<RouteLocationRaw>(() => ({
  name: 'project-items',
  params: { projectKey: props.projectKey },
  query: { ...props.baseListQuery, state: props.state.id },
}))

function onStart(event: DraggableEvent<WorkItemResponse>): void {
  const itemKey = (event.item as HTMLElement).dataset.itemKey
  if (itemKey) {
    emit('drag-start', { itemKey })
  }
}

function readColumn(element: HTMLElement | null): { stateId: string; laneKey: string } {
  const column = element?.closest('.board-col')
  return {
    stateId: column?.getAttribute('data-state-id') ?? '',
    laneKey: column?.getAttribute('data-lane-key') ?? '',
  }
}

function onEnd(event: DraggableEvent<WorkItemResponse>): void {
  const itemKey = (event.item as HTMLElement).dataset.itemKey
  if (!itemKey) {
    return
  }
  const from = readColumn(event.from as HTMLElement | null)
  const to = readColumn(event.to as HTMLElement | null)
  emit('drag-end', {
    itemKey,
    event,
    fromStateId: from.stateId,
    toStateId: to.stateId,
    fromLaneKey: from.laneKey,
    toLaneKey: to.laneKey,
  })
}

function onDragLeave(event: DragEvent): void {
  const current = event.currentTarget
  const related = event.relatedTarget
  if (current instanceof Node && related instanceof Node && current.contains(related)) {
    return
  }
  emit('drag-leave')
}
</script>

<template>
  <div
    class="board-col"
    :class="{ 'is-drop-target': dropTarget }"
    :data-state-id="state.id"
    :data-lane-key="laneKey"
    @dragover.prevent="emit('drag-over')"
    @dragleave="onDragLeave"
    @drop="emit('drag-leave')"
  >
    <div class="board-col__head">
      <span class="board-col__name">
        <span class="board-col__dot" :class="`is-${state.category}`" />
        {{ state.name }}
      </span>
      <span class="board-col__count" :title="truncated ? '该列仅显示前 200 项' : undefined">
        {{ countLabel }}
      </span>
      <el-tooltip v-if="canCreate" content="在此状态新建" placement="top">
        <button
          type="button"
          class="board-col__add"
          aria-label="在此状态新建工作项"
          @click="emit('create', state.id)"
        >
          <span class="i-carbon-add text-[14px]" />
        </button>
      </el-tooltip>
    </div>

    <div v-if="showMeta" class="board-col__meta">
      <span class="board-col__cat" :class="`is-${state.category}`">{{ categoryLabel }}</span>
      <span v-if="overdueCount > 0" class="board-col__overdue">{{ overdueCount }} 项逾期</span>
      <span class="board-col__hours">{{ estimateHours }}h</span>
    </div>

    <!--
      列内顺序由服务端 sort 决定且无法持久化；sort=false 只禁用列内排序，
      跨列拖拽仍可用，避免拖到列首后刷新回弹的「假排序」。
    -->
    <VueDraggable
      v-model="model"
      :group="group"
      :sort="false"
      :animation="150"
      :delay="200"
      :delay-on-touch-only="true"
      class="board-col__body"
      ghost-class="bcard-ghost--sortable"
      drag-class="bcard-drag--sortable"
      filter=".bcard--locked"
      :prevent-on-filter="true"
      @start="onStart"
      @end="onEnd"
    >
      <div v-if="items.length === 0" class="board-col__empty">
        {{ dropTarget ? '松开以移到此状态' : '暂无工作项' }}
      </div>
      <BoardCard
        v-for="item in items"
        :key="item.itemKey"
        :item="item"
        :pending="pendingKeys.has(item.itemKey)"
        :class="{
          'is-dragging': draggingKey === item.itemKey,
          'bcard--locked': !canDrag(item),
        }"
        @open="emit('open', $event)"
      />
    </VueDraggable>

    <div v-if="truncated" class="board-col__truncated">
      <span class="i-carbon-information board-col__truncated-icon" aria-hidden="true" />
      <span class="board-col__truncated-text">
        该列仅显示前 200 项，完整结果请到<RouterLink
          class="board-col__truncated-link"
          :to="listLink"
        >工作项列表</RouterLink>查看
      </span>
    </div>

    <div v-if="canCreate" class="board-col__foot">
      <el-button text size="small" @click="emit('create', state.id)">
        <span class="i-carbon-add mr-1" />添加工作项
      </el-button>
    </div>
  </div>
</template>

<style scoped>
.board-col {
  display: flex;
  flex-direction: column;
  flex: 1 1 0;
  min-width: 224px;
  max-height: 100%;
  background: var(--n-100);
  border: 1px solid var(--n-200);
  border-radius: var(--r-lg);
}

.board-col__head {
  display: flex;
  flex: none;
  align-items: center;
  gap: 7px;
  padding: 10px 12px 8px;
}

.board-col__name {
  display: flex;
  align-items: center;
  gap: 7px;
  font-size: 12.5px;
  font-weight: 600;
  color: var(--n-700);
}

.board-col__dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
}

.board-col__dot.is-todo {
  background: var(--cat-todo-dot);
}

.board-col__dot.is-doing {
  background: var(--cat-doing-dot);
}

.board-col__dot.is-done {
  background: var(--cat-done-dot);
}

.board-col__dot.is-canceled {
  background: transparent;
  border: 1px solid var(--n-400);
}

.board-col__count {
  padding: 0 7px;
  font-size: 11px;
  line-height: 17px;
  color: var(--n-500);
  background: var(--n-0);
  border: 1px solid var(--n-200);
  border-radius: var(--r-full);
  font-variant-numeric: tabular-nums;
}

.board-col__add {
  display: grid;
  place-items: center;
  width: 24px;
  height: 24px;
  margin-left: auto;
  color: var(--n-500);
  background: transparent;
  border: 0;
  border-radius: var(--r-sm);
  cursor: pointer;
}

.board-col__add:hover {
  color: var(--n-800);
  background: var(--n-0);
}

.board-col__meta {
  display: flex;
  flex: none;
  align-items: center;
  gap: 6px;
  padding: 0 12px 8px;
  font-size: 11px;
  color: var(--n-400);
}

.board-col__cat {
  padding: 0 5px;
  line-height: 16px;
  border: 1px solid;
  border-radius: var(--r-full);
}

.board-col__cat.is-todo {
  color: var(--cat-todo);
  background: var(--cat-todo-bg);
  border-color: var(--cat-todo-bd);
}

.board-col__cat.is-doing {
  color: var(--cat-doing);
  background: var(--cat-doing-bg);
  border-color: var(--cat-doing-bd);
}

.board-col__cat.is-done {
  color: var(--cat-done);
  background: var(--cat-done-bg);
  border-color: var(--cat-done-bd);
}

.board-col__cat.is-canceled {
  color: var(--cat-canceled);
  background: var(--cat-canceled-bg);
  border-color: var(--cat-canceled-bd);
}

.board-col__overdue {
  color: var(--danger-text);
}

.board-col__hours {
  margin-left: auto;
  font-variant-numeric: tabular-nums;
}

.board-col__body {
  display: flex;
  flex: 1;
  flex-direction: column;
  gap: 8px;
  min-height: 72px;
  padding: 2px 8px 10px;
  overflow-y: auto;
  border-radius: 0 0 var(--r-lg) var(--r-lg);
  transition:
    background 0.15s,
    box-shadow 0.15s;
}

.board-col.is-drop-target .board-col__body {
  background: var(--brand-50);
  box-shadow: inset 0 0 0 2px var(--brand-200);
}

.board-col__empty {
  padding: 18px 10px;
  font-size: 11.5px;
  color: var(--n-400);
  text-align: center;
  background: var(--n-25);
  border: 1px dashed var(--n-300);
  border-radius: var(--r-md);
}

.board-col__truncated {
  display: flex;
  flex: none;
  align-items: flex-start;
  gap: 5px;
  margin: 0 8px 8px;
  padding: 8px 10px;
  font-size: 11px;
  line-height: 17px;
  color: var(--n-500);
  background: var(--n-25);
  border: 1px dashed var(--n-300);
  border-radius: var(--r-md);
}

.board-col__truncated-icon {
  flex: none;
  margin-top: 1px;
  font-size: 13px;
  color: var(--n-400);
}

.board-col__truncated-text {
  min-width: 0;
}

.board-col__truncated-link {
  color: var(--brand-600);
  text-decoration: none;
  white-space: nowrap;
}

.board-col__truncated-link:hover {
  color: var(--brand-700);
  text-decoration: underline;
}

.board-col.is-drop-target .board-col__empty {
  color: var(--brand-600);
  background: var(--n-0);
  border-color: var(--brand-300);
}

.board-col__foot {
  flex: none;
  padding: 0 12px 10px;
}

.board-col__foot :deep(.el-button) {
  width: 100%;
  justify-content: flex-start;
  color: var(--n-500);
}

/* 拖拽态（UI 说明 §5.5）：源卡片半透明虚线占位。 */
.board-col__body :deep(.is-dragging) {
  opacity: 0.38;
  background: var(--brand-50);
  border-style: dashed;
  border-color: var(--brand-400);
  box-shadow: none;
}

.board-col__body :deep(.is-dragging *) {
  visibility: hidden;
}

.board-col__body :deep(.bcard-ghost--sortable) {
  opacity: 0.9;
  border: 1px solid var(--brand-300);
  box-shadow: var(--sh-pop);
  transform: rotate(1.2deg) scale(1.015);
}

.board-col__body :deep(.bcard-drag--sortable) {
  opacity: 0.38;
}
</style>