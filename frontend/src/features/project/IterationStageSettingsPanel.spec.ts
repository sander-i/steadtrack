// SPDX-License-Identifier: MIT
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { computed, nextTick } from 'vue'
import { QueryClient, VueQueryPlugin } from '@tanstack/vue-query'
import type { IterationStageSettingsRecord } from '@/api/iterations'
import { iterationKeys, iterationStageKeys } from '@/api/queryKeys'

const mocks = vi.hoisted(() => ({
  listIterationStageSettings: vi.fn(),
  updateIterationStageSettings: vi.fn(),
  msgSuccess: vi.fn(),
}))

vi.mock('@/api/iterations', () => ({
  listIterationStageSettings: mocks.listIterationStageSettings,
  updateIterationStageSettings: mocks.updateIterationStageSettings,
}))

vi.mock('@/features/project/useProjectContext', () => ({
  useProjectContext: () => ({
    projectKey: computed(() => 'PAY'),
  }),
}))

vi.mock('element-plus', async () => {
  const actual = await vi.importActual<typeof import('element-plus')>('element-plus')
  return {
    ...actual,
    ElMessage: { success: mocks.msgSuccess, error: vi.fn(), warning: vi.fn(), info: vi.fn() },
  }
})

import IterationStageSettingsPanel from './IterationStageSettingsPanel.vue'

const stubs = {
  'el-button': {
    props: ['disabled', 'loading'],
    emits: ['click'],
    template: '<button :disabled="disabled" @click="$emit(\'click\')"><slot /></button>',
  },
  'el-alert': {
    props: ['title'],
    template: '<div class="alert">{{ title }}</div>',
  },
  'el-switch': {
    props: ['modelValue', 'disabled'],
    emits: ['change'],
    template:
      '<button class="switch" :disabled="disabled" :data-checked="String(!!modelValue)" @click="$emit(\'change\', !modelValue)" />',
  },
}

function settings(disabled: string[] = [], version = '1'): IterationStageSettingsRecord {
  const labels: Record<string, string> = {
    DEV: '开发',
    SELF_TEST: '自测',
    INTEGRATION_TEST: '集成测试',
    PRODUCT_ACCEPTANCE: '用户/产品验收',
    PRE_RELEASE_VERIFY: '预发验证',
    GRAY: '灰度',
    RELEASED: '上线',
  }
  return {
    version,
    stages: Object.entries(labels).map(([code, label], index) => ({
      stageCode: code,
      label,
      order: index + 1,
      enabled: !disabled.includes(code),
    })),
  }
}

function mountPanel(canManage: boolean) {
  const queryClient = new QueryClient({
    defaultOptions: { queries: { retry: false }, mutations: { retry: false } },
  })
  const invalidateSpy = vi.spyOn(queryClient, 'invalidateQueries')
  const wrapper = mount(IterationStageSettingsPanel, {
    props: { canManage },
    global: {
      plugins: [[VueQueryPlugin, { queryClient }]],
      stubs,
    },
  })
  return { wrapper, invalidateSpy }
}

async function settle(): Promise<void> {
  await flushPromises()
  await nextTick()
}

describe('IterationStageSettingsPanel', () => {
  beforeEach(() => {
    for (const mock of Object.values(mocks)) {
      mock.mockReset()
    }
    mocks.listIterationStageSettings.mockResolvedValue(settings())
  })

  it('按固定七阶段顺序渲染阶段行与开关', async () => {
    const { wrapper } = mountPanel(true)
    await settle()

    const rows = wrapper.findAll('[data-test^="stage-row-"]')
    expect(rows.map((row) => row.attributes('data-test'))).toEqual([
      'stage-row-DEV',
      'stage-row-SELF_TEST',
      'stage-row-INTEGRATION_TEST',
      'stage-row-PRODUCT_ACCEPTANCE',
      'stage-row-PRE_RELEASE_VERIFY',
      'stage-row-GRAY',
      'stage-row-RELEASED',
    ])
    expect(wrapper.text()).toContain('用户/产品验收')
  })

  it('开关切换后保存：提交全部阶段 payload 并携带当前版本', async () => {
    mocks.updateIterationStageSettings.mockResolvedValue(settings(['GRAY'], '2'))
    const { wrapper, invalidateSpy } = mountPanel(true)
    await settle()

    await wrapper.get('[data-test="stage-toggle-GRAY"]').trigger('click')
    await settle()
    await wrapper.get('[data-test="stage-save"]').trigger('click')
    await settle()

    expect(mocks.updateIterationStageSettings).toHaveBeenCalledWith('PAY', '1', [
      { stageCode: 'DEV', enabled: true },
      { stageCode: 'SELF_TEST', enabled: true },
      { stageCode: 'INTEGRATION_TEST', enabled: true },
      { stageCode: 'PRODUCT_ACCEPTANCE', enabled: true },
      { stageCode: 'PRE_RELEASE_VERIFY', enabled: true },
      { stageCode: 'GRAY', enabled: false },
      { stageCode: 'RELEASED', enabled: true },
    ])
    expect(mocks.msgSuccess).toHaveBeenCalledWith('迭代阶段设置已保存')
    expect(invalidateSpy).toHaveBeenCalledWith({ queryKey: iterationStageKeys.all('PAY') })
    expect(invalidateSpy).toHaveBeenCalledWith({ queryKey: iterationKeys.all('PAY') })
  })

  it('全部关闭时拦截保存并提示至少启用一个迭代阶段', async () => {
    const { wrapper } = mountPanel(true)
    await settle()

    for (const code of [
      'DEV',
      'SELF_TEST',
      'INTEGRATION_TEST',
      'PRODUCT_ACCEPTANCE',
      'PRE_RELEASE_VERIFY',
      'GRAY',
      'RELEASED',
    ]) {
      await wrapper.get(`[data-test="stage-toggle-${code}"]`).trigger('click')
    }
    await settle()
    await wrapper.get('[data-test="stage-save"]').trigger('click')
    await settle()

    expect(wrapper.find('[data-test="stage-error"]').text()).toContain('至少启用一个迭代阶段')
    expect(mocks.updateIterationStageSettings).not.toHaveBeenCalled()
  })

  it('只读角色隐藏保存按钮并禁用开关', async () => {
    const { wrapper } = mountPanel(false)
    await settle()

    expect(wrapper.find('[data-test="stage-save"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="stage-toggle-DEV"]').attributes('disabled')).toBeDefined()
    expect(wrapper.text()).toContain('仅管理员 / 负责人可修改迭代阶段')
  })
})
