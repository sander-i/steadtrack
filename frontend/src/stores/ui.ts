// SPDX-License-Identifier: MIT
import { ref } from 'vue'
import { defineStore } from 'pinia'

/**
 * 项目二级侧栏折叠偏好：全局 key，跨项目 / 账号保持同一布局习惯。
 * v3 起全局图标栏常驻，折叠只隐藏项目侧栏，不隐藏图标栏。
 */
export const SIDEBAR_COLLAPSED_STORAGE_KEY = 'steadtrack.ui.sidebarCollapsed'

/** 全局主题偏好存储键：支持 light / dark，同步至 document.documentElement[data-theme]。 */
export const THEME_STORAGE_KEY = 'steadtrack.ui.theme'

export type UiTheme = 'light' | 'dark'

function readSidebarCollapsed(): boolean {
  try {
    return (
      typeof window !== 'undefined' &&
      window.localStorage.getItem(SIDEBAR_COLLAPSED_STORAGE_KEY) === 'true'
    )
  } catch {
    return false
  }
}

function persistSidebarCollapsed(value: boolean): void {
  try {
    if (typeof window === 'undefined') {
      return
    }
    window.localStorage.setItem(SIDEBAR_COLLAPSED_STORAGE_KEY, String(value))
  } catch {
    // localStorage 不可用（隐私模式 / 配额）时只保留内存状态。
  }
}

export function readStoredTheme(): UiTheme {
  try {
    if (typeof window !== 'undefined') {
      const saved = window.localStorage.getItem(THEME_STORAGE_KEY)
      if (saved === 'dark' || saved === 'light') {
        return saved
      }
    }
  } catch {
    // 忽略隐私模式存储读取失败，回退默认浅色主题。
  }
  return 'light'
}

export function applyDocumentTheme(theme: UiTheme): void {
  if (typeof document !== 'undefined') {
    document.documentElement.dataset.theme = theme
  }
}

function persistTheme(theme: UiTheme): void {
  try {
    if (typeof window !== 'undefined') {
      window.localStorage.setItem(THEME_STORAGE_KEY, theme)
    }
  } catch {
    // localStorage 不可用时仅保留内存状态与 DOM 属性。
  }
}

/** 纯 UI 状态（双主题、侧栏折叠、窄屏抽屉、全局 loading、看板拖拽中），不承载服务端数据。 */
export const useUiStore = defineStore('ui', () => {
  const theme = ref<UiTheme>(readStoredTheme())
  applyDocumentTheme(theme.value)

  /** 宽屏侧栏折叠偏好：启动时从 localStorage 恢复，切换时立即持久化。 */
  const sidebarCollapsed = ref(readSidebarCollapsed())
  /**
   * 窄屏（< 1024px）抽屉导航的临时开关。
   *
   * 与 `sidebarCollapsed` 刻意分开：后者是宽屏下持久折叠到 60px 图标栏的偏好，
   * 抽屉则是覆盖式浮层，每次进入窄屏默认关闭，不写入任何持久化存储。
   */
  const mobileNavOpen = ref(false)
  const globalLoading = ref(false)
  /** 看板拖拽 / 乐观写请求进行中：其它写操作据此禁用（架构 §7.6.2）。 */
  const dragging = ref(false)

  function setTheme(next: UiTheme): void {
    theme.value = next
    applyDocumentTheme(next)
    persistTheme(next)
  }

  function toggleTheme(): void {
    setTheme(theme.value === 'dark' ? 'light' : 'dark')
  }

  function toggleSidebar(): void {
    setSidebarCollapsed(!sidebarCollapsed.value)
  }

  function setSidebarCollapsed(value: boolean): void {
    sidebarCollapsed.value = value
    persistSidebarCollapsed(value)
  }

  function openMobileNav(): void {
    mobileNavOpen.value = true
  }

  function closeMobileNav(): void {
    mobileNavOpen.value = false
  }

  function toggleMobileNav(): void {
    mobileNavOpen.value = !mobileNavOpen.value
  }

  function setGlobalLoading(value: boolean): void {
    globalLoading.value = value
  }

  function setDragging(value: boolean): void {
    dragging.value = value
  }

  return {
    theme,
    sidebarCollapsed,
    mobileNavOpen,
    globalLoading,
    dragging,
    setTheme,
    toggleTheme,
    toggleSidebar,
    setSidebarCollapsed,
    openMobileNav,
    closeMobileNav,
    toggleMobileNav,
    setGlobalLoading,
    setDragging,
  }
})
