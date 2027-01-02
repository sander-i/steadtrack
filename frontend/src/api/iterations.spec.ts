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
  listIterationStageSettings,
  listIterations,
  listMilestones,
  updateIteration,
  updateIterationStageSettings,
  updateMilestone,
} from './iterations'
import { iterationKeys, iterationStageKeys, milestoneKeys } from './queryKeys'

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

  it('迭代阶段设置读取：GET /projects/{key}/settings/iteration-stages', async () => {
    const settings = {
      version: '2',
      stages: [{ stageCode: 'DEV', label: '开发', order: 1, enabled: true }],
    }
    requestMock.mockResolvedValue({ data: settings })

    await expect(listIterationStageSettings('PAY')).resolves.toBe(settings)
    expect(requestMock).toHaveBeenCalledWith({
      url: '/projects/PAY/settings/iteration-stages',
      method: 'GET',
    })
  })

  it('迭代阶段设置保存：PUT 携带带引号的 If-Match 与 stages 数组', async () => {
    const saved = { version: '3', stages: [] }
    requestMock.mockResolvedValue({ data: saved })
    const stages = [
      { stageCode: 'DEV', enabled: true },
      { stageCode: 'GRAY', enabled: false },
    ]

    await expect(updateIterationStageSettings('PAY', '2', stages)).resolves.toBe(saved)
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/projects/PAY/settings/iteration-stages',
      method: 'PUT',
      headers: { 'If-Match': '"2"' },
      data: { stages },
    })
  })
})

describe('迭代 / 里程碑 queryKey', () => {
  it('按项目分组，空 key 归一化为 ALL 且无 undefined', () => {
    expect(iterationKeys.list('PAY')).toEqual(['projects', 'PAY', 'iterations', 'list'])
    expect(milestoneKeys.list('PAY')).toEqual(['projects', 'PAY', 'milestones', 'list'])
    expect(iterationKeys.list('')).toEqual(['projects', 'ALL', 'iterations', 'list'])
    expect(milestoneKeys.all('PAY')).toEqual(['projects', 'PAY', 'milestones'])
    expect(iterationStageKeys.settings('PAY')).toEqual([
      'projects',
      'PAY',
      'settings',
      'iteration-stages',
      'detail',
    ])
    expect(iterationStageKeys.settings('')).toEqual([
      'projects',
      'ALL',
      'settings',
      'iteration-stages',
      'detail',
    ])
  })

  it('list 键以 all 为前缀，便于整组失效', () => {
    const all = milestoneKeys.all('PAY')
    const list = milestoneKeys.list('PAY')
    expect(list.slice(0, all.length)).toEqual([...all])
    expect(JSON.parse(JSON.stringify(list))).toEqual(list)
  })
})
