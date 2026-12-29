// SPDX-License-Identifier: MIT
/**
 * 认证 API（架构 §5.1）。
 */
import { request } from '@/api/client'
import type { AuthUser } from '@/api/types'

export interface TokenResponse {
  accessToken: string
  expiresIn: number
  user: AuthUser
}

export interface LoginPayload {
  username: string
  password: string
}

/** 登录；refresh 令牌由后端写入 httpOnly Cookie，不出现在响应体。 */
export function login(payload: LoginPayload): Promise<TokenResponse> {
  return request<TokenResponse>({
    url: '/auth/login',
    method: 'POST',
    data: payload,
    // 登录失败（2001 密码错误 / 2002 停用 / 2003 锁定）由 session store 统一
    // 展示（Toast 或锁定横幅），拦截器不再重复弹全局错误。
    silentBusinessCodes: [2001, 2002, 2003],
  }).then((res) => res.data)
}

/** 静默刷新（Cookie 携带 refresh）。 */
export function refresh(): Promise<TokenResponse> {
  return request<TokenResponse>({
    url: '/auth/refresh',
    method: 'POST',
  }).then((res) => res.data)
}

/** 登出：吊销 refresh + 当前 access。 */
export function logout(): Promise<void> {
  return request<void>({
    url: '/auth/logout',
    method: 'POST',
  }).then(() => undefined)
}
