// SPDX-License-Identifier: MIT
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { nextTick } from 'vue'
import { QueryClient, VueQueryPlugin } from '@tanstack/vue-query'
import type { IterationRefRecord } from '@/api/iterations'

const mocks = vi.hoisted(() => ({
  listWorkItemIterations: vi.fn(),
  routerPush: vi.fn(),
}))

vi.mock('@/api/workitems', () => ({
  listWorkItemIterations: mocks.listWorkItemIterations,
}))

vi.mock('vue-router', () => ({
  useRouter: () => ({ push: mocks.routerPush }),
}))

import ItemLinkedIterations from './ItemLinkedIterations.vue'

const stubs = {
  'el-tag': { template: '<span class="tag"><slot /></span>' },
}

function mountLinked(props: Record<string, unknown> = {}) {
  const queryClient = new QueryClient({
    defaultOptions: { queries: { retry: false } },
  })
  return mount(ItemLinkedIterations, {
    props: { itemKey: 'PAY-1', projectKey: 'PAY', ...props },
    global: {
      plugins: [[VueQueryPlugin, { queryClient }]],
      stubs,
    },
  })
}

async function settle(): Promise<void> {
  await flushPromises()
  await nextTick()
}

describe('ItemLinkedIterations', () => {
  beforeEach(() => {
    mocks.listWorkItemIterations.mockReset()
    mocks.routerPush.mockReset()
  })

  it('展示多个关联迭代的名称、阶段中文标签、基线分支与状态', async () => {
    mocks.listWorkItemIterations.mockResolvedValue([
      { id: '3', name: '2026-12 迭代', status: 'DEV', baseBranch: 'main' },
      { id: '4', name: '2027-01 迭代', status: 'GRAY', baseBranch: 'release/1.0' },
    ] as IterationRefRecord[])
    const wrapper = mountLinked()
    await settle()

    const items = wrapper.findAll('[data-test="linked-iteration"]')
    expect(items).toHaveLength(2)
    expect(wrapper.get('[data-test="linked-iteration-count"]').text()).toContain('2 个')
    expect(wrapper.text()).toContain('2026-12 迭代')
    expect(wrapper.text()).toContain('开发')
    expect(wrapper.text()).toContain('main')
    expect(wrapper.text()).toContain('2027-01 迭代')
    expect(wrapper.text()).toContain('灰度')
    expect(wrapper.text()).toContain('release/1.0')
    expect(items[1]!.get('[data-test="linked-iteration-status"]').text()).toBe('GRAY')
  })

  it('相同迭代 id 重复出现时去重展示', async () => {
    mocks.listWorkItemIterations.mockResolvedValue([
      { id: 3, name: '2026-12 迭代', status: 'DEV', baseBranch: 'main' },
      { id: '3', name: '2026-12 迭代', status: 'DEV', baseBranch: 'main' },
      { id: '4', name: '2027-01 迭代', status: 'GRAY', baseBranch: '' },
    ])
    const wrapper = mountLinked()
    await settle()

    expect(wrapper.findAll('[data-test="linked-iteration"]')).toHaveLength(2)
    expect(wrapper.get('[data-test="linked-iteration-count"]').text()).toContain('2 个')
    expect(wrapper.text()).toContain('未设置基线分支')
  })

  it('点击关联迭代跳转到项目迭代页并携带 iterationId', async () => {
    mocks.listWorkItemIterations.mockResolvedValue([
      { id: '3', name: '2026-12 迭代', status: 'DEV', baseBranch: 'main' },
    ] as IterationRefRecord[])
    const wrapper = mountLinked()
    await settle()

    await wrapper.get('[data-test="linked-iteration"]').trigger('click')
    expect(mocks.routerPush).toHaveBeenCalledWith({
      name: 'project-iterations',
      params: { projectKey: 'PAY' },
      query: { iterationId: '3' },
    })
  })

  it('无关联且 showEmpty 时展示空态，否则隐藏', async () => {
    mocks.listWorkItemIterations.mockResolvedValue([])
    const hidden = mountLinked()
    await settle()
    expect(hidden.find('[data-test="item-linked-iterations"]').exists()).toBe(false)

    const empty = mountLinked({ showEmpty: true })
    await settle()
    expect(empty.find('[data-test="linked-iterations-empty"]').exists()).toBe(true)
    expect(empty.text()).toContain('暂未关联迭代')
  })

  it('加载失败时展示错误态', async () => {
    mocks.listWorkItemIterations.mockRejectedValue(new Error('boom'))
    const wrapper = mountLinked()
    await settle()

    expect(wrapper.find('[data-test="linked-iterations-error"]').exists()).toBe(true)
    expect(wrapper.text()).toContain('关联迭代加载失败')
  })
})
