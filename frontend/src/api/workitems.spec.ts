// SPDX-License-Identifier: MIT
import { beforeEach, describe, expect, it, vi } from 'vitest'

const { requestMock } = vi.hoisted(() => ({ requestMock: vi.fn() }))

vi.mock('@/api/client', () => ({
  request: requestMock,
}))

import {
  deleteWorkItem,
  fetchWorkItem,
  getExternalLinks,
  listWorkItemEvents,
  listWorkItemIterations,
  listWorkItems,
  patchWorkItem,
  restoreWorkItem,
} from './workitems'

describe('工作项 API 契约', () => {
  beforeEach(() => {
    requestMock.mockReset()
  })

  it('列表：GET /projects/{key}/work-items 并传 page/size', async () => {
    const page = { list: [], total: 0, page: 1, size: 20 }
    requestMock.mockResolvedValue({ data: page })

    await expect(listWorkItems('PAY', { page: 1, size: 20 })).resolves.toBe(page)
    expect(requestMock).toHaveBeenCalledWith({
      url: '/projects/PAY/work-items',
      method: 'GET',
      params: { page: 1, size: 20 },
    })
  })

  it('详情：GET /work-items/{itemKey}', async () => {
    const item = { itemKey: 'PAY-118' }
    requestMock.mockResolvedValue({ data: item })

    await expect(fetchWorkItem('PAY-118')).resolves.toBe(item)
    expect(requestMock).toHaveBeenCalledWith({
      url: '/work-items/PAY-118',
      method: 'GET',
    })
  })

  it('PATCH 携带带引号的 If-Match 以及部分更新体', async () => {
    const updated = { itemKey: 'PAY-118', version: '4' }
    requestMock.mockResolvedValue({ data: updated })

    await expect(
      patchWorkItem('PAY-118', { title: '新标题', assigneeId: null }, '3'),
    ).resolves.toBe(updated)

    expect(requestMock).toHaveBeenCalledWith({
      url: '/work-items/PAY-118',
      method: 'PATCH',
      headers: { 'If-Match': '"3"' },
      data: { title: '新标题', assigneeId: null },
    })
  })

  it('删除：DELETE /work-items/{itemKey}，204 无响应体时返回 undefined', async () => {
    requestMock.mockResolvedValue({ data: undefined })

    await expect(deleteWorkItem('PAY-118')).resolves.toBeUndefined()
    expect(requestMock).toHaveBeenCalledWith({
      url: '/work-items/PAY-118',
      method: 'DELETE',
    })
  })

  it('恢复：POST /work-items/{itemKey}/restore', async () => {
    const restored = { itemKey: 'PAY-118', deletedAt: null }
    requestMock.mockResolvedValue({ data: restored })

    await expect(restoreWorkItem('PAY-118')).resolves.toBe(restored)
    expect(requestMock).toHaveBeenCalledWith({
      url: '/work-items/PAY-118/restore',
      method: 'POST',
    })
  })

  it('事件：GET /work-items/{itemKey}/events 并传 page/size', async () => {
    const page = { list: [], total: 0, page: 1, size: 20 }
    requestMock.mockResolvedValue({ data: page })

    await expect(listWorkItemEvents('PAY-118', { page: 1, size: 20 })).resolves.toBe(page)
    expect(requestMock).toHaveBeenCalledWith({
      url: '/work-items/PAY-118/events',
      method: 'GET',
      params: { page: 1, size: 20 },
    })
  })

  it('外部链接（STEADTRACK-33）：GET /work-items/{itemKey}/external-links 并对 itemKey 编码', async () => {
    const links = [
      {
        id: '9',
        system: 'docmost',
        linkType: 'document',
        externalId: '12345678',
        title: '需求设计文档',
        url: 'https://docmost.example.com/s/demo/p/design-12345678',
        source: 'DESCRIPTION_AUTO',
        resolveStatus: 'RESOLVED',
      },
    ]
    requestMock.mockResolvedValue({ data: links })

    await expect(getExternalLinks('PAY 118')).resolves.toBe(links)
    expect(requestMock).toHaveBeenCalledWith({
      url: '/work-items/PAY%20118/external-links',
      method: 'GET',
    })
  })

  it('关联迭代：GET /work-items/{itemKey}/iterations 并对 itemKey 编码', async () => {
    const iterations = [{ id: '3', name: '2026-12 迭代', status: 'DEV', baseBranch: 'main' }]
    requestMock.mockResolvedValue({ data: iterations })

    await expect(listWorkItemIterations('PAY 1')).resolves.toBe(iterations)
    expect(requestMock).toHaveBeenCalledWith({
      url: '/work-items/PAY%201/iterations',
      method: 'GET',
    })
  })
})
