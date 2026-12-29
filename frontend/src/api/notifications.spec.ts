// SPDX-License-Identifier: MIT
import { beforeEach, describe, expect, it, vi } from 'vitest'

const { requestMock } = vi.hoisted(() => ({ requestMock: vi.fn() }))

vi.mock('@/api/client', () => ({
  request: requestMock,
}))

import {
  deleteNotification,
  fetchUnreadCount,
  listNotifications,
  markAllRead,
  markRead,
} from './notifications'
import { notificationKeys, normalizeNotificationQuery } from './queryKeys'

describe('通知 API', () => {
  beforeEach(() => {
    requestMock.mockReset()
    requestMock.mockResolvedValue({ data: {} })
  })

  it('GET /notifications 去空参数并透传筛选', async () => {
    await listNotifications({ status: 'unread', page: 2, size: 20, project: 'PAY', type: 'BUG,TASK' })
    expect(requestMock).toHaveBeenCalledWith({
      url: '/notifications',
      method: 'GET',
      params: { status: 'unread', page: 2, size: 20, project: 'PAY', type: 'BUG,TASK' },
    })
  })

  it('GET /notifications 省略 undefined / 空串', async () => {
    await listNotifications({ status: 'all', project: '', page: 1 })
    expect(requestMock).toHaveBeenCalledWith({
      url: '/notifications',
      method: 'GET',
      params: { status: 'all', page: 1 },
    })
  })

  it('GET /notifications/unread-count', async () => {
    requestMock.mockResolvedValue({ data: { unread: 5 } })
    const result = await fetchUnreadCount()
    expect(requestMock).toHaveBeenCalledWith({
      url: '/notifications/unread-count',
      method: 'GET',
    })
    expect(result).toEqual({ unread: 5 })
  })

  it('POST /notifications/{id}/read', async () => {
    await markRead('123')
    expect(requestMock).toHaveBeenCalledWith({
      url: '/notifications/123/read',
      method: 'POST',
    })
  })

  it('POST /notifications/read-all 带项目参数', async () => {
    await markAllRead('PAY')
    expect(requestMock).toHaveBeenCalledWith({
      url: '/notifications/read-all',
      method: 'POST',
      params: { project: 'PAY' },
    })
  })

  it('POST /notifications/read-all 不带项目时不传 params', async () => {
    await markAllRead()
    expect(requestMock).toHaveBeenCalledWith({
      url: '/notifications/read-all',
      method: 'POST',
      params: undefined,
    })
  })

  it('DELETE /notifications/{id}', async () => {
    await deleteNotification('123')
    expect(requestMock).toHaveBeenCalledWith({
      url: '/notifications/123',
      method: 'DELETE',
    })
  })
})

describe('notificationKeys', () => {
  it('all 为整组前缀', () => {
    expect(notificationKeys.all).toEqual(['notifications'])
  })

  it('unreadCount 键固定', () => {
    expect(notificationKeys.unreadCount()).toEqual(['notifications', 'unread-count'])
  })

  it('list 键去 undefined / 空串并按参数名排序', () => {
    expect(notificationKeys.list({ status: 'unread', page: 1, size: 20, project: '', type: undefined }))
      .toEqual(['notifications', 'list', { page: 1, size: 20, status: 'unread' }])
  })

  it('相同查询的不同键顺序生成同一个 key', () => {
    expect(notificationKeys.list({ status: 'all', page: 1, size: 5 })).toEqual(
      notificationKeys.list({ size: 5, page: 1, status: 'all' }),
    )
  })

  it('normalizeNotificationQuery 无 undefined 且可 JSON 往返', () => {
    const key = normalizeNotificationQuery({ type: 'BUG', project: undefined })
    expect(key).toEqual({ type: 'BUG' })
    expect(JSON.parse(JSON.stringify(key))).toEqual(key)
  })
})
