// SPDX-License-Identifier: MIT
import { beforeEach, describe, expect, it } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { THEME_STORAGE_KEY, useUiStore } from './ui'

describe('useUiStore 双主题', () => {
  beforeEach(() => {
    window.localStorage.clear()
    delete document.documentElement.dataset.theme
    setActivePinia(createPinia())
  })

  it('默认浅色主题并同步 document.documentElement[data-theme]', () => {
    const ui = useUiStore()
    expect(ui.theme).toBe('light')
    expect(document.documentElement.dataset.theme).toBe('light')
  })

  it('切换主题写入 localStorage 并更新 data-theme', () => {
    const ui = useUiStore()
    ui.toggleTheme()
    expect(ui.theme).toBe('dark')
    expect(document.documentElement.dataset.theme).toBe('dark')
    expect(window.localStorage.getItem(THEME_STORAGE_KEY)).toBe('dark')

    ui.toggleTheme()
    expect(ui.theme).toBe('light')
    expect(document.documentElement.dataset.theme).toBe('light')
    expect(window.localStorage.getItem(THEME_STORAGE_KEY)).toBe('light')
  })

  it('启动时从 localStorage 恢复深色主题', () => {
    window.localStorage.setItem(THEME_STORAGE_KEY, 'dark')
    setActivePinia(createPinia())
    const ui = useUiStore()
    expect(ui.theme).toBe('dark')
    expect(document.documentElement.dataset.theme).toBe('dark')
  })
})
