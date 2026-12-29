// SPDX-License-Identifier: MIT
import { describe, expect, it } from 'vitest'
import { mount } from '@vue/test-utils'
import { nextTick } from 'vue'
import { makeJob, makeJobEvent } from './aiTestFixtures'
import AiJobTimeline from './AiJobTimeline.vue'

const stubs = {
  'el-tag': {
    props: ['type', 'size'],
    template: '<span class="el-tag"><slot /></span>',
  },
  'el-alert': {
    props: ['title', 'type'],
    template: '<div class="el-alert">{{ title }}</div>',
  },
}

function mountTimeline(props: Record<string, unknown>) {
  return mount(AiJobTimeline, {
    props: { job: null, jobs: [], selectedJobId: null, loading: false, ...props },
    global: { stubs },
  })
}

describe('AiJobTimeline', () => {
  it('无任务时展示空态，不展示历史任务', async () => {
    const onlyOne = makeJob({ id: '1' })
    const wrapper = mountTimeline({ job: null, jobs: [onlyOne] })
    await nextTick()

    expect(wrapper.find('[data-test="ai-job-empty"]').text()).toContain('暂无 AI 任务记录')
    expect(wrapper.find('[data-test="ai-job-history"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="ai-job-status"]').exists()).toBe(false)
  })

  it('历史任务切换：高亮当前任务，仅点击非当前任务时 emit select', async () => {
    const first = makeJob({
      id: '1',
      stageLabel: 'AI 开发',
      status: 'FAILED',
      createdAt: '2026-12-18T01:00:00Z',
    })
    const second = makeJob({
      id: '2',
      stageLabel: 'AI 测试',
      status: 'RUNNING',
      createdAt: '2026-12-18T02:00:00Z',
    })
    const wrapper = mountTimeline({ job: second, jobs: [first, second] })
    await nextTick()

    const items = wrapper.findAll('[data-test="ai-job-history-item"]')
    expect(items).toHaveLength(2)
    expect(items[0]!.classes()).not.toContain('job-history__item--active')
    expect(items[1]!.classes()).toContain('job-history__item--active')
    expect(items[1]!.text()).toContain('AI 测试')
    expect(items[1]!.text()).toContain('执行中')
    expect(items[1]!.text()).toContain('2026-12-18 10:00')

    await items[1]!.trigger('click')
    expect(wrapper.emitted('select')).toBeUndefined()
    await items[0]!.trigger('click')
    expect(wrapper.emitted('select')?.[0]).toEqual(['1'])
  })

  it('selectedJobId 指定历史高亮；单条任务不显示历史区', async () => {
    const first = makeJob({ id: '1' })
    const second = makeJob({ id: '2' })
    const wrapper = mountTimeline({
      job: second,
      jobs: [first, second],
      selectedJobId: '1',
    })
    await nextTick()
    const items = wrapper.findAll('[data-test="ai-job-history-item"]')
    expect(items[0]!.classes()).toContain('job-history__item--active')
    expect(items[1]!.classes()).not.toContain('job-history__item--active')
    await items[1]!.trigger('click')
    expect(wrapper.emitted('select')?.[0]).toEqual(['2'])
    wrapper.unmount()

    const single = mountTimeline({ job: first, jobs: [first] })
    await nextTick()
    expect(single.find('[data-test="ai-job-history"]').exists()).toBe(false)
  })

  it('展示状态、取消请求、错误、尝试次数、执行器、耗时、摘要与日志摘要', async () => {
    const job = makeJob({
      id: '9',
      status: 'RUNNING',
      stageLabel: 'AI 开发',
      cancelRequested: true,
      cancellationReason: '用户取消',
      errorMessage: '执行失败：测试不通过',
      attempt: 2,
      retryCount: 1,
      targetNode: 'win-gemini',
      leaseOwner: 'runner-1',
      elapsedSeconds: '90',
      eventSummary: '最新事件摘要',
      events: [
        makeJobEvent({
          id: 'e1',
          seq: 1,
          eventType: 'STAGE_STARTED',
          message: '阶段开始',
          data: { logTail: '事件日志 1' },
          createdAt: '2026-12-18T02:00:00Z',
        }),
        makeJobEvent({
          id: 'e2',
          seq: 2,
          eventType: 'LOG',
          message: '阶段执行中',
          data: { logTail: '事件日志 2' },
          createdAt: '2026-12-18T02:01:00Z',
        }),
      ],
      result: { summary: '结果摘要', logTail: '结果日志摘要' },
    })
    const wrapper = mountTimeline({ job, jobs: [job], loading: true })
    await nextTick()

    expect(wrapper.find('[data-test="ai-job-loading"]').text()).toBe('加载详情中…')
    expect(wrapper.find('[data-test="ai-job-status"]').text()).toBe('执行中')
    expect(wrapper.find('[data-test="ai-job-cancel-requested"]').text()).toBe(
      '已请求取消任务：用户取消，等待执行器停止。',
    )
    expect(wrapper.find('[data-test="ai-job-error"]').text()).toBe('执行失败：测试不通过')
    expect(wrapper.find('[data-test="ai-job-attempt"]').text()).toBe('第 2 次尝试 · 重试 1 次')
    expect(wrapper.find('[data-test="ai-job-target-node"]').text()).toBe('win-gemini')
    expect(wrapper.find('[data-test="ai-job-executor"]').text()).toBe('runner-1')
    expect(wrapper.find('[data-test="ai-job-elapsed"]').text()).toBe('1 分 30 秒')
    expect(wrapper.find('[data-test="ai-job-summary"]').text()).toContain('最新事件摘要')
    expect(wrapper.find('[data-test="ai-job-log-tail"]').text()).toBe('结果日志摘要')
    expect(wrapper.find('[data-test="ai-job-summary"]').text()).not.toContain('结果摘要')

    expect(wrapper.find('[data-test="ai-timeline"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="ai-timeline-toggle"]').text()).toBe('展开事件时间线（2）')

    await wrapper.find('[data-test="ai-timeline-toggle"]').trigger('click')
    await nextTick()

    expect(wrapper.find('[data-test="ai-timeline-toggle"]').text()).toBe('收起事件时间线')
    const events = wrapper.findAll('[data-test="ai-timeline-event"]')
    expect(events).toHaveLength(2)
    expect(events[1]!.text()).toContain('LOG')
    expect(events[1]!.text()).toContain('#2 · 2026-12-18 10:01')
    expect(events[1]!.text()).toContain('阶段执行中')
    expect(events[1]!.find('.job-event__log').text()).toBe('事件日志 2')
  })

  it('摘要与日志回退：优先结果字段，再回退事件字段', async () => {
    const job = makeJob({
      id: '10',
      eventSummary: null,
      events: [
        makeJobEvent({ id: 'e1', data: { logTail: '事件日志 A' } }),
        makeJobEvent({ id: 'e2', data: { other: 'no log' } }),
      ],
      result: { message: '结果消息' },
    })
    const wrapper = mountTimeline({ job })
    await nextTick()

    expect(wrapper.find('[data-test="ai-job-summary"]').text()).toContain('结果消息')
    expect(wrapper.find('[data-test="ai-job-log-tail"]').text()).toBe('事件日志 A')
    wrapper.unmount()

    const noSummary = mountTimeline({
      job: makeJob({ id: '11', eventSummary: null, events: [], result: {} }),
    })
    await nextTick()
    expect(noSummary.find('[data-test="ai-job-summary"]').exists()).toBe(false)
    expect(noSummary.find('[data-test="ai-job-log-section"]').exists()).toBe(false)
  })

  it('事件时间线为空时展示空态', async () => {
    const wrapper = mountTimeline({ job: makeJob({ id: '12', events: [] }) })
    await nextTick()

    await wrapper.find('[data-test="ai-timeline-toggle"]').trigger('click')
    await nextTick()
    expect(wrapper.find('[data-test="ai-timeline-toggle"]').text()).toBe('收起事件时间线')
    expect(wrapper.find('[data-test="ai-timeline-empty"]').text()).toBe('暂无事件记录')
  })

  it('切换任务后时间线重新收起', async () => {
    const first = makeJob({
      id: '1',
      events: [makeJobEvent({ id: 'e1', jobId: '1' })],
    })
    const second = makeJob({
      id: '2',
      events: [makeJobEvent({ id: 'e2', jobId: '2' })],
    })
    const wrapper = mountTimeline({ job: first, jobs: [first, second] })
    await nextTick()

    await wrapper.find('[data-test="ai-timeline-toggle"]').trigger('click')
    await nextTick()
    expect(wrapper.find('[data-test="ai-timeline"]').exists()).toBe(true)

    await wrapper.setProps({ job: second })
    await nextTick()
    expect(wrapper.find('[data-test="ai-timeline"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="ai-timeline-toggle"]').text()).toBe('展开事件时间线（1）')
    expect(wrapper.find('[data-test="ai-job-timeline"]').text()).toContain('任务 #2')
  })

  it('展示当前状态面板：模型、已用时间、工具调用、tokens、费用与当前进度', async () => {
    const job = makeJob({
      id: '87',
      status: 'RUNNING',
      stageLabel: 'AI 开发',
      startedAt: '2026-12-18T02:00:00Z',
      elapsedSeconds: null,
      events: [
        makeJobEvent({
          id: 'e1',
          seq: 1,
          eventType: 'MODEL',
          message: 'Claude 模型：claude-opus-5',
          data: { model: 'claude-opus-5' },
          createdAt: '2026-12-18T02:00:00Z',
        }),
        makeJobEvent({
          id: 'e2',
          seq: 2,
          eventType: 'PHASE',
          message: '调用 Claude 执行 coding STEADTRACK-99（净化副本，963 个文件）',
          data: {
            phase: 'claude_start',
            elapsedSeconds: 90,
            inputTokens: 12345,
            outputTokens: 6789,
            costUsd: 0.5,
          },
          createdAt: '2026-12-18T02:01:30Z',
        }),
        makeJobEvent({
          id: 'e3',
          seq: 3,
          eventType: 'TOOL',
          message: '',
          data: { tool: 'Read', toolId: 'tool-1' },
          createdAt: '2026-12-18T02:01:31Z',
        }),
        makeJobEvent({
          id: 'e4',
          seq: 4,
          eventType: 'TOOL',
          message: '',
          data: { tool: 'Read', toolId: 'tool-1' },
          createdAt: '2026-12-18T02:01:32Z',
        }),
        makeJobEvent({
          id: 'e5',
          seq: 5,
          eventType: 'TOOL',
          message: '',
          data: { tool: 'Edit', toolId: 'tool-2' },
          createdAt: '2026-12-18T02:01:33Z',
        }),
      ],
    })
    const wrapper = mountTimeline({ job })
    await nextTick()

    const panel = wrapper.find('[data-test="ai-job-live"]')
    expect(panel.exists()).toBe(true)
    expect(panel.classes()).toContain('job-live--active')
    expect(panel.text()).toContain('当前状态')
    expect(panel.text()).toContain('实时更新中')
    expect(wrapper.find('[data-test="ai-job-live-model"]').text()).toContain('claude-opus-5')
    expect(wrapper.find('[data-test="ai-job-live-elapsed"]').text()).toContain('1 分 30 秒')
    expect(wrapper.find('[data-test="ai-job-live-tools"]').text()).toContain('2 次')
    expect(wrapper.find('[data-test="ai-job-live-tokens"]').text()).toContain('入 12.3k / 出 6.8k')
    expect(wrapper.find('[data-test="ai-job-live-cost"]').text()).toContain('$0.5000')
    expect(wrapper.find('[data-test="ai-job-live-phase"]').text()).toContain(
      '调用 Claude 执行 coding STEADTRACK-99（净化副本，963 个文件）',
    )
    wrapper.unmount()

    const finished = mountTimeline({
      job: makeJob({
        id: '88',
        status: 'FAILED',
        elapsedSeconds: '30',
        finishedAt: '2026-12-18T02:00:30Z',
        startedAt: '2026-12-18T02:00:00Z',
        events: [makeJobEvent({ id: 'e1', eventType: 'MODEL', data: { model: 'claude-sonnet-5' } })],
      }),
    })
    await nextTick()
    expect(finished.find('[data-test="ai-job-live"]').classes()).not.toContain('job-live--active')
    expect(finished.find('[data-test="ai-job-live-model"]').text()).toContain('claude-sonnet-5')
  })

  it('心跳事件默认折叠，可切换显示；切换任务后恢复折叠', async () => {
    const job = makeJob({
      id: '90',
      status: 'RUNNING',
      startedAt: '2026-12-18T02:00:00Z',
      events: [
        makeJobEvent({
          id: 'e1',
          seq: 1,
          eventType: 'PROGRESS',
          message: '阶段开始',
          data: { elapsedSeconds: 5 },
          createdAt: '2026-12-18T02:00:05Z',
        }),
        makeJobEvent({
          id: 'e2',
          seq: 2,
          eventType: 'HEARTBEAT',
          message: '执行中，已用时 20 秒',
          data: { heartbeat: true, elapsedSeconds: 20 },
          createdAt: '2026-12-18T02:00:20Z',
        }),
        makeJobEvent({
          id: 'e3',
          seq: 3,
          eventType: 'HEARTBEAT',
          message: '执行中，已用时 35 秒',
          data: { heartbeat: true, elapsedSeconds: 35 },
          createdAt: '2026-12-18T02:00:35Z',
        }),
      ],
    })
    const wrapper = mountTimeline({ job, jobs: [job] })
    await nextTick()

    // 心跳不覆盖当前进度
    expect(wrapper.find('[data-test="ai-job-live-phase"]').text()).toContain('阶段开始')
    expect(wrapper.find('[data-test="ai-job-live-elapsed"]').text()).toContain('35 秒')
    // 折叠计数排除心跳
    expect(wrapper.find('[data-test="ai-timeline-toggle"]').text()).toBe('展开事件时间线（1）')

    await wrapper.find('[data-test="ai-timeline-toggle"]').trigger('click')
    await nextTick()
    expect(wrapper.findAll('[data-test="ai-timeline-event"]')).toHaveLength(1)
    expect(wrapper.find('[data-test="ai-timeline-event"]').text()).toContain('阶段开始')
    expect(wrapper.find('[data-test="ai-timeline-heartbeat-toggle"]').text()).toBe(
      '显示心跳事件（2）',
    )
    expect(wrapper.find('[data-test="ai-timeline"]').text()).not.toContain('执行中，已用时 20 秒')
    expect(wrapper.find('.job-events__footnote').text()).toBe('共 3 条事件，其中心跳 2 条。')

    await wrapper.find('[data-test="ai-timeline-heartbeat-toggle"]').trigger('click')
    await nextTick()
    expect(wrapper.find('[data-test="ai-timeline-heartbeat-toggle"]').text()).toBe('隐藏心跳事件')
    const allEvents = wrapper.findAll('[data-test="ai-timeline-event"]')
    expect(allEvents).toHaveLength(3)
    expect(allEvents[1]!.text()).toContain('心跳')
    expect(allEvents[1]!.text()).toContain('执行中，已用时 20 秒')
    expect(allEvents[1]!.classes()).toContain('job-event--info')

    // 切换到另一任务后心跳显示开关复位
    const next = makeJob({
      id: '91',
      events: [
        makeJobEvent({ id: 'n1', seq: 1, eventType: 'HEARTBEAT', data: { heartbeat: true } }),
        makeJobEvent({ id: 'n2', seq: 2, eventType: 'LOG', message: '新任务日志' }),
      ],
    })
    await wrapper.setProps({ job: next })
    await nextTick()
    expect(wrapper.find('[data-test="ai-timeline"]').exists()).toBe(false)
    await wrapper.find('[data-test="ai-timeline-toggle"]').trigger('click')
    await nextTick()
    expect(wrapper.find('[data-test="ai-timeline-heartbeat-toggle"]').text()).toBe(
      '显示心跳事件（1）',
    )
    expect(wrapper.findAll('[data-test="ai-timeline-event"]')).toHaveLength(1)
    expect(wrapper.find('[data-test="ai-timeline-event"]').text()).toContain('新任务日志')
  })

  it('仅有心跳事件时展示已折叠空态并可展开查看', async () => {
    const wrapper = mountTimeline({
      job: makeJob({
        id: '92',
        status: 'RUNNING',
        events: [
          makeJobEvent({
            id: 'e1',
            seq: 1,
            eventType: 'HEARTBEAT',
            message: '执行中，已用时 15 秒',
            data: { heartbeat: true },
            createdAt: '2026-12-18T02:00:15Z',
          }),
        ],
      }),
    })
    await nextTick()

    expect(wrapper.find('[data-test="ai-timeline-toggle"]').text()).toBe('展开事件时间线（0）')
    await wrapper.find('[data-test="ai-timeline-toggle"]').trigger('click')
    await nextTick()
    expect(wrapper.find('[data-test="ai-timeline-empty"]').text()).toBe('仅心跳事件，已折叠')
    expect(wrapper.findAll('[data-test="ai-timeline-event"]')).toHaveLength(0)

    await wrapper.find('[data-test="ai-timeline-heartbeat-toggle"]').trigger('click')
    await nextTick()
    expect(wrapper.findAll('[data-test="ai-timeline-event"]')).toHaveLength(1)
    expect(wrapper.find('[data-test="ai-timeline-empty"]').exists()).toBe(false)
  })

  it('连续重复事件合并为一行并显示次数、跨度、中文标签、tone 与相对时间', async () => {
    const job = makeJob({
      id: '93',
      status: 'RUNNING',
      startedAt: '2026-12-18T02:00:00Z',
      events: [
        makeJobEvent({
          id: 'e1',
          seq: 1,
          eventType: 'PROGRESS',
          message: '调用 Claude 执行 coding STEADTRACK-99（净化副本，963 个文件）',
          createdAt: '2026-12-18T02:00:00Z',
        }),
        makeJobEvent({
          id: 'e2',
          seq: 2,
          eventType: 'PROGRESS',
          message: '调用 Claude 执行 coding STEADTRACK-99（净化副本，963 个文件）',
          createdAt: '2026-12-18T02:00:20Z',
        }),
        makeJobEvent({
          id: 'e3',
          seq: 3,
          eventType: 'RESULT',
          message: 'Claude 执行完成：模型 claude-opus-5 · 用时 40 秒',
          createdAt: '2026-12-18T02:00:40Z',
        }),
      ],
    })
    const wrapper = mountTimeline({ job })
    await nextTick()
    await wrapper.find('[data-test="ai-timeline-toggle"]').trigger('click')
    await nextTick()

    const events = wrapper.findAll('[data-test="ai-timeline-event"]')
    expect(events).toHaveLength(2)
    expect(events[0]!.classes()).toContain('job-event--info')
    const firstText = events[0]!.text()
    expect(firstText).toContain('进度')
    expect(firstText).toContain('PROGRESS')
    expect(firstText).toContain('×2')
    expect(firstText).toContain('持续 20 秒')
    expect(firstText).toContain('#1 · 2026-12-18 10:00 · +0 秒')
    expect(firstText).toContain('调用 Claude 执行 coding STEADTRACK-99')

    expect(events[1]!.classes()).toContain('job-event--success')
    const secondText = events[1]!.text()
    expect(secondText).toContain('结果')
    expect(secondText).toContain('RESULT')
    expect(secondText).not.toContain('×')
    expect(secondText).toContain('#3 · 2026-12-18 10:00 · +40 秒')
  })
})
