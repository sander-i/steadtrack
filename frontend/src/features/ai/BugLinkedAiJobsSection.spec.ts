// SPDX-License-Identifier: MIT
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { defineComponent, h, nextTick } from 'vue'
import { QueryClient, VueQueryPlugin } from '@tanstack/vue-query'
import { ApiError } from '@/api/types'
import type { AiLinkedAiJobsResponse } from '@/api/ai'
import { makeJob } from './aiTestFixtures'

const mocks = vi.hoisted(() => ({
  fetchWorkItemLinkedAiJobs: vi.fn(),
  retryAiJob: vi.fn(),
  confirm: vi.fn(),
  prompt: vi.fn(),
  success: vi.fn(),
  warning: vi.fn(),
  error: vi.fn(),
}))

vi.mock('@/api/ai', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@/api/ai')>()
  return {
    ...actual,
    fetchWorkItemLinkedAiJobs: mocks.fetchWorkItemLinkedAiJobs,
    retryAiJob: mocks.retryAiJob,
  }
})

vi.mock('element-plus', async () => {
  const actual = await vi.importActual<typeof import('element-plus')>('element-plus')
  return {
    ...actual,
    ElMessage: { success: mocks.success, warning: mocks.warning, error: mocks.error },
    ElMessageBox: { confirm: mocks.confirm, prompt: mocks.prompt },
  }
})

vi.mock('vue-router', () => ({
  RouterLink: defineComponent({
    name: 'RouterLink',
    props: { to: { type: [String, Object], default: '' } },
    setup(_props, { slots }) {
      return () => h('a', slots.default?.())
    },
  }),
}))

import BugLinkedAiJobsSection from './BugLinkedAiJobsSection.vue'

const stubs = {
  'el-alert': {
    props: ['title', 'type'],
    template: '<div class="el-alert">{{ title }}</div>',
  },
  'el-tag': {
    props: ['type', 'size'],
    template: '<span class="el-tag"><slot /></span>',
  },
  'el-button': {
    props: ['disabled', 'loading', 'type', 'size', 'plain'],
    emits: ['click'],
    template:
      '<button type="button" :disabled="disabled" @click="$emit(\'click\')"><slot /></button>',
  },
}

async function mountSection(props: {
  itemKey: string
  itemStateCategory: string
  projectArchived?: boolean
}) {
  const queryClient = new QueryClient({
    defaultOptions: { queries: { retry: false }, mutations: { retry: false } },
  })
  const wrapper = mount(BugLinkedAiJobsSection, {
    props,
    global: {
      plugins: [[VueQueryPlugin, { queryClient }]],
      stubs,
    },
  })
  await flushPromises()
  await nextTick()
  await flushPromises()
  return { wrapper, queryClient }
}

describe('BugLinkedAiJobsSection', () => {
  beforeEach(() => {
    Object.values(mocks).forEach((fn) => fn.mockReset())
  })

  it('无关联异常任务或 AI 开关关闭（7001）时静默隐藏', async () => {
    mocks.fetchWorkItemLinkedAiJobs.mockResolvedValueOnce({
      bugItemKey: 'STEADTRACK-88',
      bugStateName: '待办',
      bugStateCategory: 'todo',
      bugCompleted: false,
      canManageAi: true,
      retryableCount: 0,
      jobs: [],
    } satisfies AiLinkedAiJobsResponse)

    const { wrapper } = await mountSection({
      itemKey: 'STEADTRACK-88',
      itemStateCategory: 'todo',
    })
    expect(wrapper.find('[data-test="bug-linked-ai-jobs-section"]').exists()).toBe(false)

    mocks.fetchWorkItemLinkedAiJobs.mockRejectedValueOnce(
      new ApiError({ code: 7001, message: 'disabled', status: 403 }),
    )
    const disabledRes = await mountSection({
      itemKey: 'STEADTRACK-89',
      itemStateCategory: 'done',
    })
    expect(disabledRes.wrapper.find('[data-test="bug-linked-ai-jobs-section"]').exists()).toBe(false)
  })

  it('BUG 完成后展示闭环提示并支持单条与一键批量重试', async () => {
    const failedJob1 = makeJob({
      id: '57',
      itemKey: 'STEADTRACK-73',
      itemTitle: '异常单 1',
      status: 'FAILED',
      canRetry: true,
      errorCode: 'AI_PIPELINE_FAILED',
      errorMessage: 'WriteAllText 冲突',
    })
    const failedJob2 = makeJob({
      id: '58',
      itemKey: 'STEADTRACK-74',
      itemTitle: '异常单 2',
      status: 'FAILED',
      canRetry: true,
      errorCode: 'AI_PIPELINE_FAILED',
      errorMessage: 'WriteAllText 冲突',
    })
    mocks.fetchWorkItemLinkedAiJobs.mockResolvedValue({
      bugItemKey: 'STEADTRACK-88',
      bugStateName: '已完成',
      bugStateCategory: 'done',
      bugCompleted: true,
      canManageAi: true,
      retryableCount: 2,
      jobs: [failedJob1, failedJob2],
    } satisfies AiLinkedAiJobsResponse)
    mocks.confirm.mockResolvedValue('confirm')
    mocks.retryAiJob.mockResolvedValue(makeJob({ id: '99', status: 'QUEUED' }))

    const { wrapper } = await mountSection({
      itemKey: 'STEADTRACK-88',
      itemStateCategory: 'done',
    })

    expect(wrapper.get('[data-test="bug-linked-ai-jobs-count"]').text()).toBe('2')
    expect(wrapper.find('[data-test="bug-linked-ai-done-banner"]').exists()).toBe(true)

    await wrapper.get('[data-test="bug-linked-ai-batch-retry"]').trigger('click')
    await flushPromises()
    await nextTick()

    expect(mocks.confirm).toHaveBeenCalledTimes(1)
    expect(mocks.retryAiJob).toHaveBeenCalledTimes(2)
    expect(mocks.retryAiJob).toHaveBeenNthCalledWith(
      1,
      '57',
      expect.objectContaining({ feedback: expect.stringContaining('STEADTRACK-88') }),
    )
    expect(mocks.retryAiJob).toHaveBeenNthCalledWith(
      2,
      '58',
      expect.objectContaining({ feedback: expect.stringContaining('STEADTRACK-88') }),
    )
    expect(mocks.success).toHaveBeenCalledWith('已批量发起 2 条异常任务重试')
  })

  it('BUG 未完成、无 AI 管理权限或项目已归档时仅展示列表不提供重试操作', async () => {
    const failedJob = makeJob({
      id: '57',
      itemKey: 'STEADTRACK-73',
      status: 'FAILED',
      canRetry: true,
    })
    mocks.fetchWorkItemLinkedAiJobs.mockResolvedValue({
      bugItemKey: 'STEADTRACK-88',
      bugStateName: '处理中',
      bugStateCategory: 'doing',
      bugCompleted: false,
      canManageAi: true,
      retryableCount: 1,
      jobs: [failedJob],
    } satisfies AiLinkedAiJobsResponse)

    const { wrapper: doingWrapper } = await mountSection({
      itemKey: 'STEADTRACK-88',
      itemStateCategory: 'doing',
    })
    expect(doingWrapper.find('[data-test="bug-linked-ai-jobs-section"]').exists()).toBe(true)
    expect(doingWrapper.find('[data-test="bug-linked-ai-done-banner"]').exists()).toBe(false)
    expect(doingWrapper.find('[data-test="bug-linked-ai-batch-retry"]').exists()).toBe(false)
    expect(doingWrapper.find('[data-test="bug-linked-ai-retry-btn"]').exists()).toBe(false)

    // 已完成但项目已归档，仍隐藏重试按钮
    mocks.fetchWorkItemLinkedAiJobs.mockResolvedValue({
      bugItemKey: 'STEADTRACK-89',
      bugStateName: '已完成',
      bugStateCategory: 'done',
      bugCompleted: true,
      canManageAi: true,
      retryableCount: 1,
      jobs: [failedJob],
    } satisfies AiLinkedAiJobsResponse)
    const { wrapper: archivedWrapper } = await mountSection({
      itemKey: 'STEADTRACK-89',
      itemStateCategory: 'done',
      projectArchived: true,
    })
    expect(archivedWrapper.find('[data-test="bug-linked-ai-batch-retry"]').exists()).toBe(false)
    expect(archivedWrapper.find('[data-test="bug-linked-ai-retry-btn"]').exists()).toBe(false)
  })

  it('支持单条重试确认与批量重试部分失败汇总提示', async () => {
    const failedJob1 = makeJob({ id: '57', itemKey: 'STEADTRACK-73', status: 'FAILED', canRetry: true })
    const failedJob2 = makeJob({ id: '58', itemKey: 'STEADTRACK-74', status: 'FAILED', canRetry: true })
    mocks.fetchWorkItemLinkedAiJobs.mockResolvedValue({
      bugItemKey: 'STEADTRACK-88',
      bugStateName: '已完成',
      bugStateCategory: 'done',
      bugCompleted: true,
      canManageAi: true,
      retryableCount: 2,
      jobs: [failedJob1, failedJob2],
    } satisfies AiLinkedAiJobsResponse)

    const { wrapper } = await mountSection({
      itemKey: 'STEADTRACK-88',
      itemStateCategory: 'done',
    })

    // 取消单条确认弹窗不触发接口
    mocks.prompt.mockRejectedValueOnce('cancel')
    await wrapper.findAll('[data-test="bug-linked-ai-retry-btn"]')[0]!.trigger('click')
    await flushPromises()
    expect(mocks.retryAiJob).not.toHaveBeenCalled()

    // 确认单条重试传递反馈
    mocks.prompt.mockResolvedValueOnce({ value: '已修复锁冲突，重试' })
    mocks.retryAiJob.mockResolvedValueOnce(makeJob({ id: '100', status: 'QUEUED' }))
    await wrapper.findAll('[data-test="bug-linked-ai-retry-btn"]')[0]!.trigger('click')
    await flushPromises()
    await nextTick()
    expect(mocks.retryAiJob).toHaveBeenCalledWith(
      '57',
      expect.objectContaining({ feedback: '已修复锁冲突，重试' }),
    )
    expect(mocks.success).toHaveBeenCalledWith('已为任务 #57 创建重试任务')

    // 批量重试部分失败汇总提示
    mocks.confirm.mockResolvedValueOnce('confirm')
    mocks.retryAiJob
      .mockResolvedValueOnce(makeJob({ id: '101', status: 'QUEUED' }))
      .mockRejectedValueOnce(new Error('已有活动任务'))
    await wrapper.get('[data-test="bug-linked-ai-batch-retry"]').trigger('click')
    await flushPromises()
    await nextTick()

    expect(mocks.warning).toHaveBeenCalledWith('已发起 1 条重试，1 条未触发')
    expect(wrapper.get('[data-test="bug-linked-ai-action-error"]').text()).toContain('#58')
    expect(wrapper.get('[data-test="bug-linked-ai-action-error"]').text()).toContain('已有活动任务')
  })

  it('BUG 状态在已完成与处理中之间切换时实时同步重试入口并重拉关联列表', async () => {
    const failedJob = makeJob({ id: '57', itemKey: 'STEADTRACK-73', status: 'FAILED', canRetry: true })
    mocks.fetchWorkItemLinkedAiJobs.mockResolvedValue({
      bugItemKey: 'STEADTRACK-88',
      bugStateName: '已完成',
      bugStateCategory: 'done',
      bugCompleted: true,
      canManageAi: true,
      retryableCount: 1,
      jobs: [failedJob],
    } satisfies AiLinkedAiJobsResponse)

    const { wrapper } = await mountSection({
      itemKey: 'STEADTRACK-88',
      itemStateCategory: 'done',
    })
    expect(wrapper.find('[data-test="bug-linked-ai-done-banner"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="bug-linked-ai-batch-retry"]').exists()).toBe(true)
    expect(mocks.fetchWorkItemLinkedAiJobs).toHaveBeenCalledTimes(1)

    // 即使后端旧缓存仍返回 bugCompleted=true，BUG 重开为 doing 后必须立即收敛隐藏完成提示与重试入口
    await wrapper.setProps({ itemStateCategory: 'doing' })
    await flushPromises()
    await nextTick()
    expect(wrapper.find('[data-test="bug-linked-ai-done-banner"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="bug-linked-ai-batch-retry"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="bug-linked-ai-retry-btn"]').exists()).toBe(false)
    expect(mocks.fetchWorkItemLinkedAiJobs).toHaveBeenCalledTimes(2)

    // 再次切回 done 时重新拉取并开放重试
    await wrapper.setProps({ itemStateCategory: 'done' })
    await flushPromises()
    await nextTick()
    expect(wrapper.find('[data-test="bug-linked-ai-done-banner"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="bug-linked-ai-batch-retry"]').exists()).toBe(true)
    expect(mocks.fetchWorkItemLinkedAiJobs).toHaveBeenCalledTimes(3)
  })
})
