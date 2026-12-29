// SPDX-License-Identifier: MIT
/**
 * 用户偏好（FR-LIST-01）。
 *
 * 服务端状态原则上只进 TanStack Query；偏好是架构 §7.4.3 明确例外：
 * - 启动时 GET /me/preferences 恢复；
 * - 本地 localStorage 兜底，接口失败也不丢列配置；
 * - 写操作防抖 PUT，按用户 id 隔离缓存。
 */
import { ref } from 'vue'
import { defineStore } from 'pinia'
import { ElMessage } from 'element-plus'
import { fetchPreferences, updatePreferences } from '@/api/preferences'
import {
  defaultHiddenColumns,
  mergeColumnPreferences,
  normalizeHiddenColumns,
  type ItemColumnKey,
} from '@/features/workitem/listColumns'
import { useAuthStore } from '@/stores/auth'

interface LocalPreferences {
  listColumns?: unknown
  boardSettings?: unknown
}

const SAVE_DEBOUNCE_MS = 400

function readLocal(userId: string): LocalPreferences {
  try {
    const raw = window.localStorage.getItem(`steadtrack.preferences.${userId}`)
    if (!raw) {
      return {}
    }
    const parsed: unknown = JSON.parse(raw)
    return typeof parsed === 'object' && parsed !== null ? (parsed as LocalPreferences) : {}
  } catch {
    return {}
  }
}

function writeLocal(userId: string, value: LocalPreferences): void {
  try {
    window.localStorage.setItem(`steadtrack.preferences.${userId}`, JSON.stringify(value))
  } catch {
    // localStorage 不可用（隐私模式 / 配额）时只保留内存状态。
  }
}

export const usePreferencesStore = defineStore('preferences', () => {
  const hiddenColumns = ref<ItemColumnKey[]>(defaultHiddenColumns())
  const boardSettings = ref<Record<string, unknown>>({})
  const loaded = ref(false)
  const syncedFromServer = ref(false)

  let ownerUserId = ''
  let loading: Promise<void> | null = null
  let saveTimer: ReturnType<typeof setTimeout> | null = null
  let warnedSaveFailure = false

  function currentUserId(): string {
    return useAuthStore().user?.id ?? 'anonymous'
  }

  function resetForUser(userId: string): void {
    ownerUserId = userId
    const local = readLocal(userId)
    hiddenColumns.value = mergeColumnPreferences(local.listColumns)
    boardSettings.value =
      typeof local.boardSettings === 'object' && local.boardSettings !== null
        ? { ...(local.boardSettings as Record<string, unknown>) }
        : {}
    loaded.value = false
    syncedFromServer.value = false
  }

  async function ensureLoaded(): Promise<void> {
    const userId = currentUserId()
    if (userId !== ownerUserId) {
      resetForUser(userId)
    }
    if (loaded.value) {
      return
    }
    if (loading) {
      return loading
    }
    loading = (async () => {
      try {
        const preferences = await fetchPreferences()
        const local = readLocal(ownerUserId)
        const serverColumns = preferences.listColumns as Record<string, unknown> | null
        // 服务端从未保存过列配置（空对象 / 无 hidden）时，保留本地兜底值。
        hiddenColumns.value =
          serverColumns && Array.isArray(serverColumns.hidden)
            ? mergeColumnPreferences(serverColumns)
            : mergeColumnPreferences(local.listColumns)
        // 服务端缺少的看板设置键保留本地兜底值（例如离线期间写入、PUT 失败的折叠状态）。
        // 同名键以服务端为准，保证换设备后服务端配置优先。
        const serverBoardSettings =
          typeof preferences.boardSettings === 'object' && preferences.boardSettings !== null
            ? preferences.boardSettings
            : {}
        boardSettings.value = { ...boardSettings.value, ...serverBoardSettings }
        syncedFromServer.value = true
        writeLocal(ownerUserId, {
          listColumns: { hidden: hiddenColumns.value },
          boardSettings: boardSettings.value,
        })
      } catch {
        // 接口不可用时继续使用 localStorage / 默认值。
        syncedFromServer.value = false
      } finally {
        loaded.value = true
        loading = null
      }
    })()
    return loading
  }

  function persistNow(): void {
    const listColumns = { hidden: [...hiddenColumns.value] }
    const payload = {
      listColumns,
      boardSettings: { ...boardSettings.value },
    }
    writeLocal(ownerUserId, payload)
    void updatePreferences(payload).catch(() => {
      if (!warnedSaveFailure) {
        warnedSaveFailure = true
        ElMessage.warning('列配置已保存在本地，同步到服务器失败，稍后会自动重试')
      }
    })
  }

  function scheduleSave(): void {
    if (saveTimer) {
      clearTimeout(saveTimer)
    }
    saveTimer = setTimeout(() => {
      saveTimer = null
      persistNow()
    }, SAVE_DEBOUNCE_MS)
  }

  function setHiddenColumns(hidden: readonly ItemColumnKey[]): void {
    hiddenColumns.value = normalizeHiddenColumns(hidden) ?? defaultHiddenColumns()
    scheduleSave()
  }

  function setColumnVisible(key: ItemColumnKey, visible: boolean): void {
    const next = new Set(hiddenColumns.value)
    if (visible) {
      next.delete(key)
    } else {
      next.add(key)
    }
    setHiddenColumns([...next])
  }

  function resetColumns(): void {
    setHiddenColumns(defaultHiddenColumns())
  }

  function setBoardSettings(patch: Record<string, unknown>): void {
    boardSettings.value = { ...boardSettings.value, ...patch }
    scheduleSave()
  }

  return {
    hiddenColumns,
    boardSettings,
    loaded,
    syncedFromServer,
    ensureLoaded,
    setHiddenColumns,
    setColumnVisible,
    resetColumns,
    setBoardSettings,
  }
})