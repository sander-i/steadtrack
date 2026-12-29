// SPDX-License-Identifier: MIT
import { describe, expect, it } from 'vitest'
import { mount } from '@vue/test-utils'
import AiProjectCronOverview from './AiProjectCronOverview.vue'
import { makeProjectCronSetting } from './aiTestFixtures'

const stubs = {
  'el-empty': {
    props: ['description'],
    template: '<div class="el-empty">{{ description }}</div>',
  },
  'el-tag': {
    props: ['type', 'size'],
    template: '<span class="el-tag"><slot /></span>',
  },
}

describe('AiProjectCronOverview', () => {
  it('无配置时展示空态', () => {
    const wrapper = mount(AiProjectCronOverview, {
      props: { settings: [] },
      global: { stubs },
    })
    expect(wrapper.find('[data-test="ai-cron-overview-empty"]').text()).toContain(
      '暂无项目定时配置',
    )
    expect(wrapper.find('[data-test="ai-cron-overview-row"]').exists()).toBe(false)
  })

  it('展示项目、配置模式、生效来源、定时开关、表达式中文描述与最近更新', () => {
    const settings = [
      makeProjectCronSetting({
        projectKey: 'PAY',
        projectName: '支付网关',
        configMode: 'CUSTOM',
        effectiveSource: 'CUSTOM',
        cronEnabled: true,
        cronExpression: '0 30 9 * * 1-5',
        updatedByName: '张三',
        updatedAt: '2026-12-17T02:00:00Z',
      }),
      makeProjectCronSetting({
        projectId: '2',
        projectKey: 'NAV',
        projectName: '',
        configMode: 'CUSTOM',
        effectiveSource: 'GLOBAL',
        cronEnabled: false,
        cronExpression: '',
        updatedByName: null,
        updatedBy: 'u9',
        updatedAt: null,
      }),
      makeProjectCronSetting({
        projectId: '3',
        projectKey: 'OPS',
        projectName: '运维平台',
        configMode: 'GLOBAL',
        effectiveSource: 'GLOBAL',
        cronEnabled: false,
        cronExpression: '0 0 2 * * *',
        updatedByName: null,
        updatedBy: null,
      }),
    ]
    const wrapper = mount(AiProjectCronOverview, {
      props: { settings },
      global: { stubs },
    })

    const rows = wrapper.findAll('[data-test="ai-cron-overview-row"]')
    expect(rows).toHaveLength(3)
    expect(wrapper.find('[data-test="ai-cron-overview-empty"]').exists()).toBe(false)

    const pay = rows[0]!
    expect(pay.find('.cron-project__name').text()).toBe('支付网关')
    expect(pay.find('.cron-project__name').attributes('href')).toBe('/projects/PAY/settings')
    expect(pay.find('[data-test="ai-cron-overview-project-key"]').text()).toBe('PAY')
    expect(pay.find('[data-test="ai-cron-overview-mode"]').text()).toBe('项目自定义（CUSTOM）')
    expect(pay.find('[data-test="ai-cron-overview-effective-source"]').exists()).toBe(false)
    expect(pay.find('[data-test="ai-cron-overview-enabled"]').text()).toBe('已开启')
    expect(pay.find('[data-test="ai-cron-overview-expression"]').text()).toBe('0 30 9 * * 1-5')
    expect(pay.find('[data-test="ai-cron-overview-description"]').text()).toBe('工作日 09:30')
    expect(pay.find('[data-test="ai-cron-overview-updater"]').text()).toBe('张三')
    expect(pay.find('[data-test="ai-cron-overview-updated-at"]').text()).toBe('2026-12-17 10:00')

    const nav = rows[1]!
    expect(nav.find('.cron-project__name').text()).toBe('NAV')
    expect(nav.find('[data-test="ai-cron-overview-effective-source"]').text()).toContain(
      '生效来源：继承全局配置（GLOBAL）',
    )
    expect(nav.find('[data-test="ai-cron-overview-enabled"]').text()).toBe('未开启')
    expect(nav.find('[data-test="ai-cron-overview-expression"]').text()).toBe('—')
    expect(nav.find('[data-test="ai-cron-overview-description"]').text()).toBe('—')
    expect(nav.find('[data-test="ai-cron-overview-updater"]').text()).toBe('u9')
    expect(nav.find('[data-test="ai-cron-overview-updated-at"]').text()).toBe('—')

    const ops = rows[2]!
    expect(ops.find('[data-test="ai-cron-overview-mode"]').text()).toBe('继承全局配置（GLOBAL）')
    expect(ops.find('[data-test="ai-cron-overview-description"]').text()).toBe('每天 02:00')
    expect(ops.find('[data-test="ai-cron-overview-updater"]').text()).toBe('—')
  })

  it('支持顶部胶囊筛选（已开启 / 自定义覆盖 / 未开启 / 全部）与默认基线 Cron 展示', async () => {
    const settings = [
      makeProjectCronSetting({ projectKey: 'PAY', configMode: 'CUSTOM', cronEnabled: true }),
      makeProjectCronSetting({ projectId: '2', projectKey: 'NAV', configMode: 'CUSTOM', cronEnabled: false }),
      makeProjectCronSetting({ projectId: '3', projectKey: 'OPS', configMode: 'GLOBAL', cronEnabled: false }),
    ]
    const wrapper = mount(AiProjectCronOverview, {
      props: { settings, baselineCron: '0 0 3 * * *' },
      global: { stubs },
    })

    expect(wrapper.get('[data-test="ai-cron-baseline"]').text()).toContain('0 0 3 * * *')
    expect(wrapper.findAll('[data-test="ai-cron-overview-row"]')).toHaveLength(3)

    await wrapper.get('[data-test="ai-cron-filter-ON"]').trigger('click')
    expect(wrapper.findAll('[data-test="ai-cron-overview-row"]')).toHaveLength(1)

    await wrapper.get('[data-test="ai-cron-filter-CUSTOM"]').trigger('click')
    expect(wrapper.findAll('[data-test="ai-cron-overview-row"]')).toHaveLength(2)

    await wrapper.get('[data-test="ai-cron-filter-OFF"]').trigger('click')
    expect(wrapper.findAll('[data-test="ai-cron-overview-row"]')).toHaveLength(2)

    await wrapper.get('[data-test="ai-cron-filter-ALL"]').trigger('click')
    expect(wrapper.findAll('[data-test="ai-cron-overview-row"]')).toHaveLength(3)
  })
})
