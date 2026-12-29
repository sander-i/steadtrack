<script setup lang="ts">
import { computed, ref } from 'vue'
import { useRouter } from 'vue-router'
import { useMutation, useQuery, useQueryClient } from '@tanstack/vue-query'
import {
  fetchUnreadCount,
  listNotifications,
  markRead,
  type NotificationRecord,
} from '@/api/notifications'
import { notificationKeys } from '@/api/queryKeys'
import { invalidateNotifications } from '@/api/invalidation'
import {
  formatFullDateTime,
  formatRelativeTime,
  notificationActionLabel,
  resolveNotificationVisual,
  unreadBadgeText,
} from '@/features/notification/notificationFormat'

/**
 * 顶栏铃铛（M3 / 设计 §5.3 + v3.0 视觉语义对齐）。
 *
 * - 未读数 60 秒轮询（页面不可见时 TanStack Query 自动暂停）；
 * - 下拉面板打开时才拉最近 5 条，避免常驻请求；
 * - 单条点击先标记已读再跳转；沿用 notificationFormat 语义图标与标题去重逻辑。
 */
const router = useRouter()
const queryClient = useQueryClient()
const panelOpen = ref(false)

const unreadQuery = useQuery({
  queryKey: notificationKeys.unreadCount(),
  queryFn: fetchUnreadCount,
  refetchInterval: 60_000,
})

const unread = computed(() => unreadQuery.data.value?.unread ?? 0)
const badge = computed(() => unreadBadgeText(unread.value))

const recentQuery = useQuery({
  queryKey: notificationKeys.list({ status: 'all', page: 1, size: 5 }),
  queryFn: () => listNotifications({ status: 'all', page: 1, size: 5 }),
  enabled: computed(() => panelOpen.value),
})

const recent = computed(() =>
  (recentQuery.data.value?.list ?? []).map((record) => ({
    record,
    title: notificationActionLabel(record.title, record.actorName, record.type),
    visual: resolveNotificationVisual({
      type: record.type,
      title: record.title,
      body: record.body,
    }),
    relativeTime: formatRelativeTime(record.createdAt),
    fullTime: formatFullDateTime(record.createdAt),
  })),
)

const readMutation = useMutation({
  mutationFn: (id: string) => markRead(id),
  onSuccess: () => invalidateNotifications(queryClient),
})

function openNotification(notification: NotificationRecord): void {
  panelOpen.value = false
  if (!notification.read) {
    readMutation.mutate(notification.id)
  }
  void router.push(notification.link)
}

function goAll(): void {
  panelOpen.value = false
  void router.push({ name: 'notifications' })
}
</script>

<template>
  <el-popover
    v-model:visible="panelOpen"
    placement="bottom-end"
    :width="372"
    trigger="click"
    popper-class="notification-popover"
  >
    <template #reference>
      <button class="icon-btn icon-btn--top bell-btn" type="button" title="通知" aria-label="通知">
        <span class="i-carbon-notification text-[17px]" />
        <span v-if="badge" class="notification-badge" data-test="unread-badge">{{ badge }}</span>
      </button>
    </template>

    <div class="notif-panel">
      <div class="notif-panel__head">
        <b>通知</b>
        <span v-if="unread > 0" class="notif-panel__count">{{ unread }} 条未读</span>
      </div>

      <el-skeleton v-if="recentQuery.isPending.value" :rows="3" animated class="notif-panel__body" />

      <div v-else-if="recent.length === 0" class="notif-panel__empty">暂无通知</div>

      <ul v-else class="notif-panel__list">
        <li
          v-for="item in recent"
          :key="item.record.id"
          class="notif-item"
          :class="{ 'is-unread': !item.record.read }"
          @click="openNotification(item.record)"
        >
          <span
            class="notif-item__avatar"
            :class="`is-${item.visual.tone}`"
            aria-hidden="true"
          >
            <span :class="item.visual.icon" />
          </span>
          <span class="notif-item__main">
            <span class="notif-item__top">
              <span class="notif-item__title">{{ item.title }}</span>
              <span
                v-if="item.visual.statusBadge"
                class="notif-item__badge"
                :class="`is-${item.visual.statusBadge.tone}`"
              >
                {{ item.visual.statusBadge.label }}
              </span>
            </span>
            <time
              class="notif-item__time"
              :datetime="item.record.createdAt"
              :title="item.fullTime"
            >
              {{ item.relativeTime }}
            </time>
          </span>
          <span v-if="!item.record.read" class="notif-item__dot" />
        </li>
      </ul>

      <div class="notif-panel__foot">
        <el-button text size="small" @click="goAll">查看全部</el-button>
      </div>
    </div>
  </el-popover>
</template>

<style scoped>
/* 复用全局 .icon-btn.icon-btn--top（34px × 34px） */

.notification-badge {
  position: absolute;
  top: 2px;
  right: 2px;
  min-width: 16px;
  height: 16px;
  padding: 0 4px;
  font-size: 11px;
  font-weight: 600;
  line-height: 16px;
  color: #fff;
  text-align: center;
  background: var(--danger);
  border-radius: var(--r-full);
  box-shadow: 0 0 0 2px var(--v3-surface);
  font-variant-numeric: tabular-nums;
}

.notif-panel {
  margin: -12px;
}

.notif-panel__head {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 11px 14px;
  font-size: 13px;
  color: var(--v3-ink);
  border-bottom: 1px solid var(--v3-line);
}

.notif-panel__count {
  margin-left: auto;
  font-size: 12px;
  font-weight: 500;
  color: var(--v3-ink-3);
}

.notif-panel__body {
  padding: 12px 14px;
}

.notif-panel__empty {
  padding: 28px 14px;
  font-size: 13px;
  color: var(--v3-ink-3);
  text-align: center;
}

.notif-panel__list {
  max-height: 340px;
  overflow-y: auto;
  margin: 0;
  padding: 4px 0;
  list-style: none;
}

.notif-item {
  display: flex;
  align-items: flex-start;
  gap: 10px;
  padding: 10px 14px;
  cursor: pointer;
  transition: background 0.15s var(--ease);
}

.notif-item:hover {
  background: var(--v3-surface-2);
}

.notif-item__avatar {
  flex: none;
  width: 28px;
  height: 28px;
  margin-top: 1px;
  display: grid;
  place-items: center;
  border-radius: 50%;
  font-size: 14px;
  background: rgba(var(--v3-rgb), 0.06);
  color: var(--v3-ink-2);
}

.notif-item__avatar.is-ok {
  background: var(--v3-ok-soft);
  color: var(--v3-ok);
}

.notif-item__avatar.is-warn {
  background: var(--v3-warn-soft);
  color: var(--v3-warn);
}

.notif-item__avatar.is-err {
  background: var(--v3-err-soft);
  color: var(--v3-err);
}

.notif-item__avatar.is-info {
  background: var(--v3-info-soft);
  color: var(--v3-info);
}

.notif-item__avatar.is-brand {
  background: var(--v3-brand-soft);
  color: var(--v3-brand-ink);
}

.notif-item__avatar.is-neutral {
  background: rgba(var(--v3-rgb), 0.06);
  color: var(--v3-ink-3);
}

.notif-item__main {
  min-width: 0;
  flex: 1;
  display: flex;
  flex-direction: column;
  gap: 3px;
}

.notif-item__top {
  display: flex;
  align-items: flex-start;
  gap: 6px;
}

.notif-item__title {
  min-width: 0;
  flex: 1;
  font-size: 12px;
  line-height: 18px;
  color: var(--v3-ink-2);
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
  overflow: hidden;
}

.notif-item.is-unread .notif-item__title {
  font-weight: 600;
  color: var(--v3-ink);
}

.notif-item__badge {
  flex: none;
  display: inline-flex;
  align-items: center;
  height: 18px;
  padding: 0 6px;
  border-radius: var(--r-full);
  font-size: 11px;
  font-weight: 600;
}

.notif-item__badge.is-ok {
  background: var(--v3-ok-soft);
  color: var(--v3-ok);
}

.notif-item__badge.is-warn {
  background: var(--v3-warn-soft);
  color: var(--v3-warn);
}

.notif-item__badge.is-err {
  background: var(--v3-err-soft);
  color: var(--v3-err);
}

.notif-item__badge.is-info {
  background: var(--v3-info-soft);
  color: var(--v3-info);
}

.notif-item__badge.is-brand {
  background: var(--v3-brand-soft);
  color: var(--v3-brand-ink);
}

.notif-item__time {
  font-size: 11px;
  color: var(--v3-ink-3);
  font-variant-numeric: tabular-nums;
}

.notif-item__dot {
  flex: none;
  width: 7px;
  height: 7px;
  margin-top: 6px;
  background: var(--v3-brand);
  border-radius: 50%;
}

.notif-panel__foot {
  display: flex;
  justify-content: center;
  padding: 6px;
  border-top: 1px solid var(--v3-line);
}
</style>
