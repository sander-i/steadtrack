// SPDX-License-Identifier: MIT
import { describe, expect, it } from 'vitest'
import {
  DEFAULT_NOTIFICATION_LIST_STATE,
  parseNotificationListQuery,
  serializeNotificationListQuery,
} from './notificationListQuery'

describe('parseNotificationListQuery', () => {
  it('空 query 回退默认值', () => {
    expect(parseNotificationListQuery({})).toEqual({
      status: 'all',
      project: '',
      types: [],
      page: 1,
      size: 6,
    })
  })

  it('status 只接受 all / unread，大小写不敏感，非法值回退 all', () => {
    expect(parseNotificationListQuery({ status: 'unread' }).status).toBe('unread')
    expect(parseNotificationListQuery({ status: 'UNREAD' }).status).toBe('unread')
    expect(parseNotificationListQuery({ status: 'all' }).status).toBe('all')
    expect(parseNotificationListQuery({ status: 'read' }).status).toBe('all')
    expect(parseNotificationListQuery({ status: ' ' }).status).toBe('all')
    expect(parseNotificationListQuery({ status: ['unread', 'all'] }).status).toBe('unread')
  })

  it('project 去空白，空值视为全部项目', () => {
    expect(parseNotificationListQuery({ project: '  PAY  ' }).project).toBe('PAY')
    expect(parseNotificationListQuery({ project: '   ' }).project).toBe('')
    expect(parseNotificationListQuery({ project: ['PAY', 'CRM'] }).project).toBe('PAY')
  })

  it('type 支持逗号分隔与重复 key，过滤未知类型并去重', () => {
    expect(parseNotificationListQuery({ type: 'MENTIONED,COMMENTED' }).types).toEqual([
      'MENTIONED',
      'COMMENTED',
    ])
    expect(
      parseNotificationListQuery({ type: ['MENTIONED', 'COMMENTED,MENTIONED'] }).types,
    ).toEqual(['MENTIONED', 'COMMENTED'])
    expect(parseNotificationListQuery({ type: 'MENTIONED,NOPE' }).types).toEqual(['MENTIONED'])
    expect(parseNotificationListQuery({ type: 'NOPE' }).types).toEqual([])
    expect(parseNotificationListQuery({ type: ['MENTIONED', 42] }).types).toEqual(['MENTIONED'])
  })

  it('page 只接受正整数，非法值回退 1', () => {
    expect(parseNotificationListQuery({ page: '3' }).page).toBe(3)
    expect(parseNotificationListQuery({ page: '0' }).page).toBe(1)
    expect(parseNotificationListQuery({ page: '-2' }).page).toBe(1)
    expect(parseNotificationListQuery({ page: '1.5' }).page).toBe(1)
    expect(parseNotificationListQuery({ page: 'abc' }).page).toBe(1)
    expect(parseNotificationListQuery({ page: ['4', '5'] }).page).toBe(4)
  })

  it('size 只接受 6 / 10 / 20 / 50 / 100，非法值回退 6', () => {
    expect(parseNotificationListQuery({ size: '10' }).size).toBe(10)
    expect(parseNotificationListQuery({ size: '20' }).size).toBe(20)
    expect(parseNotificationListQuery({ size: '50' }).size).toBe(50)
    expect(parseNotificationListQuery({ size: '100' }).size).toBe(100)
    expect(parseNotificationListQuery({ size: '25' }).size).toBe(6)
    expect(parseNotificationListQuery({ size: '0' }).size).toBe(6)
  })
})

describe('serializeNotificationListQuery', () => {
  it('默认值不写入 URL', () => {
    expect(serializeNotificationListQuery({ ...DEFAULT_NOTIFICATION_LIST_STATE })).toEqual({})
  })

  it('非默认值写入 URL，类型用逗号分隔并去重', () => {
    expect(
      serializeNotificationListQuery({
        status: 'unread',
        project: '  PAY  ',
        types: ['MENTIONED', 'COMMENTED', 'MENTIONED'],
        page: 2,
        size: 50,
      }),
    ).toEqual({
      status: 'unread',
      project: 'PAY',
      type: 'MENTIONED,COMMENTED',
      page: '2',
      size: '50',
    })
  })

  it('解析 → 序列化往返保持稳定', () => {
    const query = {
      status: 'unread',
      project: 'PAY',
      type: 'MENTIONED,COMMENTED',
      page: '3',
      size: '100',
    }
    const state = parseNotificationListQuery(query)
    expect(state).toEqual({
      status: 'unread',
      project: 'PAY',
      types: ['MENTIONED', 'COMMENTED'],
      page: 3,
      size: 100,
    })
    expect(serializeNotificationListQuery(state)).toEqual(query)
  })
})
