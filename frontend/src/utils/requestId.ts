// SPDX-License-Identifier: MIT
/**
 * 请求 ID（X-Request-Id）的生成与校验。
 *
 * 约定：使用 UUID v4。后端/nginx 会在响应 traceId 中回传同一个请求链路标识，
 * 前端错误提示可展示 traceId 便于排查（架构 §3.3 / §9.4）。
 */

const UUID_V4_PATTERN = /^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i

/** 判断字符串是否为合法的 UUID v4 请求 ID。 */
export function isValidRequestId(value: string | null | undefined): value is string {
  return typeof value === 'string' && UUID_V4_PATTERN.test(value)
}

function uuidV4FromRandomValues(): string {
  const bytes = new Uint8Array(16)
  crypto.getRandomValues(bytes)
  bytes[6] = ((bytes[6] ?? 0) & 0x0f) | 0x40
  bytes[8] = ((bytes[8] ?? 0) & 0x3f) | 0x80
  const hex = Array.from(bytes, (byte) => byte.toString(16).padStart(2, '0')).join('')
  return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20)}`
}

/** 生成新的 UUID v4 请求 ID；优先使用 crypto.randomUUID()。 */
export function createRequestId(): string {
  if (typeof crypto.randomUUID === 'function') {
    return crypto.randomUUID()
  }
  return uuidV4FromRandomValues()
}

/** 复用调用方传入的合法请求 ID，否则生成新的。 */
export function ensureRequestId(value?: string | null): string {
  return isValidRequestId(value) ? value : createRequestId()
}
