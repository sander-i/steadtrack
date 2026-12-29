// SPDX-License-Identifier: MIT
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'

const { refreshAccessToken, invalidateRefreshCache, loginApi, logoutApi } = vi.hoisted(() => ({
  refreshAccessToken: vi.fn(),
  invalidateRefreshCache: vi.fn(),
  loginApi: vi.fn(),
  logoutApi: vi.fn(),
}))
vi.mock('@/api/client', () => ({ refreshAccessToken, invalidateRefreshCache }))
vi.mock('@/api/auth', () => ({ login: loginApi, logout: logoutApi }))

import { useAuthStore } from '@/stores/auth'
import { useSessionStore } from '@/stores/session'

/** 删除会话提示 Cookie（无提示时不应探测 /auth/refresh）。 */
function clearHintCookie(): void {
  document.cookie = 'steadtrack_rt_hint=; Path=/; Max-Age=0'
}

describe('会话恢复与提示 Cookie', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    clearHintCookie()
    refreshAccessToken.mockReset()
    invalidateRefreshCache.mockReset()
  })

  it('无提示 Cookie：不请求刷新接口，直接判定未登录', async () => {
    const session = useSessionStore()

    await expect(session.restore()).resolves.toBe(false)
    expect(refreshAccessToken).not.toHaveBeenCalled()
    expect(useAuthStore().restored).toBe(true)
    expect(useAuthStore().isAuthenticated).toBe(false)
  })

  it('存在提示 Cookie：调用刷新接口恢复会话', async () => {
    document.cookie = 'steadtrack_rt_hint=1; Path=/'
    refreshAccessToken.mockResolvedValue('access-token')
    const session = useSessionStore()

    await expect(session.restore()).resolves.toBe(true)
    expect(refreshAccessToken).toHaveBeenCalledOnce()
  })

  it('提示 Cookie 已存在但刷新失败：清理本地并标记已恢复', async () => {
    document.cookie = 'steadtrack_rt_hint=1; Path=/'
    refreshAccessToken.mockRejectedValue(new Error('401'))
    const session = useSessionStore()

    await expect(session.restore()).resolves.toBe(false)
    expect(useAuthStore().restored).toBe(true)
    expect(useAuthStore().isAuthenticated).toBe(false)
  })
})
