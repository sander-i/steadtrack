// SPDX-License-Identifier: MIT
import { beforeEach, describe, expect, it, vi } from 'vitest'

const { requestMock } = vi.hoisted(() => ({ requestMock: vi.fn() }))

vi.mock('@/api/client', () => ({
  request: requestMock,
}))

import {
  addChild,
  batchUpdateItems,
  buildItemFilterParams,
  createComment,
  deleteComment,
  fetchBoard,
  listChildren,
  listComments,
  listWorkItems,
  removeChild,
  updateComment,
} from './workitems'

describe('P4 工作项 API 参数构造', () => {
  beforeEach(() => {
    requestMock.mockReset()
    requestMock.mockResolvedValue({ data: {} })
  })

  it('列表：多值保持数组（由 axios indexes:null 展开为重复 key），去空值', async () => {
    await listWorkItems('PAY', {
      type: ['BUG', 'TASK'],
      state: [],
      assignee: ['none'],
      priority: ['P0'],
      overdue: true,
      page: 1,
      size: 20,
    })

    expect(requestMock).toHaveBeenCalledWith({
      url: '/projects/PAY/work-items',
      method: 'GET',
      params: {
        type: ['BUG', 'TASK'],
        assignee: ['none'],
        priority: ['P0'],
        overdue: true,
        page: 1,
        size: 20,
      },
    })
  })

  it('buildItemFilterParams 保留 none 字面量与布尔 true', () => {
    expect(
      buildItemFilterParams({
        assignee: ['none'],
        module: ['none'],
        overdue: true,
        q: undefined,
      }),
    ).toEqual({ assignee: ['none'], module: ['none'], overdue: true })
  })

  it('buildItemFilterParams 保留迭代 / 里程碑多值与 none（M3-2）', () => {
    expect(
      buildItemFilterParams({
        iteration: ['3', 'none'],
        milestone: ['8'],
        page: 1,
        size: 20,
      }),
    ).toEqual({ iteration: ['3', 'none'], milestone: ['8'], page: 1, size: 20 })
  })

  it('看板：只发送筛选参数 + swimlane/sort，不带 page/size/sort', async () => {
    await fetchBoard(
      'PAY',
      {
        type: ['BUG'],
        state: ['7'],
        q: '回调',
        page: 3,
        size: 50,
        sort: 'dueDate,asc',
      },
      'module',
      'dueDate',
    )

    expect(requestMock).toHaveBeenCalledWith({
      url: '/projects/PAY/board',
      method: 'GET',
      params: {
        type: ['BUG'],
        state: ['7'],
        q: '回调',
        swimlane: 'module',
        sort: 'dueDate',
      },
    })
  })

  it('父子：查询 / 添加 / 移除', async () => {
    await listChildren('PAY-1')
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/work-items/PAY-1/children',
      method: 'GET',
    })

    await addChild('PAY-1', 'PAY-2')
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/work-items/PAY-1/children',
      method: 'POST',
      data: { childKey: 'PAY-2' },
    })

    await removeChild('PAY-1', 'PAY-2')
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/work-items/PAY-1/children/PAY-2',
      method: 'DELETE',
    })
  })

  it('评论：分页 / 新增 / 编辑 / 删除', async () => {
    await listComments('PAY-1', { page: 2, size: 20 })
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/work-items/PAY-1/comments',
      method: 'GET',
      params: { page: 2, size: 20 },
    })

    await createComment('PAY-1', '正文')
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/work-items/PAY-1/comments',
      method: 'POST',
      data: { body: '正文' },
    })

    await updateComment('c1', '新正文')
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/comments/c1',
      method: 'PATCH',
      data: { body: '新正文' },
      silentBusinessCodes: [4021],
    })

    await deleteComment('c1')
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/comments/c1',
      method: 'DELETE',
    })
  })

  it('批量：POST /work-items/batch 携带 projectKey/itemKeys/changes', async () => {
    await batchUpdateItems('PAY', ['PAY-1', 'PAY-2'], { stateId: '3' })
    expect(requestMock).toHaveBeenCalledWith({
      url: '/work-items/batch',
      method: 'POST',
      data: {
        projectKey: 'PAY',
        itemKeys: ['PAY-1', 'PAY-2'],
        changes: { stateId: '3' },
      },
      acceptBusinessCodes: [4031],
    })
  })
})