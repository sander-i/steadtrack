// SPDX-License-Identifier: MIT
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { nextTick } from 'vue'
import type {
  AiCreateBugFromJobResponse,
  AiSimilarErrorsResponse,
} from '@/api/ai'
import { makeJob } from './aiTestFixtures'

const mocks = vi.hoisted(() => ({
  fetchSimilarAiErrors: vi.fn(),
  createBugFromAiJob: vi.fn(),
  linkBugToAiJobs: vi.fn(),
}))

vi.mock('@/api/ai', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@/api/ai')>()
  return {
    ...actual,
    fetchSimilarAiErrors: mocks.fetchSimilarAiErrors,
    createBugFromAiJob: mocks.createBugFromAiJob,
    linkBugToAiJobs: mocks.linkBugToAiJobs,
  }
})

import AiCreateBugDialog from './AiCreateBugDialog.vue'

function makeSimilarResponse(
  overrides: Partial<AiSimilarErrorsResponse> = {},
): AiSimilarErrorsResponse {
  return {
    jobId: '57',
    projectId: '10',
    projectKey: 'STEADTRACK',
    projectName: 'SteadTrack',
    stage: 'CODING',
    stageLabel: 'AI 开发',
    errorCode: 'AI_PIPELINE_FAILED',
    errorFingerprint: 'a1b2c3d4e5f60718',
    normalizedSummary: "System.IO.IOException: cannot access '<USER_PATH>/<TMP_FILE>'",
    suggestedTitle: "[AI 异常][CODING/AI_PIPELINE_FAILED] System.IO.IOException: cannot access",
    suggestedDescription:
      '## 异常概览\n\n- **归一化指纹**：`a1b2c3d4e5f60718`\n\n## 待修复关联异常任务清单\n\n| 任务 ID | 来源工作项 | 阶段 | 执行器节点 | 发生时间 | 状态 |\n| --- | --- | --- | --- | --- | --- |\n| #57 | STEADTRACK-73 任务一 | AI 开发 | runner-1 | 2026-12-23 13:00:00 | 失败 |\n',
    suggestedSeverity: 'major',
    suggestedPriority: 'P1',
    canCreateBug: true,
    canTakeover: true,
    hasOpenLinkedBug: false,
    openLinkedBugs: [],
    similarJobs: [
      {
        id: '57',
        projectId: '10',
        projectKey: 'STEADTRACK',
        projectName: 'SteadTrack',
        itemId: '101',
        itemKey: 'STEADTRACK-73',
        itemTitle: '任务一',
        itemType: 'REQUIREMENT',
        stage: 'CODING',
        stageLabel: 'AI 开发',
        status: 'FAILED',
        errorCode: 'AI_PIPELINE_FAILED',
        errorSummary: 'WriteAllText 文件锁冲突',
        leaseOwner: 'runner-1',
        occurredAt: '2026-12-23T05:00:00Z',
        createdAt: '2026-12-23T04:55:00Z',
        current: true,
        defaultSelected: true,
        hasOpenLinkedBug: false,
        linkedBugs: [],
      },
      {
        id: '58',
        projectId: '10',
        projectKey: 'STEADTRACK',
        projectName: 'SteadTrack',
        itemId: '102',
        itemKey: 'STEADTRACK-74',
        itemTitle: '任务二',
        itemType: 'REQUIREMENT',
        stage: 'CODING',
        stageLabel: 'AI 开发',
        status: 'FAILED',
        errorCode: 'AI_PIPELINE_FAILED',
        errorSummary: 'WriteAllText 文件锁冲突',
        leaseOwner: 'runner-2',
        occurredAt: '2026-12-23T05:05:00Z',
        createdAt: '2026-12-23T05:01:00Z',
        current: false,
        defaultSelected: true,
        hasOpenLinkedBug: false,
        linkedBugs: [],
      },
    ],
    ...overrides,
  }
}

const stubs = {
  'el-dialog': {
    props: ['modelValue', 'title', 'zIndex'],
    emits: ['update:modelValue'],
    template:
      '<div v-if="modelValue" class="el-dialog" :data-z-index="zIndex"><slot /><div class="el-dialog__footer"><slot name="footer" /></div></div>',
  },
  'el-skeleton': { template: '<div class="el-skeleton" />' },
  'el-alert': {
    props: ['title', 'description', 'type'],
    template: '<div class="el-alert">{{ title }} {{ description }}</div>',
  },
  'el-tag': {
    props: ['type', 'size'],
    template: '<span class="el-tag"><slot /></span>',
  },
  'el-form': { template: '<form><slot /></form>' },
  'el-form-item': { props: ['label'], template: '<div><label>{{ label }}</label><slot /></div>' },
  'el-input': {
    props: ['modelValue', 'type'],
    emits: ['update:modelValue', 'input'],
    template:
      '<textarea v-if="type === \'textarea\'" :value="modelValue" @input="$emit(\'update:modelValue\', $event.target.value); $emit(\'input\', $event.target.value)" /><input v-else :value="modelValue" @input="$emit(\'update:modelValue\', $event.target.value); $emit(\'input\', $event.target.value)" />',
  },
  'el-select': {
    props: ['modelValue'],
    emits: ['update:modelValue', 'change'],
    template:
      '<select :value="modelValue" @change="$emit(\'update:modelValue\', $event.target.value); $emit(\'change\', $event.target.value)"><slot /></select>',
  },
  'el-option': {
    props: ['label', 'value'],
    template: '<option :value="value">{{ label }}</option>',
  },
  'el-button': {
    props: ['disabled', 'loading', 'type', 'size', 'plain', 'text'],
    emits: ['click'],
    template:
      '<button type="button" :disabled="disabled" @click="$emit(\'click\')"><slot /></button>',
  },
}

async function settle(): Promise<void> {
  await flushPromises()
  await nextTick()
  await flushPromises()
}

describe('AiCreateBugDialog', () => {
  beforeEach(() => {
    Object.values(mocks).forEach((fn) => fn.mockReset())
  })

  it('打开弹窗自动预填脱敏标题与描述，支持勾选归并并在失败重试时复用幂等键', async () => {
    mocks.fetchSimilarAiErrors.mockResolvedValue(makeSimilarResponse())
    const createdResp: AiCreateBugFromJobResponse = {
      bug: {
        itemId: '900',
        itemKey: 'STEADTRACK-88',
        projectKey: 'STEADTRACK',
        title: '[AI 异常][CODING/AI_PIPELINE_FAILED] System.IO.IOException',
        stateName: '待办',
        stateCategory: 'todo',
        closed: false,
      },
      linkedJobIds: ['57', '58'],
      takenOverJobIds: [],
      errorFingerprint: 'a1b2c3d4e5f60718',
      idempotentReplay: false,
    }
    mocks.createBugFromAiJob
      .mockRejectedValueOnce(new Error('临时网络超时'))
      .mockResolvedValueOnce(createdResp)

    const wrapper = mount(AiCreateBugDialog, {
      props: {
        modelValue: true,
        job: makeJob({ id: '57', status: 'FAILED' }),
      },
      global: { stubs },
    })
    await settle()

    expect(mocks.fetchSimilarAiErrors).toHaveBeenCalledWith('57', 50)
    expect(wrapper.get('[data-test="ai-create-bug-fingerprint"]').text()).toBe('a1b2c3d4e5f60718')
    expect(wrapper.get('[data-test="ai-similar-selected-count"]').text()).toBe('2')

    // 首次提交失败后，再次点击复用同一个 Idempotency-Key
    await wrapper.get('[data-test="ai-create-bug-submit"]').trigger('click')
    await settle()
    expect(wrapper.get('[data-test="ai-create-bug-submit-error"]').text()).toContain('临时网络超时')

    await wrapper.get('[data-test="ai-create-bug-submit"]').trigger('click')
    await settle()
    expect(mocks.createBugFromAiJob).toHaveBeenCalledTimes(2)
    const firstCall = mocks.createBugFromAiJob.mock.calls[0]?.[1] as {
      idempotencyKey?: string
      linkJobIds: string[]
    }
    const secondCall = mocks.createBugFromAiJob.mock.calls[1]?.[1] as {
      idempotencyKey?: string
      linkJobIds: string[]
    }
    expect(firstCall.idempotencyKey).toBeTruthy()
    expect(secondCall.idempotencyKey).toBe(firstCall.idempotencyKey)
    expect(secondCall.linkJobIds).toEqual(['57', '58'])
    expect(wrapper.emitted('created')?.[0]).toEqual([createdResp, 'create'])
  })

  it('当前异常单已关联未关闭 BUG 时展示防重提示，支持查看、追加关联或显式新建', async () => {
    const existingBug = {
      itemId: '900',
      itemKey: 'STEADTRACK-88',
      projectKey: 'STEADTRACK',
      title: '已有修复单',
      stateName: '处理中',
      stateCategory: 'doing',
      closed: false,
    }
    const base = makeSimilarResponse({
      hasOpenLinkedBug: true,
      openLinkedBugs: [existingBug],
      similarJobs: [
        {
          ...makeSimilarResponse().similarJobs[0]!,
          hasOpenLinkedBug: true,
          linkedBugs: [existingBug],
        },
        makeSimilarResponse().similarJobs[1]!,
      ],
    })
    mocks.fetchSimilarAiErrors.mockResolvedValue(base)
    const linkResp: AiCreateBugFromJobResponse = {
      bug: existingBug,
      linkedJobIds: ['57', '58'],
      takenOverJobIds: [],
      errorFingerprint: 'a1b2c3d4e5f60718',
      idempotentReplay: false,
    }
    mocks.linkBugToAiJobs.mockResolvedValue(linkResp)

    const wrapper = mount(AiCreateBugDialog, {
      props: {
        modelValue: true,
        job: makeJob({ id: '57', status: 'FAILED' }),
      },
      global: { stubs },
    })
    await settle()

    // 默认隐藏新建表单，防止静默重复建单
    expect(wrapper.find('[data-test="ai-create-bug-dup-banner"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="ai-create-bug-form"]').exists()).toBe(false)

    // 点击查看已有修复单触发 peek-bug
    await wrapper.get('[data-test="ai-create-bug-peek-existing"]').trigger('click')
    expect(wrapper.emitted('peek-bug')?.[0]).toEqual(['STEADTRACK-88'])

    // 点击追加关联仅提交尚未关联至 STEADTRACK-88 的新增异常单（58），避免重复计入已关联的 57
    expect(wrapper.get('[data-test="ai-create-bug-append-existing"]').text()).toContain('1 条新增')
    await wrapper.get('[data-test="ai-create-bug-append-existing"]').trigger('click')
    await settle()
    expect(mocks.linkBugToAiJobs).toHaveBeenCalledWith('57', {
      bugItemKey: 'STEADTRACK-88',
      linkJobIds: ['58'],
      takeoverLinked: false,
    })
    expect(wrapper.emitted('created')?.[0]).toEqual([linkResp, 'link'])

    // 点击「仍要新建 BUG 修复单」后显式展开新建表单
    await wrapper.get('[data-test="ai-create-bug-force-new"]').trigger('click')
    await settle()
    expect(wrapper.find('[data-test="ai-create-bug-form"]').exists()).toBe(true)
  })

  it('弹窗层级低于 ItemPeek，支持动态更新描述表格、保护手动编辑内容并校验空选与权限', async () => {
    mocks.fetchSimilarAiErrors.mockResolvedValue(makeSimilarResponse({ canTakeover: false }))

    const wrapper = mount(AiCreateBugDialog, {
      props: {
        modelValue: true,
        job: makeJob({ id: '57', status: 'FAILED' }),
      },
      global: { stubs },
    })
    await settle()

    // 确认 z-index=1100，保证点击预览修复单时 ItemPeek (1200) 展示在弹窗上方
    expect(wrapper.get('.el-dialog').attributes('data-z-index')).toBe('1100')
    expect(
      (wrapper.get('[data-test="ai-create-bug-takeover"]').element as HTMLInputElement).disabled,
    ).toBe(true)

    // 取消勾选 #58 后，未手动改过的描述表格自动移除 #58
    const check58 = wrapper.get('[data-test="ai-similar-check-58"]')
    await check58.setValue(false)
    await settle()
    const descEl = wrapper.get('[data-test="ai-create-bug-description"]').element as HTMLTextAreaElement
    expect(descEl.value).toContain('#57')
    expect(descEl.value).not.toContain('#58')

    // 取消全部勾选：显示提示并禁用提交
    const check57 = wrapper.get('[data-test="ai-similar-check-57"]')
    await check57.setValue(false)
    await settle()
    expect(wrapper.find('[data-test="ai-similar-empty-selection"]').exists()).toBe(true)
    expect(
      (wrapper.get('[data-test="ai-create-bug-submit"]').element as HTMLButtonElement).disabled,
    ).toBe(true)

    // 手动编辑描述后恢复默认勾选，不覆盖用户输入
    await wrapper.get('[data-test="ai-create-bug-description"]').setValue('人工手写描述正文')
    await wrapper.get('[data-test="ai-similar-select-default"]').trigger('click')
    await settle()
    expect(descEl.value).toBe('人工手写描述正文')
    expect(wrapper.get('[data-test="ai-similar-selected-count"]').text()).toBe('2')
  })

  it('加载失败支持重试，无建单权限时禁用提交并展示提示', async () => {
    mocks.fetchSimilarAiErrors
      .mockRejectedValueOnce(new Error('服务繁忙'))
      .mockResolvedValueOnce(makeSimilarResponse({ canCreateBug: false }))

    const wrapper = mount(AiCreateBugDialog, {
      props: {
        modelValue: true,
        job: makeJob({ id: '57', status: 'FAILED' }),
      },
      global: { stubs },
    })
    await settle()

    expect(wrapper.get('[data-test="ai-create-bug-load-error"]').text()).toContain('服务繁忙')
    await wrapper.get('[data-test="ai-create-bug-retry-load"]').trigger('click')
    await settle()

    expect(wrapper.find('[data-test="ai-create-bug-no-permission"]').exists()).toBe(true)
    expect(
      (wrapper.get('[data-test="ai-create-bug-submit"]').element as HTMLButtonElement).disabled,
    ).toBe(true)
  })
})
