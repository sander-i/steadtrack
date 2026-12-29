// SPDX-License-Identifier: MIT
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { nextTick } from 'vue'
import { KEYWORD_DEBOUNCE_MS, useDebouncedKeyword } from './useDebouncedKeyword'

describe('useDebouncedKeyword', () => {
  beforeEach(() => {
    vi.useFakeTimers()
  })

  afterEach(() => {
    vi.useRealTimers()
  })

  it('连续输入只在停止输入后应用一次', async () => {
    const onApply = vi.fn()
    const { keywordDraft, appliedKeyword } = useDebouncedKeyword({ onApply })

    keywordDraft.value = 'a'
    await nextTick()
    vi.advanceTimersByTime(100)
    keywordDraft.value = 'ab'
    await nextTick()
    vi.advanceTimersByTime(100)
    keywordDraft.value = 'abc'
    await nextTick()

    // 防抖窗口内不落地，也不触发查询
    expect(appliedKeyword.value).toBe('')
    expect(onApply).not.toHaveBeenCalled()

    vi.advanceTimersByTime(KEYWORD_DEBOUNCE_MS)

    expect(appliedKeyword.value).toBe('abc')
    expect(onApply).toHaveBeenCalledTimes(1)
  })

  it('清空输入立即应用，旧定时器不会在窗口后回写', async () => {
    const { keywordDraft, appliedKeyword } = useDebouncedKeyword()

    keywordDraft.value = 'abc'
    await nextTick()
    vi.advanceTimersByTime(KEYWORD_DEBOUNCE_MS)
    expect(appliedKeyword.value).toBe('abc')

    // 先输入新值触发一个待定定时器，再清空
    keywordDraft.value = 'ab'
    await nextTick()
    keywordDraft.value = ''
    await nextTick()

    // 不推进 300ms 就应立即生效
    expect(appliedKeyword.value).toBe('')

    vi.advanceTimersByTime(KEYWORD_DEBOUNCE_MS)
    expect(appliedKeyword.value).toBe('')
  })

  it('applyKeyword 跳过防抖立即应用并取消待定定时器', async () => {
    const onApply = vi.fn()
    const { keywordDraft, appliedKeyword, applyKeyword } = useDebouncedKeyword({ onApply })

    keywordDraft.value = '  ab  '
    await nextTick()
    applyKeyword()

    expect(appliedKeyword.value).toBe('ab')
    expect(onApply).toHaveBeenCalledTimes(1)

    vi.advanceTimersByTime(KEYWORD_DEBOUNCE_MS)
    expect(onApply).toHaveBeenCalledTimes(1)
  })

  it('onApply 在 appliedKeyword 更新前调用，便于先重置页码', async () => {
    const seen: string[] = []
    const { keywordDraft, appliedKeyword } = useDebouncedKeyword({
      onApply: () => seen.push(appliedKeyword.value),
    })

    keywordDraft.value = 'x'
    await nextTick()
    vi.advanceTimersByTime(KEYWORD_DEBOUNCE_MS)

    expect(seen).toEqual([''])
    expect(appliedKeyword.value).toBe('x')
  })
})
