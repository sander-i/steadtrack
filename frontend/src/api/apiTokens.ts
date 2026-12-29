// SPDX-License-Identifier: MIT
/**
 * Agent API 令牌（PAT）接口。
 *
 * 令牌默认只在创建响应中出现一次；列表、吊销与历史记录清理均作用于当前登录用户。
 */
import { request } from '@/api/client'
import { ApiError } from '@/api/types'

export interface ApiTokenRecord {
  id: string
  name: string
  tokenPrefix: string
  scopes: string[]
  expiresAt: string | null
  lastUsedAt: string | null
  revokedAt: string | null
  createdAt: string
  /** 是否允许再次复制完整令牌（缺省或 false 表示仅保存摘要，不可复制）。 */
  copyable?: boolean
}

export interface ApiTokenScopeOption {
  code: string
  label: string
}

export interface ApiTokenCreated {
  token: string
  apiToken: ApiTokenRecord
}

export interface ApiTokenCreatePayload {
  name: string
  scopes: string[]
  expiresInDays: number
}

export interface ApiTokenSecretResponse {
  token: string
}

export type DeleteApiTokenResult =
  | { status: 'deleted' }
  | { status: 'unavailable' }

export type RevealApiTokenResult =
  | { status: 'ready'; token: string }
  | { status: 'unavailable' }

/** 判断错误是否属于后端预留接口尚未上线（HTTP 404 / 405）。 */
export function isApiTokenEndpointNotReady(error: unknown): boolean {
  if (error instanceof ApiError) {
    return error.status === 404 || error.status === 405
  }
  if (typeof error === 'object' && error !== null) {
    if ('status' in error) {
      const status = (error as { status?: unknown }).status
      if (status === 404 || status === 405) {
        return true
      }
    }
    if ('response' in error) {
      const response = (error as { response?: unknown }).response
      if (typeof response === 'object' && response !== null && 'status' in response) {
        const status = (response as { status?: unknown }).status
        return status === 404 || status === 405
      }
    }
  }
  return false
}

export function listApiTokens(): Promise<ApiTokenRecord[]> {
  return request<ApiTokenRecord[]>({
    url: '/api-tokens',
    method: 'GET',
  }).then((res) => res.data)
}

export function listApiTokenScopes(): Promise<ApiTokenScopeOption[]> {
  return request<ApiTokenScopeOption[]>({
    url: '/api-tokens/scopes',
    method: 'GET',
  }).then((res) => res.data)
}

export function createApiToken(payload: ApiTokenCreatePayload): Promise<ApiTokenCreated> {
  return request<ApiTokenCreated>({
    url: '/api-tokens',
    method: 'POST',
    data: payload,
  }).then((res) => res.data)
}

export function revokeApiToken(id: string): Promise<void> {
  return request<void>({
    url: `/api-tokens/${encodeURIComponent(id)}`,
    method: 'DELETE',
  }).then(() => undefined)
}

/**
 * 物理删除已吊销或已过期的历史令牌记录（契约预留，与吊销接口区分）。
 *
 * 当后端接口尚未上线（返回 404 / 405）时安全收敛为 `unavailable`，由页面给出友好提示。
 */
export async function deleteApiToken(id: string): Promise<DeleteApiTokenResult> {
  try {
    await request<void>({
      url: `/api-tokens/${encodeURIComponent(id)}/record`,
      method: 'DELETE',
      silentError: true,
    })
    return { status: 'deleted' }
  } catch (error: unknown) {
    if (isApiTokenEndpointNotReady(error)) {
      return { status: 'unavailable' }
    }
    throw error
  }
}

/**
 * 获取可复制令牌的明文值（契约预留，仅当列表项 `copyable === true` 时调用）。
 *
 * 当后端接口尚未上线（返回 404 / 405）时安全收敛为 `unavailable`。
 */
export async function revealApiToken(id: string): Promise<RevealApiTokenResult> {
  try {
    const res = await request<ApiTokenSecretResponse>({
      url: `/api-tokens/${encodeURIComponent(id)}/secret`,
      method: 'GET',
      silentError: true,
    })
    return { status: 'ready', token: res.data.token }
  } catch (error: unknown) {
    if (isApiTokenEndpointNotReady(error)) {
      return { status: 'unavailable' }
    }
    throw error
  }
}
