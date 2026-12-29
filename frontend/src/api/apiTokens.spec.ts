// SPDX-License-Identifier: MIT
import { beforeEach, describe, expect, it, vi } from 'vitest'

const { requestMock } = vi.hoisted(() => ({ requestMock: vi.fn() }))

vi.mock('@/api/client', () => ({
  request: requestMock,
}))

import { ApiError } from '@/api/types'
import {
  createApiToken,
  deleteApiToken,
  isApiTokenEndpointNotReady,
  listApiTokenScopes,
  listApiTokens,
  revealApiToken,
  revokeApiToken,
} from './apiTokens'

describe('apiTokens 接口封装', () => {
  beforeEach(() => {
    requestMock.mockReset()
  })

  it('列表、权限项、创建与吊销请求路径正确', async () => {
    requestMock.mockResolvedValueOnce({ data: [] })
    await expect(listApiTokens()).resolves.toEqual([])
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/api-tokens',
      method: 'GET',
    })

    requestMock.mockResolvedValueOnce({ data: [{ code: 'workitem:read', label: '只读' }] })
    await expect(listApiTokenScopes()).resolves.toEqual([
      { code: 'workitem:read', label: '只读' },
    ])
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/api-tokens/scopes',
      method: 'GET',
    })

    const created = {
      token: 'steadtrack_pat_secret',
      apiToken: {
        id: 'tok-1',
        name: 'CI',
        tokenPrefix: 'steadtrack_pat_1234',
        scopes: ['workitem:read'],
        expiresAt: '2027-01-01T00:00:00Z',
        lastUsedAt: null,
        revokedAt: null,
        createdAt: '2026-12-23T00:00:00Z',
      },
    }
    requestMock.mockResolvedValueOnce({ data: created })
    await expect(
      createApiToken({ name: 'CI', scopes: ['workitem:read'], expiresInDays: 30 }),
    ).resolves.toEqual(created)
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/api-tokens',
      method: 'POST',
      data: { name: 'CI', scopes: ['workitem:read'], expiresInDays: 30 },
    })

    requestMock.mockResolvedValueOnce({ data: undefined })
    await expect(revokeApiToken('tok-1')).resolves.toBeUndefined()
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/api-tokens/tok-1',
      method: 'DELETE',
    })
  })

  it('deleteApiToken 使用独立历史清理路径并支持成功与 404/405 优雅降级', async () => {
    requestMock.mockResolvedValueOnce({ data: undefined })
    await expect(deleteApiToken('tok-old')).resolves.toEqual({ status: 'deleted' })
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/api-tokens/tok-old/record',
      method: 'DELETE',
      silentError: true,
    })

    requestMock.mockRejectedValueOnce(new ApiError({ code: 404, status: 404, message: 'Not Found' }))
    await expect(deleteApiToken('tok-old')).resolves.toEqual({ status: 'unavailable' })

    requestMock.mockRejectedValueOnce(
      new ApiError({ code: 405, status: 405, message: 'Method Not Allowed' }),
    )
    await expect(deleteApiToken('tok-old')).resolves.toEqual({ status: 'unavailable' })

    const serverError = new ApiError({ code: 500, status: 500, message: '服务器异常' })
    requestMock.mockRejectedValueOnce(serverError)
    await expect(deleteApiToken('tok-old')).rejects.toBe(serverError)
  })

  it('revealApiToken 支持成功获取与 404/405 降级', async () => {
    requestMock.mockResolvedValueOnce({ data: { token: 'steadtrack_pat_full_value' } })
    await expect(revealApiToken('tok-copy')).resolves.toEqual({
      status: 'ready',
      token: 'steadtrack_pat_full_value',
    })
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/api-tokens/tok-copy/secret',
      method: 'GET',
      silentError: true,
    })

    requestMock.mockRejectedValueOnce(new ApiError({ code: 404, status: 404, message: 'Not Found' }))
    await expect(revealApiToken('tok-copy')).resolves.toEqual({ status: 'unavailable' })

    requestMock.mockRejectedValueOnce(new ApiError({ code: 405, status: 405, message: 'Not Allowed' }))
    await expect(revealApiToken('tok-copy')).resolves.toEqual({ status: 'unavailable' })

    const serverError = new ApiError({ code: 500, status: 500, message: '服务异常' })
    requestMock.mockRejectedValueOnce(serverError)
    await expect(revealApiToken('tok-copy')).rejects.toBe(serverError)
  })

  it('吊销、删除与获取明文请求会对特殊字符 ID 执行 URL 编码', async () => {
    requestMock.mockResolvedValueOnce({ data: undefined })
    await revokeApiToken('tok/a?b=1')
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/api-tokens/tok%2Fa%3Fb%3D1',
      method: 'DELETE',
    })

    requestMock.mockResolvedValueOnce({ data: undefined })
    await deleteApiToken('tok/a?b=1')
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/api-tokens/tok%2Fa%3Fb%3D1/record',
      method: 'DELETE',
      silentError: true,
    })

    requestMock.mockResolvedValueOnce({ data: { token: 'steadtrack_pat_encoded' } })
    await revealApiToken('tok/a?b=1')
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/api-tokens/tok%2Fa%3Fb%3D1/secret',
      method: 'GET',
      silentError: true,
    })
  })

  it('isApiTokenEndpointNotReady 准确识别 404 与 405', () => {
    expect(isApiTokenEndpointNotReady(new ApiError({ code: 404, status: 404, message: '404' }))).toBe(
      true,
    )
    expect(isApiTokenEndpointNotReady(new ApiError({ code: 405, status: 405, message: '405' }))).toBe(
      true,
    )
    expect(isApiTokenEndpointNotReady(new ApiError({ code: 403, status: 403, message: '403' }))).toBe(
      false,
    )
    expect(isApiTokenEndpointNotReady({ status: 404 })).toBe(true)
    expect(isApiTokenEndpointNotReady({ response: { status: 405 } })).toBe(true)
    expect(isApiTokenEndpointNotReady({ response: { status: 500 } })).toBe(false)
    expect(isApiTokenEndpointNotReady(null)).toBe(false)
  })
})
