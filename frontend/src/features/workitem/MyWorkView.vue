<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { RouterLink, useRoute, useRouter } from 'vue-router'
import { useQuery } from '@tanstack/vue-query'
import { listMyWorkItems, type MyWorkQuery } from '@/api/me'
import { qk } from '@/api/queryKeys'
import type { StateCategory } from '@/api/types'
import type { WorkItemResponse } from '@/api/workitems'
import SegmentedControl, { type SegmentOption } from '@/components/ui/SegmentedControl.vue'
import ItemPerson from '@/features/workitem/components/ItemPerson.vue'
import ItemPriorityTag from '@/features/workitem/components/ItemPriorityTag.vue'
import ItemStateTag from '@/features/workitem/components/ItemStateTag.vue'
import ItemTypeTag from '@/features/workitem/components/ItemTypeTag.vue'
import QuickCreateDialog from '@/features/workitem/QuickCreateDialog.vue'
import { formatDateOnly, isItemOverdue } from '@/features/workitem/itemFormat'
import { usePeek } from '@/features/workitem/usePeek'

/**
 * 跨项目「我的工作项」（M6 / 设计 §7.1、§7.2）。
 *
 * 视图是一等对象：全部 / 未完成 / 逾期 / 今天，筛选与排序写入 URL。
 * 点击行打开 peek，不离开当前浏览位置。
 */
const route = useRoute()
const router = useRouter()
const { openPeek } = usePeek()

type ViewKey = 'all' | 'pending' | 'overdue' | 'today'
const VIEWS: ReadonlyArray<{ key: ViewKey; label: string }> = [
  { key: 'all', label: '全部' },
  { key: 'pending', label: '未完成' },
  { key: 'overdue', label: '逾期' },
  { key: 'today', label: '今天' },
]

const viewOptions: ReadonlyArray<SegmentOption> = VIEWS.map((entry) => ({
  value: entry.key,
  label: entry.label,
  dataTest: `mywork-tab-${entry.key}`,
}))

const SORT_OPTIONS = [
  { value: 'updatedAt,desc', label: '按更新时间' },
  { value: 'dueDate,asc', label: '按截止日期' },
  { value: 'priority,asc', label: '按优先级' },
] as const

function str(value: unknown): string {
  return typeof value === 'string' ? value : ''
}

const view = computed<ViewKey>(() => {
  const value = str(route.query.view)
  return VIEWS.some((entry) => entry.key === value) ? (value as ViewKey) : 'all'
})
const keywordDraft = ref(str(route.query.q))
const sort = computed(() => {
  const value = str(route.query.sort)
  return SORT_OPTIONS.some((option) => option.value === value) ? value : 'updatedAt,desc'
})
const MY_WORK_PAGE_SIZES = [10, 20, 50] as const
const DEFAULT_PAGE_SIZE = 20

const page = computed(() => {
  const value = Number(route.query.page)
  return Number.isFinite(value) && value >= 1 ? Math.floor(value) : 1
})

const size = computed(() => {
  const value = Number(route.query.size)
  return (MY_WORK_PAGE_SIZES as readonly number[]).includes(value) ? value : DEFAULT_PAGE_SIZE
})

function onSizeChange(nextSize: number): void {
  if (nextSize === size.value) {
    return
  }
  updateQuery({ size: nextSize === DEFAULT_PAGE_SIZE ? undefined : nextSize, page: undefined })
}

let keywordTimer: ReturnType<typeof setTimeout> | null = null
function applyKeyword(): void {
  if (keywordTimer) {
    clearTimeout(keywordTimer)
  }
  keywordTimer = setTimeout(() => {
    keywordTimer = null
    const value = keywordDraft.value.trim()
    updateQuery({ q: value || undefined, page: undefined })
  }, 300)
}

function updateQuery(patch: Record<string, string | number | undefined>): void {
  const next: Record<string, string | number> = {}
  const merged = { ...route.query, ...patch }
  for (const [key, value] of Object.entries(merged)) {
    if (value === undefined || value === null || value === '') {
      continue
    }
    if (typeof value === 'string' || typeof value === 'number') {
      next[key] = value
    }
  }
  void router.replace({ query: next })
}

function setView(next: ViewKey): void {
  updateQuery({ view: next === 'all' ? undefined : next, page: undefined })
}

function onViewSegmentChange(value: string): void {
  setView(value as ViewKey)
}

const query = computed<MyWorkQuery>(() => {
  const categories: StateCategory[] =
    view.value === 'all' ? [] : ['todo', 'doing']
  const base: MyWorkQuery = {
    stateCategory: categories,
    sort: sort.value,
    page: page.value,
    size: size.value,
  }
  const q = str(route.query.q)
  if (q) {
    base.q = q
  }
  if (view.value === 'overdue') {
    base.overdue = true
  }
  if (view.value === 'today') {
    base.due = true
  }
  return base
})

const workQuery = useQuery({
  queryKey: computed(() => qk.meWork(query.value)),
  queryFn: () => listMyWorkItems(query.value),
})

const rows = computed(() => workQuery.data.value?.list ?? [])
const total = computed(() => workQuery.data.value?.total ?? 0)

const createOpen = ref(false)

watch(
  () => route.query.q,
  (value) => {
    if (str(value) !== keywordDraft.value) {
      keywordDraft.value = str(value)
    }
  },
)

function dueTone(value: string | null | undefined, category: StateCategory): string {
  if (!value) {
    return ''
  }
  if (isItemOverdue({ dueDate: value, stateCategory: category })) {
    return 'is-overdue'
  }
  return ''
}

function onRowClick(row: WorkItemResponse): void {
  openPeek(row.itemKey)
}
</script>

<template>
  <section class="mywork-page">
    <header class="page-head">
      <div class="page-head__main">
        <h1 class="page-title">
          我的工作项
          <span class="count-badge">{{ total }}</span>
        </h1>
        <p class="page-sub">跨项目聚合，只显示分配给你的工作项</p>
      </div>
      <div class="page-head__actions">
        <el-button type="primary" @click="createOpen = true">
          <span class="i-carbon-add mr-1" />新建工作项
        </el-button>
      </div>
    </header>

    <div class="mywork-bar">
      <SegmentedControl
        :model-value="view"
        :options="viewOptions"
        aria-label="我的工作项视图"
        list-data-test="mywork-tabs"
        @change="onViewSegmentChange"
      />

      <el-input
        v-model="keywordDraft"
        placeholder="搜索标题或编号…"
        clearable
        class="mywork-search"
        @input="applyKeyword"
        @clear="updateQuery({ q: undefined, page: undefined })"
      >
        <template #prefix><span class="i-carbon-search text-[13px]" /></template>
      </el-input>

      <el-select
        :model-value="sort"
        class="mywork-sort"
        @change="(value: string) => updateQuery({ sort: value === 'updatedAt,desc' ? undefined : value, page: undefined })"
      >
        <el-option
          v-for="option in SORT_OPTIONS"
          :key="option.value"
          :label="option.label"
          :value="option.value"
        />
      </el-select>

      <div class="mywork-spacer" />
      <span class="mywork-count">共 {{ total }} 项</span>
      <el-button
        text
        aria-label="刷新我的工作项"
        :loading="workQuery.isFetching.value"
        @click="workQuery.refetch()"
      >
        <span class="i-carbon-renew text-[15px]" />
      </el-button>
    </div>

    <div class="mywork-card">
      <el-skeleton v-if="workQuery.isPending.value" :rows="8" animated class="mywork-skeleton" />

      <div v-else-if="workQuery.isError.value" class="mywork-error">
        <el-alert
          type="error"
          show-icon
          :closable="false"
          title="工作项加载失败"
          description="请稍后重试。"
        />
      </div>

      <div v-else-if="rows.length === 0" class="empty">
        <div class="empty__art"><span class="i-carbon-task text-[26px]" /></div>
        <div class="empty__title">没有匹配的工作项</div>
        <div class="empty__desc">当前视图下没有分配给你的工作项。</div>
      </div>

      <template v-else>
        <el-table
          :data="rows"
          row-key="id"
          height="100%"
          class="mywork-table"
          @row-click="onRowClick"
        >
          <el-table-column label="编号" min-width="116">
            <template #default="{ row }">
              <span class="issue-key">{{ row.itemKey }}</span>
            </template>
          </el-table-column>

          <el-table-column label="标题" min-width="340">
            <template #default="{ row }">
              <div class="cell-title">
                <ItemTypeTag :type="row.type" icon-only />
                <span class="cell-title__link">{{ row.title }}</span>
              </div>
            </template>
          </el-table-column>

          <el-table-column label="项目" min-width="176">
            <template #default="{ row }">
              <RouterLink
                class="project-link"
                :to="{ name: 'project-overview', params: { projectKey: row.projectKey } }"
                @click.stop
              >
                {{ row.projectName ?? row.projectKey }}
              </RouterLink>
            </template>
          </el-table-column>

          <el-table-column label="状态" min-width="120">
            <template #default="{ row }">
              <ItemStateTag :name="row.stateName" :category="row.stateCategory" />
            </template>
          </el-table-column>

          <el-table-column label="优先级" min-width="112">
            <template #default="{ row }">
              <ItemPriorityTag :value="row.priority" />
            </template>
          </el-table-column>

          <el-table-column label="负责人" min-width="132">
            <template #default="{ row }">
              <ItemPerson :name="row.assigneeName ?? '未指派'" :avatar-url="row.assigneeAvatarUrl" />
            </template>
          </el-table-column>

          <el-table-column label="截止日期" min-width="128">
            <template #default="{ row }">
              <span class="due" :class="dueTone(row.dueDate, row.stateCategory)">
                {{ formatDateOnly(row.dueDate) }}
              </span>
            </template>
          </el-table-column>
        </el-table>

        <div class="mywork-foot">
          <span class="mywork-foot__info">
            第 {{ (page - 1) * size + 1 }}–{{ Math.min(page * size, total) }} 条，共 {{ total }} 条
          </span>
          <el-pagination
            :current-page="page"
            :page-size="size"
            :page-sizes="[...MY_WORK_PAGE_SIZES]"
            :total="total"
            size="small"
            layout="sizes, prev, pager, next"
            background
            @current-change="(value: number) => updateQuery({ page: value > 1 ? value : undefined })"
            @size-change="onSizeChange"
          />
        </div>
      </template>
    </div>

    <QuickCreateDialog v-model="createOpen" @created="() => workQuery.refetch()" />
  </section>
</template>

<style scoped>
.mywork-page {
  max-width: var(--page-max-list);
  margin-inline: auto;
  /* 固定占满内容区高度：列表条数变化只滚动内部，不改变页面高度 */
  height: 100%;
  min-height: 0;
  display: flex;
  flex-direction: column;
}

.mywork-page > .mywork-card {
  flex: 1;
  display: flex;
  flex-direction: column;
}

.mywork-page > .mywork-card > .mywork-table,
.mywork-page > .mywork-card > .mywork-skeleton,
.mywork-page > .mywork-card > .mywork-error,
.mywork-page > .mywork-card > .empty {
  flex: 1;
  min-height: 0;
}

.mywork-page > .mywork-card > .mywork-table {
  overflow: hidden;
}

.mywork-page > .mywork-card > .mywork-foot {
  margin-top: auto;
}

.mywork-bar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 10px;
  padding: 10px 14px;
  margin-bottom: 12px;
  background: var(--v3-surface);
  border: 1px solid var(--v3-line);
  border-radius: var(--v3-r-card);
  box-shadow: var(--v3-sh-1);
}

.mywork-search {
  width: 220px;
}

.mywork-sort {
  width: 148px;
}

.mywork-spacer {
  flex: 1;
}

.mywork-count {
  font-size: 12px;
  color: var(--n-500);
  font-variant-numeric: tabular-nums;
}

.mywork-card {
  overflow: hidden;
  background: var(--n-0);
  border: 1px solid var(--n-200);
  border-radius: var(--r-lg);
  box-shadow: var(--sh-sm);
}

.mywork-skeleton {
  padding: 20px;
}

.mywork-error {
  margin: 16px;
}

.mywork-table {
  --el-table-border-color: var(--n-200);
  --el-table-header-bg-color: var(--n-25);
  --el-table-row-hover-bg-color: var(--v3-surface-2);
  --el-table-text-color: var(--n-700);
  --el-table-header-text-color: var(--n-500);
  font-size: 13px;
}

.mywork-table :deep(th.el-table__cell) {
  height: 44px;
  padding: 0;
  font-size: 12px;
  font-weight: 600;
  background: var(--v3-surface-2) !important;
}

.mywork-table :deep(td.el-table__cell) {
  height: var(--row-h);
  padding: 0;
}

.mywork-table :deep(.cell) {
  padding: 0 14px;
}

.mywork-table :deep(.el-table__row) {
  cursor: pointer;
}

.issue-key {
  font-family: var(--font-mono);
  font-size: 12px;
  color: var(--v3-ink-3);
}

.cell-title {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
}

.cell-title__link {
  overflow: hidden;
  font-size: 13px;
  font-weight: 500;
  color: var(--v3-ink);
  text-overflow: ellipsis;
  white-space: nowrap;
}

.project-link {
  display: block;
  overflow: hidden;
  font-size: 12px;
  color: var(--n-600);
  text-overflow: ellipsis;
  white-space: nowrap;
}

.project-link:hover {
  color: var(--brand-600);
  text-decoration: none;
}

.due {
  font-size: 12px;
  color: var(--n-600);
  font-variant-numeric: tabular-nums;
}

.due.is-overdue {
  font-weight: 500;
  color: var(--danger-text);
}

.mywork-foot {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 10px 14px;
  background: var(--n-25);
  border-top: 1px solid var(--n-200);
}

.mywork-foot__info,
.mywork-foot__hint {
  font-size: 12px;
  color: var(--n-500);
  font-variant-numeric: tabular-nums;
}

.mywork-foot :deep(.el-pagination) {
  margin-left: auto;
}

.empty {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  min-height: 300px;
  padding: 40px 20px;
  text-align: center;
}

.empty__art {
  display: grid;
  place-items: center;
  width: 58px;
  height: 58px;
  margin-bottom: 12px;
  color: var(--n-400);
  background: var(--n-50);
  border: 1px solid var(--n-200);
  border-radius: 50%;
}

.empty__title {
  font-size: 14px;
  font-weight: 600;
  color: var(--n-800);
}

.empty__desc {
  max-width: 420px;
  margin-top: 5px;
  font-size: 12px;
  color: var(--n-500);
}

@media (max-width: 760px) {
  .mywork-search {
    width: 100%;
  }
}

@media (max-height: 800px) {
  .mywork-bar {
    padding: 8px 12px;
  }

  .mywork-table :deep(td.el-table__cell) {
    height: 38px;
  }
}
</style>
