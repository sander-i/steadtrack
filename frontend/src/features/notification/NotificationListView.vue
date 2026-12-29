<script setup lang="ts">
import { computed, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { keepPreviousData, useMutation, useQuery, useQueryClient } from '@tanstack/vue-query'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  deleteNotification,
  fetchUnreadCount,
  listNotifications,
  markAllRead,
  markRead,
  type NotificationQuery,
  type NotificationRecord,
} from '@/api/notifications'
import { listProjects } from '@/api/projects'
import { notificationKeys, qk } from '@/api/queryKeys'
import { invalidateNotifications } from '@/api/invalidation'
import SegmentedControl, { type SegmentOption } from '@/components/ui/SegmentedControl.vue'
import {
  NOTIFICATION_TYPE_OPTIONS,
  formatFullDateTime,
  formatRelativeTime,
  notificationActionLabel,
  notificationDisplayMeta,
  notificationReadableSummary,
  resolveNotificationVisual,
  type NotificationMetaTag,
  type NotificationVisual,
  type ReadableSummary,
} from '@/features/notification/notificationFormat'
import {
  NOTIFICATION_PAGE_SIZES,
  isNotificationType,
  parseNotificationListQuery,
  serializeNotificationListQuery,
  type NotificationListState,
} from '@/features/notification/notificationListQuery'
import { usePeek } from '@/features/workitem/usePeek'

/**
 * 收件箱与通知列表页（v3.0 扁平化重构）。
 *
 * - 视图切换：SegmentedControl（全部 / 未读 / AI 自动化 / @我 / 指派给我）；
 * - 筛选控件统一 34px，URL query（status / project / type / page / size）保持唯一事实来源；
 * - 通知行按「今天 / 昨天 / 更早」轻量化分组贴顶，按事件细粒度语义区分颜色与图标，
 *   对异常堆栈提取可读摘要、自动去重标题与底部标签冗余。
 */
const router = useRouter()
const route = useRoute()
const queryClient = useQueryClient()
const { openPeek } = usePeek()

const filter = computed(() => parseNotificationListQuery(route.query))

/** 每页条数：URL 显式指定时以 URL 为准；列表固定高度内滚。 */
const pageSize = computed(() => filter.value.size)

/** 合并 patch 写回 URL；未显式传 page 时回到第 1 页。 */
function updateFilter(patch: Partial<NotificationListState>): void {
  const next: NotificationListState = { ...filter.value, ...patch }
  if (!('page' in patch)) {
    next.page = 1
  }
  next.project = next.project.trim()
  next.types = [...new Set(next.types)]
  void router.replace({ query: serializeNotificationListQuery(next) })
}

function onProjectChange(value: unknown): void {
  updateFilter({ project: typeof value === 'string' ? value : '' })
}

function onTypesChange(value: unknown): void {
  const next = Array.isArray(value) ? value.filter(isNotificationType) : []
  updateFilter({ types: next })
}

function onPageChange(value: number): void {
  if (value !== filter.value.page) {
    updateFilter({ page: value })
  }
}

/** 页大小变化回到第 1 页，避免停留在越界页。 */
function onSizeChange(value: number): void {
  if (value !== filter.value.size) {
    updateFilter({ size: value })
  }
}

function resetFilters(): void {
  updateFilter({ status: 'all', project: '', types: [] })
}

const query = computed<NotificationQuery>(() => ({
  status: filter.value.status,
  project: filter.value.project || undefined,
  type: filter.value.types.length > 0 ? filter.value.types.join(',') : undefined,
  page: filter.value.page,
  size: pageSize.value,
}))

const listQuery = useQuery({
  queryKey: computed(() => notificationKeys.list(query.value)),
  queryFn: () => listNotifications(query.value),
  placeholderData: keepPreviousData,
})

/** 未读总数：与顶栏铃铛同源，用于页头徽标与「未读」Tab 角标。 */
const unreadQuery = useQuery({
  queryKey: notificationKeys.unreadCount(),
  queryFn: fetchUnreadCount,
})
const unreadTotal = computed(() => unreadQuery.data.value?.unread ?? 0)

const items = computed<NotificationRecord[]>(() => listQuery.data.value?.list ?? [])
const total = computed(() => listQuery.data.value?.total ?? 0)
const isInitialLoading = computed(() => listQuery.isPending.value)
const isEmpty = computed(
  () => !isInitialLoading.value && !listQuery.isError.value && items.value.length === 0,
)
const showError = computed(
  () => !isInitialLoading.value && listQuery.isError.value && items.value.length === 0,
)

const hasExtraFilter = computed(
  () => Boolean(filter.value.project) || filter.value.types.length > 0 || filter.value.status === 'unread',
)

const rangeStart = computed(() =>
  total.value === 0 ? 0 : (filter.value.page - 1) * pageSize.value + 1,
)
const rangeEnd = computed(() => Math.min(filter.value.page * pageSize.value, total.value))

/** 收件箱视图：全部 / 未读 / AI 自动化 / @我 / 指派给我。 */
type InboxTab = 'all' | 'unread' | 'ai' | 'mention' | 'assigned'

const tabOptions = computed<ReadonlyArray<SegmentOption>>(() => [
  { value: 'all', label: '全部', dataTest: 'inbox-tab-all' },
  {
    value: 'unread',
    label: '未读',
    badge: unreadTotal.value > 0 ? (unreadTotal.value > 99 ? '99+' : unreadTotal.value) : null,
    badgeTone: 'warn',
    dataTest: 'inbox-tab-unread',
  },
  { value: 'ai', label: 'AI 自动化', dataTest: 'inbox-tab-ai' },
  { value: 'mention', label: '@我', dataTest: 'inbox-tab-mention' },
  { value: 'assigned', label: '指派给我', dataTest: 'inbox-tab-assigned' },
])

const activeTab = computed<InboxTab>(() => {
  if (filter.value.status === 'unread') {
    return 'unread'
  }
  if (filter.value.types.length === 1 && filter.value.types[0] === 'AI_AUTOMATION') {
    return 'ai'
  }
  if (filter.value.types.length === 1 && filter.value.types[0] === 'MENTIONED') {
    return 'mention'
  }
  if (filter.value.types.length === 1 && filter.value.types[0] === 'ASSIGNED') {
    return 'assigned'
  }
  return 'all'
})

function onTabChange(value: string): void {
  const tab = value as InboxTab
  if (tab === 'all') {
    updateFilter({ status: 'all', types: [] })
  } else if (tab === 'unread') {
    updateFilter({ status: 'unread', types: [] })
  } else if (tab === 'ai') {
    updateFilter({ status: 'all', types: ['AI_AUTOMATION'] })
  } else if (tab === 'mention') {
    updateFilter({ status: 'all', types: ['MENTIONED'] })
  } else {
    updateFilter({ status: 'all', types: ['ASSIGNED'] })
  }
}

interface NotificationViewRow {
  record: NotificationRecord
  title: string
  visual: NotificationVisual
  summary: ReadableSummary
  meta: NotificationMetaTag[]
  relativeTime: string
  fullTime: string
  group: string
  showGroup: boolean
}

const todayKey = computed(() =>
  new Intl.DateTimeFormat('en-CA', { timeZone: 'Asia/Shanghai' }).format(new Date()),
)
const yesterdayKey = computed(() =>
  new Intl.DateTimeFormat('en-CA', { timeZone: 'Asia/Shanghai' }).format(
    new Date(Date.now() - 86_400_000),
  ),
)

function dateKey(value: string): string {
  const parsed = new Date(value)
  if (Number.isNaN(parsed.getTime())) {
    return ''
  }
  return new Intl.DateTimeFormat('en-CA', { timeZone: 'Asia/Shanghai' }).format(parsed)
}

function resolveGroupLabel(createdAt: string): string {
  const key = dateKey(createdAt)
  if (key === todayKey.value) {
    return '今天'
  }
  if (key === yesterdayKey.value) {
    return '昨天'
  }
  return '更早'
}

const viewRows = computed<NotificationViewRow[]>(() => {
  const list = items.value
  return list.map((record, index) => {
    const title = notificationActionLabel(record.title, record.actorName, record.type)
    const visual = resolveNotificationVisual({
      type: record.type,
      title: record.title,
      body: record.body,
    })
    const summary = notificationReadableSummary(record.body)
    const meta = notificationDisplayMeta(record, title, Boolean(visual.statusBadge))
    const group = resolveGroupLabel(record.createdAt)
    const prevGroup = index > 0 ? resolveGroupLabel(list[index - 1]?.createdAt ?? '') : ''
    return {
      record,
      title,
      visual,
      summary,
      meta,
      relativeTime: formatRelativeTime(record.createdAt),
      fullTime: formatFullDateTime(record.createdAt),
      group,
      showGroup: index === 0 || group !== prevGroup,
    }
  })
})

const todayCount = computed(() => viewRows.value.filter((row) => row.group === '今天').length)

// 项目下拉复用项目列表缓存（与侧栏切换器同源）。
const { data: projectPage } = useQuery({
  queryKey: qk.projects({ page: 1, size: 100 }),
  queryFn: () => listProjects({ page: 1, size: 100 }),
})
const projects = computed(() => projectPage.value?.list ?? [])

// 数据变化后收敛越界页码（删除 / 筛选可能让当前页超出范围）。
watch(listQuery.data, (data) => {
  if (!data) {
    return
  }
  const maxPage = Math.max(1, Math.ceil(data.total / data.size))
  if (filter.value.page > maxPage) {
    updateFilter({ page: maxPage })
  }
})

const readMutation = useMutation({
  mutationFn: (id: string) => markRead(id),
  onSuccess: () => invalidateNotifications(queryClient),
})

const deleteMutation = useMutation({
  mutationFn: (id: string) => deleteNotification(id),
  onSuccess: () => {
    invalidateNotifications(queryClient)
    ElMessage.success('通知已删除')
  },
})

const readAllMutation = useMutation({
  mutationFn: () => markAllRead(filter.value.project || undefined),
  onSuccess: (result) => {
    invalidateNotifications(queryClient)
    ElMessage.success(result.updated > 0 ? `已将 ${result.updated} 条通知标为已读` : '没有未读通知')
  },
})

function openNotification(notification: NotificationRecord): void {
  if (!notification.read) {
    readMutation.mutate(notification.id)
  }
  if (notification.itemKey) {
    openPeek(notification.itemKey)
    return
  }
  void router.push(notification.link)
}

function markOne(notification: NotificationRecord): void {
  if (!notification.read) {
    readMutation.mutate(notification.id)
  }
}

async function confirmDelete(notification: NotificationRecord): Promise<void> {
  try {
    await ElMessageBox.confirm('删除后不可恢复，确定删除该通知？', '删除通知？', {
      type: 'warning',
      confirmButtonText: '删除',
      cancelButtonText: '取消',
    })
  } catch {
    return
  }
  deleteMutation.mutate(notification.id)
}

function markAll(): void {
  readAllMutation.mutate()
}
</script>

<template>
  <section class="inbox-page">
    <header class="page-head">
      <div class="page-head__main">
        <h1 class="page-title">
          收件箱
          <span class="count-badge" :class="{ 'is-unread-pill': unreadTotal > 0 }">
            {{ unreadTotal > 0 ? `${unreadTotal} 未读` : total }}
          </span>
        </h1>
        <p class="page-sub">
          指派、状态变更、AI 自动化、评论与 @提醒 都会汇总到这里
          <template v-if="todayCount > 0"> · 本页今日 {{ todayCount }} 条</template>
          <template v-if="unreadTotal > 0"> · 共 {{ unreadTotal }} 条未读</template>
        </p>
      </div>
      <div class="page-head__actions">
        <el-button
          :type="unreadTotal > 0 ? 'primary' : 'default'"
          :loading="readAllMutation.isPending.value"
          :disabled="total === 0"
          :title="unreadTotal > 0 ? `将 ${unreadTotal} 条未读全部标为已读` : '当前没有未读通知'"
          @click="markAll"
        >
          全部已读
        </el-button>
      </div>
    </header>

    <div class="v3-surface-card inbox-surface">
      <div class="inbox-toolbar">
        <SegmentedControl
          :model-value="activeTab"
          :options="tabOptions"
          aria-label="收件箱视图筛选"
          list-data-test="inbox-tabs"
          @change="onTabChange"
        />

        <div class="inbox-toolbar__filters">
          <el-select
            :model-value="filter.project"
            filterable
            clearable
            placeholder="全部项目"
            no-match-text="无匹配项"
            class="inbox-toolbar__project"
            @change="onProjectChange"
          >
            <el-option
              v-for="entry in projects"
              :key="entry.key"
              :label="entry.name"
              :value="entry.key"
            />
          </el-select>

          <el-select
            :model-value="filter.types"
            multiple
            collapse-tags
            collapse-tags-tooltip
            filterable
            clearable
            placeholder="全部类型"
            no-match-text="无匹配项"
            class="inbox-toolbar__type"
            @change="onTypesChange"
          >
            <el-option
              v-for="option in NOTIFICATION_TYPE_OPTIONS"
              :key="option.value"
              :label="option.label"
              :value="option.value"
            />
          </el-select>

          <button
            v-if="hasExtraFilter"
            type="button"
            class="v3-btn is-ghost is-sm"
            data-test="inbox-reset-filters"
            @click="resetFilters"
          >
            重置
          </button>
        </div>
      </div>

      <el-skeleton v-if="isInitialLoading" :rows="5" animated class="inbox-skeleton" />

      <div v-else-if="showError" class="inbox-error" data-test="inbox-error">
        <el-alert
          type="error"
          show-icon
          :closable="false"
          title="通知列表加载失败"
          description="网络或服务暂时不可用，请重试。"
        />
        <el-button size="small" class="mt-3" data-test="inbox-retry" @click="listQuery.refetch()">
          重新加载
        </el-button>
      </div>

      <div v-else-if="isEmpty" class="inbox-empty">
        <el-empty description="收件箱是空的" :image-size="92" />
      </div>

      <ul v-else class="notif-list">
        <template v-for="row in viewRows" :key="row.record.id">
          <li v-if="row.showGroup" class="notif-group__label">
            {{ row.group }}
          </li>
          <li
            class="notif-row"
            :class="{ 'is-unread': !row.record.read }"
            data-test="notification-row"
          >
            <span class="notif-row__bar" aria-hidden="true" />
            <span
              class="notif-row__avatar"
              :class="`is-${row.visual.tone}`"
              aria-hidden="true"
            >
              <span :class="row.visual.icon" />
            </span>

            <div class="notif-row__main" @click="openNotification(row.record)">
              <div class="notif-row__head">
                <span class="notif-row__title">{{ row.title }}</span>
                <span
                  v-if="row.visual.statusBadge"
                  class="notif-status-badge"
                  :class="`is-${row.visual.statusBadge.tone}`"
                >
                  {{ row.visual.statusBadge.label }}
                </span>
                <span
                  v-if="!row.record.read"
                  class="notif-row__dot"
                  aria-label="未读"
                />
                <time
                  class="notif-row__time"
                  :datetime="row.record.createdAt"
                  :title="row.fullTime"
                >
                  {{ row.relativeTime }}
                </time>
              </div>

              <p v-if="row.summary.text" class="notif-row__body">
                <span v-if="row.summary.isErrorDetail" class="notif-error-pill">
                  <span class="i-carbon-warning-filled" aria-hidden="true" />
                  异常详情
                </span>
                <span>{{ row.summary.text }}</span>
              </p>

              <div v-if="row.meta.length > 0" class="notif-row__meta">
                <span
                  v-for="(tag, idx) in row.meta"
                  :key="`${tag.kind}-${idx}`"
                  class="notif-meta-tag"
                  :class="`is-${tag.kind}`"
                >
                  {{ tag.label }}
                </span>
              </div>
            </div>

            <div class="notif-row__actions">
              <button
                v-if="!row.record.read"
                type="button"
                class="v3-btn is-ghost is-sm"
                title="标记已读"
                @click.stop="markOne(row.record)"
              >
                <span class="i-carbon-checkmark text-[13px]" aria-hidden="true" />
                <span>已读</span>
              </button>
              <button
                type="button"
                class="v3-btn is-ghost is-sm notif-action-del"
                title="删除通知"
                @click.stop="confirmDelete(row.record)"
              >
                <span class="i-carbon-trash-can text-[13px]" aria-hidden="true" />
                <span>删除</span>
              </button>
            </div>
          </li>
        </template>
      </ul>

      <div v-if="!isInitialLoading && !isEmpty && !showError" class="notif-foot">
        <span class="notif-foot__info">
          第 {{ rangeStart }}–{{ rangeEnd }} 条，共 {{ total }} 条
        </span>
        <el-pagination
          :current-page="filter.page"
          :page-size="pageSize"
          size="small"
          background
          layout="sizes, prev, pager, next"
          :total="total"
          :page-sizes="[...NOTIFICATION_PAGE_SIZES]"
          @current-change="onPageChange"
          @size-change="onSizeChange"
        />
      </div>
    </div>
  </section>
</template>

<style scoped>
.inbox-page {
  max-width: var(--page-max);
  margin-inline: auto;
  height: 100%;
  min-height: 0;
  display: flex;
  flex-direction: column;
}

.inbox-page > .page-head {
  flex: none;
}

.count-badge.is-unread-pill {
  background: var(--v3-brand-soft);
  color: var(--v3-brand-ink);
}

.inbox-surface {
  flex: 1;
  min-height: 0;
  display: flex;
  flex-direction: column;
  overflow: hidden;
}

.inbox-toolbar {
  flex: none;
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 14px 18px;
  border-bottom: 1px solid var(--v3-line);
}

.inbox-toolbar__filters {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  margin-left: auto;
}

.inbox-toolbar__project {
  width: 176px;
}

.inbox-toolbar__type {
  width: 220px;
}

.inbox-skeleton {
  padding: 20px 18px;
}

.inbox-error {
  padding: 20px 18px;
}

.inbox-empty {
  flex: 1;
  display: grid;
  place-items: center;
  padding: 36px 18px;
}

.notif-list {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  margin: 0;
  padding: 0 0 6px;
  list-style: none;
}

.notif-group__label {
  position: sticky;
  top: 0;
  z-index: 2;
  padding: 8px 18px;
  font-size: 12px;
  font-weight: 600;
  color: var(--v3-ink-3);
  background: var(--v3-topbar);
  backdrop-filter: blur(8px);
  border-bottom: 1px solid var(--v3-line);
}

.notif-row {
  position: relative;
  display: flex;
  align-items: flex-start;
  gap: 12px;
  padding: 13px 18px 13px 12px;
  border-bottom: 1px solid var(--v3-line);
  transition: background 0.15s var(--ease);
}

.notif-row:last-child {
  border-bottom: 0;
}

.notif-row:hover {
  background: var(--v3-surface-2);
}

.notif-row__bar {
  flex: none;
  width: 3px;
  align-self: stretch;
  border-radius: var(--r-full);
  background: transparent;
}

.notif-row.is-unread .notif-row__bar {
  background: var(--v3-brand);
}

.notif-row__avatar {
  flex: none;
  width: 34px;
  height: 34px;
  margin-top: 1px;
  display: grid;
  place-items: center;
  border-radius: 50%;
  font-size: 16px;
  background: rgba(var(--v3-rgb), 0.06);
  color: var(--v3-ink-2);
}

.notif-row__avatar.is-ok {
  background: var(--v3-ok-soft);
  color: var(--v3-ok);
}

.notif-row__avatar.is-warn {
  background: var(--v3-warn-soft);
  color: var(--v3-warn);
}

.notif-row__avatar.is-err {
  background: var(--v3-err-soft);
  color: var(--v3-err);
}

.notif-row__avatar.is-info {
  background: var(--v3-info-soft);
  color: var(--v3-info);
}

.notif-row__avatar.is-brand {
  background: var(--v3-brand-soft);
  color: var(--v3-brand-ink);
}

.notif-row__avatar.is-neutral {
  background: rgba(var(--v3-rgb), 0.06);
  color: var(--v3-ink-3);
}

.notif-row__main {
  min-width: 0;
  flex: 1;
  cursor: pointer;
}

.notif-row__head {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
}

.notif-row__title {
  min-width: 0;
  overflow: hidden;
  font-size: 13px;
  line-height: 20px;
  font-weight: 500;
  color: var(--v3-ink-2);
  text-overflow: ellipsis;
  white-space: nowrap;
}

.notif-row.is-unread .notif-row__title {
  font-weight: 600;
  color: var(--v3-ink);
}

.notif-status-badge {
  flex: none;
  display: inline-flex;
  align-items: center;
  height: 20px;
  padding: 0 7px;
  border-radius: var(--r-full);
  font-size: 11px;
  font-weight: 600;
  line-height: 1;
}

.notif-status-badge.is-ok {
  background: var(--v3-ok-soft);
  color: var(--v3-ok);
}

.notif-status-badge.is-warn {
  background: var(--v3-warn-soft);
  color: var(--v3-warn);
}

.notif-status-badge.is-err {
  background: var(--v3-err-soft);
  color: var(--v3-err);
}

.notif-status-badge.is-info {
  background: var(--v3-info-soft);
  color: var(--v3-info);
}

.notif-status-badge.is-brand {
  background: var(--v3-brand-soft);
  color: var(--v3-brand-ink);
}

.notif-row__dot {
  flex: none;
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: var(--v3-brand);
}

.notif-row__time {
  flex: none;
  margin-left: auto;
  padding-left: 8px;
  font-size: 12px;
  color: var(--v3-ink-3);
  white-space: nowrap;
  font-variant-numeric: tabular-nums;
}

.notif-row__body {
  display: -webkit-box;
  margin: 4px 0 0;
  overflow: hidden;
  font-size: 12px;
  line-height: 19px;
  color: var(--v3-ink-3);
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
}

.notif-error-pill {
  display: inline-flex;
  align-items: center;
  gap: 3px;
  height: 18px;
  margin-right: 6px;
  padding: 0 6px;
  border-radius: var(--r-xs);
  background: var(--v3-err-soft);
  color: var(--v3-err);
  font-size: 11px;
  font-weight: 600;
  vertical-align: -1px;
}

.notif-row__meta {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
  margin-top: 6px;
}

.notif-meta-tag {
  display: inline-flex;
  align-items: center;
  height: 20px;
  padding: 0 7px;
  border-radius: var(--r-full);
  font-size: 11px;
  color: var(--v3-ink-3);
  background: rgba(var(--v3-rgb), 0.05);
}

.notif-meta-tag.is-item,
.notif-meta-tag.is-project {
  font-family: var(--font-mono);
  border-radius: var(--r-xs);
  background: var(--v3-surface-2);
  border: 1px solid var(--v3-line);
  color: var(--v3-ink-2);
}

.notif-row__actions {
  flex: none;
  display: flex;
  align-items: center;
  gap: 4px;
  align-self: center;
  opacity: 0;
  pointer-events: none;
  transition: opacity 0.15s var(--ease);
}

.notif-row:hover .notif-row__actions,
.notif-row:focus-within .notif-row__actions {
  opacity: 1;
  pointer-events: auto;
}

.notif-action-del:hover {
  color: var(--v3-err);
  background: var(--v3-err-soft);
}

.notif-foot {
  flex: none;
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 12px 18px;
  background: var(--v3-surface-2);
  border-top: 1px solid var(--v3-line);
}

.notif-foot__info {
  font-size: 12px;
  color: var(--v3-ink-3);
  font-variant-numeric: tabular-nums;
}

@media (hover: none), (max-width: 760px) {
  .notif-row__actions {
    opacity: 1;
    pointer-events: auto;
  }

  .inbox-toolbar {
    padding: 12px 14px;
  }

  .inbox-toolbar__filters {
    width: 100%;
    margin-left: 0;
  }

  .inbox-toolbar__project,
  .inbox-toolbar__type {
    flex: 1 1 150px;
    width: auto;
  }

  .notif-row {
    flex-wrap: wrap;
    padding: 12px 14px 12px 10px;
  }

  .notif-row__actions {
    width: 100%;
    justify-content: flex-end;
    padding-left: 46px;
  }
}

@media (max-height: 800px) {
  .notif-row {
    padding-top: 10px;
    padding-bottom: 10px;
  }
}
</style>
