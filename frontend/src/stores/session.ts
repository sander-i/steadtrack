// SPDX-License-Identifier: MIT
import { ElMessage } from 'element-plus'
import { defineStore } from 'pinia'
import { computed, ref } from 'vue'
import { login as loginApi, logout as logoutApi } from '@/api/auth'
import { invalidateRefreshCache, refreshAccessToken } from '@/api/client'
import { ApiError } from '@/api/types'
import { useAuthStore } from '@/stores/auth'

/** 423 锁定态载荷。 */
export interface LockedState {
  retryAfterSeconds: number
  username: string
}

/** 后端在登录 / 刷新时写入的会话提示 Cookie（非 HttpOnly），用于避免无会话时探测刷新接口。 */
const REFRESH_HINT_COOKIE = 'steadtrack_rt_hint=1'

function hasRefreshHint(): boolean {
  return document.cookie.split('; ').includes(REFRESH_HINT_COOKIE)
}

/**
 * 登录 / 登出 / 会话恢复（FR-AUTH-01~03）。
 */
export const useSessionStore = defineStore('session', () => {
  const submitting = ref(false)
  const locked = ref<LockedState | null>(null)
  const remainingAttempts = ref<number | null>(null)

  const isLocked = computed(() => locked.value !== null)

  /**
   * 登录。成功返回 true；失败按错误码设置锁定态或尝试次数提示。
   */
  async function login(username: string, password: string): Promise<boolean> {
    submitting.value = true
    locked.value = null
    remainingAttempts.value = null
    try {
      const result = await loginApi({ username, password })
      useAuthStore().setSession(result.accessToken, result.user)
      return true
    } catch (error) {
      if (error instanceof ApiError) {
        if (error.code === 2003) {
          const details = error.details as { retryAfterSeconds?: number } | undefined
          locked.value = {
            // 后端以数字返回；字符串兜底防旧版/代理改写
            retryAfterSeconds: Number(details?.retryAfterSeconds ?? 15 * 60),
            username,
          }
        } else if (error.code === 2001) {
          // 2001 不含剩余次数：由前端自行递减展示
          remainingAttempts.value =
            remainingAttempts.value === null ? 4 : Math.max(0, remainingAttempts.value - 1)
          ElMessage.error('用户名或密码错误')
        } else if (error.code === 2002) {
          ElMessage.error('账号已停用，请联系系统管理员')
        }
      }
      return false
    } finally {
      submitting.value = false
    }
  }

  /** 页面加载时用 refresh Cookie 静默恢复会话。 */
  async function restore(): Promise<boolean> {
    const auth = useAuthStore()
    if (auth.isAuthenticated) {
      auth.markRestored()
      return true
    }
    if (!hasRefreshHint()) {
      // 无会话提示 Cookie：直接判定未登录，避免 /auth/refresh 返回 401 在控制台留错。
      auth.logoutLocal()
      auth.markRestored()
      return false
    }
    try {
      // 复用 client 的刷新单飞：整页重载时页面首批请求可能同时触发 401 刷新，
      // 若各自调用 /auth/refresh，后端会判为 refresh 令牌复用（2008）并吊销整族。
      // performRefresh 内部已写入 accessToken 与 user。
      await refreshAccessToken()
      return true
    } catch {
      invalidateRefreshCache()
      auth.logoutLocal()
      return false
    } finally {
      auth.markRestored()
    }
  }

  /** 主动登出：先通知服务端吊销，再清本地并跳登录。 */
  async function logout(): Promise<void> {
    try {
      await logoutApi()
    } catch {
      // 幂等：服务端不可达也要清本地
    } finally {
      invalidateRefreshCache()
      useAuthStore().logoutLocal()
    }
  }

  function clearLock(): void {
    locked.value = null
  }

  return {
    submitting,
    locked,
    remainingAttempts,
    isLocked,
    login,
    restore,
    logout,
    clearLock,
  }
})
