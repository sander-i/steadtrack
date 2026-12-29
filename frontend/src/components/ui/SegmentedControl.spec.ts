// SPDX-License-Identifier: MIT
import { describe, expect, it } from 'vitest'
import { mount } from '@vue/test-utils'
import { nextTick } from 'vue'
import SegmentedControl from './SegmentedControl.vue'

describe('SegmentedControl', () => {
  it('渲染选项与角标，点击触发 update:modelValue 与 change', async () => {
    const wrapper = mount(SegmentedControl, {
      props: {
        modelValue: 'dashboard',
        ariaLabel: '工作台视图',
        listDataTest: 'seg-list',
        options: [
          { value: 'dashboard', label: 'Dashboard', dataTest: 'seg-dash' },
          { value: 'todo', label: '我的待办', badge: 5, badgeTone: 'warn', dataTest: 'seg-todo' },
        ],
      },
    })

    expect(wrapper.get('[data-test="seg-dash"]').attributes('aria-selected')).toBe('true')
    expect(wrapper.get('[data-test="seg-todo"]').text()).toContain('5')

    await wrapper.get('[data-test="seg-todo"]').trigger('click')
    expect(wrapper.emitted('update:modelValue')?.[0]).toEqual(['todo'])
    expect(wrapper.emitted('change')?.[0]).toEqual(['todo'])

    // 再次点击当前激活项不重复派发事件
    await wrapper.setProps({ modelValue: 'todo' })
    await nextTick()
    await wrapper.get('[data-test="seg-todo"]').trigger('click')
    expect(wrapper.emitted('change')).toHaveLength(1)
  })
})
