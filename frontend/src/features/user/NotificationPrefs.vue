<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { useMutation, useQuery, useQueryClient } from '@tanstack/vue-query'
import { ElMessage } from 'element-plus'
import { fetchPreferences, updateExtraPreferences } from '@/api/preferences'
import {
  DEFAULT_EMAIL_NOTIFICATION_PREFS,
  DEFAULT_NOTIFICATION_PREFS,
  buildCombinedNotificationExtra,
  normalizeEmailNotificationPrefs,
  normalizeNotificationPrefs,
  type EmailNotificationPrefs,
  type EmailNotificationType,
  type NotificationPrefs,
} from '@/api/notificationPrefs'
import { qk } from '@/api/queryKeys'

/**
 * 通知偏好（M3 / 设计 §4.7、§5.6，STEADTRACK-1 增补邮件通知独立开关）。
 *
 * 站内偏好存于 `user_preference.extra.notifications`，
 * 邮件偏好存于 `user_preference.extra.emailNotifications`，
 * 复用 `GET/PUT /me/preferences`。保存时只合并提交这两个键，避免覆盖其它扩展偏好。
 * 站内 `MENTIONED` 恒为开（UI 禁用且不可关闭）；邮件通道允许用户独立关闭总开关或任意类型。
 */
type ToggleKey = Exclude<keyof NotificationPrefs, 'MENTIONED'>

interface SwitchRow {
  key: EmailNotificationType
  label: string
  description: string
  inAppLocked?: boolean
}

const SWITCH_ROWS: readonly SwitchRow[] = [
  { key: 'ASSIGNED', label: '被指派给我', description: '工作项指派给我时通知' },
  { key: 'STATE_CHANGED', label: '状态变更', description: '我负责或报告的工作项状态变化时通知' },
  { key: 'COMMENTED', label: '新评论', description: '我负责或报告的工作项有新评论时通知' },
  { key: 'MENTIONED', label: '@提醒我', description: '站内 @ 提醒不可关闭，邮件可按需关闭', inAppLocked: true },
  { key: 'RESTORED', label: '工作项恢复', description: '我负责或报告的工作项被恢复时通知' },
  { key: 'VERIFICATION', label: 'BUG 验收结果', description: '我修复的 BUG 通过或不通过验收时通知' },
]

const queryClient = useQueryClient()

const prefsQuery = useQuery({
  queryKey: qk.preferences(),
  queryFn: fetchPreferences,
})

const form = ref<NotificationPrefs>({ ...DEFAULT_NOTIFICATION_PREFS })
const emailForm = ref<EmailNotificationPrefs>({ ...DEFAULT_EMAIL_NOTIFICATION_PREFS })

function applyServerExtra(extra: unknown): void {
  const record =
    typeof extra === 'object' && extra !== null ? (extra as Record<string, unknown>) : {}
  form.value = normalizeNotificationPrefs(record.notifications)
  emailForm.value = normalizeEmailNotificationPrefs(record.emailNotifications)
}

watch(
  prefsQuery.data,
  (data) => applyServerExtra(data?.extra),
  { immediate: true },
)

interface SavePayload {
  inApp: NotificationPrefs
  email: EmailNotificationPrefs
}

const saveMutation = useMutation({
  mutationFn: (payload: SavePayload) =>
    updateExtraPreferences(buildCombinedNotificationExtra(payload.inApp, payload.email)),
  onSuccess: (data) => {
    ElMessage.success('通知偏好已保存')
    // 服务端可能回填 extra；以响应为准刷新缓存，失败则保持本地值。
    void queryClient.invalidateQueries({ queryKey: qk.preferences() })
    if (data?.extra) {
      applyServerExtra(data.extra)
    }
  },
})

const saving = computed(() => saveMutation.isPending.value)

function save(): void {
  if (saving.value) {
    return
  }
  // 站内 MENTIONED 恒 true；邮件偏好按用户实际选择提交。
  saveMutation.mutate({
    inApp: { ...form.value, MENTIONED: true },
    email: { ...emailForm.value },
  })
}
</script>

<template>
  <el-card shadow="never" class="notif-prefs">
    <template #header>
      <div class="notif-prefs__head">
        <b>通知设置</b>
        <span class="notif-prefs__hint">站内与邮件可分别开关；站内 @ 提醒始终开启</span>
      </div>
    </template>

    <el-skeleton v-if="prefsQuery.isPending.value" :rows="5" animated />

    <div v-else class="notif-prefs__body">
      <div class="notif-prefs__master">
        <div class="notif-prefs__meta">
          <span class="notif-prefs__label">邮件通知总开关</span>
          <span class="notif-prefs__desc">
            {{ emailForm.enabled ? '开启后将按下方类型同步投递至个人邮箱' : '已关闭全部邮件投递，站内通知不受影响' }}
          </span>
        </div>
        <el-switch
          v-model="emailForm.enabled"
          data-test="email-switch-enabled"
        />
      </div>

      <div class="notif-prefs__cols">
        <span class="notif-prefs__col-title">通知类型</span>
        <span class="notif-prefs__col-channel">站内</span>
        <span class="notif-prefs__col-channel">邮件</span>
      </div>

      <div class="notif-prefs__rows">
        <div v-for="row in SWITCH_ROWS" :key="row.key" class="notif-prefs__row">
          <div class="notif-prefs__meta">
            <span class="notif-prefs__label">{{ row.label }}</span>
            <span class="notif-prefs__desc">{{ row.description }}</span>
          </div>
          <div class="notif-prefs__channel">
            <el-switch
              v-if="row.inAppLocked"
              :model-value="true"
              disabled
              :data-test="`switch-${row.key}`"
            />
            <el-switch
              v-else
              v-model="form[row.key as ToggleKey]"
              :data-test="`switch-${row.key}`"
            />
          </div>
          <div class="notif-prefs__channel">
            <el-switch
              v-model="emailForm[row.key]"
              :disabled="!emailForm.enabled"
              :data-test="`email-switch-${row.key}`"
            />
          </div>
        </div>
      </div>
    </div>

    <div class="notif-prefs__foot">
      <el-button type="primary" :loading="saving" @click="save">保存通知设置</el-button>
    </div>
  </el-card>
</template>

<style scoped>
.notif-prefs {
  max-width: 640px;
  margin-top: 16px;
}

.notif-prefs__head {
  display: flex;
  align-items: baseline;
  gap: 8px;
  font-size: 14px;
  color: var(--n-900);
}

.notif-prefs__hint {
  font-size: 12px;
  font-weight: 400;
  color: var(--v3-ink-3);
}

.notif-prefs__body {
  display: flex;
  flex-direction: column;
}

.notif-prefs__master {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 10px 12px;
  margin-bottom: 10px;
  background: var(--v3-surface-2);
  border: 1px solid var(--v3-line);
  border-radius: var(--r-sm);
}

.notif-prefs__cols {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 4px 0 8px;
  border-bottom: 1px solid var(--v3-line);
  font-size: 12px;
  font-weight: 600;
  color: var(--v3-ink-3);
}

.notif-prefs__col-title {
  flex: 1;
}

.notif-prefs__col-channel {
  width: 52px;
  text-align: center;
}

.notif-prefs__rows {
  display: flex;
  flex-direction: column;
}

.notif-prefs__row {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 10px 0;
  border-bottom: 1px solid var(--n-100);
}

.notif-prefs__row:last-child {
  border-bottom: 0;
}

.notif-prefs__meta {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
  flex: 1;
}

.notif-prefs__channel {
  display: flex;
  justify-content: center;
  width: 52px;
  flex-shrink: 0;
}

.notif-prefs__label {
  font-size: 13px;
  color: var(--n-800);
}

.notif-prefs__desc {
  font-size: 12px;
  color: var(--v3-ink-3);
}

.notif-prefs__foot {
  display: flex;
  justify-content: flex-end;
  padding-top: 14px;
  margin-top: 4px;
  border-top: 1px solid var(--n-200);
}
</style>
