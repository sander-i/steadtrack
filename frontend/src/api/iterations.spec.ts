// SPDX-License-Identifier: MIT
import { beforeEach, describe, expect, it, vi } from 'vitest'

const { requestMock } = vi.hoisted(() => ({ requestMock: vi.fn() }))

vi.mock('@/api/client', () => ({
  request: requestMock,
}))

import {
  createIteration,
  createMilestone,
  deleteIteration,
  deleteMilestone,
  listIterations,
  listMilestones,
  updateIteration,
  updateMilestone,
} from './iterations'
import { iterationKeys, milestoneKeys } from './queryKeys'

describe('迭代 / 里程碑 API 契约', () => {
  beforeEach(() => {
    requestMock.mockReset()
    requestMock.mockResolvedValue({ data: {} })
  })

  it('迭代列表：GET /projects/{key}/iterations', async () => {
    const list = [{ id: '3', name: '2026-12 迭代' }]
    requestMock.mockResolvedValue({ data: list })

    await expect(listIterations('PAY')).resolves.toBe(list)
    expect(requestMock).toHaveBeenCalledWith({
      url: '/projects/PAY/iterations',
      method: 'GET',
    })
  })

  it('迭代新建 / 更新 / 删除', async () => {
    await createIteration('PAY', { name: '迭代 A', status: 'PLANNED', sort: 10 })
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/projects/PAY/iterations',
      method: 'POST',
      data: { name: '迭代 A', status: 'PLANNED', sort: 10 },
    })

    await updateIteration('PAY', '3', { status: 'ACTIVE' })
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/projects/PAY/iterations/3',
      method: 'PATCH',
      data: { status: 'ACTIVE' },
    })

    requestMock.mockResolvedValue({ data: undefined })
    await expect(deleteIteration('PAY', '3')).resolves.toBeUndefined()
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/projects/PAY/iterations/3',
      method: 'DELETE',
    })
  })

  it('里程碑列表 / 新建 / 更新（reached）/ 删除', async () => {
    await listMilestones('PAY')
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/projects/PAY/milestones',
      method: 'GET',
    })

    await createMilestone('PAY', { name: 'v1.0 发布', dueDate: '2026-12-31' })
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/projects/PAY/milestones',
      method: 'POST',
      data: { name: 'v1.0 发布', dueDate: '2026-12-31' },
    })

    await updateMilestone('PAY', '8', { reached: true })
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/projects/PAY/milestones/8',
      method: 'PATCH',
      data: { reached: true },
    })

    requestMock.mockResolvedValue({ data: undefined })
    await expect(deleteMilestone('PAY', '8')).resolves.toBeUndefined()
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/projects/PAY/milestones/8',
      method: 'DELETE',
    })
  })

  it('项目 key 与 id 做 URL 编码', async () => {
    await updateIteration('A B', 'x/y', { name: 'n' })
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/projects/A%20B/iterations/x%2Fy',
      method: 'PATCH',
      data: { name: 'n' },
    })
  })
})

describe('迭代 / 里程碑 queryKey', () => {
  it('按项目分组，空 key 归一化为 ALL 且无 undefined', () => {
    expect(iterationKeys.list('PAY')).toEqual(['projects', 'PAY', 'iterations', 'list'])
    expect(milestoneKeys.list('PAY')).toEqual(['projects', 'PAY', 'milestones', 'list'])
    expect(iterationKeys.list('')).toEqual(['projects', 'ALL', 'iterations', 'list'])
    expect(milestoneKeys.all('PAY')).toEqual(['projects', 'PAY', 'milestones'])
  })

  it('list 键以 all 为前缀，便于整组失效', () => {
    const all = milestoneKeys.all('PAY')
    const list = milestoneKeys.list('PAY')
    expect(list.slice(0, all.length)).toEqual([...all])
    expect(JSON.parse(JSON.stringify(list))).toEqual(list)
  })
})
