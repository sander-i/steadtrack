// SPDX-License-Identifier: MIT
import { describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import { createMemoryHistory, createRouter } from 'vue-router'
import type { BoardState, WorkItemResponse } from '@/api/workitems'

// 拖拽库依赖 Sortable 的 DOM 初始化，单测里用透传插槽的占位组件替代。
vi.mock('vue-draggable-plus', async () => {
  const { defineComponent, h } = await import('vue')
  return {
    VueDraggable: defineComponent({
      name: 'VueDraggable',
      props: { modelValue: { type: Array, default: () => [] } },
      emits: ['update:modelValue'],
      setup(_, { slots }) {
        return () => h('div', { class: 'board-col__body' }, slots.default?.())
      },
    }),
  }
})

import BoardColumn from './BoardColumn.vue'

const state: BoardState = { id: 's1', name: '待办', category: 'todo', sort: 1 }

function item(itemKey: string): WorkItemResponse {
  return {
    id: itemKey,
    itemKey,
    projectKey: 'PAY',
    seq: '1',
    type: 'TASK',
    title: itemKey,
    description: '',
    stateId: 's1',
    stateName: '待办',
    stateCategory: 'todo',
    stateVerification: false,
    priority: 'P2',
    severity: null,
    assigneeId: 'u1',
    assigneeName: '甲',
    assigneeAvatarUrl: null,
    reporterId: 'u1',
    reporterName: '甲',
    module: null,
    labels: [],
    estimateHours: 2,
    startDate: null,
    dueDate: null,
    affectedScope: null,
    fixVersion: null,
    version: '1',
    closedAt: null,
    createdAt: '2026-12-01T00:00:00Z',
    updatedAt: '2026-12-01T00:00:00Z',
    deletedAt: null,
    parentId: null,
    parentKey: null,
    parentTitle: null,
    parentChain: [],
    childDone: 0,
    childTotal: 0,
    childPercent: 0,
    commentCount: 0,
    iterationId: null,
    iterationName: null,
    milestoneId: null,
    milestoneName: null,
    worklogHours: 0,
  }
}

function makeRouter() {
  return createRouter({
    history: createMemoryHistory(),
    routes: [
      {
        path: '/projects/:projectKey/items',
        name: 'project-items',
        component: { render: () => null },
      },
    ],
  })
}

async function mountColumn(options: { truncated?: boolean } = {}) {
  const router = makeRouter()
  await router.push({ name: 'project-items', params: { projectKey: 'PAY' } })
  await router.isReady()

  return mount(BoardColumn, {
    props: {
      state,
      items: [item('PAY-1'), item('PAY-2')],
      laneKey: 'none',
      group: 'board-none',
      projectKey: 'PAY',
      // 看板当前筛选了其它状态；提示链接应覆盖为当前列的 state。
      baseListQuery: { state: ['s9'], type: ['BUG'], q: 'login' },
      ...(options.truncated === undefined ? {} : { truncated: options.truncated }),
    },
    global: {
      plugins: [router],
      stubs: { BoardCard: true },
    },
  })
}

describe('BoardColumn 截断提示', () => {
  it('truncated=true 时计数带 +，并显示提示与带筛选的列表链接', async () => {
    const wrapper = await mountColumn({ truncated: true })

    expect(wrapper.find('.board-col__count').text()).toBe('2+')

    const hint = wrapper.find('.board-col__truncated')
    expect(hint.exists()).toBe(true)
    expect(hint.text()).toContain('该列仅显示前 200 项')
    expect(hint.text()).toContain('完整结果请到工作项列表查看')

    const link = hint.find('a')
    expect(link.exists()).toBe(true)
    expect(link.text()).toBe('工作项列表')
    const href = link.attributes('href') ?? ''
    expect(href).toContain('/projects/PAY/items')
    expect(href).toContain('state=s1')
    expect(href).not.toContain('state=s9')
    expect(href).toContain('type=BUG')
    expect(href).toContain('q=login')
  })

  it('truncated 缺失时不渲染提示，计数为精确值', async () => {
    const wrapper = await mountColumn()

    expect(wrapper.find('.board-col__count').text()).toBe('2')
    expect(wrapper.find('.board-col__truncated').exists()).toBe(false)
  })

  it('truncated=false 时不渲染提示', async () => {
    const wrapper = await mountColumn({ truncated: false })

    expect(wrapper.find('.board-col__count').text()).toBe('2')
    expect(wrapper.find('.board-col__truncated').exists()).toBe(false)
  })
})
