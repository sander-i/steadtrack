// SPDX-License-Identifier: MIT
/**
 * API 令牌状态判定、分区归类与展示语义工具。
 */
import type { ApiTokenRecord } from '@/api/apiTokens'

export type ApiTokenStatus = 'active' | 'expired' | 'revoked'

export interface ApiTokenStatusMeta {
  status: ApiTokenStatus
  label: '有效' | '已过期' | '已吊销'
  tagType: 'success' | 'warning' | 'info'
  tagEffect: 'plain' | 'light'
}

export interface PartitionedApiTokens {
  /** 当前可用（未吊销且未过期） */
  active: ApiTokenRecord[]
  /** 不可用 / 历史废弃（已吊销或已过期） */
  inactive: ApiTokenRecord[]
}

export const NON_COPYABLE_TOKEN_TIP = '旧令牌仅保存摘要，暂不可复制，如需可复制请重新签发'

export const DELETE_ENDPOINT_UNAVAILABLE_TIP = '后端删除接口待上线'

export const REVEAL_ENDPOINT_UNAVAILABLE_TIP = '后端复制接口待上线'

/**
 * 判断过期时间是否已过期。
 *
 * - `expiresAt` 为空视为未设置过期时间（未过期）；
 * - 有效时间需严格大于当前时间戳（`expiresAt > now`），因此 `<= now` 判定为已过期。
 */
export function isApiTokenExpired(expiresAt: string | null, now: number = Date.now()): boolean {
  if (!expiresAt) {
    return false
  }
  const timestamp = new Date(expiresAt).getTime()
  if (Number.isNaN(timestamp)) {
    return false
  }
  return timestamp <= now
}

/**
 * 计算令牌的精确状态：已吊销优先于已过期，未吊销且未过期为有效。
 */
export function getApiTokenStatus(
  token: Pick<ApiTokenRecord, 'revokedAt' | 'expiresAt'>,
  now: number = Date.now(),
): ApiTokenStatus {
  if (token.revokedAt !== null && token.revokedAt !== '') {
    return 'revoked'
  }
  if (isApiTokenExpired(token.expiresAt, now)) {
    return 'expired'
  }
  return 'active'
}

/**
 * 判断令牌是否属于「当前可用」分区。
 */
export function isApiTokenActive(
  token: Pick<ApiTokenRecord, 'revokedAt' | 'expiresAt'>,
  now: number = Date.now(),
): boolean {
  return getApiTokenStatus(token, now) === 'active'
}

/**
 * 判断令牌是否可再次复制明文（缺省为 false）。
 */
export function isApiTokenCopyable(token: Pick<ApiTokenRecord, 'copyable'>): boolean {
  return token.copyable === true
}

/**
 * 获取状态对应的语义徽标元数据。
 */
export function getApiTokenStatusMeta(
  token: Pick<ApiTokenRecord, 'revokedAt' | 'expiresAt'>,
  now: number = Date.now(),
): ApiTokenStatusMeta {
  const status = getApiTokenStatus(token, now)
  if (status === 'revoked') {
    return { status, label: '已吊销', tagType: 'info', tagEffect: 'light' }
  }
  if (status === 'expired') {
    return { status, label: '已过期', tagType: 'warning', tagEffect: 'plain' }
  }
  return { status, label: '有效', tagType: 'success', tagEffect: 'plain' }
}

/**
 * 将令牌列表按可用 / 不可用拆分为两个互斥分区，保持各自原有顺序。
 */
export function partitionApiTokens(
  tokens: readonly ApiTokenRecord[],
  now: number = Date.now(),
): PartitionedApiTokens {
  const active: ApiTokenRecord[] = []
  const inactive: ApiTokenRecord[] = []

  for (const token of tokens) {
    if (isApiTokenActive(token, now)) {
      active.push(token)
    } else {
      inactive.push(token)
    }
  }

  return { active, inactive }
}
