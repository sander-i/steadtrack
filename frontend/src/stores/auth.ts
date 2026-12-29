// SPDX-License-Identifier: MIT
import { computed, ref } from 'vue'
import { defineStore } from 'pinia'
import type { AuthUser } from '@/api/types'

/**
 * 认证状态（架构 §7.4.3）。
 *
 * accessToken 只存内存，刷新页面即丢失；页面加载时由路由守卫调用 `restoreSession()`
 * 走 refresh Cookie 静默恢复，避免把 token 落到 localStorage 被 XSS 读取。
 * 例外：`api/client.ts` 会把最近一次刷新结果在 sessionStorage 保留 30 秒，
 * 供同一标签页 reload 后的并发恢复复用（STEADTRACK-19），关闭标签即清除。
 */
export const useAuthStore = defineStore('auth', () => {
  const accessToken = ref<string | null>(null)
  const user = ref<AuthUser | null>(null)
  /** 首次恢复是否已完成，供守卫区分「未恢复」与「未登录」。 */
  const restored = ref(false)

  const isAuthenticated = computed(() => Boolean(accessToken.value))
  const isSystemAdmin = computed(() => Boolean(user.value?.systemAdmin))

  function setAccessToken(token: string | null): void {
    accessToken.value = token
  }

  function setUser(next: AuthUser | null): void {
    user.value = next
  }

  /** 登录/刷新成功后一次性写入。 */
  function setSession(token: string, nextUser: AuthUser): void {
    accessToken.value = token
    user.value = nextUser
    restored.value = true
  }

  function markRestored(): void {
    restored.value = true
  }

  /** 仅清理本地状态；服务端登出由调用方先发请求。 */
  function logoutLocal(): void {
    accessToken.value = null
    user.value = null
    restored.value = true
  }

  return {
    accessToken,
    user,
    restored,
    isAuthenticated,
    isSystemAdmin,
    setAccessToken,
    setUser,
    setSession,
    markRestored,
    logoutLocal,
  }
})
