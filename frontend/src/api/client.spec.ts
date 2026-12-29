// SPDX-License-Identifier: MIT
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'

const { post } = vi.hoisted(() => ({ post: vi.fn() }))

// client.ts 顶层会注册拦截器并（浏览器支持时）创建 BroadcastChannel；
// 这里用最小 axios stub 承接，只保留业务测试需要的 post。
vi.mock('axios', () => {
  const instance = {
    interceptors: {
      request: { use: vi.fn() },
      response: { use: vi.fn() },
    },
    request: vi.fn(),
  }
  return { default: { create: () => instance, post } }
})

import { invalidateRefreshCache, refreshAccessToken, updateCachedRefreshUser } from '@/api/client'
import { useAuthStore } from '@/stores/auth'

const CACHE_KEY = 'steadtrack.auth.refresh-result'

function refreshPayload(accessToken: string) {
  return {
    data: {
      code: 0,
      message: 'ok',
      traceId: 'test-trace',
      data: {
        accessToken,
        expiresIn: 7200,
        user: { id: '1', username: 'admin', displayName: '管理员', systemAdmin: true },
      },
    },
  }
}

describe('刷新结果跨上下文复用（STEADTRACK-19）', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    sessionStorage.clear()
    post.mockReset()
    invalidateRefreshCache()
  })

  it('sessionStorage 中 30 秒内的结果直接复用，不再请求刷新', async () => {
    sessionStorage.setItem(CACHE_KEY, JSON.stringify({ accessToken: 'cached-token', at: Date.now() }))

    await expect(refreshAccessToken()).resolves.toBe('cached-token')
    expect(post).not.toHaveBeenCalled()
    expect(useAuthStore().accessToken).toBe('cached-token')
  })

  it('缓存早于 30 秒：重新请求刷新并写入缓存', async () => {
    sessionStorage.setItem(
      CACHE_KEY,
      JSON.stringify({ accessToken: 'stale-token', at: Date.now() - 31_000 }),
    )
    post.mockResolvedValue(refreshPayload('fresh-token'))

    await expect(refreshAccessToken()).resolves.toBe('fresh-token')
    expect(post).toHaveBeenCalledOnce()
    expect(JSON.parse(sessionStorage.getItem(CACHE_KEY) ?? '{}')).toMatchObject({
      accessToken: 'fresh-token',
    })
    expect(useAuthStore().accessToken).toBe('fresh-token')
  })

  it('并发调用共享同一个刷新请求（单飞）', async () => {
    post.mockResolvedValue(refreshPayload('single-token'))

    const tokens = await Promise.all([refreshAccessToken(), refreshAccessToken()])
    expect(tokens).toEqual(['single-token', 'single-token'])
    expect(post).toHaveBeenCalledOnce()
  })

  it('invalidateRefreshCache 清除缓存，下一次调用重新请求', async () => {
    sessionStorage.setItem(CACHE_KEY, JSON.stringify({ accessToken: 'cached-token', at: Date.now() }))
    invalidateRefreshCache()
    post.mockResolvedValue(refreshPayload('fresh-token'))

    await expect(refreshAccessToken()).resolves.toBe('fresh-token')
    expect(post).toHaveBeenCalledOnce()
  })

  it('updateCachedRefreshUser 同步缓存中的用户资料快照', () => {
    sessionStorage.setItem(CACHE_KEY, JSON.stringify({ accessToken: 'cached-token', at: Date.now() }))

    updateCachedRefreshUser({
      id: '1',
      username: 'admin',
      displayName: '新昵称',
      systemAdmin: true,
    })

    expect(JSON.parse(sessionStorage.getItem(CACHE_KEY) ?? '{}')).toMatchObject({
      accessToken: 'cached-token',
      user: { displayName: '新昵称' },
    })
  })
})
