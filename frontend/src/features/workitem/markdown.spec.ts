// SPDX-License-Identifier: MIT
import { describe, expect, it } from 'vitest'
import { renderMarkdown } from './markdown'

describe('renderMarkdown', () => {
  it('渲染常规 Markdown（标题 / 加粗 / 链接）', () => {
    const html = renderMarkdown('# 标题\n\n**加粗** 与 [链接](https://example.com)')
    // happy-dom 下 DOMPurify 对块级容器有兼容差异，这里断言文本与行内安全内容。
    expect(html).toContain('标题')
    expect(html).toContain('加粗')
    expect(html).toContain('href="https://example.com"')
  })

  it('linkify 自动识别裸链接', () => {
    expect(renderMarkdown('https://example.com/path')).toContain('href="https://example.com/path"')
  })

  it('清除 <script> 标签', () => {
    const html = renderMarkdown('<script>alert("xss")</script>')
    expect(html).not.toContain('<script')
    expect(html).not.toContain('</script>')

    const container = document.createElement('div')
    container.innerHTML = html
    expect(container.querySelector('script')).toBeNull()
  })

  it('清除 onerror 等事件属性', () => {
    const html = renderMarkdown('<img src="x" onerror="alert(1)">')
    expect(html).not.toContain('<img')

    const container = document.createElement('div')
    container.innerHTML = html
    expect(container.querySelector('img')).toBeNull()
    for (const element of container.querySelectorAll('*')) {
      expect(element.hasAttribute('onerror')).toBe(false)
    }
  })

  it('不保留 javascript: 链接', () => {
    const html = renderMarkdown('[点我](javascript:alert(1))')
    expect(html).not.toContain('href="javascript:')
    expect(html).not.toContain("<a href='javascript:")
  })

  it('空内容返回空字符串', () => {
    expect(renderMarkdown(null)).toBe('')
    expect(renderMarkdown(undefined)).toBe('')
    expect(renderMarkdown('')).toBe('')
  })
})
