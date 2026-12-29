// SPDX-License-Identifier: MIT
/**
 * 生产 Markdown 渲染（UI 说明 §11.1）。
 *
 * 原型自写解析器不防 XSS；生产固定 markdown-it + DOMPurify：
 * - html: false —— 原始 HTML 一律转义，不进入渲染结果；
 * - linkify: true / breaks: true —— 与原型体验一致；
 * - 输出前再经 DOMPurify.sanitize 兜底，移除 script / 事件属性等危险内容。
 */
import DOMPurify from 'dompurify'
import MarkdownIt from 'markdown-it'

const markdown = new MarkdownIt({
  html: false,
  linkify: true,
  breaks: true,
})

export function renderMarkdown(source: string | null | undefined): string {
  if (!source) {
    return ''
  }
  const rendered = markdown.render(source)
  return DOMPurify.sanitize(rendered, { USE_PROFILES: { html: true } })
}
