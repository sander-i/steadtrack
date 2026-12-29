// SPDX-License-Identifier: MIT
import { beforeEach, describe, expect, it, vi } from 'vitest'

const { requestMock } = vi.hoisted(() => ({ requestMock: vi.fn() }))

vi.mock('@/api/client', () => ({
  request: requestMock,
}))

import { createWorklog, deleteWorklog, listWorklogs, updateWorklog } from './worklogs'
import { worklogKeys } from './queryKeys'

describe('工时 API 契约', () => {
  beforeEach(() => {
    requestMock.mockReset()
    requestMock.mockResolvedValue({ data: {} })
  })

  it('列表：GET /work-items/{itemKey}/worklogs 返回 list + 合计', async () => {
    const payload = {
      list: [{ id: '8', itemKey: 'PAY-12', hours: 2.5 }],
      totalHours: 2.5,
      estimateHours: 20,
    }
    requestMock.mockResolvedValue({ data: payload })

    await expect(listWorklogs('PAY-12')).resolves.toBe(payload)
    expect(requestMock).toHaveBeenCalledWith({
      url: '/work-items/PAY-12/worklogs',
      method: 'GET',
    })
  })

  it('登记：POST 携带 workDate / hours / note', async () => {
    await createWorklog('PAY-12', { workDate: '2026-12-07', hours: 2.5, note: '联调' })
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/work-items/PAY-12/worklogs',
      method: 'POST',
      data: { workDate: '2026-12-07', hours: 2.5, note: '联调' },
    })
  })

  it('编辑：PATCH /worklogs/{id}', async () => {
    await updateWorklog('8', { workDate: '2026-12-06', hours: 4, note: null })
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/worklogs/8',
      method: 'PATCH',
      data: { workDate: '2026-12-06', hours: 4, note: null },
    })
  })

  it('删除：DELETE /worklogs/{id}，204 返回 undefined', async () => {
    requestMock.mockResolvedValue({ data: undefined })
    await expect(deleteWorklog('8')).resolves.toBeUndefined()
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/worklogs/8',
      method: 'DELETE',
    })
  })

  it('itemKey 做 URL 编码', async () => {
    await listWorklogs('A B/1')
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/work-items/A%20B%2F1/worklogs',
      method: 'GET',
    })
  })
})

describe('工时 queryKey', () => {
  it('按工作项分组，空值归一化为 ALL', () => {
    expect(worklogKeys.list('PAY-12')).toEqual(['work-items', 'PAY-12', 'worklogs', 'list'])
    expect(worklogKeys.all('PAY-12')).toEqual(['work-items', 'PAY-12', 'worklogs'])
    expect(worklogKeys.list('')).toEqual(['work-items', 'ALL', 'worklogs', 'list'])
  })

  it('与工作项详情键前缀区分开，不会互相失效', () => {
    expect(worklogKeys.list('PAY-12').slice(0, 2)).toEqual(['work-items', 'PAY-12'])
    expect(worklogKeys.list('PAY-12')[2]).toBe('worklogs')
  })
})
