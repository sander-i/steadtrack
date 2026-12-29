// SPDX-License-Identifier: MIT
/**
 * 通知偏好（设计 §4.7 / §5.6，STEADTRACK-1 增补邮件通知偏好）。
 *
 * 站内偏好存于 `user_preference.extra.notifications`，
 * 邮件偏好存于 `user_preference.extra.emailNotifications`，
 * 读写均复用 `GET/PUT /me/preferences`。
 * 站内 `MENTIONED` 恒为开；邮件通道支持总开关与各类型独立开关（含 `MENTIONED`）。
 */
import type { NotificationType } from '@/api/notifications'

export interface NotificationPrefs {
  ASSIGNED: boolean
  STATE_CHANGED: boolean
  COMMENTED: boolean
  MENTIONED: true
  RESTORED: boolean
  VERIFICATION: boolean
}

/** 邮件通知支持按类型分别开关（含 @提醒），以及总开关 `enabled`。 */
export type EmailNotificationType = Exclude<NotificationType, 'AI_AUTOMATION'>

export interface EmailNotificationPrefs {
  enabled: boolean
  ASSIGNED: boolean
  STATE_CHANGED: boolean
  COMMENTED: boolean
  MENTIONED: boolean
  RESTORED: boolean
  VERIFICATION: boolean
}

/** 用户可关闭的站内通知类型（MENTIONED 不在其中）。 */
export type ToggleableNotificationType = Exclude<EmailNotificationType, 'MENTIONED'>

export const TOGGLEABLE_NOTIFICATION_TYPES: readonly ToggleableNotificationType[] = [
  'ASSIGNED',
  'STATE_CHANGED',
  'COMMENTED',
  'RESTORED',
  'VERIFICATION',
]

export const DEFAULT_NOTIFICATION_PREFS: NotificationPrefs = {
  ASSIGNED: true,
  STATE_CHANGED: true,
  COMMENTED: true,
  MENTIONED: true,
  RESTORED: true,
  VERIFICATION: true,
}

export const DEFAULT_EMAIL_NOTIFICATION_PREFS: EmailNotificationPrefs = {
  enabled: true,
  ASSIGNED: true,
  STATE_CHANGED: true,
  COMMENTED: true,
  MENTIONED: true,
  RESTORED: true,
  VERIFICATION: true,
}

function readBoolean(source: Record<string, unknown>, key: string): boolean {
  const value = source[key]
  return typeof value === 'boolean' ? value : true
}

/** 站内偏好归一化：缺省视为开启；`MENTIONED` 无论存储值如何都强制为 true。 */
export function normalizeNotificationPrefs(raw: unknown): NotificationPrefs {
  const source = typeof raw === 'object' && raw !== null ? (raw as Record<string, unknown>) : {}
  return {
    ASSIGNED: readBoolean(source, 'ASSIGNED'),
    STATE_CHANGED: readBoolean(source, 'STATE_CHANGED'),
    COMMENTED: readBoolean(source, 'COMMENTED'),
    MENTIONED: true,
    RESTORED: readBoolean(source, 'RESTORED'),
    VERIFICATION: readBoolean(source, 'VERIFICATION'),
  }
}

/** 邮件偏好归一化：缺省视为开启，所有字段（含总开关与 MENTIONED）均允许关闭。 */
export function normalizeEmailNotificationPrefs(raw: unknown): EmailNotificationPrefs {
  const source = typeof raw === 'object' && raw !== null ? (raw as Record<string, unknown>) : {}
  return {
    enabled: readBoolean(source, 'enabled'),
    ASSIGNED: readBoolean(source, 'ASSIGNED'),
    STATE_CHANGED: readBoolean(source, 'STATE_CHANGED'),
    COMMENTED: readBoolean(source, 'COMMENTED'),
    MENTIONED: readBoolean(source, 'MENTIONED'),
    RESTORED: readBoolean(source, 'RESTORED'),
    VERIFICATION: readBoolean(source, 'VERIFICATION'),
  }
}

/** 只构造 `extra.notifications`，不携带其它偏好键。 */
export function buildNotificationExtra(prefs: NotificationPrefs): {
  notifications: NotificationPrefs
} {
  return {
    notifications: {
      ASSIGNED: prefs.ASSIGNED,
      STATE_CHANGED: prefs.STATE_CHANGED,
      COMMENTED: prefs.COMMENTED,
      MENTIONED: true,
      RESTORED: prefs.RESTORED,
      VERIFICATION: prefs.VERIFICATION,
    },
  }
}

/** 只构造 `extra.emailNotifications`，不携带其它偏好键。 */
export function buildEmailNotificationExtra(prefs: EmailNotificationPrefs): {
  emailNotifications: EmailNotificationPrefs
} {
  return {
    emailNotifications: {
      enabled: prefs.enabled,
      ASSIGNED: prefs.ASSIGNED,
      STATE_CHANGED: prefs.STATE_CHANGED,
      COMMENTED: prefs.COMMENTED,
      MENTIONED: prefs.MENTIONED,
      RESTORED: prefs.RESTORED,
      VERIFICATION: prefs.VERIFICATION,
    },
  }
}

/** 同时构造站内与邮件两个偏好键，供通知设置卡片一次保存。 */
export function buildCombinedNotificationExtra(
  inApp: NotificationPrefs,
  email: EmailNotificationPrefs,
): {
  notifications: NotificationPrefs
  emailNotifications: EmailNotificationPrefs
} {
  return {
    ...buildNotificationExtra(inApp),
    ...buildEmailNotificationExtra(email),
  }
}
