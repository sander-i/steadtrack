// SPDX-License-Identifier: MIT
/**
 * 用户与个人资料 API（FR-USER-01 / 02）。
 */
import { request } from '@/api/client'
import type { AuthUser, PageResult } from '@/api/types'

/** 用户列表项（与后端 UserResponse 对应）。 */
export interface UserRecord {
  /** 后端 Long 序列化为字符串，避免 JS 精度丢失 */
  id: string
  username: string
  displayName: string
  email?: string | null
  avatarUrl?: string | null
  status: 'ACTIVE' | 'DISABLED'
  systemAdmin: boolean
  lastLoginAt?: string | null
  createdAt?: string | null
}

export interface UserQuery {
  keyword?: string
  status?: 'ACTIVE' | 'DISABLED'
  page?: number
  size?: number
}

export interface UserCreatePayload {
  username: string
  displayName: string
  email?: string
  password: string
  systemAdmin: boolean
}

export interface UserUpdatePayload {
  displayName?: string
  email?: string
  status?: 'ACTIVE' | 'DISABLED'
  password?: string
  systemAdmin?: boolean
}

export interface ProfileUpdatePayload {
  displayName?: string
  avatarUrl?: string
  email?: string
}

export interface ChangePasswordPayload {
  currentPassword: string
  newPassword: string
}

/** 改密成功响应：当前设备的新 access token；refresh 由 Set-Cookie 重签。 */
export interface ChangePasswordResult {
  accessToken: string
  expiresIn: number
}

export function listUsers(query: UserQuery = {}): Promise<PageResult<UserRecord>> {
  return request<PageResult<UserRecord>>({
    url: '/users',
    method: 'GET',
    params: query,
  }).then((res) => res.data)
}

export function createUser(payload: UserCreatePayload): Promise<UserRecord> {
  return request<UserRecord>({
    url: '/users',
    method: 'POST',
    data: payload,
  }).then((res) => res.data)
}

export function updateUser(id: string, payload: UserUpdatePayload): Promise<UserRecord> {
  return request<UserRecord>({
    url: `/users/${id}`,
    method: 'PATCH',
    data: payload,
  }).then((res) => res.data)
}

export function fetchMe(): Promise<UserRecord> {
  return request<UserRecord>({ url: '/me', method: 'GET' }).then((res) => res.data)
}

export function updateMe(payload: ProfileUpdatePayload): Promise<UserRecord> {
  return request<UserRecord>({
    url: '/me',
    method: 'PATCH',
    data: payload,
  }).then((res) => res.data)
}

/**
 * 修改密码（FR-USER-02）。
 *
 * 成功后后端递增 token_epoch：其它设备的 access/refresh 全部失效；当前设备
 * 通过响应体换用新 access token，并由 Set-Cookie 重签 refresh。
 * 401 在本接口表示「当前密码错误」，全局拦截器不会把它当作令牌过期去刷新。
 */
export function changePassword(payload: ChangePasswordPayload): Promise<ChangePasswordResult> {
  return request<ChangePasswordResult>({
    url: '/me/password',
    method: 'PATCH',
    data: payload,
  }).then((res) => res.data)
}

/** 把后端用户记录收敛成 store 用的摘要。 */
export function toAuthUser(record: UserRecord): AuthUser {
  return {
    id: record.id,
    username: record.username,
    displayName: record.displayName,
    email: record.email ?? undefined,
    avatarUrl: record.avatarUrl ?? null,
    systemAdmin: record.systemAdmin,
  }
}
