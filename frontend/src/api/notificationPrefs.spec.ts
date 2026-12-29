// SPDX-License-Identifier: MIT
import { describe, expect, it } from 'vitest'
import {
  DEFAULT_EMAIL_NOTIFICATION_PREFS,
  DEFAULT_NOTIFICATION_PREFS,
  buildCombinedNotificationExtra,
  buildEmailNotificationExtra,
  buildNotificationExtra,
  normalizeEmailNotificationPrefs,
  normalizeNotificationPrefs,
} from './notificationPrefs'

describe('通知偏好归一化', () => {
  it('缺省视为开启', () => {
    expect(normalizeNotificationPrefs(undefined)).toEqual(DEFAULT_NOTIFICATION_PREFS)
    expect(normalizeNotificationPrefs({})).toEqual(DEFAULT_NOTIFICATION_PREFS)
  })

  it('读取布尔值', () => {
    expect(
      normalizeNotificationPrefs({
        ASSIGNED: false,
        STATE_CHANGED: false,
        COMMENTED: true,
        RESTORED: false,
      }),
    ).toEqual({
      ASSIGNED: false,
      STATE_CHANGED: false,
      COMMENTED: true,
      MENTIONED: true,
      RESTORED: false,
      VERIFICATION: true,
    })
  })

  it('MENTIONED 恒为 true，即使存储值为 false', () => {
    expect(normalizeNotificationPrefs({ MENTIONED: false }).MENTIONED).toBe(true)
  })

  it('非布尔值回退为开启', () => {
    expect(normalizeNotificationPrefs({ ASSIGNED: 'no', COMMENTED: null }).ASSIGNED).toBe(true)
  })
})

describe('邮件通知偏好归一化', () => {
  it('缺省视为开启', () => {
    expect(normalizeEmailNotificationPrefs(undefined)).toEqual(DEFAULT_EMAIL_NOTIFICATION_PREFS)
    expect(normalizeEmailNotificationPrefs({})).toEqual(DEFAULT_EMAIL_NOTIFICATION_PREFS)
  })

  it('支持关闭总开关与含 MENTIONED 在内的任意类型', () => {
    expect(
      normalizeEmailNotificationPrefs({
        enabled: false,
        ASSIGNED: false,
        MENTIONED: false,
        VERIFICATION: false,
      }),
    ).toEqual({
      enabled: false,
      ASSIGNED: false,
      STATE_CHANGED: true,
      COMMENTED: true,
      MENTIONED: false,
      RESTORED: true,
      VERIFICATION: false,
    })
  })
})

describe('buildNotificationExtra', () => {
  it('只包含 notifications 键，MENTIONED 强制 true', () => {
    const extra = buildNotificationExtra({
      ASSIGNED: false,
      STATE_CHANGED: true,
      COMMENTED: false,
      MENTIONED: true,
      RESTORED: true,
      VERIFICATION: true,
    })
    expect(Object.keys(extra)).toEqual(['notifications'])
    expect(extra.notifications).toEqual({
      ASSIGNED: false,
      STATE_CHANGED: true,
      COMMENTED: false,
      MENTIONED: true,
      RESTORED: true,
      VERIFICATION: true,
    })
  })

  it('组合构造同时包含 notifications 与 emailNotifications', () => {
    const emailExtra = buildEmailNotificationExtra({
      ...DEFAULT_EMAIL_NOTIFICATION_PREFS,
      enabled: true,
      COMMENTED: false,
    })
    expect(Object.keys(emailExtra)).toEqual(['emailNotifications'])
    const combined = buildCombinedNotificationExtra(DEFAULT_NOTIFICATION_PREFS, {
      ...DEFAULT_EMAIL_NOTIFICATION_PREFS,
      MENTIONED: false,
    })
    expect(Object.keys(combined)).toEqual(['notifications', 'emailNotifications'])
    expect(combined.notifications.MENTIONED).toBe(true)
    expect(combined.emailNotifications.MENTIONED).toBe(false)
  })
})
