// SPDX-License-Identifier: MIT
import { describe, expect, it } from 'vitest'
import { mount } from '@vue/test-utils'
import type { ItemFilter } from '@/api/workitems'
import FilterChips from './FilterChips.vue'

const lookups = {
  stateNames: { s1: '待办' },
  memberNames: { u1: '甲' },
  iterationNames: { i1: '2026-12 迭代' },
  milestoneNames: { m1: 'v1.0 发布' },
}

function mountChips(filter: ItemFilter) {
  return mount(FilterChips, {
    props: { filter, ...lookups },
  })
}

/** 取出所有 chip 的「字段名 + 展示值」，按渲染顺序。 */
function chipPairs(wrapper: ReturnType<typeof mountChips>): Array<{ label: string; value: string }> {
  return wrapper.findAll('.filter-chip').map((chip) => ({
    label: chip.find('.filter-chip__k').text(),
    value: chip.find('b').text(),
  }))
}

describe('FilterChips 文案映射', () => {
  it('把完整筛选条件映射为可读 chips（含字典未命中的回退）', () => {
    const wrapper = mountChips({
      type: ['BUG'],
      state: ['s1'],
      assignee: ['u1', 'none'],
      module: ['订单', 'none'],
      priority: ['P0'],
      label: ['backend'],
      iteration: ['i1', 'none'],
      milestone: ['m1'],
      q: 'login',
      createdFrom: '2026-01-01',
      createdTo: '2026-01-31',
      dueFrom: '2026-02-01',
      dueTo: '2026-02-28',
      overdue: true,
      pendingVerification: true,
    })

    expect(chipPairs(wrapper)).toEqual([
      { label: '类型', value: 'Bug' },
      { label: '状态', value: '待办' },
      { label: '负责人', value: '甲' },
      { label: '负责人', value: '未指派' },
      { label: '模块', value: '订单' },
      { label: '模块', value: '未指派模块' },
      { label: '优先级', value: 'P0 紧急' },
      { label: '标签', value: 'backend' },
      { label: '迭代', value: '2026-12 迭代' },
      { label: '迭代', value: '未归属迭代' },
      { label: '里程碑', value: 'v1.0 发布' },
      { label: '关键字', value: 'login' },
      { label: '创建日期', value: '2026-01-01 ~ 2026-01-31' },
      { label: '截止日期', value: '2026-02-01 ~ 2026-02-28' },
      { label: '逾期', value: '仅看逾期' },
      { label: '验收', value: '仅看待验证' },
    ])
  })

  it('单边日期区间显示 ≥ / ≤，字典缺失时回退 id', () => {
    const wrapper = mount(FilterChips, {
      props: {
        filter: {
          state: ['unknown-state'],
          iteration: ['unknown-iteration'],
          dueFrom: '2026-02-01',
          createdTo: '2026-03-01',
        },
      },
    })

    expect(chipPairs(wrapper)).toEqual([
      { label: '状态', value: 'unknown-state' },
      { label: '迭代', value: 'unknown-iteration' },
      { label: '创建日期', value: '≤ 2026-03-01' },
      { label: '截止日期', value: '≥ 2026-02-01' },
    ])
  })

  it('没有筛选条件（只有排序 / 分页）时不渲染 chips', () => {
    const wrapper = mountChips({ sort: 'dueDate,asc', page: 2, size: 50 })

    expect(wrapper.find('.filter-chips').exists()).toBe(false)
  })
})

describe('FilterChips 交互', () => {
  function chipWithText(wrapper: ReturnType<typeof mountChips>, text: string) {
    const chip = wrapper.findAll('.filter-chip').find((entry) => entry.text().includes(text))
    if (!chip) {
      throw new Error(`未找到包含「${text}」的 chip`)
    }
    return chip
  }

  it('点击单条 chip 的 × 抛出 remove，携带字段与具体值', async () => {
    const wrapper = mountChips({ module: ['订单', 'none'], assignee: ['none'] })

    await chipWithText(wrapper, '未指派模块').find('.filter-chip__x').trigger('click')

    expect(wrapper.emitted('remove')).toHaveLength(1)
    expect(wrapper.emitted('remove')?.[0]?.[0]).toMatchObject({
      key: 'module:none',
      field: 'module',
      label: '模块',
      value: '未指派模块',
      option: 'none',
    })
  })

  it('日期区间 chip 抛出整体字段，关键字 / 逾期同样可移除', async () => {
    const wrapper = mountChips({
      q: 'login',
      createdFrom: '2026-01-01',
      createdTo: '2026-01-31',
      overdue: true,
    })

    await chipWithText(wrapper, '创建日期').find('.filter-chip__x').trigger('click')
    await chipWithText(wrapper, '关键字').find('.filter-chip__x').trigger('click')
    await chipWithText(wrapper, '仅看逾期').find('.filter-chip__x').trigger('click')

    const payloads = wrapper.emitted('remove') ?? []
    expect(payloads).toHaveLength(3)
    expect(payloads[0]?.[0]).toMatchObject({ field: 'createdRange' })
    expect(payloads[1]?.[0]).toMatchObject({ field: 'q' })
    expect(payloads[2]?.[0]).toMatchObject({ field: 'overdue' })
  })

  it('点击「重置」抛出 reset', async () => {
    const wrapper = mountChips({ q: 'login', module: ['订单'] })

    await wrapper.find('.filter-chips__reset').trigger('click')

    expect(wrapper.emitted('reset')).toHaveLength(1)
  })
})
