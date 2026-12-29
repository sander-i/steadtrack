// SPDX-License-Identifier: MIT
import { describe, expect, it } from 'vitest'
import { mount } from '@vue/test-utils'
import RequirementEstimateSummary from './RequirementEstimateSummary.vue'
import {
  REQUIREMENT_ESTIMATE_HINT,
  REQUIREMENT_ESTIMATE_TOOLTIP,
} from './stageEffortValidation'

function mountSummary(estimateHours: number | null | undefined) {
  return mount(RequirementEstimateSummary, { props: { estimateHours } })
}

describe('RequirementEstimateSummary', () => {
  it('只读展示汇总值、自动汇总徽标与口径提示（含 tooltip 文案）', () => {
    const wrapper = mountSummary(13.5)

    expect(wrapper.find('[data-test="requirement-estimate-value"]').text()).toBe('13.5 小时')
    const badge = wrapper.find('[data-test="requirement-estimate-auto"]')
    expect(badge.text()).toBe('自动汇总')
    expect(badge.attributes('title')).toBe(REQUIREMENT_ESTIMATE_TOOLTIP)
    expect(badge.attributes('title')).toContain('包含开发（含自测），自测不重复计入')
    expect(wrapper.find('[data-test="requirement-estimate-hint"]').text()).toBe(
      REQUIREMENT_ESTIMATE_HINT,
    )
    // 组件内不存在任何可编辑输入控件。
    expect(wrapper.find('input').exists()).toBe(false)
    expect(wrapper.find('textarea').exists()).toBe(false)
  })

  it('预估为空时显示占位符，不伪造 0 小时', () => {
    const wrapper = mountSummary(null)
    expect(wrapper.find('[data-test="requirement-estimate-value"]').text()).toBe('—')
    expect(wrapper.find('[data-test="requirement-estimate-auto"]').text()).toBe('自动汇总')
  })

  it('默认为空且 0 小时按真实数值展示', () => {
    const omitted = mount(RequirementEstimateSummary)
    expect(omitted.find('[data-test="requirement-estimate-value"]').text()).toBe('—')

    const zero = mountSummary(0)
    expect(zero.find('[data-test="requirement-estimate-value"]').text()).toBe('0 小时')
  })
})
