// SPDX-License-Identifier: MIT
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { nextTick } from 'vue'
import { QueryClient, VueQueryPlugin } from '@tanstack/vue-query'

const mocks = vi.hoisted(() => ({
  getExternalLinks: vi.fn(),
}))

vi.mock('@/api/workitems', () => ({
  getExternalLinks: mocks.getExternalLinks,
}))

import { qk } from '@/api/queryKeys'
import ExternalLinksSection from './ExternalLinksSection.vue'

const stubs = {
  'el-button': {
    props: ['disabled', 'loading', 'text', 'size'],
    emits: ['click'],
    template: '<button :disabled="disabled" @click="$emit(\'click\')"><slot /></button>',
  },
}

interface LinkOverrides {
  id?: string
  title?: string
  url?: string
  resolveStatus?: string | null
  system?: string
  linkType?: string
}

function makeLink(overrides: LinkOverrides = {}): Record<string, unknown> {
  const id = overrides.id ?? '1'
  return {
    id,
    system: overrides.system ?? 'docmost',
    linkType: overrides.linkType ?? 'document',
    externalId: '12345678',
    title: overrides.title ?? '需求详细设计',
    url: overrides.url ?? 'https://docmost.example.com/s/space/p/design-12345678',
    source: 'DESCRIPTION_AUTO',
    resolveStatus: overrides.resolveStatus === undefined ? 'RESOLVED' : overrides.resolveStatus,
  }
}

function mountSection(props: Record<string, unknown> = {}) {
  const queryClient = new QueryClient({
    defaultOptions: { queries: { retry: false, gcTime: Infinity }, mutations: { retry: false } },
  })
  const wrapper = mount(ExternalLinksSection, {
    props: { itemKey: 'PAY-1', ...props },
    global: {
      plugins: [[VueQueryPlugin, { queryClient }]],
      stubs,
    },
  })
  return { wrapper, queryClient }
}

async function settle(): Promise<void> {
  await flushPromises()
  await nextTick()
}

describe('ExternalLinksSection', () => {
  beforeEach(() => {
    mocks.getExternalLinks.mockReset()
  })

  it('展示真实标题、docmost.example.com 副文案与安全外链属性', async () => {
    mocks.getExternalLinks.mockResolvedValue([
      makeLink({ id: '1', title: '需求详细设计' }),
      makeLink({
        id: '2',
        title: '接口约定',
        url: 'https://docmost.example.com/p/api-11223344?tab=1',
      }),
    ])
    const { wrapper } = mountSection({ maxPolls: 0 })
    await settle()

    expect(wrapper.text()).toContain('外部链接')
    const links = wrapper.findAll('[data-test="external-link"]')
    expect(links).toHaveLength(2)

    const anchors = wrapper.findAll('a[data-test="external-link-title"]')
    expect(anchors).toHaveLength(2)
    expect(anchors[0]?.text()).toContain('需求详细设计')
    expect(anchors[0]?.attributes('href')).toBe(
      'https://docmost.example.com/s/space/p/design-12345678',
    )
    expect(anchors[0]?.attributes('target')).toBe('_blank')
    expect(anchors[0]?.attributes('rel')).toBe('noopener noreferrer')
    expect(anchors[1]?.attributes('href')).toBe(
      'https://docmost.example.com/p/api-11223344?tab=1',
    )

    expect(
      wrapper.findAll('[data-test="external-link-host"]').map((node) => node.text()),
    ).toEqual(['docmost.example.com', 'docmost.example.com'])
  })

  it('PENDING / FAILED 仍显示可点击的回退标题', async () => {
    mocks.getExternalLinks.mockResolvedValue([
      makeLink({
        id: '1',
        title: '回退锚文本',
        url: 'https://docmost.example.com/s/space/p/pending-11111111',
        resolveStatus: 'PENDING',
      }),
      makeLink({
        id: '2',
        title: 'path-fallback-22222222',
        url: 'https://docmost.example.com/s/space/p/failed-22222222',
        resolveStatus: 'FAILED',
      }),
    ])
    const { wrapper } = mountSection({ maxPolls: 0 })
    await settle()

    const anchors = wrapper.findAll('a[data-test="external-link-title"]')
    expect(anchors).toHaveLength(2)
    expect(anchors[0]?.text()).toContain('回退锚文本')
    expect(anchors[0]?.attributes('href')).toBe(
      'https://docmost.example.com/s/space/p/pending-11111111',
    )
    expect(anchors[1]?.text()).toContain('path-fallback-22222222')
    expect(anchors[1]?.attributes('href')).toBe(
      'https://docmost.example.com/s/space/p/failed-22222222',
    )
  })

  it('标题为空时候退到 URL 末段或默认标题，非法协议不生成可点击链接', async () => {
    mocks.getExternalLinks.mockResolvedValue([
      makeLink({
        id: '1',
        title: '',
        url: 'https://docmost.example.com/s/space/p/%E9%9C%80%E6%B1%82%E8%AE%BE%E8%AE%A1-abcdef12',
        resolveStatus: null,
      }),
      makeLink({ id: '2', title: '   ', url: 'javascript:alert(1)', resolveStatus: 'FAILED' }),
    ])
    const { wrapper } = mountSection({ maxPolls: 0 })
    await settle()

    const anchors = wrapper.findAll('a[data-test="external-link-title"]')
    expect(anchors).toHaveLength(1)
    expect(anchors[0]?.text()).toContain('需求设计-abcdef12')
    expect(wrapper.find('a[href^="javascript:"]').exists()).toBe(false)
    const titles = wrapper.findAll('[data-test="external-link-title"]')
    expect(titles).toHaveLength(2)
    expect(titles[1]?.text()).toContain('Docmost 文档')
  })

  it('标题与 URL 中的 HTML 作为纯文本渲染，不注入 DOM', async () => {
    mocks.getExternalLinks.mockResolvedValue([
      makeLink({
        id: '1',
        title: '<img src=x onerror="window.__xss=1">',
        url: 'https://docmost.example.com/p/inject-12345678',
      }),
    ])
    const { wrapper } = mountSection({ maxPolls: 0 })
    await settle()

    expect(wrapper.find('img').exists()).toBe(false)
    expect(wrapper.find('script').exists()).toBe(false)
    const anchor = wrapper.find('a[data-test="external-link-title"]')
    expect(anchor.text()).toContain('<img src=x onerror="window.__xss=1">')
  })

  it('空列表显示不突兀的空态', async () => {
    mocks.getExternalLinks.mockResolvedValue([])
    const { wrapper } = mountSection({ maxPolls: 0 })
    await settle()

    expect(wrapper.find('[data-test="external-links-empty"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="external-links-empty"]').text()).toBe('暂无外部链接')
    expect(wrapper.findAll('[data-test="external-link"]')).toHaveLength(0)
    expect(wrapper.find('[data-test="external-links-retry"]').exists()).toBe(false)
  })

  it('加载失败时展示轻量重试，点击后重新拉取并恢复列表', async () => {
    mocks.getExternalLinks
      .mockRejectedValueOnce(new Error('network down'))
      .mockResolvedValueOnce([makeLink({ id: '1', title: '重试成功文档' })])
    const { wrapper } = mountSection({ maxPolls: 0 })
    await settle()

    expect(wrapper.text()).toContain('外部链接加载失败')
    const retry = wrapper.find('[data-test="external-links-retry"]')
    expect(retry.exists()).toBe(true)
    expect(mocks.getExternalLinks).toHaveBeenCalledTimes(1)

    await retry.trigger('click')
    await settle()

    expect(mocks.getExternalLinks).toHaveBeenCalledTimes(2)
    expect(wrapper.text()).not.toContain('外部链接加载失败')
    const anchors = wrapper.findAll('a[data-test="external-link-title"]')
    expect(anchors).toHaveLength(1)
    expect(anchors[0]?.text()).toContain('重试成功文档')
  })

  it('初次加载未解析时最多轮询两次，仍失败则停止', async () => {
    mocks.getExternalLinks.mockResolvedValue([
      makeLink({ title: '解析中文档', resolveStatus: 'PENDING' }),
    ])
    const { wrapper } = mountSection({ pollIntervalMs: 10 })
    await settle()
    expect(mocks.getExternalLinks).toHaveBeenCalledTimes(1)

    await vi.waitFor(() => expect(mocks.getExternalLinks).toHaveBeenCalledTimes(3), {
      timeout: 1000,
      interval: 10,
    })
    await new Promise((resolve) => setTimeout(resolve, 60))
    await settle()

    expect(mocks.getExternalLinks).toHaveBeenCalledTimes(3)
    expect(wrapper.findAll('a[data-test="external-link-title"]')).toHaveLength(1)
    wrapper.unmount()
  })

  it('轮询得到真实标题后立即停止，不再继续请求', async () => {
    mocks.getExternalLinks
      .mockResolvedValueOnce([makeLink({ title: '回退标题', resolveStatus: 'PENDING' })])
      .mockResolvedValueOnce([makeLink({ title: '真实文档标题', resolveStatus: 'RESOLVED' })])
    const { wrapper } = mountSection({ pollIntervalMs: 10 })
    await settle()

    await vi.waitFor(() => expect(mocks.getExternalLinks).toHaveBeenCalledTimes(2), {
      timeout: 1000,
      interval: 10,
    })
    await settle()
    expect(wrapper.find('a[data-test="external-link-title"]').text()).toContain('真实文档标题')

    await new Promise((resolve) => setTimeout(resolve, 60))
    await settle()
    expect(mocks.getExternalLinks).toHaveBeenCalledTimes(2)
    wrapper.unmount()
  })

  it('刷新后若结果仍未解析，重新轮询 1–2 次', async () => {
    mocks.getExternalLinks
      .mockResolvedValueOnce([makeLink({ title: '回退标题', resolveStatus: 'PENDING' })])
      .mockResolvedValueOnce([makeLink({ title: '首次真实标题', resolveStatus: 'RESOLVED' })])
      .mockResolvedValueOnce([makeLink({ title: '刷新后回退标题', resolveStatus: 'PENDING' })])
      .mockResolvedValueOnce([makeLink({ title: '刷新后真实标题', resolveStatus: 'RESOLVED' })])
    const { wrapper, queryClient } = mountSection({ pollIntervalMs: 10 })
    await settle()

    await vi.waitFor(() => expect(mocks.getExternalLinks).toHaveBeenCalledTimes(2), {
      timeout: 1000,
      interval: 10,
    })
    await settle()
    expect(wrapper.find('a[data-test="external-link-title"]').text()).toContain('首次真实标题')

    await queryClient.invalidateQueries({ queryKey: qk.itemExternalLinks('PAY-1') })
    await settle()
    await vi.waitFor(() => expect(mocks.getExternalLinks).toHaveBeenCalledTimes(4), {
      timeout: 1000,
      interval: 10,
    })
    await settle()
    expect(wrapper.find('a[data-test="external-link-title"]').text()).toContain('刷新后真实标题')

    await new Promise((resolve) => setTimeout(resolve, 60))
    await settle()
    expect(mocks.getExternalLinks).toHaveBeenCalledTimes(4)
    wrapper.unmount()
  })

  it('刷新后返回结构完全相同的未解析数据，仍重新轮询', async () => {
    const pending = [makeLink({ title: '回退标题', resolveStatus: 'PENDING' })]
    const resolved = [makeLink({ title: '真实标题', resolveStatus: 'RESOLVED' })]
    mocks.getExternalLinks
      .mockResolvedValueOnce(pending)
      .mockResolvedValueOnce(resolved)
      .mockResolvedValueOnce(pending)
      .mockResolvedValueOnce(resolved)
    const { wrapper, queryClient } = mountSection({ pollIntervalMs: 10 })
    await settle()

    await vi.waitFor(() => expect(mocks.getExternalLinks).toHaveBeenCalledTimes(2), {
      timeout: 1000,
      interval: 10,
    })
    await settle()
    expect(wrapper.find('a[data-test="external-link-title"]').text()).toContain('真实标题')

    // 刷新返回与初次加载相同的未解析数据（structural sharing 可能保留同一引用）
    await queryClient.invalidateQueries({ queryKey: qk.itemExternalLinks('PAY-1') })
    await settle()
    await vi.waitFor(() => expect(mocks.getExternalLinks).toHaveBeenCalledTimes(4), {
      timeout: 1000,
      interval: 10,
    })
    await settle()
    expect(wrapper.find('a[data-test="external-link-title"]').text()).toContain('真实标题')

    await new Promise((resolve) => setTimeout(resolve, 60))
    await settle()
    expect(mocks.getExternalLinks).toHaveBeenCalledTimes(4)
    wrapper.unmount()
  })
})
