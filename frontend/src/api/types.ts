// SPDX-License-Identifier: MIT
/**
 * 前端通用 API 类型。
 *
 * P0 为手写占位；P1 起业务类型优先从 `api/generated/schema.d.ts` 提取别名，
 * 本文件只保留跨模块共享的信封 / 分页 / 错误类型。
 */

/** 后端统一响应信封（架构 §5.4.1）。成功时 code = 0。 */
export interface ApiResponse<T = unknown> {
  code: number
  message: string
  data: T
  traceId: string
}

/** 分页响应体（架构 §5.4.1）。 */
export interface PageResult<T> {
  list: T[]
  total: number
  page: number
  size: number
}

/** 当前登录用户摘要（P1 认证接入后由 /me 填充）。 */
export interface AuthUser {
  id: string
  username: string
  displayName: string
  email?: string
  /** 头像 URL（FR-USER-02）；后端 `AuthUserView.avatarUrl`，可空。 */
  avatarUrl?: string | null
  systemAdmin: boolean
}

/** 项目角色（架构 §5.2.1）。 */
export type ProjectRole = 'ADMIN' | 'OWNER' | 'MEMBER' | 'VIEWER'

/** 项目状态（FR-PROJ-04）。 */
export type ProjectStatus = 'ACTIVE' | 'ARCHIVED'

/** 状态类别（架构 §5.6，固定 4 类，创建后不可修改）。 */
export type StateCategory = 'todo' | 'doing' | 'done' | 'canceled'

/** 项目级权限（架构 §5.2.1）。 */
export const PROJECT_PERMISSIONS = [
  'VIEW',
  'CREATE_ITEM',
  'EDIT_ANY',
  'EDIT_OWN',
  'VERIFY_ITEM',
  'DELETE_ITEM',
  'MANAGE_PROJECT',
  'MANAGE_MEMBER',
  'CONFIG_STATE',
  'MANAGE_ITERATION',
  'EXPORT',
] as const

export type ProjectPermission = (typeof PROJECT_PERMISSIONS)[number]

export interface ApiErrorOptions {
  code: number
  message: string
  traceId?: string
  status?: number
  details?: unknown
  cause?: unknown
}

/** 归一化后的 API 错误；调用方用 `err.code` 做特判（如 4003 回弹）。 */
export class ApiError extends Error {
  readonly code: number
  readonly traceId?: string
  readonly status?: number
  readonly details?: unknown

  constructor(options: ApiErrorOptions) {
    super(options.message, { cause: options.cause })
    this.name = 'ApiError'
    this.code = options.code
    this.traceId = options.traceId
    this.status = options.status
    this.details = options.details
  }
}
