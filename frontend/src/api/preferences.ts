// SPDX-License-Identifier: MIT
/**
 * 用户偏好 API（P4 / FR-LIST-01，M3 扩展 extra）。
 *
 * `listColumns` 存列显隐（`{ hidden: string[] }`），`boardSettings` 存看板设置，
 * `extra` 存扩展偏好（M3 起为 `{ notifications: NotificationPrefs }`）。
 * PUT 为「局部覆盖出现的键」，因此每次提交只带需要修改的键。
 */
import { request } from '@/api/client'

export interface UserPreferencesResponse {
  listColumns: Record<string, unknown>
  boardSettings: Record<string, unknown>
  /** 扩展偏好（M3 / 设计 §4.7）：`{ notifications: {...} }`。 */
  extra?: Record<string, unknown> | null
  updatedAt: string | null
}

export interface UserPreferencesUpdate {
  listColumns?: Record<string, unknown>
  boardSettings?: Record<string, unknown>
  /** 只提交需要修改的 extra 子键，避免覆盖其它扩展偏好。 */
  extra?: Record<string, unknown>
}

export function fetchPreferences(): Promise<UserPreferencesResponse> {
  return request<UserPreferencesResponse>({
    url: '/me/preferences',
    method: 'GET',
  }).then((res) => res.data)
}

export function updatePreferences(
  payload: UserPreferencesUpdate,
): Promise<UserPreferencesResponse> {
  return request<UserPreferencesResponse>({
    url: '/me/preferences',
    method: 'PUT',
    data: payload,
  }).then((res) => res.data)
}

/**
 * 合并写入 `extra` 的一个子键（通知偏好 / 收藏 / 保存视图）。
 *
 * <p>后端 PUT 对 `extra` 是整体覆盖，先读取当前值再合并，避免互相清空。</p>
 */
export async function updateExtraPreferences(
  patch: Record<string, unknown>,
): Promise<UserPreferencesResponse> {
  const current = await fetchPreferences()
  return updatePreferences({ extra: { ...(current.extra ?? {}), ...patch } })
}