// SPDX-License-Identifier: MIT
import { describe, expect, it } from 'vitest'
import {
  detectMentionTrigger,
  applyMention,
} from './mentionInput'

describe('detectMentionTrigger', () => {
  it('行首 @ 触发', () => {
    expect(detectMentionTrigger('@', 1)).toEqual({ at: 0, query: '' })
    expect(detectMentionTrigger('@ali', 4)).toEqual({ at: 0, query: 'ali' })
  })

  it('空白后的 @ 触发', () => {
    expect(detectMentionTrigger('你好 @zh', 6)).toEqual({ at: 3, query: 'zh' })
  })

  it('邮箱不触发', () => {
    expect(detectMentionTrigger('alice@example.com', 7)).toBeNull()
  })

  it('@ 后含非法字符不触发', () => {
    expect(detectMentionTrigger('@ali ce', 7)).toBeNull()
  })

  it('无 @ 返回 null', () => {
    expect(detectMentionTrigger('普通文本', 4)).toBeNull()
  })
})

describe('applyMention', () => {
  it('替换 @query 并补空格', () => {
    const trigger = detectMentionTrigger('你好 @zh 结尾', 6)
    expect(trigger).not.toBeNull()
    const result = applyMention('你好 @zh 结尾', 6, trigger!, 'zhangsan')
    expect(result.text).toBe('你好 @zhangsan  结尾')
    expect(result.cursor).toBe('你好 @zhangsan '.length)
  })

  it('空 query 直接插入', () => {
    const trigger = detectMentionTrigger('@', 1)
    const result = applyMention('@', 1, trigger!, 'lisi')
    expect(result.text).toBe('@lisi ')
    expect(result.cursor).toBe(6)
  })
})
