<script setup lang="ts">
import { computed, onScopeDispose, ref, watch } from 'vue'
import { RouterLink } from 'vue-router'
import {
  useInfiniteQuery,
  useMutation,
  useQuery,
  useQueryClient,
} from '@tanstack/vue-query'
import { ElMessage, ElMessageBox } from 'element-plus'
import { qk } from '@/api/queryKeys'
import { ApiError } from '@/api/types'
import {
  addChild,
  fetchWorkItem,
  listChildren,
  listWorkItems,
  patchWorkItem,
  removeChild,
  type WorkItemResponse,
  type WorkItemSummary,
} from '@/api/workitems'
import { invalidateChildren } from '@/api/invalidation'
import ItemSeverityTag from '@/features/workitem/components/ItemSeverityTag.vue'
import ItemStateTag from '@/features/workitem/components/ItemStateTag.vue'
import ItemTypeTag from '@/features/workitem/components/ItemTypeTag.vue'
import ItemFormDialog from '@/features/workitem/ItemFormDialog.vue'

/**
 * 父子关系区（FR-ITEM-05 / UI 说明 §4.3、§5.7）。
 *
 * - 父项卡片可点击；
 * - 本项为父项：子项列表 + 进度条；
 * - 本项为子项：同级子项 + 父项进度；
 * - 添加子项（搜索需求 / 任务 / Bug）与移出父项。
 */
const props = defineProps<{
  item: WorkItemResponse
  projectKey: string
  canEdit: boolean
  projectArchived: boolean
}>()

const emit = defineEmits<{ (e: 'changed'): void }>()

const queryClient = useQueryClient()

const ownChildrenQuery = useQuery({
  queryKey: computed(() => qk.children(props.item.itemKey)),
  queryFn: () => listChildren(props.item.itemKey),
  enabled: computed(() => Boolean(props.item.itemKey)),
})

const parentKey = computed(() => props.item.parentKey ?? '')
const parentChildrenQuery = useQuery({
  queryKey: computed(() => qk.children(parentKey.value)),
  queryFn: () => listChildren(parentKey.value),
  enabled: computed(() => Boolean(parentKey.value)),
})

const parentItemQuery = useQuery({
  queryKey: computed(() => qk.item(parentKey.value)),
  queryFn: () => fetchWorkItem(parentKey.value),
  enabled: computed(() => Boolean(parentKey.value)),
})

const ownChildren = computed<WorkItemSummary[]>(() => ownChildrenQuery.data.value?.list ?? [])
const siblings = computed<WorkItemSummary[]>(() => parentChildrenQuery.data.value?.list ?? [])
const parentItem = computed(() => parentItemQuery.data.value ?? null)
const parentType = computed(
  () => parentChildrenQuery.data.value?.parentType ?? parentItem.value?.type ?? null,
)
// STEADTRACK-18：区分「子需求」与「子任务（TASK/BUG）」。
const requirementChildren = computed(() =>
  ownChildren.value.filter((child) => child.type === 'REQUIREMENT'),
)
const taskChildren = computed(() =>
  ownChildren.value.filter((child) => child.type !== 'REQUIREMENT'),
)
const ownDepth = computed(() => ownChildrenQuery.data.value?.depth ?? 1)
const maxDepth = computed(() => ownChildrenQuery.data.value?.maxDepth ?? 5)
const parentDepth = computed(() => parentChildrenQuery.data.value?.depth ?? null)
// 需求类型即使暂无子项，也要展示「添加子项」入口（首次关联）。
const isParent = computed(
  () =>
    props.item.type === 'REQUIREMENT' ||
    ownChildren.value.length > 0 ||
    props.item.childTotal > 0,
)
const isChild = computed(() => Boolean(parentKey.value))

const ownProgress = computed(() => {
  const progress = ownChildrenQuery.data.value?.progress
  if (progress) {
    return progress
  }
  const total = props.item.childTotal
  return {
    done: props.item.childDone,
    total,
    percent: props.item.childPercent,
  }
})

const parentProgress = computed(() => {
  const progress = parentChildrenQuery.data.value?.progress
  if (progress) {
    return progress
  }
  return {
    done: props.item.childDone,
    total: props.item.childTotal,
    percent: props.item.childPercent,
  }
})

function progressWidth(done: number, total: number): string {
  if (total <= 0) {
    return '0%'
  }
  return `${Math.min(100, Math.max(0, Math.round((done / total) * 100)))}%`
}

function invalidateAll(extraItemKeys: string[] = []): void {
  invalidateChildren(queryClient, props.projectKey, [
    props.item.itemKey,
    parentKey.value,
    ...extraItemKeys,
  ])
  emit('changed')
}

// ---------------------------------------------------------------------------
// 移出父项
// ---------------------------------------------------------------------------
const detachMutation = useMutation({
  mutationFn: () => patchWorkItem(props.item.itemKey, { parentId: null }, props.item.version),
  onSuccess: (updated) => {
    queryClient.setQueryData(qk.item(props.item.itemKey), updated)
    invalidateAll()
    ElMessage.success('已移出父项')
  },
  onError: (error) => {
    if (error instanceof ApiError && error.code === 4003) {
      ElMessage.warning('该工作项已被他人修改，已刷新最新版本')
      void queryClient.invalidateQueries({ queryKey: qk.item(props.item.itemKey) })
    }
  },
})

async function detachParent(): Promise<void> {
  if (!props.canEdit || props.projectArchived) {
    return
  }
  try {
    await ElMessageBox.confirm(
      `将「${props.item.itemKey}」从父项「${parentKey.value}」中移出？父项进度会相应变化。`,
      '移出父项？',
      { type: 'warning', confirmButtonText: '移出', cancelButtonText: '取消' },
    )
  } catch {
    return
  }
  detachMutation.mutate()
}

// ---------------------------------------------------------------------------
// 子项移除
// ---------------------------------------------------------------------------
const removeChildMutation = useMutation({
  mutationFn: (childKey: string) => removeChild(props.item.itemKey, childKey),
  onSuccess: (_data, childKey) => {
    invalidateAll([childKey])
    ElMessage.success(`已将「${childKey}」移出子项`)
  },
})

async function confirmRemoveChild(child: WorkItemSummary): Promise<void> {
  if (!props.canEdit || props.projectArchived) {
    return
  }
  try {
    await ElMessageBox.confirm(
      `将「${child.itemKey} ${child.title}」移出本项的子项列表？`,
      '移出子项？',
      { type: 'warning', confirmButtonText: '移出', cancelButtonText: '取消' },
    )
  } catch {
    return
  }
  removeChildMutation.mutate(child.itemKey)
}

// ---------------------------------------------------------------------------
// 新建子项（STEADTRACK-18：创建时可选类型，创建后挂到本项）
// ---------------------------------------------------------------------------
const createChildOpen = ref(false)

function openCreateChild(): void {
  if (!props.canEdit || props.projectArchived || props.item.type !== 'REQUIREMENT') {
    return
  }
  createChildOpen.value = true
}

const attachCreatedMutation = useMutation({
  mutationFn: (created: WorkItemResponse) =>
    patchWorkItem(created.itemKey, { parentId: props.item.id }, created.version),
  onSuccess: (updated) => {
    invalidateAll([updated.itemKey])
    ElMessage.success(`子项「${updated.itemKey}」已创建并挂载`)
  },
  onError: (error) => {
    // 子项已创建但挂载失败（例如层级超限）：保留该项，提示手动处理。
    const message =
      error instanceof ApiError
        ? error.message || '子项已创建，但挂载失败。'
        : '子项已创建，但挂载失败。'
    ElMessage.error(message)
    invalidateAll()
  },
})

function onChildCreated(created: WorkItemResponse): void {
  attachCreatedMutation.mutate(created)
}

// ---------------------------------------------------------------------------
// 添加子项
// ---------------------------------------------------------------------------
const addDialogOpen = ref(false)
const keyword = ref('')
const appliedKeyword = ref('')
const dialogError = ref('')
/** 候选类型筛选（STEADTRACK-18）：子需求 / 子任务。 */
const childTypeFilter = ref<'ALL' | 'REQUIREMENT' | 'TASK'>('ALL')

const CANDIDATE_PAGE_SIZE = 20
const KEYWORD_DEBOUNCE_MS = 300
let keywordTimer: ReturnType<typeof setTimeout> | undefined

const childSearchKeyPrefix = computed(() => [
  'projects',
  props.projectKey,
  'items',
  'child-search',
])

function childSearchKey(applied: string): string[] {
  return [...childSearchKeyPrefix.value, applied]
}

function clearKeywordTimer(): void {
  if (keywordTimer !== undefined) {
    clearTimeout(keywordTimer)
    keywordTimer = undefined
  }
}

function applyKeyword(next: string): void {
  clearKeywordTimer()
  const trimmed = next.trim()
  if (trimmed === appliedKeyword.value) {
    return
  }
  // 换关键字回到第 1 页：丢弃该关键字可能残留的多页缓存，避免从旧页码续读。
  void queryClient.resetQueries({ queryKey: childSearchKey(trimmed) })
  appliedKeyword.value = trimmed
}

watch(keyword, (value) => {
  clearKeywordTimer()
  // 清空输入立即生效，不等待防抖，避免列表停留在旧结果上。
  if (value.trim() === '') {
    applyKeyword('')
    return
  }
  keywordTimer = setTimeout(() => {
    keywordTimer = undefined
    applyKeyword(value)
  }, KEYWORD_DEBOUNCE_MS)
})

onScopeDispose(clearKeywordTimer)

const searchQuery = useInfiniteQuery({
  queryKey: computed(() => childSearchKey(appliedKeyword.value)),
  queryFn: ({ pageParam }) =>
    listWorkItems(props.projectKey, {
      q: appliedKeyword.value.trim() || undefined,
      // 空关键字按最近更新排序，默认打开弹窗即可看到最新条目；搜索保留后端默认相关度排序。
      sort: appliedKeyword.value.trim() ? undefined : 'updatedAt,desc',
      page: pageParam,
      size: CANDIDATE_PAGE_SIZE,
    }),
  initialPageParam: 1,
  getNextPageParam: (lastPage, allPages) => {
    const loaded = allPages.reduce((sum, page) => sum + page.list.length, 0)
    if (loaded >= lastPage.total || lastPage.list.length === 0) {
      return undefined
    }
    return allPages.length + 1
  },
  enabled: computed(() => addDialogOpen.value && Boolean(props.projectKey)),
})

const candidates = computed(() => {
  const existing = new Set(ownChildren.value.map((child) => child.itemKey))
  const pages = searchQuery.data.value?.pages ?? []
  return pages
    .flatMap((page) => page.list)
    .filter(
      (candidate) => candidate.itemKey !== props.item.itemKey && !existing.has(candidate.itemKey),
    )
    .filter((candidate) => {
      if (childTypeFilter.value === 'ALL') {
        return true
      }
      return childTypeFilter.value === 'REQUIREMENT'
        ? candidate.type === 'REQUIREMENT'
        : candidate.type !== 'REQUIREMENT'
    })
})

const hasMoreCandidates = computed(() => searchQuery.hasNextPage.value)

function loadMoreCandidates(): void {
  if (!searchQuery.hasNextPage.value || searchQuery.isFetchingNextPage.value) {
    return
  }
  void searchQuery.fetchNextPage()
}

function openAddDialog(): void {
  if (!props.canEdit || props.projectArchived || props.item.type !== 'REQUIREMENT') {
    return
  }
  keyword.value = ''
  appliedKeyword.value = ''
  dialogError.value = ''
  childTypeFilter.value = 'ALL'
  // 每次打开都从第 1 页开始，不复用上次翻页留下的结果。
  void queryClient.resetQueries({ queryKey: childSearchKeyPrefix.value })
  addDialogOpen.value = true
}

watch(addDialogOpen, (open) => {
  if (!open) {
    clearKeywordTimer()
    dialogError.value = ''
  }
})

const addMutation = useMutation({
  mutationFn: (childKey: string) => addChild(props.item.itemKey, childKey),
  onSuccess: () => {
    // POST 的响应体契约未承诺与 GET 完全一致，统一以失效重取为准。
    invalidateAll()
    addDialogOpen.value = false
    ElMessage.success('子项已添加')
  },
  onError: (error) => {
    if (error instanceof ApiError && error.code === 4007) {
      // 4007 同时覆盖「父项类型不合法」与「层级超限」，以后端消息为准（STEADTRACK-18）。
      dialogError.value = error.message || '父项类型或层级不合法。'
      return
    }
    if (error instanceof ApiError && error.code === 4008) {
      dialogError.value = '不能形成循环父子关系（该工作项已是本项的上游父项）。'
      return
    }
    dialogError.value = '添加子项失败，请稍后重试。'
  },
})
</script>

<template>
  <section class="children-section">
    <div class="children-section__title">
      父子关系
      <span class="section-hint">父项进度 = 子项已完成数 / 子项总数</span>
    </div>

    <div v-if="isChild && parentKey" class="parent-card">
      <span class="parent-card__label">父项</span>
      <ItemTypeTag v-if="parentType" :type="parentType" icon-only />
      <RouterLink
        class="issue-key"
        :to="{ name: 'project-item-detail', params: { projectKey, itemKey: parentKey } }"
      >
        {{ parentKey }}
      </RouterLink>
      <RouterLink
        class="parent-card__title"
        :to="{ name: 'project-item-detail', params: { projectKey, itemKey: parentKey } }"
      >
        {{ parentItem?.title ?? item.parentTitle ?? parentKey }}
      </RouterLink>
      <ItemStateTag
        v-if="parentItem"
        :name="parentItem.stateName"
        :category="parentItem.stateCategory"
      />
      <span v-if="parentDepth" class="parent-card__depth">
        层级 {{ parentDepth }}/{{ maxDepth }}
      </span>
      <el-button
        v-if="canEdit && !projectArchived"
        text
        size="small"
        type="danger"
        :loading="detachMutation.isPending.value"
        @click="detachParent"
      >
        移出父项
      </el-button>
    </div>

    <div v-if="isParent" class="child-block">
      <div class="child-block__head">
        <span class="child-block__label">子项（本项为父项）</span>
        <span class="muted">层级 {{ ownDepth }} / {{ maxDepth }}</span>
        <span class="muted">{{ ownProgress.done }} / {{ ownProgress.total }} 已完成</span>
        <div class="progress-bar">
          <i :style="{ width: progressWidth(ownProgress.done, ownProgress.total) }" />
        </div>
        <span class="progress-bar__txt">{{ ownProgress.percent }}%</span>
        <el-button
          v-if="canEdit && !projectArchived && item.type === 'REQUIREMENT'"
          size="small"
          text
          type="primary"
          class="child-block__add"
          @click="openCreateChild"
        >
          <span class="i-carbon-add mr-1" />新建子项
        </el-button>
        <el-button
          v-if="canEdit && !projectArchived && item.type === 'REQUIREMENT'"
          size="small"
          text
          type="primary"
          @click="openAddDialog"
        >
          添加子项
        </el-button>
      </div>

      <template v-if="requirementChildren.length > 0">
        <div class="child-group__label">子需求（{{ requirementChildren.length }}）</div>
        <div class="child-list">
          <div
            v-for="child in requirementChildren"
            :key="child.itemKey"
            class="child-item"
          >
            <ItemTypeTag :type="child.type" icon-only />
            <RouterLink
              class="issue-key"
              :to="{ name: 'project-item-detail', params: { projectKey, itemKey: child.itemKey } }"
              @click.stop
            >
              {{ child.itemKey }}
            </RouterLink>
            <RouterLink
              class="child-item__title"
              :to="{ name: 'project-item-detail', params: { projectKey, itemKey: child.itemKey } }"
            >
              {{ child.title }}
            </RouterLink>
            <span
              v-if="child.childTotal > 0"
              class="child-item__progress"
              :title="`${child.childDone}/${child.childTotal} 个叶子项已完成`"
            >
              {{ child.childDone }}/{{ child.childTotal }}
            </span>
            <ItemStateTag
              class="child-item__state"
              :name="child.stateName"
              :category="child.stateCategory"
            />
            <el-button
              v-if="canEdit && !projectArchived"
              class="child-item__remove"
              text
              size="small"
              type="danger"
              @click.stop="confirmRemoveChild(child)"
            >
              移出
            </el-button>
          </div>
        </div>
      </template>

      <template v-if="taskChildren.length > 0">
        <div class="child-group__label">子任务（{{ taskChildren.length }}）</div>
        <div class="child-list">
          <div
            v-for="child in taskChildren"
            :key="child.itemKey"
            class="child-item"
          >
            <ItemTypeTag :type="child.type" icon-only />
            <RouterLink
              class="issue-key"
              :to="{ name: 'project-item-detail', params: { projectKey, itemKey: child.itemKey } }"
              @click.stop
            >
              {{ child.itemKey }}
            </RouterLink>
            <RouterLink
              class="child-item__title"
              :to="{ name: 'project-item-detail', params: { projectKey, itemKey: child.itemKey } }"
            >
              {{ child.title }}
            </RouterLink>
            <ItemSeverityTag
              v-if="child.type === 'BUG' && child.severity"
              :value="child.severity"
            />
            <ItemStateTag
              class="child-item__state"
              :name="child.stateName"
              :category="child.stateCategory"
            />
            <el-button
              v-if="canEdit && !projectArchived"
              class="child-item__remove"
              text
              size="small"
              type="danger"
              @click.stop="confirmRemoveChild(child)"
            >
              移出
            </el-button>
          </div>
        </div>
      </template>

      <div v-if="ownChildren.length === 0" class="child-empty">
        暂无子项；点击「添加子项」关联子需求、任务或 Bug。
      </div>
    </div>

    <div v-if="isChild && siblings.length > 0" class="child-block">
      <div class="child-block__head">
        <span class="child-block__label">同级子项</span>
        <span class="muted">{{ parentProgress.done }} / {{ parentProgress.total }} 已完成</span>
        <div class="progress-bar">
          <i :style="{ width: progressWidth(parentProgress.done, parentProgress.total) }" />
        </div>
        <span class="progress-bar__txt">{{ parentProgress.percent }}%</span>
      </div>
      <div class="child-list">
        <div
          v-for="child in siblings"
          :key="child.itemKey"
          class="child-item"
          :class="{ 'is-current': child.itemKey === item.itemKey }"
        >
          <ItemTypeTag :type="child.type" icon-only />
          <RouterLink
            class="issue-key"
            :to="{ name: 'project-item-detail', params: { projectKey, itemKey: child.itemKey } }"
          >
            {{ child.itemKey }}
          </RouterLink>
          <RouterLink
            class="child-item__title"
            :to="{ name: 'project-item-detail', params: { projectKey, itemKey: child.itemKey } }"
          >
            {{ child.title }}
          </RouterLink>
          <ItemStateTag
            class="child-item__state"
            :name="child.stateName"
            :category="child.stateCategory"
          />
        </div>
      </div>
      <p class="child-note">
        父项进度 = 子项 done 数 / 子项总数（FR-ITEM-05）。父项
        {{ parentKey }} 当前进度 {{ parentProgress.percent }}%。
      </p>
    </div>

    <div v-if="!isParent && !isChild" class="children-empty">
      该工作项没有父项或子项。
      <template v-if="canEdit && !projectArchived && item.type === 'REQUIREMENT'">
        点击「添加子项」进行关联，或在右侧属性栏选择「父项」。
      </template>
      <template v-else-if="item.type !== 'REQUIREMENT'">
        仅需求类型可以作为父项。
      </template>
    </div>

    <el-dialog v-model="addDialogOpen" title="添加子项" width="520px" align-center destroy-on-close>
      <div v-if="dialogError" class="dialog-error">{{ dialogError }}</div>
      <el-input
        v-model="keyword"
        placeholder="按编号或标题搜索项目内工作项…"
        clearable
        class="mb-2"
      >
        <template #prefix><span class="i-carbon-search text-[13px]" /></template>
      </el-input>
      <el-radio-group v-model="childTypeFilter" size="small" class="mb-2">
        <el-radio-button value="ALL">全部</el-radio-button>
        <el-radio-button value="REQUIREMENT">子需求</el-radio-button>
        <el-radio-button value="TASK">子任务</el-radio-button>
      </el-radio-group>
      <div v-loading="searchQuery.isFetching.value" class="candidate-list">
        <button
          v-for="candidate in candidates"
          :key="candidate.itemKey"
          type="button"
          class="candidate-item"
          :disabled="addMutation.isPending.value"
          @click="addMutation.mutate(candidate.itemKey)"
        >
          <ItemTypeTag :type="candidate.type" icon-only />
          <span class="issue-key">{{ candidate.itemKey }}</span>
          <span class="candidate-item__title">{{ candidate.title }}</span>
          <ItemStateTag
            :name="candidate.stateName"
            :category="candidate.stateCategory"
          />
        </button>
        <div v-if="hasMoreCandidates" class="candidate-more">
          <el-button
            text
            size="small"
            :loading="searchQuery.isFetchingNextPage.value"
            @click="loadMoreCandidates"
          >
            加载更多
          </el-button>
        </div>
        <div v-if="!searchQuery.isFetching.value && candidates.length === 0" class="candidate-empty">
          没有可添加的工作项。
        </div>
      </div>
      <template #footer>
        <el-button @click="addDialogOpen = false">取消</el-button>
      </template>
    </el-dialog>

    <ItemFormDialog
      v-model="createChildOpen"
      mode="create"
      :project-key="projectKey"
      @created="onChildCreated"
    />
  </section>
</template>

<style scoped>
.children-section {
  margin-bottom: 24px;
}

.children-section__title {
  display: flex;
  align-items: center;
  gap: 8px;
  padding-bottom: 8px;
  margin-bottom: 10px;
  font-size: 12px;
  font-weight: 600;
  letter-spacing: 0.03em;
  color: var(--n-500);
  border-bottom: 1px solid var(--n-200);
}

.section-hint {
  font-size: 11.5px;
  font-weight: 400;
  color: var(--n-400);
}

.parent-card {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 9px 12px;
  margin-bottom: 12px;
  background: var(--n-25);
  border: 1px solid var(--n-200);
  border-radius: var(--r-md);
}

.parent-card__label {
  flex: none;
  font-size: 11.5px;
  color: var(--n-500);
}

.parent-card__title {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  font-size: 12.5px;
  color: var(--n-800);
  text-overflow: ellipsis;
  white-space: nowrap;
}

.parent-card__depth {
  flex: none;
  font-size: 11px;
  color: var(--n-400);
}

.child-group__label {
  margin: 8px 0 4px;
  font-size: 11.5px;
  color: var(--n-500);
}

.child-item__progress {
  flex: none;
  font-size: 11px;
  color: var(--n-400);
  font-variant-numeric: tabular-nums;
}

.issue-key {
  font-family: var(--font-mono);
  font-size: 11.5px;
  color: var(--n-500);
  white-space: nowrap;
}

.child-block__head {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-bottom: 6px;
}

.child-block__label {
  font-size: 12.5px;
  color: var(--n-600);
}

.child-block__add {
  margin-left: auto;
}

.muted {
  font-size: 11.5px;
  color: var(--n-500);
}

.progress-bar {
  flex: 1;
  max-width: 220px;
  height: 4px;
  margin-left: auto;
  overflow: hidden;
  background: var(--n-200);
  border-radius: 2px;
}

.progress-bar i {
  display: block;
  height: 100%;
  background: var(--cat-done-dot);
  border-radius: 2px;
  transition: width 0.2s ease;
}

.progress-bar__txt {
  font-size: 11px;
  color: var(--n-500);
  font-variant-numeric: tabular-nums;
}

.child-list {
  overflow: hidden;
  border: 1px solid var(--n-200);
  border-radius: var(--r-md);
}

.child-item {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 8px 10px;
}

.child-item + .child-item {
  border-top: 1px solid var(--n-100);
}

.child-item.is-current {
  background: var(--brand-50);
}

.child-item__title {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  font-size: 12.5px;
  color: var(--n-800);
  text-overflow: ellipsis;
  white-space: nowrap;
}

.child-item__state {
  flex: none;
}

.child-item__remove {
  flex: none;
  opacity: 0;
}

.child-item:hover .child-item__remove,
.child-item:focus-within .child-item__remove {
  opacity: 1;
}

.child-empty,
.children-empty {
  padding: 10px 12px;
  font-size: 12px;
  color: var(--n-500);
  background: var(--n-25);
  border: 1px dashed var(--n-300);
  border-radius: var(--r-md);
}

.child-note {
  margin-top: 6px;
  font-size: 11.5px;
  color: var(--n-400);
}

.dialog-error {
  padding: 8px 10px;
  margin-bottom: 10px;
  font-size: 12px;
  color: var(--danger-text);
  background: var(--danger-bg);
  border: 1px solid var(--danger-bd);
  border-radius: var(--r-md);
}

.candidate-list {
  max-height: 320px;
  overflow-y: auto;
}

.candidate-item {
  display: flex;
  align-items: center;
  gap: 8px;
  width: 100%;
  padding: 8px 10px;
  text-align: left;
  background: transparent;
  border: 0;
  border-radius: var(--r-sm);
  cursor: pointer;
}

.candidate-item:hover {
  background: var(--brand-50);
}

.candidate-item__title {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  font-size: 12.5px;
  color: var(--n-800);
  text-overflow: ellipsis;
  white-space: nowrap;
}

.candidate-more {
  display: flex;
  justify-content: center;
  padding: 4px 0 6px;
}

.candidate-empty {
  padding: 16px;
  font-size: 12px;
  color: var(--n-500);
  text-align: center;
}
</style>